package dev.heylink.app.clipboard

import dev.heylink.app.crypto.HlpCrypto
import dev.heylink.app.data.Settings
import dev.heylink.app.net.HlpFraming
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Bridges the platform clipboard and the protocol.
 *
 * Echo suppression: every hash we send or apply is remembered for a few
 * seconds, so the clipboard change caused by a remote update is not sent back.
 * Writers are registered by the visible activity (in-app) and/or the
 * accessibility service (background, Android 10+).
 */
class ClipboardSync(private val settings: Settings) {
    private val recent = LinkedHashMap<String, Long>()

    @Volatile
    var activityWriter: ((String) -> Unit)? = null

    /** Set by the container: sends a changed local clipboard to connected peers. */
    var onLocalChange: ((String) -> Unit)? = null

    private val _pendingText = MutableStateFlow<String?>(null)

    /** Clipboard text that arrived while no writer was available. */
    val pendingText: StateFlow<String?> = _pendingText

    fun onLocalClipboard(text: String) {
        if (text.isEmpty()) return
        if (!settings.clipboardSync) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > HlpFraming.MAX_CLIPBOARD) return
        val hash = HlpCrypto.sha256Hex(bytes)
        if (isRecent(hash)) return
        remember(hash)
        onLocalChange?.invoke(text)
    }

    fun onRemoteClip(text: String, hash: String) {
        if (text.isEmpty()) return
        if (!settings.clipboardSync) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > HlpFraming.MAX_CLIPBOARD) return
        val actual = HlpCrypto.sha256Hex(bytes)
        if (hash.isNotBlank() && !hash.equals(actual, ignoreCase = true)) return
        if (isRecent(actual)) return
        remember(actual)
        val writer = activityWriter
        if (writer != null) {
            writer(text)
        } else {
            _pendingText.value = text
        }
    }

    fun consumePending() {
        _pendingText.value = null
    }

    private fun isRecent(hash: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(recent) {
            val iterator = recent.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value > SUPPRESS_MS) iterator.remove()
            }
            return recent.containsKey(hash)
        }
    }

    private fun remember(hash: String) {
        synchronized(recent) {
            recent[hash] = System.currentTimeMillis()
        }
    }

    private companion object {
        const val SUPPRESS_MS = 5_000L
    }
}
