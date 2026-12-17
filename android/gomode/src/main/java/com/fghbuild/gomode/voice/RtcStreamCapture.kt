// Transmits a selected voice audio stream on the WebRTC microphone track in place of the phone microphone.
//
// stream-webrtc-android 1.3.10 offers no input other than the phone microphone: JavaAudioDeviceModule's
// Builder stores an AudioRecordDataCallback but never hands it to WebRtcAudioRecord, and SamplesReadyCallback
// receives a copy (stream-webrtc-android/src/main/java/org/webrtc/audio/JavaAudioDeviceModule.java and
// WebRtcAudioRecord.java at tag 1.3.10, https://github.com/GetStream/webrtc-android). Its capture
// post-processor can write the captured audio: AudioProcessingImpl::ProcessCaptureStreamLocked runs it after
// echo cancellation, noise suppression, and gain control, before the encoder
// (modules/audio_processing/audio_processing_impl.cc), and ExternalAudioProcessor::Process passes channel 0,
// num_frames FloatS16 samples covering 10 ms, so the rate is num_frames * 100
// (extensions/android/audio-processing/src/external_audio_processor.cc, https://github.com/GetStream/webrtc).
//
// The audio device module therefore keeps the phone microphone open as the capture clock, with hardware
// AEC and NS, and the post-processor overwrites each 10 ms with the stream, resampled linearly from 16 kHz.
// Ducking then applies as it does to the phone microphone. The stream's thread writes and the audio thread
// reads: reading starts once JITTER_MS is buffered and restarts that way after the stream runs dry, which
// sends silence. The stream's clock drifts from the capture clock, so the resampler consumes up to
// MAX_DRIFT faster or slower in proportion to how far the buffer sits from JITTER_MS; a burst beyond
// CAPACITY_MS still loses its oldest samples.
//
// A session that GlassesVoiceOwner starts in the background keeps this clock: Android opens the phone
// AudioRecord silenced (dumpsys audio "silenced:true") and still delivers its 10 ms frames, so the stream
// goes out, no phone audio does, and no privacy indicator shows; measured on API 35 and 37 emulators, and on
// a Pixel 8 Pro on Android 17 with Even G2 glasses. It still opens the phone microphone. An audio device
// module whose capture reads the stream, with no AudioRecord, would remove that; revisit if the silenced
// record misbehaves on a phone or Android stops delivering silenced frames.
package com.fghbuild.gomode.voice

import org.webrtc.ExternalAudioProcessingFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

// Measured on a Pixel 8 Pro on Android 17 with Even G2 glasses on Faceclaw/45, which notify a 50 ms packet
// every 50 ms (G2Microphone.SAMPLES_PER_PACKET), so JITTER_MS holds two. Their stream ran at 16,018 to 16,062 Hz
// on the phone's clock, up to 0.38 % fast, which MAX_DRIFT absorbs: without the drift correction, 3-minute
// calls lost 1,600 and 8,160 samples to overflow. Over 3-minute gateway calls with speech and pauses, foreground
// and background, writes came at most 97 ms apart and never ran the stream dry; each call reached CAPACITY_MS
// once with no late write, which points at a pause of the capture clock, and one lost 1,919 samples to it.
// Before the first read the stream may write for up to a second; it starts JITTER_MS behind, and the samples it
// skipped do not count as dropped, so dropped samples measure drift and capture pauses alone.
private const val JITTER_MS = 100
private const val CAPACITY_MS = 300
private const val JITTER_SAMPLES = VOICE_AUDIO_RATE_HZ * JITTER_MS / 1_000

// The largest rate correction, reached once the buffer sits JITTER_MS away from its target: 2 % shifts the
// pitch below what speech recognition notices and drains a 200 ms excess in 10 s.
private const val MAX_DRIFT = 0.02

internal class RtcStreamCapture : PcmSink {
    private val ring = ShortArray(VOICE_AUDIO_RATE_HZ * CAPACITY_MS / 1_000)
    private var head = 0
    private var size = 0
    private var reading = false
    private var started = false
    private var underruns = 0
    private var dropped = 0
    private var skipped = 0
    private var deepest = 0
    private var firstWriteNanos = 0L
    private var lastWriteNanos = 0L
    private var longestGapNanos = 0L
    private var lateWrites = 0

    // Samples written before the last write, which the time from the first write to the last one covers.
    private var timedSamples = 0L
    private var lastWriteSamples = 0

    // Audio-thread interpolation between the two stream samples around the next output sample.
    private var previous = 0f
    private var next = 0f
    private var phase = 0.0

    override fun write(
        pcm: ByteArray,
        count: Int,
    ) {
        val now = System.nanoTime()
        synchronized(this) {
            if (lastWriteNanos == 0L) {
                firstWriteNanos = now
            } else {
                longestGapNanos = maxOf(longestGapNanos, now - lastWriteNanos)
                if (now - lastWriteNanos > JITTER_MS * 1_000_000L) lateWrites++
            }
            lastWriteNanos = now
            timedSamples += lastWriteSamples
            lastWriteSamples = count / 2
            for (offset in 0 until count step 2) {
                if (size == ring.size) {
                    head = (head + 1) % ring.size
                    size--
                    if (started) dropped++ else skipped++
                }
                ring[(head + size) % ring.size] =
                    ((pcm[offset].toInt() and 0xff) or (pcm[offset + 1].toInt() shl 8)).toShort()
                size++
            }
            if (started) deepest = maxOf(deepest, size)
        }
    }

    /** read overwrites [frames] native-endian FloatS16 samples of [buffer] with the stream at [rateHz]. */
    fun read(
        buffer: ByteBuffer,
        frames: Int,
        rateHz: Int,
    ) {
        synchronized(this) {
            if (!reading && size >= JITTER_SAMPLES) {
                reading = true
                if (!started) {
                    // The stream starts JITTER_MS behind, not as far behind as what it wrote before the first read.
                    started = true
                    skipped += size - JITTER_SAMPLES
                    head = (head + size - JITTER_SAMPLES) % ring.size
                    size = JITTER_SAMPLES
                    deepest = size
                }
            }
            val drift = if (reading) (size - JITTER_SAMPLES) * MAX_DRIFT / JITTER_SAMPLES else 0.0
            val step = VOICE_AUDIO_RATE_HZ * (1 + drift.coerceIn(-MAX_DRIFT, MAX_DRIFT)) / rateHz
            for (index in 0 until frames) {
                buffer.putFloat(index * Float.SIZE_BYTES, previous + (next - previous) * phase.toFloat())
                phase += step
                while (phase >= 1.0) {
                    phase -= 1.0
                    previous = next
                    next = take()
                }
            }
        }
    }

    /**
     * describe reports how often the stream ran dry and how many samples it lost to overflow while read, then the
     * samples skipped before the first read, the waits between writes longer than JITTER_MS and the longest one, the
     * deepest buffer while read, and the
     * stream's sample rate measured on the phone's monotonic clock, whose distance from 16 kHz is the drift.
     */
    fun describe(): String =
        synchronized(this) {
            val gapMs = longestGapNanos / 1_000_000
            val deepestMs = deepest * 1_000 / VOICE_AUDIO_RATE_HZ
            val elapsed = lastWriteNanos - firstWriteNanos
            val rate = if (elapsed > 0) "%.1f Hz".format(Locale.ROOT, timedSamples * 1e9 / elapsed) else "unknown"
            "$underruns underruns, $dropped dropped samples; $skipped skipped samples, " +
                "$lateWrites write gaps over $JITTER_MS ms, longest $gapMs ms, deepest fill $deepestMs ms, " +
                "stream rate $rate on the phone's clock"
        }

    private fun take(): Float {
        if (reading && size == 0) {
            reading = false
            underruns++
        }
        if (!reading) return 0f
        val sample = ring[head]
        head = (head + 1) % ring.size
        size--
        return sample.toFloat()
    }
}

/** RtcCaptureProcessing replaces the processed capture with [stream] when one is set, then ducks it. */
internal class RtcCaptureProcessing(
    private val stream: () -> RtcStreamCapture?,
    private val ducking: MicrophoneDucking,
) : ExternalAudioProcessingFactory.AudioProcessing {
    override fun initialize(
        sampleRateHz: Int,
        numChannels: Int,
    ) = ducking.initialize(sampleRateHz, numChannels)

    override fun reset(newRate: Int) = ducking.reset(newRate)

    override fun process(
        numBands: Int,
        numFrames: Int,
        buffer: ByteBuffer,
    ) {
        buffer.order(ByteOrder.nativeOrder())
        stream()?.read(buffer, numFrames, numFrames * 100)
        ducking.process(numBands, numFrames, buffer)
    }
}
