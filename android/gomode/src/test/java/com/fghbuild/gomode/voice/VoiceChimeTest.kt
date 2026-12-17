// Tests native voice-mode chime note ordering, lifecycle transitions, and stopping chimes with their owner.
package com.fghbuild.gomode.voice

import android.media.AudioTrack
import android.os.Looper
import com.fghbuild.gomode.glasses.GlassesTone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowPausedLooper
import java.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class VoiceChimeTest {
    @Test
    fun connectionAndDisconnectionUseOppositeTwoNoteChimes() {
        assertArrayEquals(doubleArrayOf(523.25, 659.25), voiceChimeFrequencies(VoiceChimeCue.CONNECTED), 0.0)
        assertArrayEquals(doubleArrayOf(659.25, 523.25), voiceChimeFrequencies(VoiceChimeCue.DISCONNECTED), 0.0)
    }

    // The glasses' buzzer plays the same two notes, rising to connect and falling to disconnect, apart.
    // The phone stays silent, and the disconnection still completes after the chime's duration.
    @Test
    @Config(shadows = [StaticAudioTracks::class])
    fun glassesThatPlayAChimeSilenceThePhoneAndItStillCompletes() {
        StaticAudioTracks.played.clear()
        val looper = Shadow.extract<ShadowPausedLooper>(Looper.getMainLooper())
        val background = TestCoroutineScheduler()
        val sent = mutableListOf<List<GlassesTone>>()
        val chimes =
            VoiceChimes(StandardTestDispatcher(background)) {
                sent += it
                true
            }
        var completed = 0

        chimes.player().playConnected()
        chimes.player().playDisconnected { completed++ }
        background.runCurrent()
        looper.idle()
        assertEquals(0, completed)
        looper.idleFor(Duration.ofSeconds(1))
        assertEquals(1, completed)
        assertTrue(StaticAudioTracks.played.isEmpty())
        chimes.close()

        val (connected, disconnected) = sent
        for (tones in sent) {
            assertEquals(3, tones.size)
            assertEquals(0, tones[1].frequencyHz)
        }
        assertTrue(connected[0].frequencyHz < connected[2].frequencyHz)
        assertTrue(disconnected[0].frequencyHz > disconnected[2].frequencyHz)
    }

    @Test
    fun repeatedLifecycleSignalsChimeOncePerTransition() {
        val player = RecordingVoiceChimePlayer()
        val chime = VoiceModeChime(player)
        var completed = 0

        chime.connected()
        chime.connected()
        assertEquals(true, chime.disconnected { completed++ })
        assertEquals(false, chime.disconnected { completed++ })

        assertEquals(listOf("connected", "disconnected"), player.events)
        assertEquals(0, completed)
        player.finishDisconnect()
        assertEquals(1, completed)
    }

    @Test
    fun renderedChimeContainsTwoNotesSeparatedBySilence() {
        val rendered = renderVoiceChime(voiceChimeFrequencies(VoiceChimeCue.CONNECTED))
        val noteSamples = 120 * 16_000 / 1_000
        val gapSamples = 35 * 16_000 / 1_000

        assertEquals(noteSamples * 2 + gapSamples, rendered.size)
        assertEquals(true, rendered.copyOfRange(noteSamples, noteSamples + gapSamples).all { it == 0.toShort() })
    }

    // A disconnection chime's completion releases its session's audio focus, so a stopped chime still runs it.
    @Test
    @Config(shadows = [StaticAudioTracks::class])
    fun closingTheOwnerStopsAChimeReleasesItsTrackAndCompletesOnce() {
        StaticAudioTracks.played.clear()
        val looper = Shadow.extract<ShadowPausedLooper>(Looper.getMainLooper())
        // Rendering and starting the track run when the test runs this scheduler, on the test thread.
        val background = TestCoroutineScheduler()
        val chimes = VoiceChimes(StandardTestDispatcher(background))
        var completed = 0

        chimes.player().playDisconnected { completed++ }
        background.runCurrent()
        val track = StaticAudioTracks.played.single()
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
        looper.idle()
        assertEquals(0, completed)

        chimes.close()
        looper.idle()

        assertEquals(AudioTrack.STATE_UNINITIALIZED, track.state)
        assertEquals(1, completed)
        looper.idleFor(Duration.ofSeconds(1))
        assertEquals(1, completed)
    }

    // Accepts the static 16-bit PCM that Robolectric's AudioTrack drops, so a chime plays, and records played tracks.
    @Implements(AudioTrack::class)
    class StaticAudioTracks : ShadowAudioTrack() {
        @RealObject
        private lateinit var track: AudioTrack

        @Suppress("FunctionName", "UNUSED_PARAMETER") // Shadows AudioTrack's private native method.
        @Implementation
        protected fun native_write_short(
            audioData: ShortArray,
            offsetInShorts: Int,
            sizeInShorts: Int,
            format: Int,
            isBlocking: Boolean,
        ): Int = sizeInShorts

        @Implementation
        override fun play() {
            super.play()
            played += track
        }

        companion object {
            val played = mutableListOf<AudioTrack>()
        }
    }

    // Records the chimes a session asks for, on the calling thread.
    internal class RecordingVoiceChimePlayer : VoiceChimePlayer {
        val events = mutableListOf<String>()
        private var disconnectComplete: (() -> Unit)? = null

        override fun playConnected() {
            events += "connected"
        }

        override fun playDisconnected(onComplete: () -> Unit) {
            events += "disconnected"
            disconnectComplete = onComplete
        }

        fun finishDisconnect() {
            disconnectComplete?.invoke()
        }
    }
}
