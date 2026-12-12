package com.andropc.data

import android.content.Context
import android.net.Uri
import org.json.JSONObject

object Backup {
    fun exportJson(s: AppSettings): String = JSONObject().apply {
        put("app", "AndroPC")
        put("version", 1)
        put("themeMode", s.themeMode)
        put("accent", s.accent)
        put("haptics", s.haptics)
        put("keepAwake", s.keepAwake)
        put("deviceName", s.deviceName)
        put("askBeforeAccept", s.askBeforeAccept)
        put("autoCopyClipboard", s.autoCopyClipboard)
        put("updateAuto", s.updateAuto)
    }.toString(2)

    fun importJson(s: AppSettings, raw: String): Boolean = runCatching {
        val o = JSONObject(raw)
        if (o.optString("app") != "AndroPC") return false
        if (o.has("themeMode")) s.themeMode = o.getInt("themeMode")
        if (o.has("accent")) s.accent = o.getInt("accent")
        if (o.has("haptics")) s.haptics = o.getInt("haptics")
        if (o.has("keepAwake")) s.keepAwake = o.getBoolean("keepAwake")
        if (o.has("deviceName")) s.deviceName = o.getString("deviceName").take(48)
        if (o.has("askBeforeAccept")) s.askBeforeAccept = o.getBoolean("askBeforeAccept")
        if (o.has("autoCopyClipboard")) s.autoCopyClipboard = o.getBoolean("autoCopyClipboard")
        if (o.has("updateAuto")) s.updateAuto = o.getBoolean("updateAuto")
        true
    }.getOrDefault(false)

    fun writeToUri(ctx: Context, uri: Uri, s: AppSettings): Boolean = runCatching {
        ctx.contentResolver.openOutputStream(uri)?.use { it.write(exportJson(s).toByteArray(Charsets.UTF_8)) } != null
    }.getOrDefault(false)

    fun readFromUri(ctx: Context, uri: Uri, s: AppSettings): Boolean = runCatching {
        val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: return false
        importJson(s, raw)
    }.getOrDefault(false)
}
