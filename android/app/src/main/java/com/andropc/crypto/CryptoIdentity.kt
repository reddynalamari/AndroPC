package com.andropc.crypto

import com.andropc.data.hexToBytes
import com.andropc.data.toHexLower
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class DeviceIdentity(
    val deviceId: String,
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val certSha256: String,
)

object CryptoIdentity {
    private val rng = SecureRandom()

    fun loadOrCreate(identityDir: File, rotate: Boolean = false): DeviceIdentity {
        identityDir.mkdirs()
        val idFile = File(identityDir, "device_id.txt")
        val keyFile = File(identityDir, "key.der")
        val certFile = File(identityDir, "cert.der")

        if (!rotate && idFile.exists() && keyFile.exists() && certFile.exists()) {
            return runCatching {
                val id = idFile.readText(Charsets.UTF_8).trim()
                val kf = KeyFactory.getInstance("EC")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cf = CertificateFactory.getInstance("X.509")
                val cert = cf.generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                val sha = MessageDigest.getInstance("SHA-256").digest(cert.encoded).toHexLower()
                DeviceIdentity(id, priv, cert, sha)
            }.getOrElse { generateAndSave(identityDir, idFile.takeIf { it.exists() }?.readText()?.trim()) }
        }
        return generateAndSave(identityDir, if (rotate) null else idFile.takeIf { it.exists() }?.readText()?.trim())
    }

    private fun generateAndSave(identityDir: File, existingId: String?): DeviceIdentity {
        val deviceId = existingId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = kpg.generateKeyPair()

        val certDer = buildSelfSignedX509(
            commonName = "AndroPC-${deviceId.take(8)}",
            publicKeyDer = kp.public.encoded,
            privateKey = kp.private,
        )
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        val sha = MessageDigest.getInstance("SHA-256").digest(certDer).toHexLower()

        File(identityDir, "device_id.txt").writeText(deviceId, Charsets.UTF_8)
        File(identityDir, "key.der").writeBytes(kp.private.encoded)
        File(identityDir, "cert.der").writeBytes(certDer)
        return DeviceIdentity(deviceId, kp.private, cert, sha)
    }

    fun formatFingerprint(certSha256: String): String {
        val clean = certSha256.uppercase(Locale.US)
        return (0 until minOf(clean.length, 32) step 4).joinToString(" · ") { clean.substring(it, it + 4) }
    }

    fun computeSafetyCode(certAHex: String, certBHex: String): String {
        val pair = listOf(certAHex.lowercase(Locale.US), certBHex.lowercase(Locale.US)).sorted()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${pair[0]}:${pair[1]}".toByteArray(StandardCharsets.UTF_8))
            .toHexLower()
            .uppercase(Locale.US)
        return (0 until 16 step 4).joinToString(" · ") { digest.substring(it, it + 4) }
    }

    fun computePinProof(pin: String, nonceHex: String, clientCertHex: String, serverCertHex: String): String {
        val msg = "andropc-pin-v1:${nonceHex.lowercase(Locale.US)}:${clientCertHex.lowercase(Locale.US)}:${serverCertHex.lowercase(Locale.US)}"
        return hmacSha256(pin.toByteArray(StandardCharsets.UTF_8), msg.toByteArray(StandardCharsets.UTF_8))
    }

    fun verifyPinProof(pin: String, nonceHex: String, clientCertHex: String, serverCertHex: String, proofHex: String): Boolean {
        val expected = computePinProof(pin, nonceHex, clientCertHex, serverCertHex)
        return MessageDigest.isEqual(
            expected.lowercase(Locale.US).toByteArray(StandardCharsets.UTF_8),
            proofHex.lowercase(Locale.US).toByteArray(StandardCharsets.UTF_8),
        )
    }

    fun deriveSharedKey(clientRandHex: String, serverRandHex: String, certAHex: String, certBHex: String): String {
        val pair = listOf(certAHex.lowercase(Locale.US), certBHex.lowercase(Locale.US)).sorted()
        val material = "andropc-key-v1:${clientRandHex.lowercase(Locale.US)}:${serverRandHex.lowercase(Locale.US)}:${pair[0]}:${pair[1]}"
        return MessageDigest.getInstance("SHA-256").digest(material.toByteArray(StandardCharsets.UTF_8)).toHexLower()
    }

    fun computeAuthHmac(
        sharedKeyHex: String,
        roleTag: String,
        nonceHex: String,
        senderId: String,
        peerId: String,
        senderCertHex: String,
        peerCertHex: String,
    ): String {
        val msg = "$roleTag:${nonceHex.lowercase(Locale.US)}:$senderId:$peerId:${senderCertHex.lowercase(Locale.US)}:${peerCertHex.lowercase(Locale.US)}"
        return hmacSha256(sharedKeyHex.hexToBytes(), msg.toByteArray(StandardCharsets.UTF_8))
    }

    fun verifyAuthHmac(
        sharedKeyHex: String,
        roleTag: String,
        nonceHex: String,
        senderId: String,
        peerId: String,
        senderCertHex: String,
        peerCertHex: String,
        candidateHex: String,
    ): Boolean {
        val expected = computeAuthHmac(sharedKeyHex, roleTag, nonceHex, senderId, peerId, senderCertHex, peerCertHex)
        return MessageDigest.isEqual(
            expected.lowercase(Locale.US).toByteArray(StandardCharsets.UTF_8),
            candidateHex.lowercase(Locale.US).toByteArray(StandardCharsets.UTF_8),
        )
    }

    fun generatePairingPin(): String = String.format(Locale.US, "%06d", rng.nextInt(1_000_000))

    fun randomHex32(): String {
        val b = ByteArray(32)
        rng.nextBytes(b)
        return b.toHexLower()
    }

    fun createServerSslContext(identity: DeviceIdentity): SSLContext {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        val pw = CharArray(0)
        ks.setKeyEntry("andropc", identity.privateKey, pw, arrayOf(identity.certificate))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pw) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, rng) }
    }

    /** Creates a TLS client SSLContext; caller verifies peer X.509 DER SHA-256 pin + HMAC immediately after handshake. */
    fun createPinnedClientSslContext(): SSLContext {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                require(chain.isNotEmpty()) { "Peer presented empty certificate chain" }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        return SSLContext.getInstance("TLS").apply { init(null, trustAll, rng) }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data).toHexLower()
    }

    // ---- Minimal ASN.1 DER self-signed ECDSA P-256 X.509 v3 certificate builder ----

    private fun buildSelfSignedX509(
        commonName: String,
        publicKeyDer: ByteArray,
        privateKey: PrivateKey,
    ): ByteArray {
        val serial = BigInteger(120, rng).abs().max(BigInteger.ONE)
        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 86_400_000L)
        val notAfter = Date(nowMs + 3650L * 86_400_000L)

        // OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
        val sigAlg = derSeq(derOid(0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02))
        val name = derSeq(
            derSet(derSeq(derOid(0x55, 0x04, 0x03), derUtf8(commonName))), // CN
            derSet(derSeq(derOid(0x55, 0x04, 0x0A), derUtf8("AndroPC Local"))), // O
        )
        val validity = derSeq(derUtcTime(notBefore), derUtcTime(notAfter))
        // BasicConstraints (OID 2.5.29.19), critical=true, value=SEQUENCE{} (CA=false)
        val basicConstraints = derSeq(
            derOid(0x55, 0x1D, 0x13),
            byteArrayOf(0x01, 0x01, 0xFF.toByte()),
            derOctetString(derSeq()),
        )
        val extensions = derTag(0xA3, derSeq(basicConstraints))

        val tbs = derSeq(
            derTag(0xA0, derInteger(BigInteger.valueOf(2))), // v3
            derInteger(serial),
            sigAlg,
            name,
            validity,
            name,
            publicKeyDer,
            extensions,
        )

        val signer = Signature.getInstance("SHA256withECDSA").apply {
            initSign(privateKey, rng)
            update(tbs)
        }
        val sig = signer.sign()
        return derSeq(tbs, sigAlg, derBitString(sig))
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> { out.write(0x81); out.write(len) }
            else -> { out.write(0x82); out.write(len ushr 8); out.write(len and 0xFF) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (i in items) body.write(i)
        return derTag(0x30, body.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (i in items) body.write(i)
        return derTag(0x31, body.toByteArray())
    }

    private fun derOid(vararg raw: Int): ByteArray =
        derTag(0x06, ByteArray(raw.size) { raw[it].toByte() })

    private fun derInteger(v: BigInteger): ByteArray = derTag(0x02, v.toByteArray())

    private fun derUtf8(s: String): ByteArray = derTag(0x0C, s.toByteArray(StandardCharsets.UTF_8))

    private fun derOctetString(b: ByteArray): ByteArray = derTag(0x04, b)

    private fun derBitString(b: ByteArray): ByteArray {
        val content = ByteArray(b.size + 1)
        content[0] = 0x00 // unused bits
        System.arraycopy(b, 0, content, 1, b.size)
        return derTag(0x03, content)
    }

    private fun derUtcTime(d: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x17, fmt.format(d).toByteArray(StandardCharsets.US_ASCII))
    }
}
