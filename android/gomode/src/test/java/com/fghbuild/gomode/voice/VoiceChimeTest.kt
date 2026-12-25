// Tests native voice-mode chime notes, their order, session lifecycle transitions, and stopping them with their owner.
package com.fghbuild.gomode.voice

import android.media.AudioTrack
import android.os.Looper
import com.fghbuild.gomode.glasses.GlassesTone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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
    // Starting rises and ending falls, between the same two pitches.
    @Test
    fun startNotesRiseAndEndNotesFallBetweenTheSamePitches() {
        assertTrue(VoiceChimeNote.CONNECTING.frequencyHz < VoiceChimeNote.CONNECTED.frequencyHz)
        assertEquals(VoiceChimeNote.CONNECTED.frequencyHz, VoiceChimeNote.DISCONNECTING.frequencyHz, 0.0)
        assertEquals(VoiceChimeNote.CONNECTING.frequencyHz, VoiceChimeNote.DISCONNECTED.frequencyHz, 0.0)
    }

    // Each note reaches the glasses' buzzer as one tone once the note before it ends, and the phone stays
    // silent. The completion of the last note waits for both.
    @Test
    @Config(shadows = [StaticAudioTracks::class])
    fun glassesThatPlayEachNoteSilenceThePhoneAndNotesPlayInTurn() {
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

        chimes.play(VoiceChimeNote.DISCONNECTING)
        chimes.play(VoiceChimeNote.DISCONNECTED) { completed++ }
        background.runCurrent()
        looper.idle()
        assertEquals(1, sent.size)
        looper.idleFor(Duration.ofMillis(200))
        assertEquals(2, sent.size)
        assertEquals(0, completed)
        looper.idleFor(Duration.ofSeconds(1))
        assertEquals(1, completed)

        val (first, second) = sent.map { it.single() }
        assertTrue(first.frequencyHz > second.frequencyHz)
        assertTrue(StaticAudioTracks.played.isEmpty())
        chimes.close()
    }

    @Test
    fun aSessionChimesEachStartAndEndOnceAndStaysSilentThroughRecovery() {
        val player = RecordingVoiceChimePlayer()
        val chime = VoiceModeChime(player)
        var completed = 0

        chime.connected()
        chime.started()
        chime.started()
        chime.connected()
        chime.connected()
        assertEquals(true, chime.ending())
        assertEquals(false, chime.ending())
        chime.ended { completed++ }
        chime.ended { completed++ }

        assertEquals(
            listOf(
                VoiceChimeNote.CONNECTING,
                VoiceChimeNote.CONNECTED,
                VoiceChimeNote.DISCONNECTING,
                VoiceChimeNote.DISCONNECTED,
            ),
            player.events,
        )
        // The repeated end completes at once; the first waits for its note.
        assertEquals(1, completed)
        player.finishLast()
        assertEquals(2, completed)
    }

    // A hang-up while starting ends the start; a new start before the end completes cancels the end note.
    @Test
    fun anEndCommandWhileStartingChimesAndANewStartSilencesItsCompletion() {
        val player = RecordingVoiceChimePlayer()
        val chime = VoiceModeChime(player)
        var completed = 0

        assertEquals(false, chime.ending())
        chime.started()
        assertEquals(true, chime.ending())
        chime.started()
        chime.ended { completed++ }

        assertEquals(
            listOf(VoiceChimeNote.CONNECTING, VoiceChimeNote.DISCONNECTING, VoiceChimeNote.CONNECTING),
            player.events,
        )
        assertEquals(1, completed)
    }

    // A glasses gesture or car dial announces its start before its session exists. Its session's start
    // plays no second note; a start that fails before any session ends with the end notes.
    @Test
    fun anAnnouncedStartIsTakenOverByTheSessionOrEndedWhenAbandoned() {
        val sent = mutableListOf<Int>()
        val chimes =
            VoiceChimes(StandardTestDispatcher(TestCoroutineScheduler())) {
                sent += it.single().frequencyHz
                true
            }
        val looper = Shadow.extract<ShadowPausedLooper>(Looper.getMainLooper())

        val taken = chimes.startRequested()
        VoiceModeChime(chimes).started()
        chimes.startAbandoned(taken)
        looper.idleFor(Duration.ofSeconds(1))
        assertEquals(1, sent.size)

        sent.clear()
        chimes.startAbandoned(chimes.startRequested())
        looper.idleFor(Duration.ofSeconds(1))
        assertEquals(3, sent.size)
        assertTrue(sent[0] < sent[1])
        assertTrue(sent[1] > sent[2])
        chimes.close()
    }

    // An end's completion releases its session's audio focus, so a stopped note still runs it.
    @Test
    @Config(shadows = [StaticAudioTracks::class])
    fun closingTheOwnerStopsANoteReleasesItsTrackAndCompletesOnce() {
        StaticAudioTracks.played.clear()
        val looper = Shadow.extract<ShadowPausedLooper>(Looper.getMainLooper())
        // Rendering and starting the track run when the test runs this scheduler, on the test thread.
        val background = TestCoroutineScheduler()
        val chimes = VoiceChimes(StandardTestDispatcher(background))
        var completed = 0
        var queuedCompleted = 0

        chimes.play(VoiceChimeNote.DISCONNECTED) { completed++ }
        chimes.play(VoiceChimeNote.CONNECTING) { queuedCompleted++ }
        background.runCurrent()
        val track = StaticAudioTracks.played.single()
        assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
        looper.idle()
        assertEquals(0, completed)

        chimes.close()
        // The first note's end resumes the queued one before close() cancels it, so it waits on this scheduler.
        background.runCurrent()
        looper.idle()

        assertEquals(AudioTrack.STATE_UNINITIALIZED, track.state)
        assertEquals(1, completed)
        assertEquals(1, queuedCompleted)
        looper.idleFor(Duration.ofSeconds(1))
        assertEquals(1, completed)
        assertEquals(1, StaticAudioTracks.played.size)
    }

    // A phone note waits for a starting call's audio to reach its route; a glasses note does not.
    @Test
    @Config(shadows = [StaticAudioTracks::class])
    fun aPhoneNoteWaitsForTheCallAudioRoute() {
        StaticAudioTracks.played.clear()
        val looper = Shadow.extract<ShadowPausedLooper>(Looper.getMainLooper())
        val background = TestCoroutineScheduler()
        val route = CallAudioRoute()
        val call = Any()
        route.hold(call)
        val chimes = VoiceChimes(StandardTestDispatcher(background), route::awaitSettled)

        chimes.play(VoiceChimeNote.CONNECTED)
        background.runCurrent()
        looper.idle()
        assertTrue(StaticAudioTracks.played.isEmpty())
        route.release(call)
        looper.idle()
        background.runCurrent()
        assertEquals(1, StaticAudioTracks.played.size)
        chimes.close()
    }

    @Test
    fun aRenderedNoteStartsAndEndsSilent() {
        val rendered = renderVoiceChimeNote(VoiceChimeNote.CONNECTING.frequencyHz)

        assertEquals(0.toShort(), rendered.first())
        assertEquals(0.toShort(), rendered.last())
        assertTrue(rendered.any { it != 0.toShort() })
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

    // Records the notes a session asks for, on the calling thread; the last note completes on finishLast().
    internal class RecordingVoiceChimePlayer : VoiceChimePlayer {
        val events = mutableListOf<VoiceChimeNote>()
        private var lastComplete: (() -> Unit)? = null

        override fun play(
            note: VoiceChimeNote,
            onComplete: () -> Unit,
        ) {
            events += note
            lastComplete = onComplete
        }

        fun finishLast() {
            lastComplete?.invoke()
            lastComplete = null
        }
    }
}
