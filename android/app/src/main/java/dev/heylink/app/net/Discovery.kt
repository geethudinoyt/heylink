package dev.heylink.app.net

import dev.heylink.app.crypto.Identity
import dev.heylink.app.data.DiscoveredPeer
import dev.heylink.app.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * UDP discovery on :47821.
 *
 * Broadcasts a heylink-announce every 3 seconds and keeps announced peers for
 * 10 seconds after their last packet. Also answers heylink-probe datagrams.
 */
class Discovery(
    private val settings: Settings,
    private val identityProvider: () -> Identity,
) {
    private val known = ConcurrentHashMap<String, DiscoveredPeer>()
    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers

    private var job: Job? = null

    @Volatile
    private var socket: DatagramSocket? = null

    fun start(scope: CoroutineScope, portProvider: () -> Int) {
        stop()
        job = scope.launch(Dispatchers.IO) {
            val datagramSocket = try {
                DatagramSocket(InetSocketAddress(Settings.DISCOVERY_PORT)).apply {
                    broadcast = true
                }
            } catch (e: IOException) {
                // Discovery is optional: the TCP listener and manual IP entry
                // keep working when the UDP port cannot be bound.
                return@launch
            }
            socket = datagramSocket
            try {
                launch { announceLoop(datagramSocket, portProvider) }
                launch { listenLoop(datagramSocket, portProvider) }
                launch { expiryLoop() }
                awaitCancellation()
            } finally {
                runCatching { datagramSocket.close() }
                socket = null
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        runCatching { socket?.close() }
        socket = null
        known.clear()
        _peers.value = emptyList()
    }

    private suspend fun announceLoop(socket: DatagramSocket, portProvider: () -> Int) {
        sendProbe(socket)
        while (true) {
            val port = portProvider()
            if (port in 1..65535) sendAnnounce(socket, port)
            delay(ANNOUNCE_INTERVAL_MS)
        }
    }

    private suspend fun listenLoop(socket: DatagramSocket, portProvider: () -> Int) {
        val buffer = ByteArray(2048)
        while (true) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: IOException) {
                break
            }
            val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                continue
            }
            when (json.optString("t")) {
                "heylink-announce" -> handleAnnounce(json, packet.address)
                "heylink-probe" -> {
                    val port = portProvider()
                    if (port in 1..65535) {
                        val data = announceJson(port).toByteArray(Charsets.UTF_8)
                        runCatching {
                            socket.send(DatagramPacket(data, data.size, packet.address, Settings.DISCOVERY_PORT))
                        }
                    }
                }
            }
        }
    }

    private suspend fun expiryLoop() {
        while (true) {
            delay(EXPIRY_CHECK_MS)
            val now = System.currentTimeMillis()
            var changed = false
            for ((id, peer) in known) {
                if (now - peer.lastSeen > PEER_TTL_MS) {
                    known.remove(id)
                    changed = true
                }
            }
            if (changed) publish()
        }
    }

    private fun handleAnnounce(json: JSONObject, sender: InetAddress) {
        if (json.optInt("v", 0) != 1) return
        val id = json.optString("id")
        if (id.isBlank() || id == identityProvider().deviceId) return
        val port = json.optInt("port", 0)
        if (port !in 1..65535) return
        val host = (sender.hostAddress ?: return).substringBefore('%')
        known[id] = DiscoveredPeer(
            id = id,
            name = json.optString("name", id).take(64),
            platform = json.optString("platform", "unknown").take(32),
            host = host,
            port = port,
            pairingOpen = json.optBoolean("pairing", false),
            lastSeen = System.currentTimeMillis(),
        )
        publish()
    }

    private fun publish() {
        _peers.value = known.values.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
    }

    private fun announceJson(port: Int): String = JSONObject()
        .put("t", "heylink-announce")
        .put("v", 1)
        .put("id", identityProvider().deviceId)
        .put("name", settings.deviceName)
        .put("platform", "android")
        .put("port", port)
        .put("pairing", settings.allowPairing)
        .put("ts", System.currentTimeMillis() / 1000)
        .toString()

    private fun sendAnnounce(socket: DatagramSocket, port: Int) {
        val data = announceJson(port).toByteArray(Charsets.UTF_8)
        for (address in broadcastAddresses()) {
            runCatching {
                socket.send(DatagramPacket(data, data.size, address, Settings.DISCOVERY_PORT))
            }
        }
    }

    private fun sendProbe(socket: DatagramSocket) {
        val data = "{\"t\":\"heylink-probe\",\"v\":1}".toByteArray(Charsets.UTF_8)
        for (address in broadcastAddresses()) {
            runCatching {
                socket.send(DatagramPacket(data, data.size, address, Settings.DISCOVERY_PORT))
            }
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        runCatching { result.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (interfaceAddress in iface.interfaceAddresses) {
                    interfaceAddress.broadcast?.let { result.add(it) }
                }
            }
        }
        return result.toList()
    }

    private companion object {
        const val ANNOUNCE_INTERVAL_MS = 3_000L
        const val EXPIRY_CHECK_MS = 2_000L
        const val PEER_TTL_MS = 10_000L
    }
}
