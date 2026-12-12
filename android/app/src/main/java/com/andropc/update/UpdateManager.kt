package com.andropc.update

import android.app.DownloadManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.andropc.AndroPCApp
import com.andropc.data.toHexLower
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

const val UPDATE_OWNER = "reddynalamari"
const val UPDATE_REPO = "AndroPC"
const val RELEASE_WORKFLOW_URL = "https://github.com/$UPDATE_OWNER/$UPDATE_REPO/actions/workflows/release.yml"

data class ReleaseInfo(
    val tag: String,
    val title: String,
    val notes: String,
    val publishedAt: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val sha256: String?,
    val sumsUrl: String?,
)

sealed interface UpdateStatus {
    data object Idle : UpdateStatus
    data object Checking : UpdateStatus
    data object UpToDate : UpdateStatus
    data class Available(val release: ReleaseInfo) : UpdateStatus
    data class Downloading(val release: ReleaseInfo, val progress: Float) : UpdateStatus
    data class Installing(val release: ReleaseInfo) : UpdateStatus
    data class NeedsPermission(val release: ReleaseInfo) : UpdateStatus
    data class Error(val message: String) : UpdateStatus
}

class UpdateManager(private val app: AndroPCApp) {
    private val ctx: Context = app.applicationContext
    private val settings get() = app.settings

    var status: UpdateStatus by mutableStateOf(UpdateStatus.Idle)
        private set

    var releases: List<ReleaseInfo> by mutableStateOf(emptyList())
        private set

    var prompt: ReleaseInfo? by mutableStateOf(null)

    val installedName: String
        get() = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "0"

    fun isNewer(tag: String) = compareVersions(tag, installedName) > 0
    fun isSame(tag: String) = compareVersions(tag, installedName) == 0

    fun checkOnLaunch() {
        if (!settings.updateAuto) return
        val last = settings.updateLastCheck.toLongOrNull() ?: 0L
        if (System.currentTimeMillis() - last < SIX_HOURS) return
        check(manual = false)
    }

    fun check(manual: Boolean) {
        if (status is UpdateStatus.Checking || status is UpdateStatus.Downloading || status is UpdateStatus.Installing) return
        status = UpdateStatus.Checking
        app.appScope.launch {
            try {
                val list = withContext(Dispatchers.IO) { fetchReleases() }
                releases = list
                settings.updateLastCheck = System.currentTimeMillis().toString()
                val latest = list.firstOrNull()
                if (latest != null && isNewer(latest.tag)) {
                    status = UpdateStatus.Available(latest)
                    if (manual || settings.updateSkip != latest.tag) prompt = latest
                } else {
                    status = UpdateStatus.UpToDate
                }
            } catch (e: Exception) {
                status = UpdateStatus.Error(e.message ?: "Could not check for updates")
            }
        }
    }

    fun skip(release: ReleaseInfo) {
        settings.updateSkip = release.tag
        prompt = null
    }

    fun install(release: ReleaseInfo) {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            status = UpdateStatus.NeedsPermission(release)
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return
        }
        status = UpdateStatus.Downloading(release, 0f)
        app.appScope.launch {
            try {
                val file = withContext(Dispatchers.IO) { download(release) }
                status = UpdateStatus.Installing(release)
                withContext(Dispatchers.IO) { commit(file) }
            } catch (e: Exception) {
                status = UpdateStatus.Error(e.message ?: "Update failed")
            }
        }
    }

    fun downloadToDownloads(release: ReleaseInfo) {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(release.apkUrl))
            .setTitle(release.apkName)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, release.apkName)
        dm.enqueue(request)
    }

    fun uninstallSelf() {
        ctx.startActivity(
            Intent(Intent.ACTION_DELETE, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    fun onInstallSucceeded() {
        prompt = null
        status = UpdateStatus.Idle
    }

    fun onInstallFailed(code: Int, message: String?) {
        val text = when {
            code == PackageInstaller.STATUS_FAILURE_ABORTED -> "Install cancelled"
            code == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE || message?.contains("UPDATE_INCOMPATIBLE", true) == true ->
                "Signing key mismatch. Back up settings, uninstall once, then install from GitHub Releases."
            else -> message?.ifBlank { null } ?: "Install failed ($code)"
        }
        status = UpdateStatus.Error(text)
    }

    private fun fetchReleases(): List<ReleaseInfo> {
        val conn = (URL("https://api.github.com/repos/$UPDATE_OWNER/$UPDATE_REPO/releases?per_page=15").openConnection() as HttpURLConnection).apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "AndroPC-Android/$installedName")
            connectTimeout = 10_000
            readTimeout = 15_000
        }
        val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val arr = JSONArray(body)
        val out = mutableListOf<ReleaseInfo>()
        for (i in 0 until arr.length()) {
            val rel = arr.getJSONObject(i)
            if (rel.optBoolean("draft") || rel.optBoolean("prerelease")) continue
            val assets = rel.optJSONArray("assets") ?: continue
            var apkName: String? = null
            var apkUrl: String? = null
            var apkSize = 0L
            var apkDigest: String? = null
            var sumsUrl: String? = null

            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                val name = a.optString("name", "")
                if (name.endsWith(".apk", ignoreCase = true) && apkUrl == null) {
                    apkName = name
                    apkUrl = a.optString("browser_download_url")
                    apkSize = a.optLong("size", 0L)
                    val d = a.optString("digest", "")
                    if (d.startsWith("sha256:")) apkDigest = d.removePrefix("sha256:").lowercase()
                } else if (name == "SHA256SUMS.txt") {
                    sumsUrl = a.optString("browser_download_url")
                }
            }
            if (apkName == null || apkUrl == null) continue
            if (apkDigest == null && sumsUrl != null) {
                apkDigest = fetchSumFor(sumsUrl, apkName)
            }
            out.add(
                ReleaseInfo(
                    tag = rel.optString("tag_name", ""),
                    title = rel.optString("name", "").ifBlank { rel.optString("tag_name", "") },
                    notes = rel.optString("body", ""),
                    publishedAt = rel.optString("published_at", "").take(10),
                    apkName = apkName,
                    apkUrl = apkUrl,
                    apkSize = apkSize,
                    sha256 = apkDigest,
                    sumsUrl = sumsUrl,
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

    private fun download(release: ReleaseInfo): File {
        val expectedSha = release.sha256 ?: throw IOException("Release has no SHA-256 checksum; refusing unverified APK.")
        val dest = File(ctx.cacheDir, "update.apk")
        val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", "AndroPC-Android/$installedName")
            connectTimeout = 15_000
            readTimeout = 60_000
        }
        val hasher = MessageDigest.getInstance("SHA-256")
        val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.apkSize
        var done = 0L
        val buf = ByteArray(65_536)
        conn.inputStream.use { inp ->
            dest.outputStream().use { out ->
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    hasher.update(buf, 0, n)
                    done += n
                    if (total > 0L) {
                        status = UpdateStatus.Downloading(release, (done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
        val actual = hasher.digest().toHexLower()
        if (actual != expectedSha.lowercase()) {
            dest.delete()
            throw IOException("SHA-256 checksum verification failed")
        }
        return dest
    }

    private fun commit(apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = pi.createSession(params)
        pi.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val piIntent = PendingIntent.getBroadcast(
                ctx,
                sessionId,
                Intent(ctx, InstallResultReceiver::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            session.commit(piIntent.intentSender)
        }
    }

    companion object {
        private const val SIX_HOURS = 6L * 60 * 60 * 1000L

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
