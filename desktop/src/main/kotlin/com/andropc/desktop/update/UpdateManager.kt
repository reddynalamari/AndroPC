package com.andropc.desktop.update

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.andropc.desktop.data.toHexLower
import com.andropc.desktop.net.AppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class WindowsReleaseInfo(
    val tag: String,
    val title: String,
    val notes: String,
    val publishedAt: String,
    val exeName: String,
    val exeUrl: String,
    val exeSize: Long,
    val sha256: String?,
)

class UpdateManager {
    var statusText: String by mutableStateOf("Installed: v${AppInfo.APP_VERSION}")
        private set

    var availableRelease: WindowsReleaseInfo? by mutableStateOf(null)
        private set

    var busy: Boolean by mutableStateOf(false)
        private set

    var progress: Float by mutableStateOf(0f)
        private set

    suspend fun check(manual: Boolean) {
        if (busy) return
        busy = true
        statusText = "Checking GitHub Releases…"
        try {
            val rels = withContext(Dispatchers.IO) { fetchReleases() }
            val latest = rels.firstOrNull()
            if (latest != null && compareVersions(latest.tag, AppInfo.APP_VERSION) > 0) {
                availableRelease = latest
                statusText = "Update available: ${latest.tag} (${latest.publishedAt})"
            } else {
                availableRelease = null
                statusText = "You're up to date (v${AppInfo.APP_VERSION})"
            }
        } catch (e: Exception) {
            statusText = if (manual) "Update check failed: ${e.message}" else "Installed: v${AppInfo.APP_VERSION}"
        } finally {
            busy = false
        }
    }

    suspend fun downloadAndInstall(release: WindowsReleaseInfo, onReadyToExit: () -> Unit) {
        if (busy) return
        busy = true
        progress = 0f
        statusText = "Downloading ${release.tag}…"
        try {
            val file = withContext(Dispatchers.IO) { downloadAndVerify(release) }
            statusText = "Verified SHA-256. Launching installer…"
            withContext(Dispatchers.IO) {
                ProcessBuilder(file.absolutePath, "--update").start()
            }
            onReadyToExit()
        } catch (e: Exception) {
            statusText = "Update failed: ${e.message}"
        } finally {
            busy = false
        }
    }

    private fun fetchReleases(): List<WindowsReleaseInfo> {
        val url = "https://api.github.com/repos/${AppInfo.GITHUB_OWNER}/${AppInfo.GITHUB_REPO}/releases?per_page=10"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "AndroPC-Windows/${AppInfo.APP_VERSION}")
            connectTimeout = 10_000
            readTimeout = 15_000
        }
        val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val arr = JSONArray(body)
        val out = mutableListOf<WindowsReleaseInfo>()
        for (i in 0 until arr.length()) {
            val rel = arr.getJSONObject(i)
            if (rel.optBoolean("draft") || rel.optBoolean("prerelease")) continue
            val assets = rel.optJSONArray("assets") ?: continue
            var exeName: String? = null
            var exeUrl: String? = null
            var exeSize = 0L
            var sha: String? = null
            var sumsUrl: String? = null

            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                val name = a.optString("name", "")
                if (name.endsWith(".exe", ignoreCase = true) && exeUrl == null) {
                    exeName = name
                    exeUrl = a.optString("browser_download_url")
                    exeSize = a.optLong("size", 0L)
                    val d = a.optString("digest", "")
                    if (d.startsWith("sha256:")) sha = d.removePrefix("sha256:").lowercase()
                } else if (name == "SHA256SUMS.txt") {
                    sumsUrl = a.optString("browser_download_url")
                }
            }
            if (exeName == null || exeUrl == null) continue
            if (sha == null && sumsUrl != null) {
                sha = fetchSumFor(sumsUrl, exeName)
            }
            out.add(
                WindowsReleaseInfo(
                    tag = rel.optString("tag_name", ""),
                    title = rel.optString("name", ""),
                    notes = rel.optString("body", ""),
                    publishedAt = rel.optString("published_at", "").take(10),
                    exeName = exeName,
                    exeUrl = exeUrl,
                    exeSize = exeSize,
                    sha256 = sha,
                )
            )
        }
        return out
    }

    private fun fetchSumFor(sumsUrl: String, fileName: String): String? = runCatching {
        val text = URL(sumsUrl).openStream().use { it.readBytes().toString(Charsets.UTF_8) }
        text.lines().firstNotNullOfOrNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2 && parts[0].length == 64 && parts.last().trimStart('*').endsWith(fileName)) {
                parts[0].lowercase()
            } else null
        }
    }.getOrNull()

    private fun downloadAndVerify(release: WindowsReleaseInfo): File {
        val expected = release.sha256 ?: throw IOException("Missing SHA-256 checksum; refusing unverified update.")
        val dir = File(System.getProperty("java.io.tmpdir"), "AndroPC_Update").apply { mkdirs() }
        val dest = File(dir, release.exeName)
        val conn = (URL(release.exeUrl).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", "AndroPC-Windows/${AppInfo.APP_VERSION}")
            connectTimeout = 15_000
            readTimeout = 60_000
        }
        val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.exeSize
        val hasher = MessageDigest.getInstance("SHA-256")
        var done = 0L
        val buf = ByteArray(131_072)
        conn.inputStream.use { inp ->
            dest.outputStream().use { out ->
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    hasher.update(buf, 0, n)
                    done += n
                    if (total > 0L) progress = (done.toFloat() / total).coerceIn(0f, 1f)
                }
            }
        }
        val actual = hasher.digest().toHexLower()
        if (actual != expected.lowercase()) {
            dest.delete()
            throw IOException("Downloaded EXE failed SHA-256 verification!")
        }
        return dest
    }

    companion object {
        fun compareVersions(a: String, b: String): Int {
            val pa = a.trimStart('v', 'V').split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val pb = b.trimStart('v', 'V').split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val n = maxOf(pa.size, pb.size)
            for (i in 0 until n) {
                val va = pa.getOrElse(i) { 0 }
                val vb = pb.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }
    }
}
