package com.andropc.desktop.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.StandardCopyOption

val Accents = listOf(
    "Indigo" to 0xFF6C63FFL,
    "Emerald" to 0xFF00C896L,
    "Sky" to 0xFF0EA5E9L,
    "Amber" to 0xFFF59E0BL,
    "Rose" to 0xFFF43F5EL,
)

data class AppConfig(
    val deviceName: String = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("Windows PC"),
    val downloadDir: String = File(System.getProperty("user.home"), "Downloads${File.separator}AndroPC").absolutePath,
    val themeMode: Int = 2, // 0 system, 1 dark, 2 AMOLED black, 3 light
    val accent: Int = 0,
    val askBeforeAccept: Boolean = false,
    val autoCopyClipboard: Boolean = true,
    val updateAuto: Boolean = true,
    val explorerContextMenu: Boolean = true,
)

data class TrustedDevice(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val certSha256: String,
    val sharedKeyHex: String,
    val lastIp: String,
    val lastPort: Int,
    val pairedAt: Long = System.currentTimeMillis() / 1000L,
    val autoAccept: Boolean = true,
)

data class HistoryEntry(
    val entryId: String,
    val direction: String,
    val kind: String,
    val peerName: String,
    val title: String,
    val detail: String,
    val path: String = "",
    val text: String = "",
    val timestamp: Long = System.currentTimeMillis() / 1000L,
)

class ConfigStore(baseDir: File? = null) {
    val dataDir: File = baseDir ?: defaultDataDir()
    val identityDir: File = File(dataDir, "identity")
    private val configFile = File(dataDir, "config.json")
    private val devicesFile = File(dataDir, "trusted_devices.json")
    private val historyFile = File(dataDir, "history.json")
    private val lock = Any()

    var config: AppConfig by mutableStateOf(loadConfig())
        private set

    var devices: List<TrustedDevice> by mutableStateOf(loadDevices())
        private set

    var history: List<HistoryEntry> by mutableStateOf(loadHistory())
        private set

    init {
        dataDir.mkdirs()
        identityDir.mkdirs()
    }

    fun updateConfig(transform: (AppConfig) -> AppConfig) {
        synchronized(lock) {
            val next = transform(config)
            Snapshot.withMutableSnapshot { config = next }
            saveConfig(next)
        }
    }

    fun getDevice(deviceId: String): TrustedDevice? = synchronized(lock) {
        devices.firstOrNull { it.deviceId == deviceId }
    }

    fun upsertDevice(dev: TrustedDevice) {
        synchronized(lock) {
            val updated = devices.filterNot { it.deviceId == dev.deviceId } + dev
            Snapshot.withMutableSnapshot { devices = updated }
            saveDevices(updated)
        }
    }

    fun removeDevice(deviceId: String) {
        synchronized(lock) {
            val updated = devices.filterNot { it.deviceId == deviceId }
            Snapshot.withMutableSnapshot { devices = updated }
            saveDevices(updated)
        }
    }

    fun clearDevices() {
        synchronized(lock) {
            Snapshot.withMutableSnapshot { devices = emptyList() }
            saveDevices(emptyList())
        }
    }

    fun addHistory(entry: HistoryEntry) {
        synchronized(lock) {
            val updated = (listOf(entry) + history).take(100)
            Snapshot.withMutableSnapshot { history = updated }
            saveHistory(updated)
        }
    }

    fun clearHistory() {
        synchronized(lock) {
            Snapshot.withMutableSnapshot { history = emptyList() }
            saveHistory(emptyList())
        }
    }

    private fun atomicWrite(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        val moved = runCatching {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false)
        if (!moved) {
            runCatching { target.writeText(content, Charsets.UTF_8) }
            runCatching { tmp.delete() }
        }
    }

    private fun loadConfig(): AppConfig = runCatching {
        if (!configFile.exists()) return AppConfig()
        val o = JSONObject(configFile.readText(Charsets.UTF_8))
        val def = AppConfig()
        AppConfig(
            deviceName = o.optString("deviceName", def.deviceName),
            downloadDir = o.optString("downloadDir", def.downloadDir),
            themeMode = o.optInt("themeMode", def.themeMode),
            accent = o.optInt("accent", def.accent),
            askBeforeAccept = o.optBoolean("askBeforeAccept", def.askBeforeAccept),
            autoCopyClipboard = o.optBoolean("autoCopyClipboard", def.autoCopyClipboard),
            updateAuto = o.optBoolean("updateAuto", def.updateAuto),
            explorerContextMenu = o.optBoolean("explorerContextMenu", def.explorerContextMenu),
        )
    }.getOrDefault(AppConfig())

    private fun saveConfig(c: AppConfig) {
        val o = JSONObject().apply {
            put("deviceName", c.deviceName)
            put("downloadDir", c.downloadDir)
            put("themeMode", c.themeMode)
            put("accent", c.accent)
            put("askBeforeAccept", c.askBeforeAccept)
            put("autoCopyClipboard", c.autoCopyClipboard)
            put("updateAuto", c.updateAuto)
            put("explorerContextMenu", c.explorerContextMenu)
        }
        atomicWrite(configFile, o.toString(2))
    }

    private fun loadDevices(): List<TrustedDevice> = runCatching {
        if (!devicesFile.exists()) return emptyList()
        val arr = JSONArray(devicesFile.readText(Charsets.UTF_8))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            TrustedDevice(
                deviceId = o.getString("deviceId"),
                deviceName = o.getString("deviceName"),
                platform = o.optString("platform", "android"),
                certSha256 = o.getString("certSha256"),
                sharedKeyHex = o.getString("sharedKeyHex"),
                lastIp = o.optString("lastIp", ""),
                lastPort = o.optInt("lastPort", 49502),
                pairedAt = o.optLong("pairedAt", 0L),
                autoAccept = o.optBoolean("autoAccept", true),
            )
        }
    }.getOrDefault(emptyList())

    private fun saveDevices(list: List<TrustedDevice>) {
        val arr = JSONArray()
        for (d in list) {
            arr.put(JSONObject().apply {
                put("deviceId", d.deviceId)
                put("deviceName", d.deviceName)
                put("platform", d.platform)
                put("certSha256", d.certSha256)
                put("sharedKeyHex", d.sharedKeyHex)
                put("lastIp", d.lastIp)
                put("lastPort", d.lastPort)
                put("pairedAt", d.pairedAt)
                put("autoAccept", d.autoAccept)
            })
        }
        atomicWrite(devicesFile, arr.toString(2))
    }

    private fun loadHistory(): List<HistoryEntry> = runCatching {
        if (!historyFile.exists()) return emptyList()
        val arr = JSONArray(historyFile.readText(Charsets.UTF_8))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HistoryEntry(
                entryId = o.getString("entryId"),
                direction = o.getString("direction"),
                kind = o.getString("kind"),
                peerName = o.getString("peerName"),
                title = o.getString("title"),
                detail = o.getString("detail"),
                path = o.optString("path", ""),
                text = o.optString("text", ""),
                timestamp = o.optLong("timestamp", 0L),
            )
        }
    }.getOrDefault(emptyList())

    private fun saveHistory(list: List<HistoryEntry>) {
        val arr = JSONArray()
        for (h in list) {
            arr.put(JSONObject().apply {
                put("entryId", h.entryId)
                put("direction", h.direction)
                put("kind", h.kind)
                put("peerName", h.peerName)
                put("title", h.title)
                put("detail", h.detail)
                put("path", h.path)
                put("text", h.text)
                put("timestamp", h.timestamp)
            })
        }
        atomicWrite(historyFile, arr.toString(2))
    }

    companion object {
        fun defaultDataDir(): File {
            val localAppData = System.getenv("LOCALAPPDATA")
            return if (!localAppData.isNullOrBlank()) {
                File(localAppData, "AndroPC")
            } else {
                File(System.getProperty("user.home"), ".local/share/andropc")
            }
        }
    }
}
