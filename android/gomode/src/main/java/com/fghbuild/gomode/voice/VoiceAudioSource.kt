// The PCM source voice hears: the phone microphone by default, or a stream such as glasses' microphones.
//
// VoiceAudioInput owns the process's one selected source. It selects the offered stream (the glasses'
// microphone, which followGlassesMicrophone offers while they are worn) unless a Bluetooth voice device is
// connected, and the phone microphone otherwise; VoiceSession routes the phone path to Bluetooth. The voice
// panel can pick the stream or the phone, during a call or before one (VoiceAudioChoice); a call's end returns
// the choice to automatic (ConversationVoiceSession). It also reports whether the glasses and a Bluetooth voice
// device are connected: ConversationVoiceSession ends voice when the last one disconnects, rather than moving it
// to the phone's speaker. Device recognition (MicrophoneAudioSource) and the WebRTC
// microphone track (RtcStreamCapture) both follow the selection, so a change during a conversation replaces
// the source under a running recognizer or peer connection.
//
// Each reader captures the phone microphone with the platform's echo cancellation: device recognition
// opens its own AudioRecord, and WebRTC keeps its audio device module with hardware AEC and NS. A Stream
// supplies 16 kHz mono signed 16-bit little-endian PCM. A reader opens it while it needs audio and closes
// it when it stops, mutes, or switches away, before it opens the stream again. A closing session's handle
// can outlive the next session's open, so a stream serves each open on its own. A stream that ends on its
// own reports it once, and the input then withdraws it until another is offered. Echo cancellation does
// not apply to a stream, so nothing plays while voice hears one: VoiceSession and DeviceVoiceSession
// silence their output when the selection becomes a stream and resume it when it leaves.
package com.fghbuild.gomode.voice

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "GoModeVoiceAudio"

internal const val VOICE_AUDIO_RATE_HZ = 16_000

/**
 * PcmSink receives [count] bytes of 16 kHz mono s16le PCM from [pcm], in whole samples, on the source's thread.
 * The sink may change [pcm] in place until write returns, and must not keep it afterwards.
 */
internal fun interface PcmSink {
    fun write(
        pcm: ByteArray,
        count: Int,
    )
}

internal sealed interface VoiceAudioSource {
    /** The phone's microphone, which each reader captures itself with the platform's echo cancellation. */
    data object PhoneMicrophone : VoiceAudioSource

    /** A PCM stream that runs while a reader holds it open. */
    interface Stream : VoiceAudioSource {
        /**
         * open starts delivering PCM to [sink] until the returned handle closes, in buffers no other sink
         * receives. [onEnd] runs at most once, on any thread, when the stream ends before that; a stream that
         * cannot start reports it the same way instead of throwing.
         */
        fun open(
            sink: PcmSink,
            onEnd: () -> Unit,
        ): AutoCloseable
    }
}

/** How the voice panel chose the source until the current or the next call ends. */
internal enum class VoiceAudioChoice {
    /** The offered stream unless a Bluetooth voice device is connected, the phone otherwise. */
    AUTOMATIC,

    /** The offered stream while there is one. */
    STREAM,

    /** The phone microphone, kept when Bluetooth or the stream disconnects. */
    PHONE,
}

/** VoiceAudioInput owns the process's selected voice source; see the file header. Any thread. */
internal class VoiceAudioInput {
    private val lock = Any()
    private val offeredStream = MutableStateFlow<VoiceAudioSource.Stream?>(null)
    private val streamConnectedState = MutableStateFlow(false)

    @Volatile
    private var choice = VoiceAudioChoice.AUTOMATIC
    private val bluetoothState = MutableStateFlow(false)
    private val selected = MutableStateFlow<VoiceAudioSource>(VoiceAudioSource.PhoneMicrophone)

    /** Readers collect this with collectLatest, so a new selection cancels the reader of the previous one. */
    val source: StateFlow<VoiceAudioSource> = selected.asStateFlow()

    /** Whether a Bluetooth voice device, such as a headset or a car, is connected. */
    val bluetooth: StateFlow<Boolean> = bluetoothState.asStateFlow()

    /** The stream voice can hear now, such as worn glasses' microphone, or null. */
    val offered: StateFlow<VoiceAudioSource.Stream?> = offeredStream.asStateFlow()

    /** Whether the device that offers streams is connected, even while it offers none, as glasses off the head do. */
    val streamConnected: StateFlow<Boolean> = streamConnectedState.asStateFlow()

    /** Whether the user picked the phone itself, which no disconnection changes. */
    val phoneChosen: Boolean get() = choice == VoiceAudioChoice.PHONE

    /** Offers [stream] in place of the previous one, or withdraws it when null. */
    fun offer(stream: VoiceAudioSource.Stream?) =
        synchronized(lock) {
            offeredStream.value = stream
            select()
        }

    /** Reports [streamConnected]; the caller withdraws the stream itself. */
    fun streamConnected(connected: Boolean) {
        streamConnectedState.value = connected
    }

    /** Whether a Bluetooth voice device is connected, which the automatic choice prefers to a stream. */
    fun bluetoothConnected(connected: Boolean) =
        synchronized(lock) {
            bluetoothState.value = connected
            select()
        }

    /** Applies [choice] until the next one; ending a call chooses [VoiceAudioChoice.AUTOMATIC]. */
    fun choose(choice: VoiceAudioChoice) =
        synchronized(lock) {
            this.choice = choice
            select()
        }

    private fun select() {
        val stream = offeredStream.value
        val source =
            when (choice) {
                VoiceAudioChoice.AUTOMATIC -> stream.takeUnless { bluetoothState.value }
                VoiceAudioChoice.STREAM -> stream
                VoiceAudioChoice.PHONE -> null
            } ?: VoiceAudioSource.PhoneMicrophone
        if (selected.value == source) return
        Log.i(
            TAG,
            "Voice hears ${if (source is VoiceAudioSource.Stream) "a stream" else "the phone microphone"}: " +
                "choice $choice, Bluetooth ${bluetoothState.value}, stream offered ${stream != null}",
        )
        selected.value = source
    }

    /**
     * read delivers [stream] to [sink] until cancelled, then closes it. When the stream ends while offered, it is
     * withdrawn, and the phone microphone replaces it, which cancels this reader.
     */
    suspend fun read(
        stream: VoiceAudioSource.Stream,
        sink: PcmSink,
    ): Nothing {
        val ended = CompletableDeferred<Unit>()
        val handle = stream.open(sink) { ended.complete(Unit) }
        try {
            ended.await()
            synchronized(lock) {
                if (offeredStream.value === stream) {
                    Log.i(TAG, "Voice audio stream ended; it is withdrawn")
                    offeredStream.value = null
                    select()
                }
            }
            awaitCancellation()
        } finally {
            handle.close()
        }
    }
}
