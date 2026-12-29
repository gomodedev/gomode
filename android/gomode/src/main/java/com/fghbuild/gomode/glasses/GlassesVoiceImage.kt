// Draws the voice screen on glasses that draw images: the conversation above a status row of an icon and its words.
//
// GlassesOwner draws a GlassesFrame.Text that has a status line with GlassesVoiceImage.draw on a
// GlassesImageDisplay, Halo and Even G2 on Faceclaw firmware; other glasses show its shownText. The frame
// stays text up to that last step, so GlassesOwner.show still tells a status change from new words, and a
// frame equal to the one before draws nothing.
//
// The screen is a stack of rows, each as wide as the display's text layout makes a line at that height:
// on Halo, CircularTextLayout's chord of the circle inside its margin, the geometry of Halo's text pages,
// with each row centred as they centre lines; on the Faceclaw panel, GlassesImageLayout's box, left
// aligned. The status row holds the status's icon, white, STATUS_ICON_SCALE times the text's size as the
// phone sizes its metric icons, then its words; it is the lowest row wide enough for the icon and
// "Listening…", the status that shows most, beside the clock. The clock is the phone's time in hours and
// minutes as glassesClock formats it, HH:mm in every locale, CLOCK_SCALE times the text's size as a
// status bar's clock is smaller than the text below it, at the right end of the status row. When the
// lowest row cannot hold both, as at the bottom of Halo's circle, the status row is the lowest right
// above the lowest row wide enough for CLOCK_SAMPLE, and the clock takes the row right below the status
// row, which is at least as wide; the smaller clock fits where the status would not, so the conversation
// keeps its rows. A server's widget (see GlassesWidget.kt) draws left of the clock on the clock's row:
// each item's icon scaled to the clock's text size in height, keeping its aspect ratio and its colours,
// then its text at the clock's size, the items in order and ending a gap before the clock. The widget
// takes only the room the clock's row has left: on the status row, the room after the status's words,
// so a longer status, such as a tool's name, hides items; on a row of its own, the row's width, the
// clock and the items centred together as the layout centres lines. In a circle, that row is the chord
// of the display's circle that the row's far edge cuts, past Halo's text margin, which would leave no
// item room; at Halo's bottom it holds the clock and one short item. Items that the room does not hold
// are dropped whole from the end; the widget never moves a row. The owner draws the clock again at each
// minute while the voice screen shows (see GlassesOwner.drawFrames), so a blank display stays blank. The
// icon says what voice does at a glance: a microphone while it listens, the struck microphone while
// muted, subtitles while transcribing, a head while thinking, a wrench while calling a tool, a speaker
// while speaking, and circling arrows while reconnecting (glassesStatus picks it). Words that the status
// row does not hold before the clock, such as "Calling tool: <name>…" on Halo, wrap at spaces onto the
// row above, which starts beside the icon's column and ends at that row's edge; the rest stays on the
// icon's row and only words past these two rows are cut with an ellipsis. A word with no space to wrap
// at, such as "Transcribing…" on Halo, splits with a hyphen. Conversation rows stack above the status's
// rows, a gap between them, half of one in a circle, up to the highest row at least MIN_ROW_EM text sizes
// wide, so a two-row status takes about one conversation row. The conversation's last line takes the
// bottom conversation row, so new lines show at the same place and push older ones up until they leave at
// the top, as on the text screen. Its lines wrap at spaces into the rows they take, and a line feed
// starts a row. glassesVoiceText fits the conversation with GlassesVoiceImage.fits for the status it
// shows, which wraps both as the drawing does, so the wearer sees every line it kept. Should a frame
// fitted for other glasses draw before the next one replaces it, the drawing drops its oldest words a top
// row at a time until it fits. A frame's GlassesFrame.Text.pin, a live phone notification, takes the
// highest row as wide as the status row needs: its app's icon at the status icon's size, or a bullet,
// then its text on that row alone, cut with an ellipsis. The conversation's rows then stop a gap below it.
// While the greeting's logo ends, before a conversation has words, the screen draws the logo at the
// display's centre, where the greeting drew it, when that leaves the status row clear, as on the Faceclaw
// panel; Halo's circle is too small.
package com.fghbuild.gomode.glasses

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextUtils
import android.text.format.DateFormat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import com.fghbuild.gomode.sdk.v1.Display
import com.fghbuild.gomode.sdk.v1.DisplayShape
import com.fghbuild.halo.msg.CircularTextLayout
import com.fghbuild.halo.msg.LineLayout
import com.fghbuild.halo.msg.RectangularTextLayout
import com.fghbuild.halo.msg.TextLayout
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

// The status icon's side as a multiple of the text's size.
private const val STATUS_ICON_SCALE = 1.25f

// The narrowest conversation row, in text sizes; a narrower one would hold a short word at most.
private const val MIN_ROW_EM = 4f

// The clock's text size as a multiple of the text's.
private const val CLOCK_SCALE = 0.75f

// The clock's format in every locale: 24-hour hours and minutes, as a status bar shows them.
private const val CLOCK_FORMAT = "HH:mm"

// The room the clock takes: the font's digits share one width, so any hours and minutes take as much.
private const val CLOCK_SAMPLE = "00:00"

// Ends the first row of a status word split across two rows.
private const val HYPHEN = "-"

/**
 * Where the voice screen draws on [display], as the header says. [listening] is the localized "Listening…",
 * the status that shows most, which sizes the status row.
 */
internal class GlassesVoiceImage(
    private val display: Display,
    val listening: String,
) {
    private val layout = GlassesImageLayout(display)
    private val paint = whiteText(layout.text)
    private val clockPaint = whiteText(layout.text * CLOCK_SCALE)

    /** The side of the status icon, and of a pinned notification's icon. */
    val iconSide = (layout.text * STATUS_ICON_SCALE).roundToInt()
    private val lineHeight = paint.fontMetrics.let { it.descent - it.ascent }.coerceAtLeast(layout.text)

    private val clockWidth = clockPaint.measureText(CLOCK_SAMPLE)

    // The display's text layout, where its origin sits on the display, and the gap above the status row.
    private val rows: TextLayout
    private val originX: Float
    private val originY: Float
    private val above: Float

    init {
        val size = layout.text.roundToInt()
        if (display.shape == DisplayShape.Circle) {
            rows = CircularTextLayout(display.width, display.height, size)
            originX = 0f
            originY = 0f
            // A circle's rows narrow away from its middle; half a gap keeps one more of them.
            above = layout.gap / 2
        } else {
            val box = layout.box
            rows = RectangularTextLayout(box.width().toInt(), box.height().toInt(), size, textAlign = Paint.Align.LEFT)
            originX = box.left
            originY = box.top
            above = layout.gap
        }
    }

    // The width the status row needs for its icon and "Listening…".
    private val needed = iconSide + layout.gap + paint.measureText(listening)

    // The status row and its top, and whether it holds the clock too; then the clock's row, its top, and
    // its height, which are the status row's when it does.
    private val statusTop: Float
    private val statusRow: LineLayout
    private val clockBeside: Boolean
    private val clockTop: Float
    private val clockRow: LineLayout
    private val clockHeight: Float

    init {
        val bottom = display.height - originY
        val (top, lowest) = lowestRow(bottom - iconSide, 1f, iconSide.toFloat())
        if (lowest.width >= needed + layout.gap + clockWidth) {
            statusTop = top
            statusRow = lowest
            clockBeside = true
            clockTop = top
            clockRow = lowest
            clockHeight = iconSide.toFloat()
        } else {
            clockHeight = clockPaint.fontMetrics.let { it.descent - it.ascent }
            val (timeTop, _) = lowestRow(bottom - clockHeight, clockWidth, clockHeight)
            // No gap: the room above the digits in the clock's ascent keeps them from the status.
            val (wordsTop, wordsRow) = lowestRow(timeTop - iconSide, needed, iconSide.toFloat())
            statusTop = wordsTop
            statusRow = wordsRow
            clockBeside = false
            // Right below the status row, the clock's row is at least as wide as the lowest one it fits.
            clockTop = wordsTop + iconSide
            clockRow =
                checkNotNull(rows.lineLayout(clockTop, clockHeight)?.takeIf { it.width >= clockWidth }) {
                    "No clock row below the status row fits $display"
                }
        }
    }

    // Where the status's words start: the icon's column ends there.
    private val wordsStart = iconSide + layout.gap

    // The row the clock shares with the widget: the clock's row, except where the clock has a row of its own
    // in a circle. There, Halo's text margin leaves the clock's row too narrow for an item beside the clock,
    // so the widget takes the chord of the display's circle that the far edge of the clock's row cuts, and
    // stays inside the circle.
    private val widgetRow: LineLayout =
        if (clockBeside || display.shape != DisplayShape.Circle) {
            clockRow
        } else {
            val radius = minOf(display.width, display.height) / 2f
            val centre = display.height / 2f
            val far = maxOf(abs(originY + clockTop - centre), abs(originY + clockTop + clockHeight - centre))
            val half = sqrt(radius * radius - far * far)
            LineLayout(width = floor(half * 2).toInt(), xOffset = ceil(display.width / 2f - half - originX).toInt())
        }

    // The widget's sizes, the clock's text size scaled like the text: its icons' height, the gap between
    // its items and before the clock, and the one between an icon and its text.
    private val widgetIcon = clockPaint.textSize
    private val widgetGap = layout.gap * CLOCK_SCALE
    private val widgetTextGap = widgetGap / 2
    private val iconPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    // The status row's width before the clock, when the clock shares it.
    private val statusWidth = statusRow.width - if (clockBeside) layout.gap + clockWidth else 0f

    // The top of the words' row above the status row, the words' line height above their baseline.
    private val aboveTop = statusTop + iconSide / 2f - lineHeight * 1.5f

    // How wide the words beside the icon may be on the status row and, from the same column, on the row
    // above. The row above spans the status row's words, as rows do below a circle's middle, so words that
    // the status row holds fit it wherever the status row centres them.
    private val statusRoom = statusWidth - wordsStart
    private val aboveRoom: Float =
        checkNotNull(rows.lineLayout(aboveTop, lineHeight)) { "No row above the status row fits $display" }.let {
            val room = it.xOffset + it.width - statusRow.xOffset - wordsStart
            check(it.xOffset <= statusRow.xOffset + wordsStart && room >= statusRoom) {
                "The row above the status row misses its words on $display"
            }
            room
        }

    // The pin row, the highest as wide as the status row needs, and its top; the conversation stays a gap
    // below it.
    private val pinTop: Float
    private val pinRow: LineLayout

    init {
        val (top, row) = highestRow(needed, iconSide.toFloat())
        pinTop = top
        pinRow = row
    }

    private val pinBottom = pinTop + iconSide + above

    // The conversation rows, top to bottom, each with its top in the layout's coordinates: above a status
    // on one row, and above one wrapped onto the row above; then the same below a pin row.
    private val conversation = conversationRows(statusTop, 0f)
    private val conversationAboveTwo = conversationRows(aboveTop, 0f)
    private val pinnedConversation = conversationRows(statusTop, pinBottom)
    private val pinnedConversationAboveTwo = conversationRows(aboveTop, pinBottom)

    /**
     * Whether the conversation's rows above [status], and below a pin row when [pinned], show all of a
     * text; it wraps [status] once.
     */
    fun fits(
        status: GlassesStatus,
        pinned: Boolean,
    ): (String) -> Boolean {
        val slots = conversationAbove(statusLines(status.text), pinned)
        return { text -> text.isEmpty() || wrap(text, slots) != null }
    }

    /** Whether [logo] at the display's centre leaves the status row clear. */
    fun hasRoomFor(logo: Bitmap): Boolean = logoTop(logo) + logo.height <= originY + statusTop

    private fun logoTop(logo: Bitmap): Int = (display.height - logo.height) / 2

    /**
     * The voice screen of conversation [text] above [status], loading its icon from [resources], with
     * [clock] at the lower right with the items of [widget] that fit before it, and [pin], if any, in the
     * top row. A [logo] that [hasRoomFor] it draws at the centre, under a blank [text].
     */
    fun draw(
        resources: Resources,
        text: String,
        status: GlassesStatus,
        clock: String,
        pin: GlassesPin?,
        widget: GlassesWidget?,
        logo: Bitmap? = null,
    ): Bitmap {
        val bitmap = createBitmap(display.width, display.height)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)
        logo?.let { canvas.drawBitmap(it, ((display.width - it.width) / 2).toFloat(), logoTop(it).toFloat(), null) }
        pin?.let { drawPin(canvas, it) }
        val words = statusLines(status.text)
        val slots = conversationAbove(words, pin != null)
        val baseline = -paint.fontMetrics.ascent
        val lines = shownLines(text, slots)
        for ((line, placed) in lines.zip(slots.takeLast(lines.size))) {
            val (top, row) = placed
            val x = originX + row.xOffset + slack(row.width.toFloat(), paint.measureText(line))
            canvas.drawText(line, x, originY + top + baseline, paint)
        }
        val drawable = checkNotNull(ResourcesCompat.getDrawable(resources, status.icon, null))
        val left = originX + statusRow.xOffset + slack(statusWidth, wordsStart + words.maxOf(paint::measureText))
        canvas.drawBitmap(whiteIcon(drawable, iconSide), left, originY + statusTop, null)
        val time =
            TextUtils.ellipsize(clock, clockPaint, clockRow.width.toFloat(), TextUtils.TruncateAt.END).toString()
        val timeWidth = clockPaint.measureText(time)
        val rowLeft = originX + widgetRow.xOffset
        val rowRight = rowLeft + widgetRow.width
        // The widget takes the room between the clock and the row's start, or the status's words on its row.
        val start = if (clockBeside) left + wordsStart + paint.measureText(words.last()) + layout.gap else rowLeft
        val items = widgetItems(widget, rowRight - timeWidth - widgetGap - start)
        val itemsWidth = items.sumOf { it.width.toDouble() }.toFloat() + widgetGap * items.size
        // A row of its own centres the clock with the items as the layout centres its lines.
        val centring = if (clockBeside) 0f else slack(widgetRow.width.toFloat(), itemsWidth + timeWidth)
        val clockLeft = rowRight - centring - timeWidth
        val clockBaseline = rowBaseline(clockTop, clockHeight, clockPaint)
        canvas.drawText(time, clockLeft, clockBaseline, clockPaint)
        var x = clockLeft - itemsWidth
        val iconTop = originY + clockTop + (clockHeight - widgetIcon) / 2
        for (item in items) {
            canvas.drawBitmap(item.item.icon, null, RectF(x, iconTop, x + item.icon, iconTop + widgetIcon), iconPaint)
            canvas.drawText(item.item.text, x + item.icon + widgetTextGap, clockBaseline, clockPaint)
            x += item.width + widgetGap
        }
        val wordsBaseline = rowBaseline(statusTop, iconSide.toFloat(), paint)
        for ((index, line) in words.asReversed().withIndex()) {
            canvas.drawText(line, left + wordsStart, wordsBaseline - index * lineHeight, paint)
        }
        return bitmap
    }

    // [pin] in the pin row: its icon, or its text alone when it has none, then its text cut with an
    // ellipsis at the row's end.
    private fun drawPin(
        canvas: Canvas,
        pin: GlassesPin,
    ) {
        val start = if (pin.icon == null) 0f else wordsStart
        val words = TextUtils.ellipsize(pin.text, paint, pinRow.width - start, TextUtils.TruncateAt.END).toString()
        val left = originX + pinRow.xOffset + slack(pinRow.width.toFloat(), start + paint.measureText(words))
        pin.icon?.let { canvas.drawBitmap(it.bitmap, left, originY + pinTop, null) }
        canvas.drawText(words, left + start, rowBaseline(pinTop, iconSide.toFloat(), paint), paint)
    }

    // The items of [widget] that [room] pixels hold, in order: whole items from the start, each with its width.
    private fun widgetItems(
        widget: GlassesWidget?,
        room: Float,
    ): List<PlacedItem> {
        var left = room
        return widget
            ?.items
            .orEmpty()
            .asSequence()
            .map { item ->
                val icon = widgetIcon * item.icon.width / item.icon.height
                val text = if (item.text.isEmpty()) 0f else widgetTextGap + clockPaint.measureText(item.text)
                PlacedItem(item, icon, icon + text)
            }.takeWhile { placed ->
                left -= placed.width + widgetGap
                left + widgetGap >= 0f
            }.toList()
    }

    // A widget item as the clock's row draws it: its icon's width and the item's.
    private class PlacedItem(
        val item: GlassesWidget.Item,
        val icon: Float,
        val width: Float,
    )

    // The conversation rows above a status drawn as [words], below the pin row when [pinned].
    private fun conversationAbove(
        words: List<String>,
        pinned: Boolean,
    ): List<Pair<Float, LineLayout>> =
        when {
            pinned && words.size > 1 -> pinnedConversationAboveTwo
            pinned -> pinnedConversation
            words.size > 1 -> conversationAboveTwo
            else -> conversation
        }

    // The rows from the one a gap above [bottom] up to the highest wide enough at or below [ceiling], top to
    // bottom.
    private fun conversationRows(
        bottom: Float,
        ceiling: Float,
    ): List<Pair<Float, LineLayout>> =
        buildList {
            var top = bottom - above - lineHeight
            while (top >= ceiling) {
                val row = rows.lineLayout(top, lineHeight)
                if (row == null || row.width < layout.text * MIN_ROW_EM) break
                add(0, top to row)
                top -= lineHeight
            }
        }

    // The rows [text] shows on beside the icon, top to bottom: one when the status row holds it before the
    // clock, otherwise the words the row above holds and the rest, cut with an ellipsis past the status
    // row. Words that fit the row above but not the status row break where the status row would, so both
    // rows show words. A word with no space to break at in the row above splits there with a hyphen, near
    // the middle of the status when the status is short, so both rows show letters.
    private fun statusLines(text: String): List<String> {
        if (paint.measureText(text) <= statusRoom) return listOf(text)
        var end = lineEnd(text, aboveRoom).takeIf { it < text.length } ?: lineEnd(text, statusRoom)
        var top = text.substring(0, end).trim()
        if (text[end - 1] != ' ') {
            val half = minOf(paint.measureText(text) / 2, aboveRoom - paint.measureText(HYPHEN))
            end = codePointsIn(text, half)
            top = text.substring(0, end) + HYPHEN
        }
        val rest = text.substring(end).trim()
        return listOf(top, TextUtils.ellipsize(rest, paint, statusRoom, TextUtils.TruncateAt.END).toString())
    }

    // The baseline on the display that centres [text]'s height in the row at [top], [height] high.
    private fun rowBaseline(
        top: Float,
        height: Float,
        text: Paint,
    ): Float = originY + top + height / 2f - (text.fontMetrics.ascent + text.fontMetrics.descent) / 2f

    // The highest row [height] high at least [width] pixels wide, and its top.
    private fun highestRow(
        width: Float,
        height: Float,
    ): Pair<Float, LineLayout> {
        var top = 0f
        while (true) {
            check(top + height <= display.height - originY) { "No row $width pixels wide fits $display" }
            val row = rows.lineLayout(top, height)
            if (row != null && row.width >= width) return top to row
            top += 1f
        }
    }

    // The lowest row [height] high at or above [from] at least [width] pixels wide, and its top.
    private fun lowestRow(
        from: Float,
        width: Float,
        height: Float,
    ): Pair<Float, LineLayout> {
        var top = from
        while (true) {
            check(top >= 0f) { "No row $width pixels wide fits $display" }
            val row = rows.lineLayout(top, height)
            if (row != null && row.width >= width) return top to row
            top -= 1f
        }
    }

    // The lines [text] shows as in conversation rows [slots]: all of them when it fits, otherwise those of
    // the text left once its oldest words leave a top row at a time.
    private fun shownLines(
        text: String,
        slots: List<Pair<Float, LineLayout>>,
    ): List<String> {
        if (text.isEmpty() || slots.isEmpty()) return emptyList()
        var rest = text.trim()
        while (true) {
            wrap(rest, slots)?.let { return it }
            val width =
                slots
                    .first()
                    .second.width
                    .toFloat()
            rest = rest.substring(lineEnd(rest, width)).trimStart()
        }
    }

    // [text] wrapped into the bottom of conversation rows [slots], as few as take it, a line per row; null
    // when all of them do not.
    private fun wrap(
        text: String,
        slots: List<Pair<Float, LineLayout>>,
    ): List<String>? {
        for (count in 1..slots.size) {
            val lines = mutableListOf<String>()
            var rest = text.trim()
            for ((_, row) in slots.takeLast(count)) {
                if (rest.isEmpty()) break
                val end = lineEnd(rest, row.width.toFloat())
                lines += rest.substring(0, end).trim()
                rest = rest.substring(end).trimStart()
            }
            if (rest.isEmpty()) return lines
        }
        return null
    }

    // How many characters of [text] a row [width] pixels wide takes: up to a line feed, the last space
    // that leaves the rest of its words on the row, or as many characters as fit in a word wider than
    // the row, at least one code point.
    private fun lineEnd(
        text: String,
        width: Float,
    ): Int {
        val feed = text.indexOf('\n').let { if (it < 0) text.length else it }
        val measured = paint.breakText(text, 0, feed, true, width, null)
        if (measured >= feed) return minOf(feed + 1, text.length)
        val space = text.lastIndexOf(' ', measured)
        if (space > 0) return space + 1
        return codePointsIn(text, width)
    }

    // How many characters of [text]'s start fit [width] pixels without splitting a code point, at least
    // one code point.
    private fun codePointsIn(
        text: String,
        width: Float,
    ): Int {
        val measured = paint.breakText(text, true, width, null)
        val end = if (measured > 0 && text[measured - 1].isHighSurrogate()) measured - 1 else measured
        return end.coerceAtLeast(Character.charCount(text.codePointAt(0)))
    }

    // How far content [width] pixels wide starts into a row's [room], as the layout aligns its lines.
    private fun slack(
        room: Float,
        width: Float,
    ): Float = if (rows.textAlign == Paint.Align.CENTER) maxOf(0f, (room - width) / 2f) else 0f
}

/**
 * The time at [millis] as HH:mm in every locale, whatever format the phone uses: the glasses show no AM
 * or PM.
 */
internal fun glassesClock(millis: Long): String = DateFormat.format(CLOCK_FORMAT, millis).toString()
