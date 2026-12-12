package com.andropc.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.reflect.KProperty

val Accents = listOf(
    "Indigo" to 0xFF6C63FFL,
    "Emerald" to 0xFF00C896L,
    "Sky" to 0xFF0EA5E9L,
    "Amber" to 0xFFF59E0BL,
    "Rose" to 0xFFF43F5EL,
)

class AppSettings(context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val version = MutableStateFlow(0)

    private fun changed() {
        version.value++
    }

    private inner class BoolPref(val key: String, def: Boolean) {
        private val s = mutableStateOf(prefs.getBoolean(key, def))
        operator fun getValue(t: Any?, p: KProperty<*>) = s.value
        operator fun setValue(t: Any?, p: KProperty<*>, v: Boolean) {
            s.value = v
            prefs.edit().putBoolean(key, v).apply()
            changed()
        }
    }

    private inner class IntPref(val key: String, def: Int) {
        private val s = mutableStateOf(prefs.getInt(key, def))
        operator fun getValue(t: Any?, p: KProperty<*>) = s.value
        operator fun setValue(t: Any?, p: KProperty<*>, v: Int) {
            s.value = v
            prefs.edit().putInt(key, v).apply()
            changed()
        }
    }

    private inner class StringPref(val key: String, def: String) {
        private val s = mutableStateOf(prefs.getString(key, def) ?: def)
        operator fun getValue(t: Any?, p: KProperty<*>) = s.value
        operator fun setValue(t: Any?, p: KProperty<*>, v: String) {
            s.value = v
            prefs.edit().putString(key, v).apply()
            changed()
        }
    }

    // Look & feel (matching AirMouse Pro defaults)
    var themeMode by IntPref("theme_mode", 2) // 0 system, 1 dark, 2 AMOLED black, 3 light
    var accent by IntPref("accent", 0)
    var haptics by IntPref("haptic_level", 2)
    var keepAwake by BoolPref("keep_awake", true)

    // Device & security
    var deviceName by StringPref("device_name", Build.MODEL.ifBlank { "Android Phone" })
    var selectedDeviceId by StringPref("selected_device_id", "")
    var askBeforeAccept by BoolPref("ask_before_accept", false)
    var autoCopyClipboard by BoolPref("auto_copy_clipboard", true)

    // Remote phone search (strictly OFF by default; asks confirmation every request)
    var remoteSearchEnabled by BoolPref("remote_search_enabled", false)
    var remoteSearchScope by StringPref("remote_search_scope", "mediastore") // "mediastore" | "folder"
    var remoteSearchTreeUri by StringPref("remote_search_tree_uri", "")
    var remoteSearchTreeLabel by StringPref("remote_search_tree_label", "")

    // Updates
    var updateAuto by BoolPref("update_auto", true)
    var updateLastCheck by StringPref("update_last_check", "0")
    var updateSkip by StringPref("update_skip", "")

    // Guides
    var guideSeen by BoolPref("guide_seen", false)
    var changelogSeen by IntPref("changelog_seen", 0)
}
