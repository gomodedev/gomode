// G2Connection: one session that G2Glasses.connect() started, with its own state, settings, and buzzer, closed without touching a later one.

package com.fghbuild.eveng2

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A [setting] to write, and in [acknowledged] what [G2Connection.set] returns for it. */
internal class G2SettingWrite(
    val setting: G2Setting,
) {
    val acknowledged = CompletableDeferred<Boolean>()
}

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

    // Writes that wait for the page loop; one the session never reaches ends unacknowledged.
    internal val writes = Channel<G2SettingWrite>(Channel.UNLIMITED) { it.acknowledged.complete(false) }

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
     * Store [setting] on the glasses, on either firmware, once this session's page is open, and return
     * whether they acknowledged it and then reported their settings: [G2Glasses.settings] shows what they
     * kept, which may differ from an acknowledged value that the firmware adjusts or refuses. False when
     * either answer did not come in time, the page closed meanwhile, or the session ended; the glasses may
     * still have stored it.
     */
    suspend fun set(setting: G2Setting): Boolean {
        val write = G2SettingWrite(setting)
        return writes.trySend(write).isSuccess && write.acknowledged.await()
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
        if (next is G2State.Closed) {
            sounds.close()
            writes.cancel()
        }
    }

    private companion object {
        const val SOUND_BUFFER = 4
    }
}
