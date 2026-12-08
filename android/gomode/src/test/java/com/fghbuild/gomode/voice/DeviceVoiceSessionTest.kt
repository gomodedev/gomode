// Unit tests for the on-device text voice session state machine and helpers.
package com.fghbuild.gomode.voice

import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.speech.SpeechRecognizer
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.LocalLlmModel
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.service.VoiceTokenClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.observeVoiceStartup
import com.fghbuild.gomode.ui.web.FrontendVoiceTools
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.completeFrontendPreparation
import com.fghbuild.voicegateway.sdk.v2.UserMessage
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Message
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DeviceVoiceSessionTest {
    @Test
    fun replacementReadinessRetriesWithinTheRecoveryBudgetAndHangupCancelsItsDeadline() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            for (hangup in listOf(false, true)) {
                val sockets = mutableListOf<FakeWebSocket>()
                val listeners = mutableListOf<WebSocketListener>()
                val session =
                    createSession(FakeSpeech()) { _, listener ->
                        listeners += listener
                        FakeWebSocket().also { sockets += it }
                    }
                try {
                    session.connect()
                    runCurrent()
                    listeners.first().onOpen(sockets.first(), upgradeResponse())
                    listeners.first().onMessage(sockets.first(), """{"kind":"session.ready"}""")
                    runCurrent()
                    listeners.first().onFailure(sockets.first(), IOException("route lost"), null)
                    runCurrent()
                    advanceTimeBy(1_000)
                    runCurrent()
                    assertEquals(2, sockets.size)
                    listeners.last().onOpen(sockets.last(), upgradeResponse())
                    runCurrent()
                    if (hangup) {
                        session.disconnect("test")
                    } else {
                        // A replacement that never becomes ready is retried with backoff.
                        advanceTimeBy(15_000)
                        runCurrent()
                        assertTrue(sockets.last().closed)
                        assertNull(session.state.value.failure)
                        advanceTimeBy(2_000)
                        runCurrent()
                        assertEquals(3, sockets.size)
                        listeners.last().onOpen(sockets.last(), upgradeResponse())
                        runCurrent()
                        ShadowSystemClock.advanceBy(Duration.ofMillis(RECOVERY_BUDGET_MS))
                    }
                    advanceTimeBy(15_000)
                    runCurrent()
                    assertEquals(if (hangup) 2 else 3, sockets.size)
                    assertTrue(sockets.last().closed)
                    assertFalse(session.state.value.connected)
                    if (hangup) {
                        assertNull(session.state.value.failure)
                    } else {
                        assertEquals(RECOVERY_EXHAUSTED_ERROR, session.state.value.failure)
                    }
                    val terminal = session.state.value
                    listeners.last().onMessage(sockets.last(), """{"kind":"session.ready"}""")
                    runCurrent()
                    assertEquals(terminal, session.state.value)
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun tokenRejectionDuringRecoveryIsTerminalAndKeepsItsCause() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(401))
                server.start()
                val socket = FakeWebSocket()
                var listener: WebSocketListener? = null
                var preparations = 0
                val calls = FakeVoiceCallController()
                val session =
                    createSession(
                        FakeSpeech(),
                        calls = calls,
                        setupSource =
                            DeviceVoiceSetupSource.SelectedService {
                                if (preparations++ > 0) {
                                    VoiceTokenClient().fetch(server.url("/token").toString(), null, bearerToken = null)
                                }
                                testSetup()
                            },
                    ) { _, captured ->
                        listener = captured
                        socket
                    }
                try {
                    session.connect()
                    runCurrent()
                    requireNotNull(listener).onOpen(socket, upgradeResponse())
                    requireNotNull(listener).onMessage(socket, """{"kind":"session.ready"}""")
                    runCurrent()
                    requireNotNull(listener).onFailure(socket, IOException("old route"), null)
                    runCurrent()
                    advanceTimeBy(1_000)
                    runCurrent()
                    val error =
                        withContext(Dispatchers.Default) {
                            withTimeout(5_000) { session.state.first { it.failure != null }.failure }
                        }
                    assertTrue(error.orEmpty().contains("HTTP 401"))
                    advanceTimeBy(60_000)
                    runCurrent()
                    assertEquals(2, preparations)
                    assertEquals(1, server.requestCount)
                    assertEquals(1, calls.endedLocal)
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun gatewayWaitsOfflineAndRestoresTheSameConversationOnANewRoute() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val sockets = mutableListOf<FakeWebSocket>()
            val listeners = mutableListOf<WebSocketListener>()
            var frontendReady = true
            val session =
                createSession(FakeSpeech(), frontendTools = FrontendVoiceTools { frontendReady }) { _, listener ->
                    listeners += listener
                    FakeWebSocket().also { sockets += it }
                }
            try {
                session.connect()
                runCurrent()
                listeners.single().onOpen(sockets.single(), upgradeResponse())
                listeners.single().onMessage(sockets.single(), """{"kind":"session.ready"}""")
                runCurrent()
                assertTrue(session.state.value.connected)
                val conversation =
                    DeviceVoiceSession::class.java.getDeclaredField("conversationID").run {
                        isAccessible = true
                        get(session)
                    }
                val context = RuntimeEnvironment.getApplication()
                val connectivity = shadowOf(context.getSystemService(ConnectivityManager::class.java))
                val callback = connectivity.networkCallbacks.single()
                callback.onLost(requireNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork))
                runCurrent()
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals(1, sockets.size)
                assertTrue(sockets.first().closed)
                assertNull(session.state.value.failure)
                assertFalse(session.state.value.connected)
                frontendReady = false
                session.announce("Alert received during handoff")
                callback.onBlockedStatusChanged(ShadowNetwork.newInstance(42), false)
                runCurrent()
                assertEquals(2, sockets.size)
                listeners.last().onOpen(sockets.last(), upgradeResponse())
                listeners.last().onMessage(sockets.last(), """{"kind":"session.ready"}""")
                runCurrent()
                assertTrue(session.state.value.connected)
                assertTrue(sockets.last().sent.any { it.contains("Alert received during handoff") })
                advanceTimeBy(20_000)
                runCurrent()
                assertTrue(session.state.value.connected)
                assertEquals(
                    conversation,
                    DeviceVoiceSession::class.java.getDeclaredField("conversationID").run {
                        isAccessible = true
                        get(session)
                    },
                )
                // A late failure on the abandoned socket cannot end the replacement call.
                listeners.first().onFailure(sockets.first(), IOException("old route"), null)
                runCurrent()
                assertNull(session.state.value.failure)
                session.disconnect("test")
                callback.onBlockedStatusChanged(ShadowNetwork.newInstance(43), false)
                advanceTimeBy(10_000)
                runCurrent()
                assertEquals(2, sockets.size)
                assertTrue(connectivity.networkCallbacks.isEmpty())
            } finally {
                session.close()
            }
        }

    @Test
    fun gatewayResponseCountsMatchIdentityAcrossStreamingAndFinalization() {
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(FakeSpeech()) { _, captured ->
                listener = captured
                socket
            }
        try {
            session.connect()
            val backend = requireNotNull(listener)
            backend.onOpen(socket, upgradeResponse())
            backend.onMessage(socket, """{"kind":"session.ready"}""")

            fun report(
                id: String,
                tokens: Int,
            ) {
                backend.onMessage(
                    socket,
                    """{"kind":"session.usage","sessionID":"one","provider":"test","model":"model",
                        "totals":{"inputTokens":100},"responseID":"$id",
                        "responseUsage":{"inputTokens":$tokens,"outputTokens":0}}""",
                )
            }
            report("a", 10)
            backend.onMessage(socket, """{"kind":"assistant.text.delta","text":"First.","responseID":"a"}""")
            backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            backend.onMessage(socket, """{"kind":"assistant.text.delta","text":"Second.","responseID":"b"}""")
            report("b", 20)
            report("a", 11)
            backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertEquals(2, session.state.value.transcript.size)
            assertEquals(
                listOf(11L, 20L),
                session.state.value.transcript
                    .map { it.responseUsage?.inputTokens },
            )
            assertTrue(
                session.state.value.transcript
                    .all { it.final },
            )
            session.disconnect("test")
            assertEquals(
                11L,
                session.state.value.transcript
                    .first()
                    .responseUsage
                    ?.inputTokens,
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun usageSurvivesFailureAndDisconnectButResetsForANewConversation() {
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(FakeSpeech()) { _, captured ->
                listener = captured
                socket
            }
        try {
            session.connect()
            val backend = requireNotNull(listener)
            backend.onOpen(socket, upgradeResponse())
            backend.onMessage(
                socket,
                """{"kind":"session.usage","sessionID":"one","provider":"test","model":"model",
                    "totals":{"inputTokens":123,"outputTokens":0}}""",
            )
            backend.onMessage(
                socket,
                """{"kind":"session.usage","sessionID":"one","provider":"test","model":"model",
                    "totals":{"inputTokens":123,"outputTokens":0}}""",
            )
            assertEquals(
                123L,
                session.state.value.usage
                    ?.totals
                    ?.inputTokens,
            )
            session.setError("Failed")
            assertEquals(
                123L,
                session.state.value.usage
                    ?.totals
                    ?.inputTokens,
            )
            session.disconnect("test")
            assertEquals(
                123L,
                session.state.value.usage
                    ?.totals
                    ?.inputTokens,
            )
            session.connect()
            assertNull(session.state.value.usage)
        } finally {
            session.close()
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        // Stops the chimes this test's sessions played, releasing their tracks.
        (RuntimeEnvironment.getApplication() as GoModeApplication).voiceChimes.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `failed barge in cancellation leaves the terminal state intact`() {
        for (partial in listOf(false, true)) {
            for (throws in listOf(false, true)) {
                val speech = FakeSpeech(completeSpeechImmediately = false)
                val socket = FakeWebSocket()
                var listener: WebSocketListener? = null
                val session =
                    createSession(speech) { _, captured ->
                        listener = captured
                        socket
                    }
                try {
                    session.connect()
                    val backend = requireNotNull(listener)
                    backend.onOpen(socket, upgradeResponse())
                    backend.onMessage(socket, """{"kind":"session.ready"}""")
                    backend.onMessage(socket, """{"kind":"assistant.text.delta","text":"Reply."}""")
                    val transcript = session.state.value.transcript
                    socket.accepted = false
                    if (throws) socket.sendFailure = IllegalStateException("private cancellation")
                    if (partial) {
                        requireNotNull(
                            speech.partialCallback,
                        )("Stop")
                    } else {
                        requireNotNull(speech.resultCallback)("Stop")
                    }
                    assertEquals(VOICE_MESSAGE_DELIVERY_ERROR, session.state.value.failure)
                    assertEquals(com.fghbuild.voicegateway.sdk.v2.TurnState.Idle, session.state.value.turnState)
                    assertFalse(session.state.value.connected)
                    assertFalse(session.state.value.listening)
                    assertFalse(
                        session.state.value.transcript
                            .any { it.text == "Stop" },
                    )
                    assertEquals(
                        transcript.map { it.text },
                        session.state.value.transcript
                            .map { it.text },
                    )
                } finally {
                    session.close()
                }
            }
        }
    }

    @Test
    fun `rejected gateway sends end the attempt and retain a visible error`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            for (toolResult in listOf(false, true)) {
                val speech = FakeSpeech()
                val socket = FakeWebSocket()
                val earcon = RecordingThinkingEarcon()
                var listener: WebSocketListener? = null
                val session =
                    createSession(speech, thinkingEarcon = earcon) { _, captured ->
                        listener = captured
                        socket
                    }
                try {
                    session.connect()
                    val backend = requireNotNull(listener)
                    if (!toolResult) socket.accepted = false
                    backend.onOpen(socket, upgradeResponse())
                    if (toolResult) {
                        backend.onMessage(socket, """{"kind":"session.ready"}""")
                        backend.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
                        advanceTimeBy(1_000)
                        runCurrent()
                        assertTrue(earcon.playing)
                        socket.accepted = false
                        backend.onMessage(
                            socket,
                            """{"kind":"tool.call","id":"mute","name":"mute","args":{}}""",
                        )
                    }
                    runCurrent()
                    assertEquals(
                        if (toolResult) VOICE_TOOL_RESULT_DELIVERY_ERROR else VOICE_MESSAGE_DELIVERY_ERROR,
                        session.state.value.failure,
                    )
                    assertFalse(session.state.value.connected)
                    assertNull(session.state.value.activeTool)
                    assertFalse(earcon.playing)
                    assertTrue(socket.closed)
                    val attempts = socket.sendAttempts
                    backend.onMessage(socket, """{"kind":"session.ready"}""")
                    assertEquals(attempts, socket.sendAttempts)
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun `startup progress stays disconnected until ready and ignores late status`() {
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(FakeSpeech()) { _, captured ->
                listener = captured
                socket
            }
        try {
            session.connect()
            val backend = requireNotNull(listener)
            backend.onOpen(socket, upgradeResponse())
            backend.onMessage(socket, """{"kind":"session.status","message":"Server is starting voice models…"}""")
            assertEquals("Server is starting voice models…", session.state.value.connectStatus)
            assertFalse(session.state.value.connected)
            val firstProgress = requireNotNull(session.state.value.startupProgressAtMillis)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
            backend.onMessage(socket, """{"kind":"session.status","message":"Server is starting voice models…"}""")
            assertTrue(requireNotNull(session.state.value.startupProgressAtMillis) > firstProgress)
            backend.onMessage(socket, """{"kind":"session.ready"}""")
            assertNull(session.state.value.connectStatus)
            assertTrue(session.state.value.connected)
            backend.onMessage(socket, """{"kind":"session.status","message":"Server is starting voice models…"}""")
            assertNull(session.state.value.connectStatus)
        } finally {
            session.close()
        }
    }

    @Test
    fun `speech omits formatting but transcript retains raw streamed text`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        try {
            session.connect()
            val backend = requireNotNull(listener)
            backend.onOpen(socket, upgradeResponse())
            backend.onMessage(socket, """{"kind":"session.ready"}""")
            val raw =
                "## Result\n- **Read** [the guide](https://example.com/a.b) and `snake_case`; " +
                    "2 * 3 = 6, _private \\*literal\\* **open"

            fun delta(text: String) {
                backend.onMessage(
                    socket,
                    Json.encodeToString(
                        com.fghbuild.voicegateway.sdk.v2.AssistantTextDelta(
                            kind = com.fghbuild.voicegateway.sdk.v2.MessageKind.AssistantTextDelta,
                            text = text,
                        ),
                    ),
                )
            }
            raw.forEach { delta(it.toString()) }
            assertEquals(listOf("Result"), speech.spoken)
            backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertEquals(
                listOf("Result", "Read the guide and snake_case; 2 * 3 = 6, _private *literal* **open"),
                speech.spoken,
            )
            assertEquals(
                raw,
                session.state.value.transcript
                    .last()
                    .text,
            )
            val boundaries =
                "*`a`*`b` and **[Step 1]**(optional); [glob *.ts](https://example.com/docs/*.ts); " +
                    "[_private](url) for _emphasis_; **int *a** and **int *b**"
            boundaries.forEach { delta(it.toString()) }
            backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertEquals(
                listOf("ab and Step 1(optional); glob *.", "ts; _private for emphasis; int *a and int *b"),
                speech.spoken.takeLast(2),
            )
            assertEquals(
                boundaries,
                session.state.value.transcript
                    .last()
                    .text,
            )
            delta("1")
            backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertEquals("1", speech.spoken.last())
            delta("[unfinished](https://")
            backend.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
            delta("**Fresh**")
            backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertEquals("Fresh", speech.spoken.last())
            delta("```kotlin")
            session.disconnect("test")
            session.connect()
            val replacement = requireNotNull(listener)
            replacement.onOpen(socket, upgradeResponse())
            replacement.onMessage(socket, """{"kind":"session.ready"}""")
            replacement.onMessage(socket, """{"kind":"assistant.text.delta","text":"New reply"}""")
            replacement.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertEquals("New reply", speech.spoken.last())
        } finally {
            session.close()
        }
    }

    @Test
    fun `disconnect cancels a remote tool handler before it changes the selected service`() =
        runTest {
            val store = MemoryPreferences()
            val settings = SettingsRepository(store)
            val first = settings.addService("First", "https://first.example")
            val second = settings.addService("Second", "https://second.example")
            settings.settings.first { it.activeServiceId == second }
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech(), settingsRepo = settings) { _, backend ->
                    listener = backend
                    socket
                }
            var entered = false
            var canceled = false
            try {
                session.connect()
                val backend = checkNotNull(listener)
                backend.onOpen(socket, upgradeResponse())
                backend.onMessage(socket, """{"kind":"session.ready"}""")
                store.beforeWrite = {
                    entered = true
                    try {
                        awaitCancellation()
                    } finally {
                        canceled = true
                    }
                }
                backend.onMessage(
                    socket,
                    """{"kind":"tool.call","id":"pending","name":"switch_server","args":{"server_id":"$first"}}""",
                )
                assertTrue(entered)
                session.disconnect("test")
                assertTrue(canceled)
                assertEquals(second, settings.settings.value.activeServiceId)
                assertFalse(socket.sent.any { it.contains("pending") })
            } finally {
                store.beforeWrite = {}
                session.close()
            }
        }

    @Test
    fun `device microphone levels follow live input and reset on mute error and disconnect`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        try {
            session.connect()
            val backend = requireNotNull(listener)
            backend.onOpen(socket, upgradeResponse())
            backend.onMessage(socket, """{"kind":"session.ready"}""")
            backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            speech.microphoneRms.value = 0.01f
            assertTrue("Ordinary speech must visibly move the meter", session.state.value.micLevel > 0.3f)
            session.setMicrophoneMode(MicrophoneMode.MUTED)
            assertEquals(0f, session.state.value.micLevel)
            speech.microphoneRms.value = 0.1f
            assertEquals(0f, session.state.value.micLevel)
            session.setMicrophoneMode(MicrophoneMode.LISTENING)
            speech.microphoneRms.value = 0.02f
            assertTrue(session.state.value.micLevel > 0.3f)
            session.setError("Connection lost")
            assertEquals(0f, session.state.value.micLevel)
            speech.microphoneRms.value = 0.03f
            assertEquals(0f, session.state.value.micLevel)
            session.disconnect("test")
            assertEquals(0f, session.state.value.micLevel)
        } finally {
            session.close()
        }
    }

    @Test
    fun `runtime language recovery removes the fault and preserves unrelated errors`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        try {
            session.connect()
            val backend = requireNotNull(listener)
            backend.onOpen(socket, upgradeResponse())
            backend.onMessage(socket, """{"kind":"session.ready"}""")
            backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertTrue(speech.listening)
            speech.languageState.value = SpeechLanguageState.Missing
            requireNotNull(speech.errorCallback).invoke("Speech language en-US is not installed")
            assertFalse(session.state.value.connected)
            assertNull(session.state.value.failure)
            session.downloadSpeechLanguage()
            assertEquals(SpeechLanguageState.Ready, speech.languageState.value)
            assertNull(session.state.value.failure)
            assertFalse(session.state.value.connected)
            session.setError("Gateway unavailable")
            session.downloadSpeechLanguage()
            assertEquals("Gateway unavailable", session.state.value.failure)
        } finally {
            session.close()
        }
    }

    @Test
    fun `recovery retains the original timing lease and cannot acquire a replacement owner`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            for (replacement in listOf(false, true)) {
                ShadowLog.clear()
                val original = VoiceStartupTiming(VoiceStartupSource.MANUAL)
                var exposed = original
                var setups = 0
                val session =
                    createSession(
                        FakeSpeech(),
                        startupTiming = { exposed },
                        setupSource =
                            DeviceVoiceSetupSource.SelectedService {
                                if (setups++ == 0) withTimeout(7) { awaitCancellation() }
                                throw SocketTimeoutException("Private recovery timeout")
                            },
                    )
                try {
                    session.connect()
                    runCurrent()
                    advanceTimeBy(7)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(7))
                    runCurrent()
                    assertTrue(
                        ShadowLog.getLogsForTag("GoModeVoiceStartup").any { it.msg.contains("event=stage_timeout") },
                    )
                    if (replacement) {
                        original.finish(VoiceStartupOutcome.SUPERSEDED)
                        exposed = VoiceStartupTiming(VoiceStartupSource.MANUAL)
                    }
                    val newerPrefix =
                        ShadowLog
                            .getLogsForTag("GoModeVoiceStartup")
                            .last()
                            .msg
                            .substringBefore(" source=")
                    session.connect(preserveTranscript = true)
                    observeVoiceStartup(backgroundScope, session, original)
                    runCurrent()
                    val records = ShadowLog.getLogsForTag("GoModeVoiceStartup").map { it.msg }
                    val terminal = records.filter { it.contains("event=finished") }
                    assertEquals(1, terminal.size)
                    if (replacement) {
                        assertTrue(terminal.single().contains("outcome=SUPERSEDED"))
                        assertFalse(terminal.single().startsWith(newerPrefix))
                    } else {
                        assertTrue(terminal.toString(), terminal.single().contains("outcome=TIMED_OUT"))
                        assertEquals(1, records.map { it.substringBefore(" source=") }.distinct().size)
                    }
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun `setup deadline records nonterminal timeout while preserving cancellation propagation`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val timing = VoiceStartupTiming(VoiceStartupSource.MANUAL)
            val session =
                createSession(
                    FakeSpeech(),
                    startupTiming = { timing },
                    setupSource = DeviceVoiceSetupSource.SelectedService { withTimeout(23) { awaitCancellation() } },
                )
            try {
                session.connect()
                runCurrent()
                advanceTimeBy(23)
                ShadowSystemClock.advanceBy(Duration.ofMillis(23))
                runCurrent()
                assertFalse(session.state.value.connected)
                assertNull(session.state.value.failure)
                assertEquals("Connecting…", session.state.value.connectStatus)
                val records =
                    ShadowLog
                        .getLogsForTag(
                            "GoModeVoiceStartup",
                        ).map { it.msg }
                assertFalse(records.any { it.contains("event=finished") })
                assertEquals(1, records.count { it.contains("event=stage_timeout stage=TOOLS") })
            } finally {
                session.close()
            }
        }

    @Test
    fun `setup and websocket timeouts retain typed causes without parsing provider text`() =
        runTest {
            val failures =
                listOf(
                    SocketTimeoutException("Private network detail") to "TIMED_OUT",
                    gatewayNetworkError(SocketTimeoutException("Private nested detail")) to "TIMED_OUT",
                    IOException("Private failure mentioning timeout") to "FAILED",
                )
            for (stage in listOf("setup", "socket")) {
                for ((failure, expected) in failures) {
                    ShadowLog.clear()
                    val timing = VoiceStartupTiming(VoiceStartupSource.MANUAL)
                    val socket = FakeWebSocket()
                    var listener: WebSocketListener? = null
                    val session =
                        createSession(
                            FakeSpeech(),
                            startupTiming = { timing },
                            setupSource =
                                DeviceVoiceSetupSource.SelectedService {
                                    if (stage == "setup") throw failure
                                    testSetup()
                                },
                        ) { _, callbacks ->
                            listener = callbacks
                            socket
                        }
                    try {
                        session.connect()
                        if (stage == "socket") requireNotNull(listener).onFailure(socket, failure, null)
                        observeVoiceStartup(backgroundScope, session, timing)
                        runCurrent()
                        assertFalse(session.state.value.connected)
                        assertTrue(session.state.value.failure != null)
                        val records = ShadowLog.getLogsForTag("GoModeVoiceStartup").map { it.msg }
                        val terminal = records.filter { it.contains("event=finished") }
                        assertEquals(1, terminal.size)
                        assertTrue(terminal.toString(), terminal.single().contains("outcome=$expected "))
                        assertFalse(records.any { it.contains("Private") })
                    } finally {
                        session.close()
                    }
                }
            }
        }

    @Test
    fun `unavailable speech language reports failed startup without changing idle recovery state`() =
        runTest {
            for (language in listOf(
                SpeechLanguageState.Missing,
                SpeechLanguageState.Pending,
                SpeechLanguageState.Unsupported,
                SpeechLanguageState.Failed("Private speech provider detail"),
            )) {
                ShadowLog.clear()
                val timing = VoiceStartupTiming(VoiceStartupSource.MANUAL)
                val speech = FakeSpeech().apply { languageState.value = language }
                var opened = false
                val session =
                    createSession(speech, startupTiming = { timing }) { _, _ ->
                        opened = true
                        FakeWebSocket()
                    }
                try {
                    session.connect()
                    observeVoiceStartup(backgroundScope, session, timing)
                    runCurrent()
                    assertFalse(opened)
                    assertFalse(session.state.value.connected)
                    assertNull(session.state.value.connectStatus)
                    assertNull(session.state.value.failure)
                    assertEquals(language, speech.languageState.value)
                    val records = ShadowLog.getLogsForTag("GoModeVoiceStartup").map { it.msg }
                    val terminal = records.filter { it.contains("event=finished") }
                    assertEquals(1, terminal.size)
                    assertTrue(terminal.toString(), terminal.single().contains("outcome=FAILED stage=SPEECH_LANGUAGE"))
                    assertFalse(records.any { it.contains("Private speech") })
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun `missing speech language blocks transport and download does not start voice`() {
        val speech = FakeSpeech()
        speech.languageState.value = SpeechLanguageState.Missing
        var opened = false
        val session =
            createSession(speech) { _, _ ->
                opened = true
                FakeWebSocket()
            }
        try {
            session.connect()
            assertFalse(opened)
            assertFalse(session.state.value.connected)
            assertNull(session.state.value.connectStatus)
            session.downloadSpeechLanguage()
            assertEquals(SpeechLanguageState.Ready, speech.languageState.value)
            assertFalse(opened)
            session.connect()
            assertTrue(opened)
        } finally {
            session.close()
        }
    }

    @Test
    fun `Android speech end sends recognized text to the remote LLM without a final callback`() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        try {
            session.connect()
            shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())).triggerSupportResult(
                android.speech.RecognitionSupport
                    .Builder()
                    .addInstalledOnDeviceLanguage("en-US")
                    .build(),
            )
            shadowOf(Looper.getMainLooper()).idle()
            val backend = requireNotNull(listener)
            backend.onOpen(socket, upgradeResponse())
            backend.onMessage(socket, """{"kind":"session.ready"}""")
            backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            shadowOf(Looper.getMainLooper()).idle()
            val disconnected = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
            disconnected.triggerOnError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            assertTrue("recognizer recovery must preserve the remote LLM connection", session.state.value.connected)
            assertNull(session.state.value.failure)
            val recognizer = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
            recognizer.triggerOnPartialResults(
                Bundle().apply {
                    putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("What is next"))
                },
            )
            recognizer.triggerOnEndOfSpeech()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertEquals(1, socket.sent.count { it.contains("user.message") && it.contains("What is next") })
            assertEquals(
                TranscriptEntry(TranscriptSpeaker.USER, "What is next", final = true),
                session.state.value.transcript
                    .single(),
            )
            backend.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
            backend.onMessage(socket, """{"kind":"assistant.text.delta","text":"Your next step."}""")
            assertEquals(
                "Your next step.",
                session.state.value.transcript
                    .last()
                    .text,
            )
        } finally {
            session.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `shared gateway keeps one call and orders switch results before focus context`() =
        runTest {
            MockWebServer().use { server ->
                server.dispatcher =
                    object : okhttp3.mockwebserver.Dispatcher() {
                        override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                            MockResponse().setBody(
                                if (request.path == "/.well-known/gomode.json") {
                                    """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,"toolGroups":[],
                        "voiceGateway":{"url":"/","required":false,"authRequired":false}}}"""
                                } else {
                                    """{"choices":[{"id":"text","label":"Text","transports":["text"]}],""" +
                                        """"defaults":[{"transport":"text","id":"text"}]}"""
                                },
                            )
                    }
                server.start()
                val repository = SettingsRepository(MemoryPreferences())
                val second = repository.addService("Tools only", "https://second.invalid")
                val first = repository.addService("Sponsor", server.url("/").toString())
                repository.updateSavedVoiceSetup(null) {
                    it.copy(
                        preference =
                            it.preference.copy(
                                mode = VoiceSetupMode.SEPARATE_STAGES,
                                recognition = SpeechStageLocation.DEVICE,
                                speech = SpeechOutput.DEVICE,
                            ),
                    )
                }
                repository.settings.first { it.activeServiceId == first && it.voiceSetup.deviceSpeech }
                val entries =
                    repository.settings.value.services.associate { service ->
                        val key = ServiceShellKey(service.id, service.url)
                        key to
                            ServiceShellSession(key) {}.also { entry ->
                                entry.bearerStore.onNavigation(key.url)
                                check(
                                    entry.bearerStore.receive(
                                        Uri.parse(key.url),
                                        true,
                                        key.url,
                                        """{"authChanged":true,"nativeAccess":true}""",
                                    ),
                                )
                                entry.updateLoad(WebShellLoadState.Ready)
                                completeFrontendPreparation(entry)
                            }
                    }
                val catalog = ServiceCatalog(backgroundScope, glassesExtensions = { null })
                val owner = VoiceConversation(repository, ServiceSettingsClient(), catalog) { entries }
                val speech = FakeSpeech(completeSpeechImmediately = false)
                val call = FakeVoiceCallController()
                val socket = FakeWebSocket()
                val listener = CompletableDeferred<WebSocketListener>()
                var transports = 0
                var pendingSwitch: CompletableDeferred<Unit>? = null
                var switchTarget = first
                val switchBlocked = Channel<Unit>()

                // beforeServerSwitch reads the session it is passed to, so the session cannot be a val.
                @Suppress("CAN_BE_VAL_LATEINIT")
                lateinit var session: DeviceVoiceSession
                session =
                    DeviceVoiceSession(
                        RuntimeEnvironment.getApplication(),
                        repository,
                        DeviceVoiceSetupSource.Shared(owner),
                        languageTag = "en-US",
                        issues = VoiceIssues(),
                        speech = speech,
                        callController = call,
                        // Publishes the selection, and its context change, while the switch is still pending.
                        beforeServerSwitch = {
                            repository.switchService(switchTarget)
                            repository.settings.first { it.activeServiceId == switchTarget }
                            session.contextChanged()
                            pendingSwitch?.let {
                                switchBlocked.send(Unit)
                                it.await()
                            }
                        },
                        webSocketFactory = { _, captured ->
                            transports++
                            listener.complete(captured)
                            socket
                        },
                    )
                try {
                    session.connect()
                    val backend = listener.await()
                    backend.onOpen(socket, upgradeResponse())
                    val beforeReady = socket.sent.size
                    session.announce("Startup alert")
                    backend.onMessage(socket, """{"kind":"session.ready"}""")
                    val startup = socket.sent.drop(beforeReady)
                    assertEquals(1, startup.size)
                    val startupContext = Json.parseToJsonElement(startup.single()).jsonObject
                    assertEquals("context.update", startupContext.getValue("kind").jsonPrimitive.content)
                    assertEquals(true, startupContext.getValue("generate").jsonPrimitive.booleanOrNull)
                    backend.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
                    backend.onMessage(socket, """{"kind":"assistant.text.delta","text":"Remember cedar."}""")
                    backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                    assertTrue(session.state.value.speaking)
                    repository.switchService(second)
                    repository.settings.first { it.activeServiceId == second }
                    session.announce("Build is waiting")
                    session.contextChanged()
                    val queuedAt = socket.sent.size
                    requireNotNull(speech.partialCallback)("Continue")
                    requireNotNull(speech.resultCallback)("Continue")
                    val admitted = socket.sent.drop(queuedAt)
                    val context = admitted.single { it.contains("context.update") }
                    assertTrue(context.contains(second))
                    assertTrue(context.contains("Build is waiting"))
                    assertFalse(
                        Json
                            .parseToJsonElement(context)
                            .jsonObject["generate"]
                            ?.jsonPrimitive
                            ?.booleanOrNull == true,
                    )
                    assertTrue(admitted.last().contains("user.message"))
                    assertTrue(admitted.indexOf(context) < admitted.lastIndex)
                    backend.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
                    backend.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
                    backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                    for (target in listOf(first, second)) {
                        val finishSwitch = CompletableDeferred<Unit>()
                        pendingSwitch = finishSwitch
                        switchTarget = target
                        backend.onMessage(
                            socket,
                            """{"kind":"tool.call","id":"$target","name":"switch_server","args":{"server_id":"$target"}}""",
                        )
                        switchBlocked.receive()
                        repository.settings.first { it.activeServiceId == target }
                        // Settings publish before the tool finishes. Force that ordering
                        // instead of treating the new selection as a result-send barrier.
                        assertFalse(socket.sent.any { it.contains("tool.result") && it.contains(target) })
                        finishSwitch.complete(Unit)
                        socket.awaitSent { frames ->
                            frames.any { it.contains("tool.result") && it.contains(target) }
                        }
                        pendingSwitch = null
                        assertTrue(socket.sent.last().contains("tool.result"))
                        val toolResultIndex = socket.sent.lastIndex
                        val usersBefore = socket.sent.count { it.contains("user.message") }
                        val cancellationsBefore = socket.sent.count { it.contains("turn.cancel") }
                        requireNotNull(speech.resultCallback)("Use this service")
                        assertEquals(cancellationsBefore + 1, socket.sent.count { it.contains("turn.cancel") })
                        assertEquals(usersBefore, socket.sent.count { it.contains("user.message") })
                        backend.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
                        socket.awaitSent { frames ->
                            frames.drop(toolResultIndex + 1).any { it.contains("user.message") }
                        }
                        val resumed = socket.sent.drop(toolResultIndex + 1)
                        assertTrue(resumed[resumed.lastIndex - 1].contains("context.update"))
                        assertTrue(resumed[resumed.lastIndex - 1].contains(target))
                        assertTrue(resumed.last().contains("user.message"))
                        backend.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
                        backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                        assertEquals(
                            "Remember cedar.",
                            session.state.value.transcript
                                .first()
                                .text,
                        )
                    }
                    val finishSwitch = CompletableDeferred<Unit>()
                    pendingSwitch = finishSwitch
                    switchTarget = first
                    backend.onMessage(
                        socket,
                        """{"kind":"tool.call","id":"delayed","name":"switch_server","args":{"server_id":"$first"}}""",
                    )
                    switchBlocked.receive()
                    val usersBefore = socket.sent.count { it.contains("user.message") }
                    requireNotNull(speech.resultCallback)("Continue after the switch")
                    assertEquals(com.fghbuild.voicegateway.sdk.v2.TurnState.Thinking, session.state.value.turnState)
                    backend.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
                    assertEquals(com.fghbuild.voicegateway.sdk.v2.TurnState.Thinking, session.state.value.turnState)
                    assertEquals(usersBefore, socket.sent.count { it.contains("user.message") })
                    finishSwitch.complete(Unit)
                    socket.awaitSent { frames ->
                        frames.last().contains("user.message") && frames.last().contains("Continue after the switch")
                    }
                    assertTrue(socket.sent[socket.sent.lastIndex - 2].contains("tool.result"))
                    assertTrue(socket.sent[socket.sent.lastIndex - 1].contains("context.update"))
                    assertTrue(socket.sent.last().contains("user.message"))
                    assertEquals(com.fghbuild.voicegateway.sdk.v2.TurnState.Thinking, session.state.value.turnState)
                    assertEquals(1, transports)
                    assertEquals(1, call.started)
                    assertEquals(1, call.activated)
                    assertEquals(0, call.endedLocal)
                    assertTrue(session.state.value.connected)
                    backend.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
                    backend.onMessage(
                        socket,
                        """{"kind":"tool.call","id":"final-mute","name":"mute","args":{}}""",
                    )
                    socket.awaitSent { frames ->
                        frames.any { it.contains("tool.result") && it.contains("final-mute") }
                    }
                    backend.onMessage(socket, """{"kind":"assistant.text.delta","text":"Buffered tail"}""")
                    session.announce("Queued alert")
                    val spokenBefore = speech.spoken.toList()
                    socket.accepted = false
                    backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                    assertEquals(VOICE_MESSAGE_DELIVERY_ERROR, session.state.value.failure)
                    assertFalse(session.state.value.speaking)
                    assertEquals(spokenBefore, speech.spoken)
                    assertEquals(1, call.endedLocal)
                    session.disconnect("test")
                    assertEquals(2, call.endedLocal)
                } finally {
                    session.close()
                    entries.values.forEach { it.close() }
                    catalog.close()
                }
            }
        }

    @Test
    fun `listens throughout assistant generation and playback`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }

        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        assertTrue(socket.sent.single().contains("\"kind\":\"session.setup\""))

        connected.onMessage(socket, """{"kind":"session.ready"}""")
        assertTrue(session.state.value.connected)
        assertFalse("ready sends no model content", socket.sent.any { it.contains("\"kind\":\"user.message\"") })
        assertTrue("listens once ready", speech.listening)

        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Hello."}""")
        assertEquals(listOf("Hello."), speech.spoken)
        assertEquals(
            "Hello.",
            session.state.value.transcript
                .single()
                .text,
        )
        assertTrue("still listening during the assistant turn", speech.listening)

        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        assertTrue("starts listening after the turn and speech end", speech.listening)

        session.disconnect("test")
        assertTrue(socket.closed)
        assertFalse(session.state.value.connected)
    }

    @Test
    fun `speech fragments do not split a gateway reply and muted replies finalize on idle`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"First sentence. "}""")
        assertFalse(
            session.state.value.transcript
                .single()
                .final,
        )
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Second sentence."}""")
        assertEquals(
            listOf(TranscriptEntry(TranscriptSpeaker.ASSISTANT, "First sentence. Second sentence.")),
            session.state.value.transcript,
        )
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        assertTrue(
            session.state.value.transcript
                .single()
                .final,
        )
        session.setMicrophoneMode(MicrophoneMode.MUTED)
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Muted reply."}""")
        assertFalse(
            session.state.value.transcript
                .last()
                .final,
        )
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        assertTrue(
            session.state.value.transcript
                .last()
                .final,
        )
        assertEquals(2, session.state.value.transcript.size)
        session.close()
    }

    @Test
    @Config(shadows = [VoiceChimeTest.StaticAudioTracks::class])
    fun `speech off shows gateway replies without speaking or chimes`() =
        runTest {
            VoiceChimeTest.StaticAudioTracks.played.clear()
            val repository = SettingsRepository(MemoryPreferences())
            repository.updateSavedVoiceSetup(null) { it.copy(preference = it.preference.withSpeechOff()) }
            repository.settings.first { it.voiceSetup.speechOff }
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech, settingsRepo = repository) { _, captured ->
                    listener = captured
                    socket
                }
            session.connect()
            val connected = requireNotNull(listener)
            connected.onOpen(socket, upgradeResponse())
            connected.onMessage(socket, """{"kind":"session.ready"}""")
            connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Silent reply."}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            val reply =
                session.state.value.transcript
                    .single()
            assertEquals("Silent reply.", reply.text)
            assertTrue(reply.final)
            assertTrue(speech.spoken.isEmpty())
            session.close()
            // Chimes play on background threads, so absence is checked against a probe chime started after the
            // session closed: exactly one track may play. A session chime fails the test whichever plays first,
            // unless it plays more than a second after the probe.
            (RuntimeEnvironment.getApplication() as GoModeApplication).voiceChimes.player().playConnected()
            assertNotNull(VoiceChimeTest.StaticAudioTracks.played.poll(5, TimeUnit.SECONDS))
            assertNull(VoiceChimeTest.StaticAudioTracks.played.poll(1, TimeUnit.SECONDS))
        }

    @Test
    fun `gateway reply finalizes while playback and listening overlap`() {
        val speech = FakeSpeech(completeSpeechImmediately = false)
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"First sentence. "}""")
        speech.speechCompletions.removeAt(0).invoke()
        assertFalse(
            session.state.value.transcript
                .single()
                .final,
        )
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Last fragment"}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        assertEquals(
            listOf(TranscriptEntry(TranscriptSpeaker.ASSISTANT, "First sentence. Last fragment", final = true)),
            session.state.value.transcript,
        )
        assertTrue(session.state.value.speaking)
        assertTrue(speech.listening)
        speech.speechCompletions.removeAt(0).invoke()
        assertFalse(session.state.value.speaking)
        assertTrue(speech.listening)
        session.close()
    }

    @Test
    fun `interruption closes the reply without leaking its unfinished speech into the next reply`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Interrupted fragment"}""")
        connected.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
        assertTrue(
            session.state.value.transcript
                .single()
                .final,
        )
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"New reply."}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        assertEquals(listOf("New reply."), speech.spoken)
        assertEquals(2, session.state.value.transcript.size)
        session.close()
    }

    @Test
    fun `local reply remains one finalized row across speech fragments and tool errors`() =
        runTest {
            MockWebServer().use { server ->
                server.enqueue(toolFailureResponse())
                server.start()
                val speech = FakeSpeech()
                val repo = SettingsRepository(MemoryPreferences())
                selectEngine(repo, VoiceLanguageModel.NEEDLE_WHISTLE)
                val session =
                    createSession(
                        speech = speech,
                        settingsRepo = repo,
                        setupSource = DeviceVoiceSetupSource.SelectedService { toolSetup(server) },
                        languageTag = "fr-CA",
                        engineFactory = { engineType ->
                            object : OnDeviceVoiceEngine {
                                override val engineType = engineType

                                override suspend fun initialize(context: EngineSessionContext) = Unit

                                override suspend fun processTurn(
                                    input: UserTurnInput,
                                    onDelta: (String) -> Unit,
                                    onUsage: suspend (EngineUsage) -> Unit,
                                    onToolCall: suspend (com.fghbuild.voicegateway.sdk.v2.ToolCall) ->
                                    kotlinx.serialization.json.JsonElement?,
                                ) {
                                    onDelta("First sentence. ")
                                    val result =
                                        onToolCall(
                                            com.fghbuild.voicegateway.sdk.v2.ToolCall(
                                                kind = com.fghbuild.voicegateway.sdk.v2.MessageKind.ToolCall,
                                                id = "call-1",
                                                name = "example_tool",
                                                args = kotlinx.serialization.json.JsonObject(emptyMap()),
                                            ),
                                        )
                                    assertEquals(
                                        Json.parseToJsonElement("""{"error":"Unavailable"}"""),
                                        result,
                                    )
                                    onDelta("Second sentence.")
                                }

                                override fun close() = Unit
                            }
                        },
                    )
                session.connect()
                requireNotNull(speech.resultCallback)("Hello")
                val finished =
                    session.state.first {
                        it.transcript.lastOrNull()?.final == true &&
                            it.transcript.size == 3
                    }
                assertEquals(
                    listOf(
                        TranscriptEntry(TranscriptSpeaker.USER, "Hello", final = true),
                        TranscriptEntry(TranscriptSpeaker.ASSISTANT, "[example_tool] Unavailable", final = true),
                        TranscriptEntry(TranscriptSpeaker.ASSISTANT, "First sentence. Second sentence.", final = true),
                    ),
                    finished.transcript,
                )
                val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                val meta =
                    Json
                        .parseToJsonElement(request.body.readUtf8())
                        .jsonObject
                        .getValue("params")
                        .jsonObject
                        .getValue("_meta")
                        .jsonObject
                assertEquals("fr-CA", meta.getValue("openai/locale").jsonPrimitive.content)
                session.close()
            }
        }

    @Test
    fun `gateway tool diagnostic does not close or split the generated reply`() =
        runTest {
            MockWebServer().use { server ->
                server.enqueue(toolFailureResponse())
                server.start()
                val speech = FakeSpeech()
                val socket = FakeWebSocket()
                var listener: WebSocketListener? = null
                val session =
                    createSession(
                        speech = speech,
                        setupSource = DeviceVoiceSetupSource.SelectedService { toolSetup(server) },
                        factory = { _, captured ->
                            listener = captured
                            socket
                        },
                    )
                session.connect()
                val connected = requireNotNull(listener)
                connected.onOpen(socket, upgradeResponse())
                connected.onMessage(socket, """{"kind":"session.ready"}""")
                connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"First sentence. "}""")
                connected.onMessage(socket, """{"kind":"tool.call","id":"call-1","name":"example_tool","args":{}}""")
                session.state.first { it.transcript.size == 2 }
                socket.awaitSent { messages -> messages.any { it.contains("tool.result") } }
                assertEquals(
                    Json.parseToJsonElement("""{"error":"Unavailable"}"""),
                    Json
                        .parseToJsonElement(socket.sent.single { it.contains("tool.result") })
                        .jsonObject["result"],
                )
                connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Second sentence."}""")
                connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                assertEquals(
                    listOf(
                        TranscriptEntry(TranscriptSpeaker.ASSISTANT, "[example_tool] Unavailable", final = true),
                        TranscriptEntry(TranscriptSpeaker.ASSISTANT, "First sentence. Second sentence.", final = true),
                    ),
                    session.state.value.transcript,
                )
                session.close()
            }
        }

    @Test
    fun `tool calls retain conversation identity on recovery and renew it for new conversations`() =
        runTest {
            MockWebServer().use { server ->
                server.start()
                val socket = FakeWebSocket()
                var listener: WebSocketListener? = null
                val session =
                    createSession(
                        speech = FakeSpeech(),
                        languageTag = "fr-CA",
                        setupSource = DeviceVoiceSetupSource.SelectedService { toolSetup(server) },
                        factory = { _, captured ->
                            listener = captured
                            socket
                        },
                    )
                try {
                    val ids = mutableListOf<String>()
                    for ((preserve, inheritedID) in listOf(
                        false to null,
                        true to null,
                        false to "handoff-id",
                        false to null,
                    )) {
                        server.enqueue(toolFailureResponse())
                        session.connect(preserveTranscript = preserve, conversationID = inheritedID)
                        val connected = requireNotNull(listener)
                        connected.onOpen(socket, upgradeResponse())
                        connected.onMessage(socket, """{"kind":"session.ready"}""")
                        connected.onMessage(
                            socket,
                            """{"kind":"tool.call","id":"call","name":"example_tool","args":{}}""",
                        )
                        val request =
                            withContext(Dispatchers.IO) {
                                requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                            }
                        val meta =
                            Json
                                .parseToJsonElement(request.body.readUtf8())
                                .jsonObject
                                .getValue("params")
                                .jsonObject
                                .getValue("_meta")
                                .jsonObject
                        ids += meta.getValue("openai/session").jsonPrimitive.content
                        assertEquals("fr-CA", meta.getValue("openai/locale").jsonPrimitive.content)
                    }
                    assertTrue(listOf(ids[0], ids[1], ids[3]).all { it.matches(Regex("[0-9a-f-]{36}")) })
                    assertEquals(ids[0], ids[1])
                    assertEquals("handoff-id", ids[2])
                    assertFalse(ids[0] == ids[3])
                } finally {
                    session.close()
                }
            }
        }

    private fun toolSetup(server: MockWebServer): VoiceSetup =
        testSetup().copy(
            mcpClient = McpClient(server.url("/mcp").toString(), "2026-07-28", { null }, glasses = { null }),
        )

    private fun toolFailureResponse(): MockResponse =
        MockResponse().setBody(
            """
            {"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[],
              "isError":true,"structuredContent":{"error":"Unavailable"},
              "_meta":{"example.org/private":{"dependency":"host://one"}}}}
            """.trimIndent(),
        )

    @Test
    fun `a fatal gateway error stays listed through disconnect and a retry, until the retry is ready`() =
        runTest {
            val speech = FakeSpeech()
            var socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val issues = VoiceIssues()
            val session =
                createSession(speech, issues = issues) { _, captured ->
                    listener = captured
                    FakeWebSocket().also { socket = it }
                }
            session.connect()
            val connected = requireNotNull(listener)
            connected.onOpen(socket, upgradeResponse())
            connected.onMessage(socket, """{"kind":"session.ready"}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
            connected.onMessage(socket, """{"kind":"error","message":"llm: out of memory","recoverable":false}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            connected.onClosed(socket, 1000, "")

            assertEquals("llm: out of memory", session.state.value.failure)
            assertFalse(session.state.value.connected)
            assertFalse(speech.listening)
            assertTrue(socket.closed)
            session.disconnect("test")
            assertEquals("llm: out of memory", issues.state.value.message(VoiceIssueKey.CONNECTION))

            session.connect()
            assertEquals(null, session.state.value.failure)
            assertEquals("llm: out of memory", issues.state.value.message(VoiceIssueKey.CONNECTION))
            val retried = requireNotNull(listener)
            retried.onOpen(socket, upgradeResponse())
            retried.onMessage(socket, """{"kind":"session.ready"}""")
            assertTrue(session.state.value.connected)
            assertEquals(emptyList<VoiceIssue>(), issues.state.value.entries)
            session.close()
        }

    @Test
    fun `a recoverable turn failure is listed apart from the transcript and keeps the call until it ends`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val issues = VoiceIssues()
            val session =
                createSession(speech, issues = issues) { _, captured ->
                    listener = captured
                    socket
                }
            session.connect()
            val connected = requireNotNull(listener)
            connected.onOpen(socket, upgradeResponse())
            connected.onMessage(socket, """{"kind":"session.ready"}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
            connected.onMessage(
                socket,
                """{"kind":"error","message":"llm: out of memory","recoverable":true}""",
            )
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")

            assertEquals(null, session.state.value.failure)
            assertTrue(session.state.value.connected)
            assertFalse(socket.closed)
            assertEquals(emptyList<TranscriptEntry>(), session.state.value.transcript)
            assertEquals("llm: out of memory", issues.state.value.message(VoiceIssueKey.GATEWAY))
            session.disconnect("test")
            assertEquals(null, issues.state.value.message(VoiceIssueKey.GATEWAY))
            session.close()
        }

    @Test
    fun `partial recognition replaces draft and final recognition submits one message`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        val partial = requireNotNull(speech.partialCallback)
        val result = requireNotNull(speech.resultCallback)
        val sentBefore = socket.sent.size
        partial("Send a")
        partial("Send the message")
        assertEquals(
            listOf(TranscriptEntry(TranscriptSpeaker.USER, "Send the message", final = false)),
            session.state.value.transcript,
        )
        assertEquals(sentBefore, socket.sent.size)
        result("Send the final message")
        assertEquals(
            listOf(TranscriptEntry(TranscriptSpeaker.USER, "Send the final message", final = true)),
            session.state.value.transcript,
        )
        assertEquals(sentBefore + 1, socket.sent.size)
        result("Duplicate result")
        partial("Late partial")
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        partial("Stale partial from previous utterance")
        result("Stale final from previous utterance")
        assertEquals(
            "Send the final message",
            session.state.value.transcript
                .single()
                .text,
        )
        assertEquals(sentBefore + 1, socket.sent.size)
        session.close()
    }

    @Test
    fun `mute preserves drafts while idle and disconnect discard them and retired callbacks are ignored`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        val retired = requireNotNull(speech.partialCallback)
        retired("Unfinished")
        requireNotNull(speech.idle).invoke()
        assertTrue(
            session.state.value.transcript
                .isEmpty(),
        )
        retired("Late hypothesis")
        assertTrue(
            session.state.value.transcript
                .isEmpty(),
        )
        val beforeMutePartial = requireNotNull(speech.partialCallback)
        val beforeMuteResult = requireNotNull(speech.resultCallback)
        beforeMutePartial("Another draft")
        val draft = session.state.value.transcript
        val sentBeforeMute = socket.sent.size
        session.setMicrophoneMode(MicrophoneMode.MUTED)
        assertEquals(draft, session.state.value.transcript)
        assertFalse(session.state.value.listening)
        assertTrue(session.state.value.muted)
        beforeMutePartial("Late muted hypothesis")
        beforeMuteResult("Late muted result")
        assertEquals(draft, session.state.value.transcript)
        assertEquals(sentBeforeMute, socket.sent.size)
        session.setMicrophoneMode(MicrophoneMode.LISTENING)
        assertEquals(draft, session.state.value.transcript)
        assertTrue(session.state.value.listening)
        beforeMutePartial("Late previous hypothesis")
        beforeMuteResult("Late previous result")
        assertEquals(draft, session.state.value.transcript)
        assertEquals(sentBeforeMute, socket.sent.size)
        requireNotNull(speech.partialCallback)("New draft")
        requireNotNull(speech.partialCallback)("")
        assertTrue(
            session.state.value.transcript
                .isEmpty(),
        )
        val beforeDisconnect = requireNotNull(speech.partialCallback)
        beforeDisconnect("Disconnected draft")
        session.disconnect("test")
        beforeDisconnect("Late disconnected draft")
        assertTrue(
            session.state.value.transcript
                .isEmpty(),
        )
        session.close()
    }

    @Test
    fun `barge in stops queued playback and suppresses stale reply until replacement turn`() {
        val speech = FakeSpeech(completeSpeechImmediately = false)
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"First. Second."}""")
        assertTrue(session.state.value.listening)
        assertTrue(session.state.value.speaking)
        val retiredPlayback = speech.speechCompletions.toList()
        val stopsBefore = speech.stops
        val partial = requireNotNull(speech.partialCallback)
        partial("Wait")
        partial("Wait please")
        assertFalse(session.state.value.speaking)
        assertTrue(session.state.value.listening)
        assertEquals(stopsBefore + 1, speech.stops)
        assertEquals(1, socket.sent.count { it.contains("turn.cancel") })
        connected.onMessage(socket, """{"kind":"tool.call","id":"late","name":"example_tool","args":{}}""")
        assertTrue(
            "Retire a cancelled tool without executing it",
            socket.sent.any {
                it.contains("tool.result") && it.contains("late") && it.contains("Turn was interrupted")
            },
        )
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Discard this."}""")
        requireNotNull(speech.resultCallback)("Wait please")
        // A status already in flight from the cancelled reply cannot reopen playback.
        connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Also discard this."}""")
        connected.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Replacement."}""")
        assertEquals(listOf("First.", "Second.", "Replacement."), speech.spoken)
        retiredPlayback.forEach { it() }
        assertTrue("late playback callbacks cannot finish the replacement", session.state.value.speaking)
        assertEquals(
            listOf(
                TranscriptEntry(TranscriptSpeaker.ASSISTANT, "First. Second.", final = true),
                TranscriptEntry(TranscriptSpeaker.USER, "Wait please", final = true),
                TranscriptEntry(TranscriptSpeaker.ASSISTANT, "Replacement."),
            ),
            session.state.value.transcript,
        )
        session.close()
    }

    @Test
    fun `rapid utterances cancel pending turns and acknowledge only their own cancellations`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        requireNotNull(speech.partialCallback)("A")
        requireNotNull(speech.resultCallback)("A")
        requireNotNull(speech.partialCallback)("B")
        assertEquals("Cancel pending A", 1, socket.sent.count { it.contains("turn.cancel") })
        requireNotNull(speech.resultCallback)("B")
        connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Discard A."}""")
        assertTrue(speech.spoken.isEmpty())
        connected.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
        requireNotNull(speech.partialCallback)("C")
        assertEquals("Cancel replacement B before its first delta", 2, socket.sent.count { it.contains("turn.cancel") })
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Discard B."}""")
        assertTrue(speech.spoken.isEmpty())
        requireNotNull(speech.resultCallback)("C")
        connected.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
        connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Final reply."}""")
        assertEquals(listOf("Final reply."), speech.spoken)
        assertEquals(
            listOf("A", "B", "C", "Final reply."),
            session.state.value.transcript
                .map { it.text },
        )
        session.close()
    }

    @Test
    fun `local barge in drains inference and ignores stale deltas tools and completion`() =
        runTest {
            val speech = FakeSpeech(completeSpeechImmediately = false)
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.NEEDLE_WHISTLE)
            val release = CompletableDeferred<Unit>()
            val turns = mutableListOf<String>()
            var staleToolRequested = false
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    engineFactory = { engineType ->
                        object : OnDeviceVoiceEngine {
                            override val engineType = engineType

                            override suspend fun initialize(context: EngineSessionContext) = Unit

                            override suspend fun processTurn(
                                input: UserTurnInput,
                                onDelta: (String) -> Unit,
                                onUsage: suspend (EngineUsage) -> Unit,
                                onToolCall: suspend (com.fghbuild.voicegateway.sdk.v2.ToolCall) ->
                                kotlinx.serialization.json.JsonElement?,
                            ) {
                                input.context?.let { turns.add("context:$it") }
                                turns.add(input.text)
                                if (input.text == "First") {
                                    onDelta("First reply.")
                                    release.await()
                                    onDelta("Stale reply.")
                                    val cancellation =
                                        onToolCall(
                                            com.fghbuild.voicegateway.sdk.v2.ToolCall(
                                                kind = com.fghbuild.voicegateway.sdk.v2.MessageKind.ToolCall,
                                                id = "stale",
                                                name = HANG_UP_TOOL_NAME,
                                                args = kotlinx.serialization.json.JsonObject(emptyMap()),
                                            ),
                                        )
                                    assertEquals(
                                        "Turn was interrupted",
                                        cancellation
                                            ?.jsonObject
                                            ?.get("error")
                                            ?.jsonPrimitive
                                            ?.content,
                                    )
                                    staleToolRequested = true
                                } else {
                                    onDelta("Replacement.")
                                }
                            }

                            override fun close() = Unit
                        }
                    },
                )
            session.connect()
            requireNotNull(speech.resultCallback)("First")
            requireNotNull(speech.partialCallback)("Second")
            session.announce("Focus while canceling")
            requireNotNull(speech.resultCallback)("Second")
            assertEquals(listOf("First"), turns)
            release.complete(Unit)
            assertEquals(listOf("First", "context:Focus while canceling", "Second"), turns)
            assertTrue(staleToolRequested)
            assertTrue(session.state.value.connected)
            assertTrue(session.state.value.listening)
            assertEquals(listOf("First reply.", "Replacement."), speech.spoken)
            assertTrue(
                session.state.value.transcript
                    .none { it.text.contains("Stale") },
            )
            session.close()
        }

    @Test
    fun `close cancels a local turn still in progress`() =
        runTest {
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.NEEDLE_WHISTLE)
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    engineFactory = { engineType ->
                        object : OnDeviceVoiceEngine {
                            override val engineType = engineType

                            override suspend fun initialize(context: EngineSessionContext) = Unit

                            override suspend fun processTurn(
                                input: UserTurnInput,
                                onDelta: (String) -> Unit,
                                onUsage: suspend (EngineUsage) -> Unit,
                                onToolCall: suspend (com.fghbuild.voicegateway.sdk.v2.ToolCall) ->
                                kotlinx.serialization.json.JsonElement?,
                            ) {
                                started.complete(Unit)
                                try {
                                    awaitCancellation()
                                } finally {
                                    cancelled.complete(Unit)
                                }
                            }

                            override fun close() = Unit
                        }
                    },
                )
            session.connect()
            requireNotNull(speech.resultCallback)("Hello")
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(started.isCompleted)
            session.close()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("the turn outlived its session", cancelled.isCompleted)
        }

    @Test
    fun `canceled local inference releases queued alerts when recognition ends without final speech`() =
        runTest {
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.NEEDLE_WHISTLE)
            val release = CompletableDeferred<Unit>()
            val turns = mutableListOf<String>()
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    engineFactory = { type ->
                        object : OnDeviceVoiceEngine {
                            override val engineType = type

                            override suspend fun initialize(context: EngineSessionContext) = Unit

                            override fun close() = Unit

                            override suspend fun processTurn(
                                input: UserTurnInput,
                                onDelta: (String) -> Unit,
                                onUsage: suspend (EngineUsage) -> Unit,
                                onToolCall: suspend (
                                    com.fghbuild.voicegateway.sdk.v2.ToolCall,
                                ) -> kotlinx.serialization.json.JsonElement?,
                            ) {
                                turns.add(input.text)
                                if (input.text == "First") release.await()
                            }
                        }
                    },
                )
            session.connect()
            requireNotNull(speech.resultCallback)("First")
            requireNotNull(speech.partialCallback)("Unfinished")
            session.announce("Alert after cancellation")
            requireNotNull(speech.idle)()
            assertEquals(listOf("First"), turns)
            release.complete(Unit)
            assertEquals(listOf("First", "Alert after cancellation"), turns)
            session.announce("Next alert")
            assertEquals("Next alert", turns.last())
            session.close()
        }

    @Test
    fun `device session sends the selected speech language`() {
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(FakeSpeech(), languageTag = "fr-CA") { _, captured ->
                listener = captured
                socket
            }
        session.connect()
        requireNotNull(listener).onOpen(socket, upgradeResponse())
        val setup =
            kotlinx.serialization.json.Json.decodeFromString<com.fghbuild.voicegateway.sdk.v2.SessionSetup>(
                socket.sent.single(),
            )
        assertEquals("fr-CA", setup.voice.language)
        session.close()
    }

    @Test
    fun `device session setup carries its conversation identity`() {
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(FakeSpeech()) { _, captured ->
                listener = captured
                socket
            }
        session.connect(conversationID = "conversation-1")
        requireNotNull(listener).onOpen(socket, upgradeResponse())
        val setup =
            kotlinx.serialization.json.Json.decodeFromString<com.fghbuild.voicegateway.sdk.v2.SessionSetup>(
                socket.sent.single(),
            )
        assertEquals("conversation-1", setup.conversationID)
        session.close()
    }

    @Test
    fun `mute stops listening until unmuted`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }

        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        assertTrue(speech.listening)

        session.setMicrophoneMode(MicrophoneMode.MUTED)
        assertTrue(session.state.value.muted)
        assertFalse(speech.listening)

        session.setMicrophoneMode(MicrophoneMode.LISTENING)
        assertFalse(session.state.value.muted)
        assertTrue(speech.listening)
    }

    @Test
    fun `mute once returns to listening after the whole reply and full mute preserves speaker output`() {
        val speech = FakeSpeech(completeSpeechImmediately = false)
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        try {
            session.connect()
            val connected = requireNotNull(listener)
            connected.onOpen(socket, upgradeResponse())
            connected.onMessage(socket, """{"kind":"session.ready"}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            speech.microphoneRms.value = 0.01f
            assertTrue(session.state.value.micLevel > 0.3f)
            session.setMicrophoneMode(MicrophoneMode.MUTE_ONCE)
            assertFalse(speech.listening)
            connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"First fragment."}""")
            assertFalse(speech.listening)
            speech.microphoneRms.value = 0.02f
            assertEquals(0f, session.state.value.micLevel)
            assertTrue(session.state.value.muted)
            speech.speechCompletions.removeAt(0).invoke()
            assertFalse(speech.listening)
            assertEquals(MicrophoneMode.MUTE_ONCE, session.state.value.microphoneMode)
            connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Final fragment."}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertEquals(MicrophoneMode.MUTE_ONCE, session.state.value.microphoneMode)
            speech.speechCompletions.removeAt(0).invoke()
            assertTrue(speech.listening)
            assertEquals(MicrophoneMode.LISTENING, session.state.value.microphoneMode)
            speech.microphoneRms.value = 0.03f
            assertTrue(session.state.value.micLevel > 0.3f)
            session.setMicrophoneMode(MicrophoneMode.MUTE_ONCE)
            connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Interrupted."}""")
            connected.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
            assertTrue(speech.listening)
            assertEquals(MicrophoneMode.LISTENING, session.state.value.microphoneMode)
            session.setMicrophoneMode(MicrophoneMode.MUTED)
            assertFalse(speech.listening)
            connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Still audible."}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertTrue(speech.spoken.contains("Still audible."))
            speech.speechCompletions.last().invoke()
            assertFalse(speech.listening)
            assertEquals(MicrophoneMode.MUTED, session.state.value.microphoneMode)
            session.setMicrophoneMode(MicrophoneMode.LISTENING)
            assertTrue(speech.listening)
        } finally {
            session.close()
        }
    }

    @Test
    fun `mute tool ignores one utterance after acknowledgment playback`() {
        val speech = FakeSpeech(completeSpeechImmediately = false)
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }
        try {
            session.connect()
            val connected = requireNotNull(listener)
            connected.onOpen(socket, upgradeResponse())
            connected.onMessage(socket, """{"kind":"session.ready"}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
            connected.onMessage(socket, """{"kind":"tool.call","id":"mute-1","name":"mute","args":{}}""")
            connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Okay."}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertFalse(speech.listening)
            speech.speechCompletions.single().invoke()
            assertTrue(speech.listening)

            val before = socket.sent.toList()
            val transcript = session.state.value.transcript
            requireNotNull(speech.partialCallback)("Ignore")
            requireNotNull(speech.resultCallback)("Ignore this")
            assertEquals(before, socket.sent)
            assertEquals(transcript, session.state.value.transcript)

            requireNotNull(speech.resultCallback)("Continue")
            val user = Json.decodeFromString<UserMessage>(socket.sent.last())
            assertEquals("Continue", user.text)
        } finally {
            session.close()
        }
    }

    @Test
    fun `restarts listening after an empty recognition result`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }

        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        assertTrue(speech.listening)

        val idle = requireNotNull(speech.idle)
        speech.listening = false
        idle()

        assertTrue("listening restarts after an empty result", speech.listening)
    }

    @Test
    fun `ignores recognition callbacks from a superseded attempt`() {
        val speech = FakeSpeech()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(speech) { _, captured ->
                listener = captured
                socket
            }

        session.connect()
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        connected.onMessage(socket, """{"kind":"session.ready"}""")
        connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        val staleIdle = requireNotNull(speech.idle)

        session.connect()
        val reopened = requireNotNull(listener)
        reopened.onOpen(socket, upgradeResponse())
        reopened.onMessage(socket, """{"kind":"session.ready"}""")
        reopened.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
        val startsBefore = speech.listeningStarts

        staleIdle()

        assertEquals("stale recognition must not restart listening", startsBefore, speech.listeningStarts)
    }

    @Test
    fun `starts and activates the Telecom call and ends it on overlay disconnect`() {
        val calls = FakeVoiceCallController()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(FakeSpeech(), calls) { _, captured ->
                listener = captured
                socket
            }

        session.connect()
        requireNotNull(listener).onOpen(socket, upgradeResponse())
        requireNotNull(listener).onMessage(socket, """{"kind":"session.ready"}""")
        assertEquals(1, calls.started)
        assertEquals("Test Server", calls.serverName)
        assertEquals("test-server", calls.serverID)
        assertEquals(1, calls.activated)

        calls.audio.value =
            CallAudioState(
                devices = listOf(AudioDevice(7, 1, "Earpiece"), AudioDevice(8, 2, "Headphones")),
                selectedDeviceId = 7,
            )
        assertEquals(
            "Earpiece",
            session.state.value.availableDevices
                .first()
                .name,
        )
        session.selectAudioDevice(8)
        assertEquals(8, calls.selectedDevice)
        assertEquals("selection waits for Telecom confirmation", 7, session.state.value.selectedDeviceId)
        calls.audio.value = calls.audio.value.copy(selectedDeviceId = 8)
        assertEquals(8, session.state.value.selectedDeviceId)

        session.disconnect("test")

        assertEquals(1, calls.endedLocal)
    }

    @Test
    fun `reports a rejected Telecom call before opening the session`() {
        val calls = FakeVoiceCallController(startResult = false)
        var listener: WebSocketListener? = null
        val session =
            createSession(FakeSpeech(), calls) { _, captured ->
                listener = captured
                FakeWebSocket()
            }

        session.connect()

        assertTrue(session.state.value.failure != null)
        assertEquals(1, calls.started)
        assertEquals(0, calls.activated)
        assertTrue("WebSocket must not open when Telecom rejects the call", listener == null)
    }

    @Test
    fun `telecom hang-up disconnects once and ignores duplicates`() {
        val calls = FakeVoiceCallController()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(FakeSpeech(), calls) { _, captured ->
                listener = captured
                socket
            }

        session.connect()
        requireNotNull(listener).onOpen(socket, upgradeResponse())
        requireNotNull(listener).onMessage(socket, """{"kind":"session.ready"}""")

        calls.telecomDisconnect()
        assertFalse(session.state.value.connected)
        assertEquals("Telecom hang-up must not re-disconnect", 0, calls.endedLocal)

        calls.telecomDisconnect()
        assertFalse(session.state.value.connected)
        assertEquals(0, calls.endedLocal)
        assertEquals("a hang-up is not a failure", null, session.state.value.failure)
    }

    @Test
    fun `telecom yielding to another call reports why voice ended`() {
        val calls = FakeVoiceCallController()
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(FakeSpeech(), calls) { _, captured ->
                listener = captured
                socket
            }

        session.connect()
        requireNotNull(listener).onOpen(socket, upgradeResponse())
        requireNotNull(listener).onMessage(socket, """{"kind":"session.ready"}""")

        calls.telecomDisconnect(VOICE_CALL_PREEMPTED_ERROR)
        assertFalse(session.state.value.connected)
        assertEquals(VOICE_CALL_PREEMPTED_ERROR, session.state.value.failure)
    }

    @Test
    fun `textSessionWebSocketURL maps gateway schemes and path`() {
        assertEquals(
            "wss://gateway.example.com/api/voicegateway/v2/voice/text",
            textSessionWebSocketURL("https://gateway.example.com", choiceID = null),
        )
        assertEquals(
            "ws://127.0.0.1:3479/api/voicegateway/v2/voice/text",
            textSessionWebSocketURL("http://127.0.0.1:3479/", choiceID = null),
        )
    }

    @Test
    fun `text handshake pins selected choice and preserves authentication headers`() {
        var request: Request? = null
        val session =
            createSession(
                FakeSpeech(),
                setupSource =
                    DeviceVoiceSetupSource.SelectedService {
                        testSetup().let {
                            it.copy(
                                voice =
                                    GatewayVoiceSelection(
                                        it.gatewayEndpointURL,
                                        "local",
                                        "",
                                        SpeechStageLocation.DEVICE,
                                        SpeechStageLocation.DEVICE,
                                        recognitionModelID = null,
                                        synthesisModelID = null,
                                    ),
                                gatewayHeaders = mapOf("Authorization" to "Bearer scoped"),
                            )
                        }
                    },
            ) { captured, _ ->
                request = captured
                FakeWebSocket()
            }
        session.connect()
        val handshake = requireNotNull(request)
        assertEquals("local", handshake.url.queryParameter("choiceID"))
        assertEquals("Bearer scoped", handshake.header("Authorization"))
        session.close()
    }

    @Test
    fun `sentence segmenter preserves split decimals and bounds unpunctuated speech`() {
        val segmenter = SentenceSegmenter()
        assertTrue(segmenter.push("Value 1.").isEmpty())
        assertTrue(segmenter.push("25").isEmpty())
        assertEquals(listOf("Value 1.25!"), segmenter.push("!"))
        val fragments = segmenter.push("word ".repeat(1000))
        assertTrue(fragments.isNotEmpty())
        assertTrue(fragments.all { it.length <= 240 })
        assertEquals("word".repeat(1000), (fragments + segmenter.flush()).joinToString("").replace(" ", ""))
    }

    @Test
    fun `sentence segmenter splits on sentence boundaries`() {
        val segmenter = SentenceSegmenter()
        assertEquals(listOf("One."), segmenter.push("One. Two"))
        assertEquals(listOf("Two!"), segmenter.push("!"))
        assertTrue(segmenter.push(" tail").isEmpty())
        assertEquals("tail", segmenter.flush())
    }

    @Test
    fun `on-device voice session connects and runs turn with Whistle Needle without network websocket`() =
        runTest {
            val speech = FakeSpeech()
            var webSocketOpened = false
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.NEEDLE_WHISTLE)

            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    factory = { _, _ ->
                        webSocketOpened = true
                        FakeWebSocket()
                    },
                )

            session.connect()
            assertTrue("session connects", session.state.value.connected)
            assertFalse("must not open network websocket in local engine mode", webSocketOpened)
            assertTrue("action engine connects without fabricated English speech", speech.spoken.isEmpty())
            assertTrue("starts listening after greeting", speech.listening)

            val onResult = requireNotNull(speech.resultCallback)
            onResult("Hello")
            assertTrue(speech.spoken.any { it.contains("Heard: \"Hello\"") })
            assertTrue("resumes listening after turn", speech.listening)

            session.disconnect("test")
            assertFalse(session.state.value.connected)
            session.close()
        }

    @Test
    fun `missing local LLM model waits for installation without starting speech`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)

            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
                    RuntimeEnvironment.getApplication(),
                    localModelInstallation(ModelDownloadState.Missing(0)),
                    dispatcher,
                )
            owner.select(
                LocalModelSelection("en-US", { localSetup(conversation) }, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    ioDispatcher = dispatcher,
                    localModelOwner = owner,
                    setupSource = DeviceVoiceSetupSource.Shared(conversation),
                )
            session.connect()
            testScheduler.runCurrent()
            assertFalse(session.state.value.connected)
            assertEquals(LocalModelState.AwaitingDownload, owner.state.value)
            assertTrue(
                session.state.value.failure
                    .orEmpty()
                    .contains("in Settings"),
            )
            assertTrue(speech.spoken.isEmpty())
            assertFalse(speech.listening)

            session.disconnect("test")
            session.close()
            owner.close()
            testScheduler.runCurrent()
        }

    @Test
    fun `prepared local sessions reuse startup and retain usage after failed turns`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)

            var failTurn = false
            var allocations = 0
            var discoveries = 0
            val calls = FakeVoiceCallController()
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
                    RuntimeEnvironment.getApplication(),
                    localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                    dispatcher,
                ) {
                    LocalLlmEngine(RuntimeEnvironment.getApplication(), { _, _ ->
                        allocations++
                        object : EdgeLlmRunner {
                            override val isModelLoaded = true
                            override val backendName = "test"

                            override fun getUsage() = EngineUsage(12, 3, 15, 8192)

                            override suspend fun generateStream(message: Message) =
                                kotlinx.coroutines.flow.flowOf(
                                    Message.model(if (failTurn) "<!tool_call>invalid" else "Hello"),
                                )

                            override fun replaceConversation(config: ConversationConfig) = Unit

                            override fun close() = Unit
                        }
                    }, dispatcher)
                }
            owner.select(
                LocalModelSelection("en-US", {
                    discoveries++
                    localSetup(conversation)
                }, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )

            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    ioDispatcher = dispatcher,
                    calls = calls,
                    localModelOwner = owner,
                    setupSource = DeviceVoiceSetupSource.Shared(conversation),
                    engineFactory = { error("Connect must reuse startup allocation") },
                )

            testScheduler.runCurrent()
            assertTrue(speech.spoken.isEmpty())
            assertFalse(speech.listening)
            assertEquals(0, calls.started)
            session.connect()
            testScheduler.runCurrent()
            assertTrue(session.state.value.connected)
            assertEquals(1, allocations)
            assertEquals(1, discoveries)
            assertEquals(1, calls.started)
            assertNull(session.state.value.connectStatus)
            requireNotNull(speech.resultCallback)("Hi")
            testScheduler.runCurrent()
            assertTrue(speech.spoken.contains("Hello"))
            val usage = requireNotNull(session.state.value.usage)
            assertEquals(12L, usage.totals.inputTokens)
            assertEquals(3L, usage.totals.outputTokens)
            assertEquals(15L, usage.latest.contextTokens)
            val reply =
                session.state.value.transcript
                    .last()
            assertEquals(usage.totals, reply.responseUsage)
            assertEquals(usage.latest.responseID, reply.responseID)
            session.announce("Build needs attention")
            testScheduler.runCurrent()
            val alertUsage = requireNotNull(session.state.value.usage)
            assertEquals(24L, alertUsage.totals.inputTokens)
            assertEquals(6L, alertUsage.totals.outputTokens)
            assertTrue(alertUsage.latest.responseID != usage.latest.responseID)
            val alertReply =
                session.state.value.transcript
                    .last()
            assertEquals(alertUsage.latest.responseID, alertReply.responseID)
            assertEquals(12L, alertReply.responseUsage?.inputTokens)
            assertFalse(
                session.state.value.transcript
                    .any { it.text == "Build needs attention" },
            )
            failTurn = true
            requireNotNull(speech.resultCallback)("Fail this turn")
            testScheduler.runCurrent()
            assertEquals("llm: Local model repeated a malformed tool-call prefix", session.state.value.failure)
            assertEquals(
                48L,
                session.state.value.usage
                    ?.totals
                    ?.inputTokens,
            )
            assertEquals(
                12L,
                session.state.value.usage
                    ?.totals
                    ?.outputTokens,
            )
            session.disconnect("test")
            assertEquals(
                48L,
                session.state.value.usage
                    ?.totals
                    ?.inputTokens,
            )
            session.close()
            owner.close()
            testScheduler.runCurrent()
        }

    @Test
    fun `disconnect during preparation preserves native owner and later connect reuses its result`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val finishSetup = CompletableDeferred<Unit>()
            val calls = FakeVoiceCallController()
            val application = RuntimeEnvironment.getApplication()
            var allocations = 0
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
                    RuntimeEnvironment.getApplication(),
                    localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                    dispatcher,
                ) {
                    LocalLlmEngine(RuntimeEnvironment.getApplication(), { _, _ ->
                        allocations++
                        object : EdgeLlmRunner {
                            override val isModelLoaded = true
                            override val backendName = "test"

                            override fun getUsage(): EngineUsage? = null

                            override suspend fun generateStream(message: Message) =
                                kotlinx.coroutines.flow.flowOf(Message.model("Hello"))

                            override fun replaceConversation(config: ConversationConfig) = Unit

                            override fun close() = Unit
                        }
                    }, dispatcher)
                }
            owner.select(
                LocalModelSelection("en-US", {
                    finishSetup.await()
                    localSetup(conversation)
                }, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )
            val session =
                createSession(
                    speech = speech,
                    calls = calls,
                    settingsRepo = repo,
                    ioDispatcher = dispatcher,
                    localModelOwner = owner,
                    setupSource = DeviceVoiceSetupSource.Shared(conversation),
                )
            session.connect()
            testScheduler.runCurrent()
            assertNull(
                "Preparation cannot start a microphone foreground service",
                shadowOf(application).nextStartedService,
            )
            assertEquals(0, calls.started)
            assertEquals(0, calls.activated)
            assertTrue(speech.spoken.isEmpty())
            assertFalse(speech.listening)
            session.disconnect("test")
            finishSetup.complete(Unit)
            testScheduler.runCurrent()
            assertFalse(session.state.value.connected)
            assertTrue(speech.spoken.isEmpty())
            assertEquals(1, allocations)
            assertNull(shadowOf(application).nextStartedService)
            session.connect()
            testScheduler.runCurrent()
            assertTrue(session.state.value.connected)
            assertEquals(1, allocations)
            assertEquals(1, calls.started)
            assertEquals(VoiceService::class.java.name, shadowOf(application).nextStartedService.component?.className)
            session.close()
            owner.close()
            testScheduler.runCurrent()
        }

    @Test
    fun `disconnect during local turn drains native work before reconnect and drops stale speech`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val finishTurn = CompletableDeferred<Unit>()
            var allocations = 0
            val events = mutableListOf<String>()
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
                    RuntimeEnvironment.getApplication(),
                    localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                    dispatcher,
                ) {
                    LocalLlmEngine(RuntimeEnvironment.getApplication(), { _, _ ->
                        val id = ++allocations
                        events.add("allocate $id")
                        object : EdgeLlmRunner {
                            override val isModelLoaded = true
                            override val backendName = "test"

                            override fun getUsage(): EngineUsage? = null

                            override suspend fun generateStream(message: Message) =
                                kotlinx.coroutines.flow.flow {
                                    finishTurn.await()
                                    events.add("native done")
                                    emit(Message.model("Stale answer"))
                                    emit(
                                        Message.model(
                                            toolCalls =
                                                listOf(
                                                    com.google.ai.edge.litertlm
                                                        .ToolCall("stale", emptyMap()),
                                                ),
                                        ),
                                    )
                                }

                            override fun replaceConversation(config: ConversationConfig) {
                                events.add("reset $id")
                            }

                            override fun close() {
                                events.add("close $id")
                            }
                        }
                    }, dispatcher)
                }
            owner.select(
                LocalModelSelection("en-US", { localSetup(conversation) }, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    ioDispatcher = dispatcher,
                    localModelOwner = owner,
                    setupSource = DeviceVoiceSetupSource.Shared(conversation),
                )
            session.connect()
            testScheduler.runCurrent()
            requireNotNull(speech.resultCallback)("Hi")
            testScheduler.runCurrent()
            session.disconnect("test")
            session.connect()
            testScheduler.runCurrent()
            assertFalse(session.state.value.connected)
            assertEquals(listOf("allocate 1"), events)
            finishTurn.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(listOf("allocate 1", "native done", "reset 1"), events)
            assertEquals(1, allocations)
            assertTrue(session.state.value.connected)
            assertFalse(speech.spoken.contains("Stale answer"))
            session.close()
            owner.close()
            testScheduler.runCurrent()
        }

    @Test
    fun `selection before disconnect invalidates native turn before async disposal`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val finishTurn = CompletableDeferred<Unit>()
            var generations = 0
            var closes = 0
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
                    RuntimeEnvironment.getApplication(),
                    localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                    dispatcher,
                ) {
                    LocalLlmEngine(RuntimeEnvironment.getApplication(), { _, _ ->
                        object : EdgeLlmRunner {
                            override val isModelLoaded = true
                            override val backendName = "test"

                            override fun getUsage(): EngineUsage? = null

                            override suspend fun generateStream(message: Message) =
                                kotlinx.coroutines.flow.flow {
                                    generations++
                                    finishTurn.await()
                                    emit(
                                        Message.model(
                                            toolCalls =
                                                listOf(
                                                    com.google.ai.edge.litertlm
                                                        .ToolCall("stale", emptyMap()),
                                                ),
                                        ),
                                    )
                                }

                            override fun replaceConversation(config: ConversationConfig) = Unit

                            override fun close() {
                                closes++
                            }
                        }
                    }, dispatcher)
                }
            owner.select(
                LocalModelSelection("en-US", {
                    testSetup()
                        .copy(
                            tools =
                                listOf(
                                    com.fghbuild.mcp.sdk.v1
                                        .ToolDescriptor(
                                            name = "stale",
                                            inputSchema =
                                                kotlinx.serialization.json.Json
                                                    .parseToJsonElement("{}"),
                                        ),
                                ),
                        ).let { localSetup(conversation, it) }
                }, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    ioDispatcher = dispatcher,
                    localModelOwner = owner,
                    setupSource = DeviceVoiceSetupSource.Shared(conversation),
                )
            session.connect()
            testScheduler.runCurrent()
            requireNotNull(speech.resultCallback)("Run")
            testScheduler.runCurrent()
            // Complete native work before the queued selection-disposal worker starts.
            finishTurn.complete(Unit)
            owner.select(null)
            session.disconnect("test")
            testScheduler.runCurrent()
            assertFalse(session.state.value.connected)
            assertEquals(1, generations)
            assertEquals(1, closes)
            session.close()
            owner.close()
            testScheduler.runCurrent()
        }

    @Test
    fun `native hang up releases retained model without another inference round`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            var generations = 0
            var resets = 0
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
                    RuntimeEnvironment.getApplication(),
                    localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                    dispatcher,
                ) {
                    LocalLlmEngine(RuntimeEnvironment.getApplication(), { _, _ ->
                        object : EdgeLlmRunner {
                            override val isModelLoaded = true
                            override val backendName = "test"

                            override fun getUsage(): EngineUsage? = null

                            override suspend fun generateStream(message: Message) =
                                kotlinx.coroutines.flow.flow {
                                    generations++
                                    emit(
                                        Message.model(
                                            toolCalls =
                                                listOf(
                                                    com.google.ai.edge.litertlm
                                                        .ToolCall(HANG_UP_TOOL_NAME, emptyMap()),
                                                    com.google.ai.edge.litertlm
                                                        .ToolCall(HANG_UP_TOOL_NAME, emptyMap()),
                                                ),
                                        ),
                                    )
                                }

                            override fun replaceConversation(config: ConversationConfig) {
                                resets++
                            }

                            override fun close() = Unit
                        }
                    }, dispatcher)
                }
            owner.select(
                LocalModelSelection("en-US", {
                    testSetup()
                        .copy(
                            tools =
                                listOf(
                                    com.fghbuild.mcp.sdk.v1
                                        .ToolDescriptor(
                                            name = HANG_UP_TOOL_NAME,
                                            inputSchema =
                                                kotlinx.serialization.json.Json
                                                    .parseToJsonElement("{}"),
                                        ),
                                ),
                        ).let { localSetup(conversation, it) }
                }, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    ioDispatcher = dispatcher,
                    localModelOwner = owner,
                    setupSource = DeviceVoiceSetupSource.Shared(conversation),
                )
            session.connect()
            testScheduler.runCurrent()
            requireNotNull(speech.resultCallback)("Hang up")
            testScheduler.runCurrent()
            assertFalse(session.state.value.connected)
            assertEquals(1, generations)
            assertEquals(1, resets)
            session.close()
            owner.close()
            testScheduler.runCurrent()
        }

    @Test
    fun `local engine dispatches native hang up and server switch commands`() =
        runTest {
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.NEEDLE_WHISTLE)
            val serverId = repo.addService("Home", "https://home.example")
            repo.settings.first { it.activeServiceId == serverId }

            var turnProcessed = false
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    engineFactory = { engineType ->
                        object : OnDeviceVoiceEngine {
                            override val engineType = engineType

                            override suspend fun initialize(context: EngineSessionContext) = Unit

                            override suspend fun processTurn(
                                input: UserTurnInput,
                                onDelta: (String) -> Unit,
                                onUsage: suspend (EngineUsage) -> Unit,
                                onToolCall: suspend (
                                    com.fghbuild.voicegateway.sdk.v2.ToolCall,
                                ) -> kotlinx.serialization.json.JsonElement?,
                            ) {
                                val switched =
                                    onToolCall(
                                        com.fghbuild.voicegateway.sdk.v2.ToolCall(
                                            kind = com.fghbuild.voicegateway.sdk.v2.MessageKind.ToolCall,
                                            id = "switch-local",
                                            name = SWITCH_SERVER_TOOL_NAME,
                                            args = Json.parseToJsonElement("""{"server_id":"$serverId"}"""),
                                        ),
                                    )
                                assertTrue(switched.toString().contains(serverId))
                                turnProcessed = true
                                onToolCall(
                                    com.fghbuild.voicegateway.sdk.v2.ToolCall(
                                        kind = com.fghbuild.voicegateway.sdk.v2.MessageKind.ToolCall,
                                        id = "test-call-1",
                                        name = HANG_UP_TOOL_NAME,
                                        args = kotlinx.serialization.json.JsonObject(emptyMap()),
                                    ),
                                )
                                throw AssertionError("Hang-up must cancel remaining tool work")
                            }

                            override fun close() = Unit
                        }
                    },
                )

            session.connect()
            val onResult = requireNotNull(speech.resultCallback)
            onResult("hang up the call")
            assertTrue("engine processed turn", turnProcessed)
            assertFalse("hang up tool disconnected session", session.state.value.connected)
            session.close()
        }

    @Test
    fun `conversation change during voice reports why voice ended`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
                    RuntimeEnvironment.getApplication(),
                    localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                    dispatcher,
                ) {
                    LocalLlmEngine(RuntimeEnvironment.getApplication(), { _, _ ->
                        object : EdgeLlmRunner {
                            override val isModelLoaded = true
                            override val backendName = "test"

                            override fun getUsage() = EngineUsage(0, 0, 0, 8192)

                            override suspend fun generateStream(message: Message) =
                                kotlinx.coroutines.flow.flowOf(Message.model("Hello"))

                            override fun replaceConversation(config: ConversationConfig) = Unit

                            override fun close() = Unit
                        }
                    }, dispatcher)
                }
            owner.select(
                LocalModelSelection("en-US", { localSetup(conversation) }, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )
            val session =
                createSession(
                    speech = FakeSpeech(),
                    settingsRepo = repo,
                    ioDispatcher = dispatcher,
                    localModelOwner = owner,
                    setupSource = DeviceVoiceSetupSource.Shared(conversation),
                )
            try {
                session.connect()
                testScheduler.runCurrent()
                assertTrue(session.state.value.connected)
                conversation.finish()
                session.announce("Build is waiting")
                assertEquals(VOICE_CONVERSATION_ENDED_ERROR, session.state.value.failure)
            } finally {
                session.close()
                owner.close()
                testScheduler.runCurrent()
            }
        }

    @Test
    fun `keyword startup adopts saved caller identity`() =
        runTest {
            for (offline in listOf(false, true)) {
                val repo = SettingsRepository(MemoryPreferences())
                selectEngine(repo, VoiceLanguageModel.NEEDLE_WHISTLE)
                val savedID = repo.addService("Saved caller", "https://saved.example")
                repo.settings.first { it.activeServiceId == savedID }
                val calls = FakeVoiceCallController()
                var initialized = false
                val session =
                    createSession(
                        speech = FakeSpeech(),
                        settingsRepo = repo,
                        calls = calls,
                        setupSource =
                            DeviceVoiceSetupSource.SelectedService {
                                if (offline) throw VoiceSetupException("Offline")
                                testSetup().copy(serverName = "Saved caller", serverID = savedID)
                            },
                        engineFactory = { selected ->
                            object : OnDeviceVoiceEngine {
                                override val engineType = selected

                                override suspend fun initialize(context: EngineSessionContext) {
                                    assertEquals(VoiceLanguageModel.NEEDLE_WHISTLE, selected)
                                    assertEquals(savedID, calls.serverID)
                                    assertEquals("Saved caller", calls.serverName)
                                    initialized = true
                                }

                                override suspend fun processTurn(
                                    input: UserTurnInput,
                                    onDelta: (String) -> Unit,
                                    onUsage: suspend (EngineUsage) -> Unit,
                                    onToolCall: suspend (
                                        com.fghbuild.voicegateway.sdk.v2.ToolCall,
                                    ) -> kotlinx.serialization.json.JsonElement?,
                                ) = Unit

                                override fun close() = Unit
                            }
                        },
                    )
                try {
                    session.connect()
                    assertTrue(initialized)
                    assertTrue(session.state.value.toString(), session.state.value.connected)
                    assertNull(session.state.value.failure)
                    assertEquals(1, calls.activated)
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun `setup source that no longer matches the language model asks to reconnect`() =
        runTest {
            for (engine in listOf(VoiceLanguageModel.NEEDLE_WHISTLE, VoiceLanguageModel.LOCAL_LLM)) {
                val repo = SettingsRepository(MemoryPreferences())
                selectEngine(repo, engine)
                // LocalModelOwner may have begun the shared conversation before this session connects.
                val conversation = localConversation(repo).takeIf { engine == VoiceLanguageModel.NEEDLE_WHISTLE }
                conversation?.begin(false)
                val calls = FakeVoiceCallController()
                val session =
                    createSession(
                        speech = FakeSpeech(),
                        settingsRepo = repo,
                        calls = calls,
                        setupSource =
                            conversation?.let { DeviceVoiceSetupSource.Shared(it) }
                                ?: DeviceVoiceSetupSource.SelectedService {
                                    error(
                                        "Mismatched setup must not prepare",
                                    )
                                },
                        engineFactory = { error("Mismatched setup must not start an engine") },
                    )
                try {
                    session.connect()
                    assertEquals(VOICE_SETTINGS_CHANGED, session.state.value.failure)
                    if (conversation != null) assertTrue(conversation.isCurrent())
                    assertEquals(0, calls.started)
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun `closing a session that never connected leaves the shared conversation current`() =
        runTest {
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            // LocalModelOwner begins the conversation when it prepares the selected local model.
            val conversation = localConversation(repo).also { it.begin(false) }
            val session =
                createSession(
                    FakeSpeech(),
                    settingsRepo = repo,
                    setupSource = DeviceVoiceSetupSource.Shared(conversation),
                )
            session.close()
            assertTrue(conversation.isCurrent())
            conversation.finish()
        }

    @Test
    @Config(shadows = [VoiceChimeTest.StaticAudioTracks::class])
    fun `offline fallback runs on-device engine when remote gateway setup fails`() =
        runTest {
            VoiceChimeTest.StaticAudioTracks.played.clear()
            val speech = FakeSpeech()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.NEEDLE_WHISTLE)

            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    setupSource =
                        DeviceVoiceSetupSource.SelectedService {
                            throw VoiceSetupException("Gateway unreachable / offline")
                        },
                )

            session.connect()
            assertTrue("connects using standalone offline setup", session.state.value.connected)
            assertNull("no error reported", session.state.value.failure)
            assertTrue(speech.spoken.isEmpty())
            assertNotNull(
                "plays the connection chime",
                VoiceChimeTest.StaticAudioTracks.played.poll(5, TimeUnit.SECONDS),
            )

            session.disconnect("test")
            session.close()
        }

    private suspend fun selectEngine(
        repository: SettingsRepository,
        engine: VoiceLanguageModel,
    ) {
        repository.updateSavedVoiceSetup(null) {
            it.copy(
                preference =
                    it.preference.copy(
                        mode = VoiceSetupMode.SEPARATE_STAGES,
                        recognition = SpeechStageLocation.DEVICE,
                        speech = SpeechOutput.DEVICE,
                        languageModel = engine,
                    ),
            )
        }
        // Saving preferences does not wait for the repository's IO collector to publish them.
        repository.settings.first { it.voiceSetup.effectiveLanguageModel == engine }
    }

    private suspend fun localSetup(
        conversation: VoiceConversation,
        setup: VoiceSetup = testSetup(),
    ) = conversation.prepareLocal().copy(setup = setup)

    private fun localConversation(settingsRepo: SettingsRepository) =
        VoiceConversation(
            settingsRepo,
            com.fghbuild.gomode.service
                .ServiceSettingsClient(),
            com.fghbuild.gomode.service
                .ServiceCatalog(kotlinx.coroutines.CoroutineScope(Dispatchers.Main), glassesExtensions = { null }),
        ) { emptyMap() }

    private fun createSession(
        speech: DeviceSpeech,
        calls: VoiceCallController = NoopVoiceCallController(),
        languageTag: String = "en-US",
        settingsRepo: SettingsRepository = SettingsRepository(MemoryPreferences()),
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        engineFactory: (VoiceLanguageModel) -> OnDeviceVoiceEngine = {
            createOnDeviceEngine(RuntimeEnvironment.getApplication(), it, ioDispatcher)
        },
        setupSource: DeviceVoiceSetupSource = defaultSetupSource(settingsRepo),
        localModelOwner: LocalModelOwner = (RuntimeEnvironment.getApplication() as GoModeApplication).localModelOwner,
        thinkingEarcon: ThinkingEarcon = RecordingThinkingEarcon(),
        startupTiming: () -> VoiceStartupTiming? = { null },
        frontendTools: FrontendVoiceTools = FrontendVoiceTools(),
        issues: VoiceIssues = VoiceIssues(),
        factory: (Request, WebSocketListener) -> WebSocket = { _, _ -> FakeWebSocket() },
    ): DeviceVoiceSession =
        DeviceVoiceSession(
            appContext = RuntimeEnvironment.getApplication(),
            settingsRepository = settingsRepo,
            setupSource = setupSource,
            speech = speech,
            frontendTools = frontendTools,
            languageTag = languageTag,
            issues = issues,
            localModelOwner = localModelOwner,
            thinkingEarcon = thinkingEarcon,
            startupTiming = startupTiming,
            callController = calls,
            webSocketFactory = factory,
            ioDispatcher = ioDispatcher,
            engineFactory = engineFactory,
        )

    // Local-model sessions need the shared conversation that owners pass them; others prepare a fixed setup.
    private fun defaultSetupSource(settingsRepo: SettingsRepository): DeviceVoiceSetupSource =
        if (settingsRepo.settings.value.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.LOCAL_LLM) {
            DeviceVoiceSetupSource.Shared(localConversation(settingsRepo).also { it.begin(false) })
        } else {
            DeviceVoiceSetupSource.SelectedService { testSetup() }
        }

    private class RecordingThinkingEarcon : ThinkingEarcon {
        var playing = false

        override fun setThinking(active: Boolean) {
            playing = active
        }
    }

    @Test
    fun `slow local turns play thinking music while listening through reconnect and close`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val speech = FakeSpeech()
            val earcon = RecordingThinkingEarcon()
            var finish = CompletableDeferred<Unit>()
            val repo = SettingsRepository(MemoryPreferences())
            selectEngine(repo, VoiceLanguageModel.NEEDLE_WHISTLE)
            val session =
                createSession(
                    speech,
                    settingsRepo = repo,
                    thinkingEarcon = earcon,
                    engineFactory = { type ->
                        object : OnDeviceVoiceEngine {
                            override val engineType = type

                            override suspend fun initialize(context: EngineSessionContext) = Unit

                            override fun close() = Unit

                            override suspend fun processTurn(
                                input: UserTurnInput,
                                onDelta: (String) -> Unit,
                                onUsage: suspend (EngineUsage) -> Unit,
                                onToolCall: suspend (com.fghbuild.voicegateway.sdk.v2.ToolCall) ->
                                kotlinx.serialization.json.JsonElement?,
                            ) {
                                finish.await()
                            }
                        }
                    },
                )
            session.connect()
            requireNotNull(speech.resultCallback)("Take your time")
            assertFalse("quick turns should stay silent", earcon.playing)
            advanceTimeBy(199)
            runCurrent()
            assertFalse("thinking audio waits for the grace period", earcon.playing)
            advanceTimeBy(1)
            runCurrent()
            assertTrue("thinking music plays while the microphone listens", earcon.playing)
            assertTrue(speech.listening)
            requireNotNull(speech.partialCallback)("Wait")
            assertFalse("barge-in silences thinking music", earcon.playing)
            assertTrue(speech.listening)
            finish.complete(Unit)
            assertFalse(earcon.playing)
            assertTrue(speech.listening)
            finish = CompletableDeferred()
            requireNotNull(speech.resultCallback)("Another slow turn")
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue("thinking music plays while the microphone listens", earcon.playing)
            session.connect()
            assertFalse("reconnecting ends the old thinking cue", earcon.playing)
            finish.complete(Unit)
            finish = CompletableDeferred()
            requireNotNull(speech.resultCallback)("One last turn")
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue("thinking music plays while the microphone listens", earcon.playing)
            session.close()
            assertFalse(earcon.playing)
            finish.complete(Unit)
            assertFalse("late completion must not restart audio", earcon.playing)
        }

    @Test
    fun `gateway thinking music survives listening restarts and stops for speech mute and teardown`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val speech = FakeSpeech(completeSpeechImmediately = false)
            val earcon = RecordingThinkingEarcon()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech, thinkingEarcon = earcon) { _, captured ->
                    listener = captured
                    socket
                }
            session.connect()
            val connected = requireNotNull(listener)
            connected.onOpen(socket, upgradeResponse())
            connected.onMessage(socket, """{"kind":"session.ready"}""")

            fun thinking() {
                connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
                advanceTimeBy(1_000)
                runCurrent()
                assertTrue("thinking music plays while the microphone listens", earcon.playing)
                assertTrue(speech.listening)
            }
            connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
            advanceTimeBy(199)
            runCurrent()
            assertFalse(earcon.playing)
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            advanceTimeBy(1_000)
            runCurrent()
            assertFalse("ending a quick turn cancels the pending earcon", earcon.playing)
            requireNotNull(speech.resultCallback)("Start")
            thinking()
            val starts = speech.listeningStarts
            requireNotNull(speech.idle).invoke()
            assertEquals(starts + 1, speech.listeningStarts)
            assertTrue(speech.listening)
            assertTrue("recognition restarts must not silence thinking music", earcon.playing)
            connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Hello."}""")
            assertFalse(earcon.playing)
            speech.speechCompletions.removeAt(0).invoke()
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue("thinking music plays while the microphone listens", earcon.playing)
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            assertFalse(earcon.playing)
            assertTrue(speech.listening)
            requireNotNull(speech.resultCallback)("Next")
            thinking()
            session.setMicrophoneMode(MicrophoneMode.MUTED)
            assertFalse(earcon.playing)
            session.setMicrophoneMode(MicrophoneMode.LISTENING)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue("thinking music plays while the microphone listens", earcon.playing)
            connected.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
            assertFalse(earcon.playing)
            requireNotNull(speech.resultCallback)("Again")
            thinking()
            session.setError("Failed")
            assertFalse(earcon.playing)
            session.close()
            assertFalse(earcon.playing)
        }

    @Test
    fun `native tools reject non-object arguments over the device transport`() =
        runTest {
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech()) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                session.connect()
                val connected = requireNotNull(listener)
                connected.onOpen(socket, upgradeResponse())
                connected.onMessage(socket, """{"kind":"session.ready"}""")
                for (payload in listOf("[]", "42", "null")) {
                    connected.onMessage(
                        socket,
                        """{"kind":"tool.call","id":"bad","name":"switch_server","args":$payload}""",
                    )
                    assertTrue(socket.sent.last().contains("JSON object"))
                }
            } finally {
                session.close()
            }
        }

    @Test
    fun `server switch persists focus while the device voice transport continues`() =
        runTest {
            val repo = SettingsRepository(MemoryPreferences())
            val first = repo.addService("First", "https://first.example")
            val second = repo.addService("Second", "https://second.example")
            repo.settings.first { it.activeServiceId == second }
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech(), settingsRepo = repo) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                session.connect()
                val connected = requireNotNull(listener)
                connected.onOpen(socket, upgradeResponse())
                connected.onMessage(socket, """{"kind":"session.ready"}""")
                connected.onMessage(
                    socket,
                    """{"kind":"tool.call","id":"switch","name":"switch_server","args":{"server_id":"$first"}}""",
                )
                repo.settings.first { it.activeServiceId == first }
                assertFalse(socket.closed)
                assertTrue(session.state.value.connected)
                connected.onMessage(
                    socket,
                    """{"kind":"tool.call","id":"stale","name":"switch_server","args":{"server_id":"$second"}}""",
                )
                repo.settings.first { it.activeServiceId == second }
                assertEquals(second, repo.settings.value.activeServiceId)
            } finally {
                session.close()
            }
        }

    private fun testSetup(): VoiceSetup =
        VoiceSetup(
            serverName = "Test Server",
            serverID = "test-server",
            gatewayEndpointURL = "https://gateway.example.com",
            service = null,
            tokenEndpointURL = null,
            gatewayHeaders = emptyMap(),
            mcpClient = McpClient("https://gateway.example.com/mcp", "2024-11-05", { null }, glasses = { null }),
            tools = emptyList(),
            systemInstruction = "be terse",
            serviceContextText = "",
        )

    private fun upgradeResponse(): Response =
        Response
            .Builder()
            .request(Request.Builder().url("https://gateway.example.com").build())
            .protocol(Protocol.HTTP_1_1)
            .code(101)
            .message("Switching Protocols")
            .build()

    internal class FakeSpeech(
        private val completeSpeechImmediately: Boolean = true,
    ) : DeviceSpeech {
        override val microphoneRms = kotlinx.coroutines.flow.MutableStateFlow(0f)
        override val languageState =
            kotlinx.coroutines.flow.MutableStateFlow<SpeechLanguageState>(
                SpeechLanguageState.Ready,
            )

        override suspend fun checkLanguage() = languageState.value

        override suspend fun downloadLanguage() {
            languageState.value = SpeechLanguageState.Ready
        }

        val spoken = mutableListOf<String>()
        val speechCompletions = mutableListOf<() -> Unit>()
        var listening = false
        var stops = 0
        var listeningStarts = 0
        var idle: (() -> Unit)? = null
        var resultCallback: ((String) -> Unit)? = null
        var partialCallback: ((String) -> Unit)? = null
        var errorCallback: ((String) -> Unit)? = null

        override fun isAvailable(): Boolean = true

        override fun startListening(
            onResult: (String) -> Unit,
            onPartial: (String) -> Unit,
            onIdle: () -> Unit,
            onError: (String) -> Unit,
        ) {
            listeningStarts++
            listening = true
            resultCallback = onResult
            partialCallback = onPartial
            errorCallback = onError
            idle = onIdle
        }

        override fun stopListening() {
            listening = false
            idle = null
            resultCallback = null
            partialCallback = null
            errorCallback = null
        }

        override fun speak(
            text: String,
            onDone: () -> Unit,
            onError: (String) -> Unit,
        ) {
            spoken.add(text)
            if (completeSpeechImmediately) onDone() else speechCompletions.add(onDone)
        }

        override fun stopSpeaking() {
            stops++
        }

        override fun close() = Unit
    }

    internal class FakeWebSocket : WebSocket {
        var accepted = true
        var sendFailure: RuntimeException? = null
        var sendAttempts = 0
        private val sentMessages = MutableStateFlow<List<String>>(emptyList())
        val sent: List<String> get() = sentMessages.value

        suspend fun awaitSent(predicate: (List<String>) -> Boolean) {
            sentMessages.first(predicate)
        }

        var closed = false
        private val request = Request.Builder().url("https://gateway.example.com").build()

        override fun request(): Request = request

        override fun queueSize(): Long = 0

        override fun send(text: String): Boolean {
            sendAttempts++
            sendFailure?.let { throw it }
            if (!accepted) return false
            sentMessages.update { it + text }
            return true
        }

        override fun send(bytes: ByteString): Boolean = true

        override fun close(
            code: Int,
            reason: String?,
        ): Boolean {
            closed = true
            return true
        }

        override fun cancel() {
            closed = true
        }
    }

    private class FakeVoiceCallController(
        private val supported: Boolean = true,
        private val startResult: Boolean = true,
    ) : VoiceCallController {
        val audio = MutableStateFlow(CallAudioState())
        override val audioState = audio
        var selectedDevice: Int? = null

        override fun selectAudioDevice(deviceId: Int) {
            selectedDevice = deviceId
        }

        var serverName: String? = null
        var serverID: String? = null
        var started = 0
        var activated = 0
        var endedLocal = 0
        private var disconnectHandler: ((String?) -> Unit)? = null
        private var telecomEnded = false

        override fun isSupported(): Boolean = supported

        override suspend fun start(
            serverName: String,
            serverID: String?,
            onTelecomDisconnect: (error: String?) -> Unit,
        ): Boolean {
            this.serverName = serverName
            this.serverID = serverID
            started++
            telecomEnded = false
            disconnectHandler = { error ->
                telecomEnded = true
                onTelecomDisconnect(error)
            }
            return supported && startResult
        }

        override fun activate() {
            activated++
        }

        override fun endLocal() {
            if (telecomEnded) return
            endedLocal++
        }

        fun telecomDisconnect(error: String? = null) {
            disconnectHandler?.invoke(error)
        }
    }
}
