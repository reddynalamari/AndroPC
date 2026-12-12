package com.andropc.desktop.data

import java.io.File
import java.security.MessageDigest
import java.util.Locale

class PathSecurityException(message: String) : IllegalArgumentException(message)

object SecurityUtils {
    private val WINDOWS_RESERVED = setOf(
        "CON", "PRN", "AUX", "NUL",
        *(1..9).map { "COM$it" }.toTypedArray(),
        *(1..9).map { "LPT$it" }.toTypedArray(),
    )
    private val INVALID_CHARS = Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]")

    fun sanitizeFilename(rawName: String): String {
        var name = rawName.trim().replace("\u0000", "")
        if (name.contains('/') || name.contains('\\')) {
            name = name.replace('\\', '/').substringAfterLast('/').trim()
        }
        name = INVALID_CHARS.replace(name, "_").trim { it == '.' || it == ' ' }
        if (name.isEmpty() || name == "." || name == "..") {
            throw PathSecurityException("Unsafe filename: $rawName")
        }
        val stem = name.substringBefore('.').uppercase(Locale.US)
        if (stem in WINDOWS_RESERVED) {
            name = "_$name"
        }
        if (name.length > 200) {
            val dot = name.lastIndexOf('.')
            if (dot > 0 && name.length - dot - 1 <= 16) {
                val ext = name.substring(dot + 1)
                name = "${name.substring(0, 200 - ext.length - 1)}.$ext"
            } else {
                name = name.take(200)
            }
        }
        return name
    }

    fun sanitizeRelativeSegments(rawRelPath: String?, fallbackName: String): List<String> {
        if (rawRelPath.isNullOrBlank()) return listOf(sanitizeFilename(fallbackName))
        val normalized = rawRelPath.replace('\\', '/').trim()
        if (normalized.startsWith("/") || (normalized.length >= 2 && normalized[1] == ':')) {
            throw PathSecurityException("Absolute path rejected: $rawRelPath")
        }
        val parts = mutableListOf<String>()
        for (segment in normalized.split('/')) {
            if (segment.isEmpty() || segment == ".") continue
            if (segment == "..") throw PathSecurityException("Path traversal rejected: $rawRelPath")
            parts.add(sanitizeFilename(segment))
        }
        if (parts.isEmpty()) return listOf(sanitizeFilename(fallbackName))
        if (parts.size > 16) throw PathSecurityException("Folder depth exceeds limit (16)")
        return parts
    }

    fun resolveUniqueDestination(baseDir: File, segments: List<String>): File {
        val baseCanonical = baseDir.canonicalFile
        var target = baseCanonical
        for (seg in segments) {
            target = File(target, seg)
        }
        val targetCanonical = target.canonicalFile
        if (targetCanonical != baseCanonical && !targetCanonical.path.startsWith(baseCanonical.path + File.separator)) {
            throw PathSecurityException("Destination escapes base directory: $targetCanonical")
        }
        targetCanonical.parentFile?.mkdirs()
        if (!targetCanonical.exists()) return targetCanonical

        val name = targetCanonical.name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val parent = targetCanonical.parentFile
        for (idx in 1..9999) {
            val cand = File(parent, "$stem ($idx)$ext")
            if (!cand.exists()) return cand
        }
        throw PathSecurityException("Too many filename collisions")
    }

    fun formatBytes(size: Long): String {
        if (size < 1024L) return "$size B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = size.toDouble()
        for (u in units) {
            v /= 1024.0
            if (v < 1024.0 || u == units.last()) {
                return if (v < 100.0) String.format(Locale.US, "%.1f %s", v, u)
                else String.format(Locale.US, "%.0f %s", v, u)
            }
        }
        return "$size B"
    }
}

fun ByteArray.toHexLower(): String {
    val hex = CharArray(size * 2)
    val digits = "0123456789abcdef"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        hex[i * 2] = digits[v ushr 4]
        hex[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(hex)
}

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Odd hex length" }
    val out = ByteArray(length / 2)
    for (i in out.indices) {
        val hi = Character.digit(this[i * 2], 16)
        val lo = Character.digit(this[i * 2 + 1], 16)
        require(hi >= 0 && lo >= 0) { "Invalid hex character" }
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

class PairingRateLimiter(
    private val maxAttempts: Int = 5,
    private val lockoutMs: Long = 60_000L,
) {
    private val failures = ArrayDeque<Long>()
    private var lockedUntil = 0L

    @Synchronized
    fun lockedSecondsRemaining(nowMs: Long = System.currentTimeMillis()): Int {
        if (nowMs < lockedUntil) {
            return ((lockedUntil - nowMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        }
        return 0
    }

    @Synchronized
    fun recordFailure(nowMs: Long = System.currentTimeMillis()): Int {
        while (failures.isNotEmpty() && nowMs - failures.first() > lockoutMs) {
            failures.removeFirst()
        }
        failures.addLast(nowMs)
        if (failures.size >= maxAttempts) {
            lockedUntil = nowMs + lockoutMs
            failures.clear()
            return (lockoutMs / 1000L).toInt()
        }
        return 0
    }

    @Synchronized
    fun reset() {
        failures.clear()
        lockedUntil = 0L
    }
}
