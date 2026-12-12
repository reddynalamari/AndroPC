package com.andropc.desktop.net

import com.andropc.desktop.data.toHexLower
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.net.ssl.SSLSocket

object AppInfo {
    const val APP_NAME = "AndroPC"
    const val APP_VERSION = "0.1.0"
    const val GITHUB_OWNER = "reddynalamari"
    const val GITHUB_REPO = "AndroPC"
}

object ProtocolConstants {
    const val PROTOCOL_VERSION = 1
    const val DISCOVERY_PORT = 49501
    const val DISCOVERY_MULTICAST = "239.255.77.88"
    const val TRANSFER_PORT = 49502
    const val TRANSFER_PORT_MAX = 49510
    const val CHUNK_SIZE = 262_144
    const val MAX_HEADER_BYTES = 65_536
    const val MAX_CLIPBOARD_BYTES = 1_048_576
    const val PAIRING_TTL_SECONDS = 300
}

class ProtocolException(message: String) : IOException(message)

data class Frame(val header: JSONObject, val payload: ByteArray = ByteArray(0))

object FrameCodec {
    fun writeFrame(
        out: OutputStream,
        header: JSONObject,
        payload: ByteArray? = null,
        payloadLen: Int = payload?.size ?: 0,
    ) {
        val headerBytes = header.toString().toByteArray(StandardCharsets.UTF_8)
        if (headerBytes.size > ProtocolConstants.MAX_HEADER_BYTES) {
            throw ProtocolException("Header exceeds limit (${headerBytes.size})")
        }
        if (payloadLen > ProtocolConstants.CHUNK_SIZE) {
            throw ProtocolException("Payload exceeds chunk limit ($payloadLen)")
        }
        val lenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(headerBytes.size).array()
        out.write(lenBuf)
        out.write(headerBytes)
        if (payload != null && payloadLen > 0) {
            out.write(payload, 0, payloadLen)
        }
        out.flush()
    }

    fun readFrame(input: DataInputStream): Frame {
        val len = input.readInt()
        if (len <= 0 || len > ProtocolConstants.MAX_HEADER_BYTES) {
            throw ProtocolException("Invalid frame header length: $len")
        }
        val hdrBytes = ByteArray(len)
        input.readFully(hdrBytes)
        val header = runCatching {
            JSONObject(String(hdrBytes, StandardCharsets.UTF_8))
        }.getOrElse { throw ProtocolException("Malformed JSON frame: ${it.message}") }

        val type = header.optString("type", "")
        if (type.isEmpty()) throw ProtocolException("Frame missing 'type'")

        if (type == "FILE_CHUNK") {
            val size = header.optInt("size", -1)
            if (size <= 0 || size > ProtocolConstants.CHUNK_SIZE) {
                throw ProtocolException("Invalid FILE_CHUNK size: $size")
            }
            val data = ByteArray(size)
            input.readFully(data)
            return Frame(header, data)
        }
        return Frame(header)
    }

    fun peerCertSha256(socket: SSLSocket): String {
        val certs = socket.session.peerCertificates
        if (certs.isEmpty()) throw ProtocolException("Peer presented no certificate")
        return MessageDigest.getInstance("SHA-256").digest(certs[0].encoded).toHexLower()
    }

    fun buildQrPayload(
        ips: List<String>,
        port: Int,
        deviceId: String,
        deviceName: String,
        certSha256: String,
        pin: String,
    ): String = JSONObject().apply {
        put("proto", "andropc")
        put("v", ProtocolConstants.PROTOCOL_VERSION)
        put("ip", ips.firstOrNull() ?: "")
        put("ips", JSONArray(ips.take(8)))
        put("port", port)
        put("id", deviceId)
        put("name", deviceName)
        put("cert", certSha256)
        put("pin", pin)
    }.toString()
}
