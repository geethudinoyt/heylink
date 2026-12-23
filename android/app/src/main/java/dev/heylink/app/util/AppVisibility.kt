package dev.heylink.app.util

/**
 * Whether a HeyLink activity is currently started. Used to decide between
 * showing an in-app pairing dialog and posting a high-priority notification.
 */
object AppVisibility {
    @Volatile
    var activitiesVisible: Boolean = false
}
