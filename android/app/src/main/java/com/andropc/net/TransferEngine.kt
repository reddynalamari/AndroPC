package com.andropc.net

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.documentfile.provider.DocumentFile
import com.andropc.crypto.CryptoIdentity
import com.andropc.crypto.DeviceIdentity
import com.andropc.data.AppSettings
import com.andropc.data.HistoryEntry
import com.andropc.data.PairingRateLimiter
import com.andropc.data.SecurityUtils
import com.andropc.data.TrustedDevice
import com.andropc.data.TrustedStore
import com.andropc.data.toHexLower
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

data class TransferProgress(
    val transferId: String,
    val direction: String, // "receiving" | "sending"
    val peerName: String,
    val currentFile: String,
    val fileIndex: Int,
    val fileCount: Int,
    val bytesDone: Long,
    val totalBytes: Long,
    val speedBps: Double,
    val status: String, // "pending_approval" | "active" | "completed" | "failed" | "cancelled"
    val error: String = "",
)

data class IncomingOffer(
    val transferId: String,
    val peer: TrustedDevice,
    val fileCount: Int,
    val totalBytes: Long,
    val firstFileName: String,
    private val decision: CompletableDeferred<Boolean>,
) {
    fun respond(accept: Boolean) {
        if (!decision.isCompleted) decision.complete(accept)
    }
}

data class StagedAndroidItem(
    val uri: Uri,
    val name: String,
    val relPath: String,
    val size: Long,
    val mime: String,
)

data class SearchResultItem(
    val token: String,
    val name: String,
    val relPath: String,
    val size: Long,
    val modifiedMs: Long,
    val mime: String,
)

data class PendingSearchRequest(
    val requestId: String,
    val peer: TrustedDevice,
    val query: String,
    val scopeLabel: String,
    private val decision: CompletableDeferred<Boolean>,
) {
    fun respond(allow: Boolean) {
        if (!decision.isCompleted) decision.complete(allow)
    }
}

data class PendingPullRequest(
    val requestId: String,
    val transferId: String,
    val peer: TrustedDevice,
    val items: List<SearchResultItem>,
    val totalBytes: Long,
    private val decision: CompletableDeferred<Boolean>,
) {
    fun respond(allow: Boolean) {
        if (!decision.isCompleted) decision.complete(allow)
    }
}

private data class ScopedSearchEntry(
    val token: String,
    val deviceId: String,
    val uri: Uri,
    val name: String,
    val relPath: String,
    val size: Long,
    val modifiedMs: Long,
    val mime: String,
    val expiresAtMs: Long,
)

class TransferEngine(
    private val context: Context,
    private val settings: AppSettings,
    private val store: TrustedStore,
    var identity: DeviceIdentity,
    private val onClipboardReceived: (TrustedDevice, String) -> Unit = { _, _ -> },
    private val onTransferNotification: (TransferProgress) -> Unit = {},
    private val onIncomingOffer: (IncomingOffer) -> Unit = {},
    private val onOfferResolved: (String) -> Unit = {},
    private val onSearchRequest: (PendingSearchRequest) -> Unit = {},
    private val onSearchResolved: (String) -> Unit = {},
    private val onPullRequest: (PendingPullRequest) -> Unit = {},
    private val onPullResolved: (String) -> Unit = {},
) {
    var listenPort: Int by mutableStateOf(ProtocolConstants.TRANSFER_PORT)
        private set

    var activeProgress: TransferProgress? by mutableStateOf(null)
        private set

    var pendingOffers: List<IncomingOffer> by mutableStateOf(emptyList())
        private set

    var pendingSearchRequests: List<PendingSearchRequest> by mutableStateOf(emptyList())
        private set

    var pendingPullRequests: List<PendingPullRequest> by mutableStateOf(emptyList())
        private set

    var pairingPin: String? by mutableStateOf(null)
        private set

    var pairingExpiresAtMs: Long by mutableStateOf(0L)
        private set

    var log: List<String> by mutableStateOf(emptyList())
        private set

    var latestClipboardBanner: Pair<String, String>? by mutableStateOf(null)
        private set

    fun dismissProgress() {
        activeProgress = null
    }

    fun dismissClipboardBanner() {
        latestClipboardBanner = null
    }

    fun respondToOffer(transferId: String, accept: Boolean, alwaysAutoAccept: Boolean = false) {
        val offer = pendingOffers.firstOrNull { it.transferId == transferId } ?: return
        if (accept && alwaysAutoAccept) {
            store.upsertDevice(offer.peer.copy(autoAccept = true))
        }
        offer.respond(accept)
        onOfferResolved(transferId)
    }

    fun respondToSearch(requestId: String, allow: Boolean) {
        val req = pendingSearchRequests.firstOrNull { it.requestId == requestId } ?: return
        req.respond(allow)
        onSearchResolved(requestId)
    }

    fun respondToPull(requestId: String, allow: Boolean) {
        val req = pendingPullRequests.firstOrNull { it.requestId == requestId } ?: return
        req.respond(allow)
        onPullResolved(requestId)
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: SSLServerSocket? = null
    private val rateLimiter = PairingRateLimiter()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val activeSendCancel = AtomicBoolean(false)
    private val searchTokenCache = ConcurrentHashMap<String, ScopedSearchEntry>()
    private val logBuf = ArrayDeque<String>()

    @Synchronized
    fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        if (logBuf.size >= 250) logBuf.removeFirst()
        logBuf.addLast("$ts  $msg")
        log = logBuf.toList()
    }

    @Synchronized
    fun clearLog() {
        logBuf.clear()
        log = emptyList()
    }

    fun diagnostics(localIps: List<String>, peerCount: Int): String {
        val pkg = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
        return buildString {
            appendLine("App: AndroPC Android v$pkg")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("Wi-Fi IPs: ${localIps.joinToString().ifEmpty { "none" }}")
            appendLine("Listening Port: $listenPort (server=${running.get()})")
            appendLine("Identity: ${identity.certSha256.take(16)}...")
            appendLine("Nearby PCs: $peerCount | Paired PCs: ${store.devices.size}")
        }.trimEnd()
    }

    fun startServer() {
        if (!running.compareAndSet(false, true)) return
        appendLog("Starting TLS server…")
        Thread(::serverLoop, "andropc-tls-server").apply { isDaemon = true; start() }
    }

    fun stopServer() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        appendLog("TLS server stopped")
    }

    fun restartServer() {
        stopServer()
        startServer()
    }

    @Synchronized
    fun openPairing(): String {
        val pin = CryptoIdentity.generatePairingPin()
        pairingPin = pin
        pairingExpiresAtMs = System.currentTimeMillis() + ProtocolConstants.PAIRING_TTL_SECONDS * 1000L
        return pin
    }

    @Synchronized
    fun closePairing() {
        pairingPin = null
        pairingExpiresAtMs = 0L
    }

    @Synchronized
    fun isPairingOpen(): Boolean {
        val pin = pairingPin ?: return false
        if (System.currentTimeMillis() >= pairingExpiresAtMs) {
            pairingPin = null
            pairingExpiresAtMs = 0L
            return false
        }
        return true
    }

    fun pairingRemainingSeconds(): Int {
        if (!isPairingOpen()) return 0
        return ((pairingExpiresAtMs - System.currentTimeMillis()) / 1000L).toInt().coerceAtLeast(0)
    }

    fun cancelTransfer(transferId: String) {
        cancelledIds.add(transferId)
        activeSendCancel.set(true)
    }

    private fun serverLoop() {
        val ctx = CryptoIdentity.createServerSslContext(identity)
        var bound: SSLServerSocket? = null
        for (port in ProtocolConstants.TRANSFER_PORT..ProtocolConstants.TRANSFER_PORT_MAX) {
            val attempt = runCatching {
                (ctx.serverSocketFactory.createServerSocket(port) as SSLServerSocket).apply {
                    reuseAddress = true
                    listenPort = port
                }
            }.getOrNull()
            if (attempt != null) {
                bound = attempt
                break
            }
        }
        if (bound == null) {
            appendLog("Failed to bind TLS port ${ProtocolConstants.TRANSFER_PORT}..${ProtocolConstants.TRANSFER_PORT_MAX}")
            return
        }
        appendLog("TLS server listening on port $listenPort")
        serverSocket = bound
        while (running.get()) {
            val client = runCatching { bound.accept() as SSLSocket }.getOrNull() ?: break
            Thread({ handleClient(client) }, "andropc-tls-conn").apply { isDaemon = true; start() }
        }
    }

    private fun handleClient(socket: SSLSocket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 60_000
                s.startHandshake()
                val input = DataInputStream(BufferedInputStream(s.inputStream))
                val out = BufferedOutputStream(s.outputStream)
                val peerIp = s.inetAddress.hostAddress ?: ""
                val nonceHex = CryptoIdentity.randomHex32()

                FrameCodec.writeFrame(
                    out,
                    JSONObject().apply {
                        put("type", "CHALLENGE")
                        put("protocol", ProtocolConstants.PROTOCOL_VERSION)
                        put("deviceId", identity.deviceId)
                        put("deviceName", settings.deviceName)
                        put("platform", "android")
                        put("nonce", nonceHex)
                        put("certSha256", identity.certSha256)
                    },
                )

                var authedDevice: TrustedDevice? = null
                while (running.get()) {
                    val frame = runCatching { FrameCodec.readFrame(input) }.getOrNull() ?: break
                    val hdr = frame.header
                    when (hdr.optString("type")) {
                        "PAIR_REQ" -> {
                            authedDevice = handleServerPairing(input, out, hdr, nonceHex, peerIp)
                            if (authedDevice == null) break
                        }
                        "AUTH" -> {
                            authedDevice = handleServerAuth(out, hdr, nonceHex, peerIp)
                            if (authedDevice == null) break
                        }
                        "PING" -> {
                            val dev = authedDevice ?: break
                            FrameCodec.writeFrame(
                                out,
                                JSONObject().apply {
                                    put("type", "PONG")
                                    put("ts", hdr.optLong("ts", 0L))
                                    put("deviceId", identity.deviceId)
                                    put("deviceName", settings.deviceName)
                                    put("platform", "android")
                                    put("peerId", dev.deviceId)
                                },
                            )
                        }
                        "CLIPBOARD_PUSH" -> {
                            val dev = authedDevice ?: break
                            handleServerClipboard(out, dev, hdr)
                        }
                        "TRANSFER_OFFER" -> {
                            val dev = authedDevice ?: break
                            handleServerTransfer(input, out, dev, hdr)
                        }
                        "SEARCH_REQ" -> {
                            val dev = authedDevice ?: break
                            handleServerSearch(out, dev, hdr)
                        }
                        "PULL_REQ" -> {
                            val dev = authedDevice ?: break
                            handleServerPull(input, out, dev, hdr)
                        }
                        else -> {
                            FrameCodec.writeFrame(
                                out,
                                JSONObject().apply {
                                    put("type", "ERROR")
                                    put("code", "UNKNOWN_TYPE")
                                    put("message", "Unsupported frame")
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun handleServerPairing(
        input: DataInputStream,
        out: BufferedOutputStream,
        req: JSONObject,
        nonceHex: String,
        peerIp: String,
    ): TrustedDevice? {
        val lockWait = rateLimiter.lockedSecondsRemaining()
        if (lockWait > 0) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "PAIR_FAIL")
                put("message", "Too many attempts. Locked for ${lockWait}s.")
            })
            return null
        }
        if (!isPairingOpen()) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "PAIR_FAIL")
                put("message", "Pairing mode is closed on this phone.")
            })
            return null
        }
        val clientId = req.optString("deviceId", "").trim()
        val clientName = req.optString("deviceName", "PC").trim().take(64)
        val clientPlatform = req.optString("platform", "windows").trim().take(24)
        val clientCert = req.optString("certSha256", "").trim().lowercase()
        val clientPort = req.optInt("listenPort", ProtocolConstants.TRANSFER_PORT)
        if (clientId.isEmpty() || clientCert.length != 64) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "PAIR_FAIL")
                put("message", "Invalid pairing request")
            })
            return null
        }

        val safety = CryptoIdentity.computeSafetyCode(identity.certSha256, clientCert)
        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "PAIR_CHALLENGE")
            put("safetyCode", safety)
        })

        val proofFrame = FrameCodec.readFrame(input)
        if (proofFrame.header.optString("type") != "PAIR_PROOF") {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "PAIR_FAIL")
                put("message", "Expected PAIR_PROOF")
            })
            return null
        }
        val pinProof = proofFrame.header.optString("pinProof", "")
        val clientRand = proofFrame.header.optString("clientRandom", "")
        val currentPin = pairingPin
        if (currentPin == null || clientRand.length != 64 ||
            !CryptoIdentity.verifyPinProof(currentPin, nonceHex, clientCert, identity.certSha256, pinProof)
        ) {
            val lock = rateLimiter.recordFailure()
            val msg = if (lock > 0) "Invalid PIN. Locked for ${lock}s." else "Invalid 6-digit PIN."
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "PAIR_FAIL")
                put("message", msg)
            })
            return null
        }

        rateLimiter.reset()
        val serverRand = CryptoIdentity.randomHex32()
        val sharedKey = CryptoIdentity.deriveSharedKey(clientRand, serverRand, clientCert, identity.certSha256)
        val dev = TrustedDevice(
            deviceId = clientId,
            deviceName = clientName,
            platform = clientPlatform,
            certSha256 = clientCert,
            sharedKeyHex = sharedKey,
            lastIp = peerIp,
            lastPort = clientPort,
            autoAccept = !settings.askBeforeAccept,
        )
        store.upsertDevice(dev)
        settings.selectedDeviceId = dev.deviceId
        closePairing()

        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "PAIR_OK")
            put("deviceId", identity.deviceId)
            put("deviceName", settings.deviceName)
            put("platform", "android")
            put("certSha256", identity.certSha256)
            put("serverRandom", serverRand)
        })
        return dev
    }

    private fun handleServerAuth(
        out: BufferedOutputStream,
        hdr: JSONObject,
        nonceHex: String,
        peerIp: String,
    ): TrustedDevice? {
        val clientId = hdr.optString("deviceId", "")
        val clientCert = hdr.optString("certSha256", "").lowercase()
        val clientHmac = hdr.optString("hmac", "")
        val dev = store.getDevice(clientId)
        if (dev == null) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "AUTH_FAIL")
                put("message", "Device is not paired")
            })
            return null
        }
        if (dev.certSha256.lowercase() != clientCert || !CryptoIdentity.verifyAuthHmac(
                dev.sharedKeyHex, "andropc-auth-c", nonceHex, clientId, identity.deviceId, clientCert, identity.certSha256, clientHmac
            )
        ) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "AUTH_FAIL")
                put("message", "Authentication failed")
            })
            return null
        }

        val updatedPort = hdr.optInt("listenPort", dev.lastPort)
        if (peerIp.isNotEmpty() && (peerIp != dev.lastIp || updatedPort != dev.lastPort)) {
            store.upsertDevice(dev.copy(lastIp = peerIp, lastPort = updatedPort))
        }

        val serverHmac = CryptoIdentity.computeAuthHmac(
            dev.sharedKeyHex, "andropc-auth-s", nonceHex, identity.deviceId, clientId, identity.certSha256, clientCert
        )
        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "AUTH_OK")
            put("hmac", serverHmac)
        })
        return dev
    }

    private fun handleServerClipboard(out: BufferedOutputStream, dev: TrustedDevice, hdr: JSONObject) {
        val msgId = hdr.optString("msgId", UUID.randomUUID().toString())
        val text = hdr.optString("text", "")
        if (text.toByteArray(Charsets.UTF_8).size > ProtocolConstants.MAX_CLIPBOARD_BYTES) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "CLIPBOARD_ACK"); put("msgId", msgId); put("ok", false)
            })
            return
        }
        store.addHistory(
            HistoryEntry(
                entryId = msgId,
                direction = "received",
                kind = "clipboard",
                peerName = dev.deviceName,
                title = "Text snippet",
                detail = "${text.length} chars",
                text = text,
            )
        )
        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "CLIPBOARD_ACK"); put("msgId", msgId); put("ok", true)
        })
        latestClipboardBanner = dev.deviceName to text
        appendLog("Clipboard received from ${dev.deviceName} (${text.length} chars)")
        onClipboardReceived(dev, text)
    }

    private fun handleServerTransfer(
        input: DataInputStream,
        out: BufferedOutputStream,
        dev: TrustedDevice,
        offer: JSONObject,
    ) {
        val transferId = offer.optString("transferId", UUID.randomUUID().toString())
        val filesArr = offer.optJSONArray("files")
        if (filesArr == null || filesArr.length() == 0) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "TRANSFER_DECLINE"); put("transferId", transferId); put("reason", "Empty offer")
            })
            return
        }
        var totalBytes = 0L
        var firstFileName = "file"
        for (i in 0 until filesArr.length()) {
            val f = filesArr.getJSONObject(i)
            totalBytes += f.optLong("size", 0L).coerceAtLeast(0L)
            if (i == 0) firstFileName = f.optString("name", "file")
        }

        if (!dev.autoAccept) {
            val deferred = CompletableDeferred<Boolean>()
            val pending = IncomingOffer(transferId, dev, filesArr.length(), totalBytes, firstFileName, deferred)
            pendingOffers = pendingOffers + pending
            emitProgress(TransferProgress(transferId, "receiving", dev.deviceName, "Waiting for approval…", 0, filesArr.length(), 0L, totalBytes, 0.0, "pending_approval"))
            onIncomingOffer(pending)
            val accepted = runCatching {
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeout(120_000L) { deferred.await() }
                }
            }.getOrDefault(false)
            pendingOffers = pendingOffers.filterNot { it.transferId == transferId }
            onOfferResolved(transferId)
            if (!accepted) {
                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "TRANSFER_DECLINE"); put("transferId", transferId); put("reason", "Declined by user")
                })
                emitProgress(TransferProgress(transferId, "receiving", dev.deviceName, "", 0, filesArr.length(), 0L, totalBytes, 0.0, "cancelled", "Declined"))
                return
            }
        }

        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "TRANSFER_ACCEPT"); put("transferId", transferId)
        })

        var bytesDoneTotal = 0L
        val startNs = System.nanoTime()
        var filesOk = 0
        var activeCleanup: (() -> Unit)? = null

        try {
            for (i in 0 until filesArr.length()) {
                val meta = FrameCodec.readFrame(input)
                if (meta.header.optString("type") == "TRANSFER_CANCEL") throw IOException("Cancelled by sender")
                if (meta.header.optString("type") != "FILE_META") throw ProtocolException("Expected FILE_META")

                val rawName = meta.header.optString("name", "file")
                val rawRel = if (meta.header.has("relPath") && !meta.header.isNull("relPath")) meta.header.optString("relPath") else null
                val fileSize = meta.header.optLong("size", 0L)
                if (fileSize < 0L) throw ProtocolException("Negative file size")

                val segments = SecurityUtils.sanitizeRelativeSegments(rawRel, rawName)
                val dest = openDestinationTarget(segments)
                activeCleanup = dest.abort

                val hasher = MessageDigest.getInstance("SHA-256")
                var receivedFile = 0L
                var expectedSha = ""

                dest.stream.use { fileOut ->
                    while (true) {
                        if (cancelledIds.contains(transferId)) {
                            FrameCodec.writeFrame(out, JSONObject().apply {
                                put("type", "TRANSFER_CANCEL"); put("transferId", transferId); put("reason", "Cancelled")
                            })
                            throw IOException("Cancelled by receiver")
                        }
                        val frame = FrameCodec.readFrame(input)
                        when (frame.header.optString("type")) {
                            "FILE_CHUNK" -> {
                                fileOut.write(frame.payload)
                                hasher.update(frame.payload)
                                receivedFile += frame.payload.size
                                bytesDoneTotal += frame.payload.size
                                if (receivedFile > fileSize) throw ProtocolException("Exceeded declared file size")
                                val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.05)
                                emitProgress(
                                    TransferProgress(
                                        transferId, "receiving", dev.deviceName, segments.last(),
                                        i + 1, filesArr.length(), bytesDoneTotal, totalBytes,
                                        bytesDoneTotal / elapsedSec, "active"
                                    )
                                )
                            }
                            "FILE_END" -> {
                                expectedSha = frame.header.optString("sha256", "").lowercase()
                                break
                            }
                            "TRANSFER_CANCEL" -> throw IOException("Cancelled by sender")
                            else -> throw ProtocolException("Unexpected frame")
                        }
                    }
                }

                val actualSha = hasher.digest().toHexLower()
                if (receivedFile != fileSize || actualSha != expectedSha) {
                    dest.abort()
                    activeCleanup = null
                    FrameCodec.writeFrame(out, JSONObject().apply {
                        put("type", "FILE_ACK"); put("transferId", transferId); put("index", i); put("ok", false); put("error", "SHA-256 mismatch")
                    })
                    throw IOException("SHA-256 verification failed")
                }

                val finalRef = dest.commit()
                activeCleanup = null
                filesOk++
                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "FILE_ACK"); put("transferId", transferId); put("index", i); put("ok", true)
                })
                store.addHistory(
                    HistoryEntry(
                        entryId = "$transferId-$i",
                        direction = "received",
                        kind = "file",
                        peerName = dev.deviceName,
                        title = segments.last(),
                        detail = "${SecurityUtils.formatBytes(fileSize)} · SHA-256 verified",
                        uriOrPath = finalRef,
                    )
                )
            }

            val done = FrameCodec.readFrame(input)
            if (done.header.optString("type") != "TRANSFER_DONE") throw ProtocolException("Expected TRANSFER_DONE")
            val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.05)
            emitProgress(
                TransferProgress(
                    transferId, "receiving", dev.deviceName, "$filesOk file(s) saved in Downloads/AndroPC",
                    filesArr.length(), filesArr.length(), totalBytes, totalBytes,
                    bytesDoneTotal / elapsedSec, "completed"
                )
            )
        } catch (e: Exception) {
            activeCleanup?.invoke()
            emitProgress(
                TransferProgress(
                    transferId, "receiving", dev.deviceName, "", filesOk, filesArr.length(),
                    bytesDoneTotal, totalBytes, 0.0, "failed", e.message ?: "Transfer failed"
                )
            )
        } finally {
            cancelledIds.remove(transferId)
        }
    }

    private data class DestTarget(
        val stream: BufferedOutputStream,
        val commit: () -> String,
        val abort: () -> Unit,
    )

    private fun openDestinationTarget(segments: List<String>): DestTarget {
        val fileName = segments.last()
        val subDirs = if (segments.size > 1) segments.dropLast(1).joinToString("/") else ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relFolder = if (subDirs.isEmpty()) "${Environment.DIRECTORY_DOWNLOADS}/AndroPC"
            else "${Environment.DIRECTORY_DOWNLOADS}/AndroPC/$subDirs"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.RELATIVE_PATH, relFolder)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Could not create destination in Downloads/AndroPC")
            val os = resolver.openOutputStream(uri)
                ?: run { resolver.delete(uri, null, null); throw IOException("Could not open destination stream") }
            return DestTarget(
                stream = BufferedOutputStream(os),
                commit = {
                    val doneVals = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    resolver.update(uri, doneVals, null, null)
                    uri.toString()
                },
                abort = { runCatching { resolver.delete(uri, null, null) } },
            )
        }

        @Suppress("DEPRECATION")
        val base = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AndroPC")
        val targetFolder = if (subDirs.isEmpty()) base else File(base, subDirs)
        targetFolder.mkdirs()
        var finalFile = File(targetFolder, fileName)
        if (finalFile.exists()) {
            val dot = fileName.lastIndexOf('.')
            val stem = if (dot > 0) fileName.substring(0, dot) else fileName
            val ext = if (dot > 0) fileName.substring(dot) else ""
            for (idx in 1..9999) {
                val cand = File(targetFolder, "$stem ($idx)$ext")
                if (!cand.exists()) { finalFile = cand; break }
            }
        }
        val partFile = File(targetFolder, ".${finalFile.name}.${UUID.randomUUID().toString().take(8)}.andropc_part")
        return DestTarget(
            stream = BufferedOutputStream(FileOutputStream(partFile)),
            commit = {
                if (!partFile.renameTo(finalFile)) throw IOException("Could not finalize downloaded file")
                finalFile.absolutePath
            },
            abort = { runCatching { partFile.delete() } },
        )
    }

    // ------------------------------------------------------------------
    // Client operations (Pairing via QR or PIN, Send Files, Send Clipboard)
    // ------------------------------------------------------------------

    suspend fun pairFromQr(qr: QrPairPayload): TrustedDevice = withContext(Dispatchers.IO) {
        appendLog("QR scanned: ${qr.deviceName} -> ${qr.ips.joinToString()} port=${qr.port}")
        val errors = mutableListOf<String>()
        for (ip in qr.ips) {
            try {
                return@withContext pairBlocking(ip, qr.port, qr.certSha256) { _, _ -> qr.pin }
            } catch (e: Exception) {
                val msg = "${e.javaClass.simpleName}: ${e.message ?: "failed"}"
                appendLog("QR connect to $ip:${qr.port} failed: $msg")
                errors.add("$ip:${qr.port} ($msg)")
            }
        }
        throw IOException("Connection failed to ${errors.joinToString("; ")}")
    }

    suspend fun pairManual(
        ip: String,
        port: Int,
        expectedCert: String?,
        pinProvider: suspend (peerName: String, safetyCode: String) -> String?,
    ): TrustedDevice = withContext(Dispatchers.IO) {
        pairBlocking(ip, port, expectedCert) { name, safety ->
            kotlinx.coroutines.runBlocking { pinProvider(name, safety) }
        }
    }

    private fun pairBlocking(
        ip: String,
        port: Int,
        expectedCert: String?,
        askPin: (peerName: String, safetyCode: String) -> String?,
    ): TrustedDevice {
        appendLog("Connecting TLS to $ip:$port…")
        val ctx = CryptoIdentity.createPinnedClientSslContext()
        val socket = (ctx.socketFactory.createSocket() as SSLSocket)
        socket.connect(InetSocketAddress(ip, port), 3_000)
        socket.soTimeout = 20_000
        socket.use { s ->
            s.startHandshake()
            appendLog("TLS handshake OK (${s.session.protocol}) with $ip:$port")
            val peerCertSha = FrameCodec.peerCertSha256(s).lowercase()
            if (expectedCert != null && peerCertSha != expectedCert.lowercase()) {
                throw ProtocolException("SECURITY ALERT: Certificate fingerprint does not match QR/discovery!")
            }
            val input = DataInputStream(BufferedInputStream(s.inputStream))
            val out = BufferedOutputStream(s.outputStream)

            val challenge = FrameCodec.readFrame(input).header
            if (challenge.optString("type") != "CHALLENGE") throw ProtocolException("Missing CHALLENGE")
            if (challenge.optString("certSha256", "").lowercase() != peerCertSha) {
                throw ProtocolException("Certificate mismatch in CHALLENGE")
            }
            val nonceHex = challenge.optString("nonce", "")
            val peerName = challenge.optString("deviceName", "Windows PC").take(64)

            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "PAIR_REQ")
                put("deviceId", identity.deviceId)
                put("deviceName", settings.deviceName)
                put("platform", "android")
                put("certSha256", identity.certSha256)
                put("listenPort", listenPort)
            })

            val pairChallenge = FrameCodec.readFrame(input).header
            if (pairChallenge.optString("type") == "PAIR_FAIL") {
                throw ProtocolException(pairChallenge.optString("message", "Pairing refused"))
            }
            if (pairChallenge.optString("type") != "PAIR_CHALLENGE") {
                throw ProtocolException("Unexpected pairing response")
            }

            val safetyCode = CryptoIdentity.computeSafetyCode(identity.certSha256, peerCertSha)
            val pin = askPin(peerName, safetyCode)?.trim() ?: throw IOException("Pairing cancelled")
            val clientRand = CryptoIdentity.randomHex32()
            val proof = CryptoIdentity.computePinProof(pin, nonceHex, identity.certSha256, peerCertSha)

            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "PAIR_PROOF")
                put("pinProof", proof)
                put("clientRandom", clientRand)
            })

            val okHdr = FrameCodec.readFrame(input).header
            if (okHdr.optString("type") != "PAIR_OK") {
                throw ProtocolException(okHdr.optString("message", "Pairing failed"))
            }
            val serverRand = okHdr.optString("serverRandom", "")
            if (serverRand.length != 64) throw ProtocolException("Invalid serverRandom")
            val sharedKey = CryptoIdentity.deriveSharedKey(clientRand, serverRand, identity.certSha256, peerCertSha)

            val dev = TrustedDevice(
                deviceId = okHdr.getString("deviceId"),
                deviceName = okHdr.optString("deviceName", peerName).take(64),
                platform = okHdr.optString("platform", "windows").take(24),
                certSha256 = peerCertSha,
                sharedKeyHex = sharedKey,
                lastIp = ip,
                lastPort = port,
                autoAccept = !settings.askBeforeAccept,
            )
            store.upsertDevice(dev)
            settings.selectedDeviceId = dev.deviceId
            appendLog("Paired & verified with ${dev.deviceName} ($ip:$port)")
            return dev
        }
    }

    private fun openAuthenticatedClient(device: TrustedDevice): Triple<SSLSocket, DataInputStream, BufferedOutputStream> {
        val ctx = CryptoIdentity.createPinnedClientSslContext()
        val socket = (ctx.socketFactory.createSocket() as SSLSocket)
        socket.connect(InetSocketAddress(device.lastIp, device.lastPort), 6_000)
        socket.soTimeout = 125_000
        socket.startHandshake()
        val peerCertSha = FrameCodec.peerCertSha256(socket).lowercase()
        if (peerCertSha != device.certSha256.lowercase()) {
            socket.close()
            throw ProtocolException("SECURITY ALERT: Peer certificate does not match pinned device key!")
        }
        val input = DataInputStream(BufferedInputStream(socket.inputStream))
        val out = BufferedOutputStream(socket.outputStream)
        val challenge = FrameCodec.readFrame(input).header
        if (challenge.optString("type") != "CHALLENGE" || challenge.optString("deviceId") != device.deviceId) {
            socket.close()
            throw ProtocolException("Unexpected peer identity")
        }
        val nonceHex = challenge.optString("nonce", "")
        val authHmac = CryptoIdentity.computeAuthHmac(
            device.sharedKeyHex, "andropc-auth-c", nonceHex, identity.deviceId, device.deviceId, identity.certSha256, peerCertSha
        )
        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "AUTH")
            put("deviceId", identity.deviceId)
            put("deviceName", settings.deviceName)
            put("platform", "android")
            put("certSha256", identity.certSha256)
            put("listenPort", listenPort)
            put("hmac", authHmac)
        })
        val resp = FrameCodec.readFrame(input).header
        if (resp.optString("type") != "AUTH_OK") {
            socket.close()
            throw ProtocolException(resp.optString("message", "Authentication failed"))
        }
        if (!CryptoIdentity.verifyAuthHmac(
                device.sharedKeyHex, "andropc-auth-s", nonceHex, device.deviceId, identity.deviceId,
                peerCertSha, identity.certSha256, resp.optString("hmac", "")
            )
        ) {
            socket.close()
            throw ProtocolException("SECURITY ALERT: Server failed mutual HMAC check!")
        }
        return Triple(socket, input, out)
    }

    suspend fun pingDevice(device: TrustedDevice): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val (sock, input, out) = openAuthenticatedClient(device)
            sock.use {
                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "PING")
                    put("ts", System.currentTimeMillis() / 1000L)
                })
                val pong = FrameCodec.readFrame(input).header
                pong.optString("type") == "PONG"
            }
        }.getOrDefault(false)
    }

    suspend fun sendClipboard(device: TrustedDevice, text: String) = withContext(Dispatchers.IO) {
        if (text.toByteArray(Charsets.UTF_8).size > ProtocolConstants.MAX_CLIPBOARD_BYTES) {
            throw IOException("Text snippet exceeds 1 MB limit")
        }
        val (sock, input, out) = openAuthenticatedClient(device)
        sock.use {
            val msgId = UUID.randomUUID().toString()
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "CLIPBOARD_PUSH")
                put("msgId", msgId)
                put("text", text)
            })
            val ack = FrameCodec.readFrame(input).header
            if (ack.optString("type") != "CLIPBOARD_ACK" || !ack.optBoolean("ok", false)) {
                throw IOException("PC rejected clipboard text")
            }
            store.addHistory(
                HistoryEntry(
                    entryId = msgId,
                    direction = "sent",
                    kind = "clipboard",
                    peerName = device.deviceName,
                    title = "Text snippet",
                    detail = "${text.length} chars",
                    text = text,
                )
            )
        }
    }

    suspend fun sendItems(device: TrustedDevice, items: List<StagedAndroidItem>) = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext
        activeSendCancel.set(false)
        val transferId = UUID.randomUUID().toString()
        val totalBytes = items.sumOf { it.size }
        emitProgress(TransferProgress(transferId, "sending", device.deviceName, "Connecting securely…", 0, items.size, 0L, totalBytes, 0.0, "active"))

        val (sock, input, out) = openAuthenticatedClient(device)
        var bytesSentTotal = 0L
        val startNs = System.nanoTime()
        try {
            sock.use {
                val filesArr = JSONArray()
                items.forEachIndexed { idx, sf ->
                    filesArr.put(JSONObject().apply {
                        put("index", idx)
                        put("name", sf.name)
                        put("relPath", sf.relPath)
                        put("size", sf.size)
                        put("mime", sf.mime)
                    })
                }
                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "TRANSFER_OFFER")
                    put("transferId", transferId)
                    put("files", filesArr)
                })
                emitProgress(TransferProgress(transferId, "sending", device.deviceName, "Waiting for PC to accept…", 0, items.size, 0L, totalBytes, 0.0, "pending_approval"))

                val decision = FrameCodec.readFrame(input).header
                if (decision.optString("type") == "TRANSFER_DECLINE") {
                    throw IOException(decision.optString("reason", "Declined by PC"))
                }
                if (decision.optString("type") != "TRANSFER_ACCEPT") {
                    throw ProtocolException("Unexpected response to offer")
                }

                val buf = ByteArray(ProtocolConstants.CHUNK_SIZE)
                for ((idx, sf) in items.withIndex()) {
                    if (activeSendCancel.get()) {
                        FrameCodec.writeFrame(out, JSONObject().apply {
                            put("type", "TRANSFER_CANCEL"); put("transferId", transferId); put("reason", "Cancelled")
                        })
                        throw IOException("Cancelled")
                    }
                    FrameCodec.writeFrame(out, JSONObject().apply {
                        put("type", "FILE_META")
                        put("transferId", transferId)
                        put("index", idx)
                        put("name", sf.name)
                        put("relPath", sf.relPath)
                        put("size", sf.size)
                    })

                    val hasher = MessageDigest.getInstance("SHA-256")
                    var offset = 0L
                    context.contentResolver.openInputStream(sf.uri)?.use { stream ->
                        while (true) {
                            if (activeSendCancel.get()) {
                                FrameCodec.writeFrame(out, JSONObject().apply {
                                    put("type", "TRANSFER_CANCEL"); put("transferId", transferId); put("reason", "Cancelled")
                                })
                                throw IOException("Cancelled")
                            }
                            val read = stream.read(buf)
                            if (read <= 0) break
                            hasher.update(buf, 0, read)
                            FrameCodec.writeFrame(
                                out,
                                JSONObject().apply {
                                    put("type", "FILE_CHUNK")
                                    put("transferId", transferId)
                                    put("index", idx)
                                    put("offset", offset)
                                    put("size", read)
                                },
                                payload = buf,
                                payloadLen = read,
                            )
                            offset += read
                            bytesSentTotal += read
                            val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.05)
                            emitProgress(
                                TransferProgress(
                                    transferId, "sending", device.deviceName, sf.name,
                                    idx + 1, items.size, bytesSentTotal, totalBytes,
                                    bytesSentTotal / elapsedSec, "active"
                                )
                            )
                        }
                    } ?: throw IOException("Cannot read ${sf.name}")

                    FrameCodec.writeFrame(out, JSONObject().apply {
                        put("type", "FILE_END")
                        put("transferId", transferId)
                        put("index", idx)
                        put("sha256", hasher.digest().toHexLower())
                    })
                    val ack = FrameCodec.readFrame(input).header
                    if (ack.optString("type") != "FILE_ACK" || !ack.optBoolean("ok", false)) {
                        throw IOException(ack.optString("error", "PC rejected ${sf.name}"))
                    }
                    store.addHistory(
                        HistoryEntry(
                            entryId = "$transferId-$idx",
                            direction = "sent",
                            kind = "file",
                            peerName = device.deviceName,
                            title = sf.name,
                            detail = "${SecurityUtils.formatBytes(sf.size)} · SHA-256 verified",
                            uriOrPath = sf.uri.toString(),
                        )
                    )
                }

                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "TRANSFER_DONE"); put("transferId", transferId); put("filesOk", items.size)
                })
                val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.05)
        emitProgress(
            TransferProgress(
                transferId, "sending", device.deviceName, "Sent ${items.size} file(s)",
                items.size, items.size, totalBytes, totalBytes,
                bytesSentTotal / elapsedSec, "completed"
            )
        )
            }
        } catch (e: Exception) {
            emitProgress(
                TransferProgress(
                    transferId, "sending", device.deviceName, "", 0, items.size,
                    bytesSentTotal, totalBytes, 0.0,
                    if (activeSendCancel.get()) "cancelled" else "failed",
                    e.message ?: "Send failed"
                )
            )
            throw e
        }
    }

    private fun handleServerSearch(
        out: BufferedOutputStream,
        dev: TrustedDevice,
        hdr: JSONObject,
    ) {
        val requestId = hdr.optString("requestId", UUID.randomUUID().toString())
        val query = hdr.optString("query", "").trim().take(120)
        val maxResults = hdr.optInt("maxResults", 60).coerceIn(1, 100)

        fun sendError(msg: String) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "SEARCH_RESP")
                put("requestId", requestId)
                put("ok", false)
                put("error", msg)
            })
        }

        if (!settings.remoteSearchEnabled) {
            appendLog("Blocked search from ${dev.deviceName} (remote search is OFF)")
            sendError("Remote phone search is OFF on ${settings.deviceName}. Enable it in Settings first.")
            return
        }
        if (query.isBlank()) {
            sendError("Enter a filename or keyword to search.")
            return
        }

        val scope = settings.remoteSearchScope
        val scopeLabel: String
        if (scope == "folder") {
            val treeStr = settings.remoteSearchTreeUri
            if (treeStr.isBlank()) {
                sendError("No search folder picked on ${settings.deviceName}. Pick one in Settings.")
                return
            }
            val treeUri = runCatching { Uri.parse(treeStr) }.getOrNull()
            val root = treeUri?.let { runCatching { DocumentFile.fromTreeUri(context, it) }.getOrNull() }
            if (root == null || !root.canRead()) {
                sendError("Search folder access expired on ${settings.deviceName}. Re-pick the folder in Settings.")
                return
            }
            scopeLabel = "Folder: ${settings.remoteSearchTreeLabel.ifBlank { root.name ?: "Selected Folder" }}"
        } else {
            scopeLabel = "MediaStore (Photos, Videos & Downloads)"
        }

        // Strict per-request manual confirmation on phone (never cached across requests)
        val deferred = CompletableDeferred<Boolean>()
        val req = PendingSearchRequest(requestId, dev, query, scopeLabel, deferred)
        pendingSearchRequests = pendingSearchRequests + req
        onSearchRequest(req)
        val allowed = runCatching {
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(60_000L) { deferred.await() }
            }
        }.getOrDefault(false)
        pendingSearchRequests = pendingSearchRequests.filterNot { it.requestId == requestId }
        onSearchResolved(requestId)

        if (!allowed) {
            appendLog("Denied search '$query' from ${dev.deviceName}")
            sendError("Search request was denied or timed out on ${settings.deviceName}.")
            return
        }

        val now = System.currentTimeMillis()
        searchTokenCache.entries.removeIf { it.value.expiresAtMs <= now }
        if (searchTokenCache.size > 600) {
            searchTokenCache.clear()
        }

        val found = runCatching { searchInConfiguredScope(query, maxResults) }.getOrElse { emptyList() }
        val resultsArr = JSONArray()
        for (item in found) {
            val token = CryptoIdentity.randomHex32()
            searchTokenCache[token] = ScopedSearchEntry(
                token = token,
                deviceId = dev.deviceId,
                uri = item.uri,
                name = item.name,
                relPath = item.relPath,
                size = item.size,
                modifiedMs = item.modifiedMs,
                mime = item.mime,
                expiresAtMs = now + 10 * 60_000L,
            )
            resultsArr.put(JSONObject().apply {
                put("token", token)
                put("name", item.name)
                put("relPath", item.relPath)
                put("size", item.size)
                put("modifiedMs", item.modifiedMs)
                put("mime", item.mime)
            })
        }
        appendLog("Allowed search '$query' from ${dev.deviceName} (${found.size} match(es))")
        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "SEARCH_RESP")
            put("requestId", requestId)
            put("ok", true)
            put("scopeLabel", scopeLabel)
            put("results", resultsArr)
        })
    }

    private data class ScopedFound(
        val uri: Uri,
        val name: String,
        val relPath: String,
        val size: Long,
        val modifiedMs: Long,
        val mime: String,
    )

    private fun searchInConfiguredScope(query: String, maxResults: Int): List<ScopedFound> {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return emptyList()
        if (settings.remoteSearchScope == "folder") {
            val treeStr = settings.remoteSearchTreeUri
            if (treeStr.isBlank()) return emptyList()
            val treeUri = Uri.parse(treeStr)
            return searchDocumentTree(treeUri, needle, maxResults)
        }
        return searchMediaStore(needle, maxResults)
    }

    private fun searchDocumentTree(treeUri: Uri, needle: String, maxResults: Int): List<ScopedFound> {
        val out = mutableListOf<ScopedFound>()
        val cr = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootLabel = settings.remoteSearchTreeLabel.ifBlank {
            DocumentFile.fromTreeUri(context, treeUri)?.name ?: "Folder"
        }
        val queue = ArrayDeque<Pair<String, String>>()
        queue.addLast(rootDocId to rootLabel)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        var visited = 0
        val deadlineMs = System.currentTimeMillis() + 8_000L

        while (queue.isNotEmpty() && out.size < maxResults && visited < 6000 && System.currentTimeMillis() < deadlineMs) {
            val (dirDocId, prefix) = queue.removeFirst()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
            runCatching {
                cr.query(childrenUri, projection, null, null, null)?.use { c ->
                    val idCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    while (c.moveToNext() && out.size < maxResults && visited < 6000) {
                        visited++
                        val docId = if (idCol >= 0) c.getString(idCol) else continue
                        val name = if (nameCol >= 0 && !c.isNull(nameCol)) c.getString(nameCol) else continue
                        if (name.startsWith(".")) continue
                        val mime = if (mimeCol >= 0 && !c.isNull(mimeCol)) c.getString(mimeCol) else "application/octet-stream"
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            queue.addLast(docId to "$prefix/$name")
                        } else {
                            val rel = "$prefix/$name"
                            if (name.lowercase(Locale.ROOT).contains(needle) || rel.lowercase(Locale.ROOT).contains(needle)) {
                                val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol).coerceAtLeast(0L) else 0L
                                val mod = if (modCol >= 0 && !c.isNull(modCol)) c.getLong(modCol).coerceAtLeast(0L) else 0L
                                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                                out.add(ScopedFound(docUri, name, rel, size, mod, mime))
                            }
                        }
                    }
                }
            }
        }
        return out
    }

    private fun searchMediaStore(needle: String, maxResults: Int): List<ScopedFound> {
        val out = mutableListOf<ScopedFound>()
        val seen = HashSet<String>()
        val cr = context.contentResolver
        val collections = buildList {
            add(MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures")
            add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Videos")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Downloads.EXTERNAL_CONTENT_URI to "Downloads")
            }
        }
        val sqlSafe = needle.replace("\\", "").replace("%", "").replace("_", "")
        val selection = if (sqlSafe.isNotEmpty()) "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?" else null
        val selectionArgs = if (sqlSafe.isNotEmpty()) arrayOf("%$sqlSafe%") else null

        for ((baseUri, fallbackFolder) in collections) {
            if (out.size >= maxResults) break
            val projection = buildList {
                add(MediaStore.MediaColumns._ID)
                add(MediaStore.MediaColumns.DISPLAY_NAME)
                add(MediaStore.MediaColumns.SIZE)
                add(MediaStore.MediaColumns.DATE_MODIFIED)
                add(MediaStore.MediaColumns.MIME_TYPE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(MediaStore.MediaColumns.RELATIVE_PATH)
                }
            }.toTypedArray()

            runCatching {
                cr.query(baseUri, projection, selection, selectionArgs, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
                    val idCol = c.getColumnIndex(MediaStore.MediaColumns._ID)
                    val nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val modCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    val mimeCol = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                    val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    } else -1

                    while (c.moveToNext() && out.size < maxResults) {
                        val id = if (idCol >= 0) c.getLong(idCol) else continue
                        val name = if (nameCol >= 0 && !c.isNull(nameCol)) c.getString(nameCol) else continue
                        val relDir = if (relCol >= 0 && !c.isNull(relCol)) c.getString(relCol).trimEnd('/') else fallbackFolder
                        val rel = if (relDir.isNotEmpty()) "$relDir/$name" else name
                        if (!name.lowercase(Locale.ROOT).contains(needle) && !rel.lowercase(Locale.ROOT).contains(needle)) {
                            continue
                        }
                        val uri = ContentUris.withAppendedId(baseUri, id)
                        if (!seen.add(uri.toString())) continue
                        val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol).coerceAtLeast(0L) else 0L
                        val modSec = if (modCol >= 0 && !c.isNull(modCol)) c.getLong(modCol).coerceAtLeast(0L) else 0L
                        val mime = if (mimeCol >= 0 && !c.isNull(mimeCol)) c.getString(mimeCol) else "application/octet-stream"
                        out.add(ScopedFound(uri, name, rel, size, modSec * 1000L, mime))
                    }
                }
            }
        }
        return out
    }

    private fun handleServerPull(
        input: DataInputStream,
        out: BufferedOutputStream,
        dev: TrustedDevice,
        hdr: JSONObject,
    ) {
        val requestId = hdr.optString("requestId", UUID.randomUUID().toString())
        val transferId = hdr.optString("transferId", UUID.randomUUID().toString())

        fun sendDenied(reason: String) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "PULL_DENIED")
                put("requestId", requestId)
                put("transferId", transferId)
                put("reason", reason)
            })
        }

        if (!settings.remoteSearchEnabled) {
            sendDenied("Remote phone search is OFF on ${settings.deviceName}.")
            return
        }

        val tokensArr = hdr.optJSONArray("tokens")
        if (tokensArr == null || tokensArr.length() == 0) {
            sendDenied("No files requested.")
            return
        }

        val now = System.currentTimeMillis()
        val entries = mutableListOf<ScopedSearchEntry>()
        val count = tokensArr.length().coerceAtMost(100)
        for (i in 0 until count) {
            val tok = tokensArr.optString(i, "")
            val entry = searchTokenCache[tok]
            if (entry == null || entry.deviceId != dev.deviceId || entry.expiresAtMs <= now) {
                sendDenied("Search link expired or unauthorized. Please search again.")
                return
            }
            entries.add(entry)
        }

        val totalBytes = entries.sumOf { it.size }
        val resultItems = entries.map {
            SearchResultItem(it.token, it.name, it.relPath, it.size, it.modifiedMs, it.mime)
        }

        // Strict per-request confirmation before sending any file
        val deferred = CompletableDeferred<Boolean>()
        val pullReq = PendingPullRequest(requestId, transferId, dev, resultItems, totalBytes, deferred)
        pendingPullRequests = pendingPullRequests + pullReq
        onPullRequest(pullReq)
        val allowed = runCatching {
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(60_000L) { deferred.await() }
            }
        }.getOrDefault(false)
        pendingPullRequests = pendingPullRequests.filterNot { it.requestId == requestId }
        onPullResolved(requestId)

        if (!allowed) {
            appendLog("Denied download of ${entries.size} file(s) to ${dev.deviceName}")
            sendDenied("Download request was denied or timed out on ${settings.deviceName}.")
            return
        }

        val filesArr = JSONArray()
        entries.forEachIndexed { idx, entry ->
            filesArr.put(JSONObject().apply {
                put("index", idx)
                put("name", entry.name)
                put("relPath", entry.relPath)
                put("size", entry.size)
            })
        }
        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "PULL_ACCEPT")
            put("requestId", requestId)
            put("transferId", transferId)
            put("files", filesArr)
        })

        activeSendCancel.set(false)
        cancelledIds.remove(transferId)
        var bytesSentTotal = 0L
        val startNs = System.nanoTime()
        try {
            val buf = ByteArray(ProtocolConstants.CHUNK_SIZE)
            for ((idx, entry) in entries.withIndex()) {
                if (activeSendCancel.get() || cancelledIds.contains(transferId)) {
                    FrameCodec.writeFrame(out, JSONObject().apply {
                        put("type", "TRANSFER_CANCEL"); put("transferId", transferId); put("reason", "Cancelled")
                    })
                    throw IOException("Cancelled")
                }
                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "FILE_META")
                    put("transferId", transferId)
                    put("index", idx)
                    put("name", entry.name)
                    put("relPath", entry.relPath)
                    put("size", entry.size)
                })

                val hasher = MessageDigest.getInstance("SHA-256")
                var offset = 0L
                context.contentResolver.openInputStream(entry.uri)?.use { stream ->
                    while (true) {
                        if (activeSendCancel.get() || cancelledIds.contains(transferId)) {
                            FrameCodec.writeFrame(out, JSONObject().apply {
                                put("type", "TRANSFER_CANCEL"); put("transferId", transferId); put("reason", "Cancelled")
                            })
                            throw IOException("Cancelled")
                        }
                        val read = stream.read(buf)
                        if (read <= 0) break
                        hasher.update(buf, 0, read)
                        FrameCodec.writeFrame(
                            out,
                            JSONObject().apply {
                                put("type", "FILE_CHUNK")
                                put("transferId", transferId)
                                put("index", idx)
                                put("offset", offset)
                                put("size", read)
                            },
                            payload = buf,
                            payloadLen = read,
                        )
                        offset += read
                        bytesSentTotal += read
                        val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.05)
                        emitProgress(
                            TransferProgress(
                                transferId, "sending", dev.deviceName, entry.name,
                                idx + 1, entries.size, bytesSentTotal, totalBytes,
                                bytesSentTotal / elapsedSec, "active"
                            )
                        )
                    }
                } ?: throw IOException("Cannot read ${entry.name}")

                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "FILE_END")
                    put("transferId", transferId)
                    put("index", idx)
                    put("sha256", hasher.digest().toHexLower())
                })
                val ack = FrameCodec.readFrame(input).header
                if (ack.optString("type") != "FILE_ACK" || !ack.optBoolean("ok", false)) {
                    throw IOException(ack.optString("error", "${dev.deviceName} rejected ${entry.name}"))
                }
                store.addHistory(
                    HistoryEntry(
                        entryId = "$transferId-$idx",
                        direction = "sent",
                        kind = "file",
                        peerName = dev.deviceName,
                        title = entry.name,
                        detail = "${SecurityUtils.formatBytes(entry.size)} · Pulled via search",
                        uriOrPath = entry.uri.toString(),
                    )
                )
            }

            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "TRANSFER_DONE"); put("transferId", transferId); put("filesOk", entries.size)
            })
            val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.05)
            emitProgress(
                TransferProgress(
                    transferId, "sending", dev.deviceName, "Sent ${entries.size} file(s)",
                    entries.size, entries.size, totalBytes, totalBytes,
                    bytesSentTotal / elapsedSec, "completed"
                )
            )
            appendLog("Sent ${entries.size} searched file(s) to ${dev.deviceName}")
        } catch (e: Exception) {
            val isCancel = activeSendCancel.get() || cancelledIds.contains(transferId)
            emitProgress(
                TransferProgress(
                    transferId, "sending", dev.deviceName, "", 0, entries.size,
                    bytesSentTotal, totalBytes, 0.0,
                    if (isCancel) "cancelled" else "failed",
                    e.message ?: "Send failed"
                )
            )
        } finally {
            cancelledIds.remove(transferId)
        }
    }

    private fun emitProgress(p: TransferProgress) {
        activeProgress = p
        onTransferNotification(p)
    }

    companion object {
        fun stageUris(context: Context, uris: List<Uri>): List<StagedAndroidItem> {
            val out = mutableListOf<StagedAndroidItem>()
            val cr = context.contentResolver
            for (uri in uris) {
                var name = "file"
                var size = 0L
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    }
                }
                val mime = cr.getType(uri) ?: "application/octet-stream"
                out.add(StagedAndroidItem(uri = uri, name = name, relPath = name, size = size, mime = mime))
            }
            return out
        }

        fun stageTreeUri(context: Context, treeUri: Uri): List<StagedAndroidItem> {
            val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
            val rootName = root.name ?: "Folder"
            val out = mutableListOf<StagedAndroidItem>()
            fun walk(dir: DocumentFile, prefix: String) {
                for (child in dir.listFiles()) {
                    val cname = child.name ?: continue
                    if (child.isDirectory) {
                        walk(child, "$prefix/$cname")
                    } else if (child.isFile) {
                        out.add(
                            StagedAndroidItem(
                                uri = child.uri,
                                name = cname,
                                relPath = "$prefix/$cname",
                                size = child.length(),
                                mime = child.type ?: "application/octet-stream",
                            )
                        )
                    }
                }
            }
            walk(root, rootName)
            return out
        }
    }
}
