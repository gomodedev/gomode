// Sizes the images Go Mode draws for glasses: their box and text size, white text, and white icons.
//
// Notifications and the voice screen share these, so both read alike on one display. An image is the
// display's size and draws white on black inside a box: a rectangle inside a margin, or the square inside
// a round display, so nothing reaches past Halo's circle; the voice screen fills Halo's circle row by row
// instead (see GlassesVoiceImage.kt). Halo's sprites choose 16 colours and Even G2 on Faceclaw firmware
// shows 16 grey levels: anti-aliased edges keep a few of them.
package com.fghbuild.gomode.glasses

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextPaint
import androidx.core.graphics.createBitmap
import com.fghbuild.gomode.sdk.v1.Display
import com.fghbuild.gomode.sdk.v1.DisplayShape
import kotlin.math.sqrt

// The body text's size: the display's shorter side over this, as 30 px on Even G2's 480 rows...
private const val TEXT_DIVISOR = 16

// ...but no smaller than Halo's text pages, which read at a glance.
private const val MIN_TEXT_PX = 24

// Sizes as multiples of the body text's: the gap between blocks, and a rectangle's margin.
private const val GAP_SCALE = 2f / 3
private const val MARGIN_SCALE = 0.8f

/** The body [text] size, the [gap] between blocks, and the [box] that an image drawn for [display] takes. */
internal class GlassesImageLayout(
    display: Display,
) {
    val text = maxOf(minOf(display.width, display.height) / TEXT_DIVISOR, MIN_TEXT_PX).toFloat()
    val gap = text * GAP_SCALE
    val box =
        if (display.shape == DisplayShape.Circle) {
            val side = minOf(display.width, display.height) / sqrt(2f)
            RectF(0f, 0f, side, side).apply { offset((display.width - side) / 2, (display.height - side) / 2) }
        } else {
            val margin = text * MARGIN_SCALE
            RectF(margin, margin, display.width - margin, display.height - margin)
        }
}

/** White anti-aliased text of [size] pixels in [typeface]. */
internal fun whiteText(
    size: Float,
    typeface: Typeface = Typeface.DEFAULT,
): TextPaint =
    TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        this.typeface = typeface
        textSize = size
    }

/** [drawable] drawn white in a [side]-pixel square, as the status bar draws an icon as a mask. */
internal fun whiteIcon(
    drawable: Drawable,
    side: Int,
): Bitmap {
    val bitmap = createBitmap(side, side)
    val icon = drawable.mutate()
    icon.setBounds(0, 0, side, side)
    icon.colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
    icon.draw(Canvas(bitmap))
    return bitmap
}
