package dev.heylink.app.net

import android.net.Uri

/**
 * Contents of a `heylink://pair?...` QR code:
 *
 * ```
 * heylink://pair?v=1&addr=192.168.1.10:47820&fp=<sha256 hex>&token=<one-time hex>
 * ```
 *
 * `fp` pins the PC's public key and `token` proves the phone scanned this
 * particular code. Both are checked during the handshake.
 */
data class PairPayload(
    val host: String,
    val port: Int,
    val fingerprint: String,
    val token: String,
) {
    companion object {
        fun parse(raw: String): PairPayload? {
            val uri = try {
                Uri.parse(raw.trim())
            } catch (e: Exception) {
                return null
            }
            if (uri.scheme != "heylink" || uri.host != "pair") return null
            if (uri.getQueryParameter("v") !in setOf(null, "1")) return null
            val address = uri.getQueryParameter("addr") ?: return null
            val fingerprint = uri.getQueryParameter("fp") ?: return null
            val token = uri.getQueryParameter("token") ?: return null

            val host = address.substringBeforeLast(':', "")
            val port = address.substringAfterLast(':', "").toIntOrNull() ?: return null
            if (host.isBlank() || port !in 1..65535) return null
            if (fingerprint.length != 64 || token.length < 16) return null
            return PairPayload(
                host = host,
                port = port,
                fingerprint = fingerprint.lowercase(),
                token = token,
            )
        }
    }
}
