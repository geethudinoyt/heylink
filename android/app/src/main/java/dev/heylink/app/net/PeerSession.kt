package dev.heylink.app.net

import dev.heylink.app.AppContainer
import dev.heylink.app.crypto.HlpCrypto
import dev.heylink.app.crypto.RecordCipher
import dev.heylink.app.data.PeerRecord
import dev.heylink.app.transfer.FileReceiver
import dev.heylink.app.transfer.FileSender
import dev.heylink.app.transfer.FileSource
import dev.heylink.app.util.Hex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * One HLP/1 connection, from TCP accept/connect through handshake, pairing,
 * authentication and the encrypted message loop.
 */
class PeerSession(
    private val socket: Socket,
    val role: Role,
    private val container: AppContainer,
    private val manager: SessionManager,
    private val pairIntent: Boolean,
    private val expectedFingerprint: String? = null,
    private val qrToken: String? = null,
) {
    enum class Role { INITIATOR, RESPONDER }

    val sessionId: String = UUID.randomUUID().toString()
    val address: String = socket.inetAddress?.hostAddress?.substringBefore('%') ?: ""

    /** Peer's listening port is only known when we initiated the connection. */
    val remotePort: Int = if (role == Role.INITIATOR) socket.port else 0

    val remoteHost: String get() = address

    @Volatile
    var peerId: String = ""
        private set

    @Volatile
    var peerName: String = ""
        private set

    @Volatile
    var peerPlatform: String = ""
        private set

    @Volatile
    var state: SessionState = SessionState.CONNECTING
        private set

    @Volatile
    var trusted: Boolean = false
        private set

    @Volatile
    var isAuthenticated: Boolean = false
        private set

    @Volatile
    var gracefulClose: Boolean = false
        private set

    @Volatile
    var reconnectAllowed: Boolean = true
        private set

    @Volatile
    private var lastReceivedAt: Long = System.currentTimeMillis()

    @Volatile
    private var closed: Boolean = false

    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.IO)
    private var sessionJob: Job? = null
    private val finished = CompletableDeferred<Unit>()
    private val writeMutex = Mutex()

    private lateinit var input: InputStream
    private lateinit var output: OutputStream

    @Volatile
    private var channel: HlpChannel? = null

    private lateinit var myNonce: ByteArray
    private var remoteHello: RemoteHello? = null
    private lateinit var pairKey: ByteArray
    private lateinit var sessionKey: ByteArray
    private lateinit var keyI2r: ByteArray
    private lateinit var keyR2i: ByteArray
    private var pin: String = ""

    private val senders = ConcurrentHashMap<String, FileSender>()
    private val receivers = ConcurrentHashMap<String, FileReceiver>()

    private data class RemoteHello(
        val id: String,
        val name: String,
        val platform: String,
        val publicPoint: ByteArray,
        val publicKeyBase64: String,
        val nonce: ByteArray,
        val paired: Boolean,
        val pairingOpen: Boolean,
        val listenPort: Int,
    )

    fun start() {
        if (sessionJob != null || closed) return
        sessionJob = scope.launch { runSession() }
    }

    suspend fun awaitFinished() {
        finished.await()
    }

    fun info(): SessionInfo = SessionInfo(
        sessionId = sessionId,
        peerId = peerId,
        peerName = peerName.ifBlank { address.ifBlank { "?" } },
        platform = peerPlatform.ifBlank { "unknown" },
        address = address,
        role = role.name.lowercase(),
        state = state,
        trusted = trusted,
    )

    fun closeNow(suppressReconnect: Boolean = false) {
        if (suppressReconnect) reconnectAllowed = false
        runCatching { socket.close() }
        scope.cancel()
    }

    // ---------------------------------------------------------------- session

    private suspend fun runSession() {
        var failure: String? = null
        try {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            socket.tcpNoDelay = true
            socket.keepAlive = true
            input = BufferedInputStream(socket.getInputStream())
            output = BufferedOutputStream(socket.getOutputStream())
            channel = PlaintextChannel(input, output)

            exchangeHello()
            deriveKeys()
            pairAndAuthenticate()

            // After authentication the heartbeat watchdog handles dead peers.
            socket.soTimeout = 0
            isAuthenticated = true
            trusted = true
            state = SessionState.CONNECTED
            manager.onSessionUpdated(this)
            manager.onAuthenticated(this)
            if (remotePort > 0) {
                container.trustStore.updateLastAddress(peerId, address, remotePort)
            }
            lastReceivedAt = System.currentTimeMillis()
            startHeartbeat()
            readLoop()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = failureMessage(e)
        } finally {
            closeInternal()
            if (failure != null && !gracefulClose && reconnectAllowed) {
                manager.notifyMessage(failure)
            }
        }
    }

    private fun failureMessage(e: Exception): String {
        val who = peerName.ifBlank { address.ifBlank { "peer" } }
        val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        return "$who: $detail"
    }

    private fun closeInternal() {
        if (closed) return
        closed = true
        runCatching { socket.close() }
        receivers.values.forEach { runCatching { it.abort() } }
        receivers.clear()
        senders.clear()
        finished.complete(Unit)
        manager.onSessionClosed(this)
        scope.cancel()
    }

    // -------------------------------------------------------------- handshake

    private suspend fun exchangeHello() {
        state = SessionState.HANDSHAKING
        manager.onSessionUpdated(this)

        myNonce = HlpCrypto.randomBytes(32)
        val myHello = buildHello()

        val peerJson = if (role == Role.INITIATOR) {
            sendJson(myHello)
            readJson()
        } else {
            readJson()
        }

        val remote = parseHello(peerJson)
        remoteHello = remote
        peerId = remote.id
        peerName = remote.name
        peerPlatform = remote.platform

        val known = container.trustStore.get(remote.id)
        if (known != null && known.publicKey != remote.publicKeyBase64) {
            sendError("identity-changed")
            throw HlpProtocolException("Peer identity changed; forget the old peer first", "identity-changed")
        }
        if (expectedFingerprint != null &&
            !expectedFingerprint.equals(HlpCrypto.sha256Hex(remote.publicPoint), ignoreCase = true)
        ) {
            sendError("identity-changed", "The device key does not match the scanned QR code")
            throw HlpProtocolException("The device key does not match the QR code", "identity-changed")
        }

        if (role == Role.RESPONDER) {
            myHello.put("paired", known != null)
            myHello.put("pairingOpen", container.settings.allowPairing)
            sendJson(myHello)
        }

        manager.onSessionUpdated(this)
    }

    private fun buildHello(): JSONObject = JSONObject()
        .put("t", "hello")
        .put("v", 1)
        .put("id", container.identity.deviceId)
        .put("name", container.settings.deviceName)
        .put("platform", "android")
        .put("caps", JSONArray().put("file").put("clipboard").put("pair"))
        .put("pub", base64(container.identity.publicPoint))
        .put("nonce", base64(myNonce))
        .put("listenPort", container.settings.lastListenPort)

    private suspend fun parseHello(json: JSONObject): RemoteHello {
        if (json.optString("t") == "error") {
            throw HlpProtocolException("Peer error (${json.optString("code")})", json.optString("code"))
        }
        if (json.optString("t") != "hello") {
            sendError("bad-frame")
            throw HlpProtocolException("Expected a hello message", "bad-frame")
        }
        if (json.optInt("v", 0) != 1) {
            sendError("bad-version")
            throw HlpProtocolException("Unsupported protocol version", "bad-version")
        }

        val publicKeyBase64 = json.optString("pub")
        val point = decodeBase64(publicKeyBase64)
        if (point.size != 65 || point[0] != 0x04.toByte()) {
            sendError("bad-frame")
            throw HlpProtocolException("Invalid public key", "bad-frame")
        }

        val fingerprint = HlpCrypto.sha256Hex(point)
        val id = fingerprint.substring(0, 16)
        val claimedId = json.optString("id")
        if (claimedId.isNotEmpty() && claimedId != id) {
            sendError("bad-frame")
            throw HlpProtocolException("Device id does not match its key", "bad-frame")
        }

        val nonce = decodeBase64(json.optString("nonce"))
        if (nonce.size != 32) {
            sendError("bad-frame")
            throw HlpProtocolException("Invalid handshake nonce", "bad-frame")
        }

        return RemoteHello(
            id = id,
            name = json.optString("name", "Unknown").take(64).ifBlank { "Unknown" },
            platform = json.optString("platform", "unknown").take(32).ifBlank { "unknown" },
            publicPoint = point,
            publicKeyBase64 = base64(point),
            nonce = nonce,
            paired = json.optBoolean("paired", false),
            pairingOpen = json.optBoolean("pairingOpen", false),
            listenPort = json.optInt("listenPort", 0),
        )
    }

    private fun deriveKeys() {
        val remote = remoteHello ?: throw HlpProtocolException("Handshake order error")
        val shared = container.identity.ecdh(remote.publicPoint)
        val salt = if (role == Role.INITIATOR) {
            myNonce + remote.nonce
        } else {
            remote.nonce + myNonce
        }
        pairKey = HlpCrypto.hkdfSha256(shared, salt, INFO_PAIR, 32)
        sessionKey = HlpCrypto.hkdfSha256(shared, salt, INFO_SESSION, 64)
        keyI2r = sessionKey.copyOfRange(0, 32)
        keyR2i = sessionKey.copyOfRange(32, 64)
        pin = HlpCrypto.pinFromPairKey(pairKey)
    }

    private suspend fun pairAndAuthenticate() {
        val known = container.trustStore.get(peerId)
        when (role) {
            Role.INITIATOR -> {
                if (known != null) {
                    authenticateInitiator()
                } else if (pairIntent) {
                    state = SessionState.PAIRING
                    manager.onSessionUpdated(this)
                    val token = qrToken
                    if (token != null) {
                        // Scanning the QR code was the human consent, so prove
                        // knowledge of its one-time token instead of asking
                        // for a PIN comparison.
                        sendJson(
                            JSONObject()
                                .put("t", "pair")
                                .put("proof", base64(HlpCrypto.hmacSha256(pairKey, "heylink/1/pair-request")))
                                .put("qr", base64(HlpCrypto.hmacSha256(pairKey, "heylink/1/qr$token"))),
                        )
                    } else {
                        if (!manager.confirmPin(peerName, peerId, pin, initiator = true)) {
                            sendError("pair-declined")
                            throw HlpProtocolException("Pairing declined", "pair-declined")
                        }
                        sendJson(
                            JSONObject()
                                .put("t", "pair")
                                .put("proof", base64(HlpCrypto.hmacSha256(pairKey, "heylink/1/pair-request"))),
                        )
                    }
                    val reply = readJson()
                    when (reply.optString("t")) {
                        "pair-ok" -> {
                            val proof = decodeBase64(reply.optString("proof"))
                            val expected = HlpCrypto.hmacSha256(pairKey, "heylink/1/pair-ack")
                            if (!HlpCrypto.constantTimeEquals(proof, expected)) {
                                sendError("auth-failed")
                                throw HlpProtocolException("Pairing proof mismatch", "auth-failed")
                            }
                            storePeer()
                            authenticateInitiator()
                        }
                        "error" -> throw HlpProtocolException(
                            "Pairing refused (${reply.optString("code")})",
                            reply.optString("code"),
                        )
                        else -> {
                            sendError("bad-frame")
                            throw HlpProtocolException("Unexpected pairing reply", "bad-frame")
                        }
                    }
                } else {
                    sendError("not-paired")
                    throw HlpProtocolException("This device is not paired with the peer", "not-paired")
                }
            }

            Role.RESPONDER -> {
                if (known != null) {
                    authenticateResponder()
                } else {
                    state = SessionState.PAIRING
                    manager.onSessionUpdated(this)
                    val message = readJson()
                    when (message.optString("t")) {
                        "pair" -> {
                            if (!container.settings.allowPairing) {
                                sendError("not-paired")
                                throw HlpProtocolException("Pairing is not open on this device", "not-paired")
                            }
                            val proof = decodeBase64(message.optString("proof"))
                            val expected = HlpCrypto.hmacSha256(pairKey, "heylink/1/pair-request")
                            if (!HlpCrypto.constantTimeEquals(proof, expected)) {
                                sendError("auth-failed")
                                throw HlpProtocolException("Pairing proof mismatch", "auth-failed")
                            }
                            if (!manager.confirmPin(peerName, peerId, pin, initiator = false)) {
                                sendError("pair-declined")
                                throw HlpProtocolException("Pairing declined", "pair-declined")
                            }
                            storePeer()
                            sendJson(
                                JSONObject()
                                    .put("t", "pair-ok")
                                    .put("proof", base64(HlpCrypto.hmacSha256(pairKey, "heylink/1/pair-ack"))),
                            )
                            authenticateResponder()
                        }
                        "auth" -> {
                            sendError("not-paired")
                            throw HlpProtocolException("Peer is not paired", "not-paired")
                        }
                        "error" -> throw HlpProtocolException(
                            "Peer error (${message.optString("code")})",
                            message.optString("code"),
                        )
                        else -> {
                            sendError("bad-frame")
                            throw HlpProtocolException("Unexpected handshake message", "bad-frame")
                        }
                    }
                }
            }
        }
    }

    private suspend fun authenticateInitiator() {
        state = SessionState.AUTHENTICATING
        manager.onSessionUpdated(this)
        sendJson(
            JSONObject()
                .put("t", "auth")
                .put("proof", base64(HlpCrypto.hmacSha256(sessionKey, "heylink/1/auth-initiator"))),
        )
        val reply = readJson()
        if (reply.optString("t") == "error") {
            throw HlpProtocolException("Peer error (${reply.optString("code")})", reply.optString("code"))
        }
        if (reply.optString("t") != "auth-ok") {
            sendError("bad-frame")
            throw HlpProtocolException("Expected auth-ok", "bad-frame")
        }
        val proof = decodeBase64(reply.optString("proof"))
        val expected = HlpCrypto.hmacSha256(sessionKey, "heylink/1/auth-responder")
        if (!HlpCrypto.constantTimeEquals(proof, expected)) {
            sendError("auth-failed")
            throw HlpProtocolException("Authentication failed", "auth-failed")
        }
        switchToEncrypted(readKey = keyR2i, writeKey = keyI2r)
    }

    private suspend fun authenticateResponder() {
        state = SessionState.AUTHENTICATING
        manager.onSessionUpdated(this)
        val message = readJson()
        if (message.optString("t") == "error") {
            throw HlpProtocolException("Peer error (${message.optString("code")})", message.optString("code"))
        }
        if (message.optString("t") != "auth") {
            sendError("bad-frame")
            throw HlpProtocolException("Expected auth", "bad-frame")
        }
        val proof = decodeBase64(message.optString("proof"))
        val expected = HlpCrypto.hmacSha256(sessionKey, "heylink/1/auth-initiator")
        if (!HlpCrypto.constantTimeEquals(proof, expected)) {
            sendError("auth-failed")
            throw HlpProtocolException("Authentication failed", "auth-failed")
        }
        sendJson(
            JSONObject()
                .put("t", "auth-ok")
                .put("proof", base64(HlpCrypto.hmacSha256(sessionKey, "heylink/1/auth-responder"))),
        )
        switchToEncrypted(readKey = keyI2r, writeKey = keyR2i)
    }

    private fun switchToEncrypted(readKey: ByteArray, writeKey: ByteArray) {
        channel = EncryptedChannel(input, output, RecordCipher(readKey), RecordCipher(writeKey))
    }

    private fun storePeer() {
        val remote = remoteHello ?: return
        // When we accepted the connection, the peer's source port is
        // ephemeral; use the listening port it advertised instead.
        val port = if (remotePort > 0) remotePort else remote.listenPort
        container.trustStore.put(
            PeerRecord(
                id = peerId,
                name = peerName,
                platform = peerPlatform,
                publicKey = remote.publicKeyBase64,
                fingerprint = HlpCrypto.sha256Hex(remote.publicPoint),
                pairedAt = System.currentTimeMillis(),
                lastHost = if (port > 0 && address.isNotBlank()) address else null,
                lastPort = port,
            ),
        )
    }

    // ------------------------------------------------------------ transport io

    suspend fun sendJson(message: JSONObject) {
        val payload = message.toString().toByteArray(Charsets.UTF_8)
        if (payload.size > HlpFraming.MAX_PAYLOAD) {
            throw HlpProtocolException("JSON message too large", "too-large")
        }
        sendFrame(HlpFrame(HlpFraming.TYPE_JSON, payload))
    }

    suspend fun sendFileData(xfer: String, offset: Long, data: ByteArray, length: Int) {
        if (length > HlpFraming.MAX_CHUNK) throw HlpProtocolException("File chunk too large", "too-large")
        val header = JSONObject()
            .put("t", "file-data")
            .put("xfer", xfer)
            .put("offset", offset)
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (header.size > 255) throw HlpProtocolException("File header too large", "bad-frame")
        val payload = ByteArray(1 + header.size + length)
        payload[0] = header.size.toByte()
        System.arraycopy(header, 0, payload, 1, header.size)
        System.arraycopy(data, 0, payload, 1 + header.size, length)
        sendFrame(HlpFrame(HlpFraming.TYPE_BINARY, payload))
    }

    private suspend fun sendFrame(frame: HlpFrame) {
        writeMutex.withLock {
            val current = channel ?: throw IOException("Not connected")
            current.write(frame)
        }
    }

    private suspend fun sendError(code: String, message: String? = null) {
        val json = JSONObject().put("t", "error").put("code", code)
        if (!message.isNullOrBlank()) json.put("message", message)
        try {
            sendJson(json)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The peer may already be gone; the original error is what matters.
        }
    }

    private fun readJson(): JSONObject {
        val current = channel ?: throw HlpProtocolException("Channel closed")
        val frame = current.read()
        lastReceivedAt = System.currentTimeMillis()
        if (frame.type != HlpFraming.TYPE_JSON) {
            throw HlpProtocolException("Expected a JSON frame", "bad-frame")
        }
        return try {
            JSONObject(String(frame.payload, Charsets.UTF_8))
        } catch (e: Exception) {
            throw HlpProtocolException("Malformed JSON frame", "bad-frame")
        }
    }

    // ------------------------------------------------------------ session loop

    private suspend fun readLoop() {
        while (!closed && !socket.isClosed) {
            val current = channel ?: throw IOException("Channel closed")
            val frame = current.read()
            lastReceivedAt = System.currentTimeMillis()
            when (frame.type) {
                HlpFraming.TYPE_JSON -> {
                    val message = try {
                        JSONObject(String(frame.payload, Charsets.UTF_8))
                    } catch (e: Exception) {
                        throw HlpProtocolException("Malformed JSON message", "bad-frame")
                    }
                    handleJson(message)
                }
                HlpFraming.TYPE_BINARY -> handleBinary(frame.payload)
            }
        }
    }

    private suspend fun handleJson(message: JSONObject) {
        when (message.optString("t")) {
            "ping" -> sendJson(JSONObject().put("t", "pong").put("ts", message.optLong("ts", 0L)))
            "pong" -> Unit
            "clip" -> {
                val text = message.optString("text")
                if (text.toByteArray(Charsets.UTF_8).size > HlpFraming.MAX_CLIPBOARD) return
                container.clipboard.onRemoteClip(text, message.optString("hash"))
            }
            "text" -> {
                val text = message.optString("text")
                if (text.toByteArray(Charsets.UTF_8).size <= HlpFraming.MAX_CLIPBOARD) {
                    container.notifications.showTextReceived(peerName.ifBlank { address }, text)
                }
            }
            "file-offer" -> handleFileOffer(message)
            "file-accept" -> senders[message.optString("xfer")]?.onAccept(message.optLong("offset", 0L))
            "file-reject" -> senders[message.optString("xfer")]?.onRejected(message.optString("reason"))
            "file-done" -> {
                val xfer = message.optString("xfer")
                val receiver = receivers.remove(xfer)
                if (receiver != null) {
                    // Verify and move off the read loop so pings keep flowing.
                    scope.launch {
                        try {
                            receiver.onDone()
                        } catch (e: CancellationException) {
                            receiver.abort()
                            throw e
                        } catch (e: Exception) {
                            receiver.failLocally()
                        }
                    }
                }
            }
            "file-complete" -> senders[message.optString("xfer")]?.onComplete(message.optString("path"))
            "file-error" -> {
                val xfer = message.optString("xfer")
                senders[xfer]?.onError(message.optString("message"))
                receivers.remove(xfer)?.onPeerError(message.optString("message"))
            }
            "file-ack" -> Unit
            "bye" -> {
                gracefulClose = true
                throw HlpProtocolException("Peer said goodbye (${message.optString("reason")})")
            }
            "error" -> throw HlpProtocolException(
                "Peer error (${message.optString("code")}): ${message.optString("message")}",
                message.optString("code"),
            )
            else -> Unit // Unknown types are ignored for forward compatibility.
        }
    }

    private suspend fun handleFileOffer(message: JSONObject) {
        val xfer = message.optString("xfer")
        if (!isXferId(xfer)) return
        if (!trusted) {
            sendJson(JSONObject().put("t", "file-reject").put("xfer", xfer).put("reason", "untrusted"))
            return
        }
        if (receivers.containsKey(xfer)) return

        val size = message.optLong("size", -1L)
        val sha = message.optString("sha256").lowercase()
        if (size < 0 || !Hex.isValid(sha, 32)) {
            sendJson(JSONObject().put("t", "file-reject").put("xfer", xfer).put("reason", "bad-offer"))
            return
        }
        if (receivers.values.any { it.expectedSha256 == sha }) {
            sendJson(JSONObject().put("t", "file-reject").put("xfer", xfer).put("reason", "busy"))
            return
        }

        val receiver = FileReceiver(
            context = container.context,
            session = this,
            notifications = container.notifications,
            xfer = xfer,
            rawName = message.optString("name"),
            size = size,
            expectedSha256 = sha,
        )
        val offset = try {
            receiver.start()
        } catch (e: Exception) {
            sendJson(JSONObject().put("t", "file-reject").put("xfer", xfer).put("reason", "cannot-open"))
            return
        }
        receivers[xfer] = receiver
        sendJson(JSONObject().put("t", "file-accept").put("xfer", xfer).put("offset", offset))
    }

    private suspend fun handleBinary(payload: ByteArray) {
        if (payload.isEmpty()) throw HlpProtocolException("Empty binary frame", "bad-frame")
        val headerLength = payload[0].toInt() and 0xFF
        if (headerLength <= 0 || headerLength > payload.size - 1) {
            throw HlpProtocolException("Bad binary header length", "bad-frame")
        }
        val header = try {
            JSONObject(String(payload, 1, headerLength, Charsets.UTF_8))
        } catch (e: Exception) {
            throw HlpProtocolException("Bad binary header JSON", "bad-frame")
        }
        val dataLength = payload.size - 1 - headerLength
        if (dataLength > HlpFraming.MAX_CHUNK) {
            throw HlpProtocolException("File chunk too large", "too-large")
        }
        if (header.optString("t") != "file-data") return
        val xfer = header.optString("xfer")
        val offset = header.optLong("offset", -1L)
        val receiver = receivers[xfer] ?: throw HlpProtocolException("Unexpected file data", "bad-frame")
        receiver.write(offset, payload, 1 + headerLength, dataLength)
    }

    private fun startHeartbeat() {
        scope.launch {
            while (isActive) {
                delay(PING_INTERVAL_MS)
                val sent = runCatching {
                    sendJson(JSONObject().put("t", "ping").put("ts", System.currentTimeMillis() / 1000))
                }.isSuccess
                if (!sent || System.currentTimeMillis() - lastReceivedAt > PEER_TIMEOUT_MS) {
                    closeNow()
                    break
                }
            }
        }
    }

    // ------------------------------------------------------------ outbound api

    fun offerFile(source: FileSource) {
        if (!isAuthenticated) return
        scope.launch {
            val sender = FileSender(this@PeerSession, container.notifications, source)
            senders[sender.xfer] = sender
            try {
                sender.run()
            } finally {
                senders.remove(sender.xfer)
            }
        }
    }

    suspend fun sendClip(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > HlpFraming.MAX_CLIPBOARD) return
        sendJson(
            JSONObject()
                .put("t", "clip")
                .put("text", text)
                .put("ts", System.currentTimeMillis() / 1000)
                .put("origin", container.identity.deviceId)
                .put("hash", HlpCrypto.sha256Hex(bytes)),
        )
    }

    suspend fun sendText(text: String) {
        if (text.toByteArray(Charsets.UTF_8).size > HlpFraming.MAX_CLIPBOARD) return
        sendJson(JSONObject().put("t", "text").put("text", text))
    }

    suspend fun sendNotification(app: String, title: String, text: String) {
        sendJson(
            JSONObject()
                .put("t", "notify")
                .put("app", app.take(64))
                .put("title", title.take(256))
                .put("text", text.take(2048))
                .put("ts", System.currentTimeMillis() / 1000),
        )
    }

    suspend fun sendAck(xfer: String, received: Long) {
        sendJson(JSONObject().put("t", "file-ack").put("xfer", xfer).put("received", received))
    }

    // ----------------------------------------------------------------- helpers

    private fun isXferId(xfer: String): Boolean = xfer.length == 32 && Hex.isValid(xfer, 16)

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun decodeBase64(text: String): ByteArray = try {
        Base64.getDecoder().decode(text)
    } catch (e: IllegalArgumentException) {
        ByteArray(0)
    }

    private companion object {
        val INFO_PAIR = "heylink/1/pair".toByteArray(Charsets.UTF_8)
        val INFO_SESSION = "heylink/1/session".toByteArray(Charsets.UTF_8)
        const val PING_INTERVAL_MS = 30_000L
        const val PEER_TIMEOUT_MS = 90_000L
        const val HANDSHAKE_TIMEOUT_MS = 180_000
    }
}
