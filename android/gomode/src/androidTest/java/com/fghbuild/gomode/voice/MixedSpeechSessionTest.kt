// Exercises WebRTC sessions whose recognition and speech run on different sides, and async tool cancellation.
package com.fghbuild.gomode.voice

import android.Manifest
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fghbuild.gomode.LocalEmulatorOnly
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.service.DISPATCH_TOOL
import com.fghbuild.gomode.service.QUERY_TOOL
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.voicegateway.sdk.v3.TurnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

// Device stages use a scripted DeviceSpeech: the model-free platform recognizer only reports silence.
@RunWith(AndroidJUnit4::class)
class MixedSpeechSessionTest {
    @get:Rule
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)

    @Test
    fun gatewayRecognitionSpeaksAssistantTextOnTheDeviceAndStopsOnBargeIn() =
        // Held playback keeps the reply audible after generation ends.
        withSession(SpeechStageLocation.GATEWAY, SpeechStageLocation.DEVICE, holdPlayback = true) { session, speech ->
            // Turn completion and the final transcript events arrive separately; wait for both.
            val spoken =
                awaitState(session) { state ->
                    state.speaking && state.turnState == TurnState.Idle && state.transcript.all { it.final }
                }
            assertEquals(
                listOf(
                    TranscriptSpeaker.USER to "How is the service doing?",
                    TranscriptSpeaker.ASSISTANT to "Your service is ready.",
                ),
                spoken.transcript.map { it.speaker to it.text },
            )
            assertEquals(listOf("Your service is ready."), speech.spoken)
            val setup = setupFrame()
            assertEquals("""{"input":"gateway","output":"client"}""", setup.getJSONObject("speech").toString())
            assertEquals("fixture-asr", setup.getString("recognitionModelID"))
            assertFalse(setup.has("synthesisModelID"))
            assertNull("Gateway recognition must not start device recognition", speech.listening.value)

            fixtureRequest("/fixture/interrupt", "POST")
            val interrupted = awaitState(session) { !it.speaking }
            assertEquals(TurnState.Idle, interrupted.turnState)
            assertTrue("Barge-in did not stop device playback", speech.stops > 0)
            assertNull(interrupted.failure)
        }

    @Test
    fun deviceRecognitionSendsUserTextAndCancelsGatewaySpeechOnBargeIn() =
        withSession(SpeechStageLocation.DEVICE, SpeechStageLocation.GATEWAY) { session, speech ->
            val micFrames = fixtureStats().getInt("micFrames")
            val messages = fixtureStats().getJSONArray("rtcUserMessages").length()
            val cancels = fixtureStats().getInt("rtcTurnCancels")
            val setup = setupFrame()
            assertEquals("""{"input":"client","output":"gateway"}""", setup.getJSONObject("speech").toString())
            assertEquals("fixture-tts", setup.getString("synthesisModelID"))
            assertFalse(setup.has("recognitionModelID"))

            var listener = awaitListener(speech, null)
            withContext(Dispatchers.Main) { listener.onPartial("Status") }
            awaitState(session) { state -> state.transcript.any { !it.final && it.text == "Status" } }
            withContext(Dispatchers.Main) { listener.onResult("Status please") }
            val replied =
                awaitState(session) {
                    it.turnState == TurnState.Idle &&
                        !it.speaking &&
                        it.transcript.lastOrNull()?.text == "Your service is ready."
                }
            assertEquals(
                listOf(
                    TranscriptSpeaker.USER to "Status please",
                    TranscriptSpeaker.ASSISTANT to "Your service is ready.",
                ),
                replied.transcript.map { it.speaker to it.text },
            )
            assertEquals("Status please", fixtureStats().getJSONArray("rtcUserMessages").getString(messages))

            // Gateway speech keeps device recognition open, so user speech cancels the reply.
            listener = awaitListener(speech, listener)
            withContext(Dispatchers.Main) { listener.onResult("hold") }
            awaitState(session) { it.speaking && it.listening }
            listener = awaitListener(speech, listener)
            withContext(Dispatchers.Main) { listener.onPartial("wait") }
            val cancelled = awaitState(session) { !it.speaking && it.turnState == TurnState.Idle }
            assertNull(cancelled.failure)
            awaitFixture { it.getInt("rtcTurnCancels") == cancels + 1 }
            withContext(Dispatchers.Main) { listener.onResult("wait") }
            val resumed =
                awaitState(session) {
                    it.turnState == TurnState.Idle &&
                        !it.speaking &&
                        it.transcript.lastOrNull()?.text ==
                        "Your service is ready." &&
                        it.transcript.any { entry -> entry.text == "wait" }
                }
            assertEquals(
                listOf("Status please", "hold", "wait"),
                fixtureStats().getJSONArray("rtcUserMessages").let { all ->
                    (messages until all.length()).map { all.getString(it) }
                },
            )
            assertTrue(resumed.transcript.all { it.final })
            assertTrue("Gateway speech must not use device speech", speech.spoken.isEmpty())
            val streamed = fixtureStats().getInt("micFrames") - micFrames
            assertEquals("Device recognition must not stream the microphone", 0, streamed)
        }

    @Test
    fun recoveryResendsTheMixedSetupAndKeepsSpeakingOnTheDevice() =
        withSession(SpeechStageLocation.GATEWAY, SpeechStageLocation.DEVICE) { session, speech ->
            awaitState(session) { it.turnState == TurnState.Idle && it.transcript.size == 2 }
            assertEquals(listOf("Your service is ready."), speech.spoken)
            val setups = fixtureStats().getInt("rtcSetups")
            val first = setupFrame()

            // The fixture drops the peer as a lost gateway does; ICE loss starts recovery.
            fixtureRequest("/fixture/drop", "POST")
            awaitState(session) { !it.connected }
            awaitFixture { it.getInt("rtcSetups") == setups + 1 }
            awaitState(session) { it.connected }
            val recovered = setupFrame()
            for (key in listOf("speech", "recognitionModelID")) {
                assertEquals(key, first.get(key).toString(), recovered.get(key).toString())
            }
            assertFalse(recovered.has("synthesisModelID"))
            withTimeout(TIMEOUT_MS) {
                while (speech.spoken.size < 2) delay(50)
            }
            assertEquals(listOf("Your service is ready.", "Your service is ready."), speech.spoken)
            assertEquals("Recovery must keep the session's device speech", 1, speech.creations)
            assertNull("Gateway recognition must not start device recognition", speech.listening.value)
        }

    // The production gateway runs voicertc's bridge and local stack over fake model endpoints, so this
    // covers the production session protocol, synthesis and teardown from Android's WebRTC stack.
    @Test
    fun productionGatewaySpeaksTheModelReplyAndNamesTheClientHangUp() =
        withSession(
            SpeechStageLocation.DEVICE,
            SpeechStageLocation.GATEWAY,
            service = productionBaseUrl,
        ) { session, speech ->
            val cleanups = fixtureStats().getJSONArray("productionCleanups").length()
            val listener = awaitListener(speech, null)
            withContext(Dispatchers.Main) { listener.onResult("Status please") }
            val replied =
                awaitState(session) {
                    it.turnState == TurnState.Idle &&
                        !it.speaking &&
                        it.transcript.lastOrNull()?.text == "Production gateway reply."
                }
            assertEquals(
                listOf(
                    TranscriptSpeaker.USER to "Status please",
                    TranscriptSpeaker.ASSISTANT to "Production gateway reply.",
                ),
                replied.transcript.map { it.speaker to it.text },
            )
            assertTrue("Production gateway did not synthesize the reply", fixtureStats().getInt("productionSpeech") > 0)
            assertTrue("Gateway speech must not use device speech", speech.spoken.isEmpty())

            withContext(Dispatchers.Main) { session.disconnect("test hang-up") }
            awaitFixture { it.getJSONArray("productionCleanups").length() > cleanups }
            assertEquals(
                "client ended the session",
                fixtureStats().getJSONArray("productionCleanups").getString(cleanups),
            )
        }

    // The production recognizer takes 16 kHz audio, so the gateway's answer caps the microphone's Opus
    // encoder at that rate, and Android's WebRTC stack accepts it.
    @Test
    fun productionGatewayCapsTheMicrophoneRate() =
        withSession(
            SpeechStageLocation.GATEWAY,
            SpeechStageLocation.GATEWAY,
            service = productionBaseUrl,
        ) { session, _ ->
            awaitFixture { stats ->
                stats.getJSONArray("productionMicrophoneRates").let { rates ->
                    (0 until rates.length()).any { rates.getInt(it) == 16_000 }
                }
            }
            awaitState(session) { it.connected }
            assertNull(session.state.value.failure)
        }

    @Test
    fun gatewayStagesNameTheirModelsAndLeaveDeviceSpeechUnused() =
        withSession(SpeechStageLocation.GATEWAY, SpeechStageLocation.GATEWAY) { session, speech ->
            val state = awaitState(session) { it.transcript.size >= 2 }
            assertEquals(
                listOf(TranscriptSpeaker.USER, TranscriptSpeaker.ASSISTANT),
                state.transcript.map { it.speaker },
            )
            val setup = setupFrame()
            assertEquals("""{"input":"gateway","output":"gateway"}""", setup.getJSONObject("speech").toString())
            assertEquals("fixture-asr", setup.getString("recognitionModelID"))
            assertEquals("fixture-tts", setup.getString("synthesisModelID"))
            assertEquals("Gateway stages must not create device speech", 0, speech.creations)
        }

    // Declare all names the fixture's MCP tools: its read-only lookup is declared readOnly and async and
    // only answers once its caller abandons the request, which tool.cancel makes the client do.
    @Test
    fun toolCancelAbortsTheAsyncMcpCallAndSendsNoResult() =
        withSession(
            SpeechStageLocation.GATEWAY,
            SpeechStageLocation.GATEWAY,
            serverTools = ServerTools.DECLARE,
        ) { session, _ ->
            awaitFixture { "fixture_lookup" in declaredHints(it) }
            val hints = declaredHints(fixtureStats())
            assertEquals("readOnly async", hints["fixture_lookup"])
            assertEquals("Only read-only MCP tools are readOnly and async", "", hints["fixture_note"])
            assertEquals("", hints["fixture_echo"])

            val calls = fixtureStats().getJSONArray("mcpToolCalls").length()
            fixtureRequest("/fixture/tool", "POST", """{"id":"lookup-1","name":"fixture_lookup","args":{}}""")
            awaitFixture { it.getJSONArray("mcpToolCalls").length() > calls }
            awaitState(session) { it.activeTool == "fixture_lookup" }
            fixtureRequest("/fixture/cancel", "POST", """{"id":"lookup-1"}""")
            awaitFixture { "fixture_lookup" in strings(it.getJSONArray("mcpToolCallsCancelled")) }
            awaitState(session) { it.activeTool == null }

            // The data channel is ordered: a result for the cancelled call would precede this one.
            fixtureRequest("/fixture/tool", "POST", """{"id":"note-1","name":"fixture_note","args":{}}""")
            awaitFixture { "note-1" in toolResultIDs(it) }
            assertEquals(listOf("note-1"), toolResultIDs(fixtureStats()).filter { it == "note-1" || it == "lookup-1" })
        }

    // Discover on demand reaches the same read-only lookup through query_service_tool, which is declared
    // readOnly and async while dispatch_service_tool stays sync; tool.cancel stops the dispatched call too.
    // Local only: toolCancelAbortsTheAsyncMcpCallAndSendsNoResult covers the same cancellation in CI.
    @LocalEmulatorOnly
    @Test
    fun toolCancelAbortsTheAsyncQueryDispatchAndSendsNoResult() =
        withSession(SpeechStageLocation.GATEWAY, SpeechStageLocation.GATEWAY) { session, _ ->
            awaitFixture { QUERY_TOOL in declaredHints(it) }
            val hints = declaredHints(fixtureStats())
            assertEquals("readOnly async", hints[QUERY_TOOL])
            assertEquals("", hints[DISPATCH_TOOL])

            val stats = fixtureStats()
            val calls = stats.getJSONArray("mcpToolCalls").length()
            val cancelled = stats.getJSONArray("mcpToolCallsCancelled").length()
            fixtureRequest(
                "/fixture/tool",
                "POST",
                """{"id":"query-lookup","name":"$QUERY_TOOL","args":{"tool":"fixture_lookup","arguments":{}}}""",
            )
            awaitFixture { it.getJSONArray("mcpToolCalls").length() > calls }
            assertEquals("fixture_lookup", fixtureStats().getJSONArray("mcpToolCalls").getString(calls))
            awaitState(session) { it.activeTool == "fixture_lookup" }
            fixtureRequest("/fixture/cancel", "POST", """{"id":"query-lookup"}""")
            awaitFixture { it.getJSONArray("mcpToolCallsCancelled").length() > cancelled }
            awaitState(session) { it.activeTool == null }

            // A tool that is not read-only is refused without an MCP call. The data channel is ordered: a
            // result for the cancelled call would precede this one.
            fixtureRequest(
                "/fixture/tool",
                "POST",
                """{"id":"query-note","name":"$QUERY_TOOL","args":{"tool":"fixture_note","arguments":{}}}""",
            )
            awaitFixture { "query-note" in toolResultIDs(it) }
            val after = fixtureStats()
            assertEquals(
                listOf("query-note"),
                toolResultIDs(after).filter { it == "query-note" || it == "query-lookup" },
            )
            assertEquals(
                "fixture_note is not a read-only MCP tool. Call it with $DISPATCH_TOOL.",
                toolResult(after, "query-note")
                    .getJSONObject("result")
                    .getJSONObject("result")
                    .getString("error"),
            )
            assertEquals(calls + 1, after.getJSONArray("mcpToolCalls").length())
        }

    private fun withSession(
        recognition: SpeechStageLocation,
        speech: SpeechStageLocation,
        holdPlayback: Boolean = false,
        service: String = baseUrl,
        serverTools: ServerTools = ServerTools.DISCOVER,
        block: suspend (VoiceSession, ScriptedSpeech) -> Unit,
    ): Unit =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val repository = SettingsRepository(MemoryPreferences())
            repository.addService("fixture", service)
            repository.updateServerTools(serverTools)
            repository.updateSavedVoiceSetup(null) {
                it.copy(
                    preference =
                        it.preference.copy(
                            mode = VoiceSetupMode.SEPARATE_STAGES,
                            recognition = recognition,
                            speech = SpeechOutput.at(speech),
                            languageModel = VoiceLanguageModel.GATEWAY,
                        ),
                )
            }
            repository.settings.first {
                it.activeServiceURL == service &&
                    it.serverTools == serverTools &&
                    it.voiceSetup.effectiveRecognition == recognition &&
                    it.voiceSetup.effectiveSpeech == speech
            }
            val activity = ActivityScenario.launch(MainActivity::class.java)
            val pages = ServiceShellOwner(context, repository, glassesExtensions = { null })
            val conversation =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    pages.catalog,
                    PhoneNotifications(),
                ) {
                    pages.entries
                }
            val deviceSpeech = ScriptedSpeech(holdPlayback)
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
                    createDeviceSpeech = {
                        deviceSpeech.creations++
                        deviceSpeech
                    },
                )
            try {
                withTimeout(TIMEOUT_MS) {
                    withContext(Dispatchers.Main) { pages.prepareCall(repository.settings.value) {} }
                }
                activity.onActivity { session.connect() }
                val ready = awaitState(session) { it.connected || it.failure != null }
                assertNull(ready.failure)
                block(session, deviceSpeech)
            } finally {
                withContext(Dispatchers.Main) {
                    session.close()
                    pages.close()
                }
                activity.close()
            }
        }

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

    // Each utterance starts a new listener; [previous] already delivered its result.
    private suspend fun awaitListener(
        speech: ScriptedSpeech,
        previous: Listener?,
    ): Listener = withTimeout(TIMEOUT_MS) { speech.listening.filterNotNull().first { it !== previous } }

    private suspend fun awaitFixture(predicate: (JSONObject) -> Boolean) =
        withTimeout(TIMEOUT_MS) {
            while (!predicate(fixtureStats())) delay(50)
        }

    private suspend fun setupFrame(): JSONObject = fixtureStats().getJSONObject("rtcSetup")

    // The hints each tool of the latest WebRTC session.setup sets, among "readOnly async", empty when none.
    private fun declaredHints(stats: JSONObject): Map<String, String> {
        val tools = stats.optJSONObject("rtcSetup")?.optJSONArray("tools") ?: return emptyMap()
        return (0 until tools.length()).associate {
            val tool = tools.getJSONObject(it)
            val hints = listOf("readOnly", "async").filter { hint -> tool.optBoolean(hint) }
            tool.getString("name") to hints.joinToString(" ")
        }
    }

    private fun toolResultIDs(stats: JSONObject): List<String> {
        val results = stats.getJSONArray("toolResults")
        return (0 until results.length()).map { results.getJSONObject(it).getString("id") }
    }

    private fun toolResult(
        stats: JSONObject,
        id: String,
    ): JSONObject {
        val results = stats.getJSONArray("toolResults")
        return (0 until results.length()).map { results.getJSONObject(it) }.single { it.getString("id") == id }
    }

    private fun strings(array: JSONArray): List<String> = (0 until array.length()).map { array.getString(it) }

    private suspend fun fixtureStats(): JSONObject = JSONObject(fixtureRequest("/fixture/stats", "GET"))

    private suspend fun fixtureRequest(
        path: String,
        method: String,
        body: String? = null,
    ): String =
        withContext(Dispatchers.IO) {
            val connection = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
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

    // Both gateways share one fixture, so fixture controls and stats use the controlled gateway's URL.
    private val baseUrl: String
        get() =
            requireNotNull(InstrumentationRegistry.getArguments().getString("gatewayBaseUrl")) {
                "gatewayBaseUrl instrumentation argument is required"
            }

    private val productionBaseUrl: String
        get() =
            requireNotNull(InstrumentationRegistry.getArguments().getString("productionGatewayBaseUrl")) {
                "productionGatewayBaseUrl instrumentation argument is required"
            }

    /** One device recognition utterance's callbacks; the session calls and stops them on the main thread. */
    private class Listener(
        val onResult: (String) -> Unit,
        val onPartial: (String) -> Unit,
    )

    private class ScriptedSpeech(
        private val holdPlayback: Boolean,
    ) : DeviceSpeech {
        override val microphoneRms = MutableStateFlow(0f)
        override val languageState = MutableStateFlow<SpeechLanguageState>(SpeechLanguageState.Ready)
        val listening = MutableStateFlow<Listener?>(null)
        val spoken = CopyOnWriteArrayList<String>()

        @Volatile var creations = 0

        @Volatile var stops = 0

        override suspend fun checkLanguage() = languageState.value

        override suspend fun downloadLanguage() = Unit

        override fun isAvailable() = true

        override fun startListening(
            onResult: (String) -> Unit,
            onPartial: (String) -> Unit,
            onIdle: () -> Unit,
            onError: (UserText) -> Unit,
        ) {
            listening.value = Listener(onResult, onPartial)
        }

        override fun stopListening() {
            listening.value = null
        }

        override fun speak(
            text: String,
            onDone: () -> Unit,
            onError: (UserText) -> Unit,
        ) {
            spoken.add(text)
            if (!holdPlayback) onDone()
        }

        override fun stopSpeaking() {
            stops++
        }

        override fun close() = Unit
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
    }
}
