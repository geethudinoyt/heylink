package dev.heylink.app.wifi

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import androidx.core.content.ContextCompat
import dev.heylink.app.R

/**
 * Thin Wi-Fi Direct helper. Creates a group (the phone becomes group owner,
 * usually 192.168.49.1) and reports the network name/passphrase so the Windows
 * side can join. Every call degrades to a message when the device or the
 * permission does not allow it.
 */
class WifiDirectHelper(
    private val activity: Activity,
    private val onInfo: (String) -> Unit,
) {
    private val manager: WifiP2pManager? =
        activity.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager?
    private val channel: WifiP2pManager.Channel? =
        manager?.initialize(activity, activity.mainLooper, null)
    private var receiver: BroadcastReceiver? = null

    fun register() {
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        val newReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val enabled =
                            intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        if (!enabled) onInfo(activity.getString(R.string.wifi_direct_disabled))
                    }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        val networkInfo = intent.networkInfo()
                        val p2pInfo = intent.p2pInfo()
                        if (networkInfo?.isConnected == true && p2pInfo != null) {
                            requestGroupInfo(p2pInfo.groupOwnerAddress?.hostAddress ?: "192.168.49.1")
                        }
                    }
                }
            }
        }
        receiver = newReceiver
        ContextCompat.registerReceiver(activity, newReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun unregister() {
        receiver?.let { runCatching { activity.unregisterReceiver(it) } }
        receiver = null
    }

    fun createGroup() {
        val m = manager
        val c = channel
        if (m == null || c == null || !activity.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            onInfo(activity.getString(R.string.wifi_direct_unsupported))
            return
        }
        try {
            m.createGroup(c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    onInfo(activity.getString(R.string.wifi_direct_creating))
                    requestGroupInfo("192.168.49.1")
                }

                override fun onFailure(reason: Int) {
                    onInfo(activity.getString(R.string.wifi_direct_failed, reasonText(reason)))
                }
            })
        } catch (e: SecurityException) {
            onInfo(activity.getString(R.string.wifi_permission_needed))
        }
    }

    private fun requestGroupInfo(ownerAddress: String) {
        val m = manager ?: return
        val c = channel ?: return
        try {
            m.requestGroupInfo(c) { group ->
                if (group == null) return@requestGroupInfo
                val text = buildString {
                    append(activity.getString(R.string.wifi_direct_group_header))
                    append('\n')
                    append("Network: ").append(group.networkName ?: "-")
                    append('\n')
                    append("Passphrase: ").append(group.passphrase ?: "-")
                    append('\n')
                    append("Host address: ").append(ownerAddress)
                }
                onInfo(text)
            }
        } catch (e: SecurityException) {
            onInfo(activity.getString(R.string.wifi_permission_needed))
        }
    }

    private fun reasonText(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "not supported"
        WifiP2pManager.BUSY -> "busy"
        WifiP2pManager.ERROR -> "internal error"
        else -> "reason $reason"
    }

    @Suppress("DEPRECATION")
    private fun Intent.networkInfo(): NetworkInfo? =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
        } else {
            getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
        }

    @Suppress("DEPRECATION")
    private fun Intent.p2pInfo(): WifiP2pInfo? =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
        } else {
            getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
        }
}
