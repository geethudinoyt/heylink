package dev.heylink.app.data

import org.json.JSONObject

/** A peer the user has paired with. Persisted in the trust store. */
data class PeerRecord(
    val id: String,
    val name: String,
    val platform: String,
    /** Base64 SEC1 uncompressed P-256 point. */
    val publicKey: String,
    val fingerprint: String,
    val pairedAt: Long,
    val lastHost: String? = null,
    val lastPort: Int = 0,
) {
    fun toJson(): JSONObject {
        val json = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("platform", platform)
            .put("publicKey", publicKey)
            .put("fingerprint", fingerprint)
            .put("pairedAt", pairedAt)
        if (!lastHost.isNullOrBlank() && lastPort > 0) {
            json.put("lastHost", lastHost)
            json.put("lastPort", lastPort)
        }
        return json
    }

    companion object {
        fun fromJson(json: JSONObject): PeerRecord? {
            val id = json.optString("id")
            val publicKey = json.optString("publicKey")
            val fingerprint = json.optString("fingerprint")
            if (id.isBlank() || publicKey.isBlank() || fingerprint.isBlank()) return null
            return PeerRecord(
                id = id,
                name = json.optString("name", id),
                platform = json.optString("platform", "unknown"),
                publicKey = publicKey,
                fingerprint = fingerprint,
                pairedAt = json.optLong("pairedAt", 0L),
                lastHost = json.optString("lastHost", "").takeIf { it.isNotBlank() },
                lastPort = json.optInt("lastPort", 0),
            )
        }
    }
}
