// The glasses input Go Mode lists for the wearer: gestures, head nods and shakes, and system events, with where each came from.
package com.fghbuild.gomode.glasses

import android.content.res.Resources
import androidx.annotation.StringRes
import com.fghbuild.gomode.R

/** What the wearer did, or what the glasses reported, as the input events screen names it. */
internal enum class GlassesGesture(
    @param:StringRes val label: Int,
) {
    TAP(R.string.glasses_gesture_tap),
    DOUBLE_TAP(R.string.glasses_gesture_double_tap),
    HOLD(R.string.glasses_gesture_hold),
    RELEASE(R.string.glasses_gesture_release),
    TAP_THEN_HOLD(R.string.glasses_gesture_tap_then_hold),
    SCROLL_UP(R.string.glasses_gesture_scroll_up),
    SCROLL_DOWN(R.string.glasses_gesture_scroll_down),
    HEAD_UP(R.string.glasses_gesture_head_up),
    HEAD_DOWN(R.string.glasses_gesture_head_down),
    HEAD_NOD(R.string.glasses_gesture_head_nod),
    HEAD_SHAKE(R.string.glasses_gesture_head_shake),
    RING_TOUCH(R.string.glasses_gesture_ring_touch),
    WAKE_WORD(R.string.glasses_gesture_wake_word),
    PAGE_SHOWN(R.string.glasses_gesture_page_shown),
    PAGE_HIDDEN(R.string.glasses_gesture_page_hidden),
    PAGE_CLOSED(R.string.glasses_gesture_page_closed),
    OTHER(R.string.glasses_gesture_other),
}

/** Where an input came from, when the glasses say. */
internal enum class GlassesInputPlace(
    @param:StringRes val label: Int,
) {
    LEFT(R.string.glasses_place_left),
    RIGHT(R.string.glasses_place_right),
    RING(R.string.glasses_place_ring),
}

/**
 * One input: [code] keeps the glasses' own value of an [GlassesGesture.OTHER] event.
 */
internal data class GlassesEvent(
    val gesture: GlassesGesture,
    val place: GlassesInputPlace? = null,
    val code: Long? = null,
) {
    /** One short line, such as "Double tap · left" or "Head nod". */
    fun label(resources: Resources): String {
        val name =
            if (gesture == GlassesGesture.OTHER) {
                resources.getString(gesture.label, code.toString())
            } else {
                resources.getString(gesture.label)
            }
        return listOfNotNull(name, place?.label?.let(resources::getString)).joinToString(" · ")
    }
}

/** [event] at [atMillis], wall-clock time. */
internal data class GlassesInput(
    val atMillis: Long,
    val event: GlassesEvent,
)

/**
 * The inputs, newest first, as the glasses show them while the wearer inspects them: a title, then
 * one input per line, as many as [fit] shows whole on one screen, in the language of [resources].
 */
internal fun inspectionText(
    inputs: List<GlassesInput>,
    fit: ScreenFit,
    resources: Resources,
): String {
    val title = resources.getString(R.string.glasses_input_events)
    var text = if (inputs.isEmpty()) "$title\n${resources.getString(R.string.glasses_inputs_try_gesture)}" else title
    for (input in inputs) {
        val longer = "$text\n${input.event.label(resources)}"
        if (!fit.fits(longer)) break
        text = longer
    }
    return text
}
