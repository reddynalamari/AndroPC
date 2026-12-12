package com.andropc

import com.andropc.crypto.CryptoIdentity
import com.andropc.data.PairingRateLimiter
import com.andropc.data.PathSecurityException
import com.andropc.data.SecurityUtils
import com.andropc.net.FrameCodec
import com.andropc.update.UpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import org.json.JSONObject

class SecurityAndProtocolTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun sanitizeFilenameBlocksReservedAndControlChars() {
        assertEquals("_CON", SecurityUtils.sanitizeFilename("CON"))
        assertEquals("_nul.txt", SecurityUtils.sanitizeFilename("nul.txt"))
        assertEquals("helloworld.txt", SecurityUtils.sanitizeFilename("hello\u0000world.txt"))
    }

    @Test(expected = PathSecurityException::class)
    fun sanitizeRelativeRejectsTraversal() {
        SecurityUtils.sanitizeRelativeSegments("../secret.txt", "fallback.txt")
    }

    @Test(expected = PathSecurityException::class)
    fun sanitizeRelativeRejectsWindowsDrivePath() {
        SecurityUtils.sanitizeRelativeSegments("C:\\Windows\\cmd.exe", "fallback.txt")
    }

    @Test
    fun identityCertVerifiesAndCryptoMatchesPythonProtocol() {
        val idDir = tmp.newFolder("identity")
        val id1 = CryptoIdentity.loadOrCreate(idDir)
        val id2 = CryptoIdentity.loadOrCreate(idDir)
        assertEquals(id1.deviceId, id2.deviceId)
        assertEquals(id1.certSha256, id2.certSha256)
        id1.certificate.verify(id1.certificate.publicKey)

        val certA = "a".repeat(64)
        val certB = "f".repeat(64)
        assertEquals(CryptoIdentity.computeSafetyCode(certA, certB), CryptoIdentity.computeSafetyCode(certB, certA))

        val pin = CryptoIdentity.generatePairingPin()
        assertEquals(6, pin.length)
        val nonce = "11".repeat(32)
        val proof = CryptoIdentity.computePinProof(pin, nonce, certA, certB)
        assertTrue(CryptoIdentity.verifyPinProof(pin, nonce, certA, certB, proof))
        assertFalse(CryptoIdentity.verifyPinProof("000000".takeIf { pin != "000000" } ?: "999999", nonce, certA, certB, proof))

        val key = CryptoIdentity.deriveSharedKey("aa".repeat(32), "bb".repeat(32), certA, certB)
        val mac = CryptoIdentity.computeAuthHmac(key, "andropc-auth-c", nonce, "c1", "s1", certA, certB)
        assertTrue(CryptoIdentity.verifyAuthHmac(key, "andropc-auth-c", nonce, "c1", "s1", certA, certB, mac))
        assertFalse(CryptoIdentity.verifyAuthHmac(key, "andropc-auth-s", nonce, "c1", "s1", certA, certB, mac))
    }

    @Test
    fun qrPayloadParserValidatesFields() {
        val valid = """{"proto":"andropc","v":1,"ip":"192.168.1.42","ips":["192.168.1.42","10.0.0.5"],"port":49502,"id":"pc-1","name":"MyPC","cert":"${"a".repeat(64)}","pin":"482910"}"""
        val parsed = FrameCodec.parseQrPayload(valid)
        assertNotNull(parsed)
        assertEquals(listOf("192.168.1.42", "10.0.0.5"), parsed!!.ips)
        assertEquals("482910", parsed.pin)

        assertNull(FrameCodec.parseQrPayload("""{"proto":"other","v":1}"""))
        assertNull(FrameCodec.parseQrPayload("""{"proto":"andropc","v":1,"ip":"1.2.3.4","port":49502,"id":"x","cert":"short","pin":"123456"}"""))
    }

    @Test
    fun frameRoundTripPreservesChunkPayload() {
        val buf = ByteArrayOutputStream()
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        FrameCodec.writeFrame(
            buf,
            JSONObject().apply { put("type", "FILE_CHUNK"); put("size", payload.size) },
            payload = payload,
            payloadLen = payload.size,
        )
        val frame = FrameCodec.readFrame(DataInputStream(ByteArrayInputStream(buf.toByteArray())))
        assertEquals("FILE_CHUNK", frame.header.getString("type"))
        assertEquals(5, frame.payload.size)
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
    fun versionCompareWorks() {
        assertTrue(UpdateManager.compareVersions("v0.2.0", "0.1.0") > 0)
        assertEquals(0, UpdateManager.compareVersions("v0.1.0", "0.1.0"))
        assertTrue(UpdateManager.compareVersions("v0.0.9", "0.1.0") < 0)
    }
}
