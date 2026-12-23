package dev.heylink.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.heylink.app.HeyLinkApp

/**
 * Optional notification mirroring: forwards notifications from other apps to
 * the paired PC. The user grants notification access in Android settings;
 * nothing leaves the device except to trusted peers.
 */
class NotificationRelayService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val posted = sbn ?: return
        if (posted.packageName == packageName) return
        val notification = posted.notification ?: return
        if (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        val extras = notification.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (
            extras.getCharSequence(Notification.EXTRA_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            )?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return

        val app = try {
            packageManager
                .getApplicationLabel(packageManager.getApplicationInfo(posted.packageName, 0))
                .toString()
        } catch (e: Exception) {
            posted.packageName
        }

        val container = (application as HeyLinkApp).container
        container.connections.broadcastNotification(app, title, text)
    }
}
