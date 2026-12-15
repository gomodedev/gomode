// Holds the active notifications of every unblocked app, in memory only, while notification access lasts.
//
// NotificationCaptureService feeds the one instance GoModeApplication owns. connect() replaces the contents
// with the active notifications of the apps outside the blocklist when access connects and whenever the
// blocklist changes, so blocking an app drops its notifications; post() and remove() follow the system's
// callbacks, and a post the store skips removes what it replaces; disconnect() empties the store, and the
// store captures nothing until the next connect(), so nothing is captured without access. The store
// keeps at most CAPACITY notifications, newest first: a post adds one or replaces the one with its key and
// moves it to the front, and the oldest falls off. Each notification records whether its latest post alerts:
// an update of one the store holds does not when the app marks it FLAG_ONLY_ALERT_ONCE, as Android does not
// sound for it, or FLAG_ONGOING_EVENT, as media and progress notifications update continually. connect()
// treats every notification as a first post.
//
// Each notification gets a short ID, "n" and a serial number, when the store gains it; an update and a
// connect() that still finds it keep it, so the ID stays the same while the notification stays in the
// store. The store never reuses an ID, so a removed notification's ID names no other one. A notification
// the store drops and gains again gets a new ID.
//
// Each notification also records whether the user can swipe it away (clearable: neither ongoing nor
// FLAG_NO_CLEAR), whether it is live: ongoing, and either of CATEGORY_NAVIGATION, as turn-by-turn navigation
// posts, or promoted by Android 16 as a Live Update (FLAG_PROMOTED_ONGOING), such as a ride or a delivery
// the user follows as it changes; its small icon, the status-bar icon its app set, and, for a Notification.MessagingStyle
// notification, its last MESSAGES_LIMIT messages.
//
// dismiss() cancels a clearable notification by ID through the connected listener, as a swipe does; connect()
// receives the listener's cancel and disconnect() drops it. The listener's removal callback then removes the
// notification from the store.
//
// The store is the app's only copy: nothing in the Android app writes a notification or its icon to disk, a
// log, or analytics, and a consumer that does must not exist. The read_notifications voice tool and the voice
// conversation's context send them to the model; see NotificationTools for where they go. The store captures
// Go Mode's own notifications like any other app's, so its service alerts reach the glasses and the voice
// tools. It skips group summaries, which repeat their children, and notifications with neither title nor text.
package com.fghbuild.gomode.notifications

import android.app.Notification
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Parcelable
import android.service.notification.StatusBarNotification
import com.fghbuild.gomode.service.boundedModelText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One active notification of an app the user does not block, as the user sees it in the shade. */
data class PhoneNotification(
    /** The system's key, unique among active notifications. */
    val key: String,
    /** The posting app's package name. */
    val packageName: String,
    /** The store's short ID, stable while the store holds the notification; see the store's header. */
    val id: String,
    /** The app's label, or its package name when Android does not resolve it. */
    val appName: String,
    val title: String,
    val text: String,
    /** When the app last posted it, in milliseconds since the epoch. */
    val postedAt: Long,
    /** Whether that post alerts the user: false for a quiet update, as the store's header says. */
    val alerts: Boolean,
    /** Whether the user can swipe it away: false for ongoing ones such as media, navigation, or downloads. */
    val clearable: Boolean,
    /** Whether it reports an activity the user follows while it lasts, as the store's header says. */
    val live: Boolean,
    /** A messaging-style notification's last messages, oldest first; empty for other styles. */
    val messages: List<PhoneMessage>,
    /**
     * The status-bar icon its app set, usually a resource of that app that a context loads; null when it
     * set none. Android draws it as a mask in one colour.
     */
    val icon: Icon?,
)

/** One message of a messaging-style notification. */
data class PhoneMessage(
    /** Who wrote it, empty when the app does not name them; null when the user did. */
    val sender: String?,
    val text: String,
)

/** What [PhoneNotifications.dismiss] did. */
enum class Dismissal {
    DISMISSED,

    /** The store does not hold the ID: the notification left the phone, or its app replaced it. */
    GONE,

    /** The user cannot swipe it away. */
    NOT_CLEARABLE,

    /** No listener is connected: notification access is off. */
    NOT_CONNECTED,
}

class PhoneNotifications {
    private val lock = Any()
    private var blocked: Set<String> = emptySet()
    private var serial = 0L

    // The connected listener's cancelNotification; null while disconnected.
    private var cancel: ((key: String) -> Unit)? = null
    private val mutableNotifications = MutableStateFlow<List<PhoneNotification>>(emptyList())

    /** The captured notifications, newest first; empty without access. */
    val notifications: StateFlow<List<PhoneNotification>> = mutableNotifications.asStateFlow()

    /** Whether the store captures: a listener is connected, so Go Mode has notification access. */
    val capturing: Boolean get() = synchronized(lock) { cancel != null }

    /**
     * Captures from every app but the [blocked] ones, starting from [active], the notifications in the shade
     * now. [cancel] cancels a notification by key through the connected listener.
     */
    fun connect(
        blocked: Set<String>,
        active: List<StatusBarNotification>,
        cancel: (key: String) -> Unit,
        appName: (String) -> String,
    ) = synchronized(lock) {
        this.blocked = blocked
        this.cancel = cancel
        val held = mutableNotifications.value.associateBy { it.key }
        mutableNotifications.value =
            active
                .mapNotNull { capture(it, appName, held[it.key], update = false) }
                .sortedByDescending { it.postedAt }
                .take(CAPACITY)
    }

    /**
     * Adds or replaces [posted] while connected, unless its app is blocked. An update the store skips, such
     * as one that empties its text, removes the notification it replaces.
     */
    fun post(
        posted: StatusBarNotification,
        appName: (String) -> String,
    ) = synchronized(lock) {
        val held = mutableNotifications.value
        val previous = held.firstOrNull { it.key == posted.key }
        val others = held.filter { it.key != posted.key }
        val notification = capture(posted, appName, previous, update = previous != null)
        mutableNotifications.value =
            if (notification == null) others else (listOf(notification) + others).take(CAPACITY)
    }

    fun remove(key: String) =
        synchronized(lock) {
            mutableNotifications.value = mutableNotifications.value.filter { it.key != key }
        }

    /** Access ended: forgets every notification and captures nothing until the next [connect]. */
    fun disconnect() =
        synchronized(lock) {
            cancel = null
            mutableNotifications.value = emptyList()
        }

    /**
     * Dismisses the notification with [id] as a swipe would, when the store holds it and the user can swipe it
     * away. The store drops it when the listener reports the removal.
     */
    fun dismiss(id: String): Dismissal {
        val (cancelling, key) =
            synchronized(lock) {
                val cancelling = cancel ?: return Dismissal.NOT_CONNECTED
                val notification = mutableNotifications.value.firstOrNull { it.id == id } ?: return Dismissal.GONE
                if (!notification.clearable) return Dismissal.NOT_CLEARABLE
                cancelling to notification.key
            }
        return try {
            cancelling(key)
            Dismissal.DISMISSED
        } catch (_: SecurityException) {
            // Android dropped the listener before onListenerDisconnected arrived.
            Dismissal.NOT_CONNECTED
        }
    }

    private fun capture(
        posted: StatusBarNotification,
        appName: (String) -> String,
        previous: PhoneNotification?,
        update: Boolean,
    ): PhoneNotification? {
        val notification = posted.notification
        if (cancel == null ||
            posted.packageName in blocked ||
            notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
        ) {
            return null
        }
        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text =
            (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
                ?.toString()
                .orEmpty()
        if (title.isBlank() && text.isBlank()) return null
        return PhoneNotification(
            key = posted.key,
            packageName = posted.packageName,
            id = previous?.id ?: "n${++serial}",
            appName = appName(posted.packageName),
            title = title.trim().boundedModelText(TITLE_LIMIT),
            text = text.trim().boundedModelText(TEXT_LIMIT),
            postedAt = posted.postTime,
            alerts = !update || (notification.flags and QUIET_UPDATE_FLAGS) == 0,
            clearable = posted.isClearable && !posted.isOngoing,
            live = posted.isOngoing && followed(notification),
            messages = messages(extras.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable::class.java)),
            icon = notification.smallIcon,
        )
    }

    // Whether [notification] is navigation, or Android 16 or later promoted it as a Live Update; earlier
    // releases promote none.
    private fun followed(notification: Notification): Boolean =
        notification.category == Notification.CATEGORY_NAVIGATION ||
            (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
                    notification.flags and Notification.FLAG_PROMOTED_ONGOING != 0
            )

    // The last MESSAGES_LIMIT messages of a MessagingStyle's EXTRA_MESSAGES that have text.
    private fun messages(bundles: Array<Parcelable>?): List<PhoneMessage> =
        Notification.MessagingStyle.Message
            .getMessagesFromBundleArray(bundles)
            .mapNotNull { message ->
                val text =
                    message.text
                        ?.toString()
                        ?.trim()
                        .orEmpty()
                if (text.isEmpty()) return@mapNotNull null
                // A message without a sender is the user's own, as MessagingStyle defines it; Android builds
                // senderPerson from the legacy sender name too.
                val sender =
                    message.senderPerson?.let {
                        it.name
                            ?.toString()
                            ?.trim()
                            .orEmpty()
                    }
                PhoneMessage(sender?.boundedModelText(TITLE_LIMIT), text.boundedModelText(TEXT_LIMIT))
            }.takeLast(MESSAGES_LIMIT)

    companion object {
        /** The most notifications the store keeps; a shade rarely holds more. */
        const val CAPACITY = 50

        // An update of a notification with any of these flags does not alert.
        private const val QUIET_UPDATE_FLAGS = Notification.FLAG_ONLY_ALERT_ONCE or Notification.FLAG_ONGOING_EVENT

        // Bound each field's memory; consumers cut further for their own budgets.
        const val TITLE_LIMIT = 200
        const val TEXT_LIMIT = 2_000

        /** The most messages the store keeps of a messaging-style notification, the newest. */
        const val MESSAGES_LIMIT = 3
    }
}
