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
// aligned. The status row is the lowest row wide enough for the status's icon, white, STATUS_ICON_SCALE
// times the text's size as the phone sizes its metric icons, and "Listening…", the status that shows
// most; longer words are cut with an ellipsis. The icon says what voice does at a glance: a microphone while
// it listens, the struck microphone while muted, subtitles while transcribing, a head while thinking, a
// wrench while calling a tool, a speaker while speaking, and circling arrows while reconnecting
// (glassesStatus picks it). Conversation rows stack above the status row, a gap between them, half of
// one in a circle, up to the
// highest row at least MIN_ROW_EM text sizes wide. The conversation's last line takes the bottom
// conversation row, so new lines show at the same place and push older ones up until they leave at the
// top, as on the text screen. Its lines wrap at spaces into the rows they take, and a line feed starts a
// row. glassesVoiceText fits the conversation with GlassesVoiceImage.fits, which wraps it as the drawing
// does, so the wearer sees every line it kept. Should a frame fitted for other glasses draw before the
// next one replaces it, the drawing drops its oldest words a top row at a time until it fits.
package com.fghbuild.gomode.glasses

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.TextUtils
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import com.fghbuild.gomode.sdk.v1.Display
import com.fghbuild.gomode.sdk.v1.DisplayShape
import com.fghbuild.gomode.voice.VOICE_LISTENING_TEXT
import com.fghbuild.halo.msg.CircularTextLayout
import com.fghbuild.halo.msg.LineLayout
import com.fghbuild.halo.msg.RectangularTextLayout
import com.fghbuild.halo.msg.TextLayout
import kotlin.math.roundToInt

// The status icon's side as a multiple of the text's size.
private const val STATUS_ICON_SCALE = 1.25f

// The narrowest conversation row, in text sizes; a narrower one would hold a short word at most.
private const val MIN_ROW_EM = 4f

/** Where the voice screen draws on [display], as the header says. */
internal class GlassesVoiceImage(
    private val display: Display,
) {
    private val layout = GlassesImageLayout(display)
    private val paint = whiteText(layout.text)
    private val icon = (layout.text * STATUS_ICON_SCALE).roundToInt()
    private val lineHeight = paint.fontMetrics.let { it.descent - it.ascent }.coerceAtLeast(layout.text)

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

    // The status row: its top and its row, the lowest one wide enough for the icon and its words.
    private val statusTop: Float
    private val statusRow: LineLayout

    init {
        val needed = icon + layout.gap + paint.measureText(VOICE_LISTENING_TEXT)
        var top = display.height - originY - icon
        var row = rows.lineLayout(top, icon.toFloat())
        while (row == null || row.width < needed) {
            top -= 1f
            check(top >= 0f) { "No status row fits $display" }
            row = rows.lineLayout(top, icon.toFloat())
        }
        statusTop = top
        statusRow = row
    }

    // The conversation rows, top to bottom, each with its top in the layout's coordinates.
    private val conversation: List<Pair<Float, LineLayout>> =
        buildList {
            var top = statusTop - above - lineHeight
            while (top >= 0f) {
                val row = rows.lineLayout(top, lineHeight)
                if (row == null || row.width < layout.text * MIN_ROW_EM) break
                add(0, top to row)
                top -= lineHeight
            }
        }

    /** Whether the conversation's rows show all of [text]. */
    fun fits(text: String): Boolean = text.isEmpty() || wrap(text) != null

    /** The voice screen of conversation [text] above [status], loading its icon from [resources]. */
    fun draw(
        resources: Resources,
        text: String,
        status: GlassesStatus,
    ): Bitmap {
        val bitmap = createBitmap(display.width, display.height)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)
        val baseline = -paint.fontMetrics.ascent
        val lines = shownLines(text)
        for ((line, placed) in lines.zip(conversation.takeLast(lines.size))) {
            val (top, row) = placed
            val x = originX + row.xOffset + slack(row, paint.measureText(line))
            canvas.drawText(line, x, originY + top + baseline, paint)
        }
        val drawable = checkNotNull(ResourcesCompat.getDrawable(resources, status.icon, null))
        val room = statusRow.width - icon - layout.gap
        val words = TextUtils.ellipsize(status.text, paint, room, TextUtils.TruncateAt.END).toString()
        val left = originX + statusRow.xOffset + slack(statusRow, icon + layout.gap + paint.measureText(words))
        val top = originY + statusTop
        canvas.drawBitmap(whiteIcon(drawable, icon), left, top, null)
        val wordsBaseline = top + icon / 2f - (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
        canvas.drawText(words, left + icon + layout.gap, wordsBaseline, paint)
        return bitmap
    }

    // The lines [text] shows as: all of them when it fits, otherwise those of the text left once its
    // oldest words leave a top row at a time.
    private fun shownLines(text: String): List<String> {
        if (text.isEmpty() || conversation.isEmpty()) return emptyList()
        var rest = text.trim()
        while (true) {
            wrap(rest)?.let { return it }
            val width =
                conversation
                    .first()
                    .second.width
                    .toFloat()
            rest = rest.substring(lineEnd(rest, width)).trimStart()
        }
    }

    // [text] wrapped into the bottom rows, as few as take it, a line per row; null when all of them do not.
    private fun wrap(text: String): List<String>? {
        for (count in 1..conversation.size) {
            val lines = mutableListOf<String>()
            var rest = text.trim()
            for ((_, row) in conversation.takeLast(count)) {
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
        val end = if (measured > 0 && text[measured - 1].isHighSurrogate()) measured - 1 else measured
        return end.coerceAtLeast(Character.charCount(text.codePointAt(0)))
    }

    // How far [row]'s content of [width] pixels starts into it, as the layout aligns its lines.
    private fun slack(
        row: LineLayout,
        width: Float,
    ): Float = if (rows.textAlign == Paint.Align.CENTER) maxOf(0f, (row.width - width) / 2f) else 0f
}
