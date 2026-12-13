package com.andropc.desktop.net

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.andropc.desktop.crypto.CryptoIdentity
import com.andropc.desktop.crypto.DeviceIdentity
import com.andropc.desktop.data.ConfigStore
import com.andropc.desktop.data.HistoryEntry
import com.andropc.desktop.data.PairingRateLimiter
import com.andropc.desktop.data.SecurityUtils
import com.andropc.desktop.data.TrustedDevice
import com.andropc.desktop.data.toHexLower
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

data class TransferProgress(
    val transferId: String,
    val direction: String,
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

data class StagedFile(
    val file: File,
    val name: String,
    val relPath: String,
    val size: Long,
)

data class RemoteSearchResult(
    val token: String,
    val name: String,
    val relPath: String,
    val size: Long,
    val modifiedMs: Long,
    val mime: String,
)

class TransferEngine(
    private val store: ConfigStore,
    var identity: DeviceIdentity,
    private val onClipboardReceived: (TrustedDevice, String) -> Unit = { _, _ -> },
    private val onPaired: (TrustedDevice) -> Unit = {},
    private val onIncomingOfferNotify: (IncomingOffer) -> Unit = {},
    private val onTransferCompletedNotify: (TransferProgress) -> Unit = {},
) {
    var listenPort: Int by mutableStateOf(ProtocolConstants.TRANSFER_PORT)
        private set

    var activeProgress: TransferProgress? by mutableStateOf(null)
        private set

    var pendingOffers: List<IncomingOffer> by mutableStateOf(emptyList())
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
        Snapshot.withMutableSnapshot { activeProgress = null }
    }

    fun dismissClipboardBanner() {
        Snapshot.withMutableSnapshot { latestClipboardBanner = null }
    }

    fun respondToOffer(transferId: String, accept: Boolean, alwaysAutoAccept: Boolean = false) {
        val offer = pendingOffers.firstOrNull { it.transferId == transferId } ?: return
        if (accept && alwaysAutoAccept) {
            store.upsertDevice(offer.peer.copy(autoAccept = true))
        }
        offer.respond(accept)
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: SSLServerSocket? = null
    private val rateLimiter = PairingRateLimiter()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val activeSendCancel = AtomicBoolean(false)
    private val lastProgressEmitMs = AtomicLong(0L)
    private var lastProgressKey: String = ""
    private val logBuf = ArrayDeque<String>()

    private fun emitProgress(p: TransferProgress, force: Boolean = false) {
        val key = "${p.transferId}|${p.status}|${p.fileIndex}"
        val now = System.currentTimeMillis()
        if (!force && p.status == "active" && key == lastProgressKey && now - lastProgressEmitMs.get() < 100L) {
            return
        }
        lastProgressKey = key
        lastProgressEmitMs.set(now)
        Snapshot.withMutableSnapshot { activeProgress = p }
    }

    @Synchronized
    fun appendLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        if (logBuf.size >= 250) logBuf.removeFirst()
        logBuf.addLast("$ts  $msg")
        val next = logBuf.toList()
        Snapshot.withMutableSnapshot { log = next }
    }

    @Synchronized
    fun clearLog() {
        logBuf.clear()
        Snapshot.withMutableSnapshot { log = emptyList() }
    }

    fun diagnostics(localIps: List<String>, peerCount: Int, firewallOk: Boolean): String = buildString {
        appendLine("App: ${AppInfo.APP_NAME} Windows v${AppInfo.APP_VERSION}")
        appendLine("OS: ${System.getProperty("os.name")} (${System.getProperty("os.version")}, ${System.getProperty("os.arch")})")
        appendLine("Java: ${System.getProperty("java.version")}")
        appendLine("Local IPs: ${localIps.joinToString().ifEmpty { "none" }}")
        appendLine("Listening Port: $listenPort (server=${running.get()})")
        appendLine("Firewall Rule: ${if (firewallOk) "Configured" else "Missing"}")
        appendLine("Pairing Open: ${isPairingOpen()} (${pairingRemainingSeconds()}s)")
        appendLine("Identity: ${identity.certSha256.take(16)}...")
        appendLine("Nearby Devices: $peerCount | Paired: ${store.devices.size}")
    }.trimEnd()

    fun startServer(portOverride: Int? = null) {
        if (!running.compareAndSet(false, true)) return
        appendLog("Starting TLS server…")
        val boundLatch = CountDownLatch(1)
        Thread({ serverLoop(portOverride, boundLatch) }, "andropc-tls-server").apply { isDaemon = true; start() }
        boundLatch.await(3, TimeUnit.SECONDS)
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
        appendLog("Pairing opened (PIN $pin, TTL ${ProtocolConstants.PAIRING_TTL_SECONDS}s)")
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

    private fun serverLoop(portOverride: Int?, boundLatch: CountDownLatch) {
        val ctx = CryptoIdentity.createServerSslContext(identity)
        var bound: SSLServerSocket? = null
        val candidates = if (portOverride != null) listOf(portOverride)
        else (ProtocolConstants.TRANSFER_PORT..ProtocolConstants.TRANSFER_PORT_MAX).toList()
        for (port in candidates) {
            val attempt = runCatching {
                (ctx.serverSocketFactory.createServerSocket(port) as SSLServerSocket).apply {
                    reuseAddress = true
                    listenPort = localPort
                }
            }.getOrNull()
            if (attempt != null) {
                bound = attempt
                break
            } else {
                appendLog("Port $port busy, trying next…")
            }
        }
        boundLatch.countDown()
        if (bound == null) {
            appendLog("ERROR: Could not bind TLS port")
            return
        }
        appendLog("TLS server listening on 0.0.0.0:$listenPort")
        serverSocket = bound
        while (running.get() && !bound.isClosed) {
            val client = try {
                bound.accept() as SSLSocket
            } catch (e: Exception) {
                if (!running.get() || bound.isClosed) break
                appendLog("Accept error: ${e.message}")
                Thread.sleep(50L)
                continue
            }
            Thread({ handleClient(client) }, "andropc-tls-conn").apply { isDaemon = true; start() }
        }
    }

    private fun handleClient(socket: SSLSocket) {
        val peerIp = socket.inetAddress?.hostAddress ?: ""
        socket.use { s ->
            try {
                s.soTimeout = 60_000
                s.startHandshake()
                appendLog("Incoming TLS (${s.session.protocol}) from $peerIp")
                val input = DataInputStream(BufferedInputStream(s.inputStream))
                val out = BufferedOutputStream(s.outputStream)
                val nonceHex = CryptoIdentity.randomHex32()

                FrameCodec.writeFrame(
                    out,
                    JSONObject().apply {
                        put("type", "CHALLENGE")
                        put("protocol", ProtocolConstants.PROTOCOL_VERSION)
                        put("deviceId", identity.deviceId)
                        put("deviceName", store.config.deviceName)
                        put("platform", "windows")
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
                                    put("deviceName", store.config.deviceName)
                                    put("platform", "windows")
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
            } catch (e: Exception) {
                appendLog("Connection from $peerIp error: ${e.javaClass.simpleName}: ${e.message}")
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
                put("message", "Pairing mode is closed on this PC.")
            })
            return null
        }
        val clientId = req.optString("deviceId", "").trim()
        val clientName = req.optString("deviceName", "Android Device").trim().take(64)
        val clientPlatform = req.optString("platform", "android").trim().take(24)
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
            appendLog("Pairing failed for $clientName ($peerIp): $msg")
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
            autoAccept = !store.config.askBeforeAccept,
        )
        store.upsertDevice(dev)
        closePairing()
        appendLog("Paired & verified with $clientName ($peerIp)")

        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "PAIR_OK")
            put("deviceId", identity.deviceId)
            put("deviceName", store.config.deviceName)
            put("platform", "windows")
            put("certSha256", identity.certSha256)
            put("serverRandom", serverRand)
        })
        onPaired(dev)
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
            appendLog("Auth rejected for ${dev.deviceName} ($peerIp)")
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
        Snapshot.withMutableSnapshot { latestClipboardBanner = dev.deviceName to text }
        appendLog("Clipboard snippet received from ${dev.deviceName} (${text.length} chars)")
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

        val baseDir = File(store.config.downloadDir).apply { mkdirs() }
        if (totalBytes > baseDir.usableSpace) {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "TRANSFER_DECLINE"); put("transferId", transferId); put("reason", "Not enough disk space")
            })
            return
        }

        if (!dev.autoAccept) {
            val deferred = CompletableDeferred<Boolean>()
            val pending = IncomingOffer(transferId, dev, filesArr.length(), totalBytes, firstFileName, deferred)
            Snapshot.withMutableSnapshot { pendingOffers = pendingOffers + pending }
            emitProgress(TransferProgress(transferId, "receiving", dev.deviceName, "Waiting for approval…", 0, filesArr.length(), 0L, totalBytes, 0.0, "pending_approval"), force = true)
            onIncomingOfferNotify(pending)
            val accepted = runCatching {
                runBlocking { withTimeout(120_000L) { deferred.await() } }
            }.getOrDefault(false)
            Snapshot.withMutableSnapshot { pendingOffers = pendingOffers.filterNot { it.transferId == transferId } }
            if (!accepted) {
                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "TRANSFER_DECLINE"); put("transferId", transferId); put("reason", "Declined by user")
                })
                emitProgress(TransferProgress(transferId, "receiving", dev.deviceName, "", 0, filesArr.length(), 0L, totalBytes, 0.0, "cancelled", "Declined"), force = true)
                return
            }
        }

        FrameCodec.writeFrame(out, JSONObject().apply {
            put("type", "TRANSFER_ACCEPT"); put("transferId", transferId)
        })

        var bytesDoneTotal = 0L
        val startNs = System.nanoTime()
        var filesOk = 0
        var activePart: File? = null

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
                val destFile = SecurityUtils.resolveUniqueDestination(baseDir, segments)
                val partFile = File(destFile.parentFile, ".${destFile.name}.${UUID.randomUUID().toString().take(8)}.andropc_part")
                activePart = partFile

                val hasher = MessageDigest.getInstance("SHA-256")
                var receivedFile = 0L
                var expectedSha = ""

                BufferedOutputStream(FileOutputStream(partFile)).use { fileOut ->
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
                                        transferId, "receiving", dev.deviceName, destFile.name,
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
                    partFile.delete()
                    activePart = null
                    FrameCodec.writeFrame(out, JSONObject().apply {
                        put("type", "FILE_ACK"); put("transferId", transferId); put("index", i); put("ok", false); put("error", "SHA-256 mismatch")
                    })
                    throw IOException("SHA-256 verification failed")
                }

                Files.move(partFile.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                activePart = null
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
                        title = destFile.name,
                        detail = "${SecurityUtils.formatBytes(fileSize)} · SHA-256 verified",
                        path = destFile.absolutePath,
                    )
                )
            }

            val done = FrameCodec.readFrame(input)
            if (done.header.optString("type") != "TRANSFER_DONE") throw ProtocolException("Expected TRANSFER_DONE")
            val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.05)
            appendLog("Received $filesOk file(s) from ${dev.deviceName}")
            val finalProg = TransferProgress(
                transferId, "receiving", dev.deviceName, "$filesOk file(s) saved",
                filesArr.length(), filesArr.length(), totalBytes, totalBytes,
                bytesDoneTotal / elapsedSec, "completed"
            )
            emitProgress(finalProg, force = true)
            onTransferCompletedNotify(finalProg)
        } catch (e: Exception) {
            activePart?.delete()
            appendLog("Receive failed: ${e.message}")
            emitProgress(
                TransferProgress(
                    transferId, "receiving", dev.deviceName, "", filesOk, filesArr.length(),
                    bytesDoneTotal, totalBytes, 0.0, "failed", e.message ?: "Transfer failed"
                ),
                force = true,
            )
        } finally {
            cancelledIds.remove(transferId)
        }
    }

    // ------------------------------------------------------------------
    // Client operations
    // ------------------------------------------------------------------

    suspend fun pairManual(
        ip: String,
        port: Int,
        expectedCert: String?,
        pinProvider: suspend (peerName: String, safetyCode: String) -> String?,
    ): TrustedDevice = withContext(Dispatchers.IO) {
        appendLog("Connecting TLS to $ip:$port…")
        val ctx = CryptoIdentity.createPinnedClientSslContext()
        val socket = (ctx.socketFactory.createSocket() as SSLSocket)
        socket.connect(InetSocketAddress(ip, port), 4_000)
        socket.soTimeout = 20_000
        socket.use { s ->
            s.startHandshake()
            val peerCertSha = FrameCodec.peerCertSha256(s).lowercase()
            if (expectedCert != null && peerCertSha != expectedCert.lowercase()) {
                throw ProtocolException("SECURITY ALERT: Certificate fingerprint does not match discovery!")
            }
            val input = DataInputStream(BufferedInputStream(s.inputStream))
            val out = BufferedOutputStream(s.outputStream)

            val challenge = FrameCodec.readFrame(input).header
            if (challenge.optString("type") != "CHALLENGE") throw ProtocolException("Missing CHALLENGE")
            if (challenge.optString("certSha256", "").lowercase() != peerCertSha) {
                throw ProtocolException("Certificate mismatch in CHALLENGE")
            }
            val nonceHex = challenge.optString("nonce", "")
            val peerName = challenge.optString("deviceName", "Android Device").take(64)

            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "PAIR_REQ")
                put("deviceId", identity.deviceId)
                put("deviceName", store.config.deviceName)
                put("platform", "windows")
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
            val pin = runBlocking { pinProvider(peerName, safetyCode) }?.trim() ?: throw IOException("Pairing cancelled")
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
                platform = okHdr.optString("platform", "android").take(24),
                certSha256 = peerCertSha,
                sharedKeyHex = sharedKey,
                lastIp = ip,
                lastPort = port,
                autoAccept = !store.config.askBeforeAccept,
            )
            store.upsertDevice(dev)
            appendLog("Paired & verified with ${dev.deviceName} ($ip:$port)")
            onPaired(dev)
            dev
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
            put("deviceName", store.config.deviceName)
            put("platform", "windows")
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
                throw IOException("Phone rejected clipboard text")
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
            appendLog("Sent clipboard snippet to ${device.deviceName}")
        }
    }

    suspend fun sendFiles(device: TrustedDevice, items: List<StagedFile>) = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext
        activeSendCancel.set(false)
        val transferId = UUID.randomUUID().toString()
        val totalBytes = items.sumOf { it.size }
        emitProgress(TransferProgress(transferId, "sending", device.deviceName, "Connecting securely…", 0, items.size, 0L, totalBytes, 0.0, "active"), force = true)

        var bytesSentTotal = 0L
        val startNs = System.nanoTime()
        try {
            val (sock, input, out) = openAuthenticatedClient(device)
            sock.use {
                val filesArr = JSONArray()
                items.forEachIndexed { idx, sf ->
                    filesArr.put(JSONObject().apply {
                        put("index", idx)
                        put("name", sf.name)
                        put("relPath", sf.relPath)
                        put("size", sf.size)
                    })
                }
                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "TRANSFER_OFFER")
                    put("transferId", transferId)
                    put("files", filesArr)
                })
                emitProgress(TransferProgress(transferId, "sending", device.deviceName, "Waiting for phone to accept…", 0, items.size, 0L, totalBytes, 0.0, "pending_approval"), force = true)

                val decision = FrameCodec.readFrame(input).header
                if (decision.optString("type") == "TRANSFER_DECLINE") {
                    throw IOException(decision.optString("reason", "Declined by phone"))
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
                    FileInputStream(sf.file).use { stream ->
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
                    }

                    FrameCodec.writeFrame(out, JSONObject().apply {
                        put("type", "FILE_END")
                        put("transferId", transferId)
                        put("index", idx)
                        put("sha256", hasher.digest().toHexLower())
                    })
                    val ack = FrameCodec.readFrame(input).header
                    if (ack.optString("type") != "FILE_ACK" || !ack.optBoolean("ok", false)) {
                        throw IOException(ack.optString("error", "Phone rejected ${sf.name}"))
                    }
                    store.addHistory(
                        HistoryEntry(
                            entryId = "$transferId-$idx",
                            direction = "sent",
                            kind = "file",
                            peerName = device.deviceName,
                            title = sf.name,
                            detail = "${SecurityUtils.formatBytes(sf.size)} · SHA-256 verified",
                            path = sf.file.absolutePath,
                        )
                    )
                }

                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "TRANSFER_DONE"); put("transferId", transferId); put("filesOk", items.size)
                })
                val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.05)
                appendLog("Sent ${items.size} file(s) to ${device.deviceName}")
                emitProgress(
                    TransferProgress(
                        transferId, "sending", device.deviceName, "Sent ${items.size} file(s)",
                        items.size, items.size, totalBytes, totalBytes,
                        bytesSentTotal / elapsedSec, "completed"
                    ),
                    force = true,
                )
            }
        } catch (e: Exception) {
            appendLog("Send failed: ${e.message}")
            emitProgress(
                TransferProgress(
                    transferId, "sending", device.deviceName, "", 0, items.size,
                    bytesSentTotal, totalBytes, 0.0,
                    if (activeSendCancel.get()) "cancelled" else "failed",
                    e.message ?: "Send failed"
                ),
                force = true,
            )
            throw e
        }
    }

    suspend fun searchPhone(
        device: TrustedDevice,
        query: String,
        maxResults: Int = 60,
    ): Pair<String, List<RemoteSearchResult>> = withContext(Dispatchers.IO) {
        val clean = query.trim().take(120)
        if (clean.isEmpty()) throw IOException("Enter a search keyword.")
        val requestId = UUID.randomUUID().toString()
        val (sock, input, out) = openAuthenticatedClient(device)
        sock.use {
            FrameCodec.writeFrame(out, JSONObject().apply {
                put("type", "SEARCH_REQ")
                put("requestId", requestId)
                put("query", clean)
                put("maxResults", maxResults.coerceIn(1, 100))
            })
            val resp = FrameCodec.readFrame(input).header
            if (resp.optString("type") != "SEARCH_RESP") {
                throw ProtocolException("Unexpected response to SEARCH_REQ")
            }
            if (!resp.optBoolean("ok", false)) {
                throw IOException(resp.optString("error", "Search denied by phone"))
            }
            val scopeLabel = resp.optString("scopeLabel", "Phone")
            val arr = resp.optJSONArray("results") ?: JSONArray()
            val outList = mutableListOf<RemoteSearchResult>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val token = o.optString("token", "")
                if (token.isEmpty()) continue
                outList.add(
                    RemoteSearchResult(
                        token = token,
                        name = o.optString("name", "file"),
                        relPath = o.optString("relPath", o.optString("name", "file")),
                        size = o.optLong("size", 0L).coerceAtLeast(0L),
                        modifiedMs = o.optLong("modifiedMs", 0L),
                        mime = o.optString("mime", "application/octet-stream"),
                    )
                )
            }
            appendLog("Phone search '$clean' on ${device.deviceName}: ${outList.size} result(s)")
            scopeLabel to outList
        }
    }

    suspend fun pullFilesFromPhone(
        device: TrustedDevice,
        items: List<RemoteSearchResult>,
    ) = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext
        val requestId = UUID.randomUUID().toString()
        val transferId = UUID.randomUUID().toString()
        val totalBytes = items.sumOf { it.size }
        val baseDir = File(store.config.downloadDir).apply { mkdirs() }
        if (totalBytes > baseDir.usableSpace) {
            throw IOException("Not enough disk space in ${baseDir.absolutePath}")
        }

        cancelledIds.remove(transferId)
        emitProgress(
            TransferProgress(
                transferId, "receiving", device.deviceName, "Waiting for phone permission…",
                0, items.size, 0L, totalBytes, 0.0, "pending_approval"
            ),
            force = true,
        )

        var bytesDoneTotal = 0L
        val startNs = System.nanoTime()
        var filesOk = 0
        var activePart: File? = null

        try {
            val (sock, input, out) = openAuthenticatedClient(device)
            sock.use {
                val tokensArr = JSONArray().apply {
                    items.forEach { put(it.token) }
                }
                FrameCodec.writeFrame(out, JSONObject().apply {
                    put("type", "PULL_REQ")
                    put("requestId", requestId)
                    put("transferId", transferId)
                    put("tokens", tokensArr)
                })

                val resp = FrameCodec.readFrame(input).header
                if (resp.optString("type") == "PULL_DENIED") {
                    throw IOException(resp.optString("reason", "Download denied on phone"))
                }
                if (resp.optString("type") != "PULL_ACCEPT") {
                    throw ProtocolException("Unexpected response to PULL_REQ")
                }

                val filesArr = resp.optJSONArray("files") ?: JSONArray()
                val fileCount = filesArr.length().coerceAtLeast(1)

                for (i in 0 until fileCount) {
                    val meta = FrameCodec.readFrame(input)
                    if (meta.header.optString("type") == "TRANSFER_CANCEL") throw IOException("Cancelled by phone")
                    if (meta.header.optString("type") != "FILE_META") throw ProtocolException("Expected FILE_META")

                    val rawName = meta.header.optString("name", "file")
                    val rawRel = if (meta.header.has("relPath") && !meta.header.isNull("relPath")) meta.header.optString("relPath") else null
                    val fileSize = meta.header.optLong("size", 0L)
                    if (fileSize < 0L) throw ProtocolException("Negative file size")

                    val segments = SecurityUtils.sanitizeRelativeSegments(rawRel, rawName)
                    val destFile = SecurityUtils.resolveUniqueDestination(baseDir, segments)
                    val partFile = File(destFile.parentFile, ".${destFile.name}.${UUID.randomUUID().toString().take(8)}.andropc_part")
                    activePart = partFile

                    val hasher = MessageDigest.getInstance("SHA-256")
                    var receivedFile = 0L
                    var expectedSha = ""

                    BufferedOutputStream(FileOutputStream(partFile)).use { fileOut ->
                        while (true) {
                            if (cancelledIds.contains(transferId)) {
                                FrameCodec.writeFrame(out, JSONObject().apply {
                                    put("type", "TRANSFER_CANCEL"); put("transferId", transferId); put("reason", "Cancelled")
                                })
                                throw IOException("Cancelled by PC")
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
                                            transferId, "receiving", device.deviceName, destFile.name,
                                            i + 1, fileCount, bytesDoneTotal, totalBytes,
                                            bytesDoneTotal / elapsedSec, "active"
                                        )
                                    )
                                }
                                "FILE_END" -> {
                                    expectedSha = frame.header.optString("sha256", "").lowercase()
                                    break
                                }
                                "TRANSFER_CANCEL" -> throw IOException("Cancelled by phone")
                                else -> throw ProtocolException("Unexpected frame")
                            }
                        }
                    }

                    val actualSha = hasher.digest().toHexLower()
                    if (receivedFile != fileSize || actualSha != expectedSha) {
                        partFile.delete()
                        activePart = null
                        FrameCodec.writeFrame(out, JSONObject().apply {
                            put("type", "FILE_ACK"); put("transferId", transferId); put("index", i); put("ok", false); put("error", "SHA-256 mismatch")
                        })
                        throw IOException("SHA-256 verification failed")
                    }

                    Files.move(partFile.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    activePart = null
                    filesOk++
                    FrameCodec.writeFrame(out, JSONObject().apply {
                        put("type", "FILE_ACK"); put("transferId", transferId); put("index", i); put("ok", true)
                    })
                    store.addHistory(
                        HistoryEntry(
                            entryId = "$transferId-$i",
                            direction = "received",
                            kind = "file",
                            peerName = device.deviceName,
                            title = destFile.name,
                            detail = "${SecurityUtils.formatBytes(fileSize)} · Pulled & verified",
                            path = destFile.absolutePath,
                        )
                    )
                }

                val done = FrameCodec.readFrame(input)
                if (done.header.optString("type") != "TRANSFER_DONE") throw ProtocolException("Expected TRANSFER_DONE")
                val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.05)
                appendLog("Downloaded $filesOk file(s) from ${device.deviceName}")
                val finalProg = TransferProgress(
                    transferId, "receiving", device.deviceName, "$filesOk file(s) saved",
                    fileCount, fileCount, totalBytes, totalBytes,
                    bytesDoneTotal / elapsedSec, "completed"
                )
                emitProgress(finalProg, force = true)
                onTransferCompletedNotify(finalProg)
            }
        } catch (e: Exception) {
            activePart?.delete()
            val isCancel = cancelledIds.contains(transferId) || e.message?.contains("Cancelled", true) == true
            appendLog("Pull failed: ${e.message}")
            emitProgress(
                TransferProgress(
                    transferId, "receiving", device.deviceName, "", filesOk, items.size,
                    bytesDoneTotal, totalBytes, 0.0,
                    if (isCancel) "cancelled" else "failed",
                    e.message ?: "Download failed"
                ),
                force = true,
            )
            throw e
        } finally {
            cancelledIds.remove(transferId)
        }
    }

    fun testLocalTls(): String {
        val ctx = CryptoIdentity.createPinnedClientSslContext()
        val s = (ctx.socketFactory.createSocket() as SSLSocket)
        s.connect(InetSocketAddress("127.0.0.1", listenPort), 3_000)
        s.use { sock ->
            sock.startHandshake()
            val line = "Loopback TLS self-test OK: ${sock.session.protocol} (${sock.session.cipherSuite}) on 127.0.0.1:$listenPort"
            appendLog(line)
            return line
        }
    }

    companion object {
        fun expandPaths(files: List<File>): List<StagedFile> {
            val out = mutableListOf<StagedFile>()
            val seen = HashSet<File>()
            for (f in files) {
                val c = f.canonicalFile
                if (!c.exists()) continue
                if (c.isFile) {
                    if (seen.add(c)) out.add(StagedFile(c, c.name, c.name, c.length()))
                } else if (c.isDirectory) {
                    val rootName = c.name
                    c.walkTopDown().filter { it.isFile }.forEach { child ->
                        val cc = child.canonicalFile
                        if (seen.add(cc)) {
                            val rel = "$rootName/${child.relativeTo(c).invariantSeparatorsPath}"
                            out.add(StagedFile(cc, cc.name, rel, cc.length()))
                        }
                    }
                }
            }
            return out
        }
    }
}
