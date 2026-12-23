package dev.heylink.app.wifi

import android.app.Activity
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import dev.heylink.app.R

/**
 * Local-only hotspot helper: the phone shares its Wi-Fi with the Windows
 * laptop. Shows the SSID and passphrase assigned by the system.
 */
class HotspotHelper(
    private val activity: Activity,
    private val onInfo: (String) -> Unit,
) {
    private val wifi: WifiManager? =
        activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    fun start() {
        val manager = wifi
        if (manager == null) {
            onInfo(activity.getString(R.string.hotspot_unsupported))
            return
        }
        if (reservation != null) {
            onInfo(activity.getString(R.string.hotspot_running))
            return
        }
        try {
            manager.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    @Suppress("DEPRECATION")
                    override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                        reservation = res
                        val config = res.wifiConfiguration
                        val ssid = config?.SSID?.trim('"') ?: "-"
                        val password = config?.preSharedKey?.trim('"') ?: "-"
                        onInfo(activity.getString(R.string.hotspot_info, ssid, password))
                    }

                    override fun onStopped() {
                        reservation = null
                        onInfo(activity.getString(R.string.hotspot_stopped))
                    }

                    override fun onFailed(reason: Int) {
                        onInfo(activity.getString(R.string.hotspot_failed, reason))
                    }
                },
                Handler(Looper.getMainLooper()),
            )
        } catch (e: SecurityException) {
            onInfo(activity.getString(R.string.wifi_permission_needed))
        } catch (e: IllegalStateException) {
            onInfo(activity.getString(R.string.hotspot_failed, -1))
        }
    }

    fun stop() {
        runCatching { reservation?.close() }
        reservation = null
    }
}
