package dev.heylink.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.heylink.app.MainActivity
import dev.heylink.app.R
import java.util.concurrent.atomic.AtomicInteger

/** All HeyLink notifications and channels in one place. */
class NotificationHelper(private val context: Context) {
    private val manager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun createChannels() {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, context.getString(R.string.channel_service), NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_TRANSFER, context.getString(R.string.channel_transfer), NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MESSAGES, context.getString(R.string.channel_messages), NotificationManager.IMPORTANCE_DEFAULT),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_PAIRING, context.getString(R.string.channel_pairing), NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 200, 100, 200)
            },
        )
    }

    fun serviceNotification(text: String): Notification {
        val stop = PendingIntent.getService(
            context,
            1,
            Intent(context, LinkService::class.java).setAction(LinkService.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(R.drawable.ic_notification, context.getString(R.string.stop_service), stop)
            .build()
    }

    fun updateService(text: String) {
        manager.notify(SERVICE_NOTIFICATION_ID, serviceNotification(text))
    }

    fun showTransferProgress(id: Int, name: String, bytes: Long, total: Long, incoming: Boolean) {
        val title = context.getString(if (incoming) R.string.transfer_receiving else R.string.transfer_sending, name)
        val builder = NotificationCompat.Builder(context, CHANNEL_TRANSFER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openAppIntent())
        if (total > 0) {
            val progress = ((bytes.toDouble() / total.toDouble()) * 1000.0).toInt().coerceIn(0, 1000)
            builder.setProgress(1000, progress, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        manager.notify(id, builder.build())
    }

    fun showTransferComplete(id: Int, name: String, incoming: Boolean) {
        val notification = NotificationCompat.Builder(context, CHANNEL_TRANSFER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(if (incoming) R.string.transfer_received else R.string.transfer_sent))
            .setContentText(name)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        manager.notify(id, notification)
    }

    fun showTransferFailed(id: Int, name: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_TRANSFER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.transfer_failed))
            .setContentText(name)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        manager.notify(id, notification)
    }

    fun cancelTransfer(id: Int) {
        manager.cancel(id)
    }

    fun showPairingRequest(requestId: String, peerName: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_PAIRING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.pairing_notification_title))
            .setContentText(context.getString(R.string.pairing_notification_text, peerName))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        manager.notify(pairingNotificationId(requestId), notification)
    }

    fun cancelPairingRequest(requestId: String) {
        manager.cancel(pairingNotificationId(requestId))
    }

    fun showTextReceived(peerName: String, text: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.text_received_from, peerName))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        manager.notify(nextTransferId(), notification)
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun pairingNotificationId(requestId: String): Int =
        2000 + ((requestId.hashCode() and 0x7FFFFFFF) % 1000)

    companion object {
        const val CHANNEL_SERVICE = "heylink_service"
        const val CHANNEL_TRANSFER = "heylink_transfer"
        const val CHANNEL_PAIRING = "heylink_pairing"
        const val CHANNEL_MESSAGES = "heylink_messages"
        const val SERVICE_NOTIFICATION_ID = 1

        private val transferIds = AtomicInteger(100)

        fun nextTransferId(): Int = transferIds.incrementAndGet()
    }
}
