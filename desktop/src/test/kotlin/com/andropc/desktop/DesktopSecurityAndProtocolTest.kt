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
}
