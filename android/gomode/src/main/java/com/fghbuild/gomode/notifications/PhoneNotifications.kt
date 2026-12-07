// Holds the active notifications of the apps the user selected, in memory only, while notification access lasts.
//
// NotificationCaptureService feeds the one instance GoModeApplication owns. connect() replaces the contents
// with the selected apps' active notifications when access connects and whenever the selection changes;
// post() and remove() follow the system's callbacks, and a post the store skips removes what it replaces;
// disconnect() empties the store and drops the selection, so nothing is captured without access. The store
// keeps at most CAPACITY notifications, newest first: a post adds one or replaces the one with its key and
// moves it to the front, and the oldest falls off.
//
// The store is the only copy. Nothing here writes a notification to disk, a log, or analytics; a consumer
// that does must not exist. It skips Go Mode's own notifications, group summaries, which repeat their
// children, and notifications with neither title nor text.
package com.fghbuild.gomode.notifications

import android.app.Notification
import android.service.notification.StatusBarNotification
import com.fghbuild.gomode.service.boundedModelText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One active notification of a selected app, as the user sees it in the shade. */
data class PhoneNotification(
    /** The system's key, unique among active notifications. */
    val key: String,
    /** The app's label, or its package name when Android does not resolve it. */
    val appName: String,
    val title: String,
    val text: String,
    /** When the app last posted it, in milliseconds since the epoch. */
    val postedAt: Long,
)

class PhoneNotifications(
    private val ownPackage: String,
) {
    private val lock = Any()
    private var apps: Set<String> = emptySet()
    private val mutableNotifications = MutableStateFlow<List<PhoneNotification>>(emptyList())

    /** The captured notifications, newest first; empty without access or without selected apps. */
    val notifications: StateFlow<List<PhoneNotification>> = mutableNotifications.asStateFlow()

    /** Captures from [selected] apps only, starting from [active], the notifications in the shade now. */
    fun connect(
        selected: Set<String>,
        active: List<StatusBarNotification>,
        appName: (String) -> String,
    ) = synchronized(lock) {
        apps = selected - ownPackage
        mutableNotifications.value =
            active
                .mapNotNull { capture(it, appName) }
                .sortedByDescending { it.postedAt }
                .take(CAPACITY)
    }

    /**
     * Adds or replaces [posted] when its app is selected. An update the store skips, such as one that
     * empties its text, removes the notification it replaces.
     */
    fun post(
        posted: StatusBarNotification,
        appName: (String) -> String,
    ) = synchronized(lock) {
        val others = mutableNotifications.value.filter { it.key != posted.key }
        val notification = capture(posted, appName)
        mutableNotifications.value =
            if (notification == null) others else (listOf(notification) + others).take(CAPACITY)
    }

    fun remove(key: String) =
        synchronized(lock) {
            mutableNotifications.value = mutableNotifications.value.filter { it.key != key }
        }

    /** Access ended: forgets every notification and the selection until the next [connect]. */
    fun disconnect() =
        synchronized(lock) {
            apps = emptySet()
            mutableNotifications.value = emptyList()
        }

    private fun capture(
        posted: StatusBarNotification,
        appName: (String) -> String,
    ): PhoneNotification? {
        val notification = posted.notification
        if (posted.packageName !in apps || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text =
            (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
                ?.toString()
                .orEmpty()
        if (title.isBlank() && text.isBlank()) return null
        return PhoneNotification(
            key = posted.key,
            appName = appName(posted.packageName),
            title = title.trim().boundedModelText(TITLE_LIMIT),
            text = text.trim().boundedModelText(TEXT_LIMIT),
            postedAt = posted.postTime,
        )
    }

    companion object {
        /** The most notifications the store keeps; a shade rarely holds more from the apps a user selects. */
        const val CAPACITY = 50

        // Bound each field's memory; consumers cut further for their own budgets.
        const val TITLE_LIMIT = 200
        const val TEXT_LIMIT = 2_000
    }
}
