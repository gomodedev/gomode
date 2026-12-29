// Plays native voice-mode start and end notes, each as its event happens, on the glasses' buzzer or the phone.
package com.fghbuild.gomode.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.fghbuild.gomode.glasses.GlassesTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

private const val TAG = "GoModeVoiceChime"
private const val SAMPLE_RATE = 16_000
private const val NOTE_DURATION_MS = 120
private const val NOTE_GAP_MS = 35
private const val ENVELOPE_MS = 12
private const val CHIME_GAIN = 0.12

/**
 * The notes of the voice-mode chimes. Starting rises and ending falls: the first note of each marks
 * the command, the second its completion, so the time between them varies.
 */
internal enum class VoiceChimeNote(
    val frequencyHz: Double,
) {
    // A start command arrived.
    CONNECTING(523.25),

    // The session is ready and Telecom has the call active.
    CONNECTED(659.25),

    // A hang-up command or failure arrived.
    DISCONNECTING(659.25),

    // The session ended and Telecom ended its call.
    DISCONNECTED(523.25),
}

internal interface VoiceChimePlayer {
    /**
     * Plays [note] once the notes before it end. [onComplete] runs once on the main thread when it
     * ends, or at once for a note the player skips.
     */
    fun play(
        note: VoiceChimeNote,
        onComplete: () -> Unit = {},
    )
}

/**
 * VoiceModeChime is one session's chime lifecycle: a fresh start, readiness, the end command, and its
 * completion. Readiness plays only after a start, so recovery inside a session plays nothing; the end
 * plays only after a start, whether or not the session became ready. Main thread only.
 */
internal class VoiceModeChime(
    private val player: VoiceChimePlayer,
) {
    private enum class Phase { IDLE, STARTING, CONNECTED, ENDING }

    private var phase = Phase.IDLE

    /** A fresh start: plays [VoiceChimeNote.CONNECTING] unless the session already runs. */
    fun started() {
        if (phase == Phase.STARTING || phase == Phase.CONNECTED) return
        phase = Phase.STARTING
        player.play(VoiceChimeNote.CONNECTING)
    }

    fun connected() {
        if (phase != Phase.STARTING) return
        phase = Phase.CONNECTED
        player.play(VoiceChimeNote.CONNECTED)
    }

    /** The end command: returns whether it played [VoiceChimeNote.DISCONNECTING], so [ended] will play. */
    fun ending(): Boolean {
        if (phase != Phase.STARTING && phase != Phase.CONNECTED) return false
        phase = Phase.ENDING
        player.play(VoiceChimeNote.DISCONNECTING)
        return true
    }

    /**
     * The end's completion: plays [VoiceChimeNote.DISCONNECTED] after [ending], then runs [onComplete].
     * Without an end in progress, such as after a new start, it runs [onComplete] at once.
     */
    fun ended(onComplete: () -> Unit = {}) {
        if (phase != Phase.ENDING) return onComplete()
        phase = Phase.IDLE
        player.play(VoiceChimeNote.DISCONNECTED, onComplete)
    }
}

/**
 * VoiceChimes owns the process's chime playback. A note outlives the session that plays it: the
 * session releases its audio focus when the last note completes, and a session closed while running
 * plays its end. No session can own it, so the process does: GoModeApplication creates one and closes
 * it on termination.
 *
 * Notes play in order, each after the one before ends plus a short gap, so close events stay two
 * distinct notes. Each note goes first to [glasses], the worn glasses' buzzer, which returns
 * whether it plays it; the phone plays only a note the glasses do not, so the wearer hears one. A phone
 * note waits for a starting call's audio to reach its route ([awaitCallAudio]).
 * Either way, a note completes after its duration. close() stops every note; each still releases its
 * track and runs its completion, so no session keeps audio focus.
 *
 * An owner that prepares before its session exists, such as a glasses gesture or a dial, plays the
 * start command's note through [startRequested]; the session's own [VoiceChimeNote.CONNECTING] then
 * plays nothing. Notes start, release their track, and complete on the main thread; rendering,
 * building, and starting the track, which calls the audio server, run on backgroundDispatcher,
 * Dispatchers.Default unless a unit test passes one on its scheduler.
 */
internal class VoiceChimes(
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    // Returns once a starting call's audio reaches its route or the call stops holding it (CallAudioRoute).
    private val awaitCallAudio: suspend () -> Unit = {},
    private val glasses: (List<GlassesTone>) -> Boolean = { false },
) : VoiceChimePlayer,
    AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastNote: Job? = null

    // The start that an owner announced and no session has taken yet.
    private var announcedStart: StartRequest? = null

    /** A start command whose owner announced it; pass it to [startAbandoned]. */
    class StartRequest internal constructor()

    /**
     * Plays [VoiceChimeNote.CONNECTING] for a start command that reaches its session later. The next
     * session start takes it over.
     */
    fun startRequested(): StartRequest {
        val request = StartRequest()
        announcedStart = request
        enqueue(VoiceChimeNote.CONNECTING) {}
        return request
    }

    /** Ends [request] with the end notes if no session took it over: the start failed before one began. */
    fun startAbandoned(request: StartRequest) {
        if (announcedStart !== request) return
        announcedStart = null
        enqueue(VoiceChimeNote.DISCONNECTING) {}
        enqueue(VoiceChimeNote.DISCONNECTED) {}
    }

    override fun play(
        note: VoiceChimeNote,
        onComplete: () -> Unit,
    ) {
        if (note == VoiceChimeNote.CONNECTING && announcedStart != null) {
            announcedStart = null
            onComplete()
            return
        }
        enqueue(note, onComplete)
    }

    override fun close() {
        scope.cancel()
    }

    // The owner's cancellation stops playback early; onComplete still runs once, on the main thread.
    // UNDISPATCHED runs the body even when its owner is already closed, so its finally block always runs.
    // withContext returns only after its block, so finally sees the track it built.
    private fun enqueue(
        note: VoiceChimeNote,
        onComplete: () -> Unit,
    ) {
        val previous = lastNote
        lastNote =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var track: AudioTrack? = null
                try {
                    previous?.join()
                    val onGlasses = glasses(listOf(GlassesTone(note.frequencyHz.roundToInt(), NOTE_DURATION_MS)))
                    if (!onGlasses) {
                        awaitCallAudio()
                        withContext(backgroundDispatcher) {
                            val samples = renderVoiceChimeNote(note.frequencyHz)
                            val built = buildVoiceChimeTrack(samples.size).also { track = it }
                            built.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
                            ensureActive()
                            built.play()
                            Log.i(TAG, "Voice chime $note on the phone")
                        }
                    }
                    delay((NOTE_DURATION_MS + NOTE_GAP_MS).toLong())
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Could not play voice chime", error)
                } finally {
                    track?.release()
                    onComplete()
                }
            }
    }
}

// A static 16-bit mono track that holds sampleCount samples.
private fun buildVoiceChimeTrack(sampleCount: Int): AudioTrack {
    val minimumBuffer =
        AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
    return AudioTrack
        .Builder()
        .setAudioAttributes(
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        ).setAudioFormat(
            AudioFormat
                .Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
        ).setBufferSizeInBytes(max(sampleCount * Short.SIZE_BYTES, minimumBuffer))
        .setTransferMode(AudioTrack.MODE_STATIC)
        .build()
}

// One sine note of NOTE_DURATION_MS that fades in and out over ENVELOPE_MS, so it starts and ends silent.
internal fun renderVoiceChimeNote(frequencyHz: Double): ShortArray {
    val noteSamples = NOTE_DURATION_MS * SAMPLE_RATE / 1_000
    val envelopeSamples = ENVELOPE_MS * SAMPLE_RATE / 1_000
    return ShortArray(noteSamples) { sampleIndex ->
        val envelope =
            minOf(
                1.0,
                sampleIndex.toDouble() / envelopeSamples,
                (noteSamples - sampleIndex - 1).toDouble() / envelopeSamples,
            )
        val wave = sin(2.0 * PI * frequencyHz * sampleIndex / SAMPLE_RATE)
        (wave * envelope * CHIME_GAIN * Short.MAX_VALUE).toInt().toShort()
    }
}
