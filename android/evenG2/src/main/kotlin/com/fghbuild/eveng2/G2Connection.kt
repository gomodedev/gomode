// G2Connection: one session that G2Glasses.connect() started, with its own state and buzzer, closed without touching a later one.

package com.fghbuild.eveng2

import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class G2Connection internal constructor(
    private val glasses: G2Glasses,
    internal val generation: Long,
    pair: G2Pair,
) {
    private val mutableState = MutableStateFlow<G2State>(G2State.Connecting(pair))

    /**
     * This session's state: [G2State.Connecting], then [G2State.Ready] each time the glasses acknowledge
     * what they show, and [G2State.Closed] once it ends, which it keeps. A session that [close] or a later
     * [G2Glasses.connect] stops ends with [G2CloseCause.Stopped] once its links are closed.
     */
    val state: StateFlow<G2State> = mutableState.asStateFlow()

    // Sounds that wait for a frame to finish; a chime is rarer than a frame.
    internal val sounds = Channel<List<G2Tone>>(SOUND_BUFFER, BufferOverflow.DROP_OLDEST)

    internal lateinit var session: Job

    /**
     * Play [tones], 1 to [G2Glasses.MAX_TONES], on the buzzer while this session runs on
     * [G2Firmware.Faceclaw], once, then silence it; otherwise drop them. A later sound replaces one that
     * plays. The buzzer plays square waves only; see [G2Tone].
     */
    fun play(tones: List<G2Tone>) {
        require(tones.size in 1..G2Glasses.MAX_TONES) { "${tones.size} tones is outside 1..${G2Glasses.MAX_TONES}" }
        sounds.trySend(tones)
    }

    /**
     * Close this session's page and both links, and return once they are closed and [state] is
     * [G2State.Closed]. Closing a session that a later [G2Glasses.connect] replaced leaves the newer one
     * alone.
     */
    suspend fun close() = glasses.close(this)

    // Publishes [next] unless the session already ended.
    internal fun publish(next: G2State) {
        mutableState.update { if (it is G2State.Closed) it else next }
        if (next is G2State.Closed) sounds.close()
    }

    private companion object {
        const val SOUND_BUFFER = 4
    }
}
