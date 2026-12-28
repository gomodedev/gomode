// Android provider media to fake or opted-in GPT-Live, Gemini and MOSS-Live: playback, muting, tools, relay, TURN.
package com.fghbuild.gomode.voice

import android.Manifest
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.UiDevice
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.ModelAcceptance
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.service.DISPATCH_TOOL
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.theme.GoModeTheme
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

// The fixture's production gateway offers "production-live", "production-duplex" and "production-turn", whose media
// peers reach fake GPT-Live, Gemini Live Interactions and MOSS-Live endpoints directly, the last one through TURN, or
// the provider the fixture's -live-provider names; the fixture relays the control WebSocket to record the playback
// reports and the speech events.
@RunWith(AndroidJUnit4::class)
class ProviderMediaSessionTest {
    @get:Rule
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)

    @Test
    fun playbackReportsDriveTheProviderSpeechEvents() =
        withProviderSession { session ->
            // The client opens the channel the plan lists and sends its microphone to the provider.
            awaitFixture { it.getJSONArray("providerDataChannels").length() > 0 }
            assertEquals("oai-events", fixtureStats().getJSONArray("providerDataChannels").getString(0))
            awaitFixture { it.getLong("providerMicrophonePackets") > 0 }

            // Reports go out while nothing plays; the provider's tone then turns into gateway speech events.
            awaitFixture { it.getInt("providerPlaybackReports") > 0 }
            val before = speechKinds(fixtureStats()).size
            fixtureRequest("/fixture/provider-speak", "POST", """{"milliseconds":1500}""")
            awaitState(session) { it.speaking }
            awaitState(session) { !it.speaking }
            assertEquals(listOf("speech.started", "speech.ended"), speechKinds(fixtureStats()).drop(before))

            val report = fixtureStats().getJSONObject("providerPlayback")
            Log.i("ProviderMediaSessionTest", "latest peer.playback: $report")
            for (counter in RECEIVER_COUNTERS) {
                assertTrue("peer.playback lacks $counter: $report", report.has(counter))
            }
            assertTrue("No samples received: $report", report.getLong("totalSamplesReceived") > 0)
            assertTrue("No audio energy: $report", report.getDouble("totalAudioEnergy") > 0)
            assertTrue("Playback must be audible: $report", report.getBoolean("audible"))
        }

    // A cancelled reply that the provider keeps sending stays muted until it ends: the muted output still reports
    // the energy the provider sends, so the gateway unmutes only once the provider goes quiet.
    @Test
    fun cancelledSpeechStaysMutedUntilTheProviderStops() =
        withProviderSession { session ->
            awaitFixture { it.getInt("providerPlaybackReports") > 0 }
            val before = speechKinds(fixtureStats()).size
            val outputsBefore = fixtureStats().getJSONArray("providerOutputPlayback").length()
            val speakMs = 4_000L
            val spoke = System.nanoTime()
            fixtureRequest("/fixture/provider-speak", "POST", """{"milliseconds":$speakMs}""")
            awaitState(session) { it.speaking }
            fixtureRequest("/fixture/provider-cancel", "POST")
            awaitFixture { "peer.output unmuted" in speechKinds(it).drop(before) }
            val unmutedAfterMs = (System.nanoTime() - spoke) / 1_000_000
            assertEquals(
                listOf("speech.started", "peer.output muted", "speech.ended", "peer.output unmuted"),
                speechKinds(fixtureStats()).drop(before),
            )
            val outputs = fixtureStats().getJSONArray("providerOutputPlayback")
            val muted = outputs.getJSONObject(outputsBefore)
            val unmuted = outputs.getJSONObject(outputsBefore + 1)
            Log.i("ProviderMediaSessionTest", "peer.playback at mute: $muted; at unmute: $unmuted")
            assertTrue("Unmuted ${unmutedAfterMs}ms after the ${speakMs}ms reply began", unmutedAfterMs >= speakMs)
            // The reply played on for seconds after the mute, at about 0.1 energy per second.
            val energy = unmuted.getDouble("totalAudioEnergy") - muted.getDouble("totalAudioEnergy")
            assertTrue("Muted output reported $energy energy: $muted then $unmuted", energy > 0.1)
            assertFalse("Muted output must not be audible: $unmuted", unmuted.getBoolean("audible"))
            // Providers that pace their speech by the reports need the playout to advance while muted.
            val emitted = unmuted.getLong("jitterBufferEmittedCount") - muted.getLong("jitterBufferEmittedCount")
            assertTrue("Muted output played $emitted samples: $muted then $unmuted", emitted > 48_000)
        }

    // Gemini marks its events channel relayed: the provider calls a tool on the channel it opens, reads the result on
    // the app's, then asks for a new connection to the same interaction, over which it speaks.
    @Test
    fun relayedEventsCarryAToolCallAcrossARenegotiation() =
        withProviderSession(DUPLEX_CHOICE) { session ->
            awaitFixture { it.getInt("providerConnections") == 1 && it.getLong("providerMicrophonePackets") > 0 }
            assertEquals(listOf("events"), strings(fixtureStats().getJSONArray("providerDataChannels")))
            val call =
                JSONObject()
                    .put("event_type", "function_call")
                    .put("call_id", "c1")
                    .put("name", DISPATCH_TOOL)
                    .put(
                        "arguments",
                        JSONObject().put("kind", "mcp").put("tool", SECRET_WORD_TOOL).put("arguments", JSONObject()),
                    )
            fixtureRequest("/fixture/provider-event", "POST", call.toString())
            awaitFixture { "function_result" in strings(it.getJSONArray("providerEvents")) }
            assertTrue(SECRET_WORD_TOOL in strings(fixtureStats().getJSONArray("mcpToolCalls")))

            fixtureRequest("/fixture/provider-event", "POST", """{"event_type":"interaction.requires_reconnection"}""")
            awaitFixture { it.getInt("providerConnections") == 2 && it.getLong("providerMicrophonePackets") > 0 }
            // The replacement plan's playback reports drive the speech events.
            val before = speechKinds(fixtureStats()).size
            fixtureRequest("/fixture/provider-speak", "POST", """{"milliseconds":1500}""")
            awaitState(session) { it.speaking }
            awaitState(session) { !it.speaking }
            assertEquals(listOf("speech.started", "speech.ended"), speechKinds(fixtureStats()).drop(before))
        }

    // Gemini closes the events channels as it moves the media, before the gateway's replacement plan reaches the app: a
    // tool result the gateway relays in between waits for the next connection's channel.
    @Test
    fun relayHoldsGatewayDataWhileTheChannelIsClosed() =
        withProviderSession(DUPLEX_CHOICE) { _ ->
            awaitFixture {
                it.getInt("providerConnections") == 1 &&
                    "events" in strings(it.getJSONArray("providerDataChannels"))
            }
            fixtureRequest("/fixture/provider-drop-events", "POST")
            val data = fixtureStats().getInt("providerGatewayData")
            val call =
                JSONObject()
                    .put("event_type", "function_call")
                    .put("call_id", "c1")
                    .put("name", DISPATCH_TOOL)
                    .put(
                        "arguments",
                        JSONObject().put("kind", "mcp").put("tool", SECRET_WORD_TOOL).put("arguments", JSONObject()),
                    )
            fixtureRequest("/fixture/provider-event", "POST", call.toString())
            // The gateway sends the replacement plan after the result on the same WebSocket, so the app handles the
            // result first.
            awaitFixture { it.getInt("providerGatewayData") > data }
            fixtureRequest("/fixture/provider-event", "POST", """{"event_type":"interaction.requires_reconnection"}""")
            awaitFixture {
                it.getInt("providerConnections") == 2 &&
                    "function_result" in strings(it.getJSONArray("providerEvents"))
            }
        }

    // The fake MOSS-Live endpoint takes TURN relay candidates only and never opens a channel in-band. Its session gets
    // ready once the app relayed the settings and their confirmation on "control"; a reply announced on "rtc-ctl"
    // makes the gateway send positions, which the app writes on the lossy "telemetry".
    @Test
    fun turnOnlyPeerRelaysNegotiatedChannels() =
        withProviderSession(TURN_CHOICE) { session ->
            awaitFixture { it.getLong("providerMicrophonePackets") > 0 }
            assertFalse("telemetry" in strings(fixtureStats().getJSONArray("providerDataChannels")))
            val before = speechKinds(fixtureStats()).size
            fixtureRequest("/fixture/provider-speak", "POST", """{"milliseconds":1500}""")
            awaitState(session) { it.speaking }
            awaitState(session) { !it.speaking }
            assertEquals(listOf("speech.started", "speech.ended"), speechKinds(fixtureStats()).drop(before))
            awaitFixture { "telemetry" in strings(it.getJSONArray("providerDataChannels")) }
        }

    // The gateway reads the billed time from the event the provider sends last, over the channel the app relays.
    @Test
    fun disconnectReportsTheFinalSessionTime() {
        for ((choice, seconds) in listOf(DUPLEX_CHOICE to 1.0, TURN_CHOICE to 1.5)) {
            withProviderSession(choice) { session ->
                awaitFixture { it.getLong("providerMicrophonePackets") > 0 }
                assertEquals(choice, seconds, awaitFinalSessionTime(session), 0.0)
            }
        }
    }

    // Bills OpenAI for under a minute of GPT-Live. Start the fixture with real provider media and forward its port:
    //   go run ./internal/cmd/android-voice-fixture -live-provider openai -rtc-ip 10.0.2.2 \
    //     -production-addr 127.0.0.1:18731
    //   adb reverse tcp:18731 tcp:18731
    // then run this method with the instrumentation arguments productionGatewayBaseUrl=http://localhost:18731 and
    // gomodeLiveProvider=openai. The fixture relays a typed user.message, since the app sends none with gateway speech
    // input; the model calls the fixture's secret-word tool through the service catalog and says the word. The
    // panel's screenshot lands in the app's external files directory, which connectedDebugAndroidTest removes when
    // it uninstalls the app; to keep it, install the debug and androidTest APKs and run `adb shell am instrument -w
    // -e class <this method> -e productionGatewayBaseUrl ... -e gomodeLiveProvider openai <GoModeTestRunner>`.
    @ModelAcceptance
    @Test
    fun liveProviderSpeaksCallsAToolAndReportsSessionTime() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("gomodeLiveProvider") == "openai")
        withProviderSession { session ->
            val before = speechKinds(fixtureStats()).size
            val request =
                "Call $DISPATCH_TOOL with kind mcp, tool $SECRET_WORD_TOOL and empty arguments, " +
                    "then say the secret word out loud."
            fixtureRequest("/fixture/provider-message", "POST", JSONObject().put("text", request).toString())
            val state =
                withTimeout(LIVE_TIMEOUT_MS) {
                    session.state.first {
                        check(it.failure == null) { "Voice session failed: ${it.failure}" }
                        !it.speaking &&
                            it.usage?.totals?.sessionSeconds != null &&
                            it.transcript.any { entry ->
                                entry.speaker == TranscriptSpeaker.ASSISTANT && "pineapple" in entry.text.lowercase()
                            }
                    }
                }
            val stats = fixtureStats()
            val speech = speechKinds(stats).drop(before)
            val calls = stats.getJSONArray("mcpToolCalls")
            Log.i("ProviderMediaSessionTest", "speech events: $speech")
            Log.i("ProviderMediaSessionTest", "transcript: ${state.transcript}")
            Log.i("ProviderMediaSessionTest", "tools: ${state.toolHistory}; MCP calls: $calls")
            Log.i("ProviderMediaSessionTest", "usage: ${state.usage?.totals}")
            assertTrue("No speech.started: $speech", "speech.started" in speech)
            assertTrue("No speech.ended: $speech", "speech.ended" in speech)
            assertTrue("No catalog dispatch: ${state.toolHistory}", state.toolHistory.any { it.name == DISPATCH_TOOL })
            assertTrue("No MCP call: $calls", (0 until calls.length()).any { calls.getString(it) == SECRET_WORD_TOOL })
            capturePanel(session, "provider-media-live.png")
        }
    }

    // Bills Gemini for under a minute of Gemini Live Duplex. Start the fixture as for the GPT-Live case above with
    // `-live-provider gemini` and GEMINI_API_KEY, and run this method with gomodeLiveProvider=gemini. The model takes
    // speech only: the app hears a spoken request for an access code through its stream input, and both transcripts
    // cross the relayed events channel. The app does not play the reply while it hears a stream, so no speech events
    // follow.
    @ModelAcceptance
    @Test
    fun liveDuplexHearsSpeechAndAnswers() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("gomodeLiveProvider") == "gemini")
        val input =
            (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GoModeApplication)
                .voiceAudioInput
        withProviderSession(DUPLEX_CHOICE) { session ->
            input.offer(PcmStream(fixtureBytes("/fixture/provider-speech")))
            try {
                val state =
                    withTimeout(LIVE_TIMEOUT_MS) {
                        session.state.first {
                            check(it.failure == null) { "Voice session failed: ${it.failure}" }
                            TranscriptSpeaker.USER in it.transcript.map { entry -> entry.speaker } &&
                                it.transcript.any { entry ->
                                    entry.speaker == TranscriptSpeaker.ASSISTANT && entry.text.isNotBlank()
                                }
                        }
                    }
                Log.i("ProviderMediaSessionTest", "transcript: ${state.transcript}")
                Log.i("ProviderMediaSessionTest", "tools: ${state.toolHistory}")
            } finally {
                // Without a pick of the phone, the end of the stream would end voice.
                input.choose(VoiceAudioChoice.PHONE)
                input.offer(null)
            }
            assertTrue(awaitFinalSessionTime(session) > 0)
        }
    }

    // Bills MOSS for about two minutes. Start the fixture as for the GPT-Live case above with `-live-provider moss`
    // and MOSS_API_KEY, and run this method with gomodeLiveProvider=moss. MOSS ends a reply 15 s after the playback
    // reports stop, so a reply of 20 s proves them; speech through the app's stream input then interrupts the next.
    @ModelAcceptance
    @Test
    fun liveTurnOnlyProviderPlaysALongReplyAndYieldsToSpeech() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("gomodeLiveProvider") == "moss")
        val input =
            (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GoModeApplication)
                .voiceAudioInput
        val request =
            JSONObject().put(
                "text",
                "This is an audio test: count out loud from one to sixty in words, without stopping.",
            )
        withProviderSession(TURN_CHOICE) { session ->
            fixtureRequest("/fixture/provider-message", "POST", request.toString())
            awaitState(session) { it.speaking }
            val start = SystemClock.elapsedRealtime()
            withTimeout(LONG_REPLY_TIMEOUT_MS) {
                session.state.first {
                    check(it.failure == null) { "Voice session failed: ${it.failure}" }
                    !it.speaking
                }
            }
            val seconds = (SystemClock.elapsedRealtime() - start) / 1000
            val report = fixtureStats().getJSONObject("providerPlayback")
            Log.i("ProviderMediaSessionTest", "long reply: $seconds s; playback: $report")
            Log.i("ProviderMediaSessionTest", "transcript: ${session.state.value.transcript}")
            assertTrue("The reply lasted $seconds s", seconds >= 20)

            fixtureRequest("/fixture/provider-message", "POST", request.toString())
            awaitState(session) { it.speaking }
            delay(5_000)
            val spoken = fixtureBytes("/fixture/provider-speech")
            val interrupted = fixtureStats().getInt("providerInterruptions")
            input.offer(PcmStream(spoken))
            try {
                val spoke = SystemClock.elapsedRealtime()
                awaitFixture { it.getInt("providerInterruptions") > interrupted }
                Log.i("ProviderMediaSessionTest", "interrupted after ${SystemClock.elapsedRealtime() - spoke} ms")
                awaitState(session) { state ->
                    state.transcript.any { it.speaker == TranscriptSpeaker.USER && "code" in it.text.lowercase() }
                }
            } finally {
                // Without a pick of the phone, the end of the stream would end voice.
                input.choose(VoiceAudioChoice.PHONE)
                input.offer(null)
            }
            Log.i("ProviderMediaSessionTest", "transcript: ${session.state.value.transcript}")
            assertTrue(awaitFinalSessionTime(session) > 0)
        }
    }

    // Disconnects the session and returns the billed seconds it reports at its end, its first ones.
    private suspend fun awaitFinalSessionTime(session: VoiceSession): Double {
        assertNull(
            session.state.value.usage
                ?.totals
                ?.sessionSeconds,
        )
        withContext(Dispatchers.Main) { session.disconnect("test") }
        assertFalse(session.state.value.connected)
        val seconds = awaitState(session) { it.usage?.totals?.sessionSeconds != null }.usage?.totals?.sessionSeconds
        Log.i("ProviderMediaSessionTest", "final session time: $seconds s")
        return requireNotNull(seconds)
    }

    // Shows the session's voice panel with usage stats and saves a screenshot to the app's external files directory.
    private fun capturePanel(
        session: VoiceSession,
        name: String,
    ) {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    val state by session.state.collectAsState()
                    GoModeTheme {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            VoicePanel(
                                voiceState = state,
                                voiceEnabled = true,
                                onConnect = {},
                                onDisconnect = {},
                                onSelectMicrophoneMode = {},
                                onSelectDevice = {},
                                onOpenSettings = {},
                                serviceReconnect = null,
                                onCycleApp = {},
                                canCycleApps = false,
                                issues = emptyList(),
                                onDismissIssues = {},
                                onOpenAppSettings = {},
                                showUsageStats = true,
                            )
                        }
                    }
                }
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val device = UiDevice.getInstance(instrumentation)
            device.waitForIdle()
            val file = File(instrumentation.targetContext.getExternalFilesDir(null), name)
            assertTrue(device.takeScreenshot(file))
            Log.i("ProviderMediaSessionTest", "screenshot: $file")
        }
    }

    // Connects a session to the production gateway's provider-media choice, runs body, and closes it.
    private fun withProviderSession(
        choice: String = PROVIDER_CHOICE,
        body: suspend (VoiceSession) -> Unit,
    ) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SettingsRepository(MemoryPreferences())
        repository.addService("fixture", productionBaseUrl)
        repository.updateVoiceChoice(productionBaseUrl, choice) {
            it.copy(preference = it.preference.copy(mode = VoiceSetupMode.ALL_IN_ONE))
        }
        repository.settings.first { it.activeServiceURL == productionBaseUrl }
        val activity = ActivityScenario.launch(MainActivity::class.java)
        val pages = ServiceShellOwner(context, repository, glassesExtensions = { null })
        val conversation =
            VoiceConversation(repository, ServiceSettingsClient(), pages.catalog, PhoneNotifications()) {
                pages.entries
            }
        val session =
            VoiceSession(
                context,
                repository,
                conversation,
                "en-US",
                VoiceIssues(),
                thinkingEarcon =
                    object : ThinkingEarcon {
                        override fun setThinking(active: Boolean) = Unit
                    },
            )
        try {
            withTimeout(TIMEOUT_MS) {
                withContext(Dispatchers.Main) { pages.prepareCall(repository.settings.value) {} }
            }
            activity.onActivity { session.connect() }
            val ready = awaitState(session) { it.connected || it.failure != null }
            assertNull(ready.failure)
            body(session)
            assertNull(session.state.value.failure)
        } finally {
            withContext(Dispatchers.Main) {
                session.close()
                pages.close()
            }
            activity.close()
        }
    }

    private fun speechKinds(stats: JSONObject): List<String> = strings(stats.getJSONArray("providerSpeech"))

    private fun strings(array: JSONArray): List<String> = (0 until array.length()).map { array.getString(it) }

    private suspend fun awaitState(
        session: VoiceSession,
        predicate: (VoiceState) -> Boolean,
    ): VoiceState =
        withTimeout(TIMEOUT_MS) {
            session.state.first {
                check(it.failure == null) { "Voice session failed: ${it.failure}" }
                predicate(it)
            }
        }

    private suspend fun awaitFixture(predicate: (JSONObject) -> Boolean) =
        withTimeout(TIMEOUT_MS) {
            while (!predicate(fixtureStats())) delay(50)
        }

    private suspend fun fixtureStats(): JSONObject = JSONObject(fixtureRequest("/fixture/stats", "GET"))

    private suspend fun fixtureBytes(path: String): ByteArray =
        withContext(Dispatchers.IO) {
            val connection = URL(productionBaseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = TIMEOUT_MS.toInt()
                connection.readTimeout = TIMEOUT_MS.toInt()
                check(connection.responseCode == HttpURLConnection.HTTP_OK) { "$path: HTTP ${connection.responseCode}" }
                connection.inputStream.use { it.readBytes() }
            } finally {
                connection.disconnect()
            }
        }

    private suspend fun fixtureRequest(
        path: String,
        method: String,
        body: String? = null,
    ): String =
        withContext(Dispatchers.IO) {
            val connection = URL(productionBaseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
            try {
                // A stalled fixture connection must fail at its call site: withTimeout cannot interrupt a blocking read.
                connection.connectTimeout = TIMEOUT_MS.toInt()
                connection.readTimeout = TIMEOUT_MS.toInt()
                connection.requestMethod = method
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.outputStream.use { it.write(body.toByteArray()) }
                }
                check(connection.responseCode == HttpURLConnection.HTTP_OK) { "$path: HTTP ${connection.responseCode}" }
                connection.inputStream.bufferedReader().use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }

    private val productionBaseUrl: String
        get() =
            requireNotNull(InstrumentationRegistry.getArguments().getString("productionGatewayBaseUrl")) {
                "productionGatewayBaseUrl instrumentation argument is required"
            }

    private companion object {
        const val TIMEOUT_MS = 30_000L

        // Bounds the billed exchange: GPT-Live answers a typed request with a tool call and speech within seconds.
        const val LIVE_TIMEOUT_MS = 45_000L

        // Bounds the count to sixty, which takes about 40 s to speak.
        const val LONG_REPLY_TIMEOUT_MS = 90_000L
        const val SECRET_WORD_TOOL = "fixture_secret_word"
        const val PROVIDER_CHOICE = "production-live"
        const val DUPLEX_CHOICE = "production-duplex"
        const val TURN_CHOICE = "production-turn"
        val RECEIVER_COUNTERS =
            listOf(
                "jitterBufferEmittedCount",
                "removedSamplesForAcceleration",
                "insertedSamplesForDeceleration",
                "concealedSamples",
                "totalSamplesReceived",
            )
    }
}

// Plays pcm, 16 kHz mono 16-bit little-endian, in real-time 10 ms frames as a microphone does, then silence until
// closed.
private class PcmStream(
    private val pcm: ByteArray,
) : VoiceAudioSource.Stream {
    override fun open(
        sink: PcmSink,
        onEnd: () -> Unit,
    ): AutoCloseable {
        val running = AtomicBoolean(true)
        val frames =
            thread(name = "pcm-stream") {
                val frame = ByteArray(VOICE_AUDIO_RATE_HZ / 100 * 2)
                var offset = 0
                var deadline = SystemClock.elapsedRealtime()
                while (running.get()) {
                    frame.fill(0)
                    val n = minOf(frame.size, pcm.size - offset)
                    if (n > 0) pcm.copyInto(frame, 0, offset, offset + n)
                    offset += n
                    sink.write(frame, frame.size)
                    deadline += 10
                    val wait = deadline - SystemClock.elapsedRealtime()
                    if (wait > 0) Thread.sleep(wait)
                }
            }
        return AutoCloseable {
            running.set(false)
            frames.join()
        }
    }
}
