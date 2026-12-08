// Shows each new notification of the apps the user selected on connected glasses, between voice sessions.
//
// A notification is new when the store gains it, or an update of it that alerts (see
// PhoneNotification.alerts), posted within the last GLASSES_NOTIFICATION_RECENT_MS: one an app posts
// or updates now. An update Android would not alert for, one marked FLAG_ONLY_ALERT_ONCE, or any
// update of an ongoing notification such as media playback or a download's progress, does not show
// again; the first post of an ongoing notification shows once. The older notifications that a new
// app selection or a listener that binds again adds to the store stay off the glasses.
//
// The glasses show one notification at a time, as glassesNotificationText fits it on one screen,
// for GLASSES_NOTIFICATION_MS after they draw it: long enough for a glance at a few lines, short
// enough that the display returns to what it showed. Up to GLASSES_NOTIFICATION_QUEUE new
// notifications wait or show, oldest first, so a burst reads in order; a newer one drops the oldest,
// even the one showing. An update of one that waits or shows keeps its place and shows its latest
// text; a quiet update of the one that shows leaves its time running, so a notification that changes
// every second, such as a navigation estimate, still goes down on time, and an alerting update starts
// its time again. A notification removed from the store leaves the queue and, if it shows, the
// glasses. The next notification replaces the one before directly, without the frame between them.
//
// While a voice session runs, the transcript and held tool content keep the display: the notification
// that shows goes down and waits, with new ones, in the queue until the session ends, then shows again
// whole. With the setting off or no glasses connected, the queue empties and nothing new joins it, so
// connecting glasses never replays older notifications.
//
// Notification text reaches the glasses only: nothing here logs it (see PhoneNotifications).
package com.fghbuild.gomode.glasses

import com.fghbuild.gomode.notifications.PhoneNotification
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** How long glasses show a phone notification after they draw it. */
internal const val GLASSES_NOTIFICATION_MS = 5_000L

/** How old a notification's post may be when the store gains it for it to count as new. */
internal const val GLASSES_NOTIFICATION_RECENT_MS = 10_000L

/** How many new phone notifications wait for, or hold, the glasses. */
internal const val GLASSES_NOTIFICATION_QUEUE = 3

private const val SEPARATOR = " · "
private const val ELLIPSIS = "…"
private val WHITESPACE = Regex("\\s+")
private val WORD_BREAKS = charArrayOf(' ', '\n')

/**
 * Shows each new notification of [notifications], the store's newest-first list, on [glasses] while
 * [enabled] holds, as the header says. Returns only when cancelled.
 */
internal suspend fun showPhoneNotifications(
    notifications: StateFlow<List<PhoneNotification>>,
    enabled: Flow<Boolean>,
    glasses: GlassesOwner,
) = coroutineScope {
    val on = enabled.stateIn(this, SharingStarted.Eagerly, false)
    val screen = glasses.screen.stateIn(this, SharingStarted.Eagerly, null)
    // The notifications that wait or show, oldest first.
    val queue = MutableStateFlow<List<Queued>>(emptyList())
    val fresh = FreshNotifications()
    launch {
        notifications.collect { list ->
            val added = fresh.of(list, System.currentTimeMillis())
            val present = list.mapTo(HashSet()) { it.key }
            val joining = if (on.value && screen.value != null) added else emptyList()
            queue.update { queued ->
                val next = queued.filterTo(mutableListOf()) { it.key in present }
                for (notification in joining) {
                    val entry = Queued(notification.key, notification.postedAt)
                    val place = next.indexOfFirst { it.key == entry.key }
                    if (place >= 0) next[place] = entry else next += entry
                }
                next.takeLast(GLASSES_NOTIFICATION_QUEUE)
            }
        }
    }
    launch {
        combine(on, screen) { enabled, connected -> enabled && connected != null }
            .collect { open -> if (!open) queue.value = emptyList() }
    }
    combine(queue, on, screen, glasses.voiceRuns) { queued, enabled, connected, voice ->
        queued.firstOrNull()?.takeIf { enabled && connected != null && !voice }
    }.distinctUntilChanged()
        .collectLatest { head ->
            if (head == null) {
                glasses.endNotification()
                return@collectLatest
            }
            // Quiet updates change the text in place; the time runs from the first draw of this post.
            val text =
                combine(notifications, screen.filterNotNull()) { list, connected ->
                    list
                        .firstOrNull { it.key == head.key }
                        ?.let { glassesNotificationText(it, connected.screenFit) }
                }.filterNotNull().distinctUntilChanged()
            glasses.showNotification(text)
            queue.update { queued -> queued.filter { it.key != head.key } }
        }
}

// A notification that waits or shows: its [key] and the time of its latest alerting post, which
// starts its time again.
private data class Queued(
    val key: String,
    val postedAt: Long,
)

/**
 * Picks the notifications of each store list that are new, as the header says, oldest first: posts
 * that the previous list did not hold, made at most [GLASSES_NOTIFICATION_RECENT_MS] before [now], that
 * alert or whose key the previous list lacked. The store's StateFlow conflates, so a first post and a
 * quiet update of it can arrive together as the quiet update; it is still the notification's first.
 */
private class FreshNotifications {
    // The post time of each notification in the previous list, by key.
    private var held = emptyMap<String, Long>()

    fun of(
        list: List<PhoneNotification>,
        now: Long,
    ): List<PhoneNotification> {
        val fresh =
            list
                .filter {
                    (it.key !in held || it.alerts) &&
                        held[it.key] != it.postedAt &&
                        it.postedAt >= now - GLASSES_NOTIFICATION_RECENT_MS
                }.sortedBy { it.postedAt }
        held = list.associate { it.key to it.postedAt }
        return fresh
    }
}

/**
 * The text glasses show for [notification]: its app and title on the first line, then its text, with
 * runs of whitespace as one space. When one screen of [fit] does not show it whole, the text keeps
 * its start, cut after a word, and an ellipsis marks the cut.
 */
internal fun glassesNotificationText(
    notification: PhoneNotification,
    fit: ScreenFit,
): String {
    fun oneLine(text: String) = text.trim().replace(WHITESPACE, " ")
    val heading = listOf(notification.appName, notification.title).map(::oneLine).filter { it.isNotEmpty() }
    val whole = listOf(heading.joinToString(SEPARATOR), oneLine(notification.text)).filter { it.isNotEmpty() }
    val text = whole.joinToString("\n")
    if (fit.fits(text)) return text
    // Bisects the longest start of [text] that fits with the ellipsis.
    var fitting = 0
    var tooLong = text.length
    while (tooLong - fitting > 1) {
        val end = (fitting + tooLong) / 2
        if (fit.fits(head(text, end) + ELLIPSIS)) fitting = end else tooLong = end
    }
    return head(text, fitting) + ELLIPSIS
}

// [text] until [end], moved back to the end of the last whole word when [end] falls inside a word,
// and before a high surrogate so a code point is never split.
private fun head(
    text: String,
    end: Int,
): String {
    if (end == 0) return ""
    val space = if (text[end].isWhitespace()) end else text.lastIndexOfAny(WORD_BREAKS, end)
    val cut =
        when {
            space > 0 -> space
            text[end - 1].isHighSurrogate() -> end - 1
            else -> end
        }
    return text.substring(0, cut).trimEnd()
}
