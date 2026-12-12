package com.andropc.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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
    val direction: String, // "sent" | "received"
    val kind: String, // "file" | "clipboard"
    val peerName: String,
    val title: String,
    val detail: String,
    val uriOrPath: String = "",
    val text: String = "",
    val timestamp: Long = System.currentTimeMillis() / 1000L,
)

class TrustedStore(context: Context) {
    private val dir = File(context.filesDir, "store").apply { mkdirs() }
    private val devicesFile = File(dir, "trusted_devices.json")
    private val historyFile = File(dir, "history.json")
    private val lock = Any()

    var devices: List<TrustedDevice> by mutableStateOf(loadDevices())
        private set

    var history: List<HistoryEntry> by mutableStateOf(loadHistory())
        private set

    fun getDevice(deviceId: String): TrustedDevice? = synchronized(lock) {
        devices.firstOrNull { it.deviceId == deviceId }
    }

    fun upsertDevice(dev: TrustedDevice) {
        synchronized(lock) {
            val updated = devices.filterNot { it.deviceId == dev.deviceId } + dev
            devices = updated
            saveDevices(updated)
        }
    }

    fun removeDevice(deviceId: String) {
        synchronized(lock) {
            val updated = devices.filterNot { it.deviceId == deviceId }
            devices = updated
            saveDevices(updated)
        }
    }

    fun clearDevices() {
        synchronized(lock) {
            devices = emptyList()
            saveDevices(emptyList())
        }
    }

    fun addHistory(entry: HistoryEntry) {
        synchronized(lock) {
            val updated = (listOf(entry) + history).take(100)
            history = updated
            saveHistory(updated)
        }
    }

    fun clearHistory() {
        synchronized(lock) {
            history = emptyList()
            saveHistory(emptyList())
        }
    }

    private fun loadDevices(): List<TrustedDevice> = runCatching {
        if (!devicesFile.exists()) return emptyList()
        val arr = JSONArray(devicesFile.readText(Charsets.UTF_8))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            TrustedDevice(
                deviceId = o.getString("deviceId"),
                deviceName = o.getString("deviceName"),
                platform = o.optString("platform", "windows"),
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
        val tmp = File(dir, "trusted_devices.tmp")
        tmp.writeText(arr.toString(2), Charsets.UTF_8)
        tmp.renameTo(devicesFile)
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
                uriOrPath = o.optString("uriOrPath", ""),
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
                put("uriOrPath", h.uriOrPath)
                put("text", h.text)
                put("timestamp", h.timestamp)
            })
        }
        val tmp = File(dir, "history.tmp")
        tmp.writeText(arr.toString(2), Charsets.UTF_8)
        tmp.renameTo(historyFile)
    }
}
