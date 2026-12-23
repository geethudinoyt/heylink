package dev.heylink.app.data

import android.content.Context
import android.os.Build

/** Small wrapper around SharedPreferences for user settings. */
class Settings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("heylink_settings", Context.MODE_PRIVATE)

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, null)?.takeIf { it.isNotBlank() } ?: defaultName()
        set(value) {
            val cleaned = value.trim().take(64).ifEmpty { defaultName() }
            prefs.edit().putString(KEY_DEVICE_NAME, cleaned).apply()
        }

    var autostart: Boolean
        get() = prefs.getBoolean(KEY_AUTOSTART, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTOSTART, value).apply()
        }

    var clipboardSync: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD, true)
        set(value) {
            prefs.edit().putBoolean(KEY_CLIPBOARD, value).apply()
        }

    var allowPairing: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_PAIRING, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ALLOW_PAIRING, value).apply()
        }

    var tcpPort: Int
        get() = prefs.getInt(KEY_TCP_PORT, DEFAULT_PORT).takeIf { it in 1..65535 } ?: DEFAULT_PORT
        set(value) {
            prefs.edit().putInt(KEY_TCP_PORT, value.coerceIn(1, 65535)).apply()
        }

    var lastListenPort: Int
        get() = prefs.getInt(KEY_LAST_PORT, DEFAULT_PORT)
        set(value) {
            prefs.edit().putInt(KEY_LAST_PORT, value).apply()
        }

    private fun defaultName(): String = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"

    companion object {
        const val DEFAULT_PORT = 47820
        const val DISCOVERY_PORT = 47821
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_AUTOSTART = "autostart"
        private const val KEY_CLIPBOARD = "clipboard_sync"
        private const val KEY_ALLOW_PAIRING = "allow_pairing"
        private const val KEY_TCP_PORT = "tcp_port"
        private const val KEY_LAST_PORT = "last_listen_port"
    }
}
