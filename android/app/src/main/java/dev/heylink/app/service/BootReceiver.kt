package dev.heylink.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.heylink.app.data.Settings

/** Restarts the foreground link service after boot when autostart is enabled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != ACTION_QUICKBOOT) return
        if (!Settings(context).autostart) return
        runCatching { LinkService.start(context) }
    }

    private companion object {
        const val ACTION_QUICKBOOT = "android.intent.action.QUICKBOOT_POWERON"
    }
}
