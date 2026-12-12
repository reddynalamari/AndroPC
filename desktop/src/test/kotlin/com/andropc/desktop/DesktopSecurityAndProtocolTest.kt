package com.andropc.desktop

import com.andropc.desktop.crypto.CryptoIdentity
import com.andropc.desktop.data.ConfigStore
import com.andropc.desktop.data.PairingRateLimiter
import com.andropc.desktop.data.PathSecurityException
import com.andropc.desktop.data.SecurityUtils
import com.andropc.desktop.net.FrameCodec
import com.andropc.desktop.net.TransferEngine
import com.andropc.desktop.update.UpdateManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopSecurityAndProtocolTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun sanitizeFilenameAndRelativePathBlocksTraversal() {
        assertEquals("_CON", SecurityUtils.sanitizeFilename("CON"))
        assertEquals("_nul.txt", SecurityUtils.sanitizeFilename("nul.txt"))
        val base = tmp.newFolder("dl")
        val dest = SecurityUtils.resolveUniqueDestination(base, listOf("Folder", "report.pdf"))
        dest.writeText("one")
        val second = SecurityUtils.resolveUniqueDestination(base, listOf("Folder", "report.pdf"))
        assertEquals("report (1).pdf", second.name)
    }

    @Test(expected = PathSecurityException::class)
    fun rejectsTraversalSegments() {
        SecurityUtils.sanitizeRelativeSegments("../evil.exe", "fallback.bin")
    }

    @Test
    fun rateLimiterLocksAfterFiveFailures() {
        val rl = PairingRateLimiter(maxAttempts = 5, lockoutMs = 60_000L)
        for (i in 0 until 4) assertEquals(0, rl.recordFailure(1000L + i))
        assertEquals(60, rl.recordFailure(1004L))
        assertTrue(rl.lockedSecondsRemaining(2000L) > 0)
        assertEquals(0, rl.lockedSecondsRemaining(62_000L))
    }

    @Test
    fun endToEndTlsLoopbackPairingAndFileTransfer() {
        val srvDir = tmp.newFolder("srv")
        val srvDl = tmp.newFolder("srv_dl")
        val cliDir = tmp.newFolder("cli")

        val srvStore = ConfigStore(srvDir)
        srvStore.updateConfig { it.copy(deviceName = "WinServer", downloadDir = srvDl.absolutePath, askBeforeAccept = false) }
        val srvId = CryptoIdentity.loadOrCreate(srvStore.identityDir)
        val server = TransferEngine(srvStore, srvId)
        server.startServer(portOverride = 0)

        val cliStore = ConfigStore(cliDir)
        cliStore.updateConfig { it.copy(deviceName = "AndroidSim", askBeforeAccept = false) }
        val cliId = CryptoIdentity.loadOrCreate(cliStore.identityDir)
        val client = TransferEngine(cliStore, cliId)
        try {
            val pin = server.openPairing()
            val qr = FrameCodec.buildQrPayload(listOf("127.0.0.1"), server.listenPort, srvId.deviceId, "WinServer", srvId.certSha256, pin)
            assertTrue(qr.contains(pin))

            val paired = runBlocking {
                client.pairManual("127.0.0.1", server.listenPort, srvId.certSha256) { _, _ -> pin }
            }
            assertEquals(srvId.deviceId, paired.deviceId)
            assertEquals(1, srvStore.devices.size)

            val srcRoot = tmp.newFolder("src")
            val nested = File(srcRoot, "nested").apply { mkdirs() }
            val f1 = File(srcRoot, "hello.txt").apply { writeText("Hello Compose Desktop!") }
            val f2 = File(nested, "data.bin").apply { writeBytes(ByteArray(300_000) { (it % 251).toByte() }) }

            val staged = TransferEngine.expandPaths(listOf(f1, nested))
            runBlocking {
                client.sendFiles(paired, staged)
                client.sendClipboard(paired, "https://github.com/reddynalamari/AndroPC")
            }

            assertEquals("Hello Compose Desktop!", File(srvDl, "hello.txt").readText())
            assertTrue(File(srvDl, "nested/data.bin").readBytes().contentEquals(f2.readBytes()))
            assertEquals("clipboard", srvStore.history.first().kind)
            assertTrue(server.testLocalTls().contains("Loopback TLS self-test OK"))

            // Version compare sanity
            assertTrue(UpdateManager.compareVersions("v0.0.3", "0.0.2") > 0)
            assertFalse(UpdateManager.compareVersions("v0.0.2", "0.0.2") > 0)
        } finally {
            server.stopServer()
        }
    }

    @Test
    fun searchPhoneAndPullFilesOverTlsLoopback() {
        val phoneDir = tmp.newFolder("phone_sim")
        val pcDir = tmp.newFolder("pc_cli")
        val pcDl = tmp.newFolder("pc_dl")

        val phoneId = CryptoIdentity.loadOrCreate(File(phoneDir, "id"))
        val pcStore = ConfigStore(pcDir)
        pcStore.updateConfig { it.copy(deviceName = "TestPC", downloadDir = pcDl.absolutePath) }
        val pcId = CryptoIdentity.loadOrCreate(pcStore.identityDir)
        val pcEngine = TransferEngine(pcStore, pcId)

        val sharedKey = CryptoIdentity.deriveSharedKey("aa".repeat(32), "bb".repeat(32), pcId.certSha256, phoneId.certSha256)
        val sslCtx = CryptoIdentity.createServerSslContext(phoneId)
        val srvSock = sslCtx.serverSocketFactory.createServerSocket(0) as javax.net.ssl.SSLServerSocket
        val port = srvSock.localPort
        val payloadBytes = "Confidential invoice data 2026".toByteArray(Charsets.UTF_8)
        val payloadSha = java.security.MessageDigest.getInstance("SHA-256").digest(payloadBytes)
            .joinToString("") { "%02x".format(it) }

        val serverThread = Thread {
            repeat(2) {
                val client = srvSock.accept() as javax.net.ssl.SSLSocket
                client.use { s ->
                    s.startHandshake()
                    val input = java.io.DataInputStream(java.io.BufferedInputStream(s.inputStream))
                    val out = java.io.BufferedOutputStream(s.outputStream)
                    val nonce = CryptoIdentity.randomHex32()
                    FrameCodec.writeFrame(out, org.json.JSONObject().apply {
                        put("type", "CHALLENGE"); put("deviceId", phoneId.deviceId); put("nonce", nonce); put("certSha256", phoneId.certSha256)
                    })
                    val auth = FrameCodec.readFrame(input).header
                    assertEquals("AUTH", auth.getString("type"))
                    val srvHmac = CryptoIdentity.computeAuthHmac(
                        sharedKey, "andropc-auth-s", nonce, phoneId.deviceId, pcId.deviceId, phoneId.certSha256, pcId.certSha256
                    )
                    FrameCodec.writeFrame(out, org.json.JSONObject().apply {
                        put("type", "AUTH_OK"); put("hmac", srvHmac)
                    })

                    val req = FrameCodec.readFrame(input).header
                    when (req.getString("type")) {
                        "SEARCH_REQ" -> {
                            FrameCodec.writeFrame(out, org.json.JSONObject().apply {
                                put("type", "SEARCH_RESP")
                                put("requestId", req.getString("requestId"))
                                put("ok", true)
                                put("scopeLabel", "Folder: Work")
                                put("results", org.json.JSONArray().put(org.json.JSONObject().apply {
                                    put("token", "tok-123")
                                    put("name", "invoice.txt")
                                    put("relPath", "Work/invoice.txt")
                                    put("size", payloadBytes.size.toLong())
                                    put("modifiedMs", 1700000000000L)
                                    put("mime", "text/plain")
                                }))
                            })
                        }
                        "PULL_REQ" -> {
                            val tid = req.getString("transferId")
                            FrameCodec.writeFrame(out, org.json.JSONObject().apply {
                                put("type", "PULL_ACCEPT")
                                put("requestId", req.getString("requestId"))
                                put("transferId", tid)
                                put("files", org.json.JSONArray().put(org.json.JSONObject().apply {
                                    put("index", 0); put("name", "invoice.txt"); put("relPath", "Work/invoice.txt"); put("size", payloadBytes.size.toLong())
                                }))
                            })
                            FrameCodec.writeFrame(out, org.json.JSONObject().apply {
                                put("type", "FILE_META"); put("transferId", tid); put("index", 0)
                                put("name", "invoice.txt"); put("relPath", "Work/invoice.txt"); put("size", payloadBytes.size.toLong())
                            })
                            FrameCodec.writeFrame(out, org.json.JSONObject().apply {
                                put("type", "FILE_CHUNK"); put("transferId", tid); put("index", 0); put("offset", 0L); put("size", payloadBytes.size)
                            }, payload = payloadBytes, payloadLen = payloadBytes.size)
                            FrameCodec.writeFrame(out, org.json.JSONObject().apply {
                                put("type", "FILE_END"); put("transferId", tid); put("index", 0); put("sha256", payloadSha)
                            })
                            val ack = FrameCodec.readFrame(input).header
                            assertTrue(ack.getBoolean("ok"))
                            FrameCodec.writeFrame(out, org.json.JSONObject().apply {
                                put("type", "TRANSFER_DONE"); put("transferId", tid); put("filesOk", 1)
                            })
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val phoneDev = com.andropc.desktop.data.TrustedDevice(
                deviceId = phoneId.deviceId,
                deviceName = "Xiaomi 17",
                platform = "android",
                certSha256 = phoneId.certSha256,
                sharedKeyHex = sharedKey,
                lastIp = "127.0.0.1",
                lastPort = port,
            )
            val (scope, results) = runBlocking { pcEngine.searchPhone(phoneDev, "invoice") }
            assertEquals("Folder: Work", scope)
            assertEquals(1, results.size)
            assertEquals("tok-123", results[0].token)

            runBlocking { pcEngine.pullFilesFromPhone(phoneDev, results) }
            val saved = File(pcDl, "Work/invoice.txt")
            assertTrue(saved.exists())
            assertEquals("Confidential invoice data 2026", saved.readText())
            serverThread.join(2000)
        } finally {
            runCatching { srvSock.close() }
        }
    }
}
