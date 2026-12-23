package dev.heylink.app.net

/** Connection state shown in the UI. */
enum class SessionState {
    CONNECTING,
    HANDSHAKING,
    PAIRING,
    AUTHENTICATING,
    CONNECTED,
    CLOSED,
}

/** Snapshot of one live TCP session for the UI. */
data class SessionInfo(
    val sessionId: String,
    val peerId: String,
    val peerName: String,
    val platform: String,
    val address: String,
    val role: String,
    val state: SessionState,
    val trusted: Boolean,
)

/** A PIN confirmation waiting for the user on either side of a pairing. */
data class PairingRequest(
    val id: String,
    val peerName: String,
    val peerId: String,
    val pin: String,
    val initiator: Boolean,
)
