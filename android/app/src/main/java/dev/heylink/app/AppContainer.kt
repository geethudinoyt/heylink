package dev.heylink.app

import android.content.Context
import dev.heylink.app.clipboard.ClipboardSync
import dev.heylink.app.crypto.Identity
import dev.heylink.app.data.Settings
import dev.heylink.app.data.TrustStore
import dev.heylink.app.net.Discovery
import dev.heylink.app.net.SessionManager
import dev.heylink.app.service.NotificationHelper
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Process-wide singletons. Created once by HeyLinkApp; the foreground service
 * and the activities share it.
 */
class AppContainer(val context: Context) {
    val settings = Settings(context)

    /** Generated lazily so P-256 key generation never runs on the main thread. */
    val identity: Identity by lazy { Identity(context) }

    val trustStore = TrustStore(context)
    val clipboard = ClipboardSync(settings)
    val notifications = NotificationHelper(context)
    val discovery = Discovery(settings) { identity }
    val connections = SessionManager(context, this)
    val serviceRunning = MutableStateFlow(false)

    init {
        clipboard.onLocalChange = { text -> connections.broadcastClip(text) }
    }
}
