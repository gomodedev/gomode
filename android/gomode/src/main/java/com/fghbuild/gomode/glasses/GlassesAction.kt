// The shell actions that glasses gestures trigger, and the one map from each model's gestures to them.
//
// The owner's map, to revise after use: on Even G2, a double tap of either temple starts or stops
// voice, a long press of either mutes or unmutes the microphone, and a single tap, the likeliest
// mis-tap, acts on nothing. The R1 ring extends it the same way: its double tap and long press act
// as a temple's, and its single tap acts on nothing. Stock firmware opens its own
// menu on a long press, so only Faceclaw firmware, which forwards the long press instead, mutes.
// Saying "Hey Even" starts voice and never ends it, so the wake word spoken during a call, or heard
// in its audio, changes nothing.
// Halo's one reported gesture, a single press of its button, starts or stops voice.
//
// A swipe of either temple or the ring, as g2Swipe maps it, and a nod or shake of the head are the
// wearer's inputs, apart from the actions. Each goes to the server whose held content takes it, through
// the Go Mode input extension; otherwise a swipe scrolls held tool text by one line, and a nod or shake
// acts on nothing. Neither acts on anything else, so nothing needs to tell the wearer it did not act.
package com.fghbuild.gomode.glasses

import android.content.Context
import com.fghbuild.eveng2.G2Firmware
import com.fghbuild.eveng2.G2Gesture
import com.fghbuild.eveng2.G2GestureSource
import com.fghbuild.eveng2.G2GestureType
import com.fghbuild.gomode.R
import com.fghbuild.gomode.sdk.v1.Input
import com.fghbuild.gomode.sdk.v1.InputSide
import com.fghbuild.gomode.sdk.v1.InputSource
import com.fghbuild.gomode.voice.MicrophoneMode
import com.fghbuild.gomode.voice.VoiceSessionController
import com.fghbuild.halo.msg.ClickType

/** What a bound glasses gesture asks the shell to do. */
internal enum class GlassesAction {
    // Start voice unless voice or a car call starts or runs.
    START_VOICE,

    // Mute the microphone of the running voice until unmuted, or unmute it.
    TOGGLE_MUTE,

    // Start voice, or end the running voice or car call.
    TOGGLE_VOICE,
}

/** Which way a swipe scrolls held text: [FORWARD] shows the next line, [BACK] the one before. */
internal enum class GlassesScroll {
    BACK,
    FORWARD,
}

/** The action that Even G2 [gesture] triggers on [firmware], or null when it acts on nothing. */
internal fun g2Action(
    gesture: G2Gesture,
    firmware: G2Firmware,
): GlassesAction? =
    when (gesture.type) {
        G2GestureType.CLICK -> null
        G2GestureType.DOUBLE_CLICK -> GlassesAction.TOGGLE_VOICE
        G2GestureType.LONG_PRESS -> GlassesAction.TOGGLE_MUTE.takeIf { firmware is G2Firmware.Faceclaw }
        G2GestureType.SCROLL_UP, G2GestureType.SCROLL_DOWN -> null
        G2GestureType.WAKE_WORD -> GlassesAction.START_VOICE
    }

/**
 * One input of the wearer as the Go Mode input extension names it, the [source] the wearer moved or
 * touched, and the wearer's [side] of it, each when the glasses report it.
 */
internal data class WearerInput(
    val input: Input,
    val source: InputSource?,
    val side: InputSide?,
) {
    /** How this input scrolls held text that no server takes it for: down shows the next line. */
    val scroll: GlassesScroll?
        get() =
            when (input) {
                Input.Down -> GlassesScroll.FORWARD
                Input.Up -> GlassesScroll.BACK
                else -> null
            }
}

/** The wearer's input of Even G2 [gesture], or null when it is no swipe. */
internal fun g2Swipe(gesture: G2Gesture): WearerInput? {
    val input =
        when (gesture.type) {
            G2GestureType.SCROLL_DOWN -> {
                Input.Down
            }

            G2GestureType.SCROLL_UP -> {
                Input.Up
            }

            G2GestureType.CLICK, G2GestureType.DOUBLE_CLICK, G2GestureType.LONG_PRESS, G2GestureType.WAKE_WORD -> {
                return null
            }
        }
    return when (gesture.source) {
        G2GestureSource.LEFT_TEMPLE -> WearerInput(input, InputSource.Temple, InputSide.Left)
        G2GestureSource.RIGHT_TEMPLE -> WearerInput(input, InputSource.Temple, InputSide.Right)
        G2GestureSource.RING -> WearerInput(input, InputSource.Ring, null)
        null -> WearerInput(input, null, null)
    }
}

/** The wearer's input of a nod or shake. */
internal fun headInput(answer: HeadAnswer): WearerInput =
    WearerInput(
        when (answer) {
            HeadAnswer.YES -> Input.Yes
            HeadAnswer.NO -> Input.No
        },
        InputSource.Head,
        null,
    )

/** The action that a Halo button press of [click] triggers, or null when it acts on nothing. */
internal fun haloAction(click: ClickType): GlassesAction? =
    if (click == ClickType.SINGLE) GlassesAction.TOGGLE_VOICE else null

/**
 * Acts on [action] for a call that starts or runs, as the car call and the background glasses call do: the
 * voice toggle [end]s it, the start of voice does nothing, and the mute action toggles the microphone of its
 * [session], once it exists; a mute before then does nothing.
 */
internal fun actOnCall(
    action: GlassesAction,
    session: VoiceSessionController?,
    glasses: GlassesOwner,
    context: Context,
    end: () -> Unit,
) {
    when (action) {
        GlassesAction.START_VOICE -> {}

        GlassesAction.TOGGLE_MUTE -> {
            session?.let { toggleMute(it, glasses, context) }
        }

        GlassesAction.TOGGLE_VOICE -> {
            end()
        }
    }
}

/**
 * Mutes [session]'s microphone until the next unmute when it listens, unmutes it otherwise, as a
 * [GlassesAction.TOGGLE_MUTE] asks, and says which on [glasses].
 */
internal fun toggleMute(
    session: VoiceSessionController,
    glasses: GlassesOwner,
    context: Context,
) {
    val muting = !session.state.value.muted
    session.setMicrophoneMode(if (muting) MicrophoneMode.MUTED else MicrophoneMode.LISTENING)
    glasses.notify(context.getString(if (muting) R.string.glasses_notice_muted else R.string.glasses_notice_unmuted))
}
