package dev.heylink.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.heylink.app.AppContainer
import dev.heylink.app.HeyLinkApp
import dev.heylink.app.R
import dev.heylink.app.net.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Foreground service that owns the HLP/1 TCP listener and UDP discovery.
 * START_STICKY, with a partial wake lock and a high performance Wi-Fi lock so
 * transfers keep running with the screen off.
 */
class LinkService : Service() {
    companion object {
        const val ACTION_START = "dev.heylink.app.action.START"
        const val ACTION_STOP = "dev.heylink.app.action.STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, LinkService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, LinkService::class.java).setAction(ACTION_STOP))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var container: AppContainer

    private var serverSocket: ServerSocket? = null
    private var listenerJob: Job? = null
    private var discoveryJob: Job? = null
    private var maintenanceJob: Job? = null
    private var started = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate() {
        super.onCreate()
        container = (application as HeyLinkApp).container
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCore()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundInternal()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!started) startCore()
        return START_STICKY
    }

    private fun startForegroundInternal(): Boolean {
        val notification = container.notifications.serviceNotification(getString(R.string.service_starting))
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NotificationHelper.SERVICE_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NotificationHelper.SERVICE_NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun startCore() {
        started = true
        isRunning = true
        container.serviceRunning.value = true
        acquireLocks()

        listenerJob = scope.launch {
            val socket = try {
                openServerSocket()
            } catch (e: IOException) {
                return@launch
            }
            serverSocket = socket
            val port = socket.localPort
            container.settings.lastListenPort = port
            container.notifications.updateService(getString(R.string.status_running, port))
            container.discovery.start(this, { port })
            container.connections.autoConnectTrusted()
            discoveryJob = scope.launch {
                container.discovery.peers.collect { peers ->
                    container.connections.onDiscoveredPeers(peers)
                }
            }
            // Keeps trying the last known address even when UDP discovery is
            // blocked (for example after a reboot where the PC is not up yet).
            maintenanceJob = scope.launch {
                while (isActive) {
                    delay(30_000)
                    if (container.connections.sessions.value.none { it.state == SessionState.CONNECTED }) {
                        container.connections.autoConnectTrusted()
                    }
                }
            }

            while (isActive) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    null
                }
                if (client == null) {
                    if (!isActive) break
                    continue
                }
                client.tcpNoDelay = true
                client.keepAlive = true
                container.connections.accept(client)
            }
        }
    }

    private fun openServerSocket(): ServerSocket {
        val preferred = container.settings.tcpPort
        try {
            return ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(preferred))
            }
        } catch (e: IOException) {
            // Port busy: fall back to an ephemeral port. Discovery advertises it.
            return ServerSocket(0)
        }
    }

    private fun stopCore() {
        started = false
        isRunning = false
        container.serviceRunning.value = false
        listenerJob?.cancel()
        listenerJob = null
        discoveryJob?.cancel()
        discoveryJob = null
        maintenanceJob?.cancel()
        maintenanceJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        container.discovery.stop()
        container.connections.closeAll()
        releaseLocks()
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HeyLink::link").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock == null) {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "HeyLink::wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
            // Some Wi-Fi stacks drop UDP broadcasts unless a multicast lock is held.
            multicastLock = wifi.createMulticastLock("HeyLink::discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    override fun onDestroy() {
        stopCore()
        scope.cancel()
        super.onDestroy()
    }
}
