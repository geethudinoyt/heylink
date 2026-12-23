package dev.heylink.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.heylink.app.data.PeerRecord
import dev.heylink.app.databinding.ActivityMainBinding
import dev.heylink.app.databinding.DialogConnectIpBinding
import dev.heylink.app.databinding.DialogPinBinding
import dev.heylink.app.net.PairingRequest
import dev.heylink.app.net.PairPayload
import dev.heylink.app.net.SessionInfo
import dev.heylink.app.net.SessionState
import dev.heylink.app.service.LinkService
import dev.heylink.app.transfer.FileSource
import dev.heylink.app.ui.DiscoveredPeerAdapter
import dev.heylink.app.ui.SessionAdapter
import dev.heylink.app.ui.TrustedPeerAdapter
import dev.heylink.app.util.AppVisibility
import dev.heylink.app.wifi.HotspotHelper
import dev.heylink.app.wifi.WifiDirectHelper
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var container: AppContainer
    private lateinit var sessionAdapter: SessionAdapter
    private lateinit var discoveredAdapter: DiscoveredPeerAdapter
    private lateinit var trustedAdapter: TrustedPeerAdapter
    private lateinit var wifiDirect: WifiDirectHelper
    private lateinit var hotspot: HotspotHelper

    private var pinDialog: AlertDialog? = null
    private var shownPairingId: String? = null
    private var waitingPairing: PairingRequest? = null
    private var latestSessions: List<SessionInfo> = emptyList()
    private var pendingSendSession: String? = null
    private var pendingSendPeer: String? = null
    private var pendingWifiAction: (() -> Unit)? = null

    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener { sendLocalClipboard() }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            pendingSendSession = null
            pendingSendPeer = null
            return@registerForActivityResult
        }
        val source = FileSource.fromUri(this, uri)
        val sessionId = pendingSendSession
        val peerId = pendingSendPeer
        pendingSendSession = null
        pendingSendPeer = null
        when {
            sessionId != null -> container.connections.sendToSession(sessionId, source)
            peerId != null -> container.connections.sendToPeer(peerId, source)
            latestSessions.size == 1 -> container.connections.sendToSession(latestSessions.first().sessionId, source)
            latestSessions.isEmpty() -> showMessage(getString(R.string.no_connected_device))
            else -> chooseSession { container.connections.sendToSession(it, source) }
        }
    }

    private val wifiPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        val action = pendingWifiAction
        pendingWifiAction = null
        if (action != null && results.values.all { it }) {
            action()
        } else {
            showMessage(getString(R.string.wifi_permission_needed))
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents != null) handlePairPayload(contents)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = (application as HeyLinkApp).container
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setSupportActionBar(binding.toolbar)

        sessionAdapter = SessionAdapter(
            onSend = { sessionId ->
                pendingSendSession = sessionId
                pendingSendPeer = null
                openDocument.launch(arrayOf("*/*"))
            },
            onDisconnect = { sessionId -> container.connections.disconnectSession(sessionId) },
        )
        discoveredAdapter = DiscoveredPeerAdapter { peer ->
            container.connections.connect(peer.host, peer.port, pairIntent = true)
        }
        trustedAdapter = TrustedPeerAdapter(
            onSend = { peer ->
                pendingSendPeer = peer.id
                pendingSendSession = null
                openDocument.launch(arrayOf("*/*"))
            },
            onForget = { peer -> confirmForget(peer) },
        )

        binding.sessionList.layoutManager = LinearLayoutManager(this)
        binding.sessionList.adapter = sessionAdapter
        binding.discoveredList.layoutManager = LinearLayoutManager(this)
        binding.discoveredList.adapter = discoveredAdapter
        binding.trustedList.layoutManager = LinearLayoutManager(this)
        binding.trustedList.adapter = trustedAdapter

        wifiDirect = WifiDirectHelper(this) { text -> runOnUiThread { showWifiInfo(text) } }
        hotspot = HotspotHelper(this) { text -> runOnUiThread { showWifiInfo(text) } }
        wifiDirect.register()

        binding.startStopButton.setOnClickListener { toggleService() }
        binding.connectIpButton.setOnClickListener { showConnectDialog() }
        binding.scanQrButton.setOnClickListener { startQrScan() }
        binding.sendFileButton.setOnClickListener {
            pendingSendSession = null
            pendingSendPeer = null
            openDocument.launch(arrayOf("*/*"))
        }
        binding.settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        binding.wifiDirectButton.setOnClickListener { ensureWifiPermission { wifiDirect.createGroup() } }
        binding.hotspotButton.setOnClickListener { ensureWifiPermission { hotspot.start() } }

        collectState()
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        AppVisibility.activitiesVisible = true
    }

    override fun onStop() {
        AppVisibility.activitiesVisible = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        container.clipboard.activityWriter = { text ->
            runOnUiThread {
                val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                manager.setPrimaryClip(ClipData.newPlainText("HeyLink", text))
            }
        }
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.addPrimaryClipChangedListener(clipboardListener)
        updateClipboardMode()
    }

    override fun onPause() {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.removePrimaryClipChangedListener(clipboardListener)
        container.clipboard.activityWriter = null
        super.onPause()
    }

    override fun onDestroy() {
        pinDialog?.dismiss()
        pinDialog = null
        if (::hotspot.isInitialized) hotspot.stop()
        if (::wifiDirect.isInitialized) wifiDirect.unregister()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ state

    private fun collectState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    container.connections.sessions.collect { sessions ->
                        latestSessions = sessions
                        sessionAdapter.submit(sessions)
                        binding.sessionEmpty.visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE
                        checkWaitingPairing(sessions)
                    }
                }
                launch {
                    container.discovery.peers.collect { peers ->
                        discoveredAdapter.submit(peers)
                        binding.discoveredEmpty.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    container.trustStore.peers.collect { peers ->
                        trustedAdapter.submit(peers)
                        binding.trustedEmpty.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    container.serviceRunning.collect { running -> updateServiceUi(running) }
                }
                launch {
                    container.connections.pairingRequest.collect { request -> showPairing(request) }
                }
                launch {
                    container.connections.events.collect { message -> showMessage(message) }
                }
                launch {
                    container.clipboard.pendingText.collect { text ->
                        if (text != null) showPendingClipboard(text)
                    }
                }
            }
        }
    }

    private fun updateServiceUi(running: Boolean) {
        binding.startStopButton.setText(if (running) R.string.stop_service else R.string.start_service)
        binding.statusText.text = if (running) {
            getString(R.string.status_running, container.settings.lastListenPort)
        } else {
            getString(R.string.status_stopped)
        }
    }

    private fun updateClipboardMode() {
        binding.clipboardModeText.text = if (container.settings.clipboardSync) {
            getString(R.string.clipboard_mode_in_app)
        } else {
            getString(R.string.clipboard_mode_off)
        }
    }

    // --------------------------------------------------------------- actions

    private fun toggleService() {
        if (LinkService.isRunning) {
            LinkService.stop(this)
        } else {
            ensureNotificationPermission()
            LinkService.start(this)
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun ensureWifiPermission(action: () -> Unit) {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (needed.isEmpty()) {
            action()
        } else {
            pendingWifiAction = action
            wifiPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun showConnectDialog() {
        val dialogBinding = DialogConnectIpBinding.inflate(layoutInflater)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.connect_by_ip)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.connect) { _, _ ->
                val raw = dialogBinding.hostPortInput.text?.toString()?.trim().orEmpty()
                if (raw.startsWith("heylink://", ignoreCase = true)) {
                    handlePairPayload(raw)
                    return@setPositiveButton
                }
                val host: String
                val port: Int
                if (raw.contains(':')) {
                    host = raw.substringBeforeLast(':').trim()
                    port = raw.substringAfterLast(':').toIntOrNull() ?: 47820
                } else {
                    host = raw
                    port = 47820
                }
                if (host.isEmpty() || port !in 1..65535) {
                    showMessage(getString(R.string.invalid_address))
                    return@setPositiveButton
                }
                container.connections.connect(host, port, pairIntent = dialogBinding.pairCheckbox.isChecked)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun chooseSession(onChosen: (String) -> Unit) {
        val sessions = latestSessions.filter { it.state == SessionState.CONNECTED }
        if (sessions.isEmpty()) {
            showMessage(getString(R.string.no_connected_device))
            return
        }
        val labels = sessions.map { "${it.peerName} (${it.address})" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.choose_device)
            .setItems(labels) { _, which -> onChosen(sessions[which].sessionId) }
            .show()
    }

    private fun confirmForget(peer: PeerRecord) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.forget_device)
            .setMessage(getString(R.string.forget_confirm, peer.name))
            .setPositiveButton(R.string.forget) { _, _ ->
                container.trustStore.remove(peer.id)
                container.connections.disconnectPeer(peer.id)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // -------------------------------------------------------------- pairing

    private fun showPairing(request: PairingRequest?) {
        if (request == null) {
            // Keep the PIN of a confirmed pairing visible until the session settles,
            // so both devices can compare the numbers at the same time.
            if (waitingPairing != null) return
            pinDialog?.dismiss()
            pinDialog = null
            shownPairingId = null
            return
        }
        if (request.id == shownPairingId && pinDialog?.isShowing == true) return
        pinDialog?.dismiss()
        waitingPairing = null
        shownPairingId = request.id

        val dialogBinding = DialogPinBinding.inflate(layoutInflater)
        dialogBinding.peerText.text = getString(R.string.pair_with, request.peerName)
        dialogBinding.pinText.text = formatPin(request.pin)

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .setCancelable(false)
            .setPositiveButton(R.string.pin_matches) { _, _ -> }
            .setNegativeButton(R.string.pin_cancel) { _, _ -> }
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            val negative = dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)

            positive.setOnClickListener {
                container.connections.resolvePairing(request.id, true)
                waitingPairing = request
                positive.isEnabled = false
                negative.setText(R.string.disconnect)
                negative.setOnClickListener {
                    container.connections.disconnectPeer(request.peerId)
                    waitingPairing = null
                    dialog.dismiss()
                }
                dialogBinding.statusText.visibility = View.VISIBLE
                dialogBinding.statusText.setText(R.string.waiting_for_peer)
            }
            negative.setOnClickListener {
                container.connections.resolvePairing(request.id, false)
                waitingPairing = null
                dialog.dismiss()
            }
        }
        dialog.show()
        pinDialog = dialog
    }

    private fun checkWaitingPairing(sessions: List<SessionInfo>) {
        val waiting = waitingPairing ?: return
        val stillPending = sessions.any {
            it.peerId == waiting.peerId && it.state in setOf(
                SessionState.CONNECTING,
                SessionState.HANDSHAKING,
                SessionState.PAIRING,
                SessionState.AUTHENTICATING,
            )
        }
        if (!stillPending) {
            waitingPairing = null
            shownPairingId = null
            pinDialog?.dismiss()
            pinDialog = null
        }
    }

    private fun formatPin(pin: String): String =
        if (pin.length == 6) "${pin.substring(0, 3)} ${pin.substring(3)}" else pin

    // ------------------------------------------------------------ clipboard

    private fun sendLocalClipboard() {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = manager.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).coerceToText(this)?.toString() ?: return
        container.clipboard.onLocalClipboard(text)
    }

    private fun showPendingClipboard(text: String) {
        Snackbar.make(binding.root, getString(R.string.clipboard_pending, text.take(80)), Snackbar.LENGTH_INDEFINITE)
            .setAction(R.string.copy) {
                val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                manager.setPrimaryClip(ClipData.newPlainText("HeyLink", text))
                container.clipboard.consumePending()
            }
            .show()
    }

    // --------------------------------------------------------------- sharing

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        when (intent.action) {
            Intent.ACTION_SEND -> container.connections.shareIncoming(text, streamUris(intent, multiple = false))
            Intent.ACTION_SEND_MULTIPLE -> container.connections.shareIncoming(text, streamUris(intent, multiple = true))
            Intent.ACTION_VIEW -> intent.data?.toString()?.let { handlePairPayload(it) }
        }
    }

    private fun startQrScan() {
        val options = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(getString(R.string.scan_prompt))
            .setBeepEnabled(false)
            .setOrientationLocked(false)
        qrScanLauncher.launch(options)
    }

    private fun handlePairPayload(raw: String) {
        val payload = PairPayload.parse(raw)
        if (payload == null) {
            showMessage(getString(R.string.invalid_pair_code))
            return
        }
        if (!LinkService.isRunning) {
            ensureNotificationPermission()
            LinkService.start(this)
        }
        container.connections.connect(
            host = payload.host,
            port = payload.port,
            pairIntent = true,
            expectedFingerprint = payload.fingerprint,
            qrToken = payload.token,
        )
        showMessage(getString(R.string.scan_connecting, payload.host))
    }

    @Suppress("DEPRECATION")
    private fun streamUris(intent: Intent, multiple: Boolean): List<Uri> {
        return if (Build.VERSION.SDK_INT >= 33) {
            if (multiple) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
            } else {
                listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            }
        } else {
            if (multiple) {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
            } else {
                listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            }
        }
    }

    // --------------------------------------------------------------- helpers

    private fun showWifiInfo(text: String) {
        binding.wifiInfoText.text = text
        binding.wifiInfoText.visibility = View.VISIBLE
    }

    private fun showMessage(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
    }
}
