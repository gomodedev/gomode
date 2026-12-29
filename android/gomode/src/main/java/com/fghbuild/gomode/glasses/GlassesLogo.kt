// Animates the Go Mode logo on glasses: a ring closing on a check, an arc while voice connects, a fade, a collapse.
package com.fghbuild.gomode.glasses

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.graphics.createBitmap

/** The greeting plays when a connection or voice starts; the farewell when voice ends. */
internal enum class LogoAnimation {
    GREETING,
    FAREWELL,
}

/** One step of a logo animation: [frame] stays for [durationMs] before the next step or the end. */
internal data class GreetingStep(
    val frame: GlassesFrame,
    val durationMs: Long,
)

// Each step of a logo animation. Even G2 on Faceclaw firmware can draw the logo faster (see G2Panel.kt);
// 10 frames a second leave the Bluetooth link room for sound and the voice screen. A slower display skips
// steps, since the owner shows only the latest.
internal const val LOGO_STEP_MS = 100L

// How long the final frame stays, long enough to see at a glance.
internal const val GREETING_HOLD_MS = 1_500L

// How long the final frame stays once voice is ready, long enough to see the ring close.
internal const val READY_HOLD_MS = 300L

// The name under the ring, which says what connected.
internal const val GREETING_LABEL = "Go Mode"

// Each step of the dots under the greeting text while voice connects; text glasses redraw slowly.
internal const val WAITING_TEXT_STEP_MS = 400L

// How long the farewell shows the whole logo, or the name, before it collapses: long enough to see.
internal const val FAREWELL_LOGO_MS = 800L

// How long the farewell's last frame, a dot or a letter, stays before the display goes blank.
internal const val FAREWELL_HOLD_MS = 200L

private const val RING_STEPS = 7
private const val SQUASH_STEPS = 2
private const val SHRINK_STEPS = 2

// How much the collapsing logo's lit pixels brighten: its anti-aliased greys reach white as it closes.
private const val BRIGHTEN_GAIN = 3f
private const val CHECK_STEPS = 3

// A turn a second.
private const val WAITING_STEPS = 10

// The fade takes this much off each of the 0 to 255 levels of a pixel per step: two of the 16 levels that
// Even G2 shows, so every step replaces each of its levels by one other (see G2Panel.kt).
private const val FADE_LEVEL = 34
private const val FADE_STEPS = 255 / FADE_LEVEL
private const val WAITING_DOTS = 3

// The orbiting arc's length, and the brightness of the rest of the ring under it while voice connects.
private const val ARC_DEGREES = 90f
private const val DIM_RING = 0x55
private const val FULL_SWEEP_DEGREES = 360f
private const val TOP_DEGREES = -90f

// Stroke width as a fraction of the ring's side.
private const val STROKE_FRACTION = 1 / 14f

// The label's text size, and the gap above it, as fractions of the ring's side.
private const val LABEL_FRACTION = 1 / 5f
private const val LABEL_GAP_FRACTION = 1 / 12f

// The check mark's corners as fractions of the ring's side: short leg down, long leg up.
private val CHECK_POINTS = listOf(0.30f to 0.52f, 0.44f to 0.66f, 0.71f to 0.37f)

/**
 * The greeting for glasses that draw images when [images] holds, on a display of [width] by [height]
 * pixels, otherwise typed [greeting] text, such as "Go Mode connected". Without [animate], as when the
 * user turned animations off, it is the final frame alone. It lasts at most about 2.5 s.
 */
internal fun greetingSteps(
    images: Boolean,
    width: Int,
    height: Int,
    animate: Boolean,
    greeting: String,
): List<GreetingStep> {
    val frames =
        if (images) {
            val side = minOf(width, height) / 2
            val ring = (1..RING_STEPS).map { ringFrame(side, it.toFloat() / RING_STEPS, check = 0f) }
            val check = (1..CHECK_STEPS).map { ringFrame(side, sweep = 1f, it.toFloat() / CHECK_STEPS) }
            ring + check
        } else {
            // Typed a word piece at a time: a step per character would take as long as the hold.
            greeting.indices
                .filter { it % 2 == 1 || it == greeting.lastIndex }
                .map { GlassesFrame.Text(greeting.substring(0, it + 1)) }
        }
    val shown = if (animate) frames else frames.takeLast(1)
    return shown.mapIndexed { index, frame ->
        GreetingStep(frame, if (index == shown.lastIndex) GREETING_HOLD_MS else LOGO_STEP_MS)
    }
}

/** The fade of [logo], a frame of the greeting or its arc, that ends the greeting; it goes black after it. */
internal fun logoFadeSteps(logo: Bitmap): Sequence<GreetingStep> =
    (1..FADE_STEPS).asSequence().map { step ->
        val (bitmap, canvas) = blank(logo)
        val less = -(step * FADE_LEVEL).toFloat()
        val darker =
            Paint().apply {
                colorFilter =
                    ColorMatrixColorFilter(
                        floatArrayOf(
                            *floatArrayOf(1f, 0f, 0f, 0f, less),
                            *floatArrayOf(0f, 1f, 0f, 0f, less),
                            *floatArrayOf(0f, 0f, 1f, 0f, less),
                            *floatArrayOf(0f, 0f, 0f, 1f, 0f),
                        ),
                    )
            }
        canvas.drawBitmap(logo, 0f, 0f, darker)
        GreetingStep(GlassesFrame.Image(bitmap), LOGO_STEP_MS)
    }

/**
 * The loop that follows the greeting while voice connects, on a display like [greetingSteps]'s: glasses
 * that draw images see the ring dim and a bright arc orbit it clockwise around the check mark; others
 * see dots fill a line under [greeting]. The caller repeats it, and shows nothing of it without
 * animations.
 */
internal fun waitingSteps(
    images: Boolean,
    width: Int,
    height: Int,
    greeting: String,
): List<GreetingStep> =
    if (images) {
        val side = minOf(width, height) / 2
        (0 until WAITING_STEPS).map {
            GreetingStep(ringFrame(side, sweep = 1f, check = 1f, arc = it.toFloat() / WAITING_STEPS), LOGO_STEP_MS)
        }
    } else {
        (1..WAITING_DOTS).map {
            GreetingStep(GlassesFrame.Text("$greeting\n${".".repeat(it)}"), WAITING_TEXT_STEP_MS)
        }
    }

/**
 * The farewell on a display like [greetingSteps]'s: glasses that draw images see the whole logo for
 * [FAREWELL_LOGO_MS], then see it collapse as a picture tube switching off, squashed into a bright line,
 * the line shrunk to a dot; others see [GREETING_LABEL] as long, then erased. The display goes blank
 * after it. Without [animate] it is empty. Each image has the logo's size, so the collapse stays centred
 * where the logo shows. It lasts under 1.5 s.
 */
internal fun farewellSteps(
    images: Boolean,
    width: Int,
    height: Int,
    animate: Boolean,
): List<GreetingStep> {
    if (!animate) return emptyList()
    val frames =
        if (images) {
            val side = minOf(width, height) / 2
            val logo = ringFrame(side, sweep = 1f, check = 1f).image
            val line = side * STROKE_FRACTION
            val squashed = (1..SQUASH_STEPS).map { squashedFrame(logo, it.toFloat() / (SQUASH_STEPS + 1), line) }
            val shrunk = (SHRINK_STEPS downTo 1).map { lineFrame(logo, logo.width * it.toFloat() / SHRINK_STEPS, line) }
            listOf(GlassesFrame.Image(logo)) + squashed + shrunk + lineFrame(logo, line, line)
        } else {
            // Erased a word piece at a time, as the greeting types it.
            GREETING_LABEL.indices
                .reversed()
                .filter { it % 2 == 0 }
                .map { GlassesFrame.Text(GREETING_LABEL.substring(0, it + 1)) }
        }
    return frames.mapIndexed { index, frame ->
        val duration =
            when (index) {
                0 -> FAREWELL_LOGO_MS
                frames.lastIndex -> FAREWELL_HOLD_MS
                else -> LOGO_STEP_MS
            }
        GreetingStep(frame, duration)
    }
}

// [logo] squashed toward its horizontal midline by [collapse], from 0 to 1, its lit pixels brightened,
// as a picture tube's beam brightens while it narrows; black stays black, so no box lights up around
// it. It keeps at least [line] pixels of height.
private fun squashedFrame(
    logo: Bitmap,
    collapse: Float,
    line: Float,
): GlassesFrame.Image {
    val (bitmap, canvas) = blank(logo)
    val height = maxOf(line, logo.height * (1 - collapse))
    val top = (logo.height - height) / 2
    val target = RectF(0f, top, logo.width.toFloat(), top + height)
    val gain = 1 + collapse * BRIGHTEN_GAIN
    val brightened =
        Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(gain, gain, gain, 1f) })
        }
    canvas.drawBitmap(logo, null, target, brightened)
    return GlassesFrame.Image(bitmap)
}

// A white line [length] by [line] pixels, rounded, centred on [logo]'s area; as long as it is thick, a dot.
private fun lineFrame(
    logo: Bitmap,
    length: Float,
    line: Float,
): GlassesFrame.Image {
    val (bitmap, canvas) = blank(logo)
    val x = (logo.width - length) / 2
    val y = (logo.height - line) / 2
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    canvas.drawRoundRect(x, y, x + length, y + line, line / 2, line / 2, paint)
    return GlassesFrame.Image(bitmap)
}

// A black bitmap of [logo]'s size, and a canvas on it.
private fun blank(logo: Bitmap): Pair<Bitmap, Canvas> {
    val bitmap = createBitmap(logo.width, logo.height, Bitmap.Config.ARGB_8888)
    return bitmap to Canvas(bitmap).apply { drawColor(Color.BLACK) }
}

// Light on black, [side] pixels wide: a ring swept clockwise from the top over [sweep] of a turn, the
// first [check] of the check mark inside it, and [GREETING_LABEL] under it from the first frame. With
// [arc], the ring is dim but for a bright arc that starts [arc] of a turn clockwise from the top.
private fun ringFrame(
    side: Int,
    sweep: Float,
    check: Float,
    arc: Float? = null,
): GlassesFrame.Image {
    val label =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            textSize = side * LABEL_FRACTION
            // A narrow ring, as on Halo, shrinks the label to its width.
            textSize *= minOf(1f, side / measureText(GREETING_LABEL))
        }
    val labelTop = side + side * LABEL_GAP_FRACTION
    val bitmap = createBitmap(side, (labelTop + label.fontSpacing).toInt(), Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(Color.BLACK)
    canvas.drawText(GREETING_LABEL, side / 2f, labelTop - label.ascent(), label)
    val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = side * STROKE_FRACTION
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
    val inset = paint.strokeWidth
    val ring = RectF(inset, inset, side - inset, side - inset)
    if (arc != null) {
        val dim = Paint(paint).apply { color = Color.rgb(DIM_RING, DIM_RING, DIM_RING) }
        canvas.drawArc(ring, TOP_DEGREES, sweep * FULL_SWEEP_DEGREES, false, dim)
        canvas.drawArc(ring, TOP_DEGREES + arc * FULL_SWEEP_DEGREES, ARC_DEGREES, false, paint)
    } else {
        canvas.drawArc(ring, TOP_DEGREES, sweep * FULL_SWEEP_DEGREES, false, paint)
    }
    if (check > 0f) {
        val mark =
            Path().apply {
                val (x, y) = CHECK_POINTS.first()
                moveTo(x * side, y * side)
                CHECK_POINTS.drop(1).forEach { (px, py) -> lineTo(px * side, py * side) }
            }
        val measure = PathMeasure(mark, false)
        val drawn = Path()
        measure.getSegment(0f, measure.length * check, drawn, true)
        canvas.drawPath(drawn, paint)
    }
    return GlassesFrame.Image(bitmap)
}
