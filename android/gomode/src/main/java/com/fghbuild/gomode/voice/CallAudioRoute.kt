// Tells phone-played sounds whether Go Mode's call audio has reached the route Telecom chose.
//
// When a car dial redirects a cellular call, Android 17 on a Pixel 11 Pro first applies the cancelled
// call's audio session: the car, then the earpiece, about 0.5-0.9 s each. Go Mode's own call got the
// car only after that session's teardown, 1.3-5.0 s after the call's registration. A note played meanwhile sounds on
// the phone or is cut off between routes. TelecomCallController holds this route from the call's start
// until Android applies its own audio, for at most CALL_AUDIO_SETTLE_MS, and VoiceChimes plays a phone
// note only after it settles.
package com.fghbuild.gomode.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

// The longest a call holds its route; a route that never settles must not mute the call's notes. Two of
// ten car dials on a Pixel 11 Pro settled after 3.9 s and 5.0 s.
internal const val CALL_AUDIO_SETTLE_MS = 5_000L

/** One process's call-audio hold, which at most one call owns at a time. Thread-safe. */
internal class CallAudioRoute {
    private val holder = MutableStateFlow<Any?>(null)

    /** Holds the route for [owner]'s call until [release]; a newer call replaces an older hold. */
    fun hold(owner: Any) {
        holder.value = owner
    }

    /** Ends [owner]'s hold; a hold that another call took stays. */
    fun release(owner: Any) {
        holder.compareAndSet(owner, null)
    }

    /** Returns once no call holds the route. */
    suspend fun awaitSettled() {
        holder.first { it == null }
    }
}
