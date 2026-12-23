package dev.heylink.app.net

import android.content.Context
import android.net.Uri
import dev.heylink.app.AppContainer
import dev.heylink.app.R
import dev.heylink.app.data.DiscoveredPeer
import dev.heylink.app.service.LinkService
import dev.heylink.app.transfer.FileSource
import dev.heylink.app.util.AppVisibility
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns all live sessions and the pairing hand-off between the network layer
 * and the UI. Thread-safe: everything runs on Dispatchers.IO, the UI observes
 * StateFlows.
 */
class SessionManager(
    private val context: Context,
    private val container: AppContainer,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = ConcurrentHashMap<String, PeerSession>()
    private val reconnectJobs = ConcurrentHashMap<String, Job>()
    private val connectJobs = Collections.synchronizedList(mutableListOf<Job>())
    private val pendingSends = ConcurrentHashMap<String, MutableList<FileSource>>()
    private val pendingShareTexts = Collections.synchronizedList(mutableListOf<String>())
    private val pendingShareUris = Collections.synchronizedList(mutableListOf<Uri>())
    private val pendingResolvers = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val pairingMutex = Mutex()
    private val autoConnectAt = ConcurrentHashMap<String, Long>()

    private val _sessions = MutableStateFlow<List<SessionInfo>>(emptyList())
    val sessions: StateFlow<List<SessionInfo>> = _sessions

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val events: SharedFlow<String> = _events

    private val _pairing = MutableStateFlow<PairingRequest?>(null)
    val pairingRequest: StateFlow<PairingRequest?> = _pairing

    // ------------------------------------------------------------ connecting

    fun connect(
        host: String,
        port: Int,
        pairIntent: Boolean,
        expectedFingerprint: String? = null,
        qrToken: String? = null,
    ) {
        val job = scope.launch { connectLoop(host, port, pairIntent, expectedFingerprint, qrToken) }
        connectJobs.add(job)
        job.invokeOnCompletion { connectJobs.remove(job) }
    }

    private suspend fun connectLoop(
        host: String,
        port: Int,
        pairIntent: Boolean,
        expectedFingerprint: String?,
        qrToken: String?,
    ) {
        var attempt = 0
        while (attempt < 3) {
            try {
                val socket = openSocket(host, port)
                val session = PeerSession(
                    socket,
                    PeerSession.Role.INITIATOR,
                    container,
                    this,
                    pairIntent,
                    expectedFingerprint,
                    qrToken,
                )
                register(session)
                session.start()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt++
                if (attempt < 3) delay(1_000L * attempt)
            }
        }
        notifyMessage("Could not connect to $host:$port")
    }

    private fun openSocket(host: String, port: Int): Socket {
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), 8_000)
        socket.tcpNoDelay = true
        socket.keepAlive = true
        return socket
    }

    /**
     * Reconnects to trusted devices as soon as discovery sees them, so clipboard
     * sync resumes by itself after a reboot, a Wi-Fi change or a service restart.
     */
    fun onDiscoveredPeers(peers: List<DiscoveredPeer>) {
        if (!LinkService.isRunning) return
        val now = System.currentTimeMillis()
        for (peer in peers) {
            if (container.trustStore.get(peer.id) == null) continue
            if (active.values.any { it.peerId == peer.id }) continue
            if (now - (autoConnectAt[peer.id] ?: 0L) < AUTO_CONNECT_COOLDOWN_MS) continue
            autoConnectAt[peer.id] = now
            container.trustStore.updateLastAddress(peer.id, peer.host, peer.port)
            connect(peer.host, peer.port, pairIntent = false)
        }
    }

    /** One attempt to each trusted peer's last known address, before discovery. */
    fun autoConnectTrusted() {
        if (!LinkService.isRunning) return
        val now = System.currentTimeMillis()
        container.trustStore.peers.value.forEach { record ->
            val host = record.lastHost
            if (host.isNullOrBlank() || record.lastPort <= 0) return@forEach
            if (active.values.any { it.peerId == record.id }) return@forEach
            if (now - (autoConnectAt[record.id] ?: 0L) < AUTO_CONNECT_COOLDOWN_MS) return@forEach
            autoConnectAt[record.id] = now
            connect(host, record.lastPort, pairIntent = false)
        }
    }

    fun accept(socket: Socket) {
        if (!LinkService.isRunning || active.size >= MAX_INBOUND_SESSIONS) {
            runCatching { socket.close() }
            return
        }
        val session = PeerSession(socket, PeerSession.Role.RESPONDER, container, this, pairIntent = false)
        register(session)
        session.start()
    }

    private fun register(session: PeerSession) {
        active[session.sessionId] = session
        publishSessions()
    }

    fun onSessionUpdated(session: PeerSession) {
        publishSessions()
    }

    fun onSessionClosed(session: PeerSession) {
        active.remove(session.sessionId)
        publishSessions()
        if (session.reconnectAllowed &&
            !session.gracefulClose &&
            session.isAuthenticated &&
            session.role == PeerSession.Role.INITIATOR
        ) {
            scheduleReconnect(session.remoteHost, session.remotePort, session.peerId)
        }
    }

    private fun scheduleReconnect(host: String, port: Int, peerId: String) {
        if (host.isBlank() || port <= 0 || peerId.isBlank() || !LinkService.isRunning) return
        val existing = reconnectJobs[peerId]
        if (existing != null && !existing.isCompleted) return
        if (existing != null) reconnectJobs.remove(peerId)

        val job = scope.launch {
            var backoff = 2_000L
            try {
                while (isActive) {
                    if (!LinkService.isRunning) break
                    if (active.values.any { it.peerId == peerId && it.isAuthenticated }) break
                    if (active.values.any { it.peerId == peerId }) {
                        delay(1_000)
                        continue
                    }
                    val socket = try {
                        openSocket(host, port)
                    } catch (e: Exception) {
                        null
                    }
                    if (socket == null) {
                        delay(backoff)
                        backoff = (backoff * 2).coerceAtMost(30_000L)
                        continue
                    }
                    if (!isActive) {
                        runCatching { socket.close() }
                        break
                    }
                    val session = PeerSession(socket, PeerSession.Role.INITIATOR, container, this@SessionManager, pairIntent = false)
                    register(session)
                    session.start()
                    break
                }
            } finally {
                reconnectJobs.remove(peerId)
            }
        }
        reconnectJobs[peerId] = job
    }

    fun disconnectSession(sessionId: String) {
        val session = active.remove(sessionId) ?: return
        session.closeNow(suppressReconnect = true)
        publishSessions()
    }

    fun disconnectPeer(peerId: String) {
        active.values.filter { it.peerId == peerId }.forEach { it.closeNow(suppressReconnect = true) }
        reconnectJobs.remove(peerId)?.cancel()
    }

    fun closeAll() {
        synchronized(connectJobs) {
            connectJobs.forEach { it.cancel() }
            connectJobs.clear()
        }
        reconnectJobs.values.forEach { it.cancel() }
        reconnectJobs.clear()
        active.values.forEach { it.closeNow(suppressReconnect = true) }
        active.clear()
        publishSessions()

        pendingResolvers.keys.forEach { container.notifications.cancelPairingRequest(it) }
        pendingResolvers.values.forEach { it.complete(false) }
        pendingResolvers.clear()
        _pairing.value = null
        pendingSends.clear()
        synchronized(pendingShareTexts) { pendingShareTexts.clear() }
        synchronized(pendingShareUris) { pendingShareUris.clear() }
    }

    // --------------------------------------------------------------- pairing

    /**
     * Shows a PIN comparison request to the user and suspends until they
     * confirm, decline or the 60 second window expires.
     */
    suspend fun confirmPin(peerName: String, peerId: String, pin: String, initiator: Boolean): Boolean {
        if (!pairingMutex.tryLock()) {
            notifyMessage("Another pairing request is already waiting")
            return false
        }
        var request: PairingRequest? = null
        try {
            val current = PairingRequest(UUID.randomUUID().toString(), peerName, peerId, pin, initiator)
            request = current
            val deferred = CompletableDeferred<Boolean>()
            pendingResolvers[current.id] = deferred
            _pairing.value = current
            if (!AppVisibility.activitiesVisible) {
                container.notifications.showPairingRequest(current.id, peerName)
            }
            return withTimeoutOrNull(PAIR_TIMEOUT_MS) { deferred.await() } ?: false
        } finally {
            val current = request
            if (current != null) {
                pendingResolvers.remove(current.id)
                container.notifications.cancelPairingRequest(current.id)
                _pairing.compareAndSet(current, null)
            }
            pairingMutex.unlock()
        }
    }

    fun resolvePairing(requestId: String, accepted: Boolean) {
        pendingResolvers[requestId]?.complete(accepted)
    }

    // ------------------------------------------------------------ auth hooks

    fun onAuthenticated(session: PeerSession) {
        publishSessions()
        val queued: List<FileSource> = pendingSends.remove(session.peerId) ?: emptyList()
        queued.forEach { session.offerFile(it) }

        val texts = synchronized(pendingShareTexts) {
            val copy = pendingShareTexts.toList()
            pendingShareTexts.clear()
            copy
        }
        if (texts.isNotEmpty()) {
            scope.launch {
                texts.forEach { text ->
                    try {
                        session.sendText(text)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Session may have dropped; the queued text is best effort.
                    }
                }
            }
        }

        val uris = synchronized(pendingShareUris) {
            val copy = pendingShareUris.toList()
            pendingShareUris.clear()
            copy
        }
        uris.forEach { uri ->
            runCatching { session.offerFile(FileSource.fromUri(context, uri)) }
        }
    }

    // -------------------------------------------------------------- outbound

    fun broadcastClip(text: String) {
        if (text.toByteArray(Charsets.UTF_8).size > HlpFraming.MAX_CLIPBOARD) return
        scope.launch {
            active.values.filter { it.isAuthenticated }.forEach { session ->
                try {
                    session.sendClip(text)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A dead session is cleaned up by its own read loop.
                }
            }
        }
    }

    /** Mirrors a phone notification to every connected PC. */
    fun broadcastNotification(app: String, title: String, text: String) {
        scope.launch {
            active.values.filter { it.isAuthenticated }.forEach { session ->
                try {
                    session.sendNotification(app, title, text)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Ignore a failing peer; the others still get it.
                }
            }
        }
    }

    fun sendToSession(sessionId: String, source: FileSource) {
        val session = active[sessionId]
        if (session == null || !session.isAuthenticated) {
            notifyMessage("That session is not connected")
            return
        }
        session.offerFile(source)
    }

    fun sendToPeer(peerId: String, source: FileSource) {
        val live = active.values.firstOrNull { it.peerId == peerId && it.isAuthenticated }
        if (live != null) {
            live.offerFile(source)
            return
        }
        val record = container.trustStore.get(peerId)
        if (record == null) {
            notifyMessage("Unknown device")
            return
        }
        val host = record.lastHost
        if (host.isNullOrBlank() || record.lastPort <= 0) {
            notifyMessage("Connect to ${record.name} once before sending")
            return
        }
        pendingSends.getOrPut(peerId) { Collections.synchronizedList(mutableListOf<FileSource>()) }.add(source)
        notifyMessage("Connecting to ${record.name}…")
        connect(host, record.lastPort, pairIntent = false)
    }

    fun shareIncoming(text: String?, uris: List<Uri>) {
        scope.launch {
            val targets = active.values.filter { it.isAuthenticated }
            if (targets.isEmpty()) {
                if (!text.isNullOrBlank()) pendingShareTexts.add(text)
                uris.forEach { pendingShareUris.add(it) }
                if (!text.isNullOrBlank() || uris.isNotEmpty()) {
                    notifyMessage("No device connected yet; the share will be sent after you connect")
                } else {
                    notifyMessage("Connect a device first, then share again")
                }
                return@launch
            }
            if (!text.isNullOrBlank()) {
                targets.forEach { session ->
                    try {
                        session.sendText(text)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                    }
                }
            }
            uris.forEach { uri ->
                val source = FileSource.fromUri(context, uri)
                targets.forEach { it.offerFile(source) }
            }
        }
    }

    // --------------------------------------------------------------- helpers

    fun notifyMessage(message: String) {
        _events.tryEmit(message)
    }

    private fun publishSessions() {
        _sessions.value = active.values
            .map { it.info() }
            .sortedWith(compareBy({ it.peerName.lowercase() }, { it.sessionId }))
        updateStatusNotification()
    }

    private fun updateStatusNotification() {
        if (!LinkService.isRunning) return
        val connected = active.values.count { it.isAuthenticated }
        container.notifications.updateService(
            context.getString(R.string.service_status, container.settings.lastListenPort, connected),
        )
    }

    private companion object {
        const val PAIR_TIMEOUT_MS = 60_000L
        const val MAX_INBOUND_SESSIONS = 16
        const val AUTO_CONNECT_COOLDOWN_MS = 15_000L
    }
}
