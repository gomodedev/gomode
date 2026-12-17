// Plays native voice-mode connection and disconnection chimes on the glasses' buzzer, or the phone without one.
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

internal enum class VoiceChimeCue {
    CONNECTED,
    DISCONNECTED,
}

internal fun voiceChimeFrequencies(cue: VoiceChimeCue): DoubleArray =
    when (cue) {
        VoiceChimeCue.CONNECTED -> doubleArrayOf(523.25, 659.25)
        VoiceChimeCue.DISCONNECTED -> doubleArrayOf(659.25, 523.25)
    }

// The chime as the glasses' buzzer plays it: the phone's notes and gap as square waves, to the nearest hertz.
internal fun voiceChimeTones(cue: VoiceChimeCue): List<GlassesTone> =
    voiceChimeFrequencies(cue)
        .map { GlassesTone(it.roundToInt(), NOTE_DURATION_MS) }
        .flatMapIndexed { index, note -> if (index == 0) listOf(note) else listOf(GlassesTone(0, NOTE_GAP_MS), note) }

interface VoiceChimePlayer {
    fun playConnected()

    fun playDisconnected(onComplete: () -> Unit)
}

internal class VoiceModeChime(
    private val player: VoiceChimePlayer,
) {
    private var active = false

    fun connected() {
        if (active) return
        active = true
        player.playConnected()
    }

    fun disconnected(onComplete: () -> Unit): Boolean {
        if (!active) return false
        active = false
        player.playDisconnected(onComplete)
        return true
    }
}

// VoiceChimes owns the process's chime playback. A disconnection chime outlives the session that
// ended: the session releases its audio focus when the chime completes, and a session closed while
// connected plays one. No session can own it, so the process does: GoModeApplication creates one
// and closes it on termination. Each chime goes first to [glasses], the connected glasses' buzzer,
// which returns whether it plays it; the phone plays only a chime the glasses do not, so the wearer
// hears one. Either way, the chime completes after its duration. close() stops every chime; each
// still releases its track and runs its completion, so no session keeps audio focus. Chimes start, release their track, and complete
// on the main thread, which sessions own; rendering, building, and starting the track, which calls
// the audio server, run on backgroundDispatcher, Dispatchers.Default unless a unit test passes one on
// its scheduler.
internal class VoiceChimes(
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val glasses: (List<GlassesTone>) -> Boolean = { false },
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // Each session gets its own player, so one session's chime never cuts another's short.
    fun player(): VoiceChimePlayer = AndroidVoiceChime(scope, backgroundDispatcher, glasses)

    override fun close() {
        scope.cancel()
    }
}

private class AndroidVoiceChime(
    private val scope: CoroutineScope,
    private val backgroundDispatcher: CoroutineDispatcher,
    private val glasses: (List<GlassesTone>) -> Boolean,
) : VoiceChimePlayer {
    private var playbackJob: Job? = null

    override fun playConnected() {
        play(VoiceChimeCue.CONNECTED)
    }

    override fun playDisconnected(onComplete: () -> Unit) {
        play(VoiceChimeCue.DISCONNECTED, onComplete)
    }

    // A replacement or the owner's cancellation stops playback early; onComplete still runs once, on
    // the main thread. UNDISPATCHED runs the body even when its owner is already closed, so its finally
    // block always runs. withContext returns only after its block, so finally sees the track it built.
    private fun play(
        cue: VoiceChimeCue,
        onComplete: (() -> Unit)? = null,
    ) {
        val onGlasses = glasses(voiceChimeTones(cue))
        playbackJob?.cancel()
        playbackJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var track: AudioTrack? = null
                try {
                    if (!onGlasses) {
                        withContext(backgroundDispatcher) {
                            val samples = renderVoiceChime(voiceChimeFrequencies(cue))
                            val built = buildVoiceChimeTrack(samples.size).also { track = it }
                            built.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
                            ensureActive()
                            built.play()
                        }
                    }
                    delay(voiceChimeDurationMs())
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Could not play voice chime", error)
                } finally {
                    track?.release()
                    onComplete?.invoke()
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

internal fun renderVoiceChime(frequencies: DoubleArray): ShortArray {
    val noteSamples = NOTE_DURATION_MS * SAMPLE_RATE / 1_000
    val gapSamples = NOTE_GAP_MS * SAMPLE_RATE / 1_000
    val envelopeSamples = ENVELOPE_MS * SAMPLE_RATE / 1_000
    val samples = ShortArray(noteSamples * frequencies.size + gapSamples * (frequencies.size - 1))
    frequencies.forEachIndexed { noteIndex, frequency ->
        val noteOffset = noteIndex * (noteSamples + gapSamples)
        repeat(noteSamples) { sampleIndex ->
            val envelope =
                minOf(
                    1.0,
                    sampleIndex.toDouble() / envelopeSamples,
                    (noteSamples - sampleIndex - 1).toDouble() / envelopeSamples,
                )
            val wave = sin(2.0 * PI * frequency * sampleIndex / SAMPLE_RATE)
            samples[noteOffset + sampleIndex] = (wave * envelope * CHIME_GAIN * Short.MAX_VALUE).toInt().toShort()
        }
    }
    return samples
}

private fun voiceChimeDurationMs(): Long = (NOTE_DURATION_MS * 2 + NOTE_GAP_MS).toLong()
