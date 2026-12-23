package dev.heylink.app.data

/** A device seen through UDP discovery, kept for 10 seconds after its last announce. */
data class DiscoveredPeer(
    val id: String,
    val name: String,
    val platform: String,
    val host: String,
    val port: Int,
    val pairingOpen: Boolean,
    val lastSeen: Long,
)
