// Shows each new notification of the apps the user does not block on connected glasses, and pins a live one during voice.
//
// A notification is new when the store gains it, or an update of it that alerts (see
// PhoneNotification.alerts), posted within the last GLASSES_NOTIFICATION_RECENT_MS: one an app posts
// or updates now. An update Android would not alert for, one marked FLAG_ONLY_ALERT_ONCE, or any
// update of an ongoing notification such as media playback or a download's progress, does not show
// again; the first post of an ongoing notification shows once. The older notifications that unblocking
// an app or a listener that binds again adds to the store stay off the glasses.
//
// The glasses show one notification at a time for GLASSES_NOTIFICATION_MS after they draw it: long
// enough to read a message of a few lines, short enough that the display returns to what it showed.
// Glasses that draw images (GlassesImageDisplay) show one image that notificationImage draws: the
// app's status-bar icon in white beside "App · Title", the text below, cut to fit the display, or to
// the square inside a round one. Other glasses, and image ones when the icon does not load, show
// glassesNotificationText: a bullet in place of the icon, so every notification reads the same way.
// The icon loads from the posting app's resources each time the notification changes; an update that
// keeps its text and icon pixels draws nothing new. Up to GLASSES_NOTIFICATION_QUEUE new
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
// A live notification (PhoneNotification.live), such as turn-by-turn navigation, stays in view while a
// voice session runs: the newest one becomes the GlassesOwner.pinned row of the voice screen, above the
// conversation, with its latest title and text on one line, until it leaves the store or the session
// ends. glassesPin builds the row: beside the app's icon at the voice status icon's size on glasses that
// draw images, otherwise after a bullet, cut to one row with an ellipsis. Held tool content still takes
// the whole display. The setting and the connection gate the pin as they gate the queue.
//
// Notification text and icons reach the glasses only: nothing here logs them (see PhoneNotifications), and
// icons load without Icon.loadDrawable for resources, which logs the icon it fails to find.
package com.fghbuild.gomode.glasses

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import com.fghbuild.gomode.notifications.PhoneNotification
import com.fghbuild.gomode.sdk.v1.Display
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** How long glasses show a phone notification after they draw it. */
internal const val GLASSES_NOTIFICATION_MS = 20_000L

/** How old a notification's post may be when the store gains it for it to count as new. */
private const val GLASSES_NOTIFICATION_RECENT_MS = 10_000L

/** How many new phone notifications wait for, or hold, the glasses. */
internal const val GLASSES_NOTIFICATION_QUEUE = 3

private const val SEPARATOR = " · "

// What a text frame shows in place of the app's icon. The stock G2 font draws it.
private const val BULLET = "• "
private const val ELLIPSIS = "…"
private val WHITESPACE = Regex("\\s+")
private val WORD_BREAKS = charArrayOf(' ', '\n')

/**
 * Shows each new notification of [notifications], the store's newest-first list, on [glasses] while
 * [enabled] holds, as the header says; [context] loads their icons. Returns only when cancelled.
 */
internal suspend fun showPhoneNotifications(
    context: Context,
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
            val added = fresh.of(list, glasses.clock())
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
    launch {
        combine(notifications, on, screen, glasses.voiceRuns) { list, enabled, connected, voice ->
            connected?.takeIf { enabled && voice }?.let { shown -> list.firstOrNull { it.live }?.let { it to shown } }
        }.distinctUntilChanged()
            .map { pinned -> pinned?.let { (notification, connected) -> glassesPin(context, notification, connected) } }
            .distinctUntilChanged()
            .collect(glasses::pin)
    }
    combine(queue, on, screen, glasses.voiceRuns) { queued, enabled, connected, voice ->
        queued.firstOrNull()?.takeIf { enabled && connected != null && !voice }
    }.distinctUntilChanged()
        .collectLatest { head ->
            if (head == null) {
                glasses.endNotification()
                return@collectLatest
            }
            // Quiet updates change the frame in place; the time runs from the first draw of this post.
            val shown = notifications.map { list -> list.firstOrNull { it.key == head.key } }.distinctUntilChanged()
            val frames =
                combine(shown, screen.filterNotNull()) { notification, connected ->
                    notification?.let { NotificationCard.of(context, it, connected) }
                }.filterNotNull().distinctUntilChanged().map { it.frame() }
            glasses.showNotification(frames)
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

// What glasses show of one notification on [screen]: [heading] and [body] beside [icon] when it
// loaded, otherwise as text. Equal cards draw the same frame.
private data class NotificationCard(
    val heading: String,
    val body: String,
    val icon: IconPixels?,
    val screen: GlassesLink.Connected,
) {
    fun frame(): GlassesFrame =
        if (icon == null) {
            GlassesFrame.Text(glassesNotificationText(heading, body, screen.screenFit))
        } else {
            GlassesFrame.Image(notificationImage(heading, body, icon.bitmap, screen.display))
        }

    companion object {
        // Loads the icon only for glasses that draw images.
        fun of(
            context: Context,
            notification: PhoneNotification,
            screen: GlassesLink.Connected,
        ): NotificationCard {
            val display = screen.display
            val icon =
                notification.icon
                    ?.takeIf { display.drawsImages }
                    ?.let { iconBitmap(context, it, iconSide(GlassesImageLayout(display))) }
            return NotificationCard(heading(notification), oneLine(notification.text), icon?.let(::IconPixels), screen)
        }
    }
}

/** A loaded icon, equal to another of the same pixels, since each post of a notification brings a new Icon. */
internal class IconPixels(
    val bitmap: Bitmap,
) {
    override fun equals(other: Any?): Boolean = other is IconPixels && bitmap.sameAs(other.bitmap)

    override fun hashCode(): Int = bitmap.width
}

private fun oneLine(text: String) = text.trim().replace(WHITESPACE, " ")

/**
 * The pinned row of live [notification] on [screen], as the header says: its title and text on one line,
 * after its app's icon on glasses that draw images, otherwise after a bullet.
 */
internal fun glassesPin(
    context: Context,
    notification: PhoneNotification,
    screen: GlassesLink.Connected,
): GlassesPin {
    val line =
        listOf(notification.title, notification.text).map(::oneLine).filter { it.isNotEmpty() }.joinToString(SEPARATOR)
    val image = screen.voiceImage(context.resources)
    if (image == null) {
        val row = cutToFit(BULLET + line) { screen.screenFit.lines(it).size <= 1 }
        return GlassesPin(row, null, screen)
    }
    val icon = notification.icon?.let { iconBitmap(context, it, image.iconSide) }
    return if (icon == null) GlassesPin(BULLET + line, null, screen) else GlassesPin(line, IconPixels(icon), screen)
}

// The notification's app and title.
private fun heading(notification: PhoneNotification): String =
    listOf(notification.appName, notification.title).map(::oneLine).filter { it.isNotEmpty() }.joinToString(SEPARATOR)

/**
 * The text glasses show for a notification: a bullet, its [heading] on the first line, then its [body].
 * When one screen of [fit] does not show it whole, the text keeps its start, cut after a word, and an
 * ellipsis marks the cut.
 */
internal fun glassesNotificationText(
    heading: String,
    body: String,
    fit: ScreenFit,
): String {
    val text = listOf(BULLET + heading, body).filter { it.isNotEmpty() }.joinToString("\n")
    return cutToFit(text, fit::fits)
}

// [text] when it [fits], otherwise its longest start, cut after a word, that fits with an ellipsis.
private fun cutToFit(
    text: String,
    fits: (String) -> Boolean,
): String {
    if (fits(text)) return text
    var fitting = 0
    var tooLong = text.length
    while (tooLong - fitting > 1) {
        val end = (fitting + tooLong) / 2
        if (fits(head(text, end) + ELLIPSIS)) fitting = end else tooLong = end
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

// Sizes as multiples of the body text's: the bold heading and the icon.
private const val HEADING_SCALE = 16f / 15
private const val ICON_SCALE = 28f / 15

// Lines a long heading wraps to beside the icon before an ellipsis cuts it.
private const val HEADING_LINES = 2

// The side of a notification's icon on [layout].
private fun iconSide(layout: GlassesImageLayout): Int = (layout.text * ICON_SCALE).toInt()

// [icon] drawn white in a [side]-pixel square; null when it does not load.
private fun iconBitmap(
    context: Context,
    icon: Icon,
    side: Int,
): Bitmap? = loadIcon(context, icon)?.let { whiteIcon(it, side) }

// [icon]'s drawable, a resource looked up in its app's resources. Icon.loadDrawable would log the icon
// it fails to find.
private fun loadIcon(
    context: Context,
    icon: Icon,
): Drawable? {
    if (icon.type != Icon.TYPE_RESOURCE) return icon.loadDrawable(context)
    return try {
        val resources = context.packageManager.getResourcesForApplication(icon.resPackage)
        ResourcesCompat.getDrawable(resources, icon.resId, null)
    } catch (_: PackageManager.NameNotFoundException) {
        // The app is gone, or Go Mode cannot see it.
        null
    } catch (_: RuntimeException) {
        // Another app's drawable can fail to inflate in many ways; Icon.loadDrawable catches the same.
        null
    }
}

/**
 * A notification on glasses that draw images: [icon], white on black, at the top left of the layout's
 * box, [heading] in bold beside it on up to [HEADING_LINES] lines, and [body] below them on the lines
 * left, cut with an ellipsis. The image is [display]'s size, so it shows as it is.
 */
internal fun notificationImage(
    heading: String,
    body: String,
    icon: Bitmap,
    display: Display,
): Bitmap {
    val layout = GlassesImageLayout(display)
    val box = layout.box
    val side = iconSide(layout)
    val bitmap = createBitmap(display.width, display.height)
    val canvas = Canvas(bitmap)
    canvas.drawColor(Color.BLACK)
    canvas.drawBitmap(icon, box.left, box.top, null)
    val headingLeft = box.left + side + layout.gap
    val headingPaint = whiteText(layout.text * HEADING_SCALE, Typeface.DEFAULT_BOLD)
    val headingText = textLayout(heading, headingPaint, (box.right - headingLeft).toInt(), HEADING_LINES)
    // A heading of one line centres on the icon; a longer one starts at its top.
    val headingTop = box.top + maxOf(0f, (side - headingText.height) / 2f)
    canvas.drawLayout(headingText, headingLeft, headingTop)
    val bodyPaint = whiteText(layout.text)
    val bodyTop = maxOf(box.top + side, headingTop + headingText.height) + layout.gap
    val lines = ((box.bottom - bodyTop) / bodyPaint.fontSpacing).toInt()
    if (body.isNotEmpty() && lines > 0) {
        canvas.drawLayout(textLayout(body, bodyPaint, box.width().toInt(), lines), box.left, bodyTop)
    }
    return bitmap
}

// [text] wrapped at [width] pixels on at most [lines] lines, the last cut with an ellipsis.
private fun textLayout(
    text: String,
    paint: TextPaint,
    width: Int,
    lines: Int,
): StaticLayout =
    StaticLayout.Builder
        .obtain(text, 0, text.length, paint, width)
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setIncludePad(false)
        .setEllipsize(TextUtils.TruncateAt.END)
        .setMaxLines(lines)
        .build()

// Draws [text] with its top left corner at [left], [top].
private fun Canvas.drawLayout(
    text: StaticLayout,
    left: Float,
    top: Float,
) = withTranslation(left, top) { text.draw(this) }
