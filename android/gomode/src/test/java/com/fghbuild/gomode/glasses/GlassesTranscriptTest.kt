// Tests glasses transcript lines, held tool content, its scrolled screens and server inputs, frames, and clearing.
package com.fghbuild.gomode.glasses

import android.graphics.Bitmap
import android.graphics.Color
import com.fghbuild.eveng2.G2Display
import com.fghbuild.eveng2.G2TextPage
import com.fghbuild.gomode.R
import com.fghbuild.gomode.VOICE_LISTENING_TEXT
import com.fghbuild.gomode.english
import com.fghbuild.gomode.englishFailure
import com.fghbuild.gomode.englishResources
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.sdk.v1.Input
import com.fghbuild.gomode.sdk.v1.InputDevice
import com.fghbuild.gomode.sdk.v1.InputSide
import com.fghbuild.gomode.sdk.v1.InputSource
import com.fghbuild.gomode.sdk.v1.InputSourceCapability
import com.fghbuild.gomode.sdk.v1.InputTarget
import com.fghbuild.gomode.sdk.v1.Widget
import com.fghbuild.gomode.sdk.v1.WidgetItem
import com.fghbuild.gomode.voice.InputReply
import com.fghbuild.gomode.voice.MicrophoneMode
import com.fghbuild.gomode.voice.ServerInput
import com.fghbuild.gomode.voice.TranscriptEntry
import com.fghbuild.gomode.voice.TranscriptKind
import com.fghbuild.gomode.voice.TranscriptSpeaker
import com.fghbuild.gomode.voice.UserContent
import com.fghbuild.gomode.voice.VoiceConnectStatus
import com.fghbuild.gomode.voice.VoiceIssueKey
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.gomode.voice.VoiceState
import com.fghbuild.gomode.voice.withDeviceUserText
import com.fghbuild.gomode.voice.withUserContent
import com.fghbuild.gomode.voice.withUserTurnStart
import com.fghbuild.voicegateway.sdk.v3.MessageKind
import com.fghbuild.voicegateway.sdk.v3.TranscriptDraft
import com.fghbuild.voicegateway.sdk.v3.TurnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

private val EARLIER =
    listOf(
        TranscriptEntry(TranscriptSpeaker.USER, "What time is it?", final = true),
        TranscriptEntry(TranscriptSpeaker.ASSISTANT, "It is noon.", final = true),
    )

private const val QUESTION =
    "Can you read me the list of everything that is still open on the kitchen renovation, starting with the plumbing?"
private const val REPLY =
    "Three items are open. The plumber comes on Tuesday to move the sink drain. The electrician still has to " +
        "quote the under-cabinet lights. The countertop template is booked for the following Monday morning."

// Capitals as wide as the font has: the last 96 characters of the reply overflow one Halo page.
private const val WIDE_REPLY =
    "WOW. MAXIMUM WARMTH WARNING ON WOMBAT MOUNTAIN. WHAM, MOW, WOMB, MEMO, WAWA, MUMM, WWWW, MMMM, " +
        "WAMW MWAW WOMW MOWM WMWM MWMW WWMM MMWW, WOW WOW WOW MOM MOM MOM, MAMMOTH MEMORY WAVE AT NOON."

// A link reads as one unbroken word, longer than a page.
private const val LINK_REPLY =
    "Open https://example.com/share/" +
        "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnopqrstuvwxyz" +
        "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ-end"

private val G2_FIT = G2ScreenFit(G2TextPage())

// A tool name long enough that its status line takes a second line on stock Even G2.
private const val LONG_TOOL = "a_tool_with_a_rather_long_name_that_the_status_line_wraps_on_the_stock_text_container"
private val HALO = GlassesLink.Connected(HALO_DISPLAY, HaloScreenFit, null)
private val G2 =
    GlassesLink.Connected(
        G2_DISPLAY,
        G2_FIT,
        InputDevice(listOf(Input.Down, Input.Up, Input.Yes), listOf(InputSourceCapability(InputSource.Head))),
    )
private val FACECLAW = GlassesLink.Connected(G2_FACECLAW_DISPLAY, G2PanelFit, null)
private val LISTENING = GlassesStatus(VOICE_LISTENING_TEXT, R.drawable.ic_mic)
private val NO_INPUTS = emptyFlow<WearerInput>()

// No live phone notification pins a row.
private val NO_PIN = flowOf<GlassesPin?>(null)
private val NO_WIDGET = MutableStateFlow<Widget?>(null)
private val NOD = WearerInput(Input.Yes, InputSource.Head, null)
private val SWIPE_UP = WearerInput(Input.Up, InputSource.Temple, InputSide.Left)
private val SWIPE_DOWN = WearerInput(Input.Down, InputSource.Ring, null)

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassesTranscriptTest {
    @Test
    fun theConversationShowsEachLabelledQuestionAndReplyWithoutReasoningAboveTheStatusLine() {
        val state =
            active(
                EARLIER +
                    TranscriptEntry(TranscriptSpeaker.USER, "What is the code word?", final = true) +
                    TranscriptEntry(TranscriptSpeaker.ASSISTANT, "Recall the note.", kind = TranscriptKind.REASONING) +
                    TranscriptEntry(TranscriptSpeaker.ASSISTANT, "The code word\nis cedar."),
            )
        assertEquals(
            GlassesFrame.Text(
                "You: What time is it?\nIt is noon.\nYou: What is the code word?\nThe code word is cedar.",
                LISTENING,
            ),
            glassesVoiceText(state, englishResources, true, G2, null).copy(source = null),
        )
    }

    @Test
    fun newTurnsAppendAtTheBottomAndTheOldestLeaveTheTopOnceTheyNoLongerFit() {
        for (screen in listOf(HALO, G2, FACECLAW)) {
            var transcript = emptyList<TranscriptEntry>()
            var shown = emptyList<String>()
            for (turn in 1..30) {
                transcript = transcript +
                    TranscriptEntry(TranscriptSpeaker.USER, "Question $turn?", final = true) +
                    TranscriptEntry(TranscriptSpeaker.ASSISTANT, "Answer $turn.", final = true)
                val frame = glassesVoiceText(active(transcript), englishResources, true, screen, null)
                assertTrue(frame.shownText, screen.showsWhole(frame))
                val lines = frame.text.lines()
                assertEquals(listOf("You: Question $turn?", "Answer $turn."), lines.takeLast(2))
                // The earlier lines scroll up: what showed before, less its oldest lines, stays above the new turn.
                val kept = lines.dropLast(2)
                assertEquals(shown.takeLast(kept.size), kept)
                assertTrue("$screen keeps earlier turns: $kept", turn == 1 || kept.isNotEmpty())
                shown = lines
            }
            assertFalse("$screen shows fewer than 30 turns", "You: Question 1?" in shown)
            assertTrue("$screen shows earlier turns", "Answer 29." in shown)
        }
    }

    @Test
    fun theStatusLineSaysWhatVoiceDoesNowWithThePhonesWordsAndItsIcon() {
        val conversation = active(EARLIER)
        for ((state, status) in listOf(
            conversation to LISTENING,
            conversation.copy(microphoneMode = MicrophoneMode.MUTED) to
                GlassesStatus(english(R.string.voice_activity_muted), R.drawable.ic_mic_off),
            conversation.copy(turnState = TurnState.Transcribing) to
                GlassesStatus(english(R.string.voice_activity_transcribing), R.drawable.ic_subtitles),
            conversation.copy(turnState = TurnState.Thinking) to
                GlassesStatus(english(R.string.voice_activity_thinking), R.drawable.ic_psychology),
            conversation.copy(activeTool = "search") to
                GlassesStatus(english(R.string.voice_activity_calling_tool, "search"), R.drawable.ic_build),
            conversation.copy(speaking = true) to
                GlassesStatus(english(R.string.voice_activity_speaking), R.drawable.ic_volume_up),
            conversation.copy(
                connected = false,
                connectStatus = VoiceConnectStatus(userText(R.string.voice_status_connecting)),
            ) to
                GlassesStatus(english(R.string.voice_status_connecting), R.drawable.ic_cached),
        )) {
            for (screen in listOf(HALO, G2, FACECLAW)) {
                assertEquals(
                    GlassesFrame.Text("You: What time is it?\nIt is noon.", status),
                    glassesVoiceText(state, englishResources, true, screen, null).copy(source = null),
                )
                assertEquals(
                    "the setting off shows the status alone",
                    GlassesFrame.Text("", status),
                    glassesVoiceText(state, englishResources, false, screen, null),
                )
            }
        }
    }

    @Test
    fun aPinOnTextGlassesIsTheFirstLineAndTheConversationFitsBelowIt() {
        val state = active((1..30).flatMap { exchange("Question $it?", "Answer $it.") }.drop(EARLIER.size))
        val pin = GlassesPin("• 250 m · Turn left", null, G2)
        val frame = glassesVoiceText(state, englishResources, true, G2, pin)
        assertTrue(frame.shownText, frame.shownText.startsWith("• 250 m · Turn left\nYou: "))
        assertTrue(G2_FIT.fits(frame.shownText))
        assertTrue(frame.text.length < glassesVoiceText(state, englishResources, true, G2, null).text.length)
        assertEquals(
            "the setting off shows the pin above the status alone",
            "• 250 m · Turn left\n$VOICE_LISTENING_TEXT",
            glassesVoiceText(state, englishResources, false, G2, pin).shownText,
        )
        assertEquals(
            "a pin built for other glasses waits for its own",
            glassesVoiceText(state, englishResources, true, HALO, null),
            glassesVoiceText(state, englishResources, true, HALO, pin),
        )
    }

    @Test
    fun aFullScreenKeepsItsSourceWhenALongerStatusLineCutsItDifferently() {
        val full = active((1..30).flatMap { exchange("Question $it?", "Answer $it.") }.drop(EARLIER.size))
        // Stock Even G2 lays the status line out with the conversation; a long one wraps.
        val listening = glassesVoiceText(full, englishResources, true, G2, null)
        val tool = glassesVoiceText(full.copy(activeTool = LONG_TOOL), englishResources, true, G2, null)
        assertNotEquals(listening.text, tool.text)
        assertEquals(listening.source, tool.source)
        for ((change, state) in listOf(
            "a draft" to full.withDraft("and"),
            "a new line" to full.copy(transcript = full.transcript + TranscriptEntry(TranscriptSpeaker.USER, "More?")),
            "a revised last line" to
                full.copy(
                    transcript =
                        full.transcript.dropLast(1) + TranscriptEntry(TranscriptSpeaker.ASSISTANT, "Revised."),
                ),
        )) {
            assertNotEquals(
                "$change changes the source",
                listening.source,
                glassesVoiceText(state, englishResources, true, G2, null).source,
            )
        }
    }

    @Test
    fun aGatewayDraftAppendsTheUsersLineWhileTheUserSpeaks() {
        val state =
            active(
                EARLIER,
            ).copy(transcriptDraft = TranscriptDraft(MessageKind.TranscriptDraft, "d1", "and the"))
        assertEquals(
            "You: What time is it?\nIt is noon.\nYou: and the",
            glassesVoiceText(state, englishResources, true, HALO, null).text,
        )
    }

    @Test
    fun aDeviceRecognitionDraftShowsAsTheUsersLine() {
        val state = active(EARLIER + TranscriptEntry(TranscriptSpeaker.USER, "and the", final = false))
        assertEquals(
            "You: What time is it?\nIt is noon.\nYou: and the",
            glassesVoiceText(state, englishResources, true, HALO, null).text,
        )
    }

    @Test
    fun aLongReplyKeepsItsNewestWordsAndDropsTheQuestion() {
        val frame = glassesVoiceText(active(exchange(QUESTION, REPLY)), englishResources, true, HALO, null)
        val text = frame.text
        assertTrue(text, text.startsWith("…") && text.endsWith("Monday morning."))
        assertFalse(text, text.contains(english(R.string.voiceui_transcript_you)) || text.contains('\n'))
        assertTrue(text, HALO.showsWhole(frame))
        // The cut starts at a word.
        assertTrue(text, REPLY.contains(" " + text.removePrefix("…")))
    }

    @Test
    fun aLongQuestionKeepsItsLabelAndNewestWordsAboveAShortReply() {
        for (reply in listOf("Yes.", "Yes, the plumbing first.")) {
            val frame = glassesVoiceText(active(exchange(QUESTION, reply)), englishResources, true, HALO, null)
            val lines = frame.text.lines()
            assertEquals(2, lines.size)
            assertTrue(frame.text, lines[0].startsWith("You: …") && lines[0].endsWith("the plumbing?"))
            assertEquals(reply, lines[1])
            assertTrue(frame.text, HALO.showsWhole(frame))
        }
    }

    @Test
    fun wideCapitalsKeepTheNewestWordsThatTheirWidthLeavesRoomFor() {
        val frame = glassesVoiceText(active(exchange(QUESTION, WIDE_REPLY)), englishResources, true, HALO, null)
        val text = frame.text
        assertTrue(text, text.startsWith("…") && text.endsWith("MAMMOTH MEMORY WAVE AT NOON."))
        val kept = text.removePrefix("…")
        assertTrue(text, WIDE_REPLY.contains(" $kept"))
        assertTrue(text, HALO.showsWhole(frame))
        // As many narrow letters fit, but not one more of the capitals' words.
        assertTrue(HALO.showsWhole(frame.copy(text = "…" + "i".repeat(kept.length))))
        val more = WIDE_REPLY.substringBeforeLast(" $kept").substringAfterLast(' ')
        assertFalse(HALO.showsWhole(frame.copy(text = "…$more $kept")))
    }

    @Test
    fun aWordLongerThanAPageKeepsItsNewestCharactersOnOneHaloPage() {
        for (state in listOf(
            active(exchange(QUESTION, LINK_REPLY)),
            active(EARLIER).withDraft(LINK_REPLY),
        )) {
            val frame = glassesVoiceText(state, englishResources, true, HALO, null)
            val text = frame.text
            val label = if (state.transcriptDraft != null) "You: …" else "…"
            assertTrue(text, text.startsWith(label) && text.endsWith("XYZ-end"))
            // The cut falls inside the link, so the page shows its end and not the word before it.
            assertTrue(text, LINK_REPLY.endsWith(text.removePrefix(label)) && !text.contains("Open"))
            assertTrue(text, HALO.showsWhole(frame))
            // The image has no room for one more character of the link above the status row.
            val kept = text.length - label.length
            assertFalse(HALO.showsWhole(frame.copy(text = label + LINK_REPLY.takeLast(kept + 1))))
        }
    }

    @Test
    fun theLargerG2DisplayShowsTheWholeConversationAndCutsALongerOne() {
        assertEquals(
            "You: What time is it?\nIt is noon.\nYou: $QUESTION\n$REPLY",
            glassesVoiceText(active(exchange(QUESTION, REPLY)), englishResources, true, G2, null).text,
        )
        val reply = List(4) { REPLY }.joinToString(" ")
        val frame = glassesVoiceText(active(exchange(QUESTION, reply)), englishResources, true, G2, null)
        val text = frame.text
        assertTrue(
            text,
            text.startsWith("…") &&
                text.endsWith("Monday morning.") &&
                !text.contains(english(R.string.voiceui_transcript_you)),
        )
        assertTrue(text, text.length > 2 * REPLY.length)
        assertTrue(text, G2_FIT.fits(frame.shownText))
    }

    @Test
    fun g2KeepsTheNewestCharactersAndTheStatusLineWithinItsByteLimit() {
        // U+1D400 takes 4 UTF-8 bytes and is drawn 4 px wide: 520 of them fit ten lines but not 1999 bytes.
        val bold = "\uD835\uDC00"
        val frame = glassesVoiceText(active(exchange(QUESTION, bold.repeat(520))), englishResources, true, G2, null)
        val text = frame.shownText
        assertTrue(text.take(4), text.startsWith("…$bold") && text.endsWith("$bold\n$VOICE_LISTENING_TEXT"))
        assertTrue(text.toByteArray().size <= G2Display.MAX_TEXT_BYTES)
        // The glasses get the whole text: the byte limit cuts nothing.
        assertEquals(text, g2Text(text))
    }

    @Test
    fun framesFollowTheConnectedDisplaysFitAndClearWithoutGlasses() =
        runTest {
            val fit = MutableStateFlow<GlassesLink.Connected?>(HALO)
            val frames = follow(MutableStateFlow(active(exchange(QUESTION, REPLY))), screen = fit)
            fit.value = G2
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            fit.value = null
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(3, frames.size)
            assertFalse(frames[0], frames[0].contains(english(R.string.voiceui_transcript_you)))
            assertEquals("You: What time is it?\nIt is noon.\nYou: $QUESTION\n$REPLY\n$VOICE_LISTENING_TEXT", frames[1])
            assertEquals("", frames[2])
        }

    @Test
    fun framesFollowDraftRevisionsAtMostTwiceASecondAndEndOnTheNewest() =
        runTest {
            val words = "one two three four five six seven eight nine".split(" ")
            val voice = MutableStateFlow(active(EARLIER).withDraft(words.first()))
            val frames = follow(voice)
            for (count in 2..words.size) {
                voice.value = active(EARLIER).withDraft(words.take(count).joinToString(" "))
                advanceTimeBy(100)
                runCurrent()
            }
            advanceTimeBy(2 * GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            // Nine revisions in 0.8 s draw three frames: at once, after 0.5 s, and after 1 s.
            assertEquals(3, frames.size)
            assertTrue(frames.first(), frames.first().endsWith("You: one\n$VOICE_LISTENING_TEXT"))
            assertTrue(frames.last(), frames.last().endsWith("You: ${words.joinToString(" ")}\n$VOICE_LISTENING_TEXT"))
        }

    @Test
    fun aStateChangeThatLeavesTheTextAsItWasSendsNoFrame() =
        runTest {
            val voice = MutableStateFlow(active(EARLIER))
            val frames = follow(voice)
            voice.value = voice.value.copy(micLevel = 0.5f)
            advanceTimeBy(2 * GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(listOf("You: What time is it?\nIt is noon.\n$VOICE_LISTENING_TEXT"), frames)
        }

    @Test
    fun theStatusLineShowsOnceTheSessionListensWhateverTheSetting() =
        runTest {
            val voice = MutableStateFlow(active(emptyList()))
            val enabled = MutableStateFlow(false)
            val frames = follow(voice, enabled)
            assertEquals("a connecting session leaves the logo up", emptyList<String>(), frames)
            voice.value = voice.value.copy(listening = true)
            runCurrent()
            // An idle recognizer leaves the session ready.
            voice.value = voice.value.copy(listening = false)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            voice.value = voice.value.copy(microphoneMode = MicrophoneMode.MUTED)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            voice.value = voice.value.copy(microphoneMode = MicrophoneMode.LISTENING)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            enabled.value = true
            voice.value = voice.value.withDraft("Hello")
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            enabled.value = false
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(
                listOf(
                    VOICE_LISTENING_TEXT,
                    english(R.string.voice_activity_muted),
                    VOICE_LISTENING_TEXT,
                    "You: Hello\n$VOICE_LISTENING_TEXT",
                    VOICE_LISTENING_TEXT,
                ),
                frames,
            )
        }

    @Test
    fun eachStatusChangeSendsAFrameUnderTheSameConversation() =
        runTest {
            val voice = MutableStateFlow(active(EARLIER))
            val frames = follow(voice)
            for (next in listOf(
                voice.value.copy(turnState = TurnState.Thinking),
                voice.value.copy(activeTool = "search"),
                voice.value.copy(speaking = true),
                voice.value,
            )) {
                voice.value = next
                advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
                runCurrent()
            }
            val conversation = "You: What time is it?\nIt is noon.\n"
            assertEquals(
                listOf(
                    VOICE_LISTENING_TEXT,
                    english(R.string.voice_activity_thinking),
                    english(R.string.voice_activity_calling_tool, "search"),
                    english(R.string.voice_activity_speaking),
                    VOICE_LISTENING_TEXT,
                ).map { conversation + it },
                frames,
            )
        }

    @Test
    fun aLaterStartOfTheSameSessionSaysListeningOnlyOnceItListensAgain() =
        runTest {
            val voice = MutableStateFlow(active(emptyList()).copy(listening = true))
            val frames = follow(voice, MutableStateFlow(false))
            voice.value = VoiceState()
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            voice.value = VoiceState(connectStatus = VoiceConnectStatus(userText(R.string.voice_status_connecting)))
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(listOf(VOICE_LISTENING_TEXT, ""), frames)
            voice.value = active(emptyList()).copy(listening = true)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(listOf(VOICE_LISTENING_TEXT, "", VOICE_LISTENING_TEXT), frames)
        }

    @Test
    fun aSessionConnectsUntilItFirstListensOrHasWordsThenStaysReadyUntilItStops() =
        runTest {
            val connecting = VoiceState(connectStatus = VoiceConnectStatus(userText(R.string.voice_status_connecting)))
            val listening = active(emptyList()).copy(listening = true)
            assertEquals(
                listOf(VoicePhase.OFF, VoicePhase.CONNECTING, VoicePhase.READY, VoicePhase.OFF),
                voicePhases(
                    flowOf(
                        connecting,
                        listening,
                        listening.copy(listening = false, microphoneMode = MicrophoneMode.MUTED),
                        connecting.copy(connected = true),
                        VoiceState(),
                    ),
                ).toList(),
            )
            assertEquals(
                "a reply before the session listens",
                listOf(VoicePhase.OFF, VoicePhase.CONNECTING, VoicePhase.READY),
                voicePhases(flowOf(connecting, active(EARLIER.takeLast(1)))).toList(),
            )
        }

    @Test
    fun aSessionMutedBeforeItListensSaysMuted() =
        runTest {
            val voice =
                MutableStateFlow(active(emptyList()).copy(microphoneMode = MicrophoneMode.MUTED, listening = true))
            val frames = follow(voice)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(listOf(english(R.string.voice_activity_muted)), frames)
        }

    @Test
    fun endingTheSessionClearsTheGlasses() =
        runTest {
            val voice = MutableStateFlow(active(EARLIER))
            val frames = follow(voice)
            voice.value = voice.value.copy(connected = false)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(listOf("You: What time is it?\nIt is noon.\n$VOICE_LISTENING_TEXT", ""), frames)
        }

    @Test
    fun theSettingHidesTheConversationAndLeavesTheStatusLine() =
        runTest {
            val voice = MutableStateFlow(active(EARLIER))
            val enabled = MutableStateFlow(false)
            val frames = follow(voice, enabled)
            enabled.value = true
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            enabled.value = false
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(
                listOf(
                    VOICE_LISTENING_TEXT,
                    "You: What time is it?\nIt is noon.\n$VOICE_LISTENING_TEXT",
                    VOICE_LISTENING_TEXT,
                ),
                frames,
            )
        }

    @Test
    fun anIdleSessionLeavesTheGlassesToTheOtherOwner() =
        runTest {
            val voice = MutableStateFlow(VoiceState(transcript = EARLIER))
            val job =
                launch {
                    showVoiceTranscript(
                        voice,
                        englishResources,
                        NO_WIDGET,
                        MutableStateFlow(true),
                        MutableStateFlow(HALO),
                        NO_PIN,
                        NO_INPUTS,
                    ) { error("Idle sent $it") }
                }
            runCurrent()
            job.cancel()
            runCurrent()
        }

    @Test
    fun cancellingWhileShowingClearsTheGlasses() =
        runTest {
            val frames = mutableListOf<String>()
            val job =
                launch {
                    showVoiceTranscript(
                        MutableStateFlow(active(EARLIER)),
                        englishResources,
                        NO_WIDGET,
                        MutableStateFlow(true),
                        MutableStateFlow(HALO),
                        NO_PIN,
                        NO_INPUTS,
                    ) { frames += it.text() }
                }
            runCurrent()
            job.cancel()
            runCurrent()
            assertEquals(listOf("You: What time is it?\nIt is noon.\n$VOICE_LISTENING_TEXT", ""), frames)
        }

    @Test
    fun heldToolTextReplacesTheTranscriptUntilTheUsersNextTurnStarts() =
        runTest {
            val held = active(EARLIER).withUserContent(listOf(UserContent.Text("Build green")), null)
            val voice = MutableStateFlow(held)
            val frames = follow(voice, screen = MutableStateFlow(G2))
            // The reply to the tool result keeps the content up.
            voice.value =
                held.copy(transcript = EARLIER + TranscriptEntry(TranscriptSpeaker.ASSISTANT, "Done.", final = true))
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            // So does a realtime provider's late transcript of the speech that called the tool.
            voice.value =
                voice.value.copy(
                    transcript = voice.value.transcript + TranscriptEntry(TranscriptSpeaker.USER, "Show the build."),
                )
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            // The gateway reports new speech before its draft.
            voice.value = voice.value.withUserTurnStart().withDraft("and the")
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(
                listOf(
                    "Build green",
                    "You: What time is it?\nIt is noon. Done.\nYou: Show the build. and the\n$VOICE_LISTENING_TEXT",
                ),
                frames,
            )
        }

    @Test
    fun deviceRecognitionStartsAUserTurnWithTheFirstWordsOfEachUtterance() {
        var state = active(EARLIER)
        for ((text, final) in listOf("" to false, "and" to false, "and the" to false, "and the tests" to true)) {
            state = state.withDeviceUserText(text, final)
        }
        assertEquals(1, state.userTurnStarts)
        state = state.withDeviceUserText("thanks", final = true)
        assertEquals(2, state.userTurnStarts)
    }

    @Test
    fun heldToolContentShowsWithTheTranscriptSettingOffAndEachDisplayDrawsItsLastDrawableBlock() =
        runTest {
            val image = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            val content = listOf(UserContent.Text("2 running"), UserContent.Image(image))
            val voice = MutableStateFlow(active(EARLIER).withUserContent(content, null))
            val screen = MutableStateFlow<GlassesLink.Connected?>(HALO)
            val frames = mutableListOf<GlassesFrame>()
            backgroundScope.launch {
                showVoiceTranscript(
                    voice,
                    englishResources,
                    NO_WIDGET,
                    MutableStateFlow(false),
                    screen,
                    NO_PIN,
                    NO_INPUTS,
                    frames::add,
                )
            }
            runCurrent()
            // Even G2 declares no images, so it draws the text.
            screen.value = G2
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            voice.value = active(EARLIER + TranscriptEntry(TranscriptSpeaker.USER, "Thanks"))
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            // The held content outranks the status line, which shows alone once it ends.
            val expected =
                listOf(
                    GlassesFrame.Image(image),
                    GlassesFrame.Text("2 running"),
                    GlassesFrame.Text("", LISTENING),
                )
            assertEquals(expected, frames)
        }

    // The server's widget rides on the voice frame of glasses that draw the voice image, and a change of it
    // sends a frame; text glasses, which show no clock, get the same frame without it.
    @Test
    fun theVoiceFrameCarriesTheWidgetOnlyOnGlassesThatDrawImages() =
        runTest {
            val widget = MutableStateFlow<Widget?>(null)
            val screen = MutableStateFlow<GlassesLink.Connected?>(HALO)
            val frames = mutableListOf<GlassesFrame>()
            backgroundScope.launch {
                showVoiceTranscript(
                    MutableStateFlow(active(EARLIER)),
                    englishResources,
                    widget,
                    MutableStateFlow(false),
                    screen,
                    NO_PIN,
                    NO_INPUTS,
                    frames::add,
                )
            }
            runCurrent()
            val shown = Widget(listOf(WidgetItem(widgetIcon(Color.WHITE), "3")))

            fun settle() {
                advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
                runCurrent()
            }
            widget.value = shown
            settle()
            widget.value = null
            settle()
            widget.value = shown
            settle()
            screen.value = G2
            settle()
            assertEquals(
                listOf(null, listOf("3"), null, listOf("3"), null),
                frames.map { frame -> (frame as GlassesFrame.Text).widget?.items?.map { it.text } },
            )
            assertTrue(frames.all { it is GlassesFrame.Text && it.status == LISTENING && it.text.isEmpty() })
        }

    @Test
    fun aLongHeldTextShowsItsScreensInTurnUntilTheFirstSwipeThenScrollsALinePerSwipe() =
        runTest {
            val lines = HaloScreenFit.lines(REPLY)
            val first = glassesScreen(lines, 0, HaloScreenFit)
            val second = glassesScreen(lines, first.end, HaloScreenFit)
            assertEquals("${first.end}/${lines.size}", first.text.lines().last())
            val inputs = MutableSharedFlow<WearerInput>()
            val frames =
                follow(
                    MutableStateFlow(active(EARLIER).withUserContent(listOf(UserContent.Text(REPLY)), null)),
                    inputs = inputs,
                )
            assertEquals(listOf(first.text), frames)
            advanceTimeBy(glassesPageMillis(first.text) + GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(listOf(first.text, second.text), frames)

            // From the first swipe, only swipes move the text, a line each, and stop at either end.
            inputs.emit(SWIPE_UP)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(glassesScreen(lines, second.top - 1, HaloScreenFit).text, frames.last())
            frames.clear()
            repeat(lines.size) {
                inputs.emit(SWIPE_UP)
                advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            }
            runCurrent()
            assertEquals(first.text, frames.last())
            advanceTimeBy(10 * glassesPageMillis(first.text))
            runCurrent()
            assertEquals(first.text, frames.last())
            frames.clear()
            repeat(lines.size) {
                inputs.emit(SWIPE_DOWN)
                advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            }
            runCurrent()
            val tops = frames.map { frame -> lines.indexOf(frame.lines().first()) }
            assertEquals(tops.indices.map { it + 1 }, tops)
            assertEquals("${lines.size}/${lines.size}", frames.last().lines().last())
        }

    @Test
    fun screensOfAHeldTextEachFitAndKeepEveryWordInOrder() {
        val text = "$REPLY\n$WIDE_REPLY $LINK_REPLY $QUESTION"
        for (fit in listOf(HaloScreenFit, G2_FIT, G2PanelFit)) {
            val lines = fit.lines(text)
            assertEquals(text.filterNot(Char::isWhitespace), lines.joinToString("").filterNot(Char::isWhitespace))
            var screen = glassesScreen(lines, 0, fit)
            val bodies = mutableListOf<String>()
            while (true) {
                assertTrue(fit.fits(screen.text))
                // Each line of a screen is a row of it, so scrolling moves one line.
                assertEquals(lines.subList(screen.top, screen.end) + "${screen.end}/${lines.size}", screen.text.lines())
                bodies += lines.subList(screen.top, screen.end)
                if (screen.end == lines.size) break
                screen = glassesScreen(lines, screen.end, fit)
            }
            assertEquals(lines, bodies)
        }
    }

    @Test
    fun aHeldTextThatOneScreenShowsShowsWholeWithoutAMarker() =
        runTest {
            val frames =
                follow(
                    MutableStateFlow(
                        active(EARLIER).withUserContent(listOf(UserContent.Text("  Build green\n")), null),
                    ),
                )
            assertEquals(listOf("Build green"), frames)
        }

    @Test
    fun eachProblemTheListGainsIsShownOnceAndItsResolutionShowsNothing() =
        runTest {
            val issues = VoiceIssues()
            issues.raise(VoiceIssueKey.CONNECTION, userText(R.string.voice_gateway_unreachable))
            val shown = mutableListOf<String>()
            backgroundScope.launch { showVoiceIssues(issues.state, { englishResources }) { shown += it } }
            runCurrent()
            issues.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
            runCurrent()
            issues.resolve(VoiceIssueKey.CONNECTION, VoiceIssueKey.AUDIO_ROUTE)
            runCurrent()
            assertEquals(
                listOf(english(R.string.voice_gateway_unreachable), english(R.string.voice_audio_switch_failed)),
                shown,
            )
        }

    @Test
    fun aRetryThatFailsAgainIsShownAgainWhileThePhoneKeepsOneEntry() =
        runTest {
            val issues = VoiceIssues()
            val shown = mutableListOf<String>()
            backgroundScope.launch { showVoiceIssues(issues.state, { englishResources }) { shown += it } }
            issues.raise(VoiceIssueKey.CONNECTION, userText(R.string.voice_gateway_unreachable))
            runCurrent()
            issues.raise(VoiceIssueKey.CONNECTION, userText(R.string.voice_gateway_unreachable))
            runCurrent()
            assertEquals(
                listOf(english(R.string.voice_gateway_unreachable), english(R.string.voice_gateway_unreachable)),
                shown,
            )
            assertEquals(1, issues.state.value.entries.size)
        }

    @Test
    fun aSettingsFieldProblemIsShownOnceSettingsClose() =
        runTest {
            val issues = VoiceIssues()
            val shown = mutableListOf<String>()
            backgroundScope.launch { showVoiceIssues(issues.state, { englishResources }) { shown += it } }
            val hide = issues.showSettings()
            issues.raise(
                VoiceIssueKey.SAVE_SPEECH,
                UserText.Failure(R.string.failed_save_speech, ErrorDescription(ErrorCause.STORAGE)),
            )
            runCurrent()
            assertEquals(emptyList<String>(), shown)
            hide()
            runCurrent()
            assertEquals(listOf(englishFailure(R.string.failed_save_speech, ErrorCause.STORAGE)), shown)
        }

    // A notice replaces the one before it, so problems gained in one change share one.
    @Test
    fun problemsGainedTogetherShowInOneNotice() =
        runTest {
            val issues = VoiceIssues()
            val hide = issues.showSettings()
            issues.raise(
                VoiceIssueKey.SAVE_SPEECH,
                UserText.Failure(R.string.failed_save_speech, ErrorDescription(ErrorCause.STORAGE)),
            )
            issues.raise(
                VoiceIssueKey.SAVE_RECOGNITION,
                UserText.Failure(R.string.failed_save_recognition, ErrorDescription(ErrorCause.STORAGE)),
            )
            val shown = mutableListOf<String>()
            backgroundScope.launch { showVoiceIssues(issues.state, { englishResources }) { shown += it } }
            runCurrent()
            hide()
            runCurrent()
            assertEquals(
                listOf(
                    "Could not save speech output. Phone storage unavailable.\n" +
                        "Could not save recognition. Phone storage unavailable.",
                ),
                shown,
            )
        }

    @Test
    fun openingAndClosingSettingsDoesNotRedrawAProblem() =
        runTest {
            val issues = VoiceIssues()
            issues.raise(
                VoiceIssueKey.SAVE_SPEECH,
                UserText.Failure(R.string.failed_save_speech, ErrorDescription(ErrorCause.STORAGE)),
            )
            val shown = mutableListOf<String>()
            backgroundScope.launch { showVoiceIssues(issues.state, { englishResources }) { shown += it } }
            runCurrent()
            val hide = issues.showSettings()
            runCurrent()
            hide()
            runCurrent()
            assertEquals(listOf(englishFailure(R.string.failed_save_speech, ErrorCause.STORAGE)), shown)
        }

    @Test
    fun aCallShowsOnlyItsFixedMessages() =
        runTest {
            val issues = VoiceIssues()
            val shown = mutableListOf<String>()
            backgroundScope.launch { showVoiceIssues(issues.state, { englishResources }) { shown += it } }
            issues.raise(VoiceIssueKey.CALL_GATEWAY, userText(R.string.voice_gateway_reported))
            issues.raise(VoiceIssueKey.CALL_CONNECTION, userText(R.string.voice_connection_failed))
            runCurrent()
            issues.raise(VoiceIssueKey.CALL_AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
            runCurrent()
            assertEquals(listOf(english(R.string.voice_audio_switch_failed)), shown)
        }

    @Test
    fun aHeldContentsServerTakesTheInputsItListsAndOtherSwipesScrollLocally() =
        runTest {
            val server = FakeServer()
            val inputs = MutableSharedFlow<WearerInput>()
            val lines = HaloScreenFit.lines(REPLY)
            val held =
                active(
                    EARLIER,
                ).withUserContent(listOf(UserContent.Text(REPLY)), server.target("c1", Input.Up, Input.Yes))
            val frames = follow(MutableStateFlow(held), inputs = inputs)
            inputs.emit(SWIPE_DOWN)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(glassesScreen(lines, 1, HaloScreenFit).text, frames.last())
            assertEquals(emptyList<Sent>(), server.sent)

            inputs.emit(SWIPE_UP)
            runCurrent()
            assertEquals(listOf(Sent("c1", Input.Up, InputSource.Temple, InputSide.Left)), server.sent)
            server.reply(InputReply(listOf(UserContent.Text("Card 2/2")), null))
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals("Card 2/2", frames.last())
            // A reply without a target ends input: a nod does nothing.
            inputs.emit(NOD)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(1, server.sent.size)
            assertEquals("Card 2/2", frames.last())
        }

    @Test
    fun inputsGoOneAtATimeWithTheNewestHandleAndAtMostTwoWait() =
        runTest {
            val server = FakeServer()
            val inputs = MutableSharedFlow<WearerInput>()
            val card = listOf(UserContent.Text("Card 1/5"))
            val held = active(EARLIER).withUserContent(card, server.target("c1", Input.Yes))
            val frames = follow(MutableStateFlow(held), inputs = inputs)
            inputs.emit(NOD)
            runCurrent()
            repeat(GLASSES_INPUT_QUEUE + 1) { inputs.emit(NOD) }
            runCurrent()
            assertEquals(listOf("c1"), server.sent.map { it.handle })
            for (card in 2..4) {
                server.reply(InputReply(listOf(UserContent.Text("Card $card/5")), server.target("c$card", Input.Yes)))
                runCurrent()
            }
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            // The last nod found the queue full.
            assertEquals(listOf("c1", "c2", "c3"), server.sent.map { it.handle })
            assertEquals("Card 4/5", frames.last())
        }

    @Test
    fun aNewToolResultCancelsTheInputInFlightAndDropsItsReply() =
        runTest {
            val server = FakeServer()
            val inputs = MutableSharedFlow<WearerInput>()
            val card = listOf(UserContent.Text("Card 1/2"))
            val voice = MutableStateFlow(active(EARLIER).withUserContent(card, server.target("c1", Input.Yes)))
            val frames = follow(voice, inputs = inputs)
            inputs.emit(NOD)
            runCurrent()
            voice.value = voice.value.withUserContent(listOf(UserContent.Text("Build green")), null)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(1, server.cancelled)
            server.reply(InputReply(listOf(UserContent.Text("Card 2/2")), null))
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(listOf("Card 1/2", "Build green"), frames)
        }

    @Test
    fun anErrorOrATimeoutEndsInputAndAnEmptyReplyEndsTheHeldContent() =
        runTest {
            val server = FakeServer()
            val inputs = MutableSharedFlow<WearerInput>()
            val lines = HaloScreenFit.lines(REPLY)
            val voice =
                MutableStateFlow(
                    active(EARLIER).withUserContent(listOf(UserContent.Text(REPLY)), server.target("c1", Input.Down)),
                )
            val frames = follow(voice, inputs = inputs)
            inputs.emit(SWIPE_DOWN)
            runCurrent()
            server.fail(IllegalStateException("unknown handle"))
            runCurrent()
            // The error keeps the screen and ends input, so the next swipe scrolls locally.
            inputs.emit(SWIPE_DOWN)
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals(1, server.sent.size)
            assertEquals(glassesScreen(lines, 1, HaloScreenFit).text, frames.last())

            voice.value =
                voice.value.withUserContent(listOf(UserContent.Text("Card 1/2")), server.target("c2", Input.Yes))
            runCurrent()
            inputs.emit(NOD)
            advanceTimeBy(GLASSES_INPUT_TIMEOUT_MS + 1)
            runCurrent()
            inputs.emit(NOD)
            runCurrent()
            assertEquals(listOf("c1", "c2"), server.sent.map { it.handle })
            assertEquals("Card 1/2", frames.last())

            voice.value =
                voice.value.withUserContent(listOf(UserContent.Text("Card 1/2")), server.target("c3", Input.Yes))
            runCurrent()
            inputs.emit(NOD)
            runCurrent()
            server.reply(InputReply(emptyList(), server.target("c4", Input.Yes)))
            advanceTimeBy(GLASSES_FRAME_INTERVAL_MS)
            runCurrent()
            assertEquals("You: What time is it?\nIt is noon.\n$VOICE_LISTENING_TEXT", frames.last())
            inputs.emit(NOD)
            runCurrent()
            assertEquals(listOf("c1", "c2", "c3"), server.sent.map { it.handle })
        }

    // Records the text a fake display is told to show until the test ends.
    private fun TestScope.follow(
        voice: MutableStateFlow<VoiceState>,
        enabled: MutableStateFlow<Boolean> = MutableStateFlow(true),
        screen: MutableStateFlow<GlassesLink.Connected?> = MutableStateFlow(HALO),
        inputs: Flow<WearerInput> = NO_INPUTS,
    ): MutableList<String> {
        val frames = mutableListOf<String>()
        backgroundScope.launch {
            showVoiceTranscript(voice, englishResources, NO_WIDGET, enabled, screen, NO_PIN, inputs) {
                frames +=
                    it.text()
            }
        }
        runCurrent()
        return frames
    }
}

private fun GlassesFrame.text(): String = (this as GlassesFrame.Text).shownText

// Whether this screen shows [frame]'s conversation whole: in the voice image's space above its status
// rows on glasses that draw images, or with the status line in one text screen.
private fun GlassesLink.Connected.showsWhole(frame: GlassesFrame.Text): Boolean =
    if (display.drawsImages) {
        GlassesVoiceImage(display, VOICE_LISTENING_TEXT).fits(checkNotNull(frame.status), false)(frame.text)
    } else {
        screenFit.fits(frame.shownText)
    }

private data class Sent(
    val handle: String,
    val input: Input,
    val source: InputSource?,
    val side: InputSide?,
)

// A server that answers each input it is [sent] with the next [reply] or [fail], and counts inputs [cancelled] in flight.
private class FakeServer {
    val sent = mutableListOf<Sent>()
    var cancelled = 0
    private val replies = Channel<Result<InputReply>>(Channel.UNLIMITED)

    fun target(
        handle: String,
        vararg inputs: Input,
    ) = ServerInput(InputTarget(handle, inputs.toList()), ::send)

    suspend fun reply(reply: InputReply) = replies.send(Result.success(reply))

    suspend fun fail(e: Exception) = replies.send(Result.failure(e))

    private suspend fun send(
        handle: String,
        input: Input,
        source: InputSource?,
        side: InputSide?,
    ): InputReply {
        sent += Sent(handle, input, source, side)
        try {
            return replies.receive().getOrThrow()
        } catch (e: CancellationException) {
            cancelled++
            throw e
        }
    }
}

private fun active(transcript: List<TranscriptEntry>) = VoiceState(connected = true, transcript = transcript)

private fun VoiceState.withDraft(text: String) =
    copy(transcriptDraft = TranscriptDraft(MessageKind.TranscriptDraft, "d1", text))

private fun exchange(
    question: String,
    reply: String,
) = EARLIER +
    TranscriptEntry(TranscriptSpeaker.USER, question, final = true) +
    TranscriptEntry(TranscriptSpeaker.ASSISTANT, reply, final = true)
