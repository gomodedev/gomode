// Unit tests for the on-device text voice session state machine and helpers.
package com.fghbuild.gomode.voice

import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.speech.SpeechRecognizer
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.LocalLlmModel
import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.english
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.ServerFailure
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.text
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.service.VoiceTokenClient
import com.fghbuild.gomode.service.credentialedHTTPClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.testing.upgradeResponse
import com.fghbuild.gomode.ui.observeVoiceStartup
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.completeFrontendPreparation
import com.fghbuild.gomode.ui.web.prepareSignedInPage
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import com.fghbuild.voicegateway.sdk.v3.UserMessage
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Message
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Duration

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
                    connectGateway(session)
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
            val repo = settingsRepository()
            val gateway =
                gateway(repo) { attempt ->
                    if (attempt == 0) {
                        200 to """{"kind":"test","instanceID":"one","baseURL":"https://service.example","token":"t"}"""
                    } else {
                        401 to ""
                    }
                }
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val calls = FakeVoiceCallController()
            val session =
                createSession(
                    FakeSpeech(),
                    calls = calls,
                    settingsRepo = repo,
                    conversation = gateway.conversation,
                ) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                connectGateway(session)
                requireNotNull(listener).onOpen(socket, upgradeResponse())
                requireNotNull(listener).onMessage(socket, """{"kind":"session.ready"}""")
                runCurrent()
                requireNotNull(listener).onFailure(socket, IOException("old route"), null)
                runCurrent()
                advanceTimeBy(1_000)
                // The recovery's token request answers 401, which the classifier reads with its status.
                runCurrent()
                assertEquals(
                    voiceConnectionFailed(ErrorDescription(ErrorCause.UNAUTHORIZED, server = ServerFailure(401))),
                    session.state.value.failure,
                )
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals(2, gateway.http.requests.count { it.url.encodedPath == "/token" })
                assertEquals(1, calls.endedLocal)
            } finally {
                session.close()
            }
        }

    @Test
    fun aNetworkThatArrivesAfterAnUnknownStartKeepsTheConnectedSession() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val sockets = mutableListOf<FakeWebSocket>()
            val listeners = mutableListOf<WebSocketListener>()
            val repo = settingsRepository()
            val gateway = gateway(repo)
            val context = RuntimeEnvironment.getApplication()
            val connectivity = shadowOf(context.getSystemService(ConnectivityManager::class.java))
            // Android reports no default network while it reassigns the app's requests for a new call.
            connectivity.setActiveNetworkInfo(null)
            val session =
                createSession(FakeSpeech(), settingsRepo = repo, conversation = gateway.conversation) { _, listener ->
                    listeners += listener
                    FakeWebSocket().also { sockets += it }
                }
            try {
                connectGateway(session)
                listeners.single().onOpen(sockets.single(), upgradeResponse())
                listeners.single().onMessage(sockets.single(), """{"kind":"session.ready"}""")
                runCurrent()
                assertTrue(session.state.value.connected)
                connectivity.networkCallbacks.single().onBlockedStatusChanged(ShadowNetwork.newInstance(42), false)
                runCurrent()
                advanceTimeBy(10_000)
                runCurrent()
                assertEquals(1, sockets.size)
                assertFalse(sockets.single().closed)
                assertTrue(session.state.value.connected)
            } finally {
                session.close()
            }
        }

    // Android 17 re-files the app's network requests when the call registers, then reports the same network again.
    @Test
    fun theCallRegistrationsNetworkGapKeepsTheConnectingSession() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val sockets = mutableListOf<FakeWebSocket>()
            val manager = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
            val connectivity = shadowOf(manager)
            val wifi = requireNotNull(manager.activeNetwork)
            val session =
                createSession(
                    FakeSpeech(),
                    calls = FakeVoiceCallController(onStart = { connectivity.setActiveNetworkInfo(null) }),
                ) { _, _ -> FakeWebSocket().also { sockets += it } }
            try {
                connectGateway(session)
                connectivity.networkCallbacks.single().onBlockedStatusChanged(wifi, false)
                runCurrent()
                advanceTimeBy(10_000)
                runCurrent()
                assertEquals(1, sockets.size)
                assertFalse(sockets.single().closed)
            } finally {
                session.close()
            }
        }

    @Test
    fun aTransientTokenAnswerDuringRecoveryReconnects() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val repo = settingsRepository()
            val gateway =
                gateway(repo) { attempt ->
                    if (attempt == 1) {
                        503 to ""
                    } else {
                        200 to """{"kind":"test","instanceID":"one","baseURL":"https://service.example","token":"t"}"""
                    }
                }
            val sockets = mutableListOf<FakeWebSocket>()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech(), settingsRepo = repo, conversation = gateway.conversation) { _, captured ->
                    listener = captured
                    FakeWebSocket().also { sockets += it }
                }
            try {
                connectGateway(session)
                requireNotNull(listener).onOpen(sockets.last(), upgradeResponse())
                requireNotNull(listener).onMessage(sockets.last(), """{"kind":"session.ready"}""")
                runCurrent()
                requireNotNull(listener).onFailure(sockets.last(), IOException("old route"), null)
                runCurrent()
                // The first recovery's token request answers 503; the next one opens a transport.
                repeat(60) {
                    if (sockets.size < 2) {
                        advanceTimeBy(1_000)
                        runCurrent()
                    }
                }
                assertNull(session.state.value.failure)
                assertEquals(3, gateway.http.requests.count { it.url.encodedPath == "/token" })
                assertEquals(2, sockets.size)
            } finally {
                session.close()
            }
        }

    @Test
    fun gatewayWaitsOfflineAndRestoresTheSameConversationOnANewRoute() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val sockets = mutableListOf<FakeWebSocket>()
            val listeners = mutableListOf<WebSocketListener>()
            val repo = settingsRepository()
            val gateway = gateway(repo)
            val session =
                createSession(FakeSpeech(), settingsRepo = repo, conversation = gateway.conversation) { _, listener ->
                    listeners += listener
                    FakeWebSocket().also { sockets += it }
                }
            try {
                connectGateway(session)
                listeners.single().onOpen(sockets.single(), upgradeResponse())
                listeners.single().onMessage(sockets.single(), """{"kind":"session.ready"}""")
                runCurrent()
                assertTrue(session.state.value.connected)
                val conversation =
                    ConversationVoiceSession::class.java.getDeclaredField("conversationID").run {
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
                assertEquals(
                    VoiceConnectStatus(userText(R.string.voice_status_waiting_for_network)),
                    session.state.value.connectStatus,
                )
                gateway.page.updateLoad(WebShellLoadState.Loading)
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
                    ConversationVoiceSession::class.java.getDeclaredField("conversationID").run {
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
    fun gatewayResponseCountsMatchIdentityAcrossStreamingAndFinalization() =
        runTest {
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech()) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                connectGateway(session)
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
    fun usageSurvivesFailureAndDisconnectButResetsForANewConversation() =
        runTest {
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech()) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                connectGateway(session)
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
                session.setError(userText(R.string.voice_connection_failed))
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
        cleanup.asReversed().forEach { it() }
        cleanup.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun `failed barge in cancellation leaves the terminal state intact`() =
        runTest {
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
                        connectGateway(session)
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
                        assertEquals(com.fghbuild.voicegateway.sdk.v3.TurnState.Idle, session.state.value.turnState)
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
                    connectGateway(session)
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
    fun `startup progress stays disconnected until ready and ignores late status`() =
        runTest {
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech()) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                connectGateway(session)
                val backend = requireNotNull(listener)
                backend.onOpen(socket, upgradeResponse())
                backend.onMessage(socket, """{"kind":"session.status","message":"Server is starting voice models…"}""")
                assertEquals(
                    VoiceConnectStatus(
                        userText(R.string.voice_status_waiting_for_server),
                        "Server is starting voice models…",
                    ),
                    session.state.value.connectStatus,
                )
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
    fun `speech omits formatting but transcript retains raw streamed text`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                connectGateway(session)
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
                            com.fghbuild.voicegateway.sdk.v3.AssistantTextDelta(
                                kind = com.fghbuild.voicegateway.sdk.v3.MessageKind.AssistantTextDelta,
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
                backend.onMessage(socket, """{"kind":"interrupted"}""")
                delta("**Fresh**")
                backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                assertEquals("Fresh", speech.spoken.last())
                delta("```kotlin")
                session.disconnect("test")
                connectGateway(session)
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
            val settings = settingsRepository(store)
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
                connectGateway(session)
                val active = settings.settings.value.activeServiceId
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
                assertEquals(active, settings.settings.value.activeServiceId)
                assertFalse(socket.sent.any { it.contains("pending") })
            } finally {
                store.beforeWrite = {}
                session.close()
            }
        }

    @Test
    fun `tool cancel stops the named call and sends no result for it`() =
        runTest {
            val store = MemoryPreferences()
            val settings = settingsRepository(store)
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
                connectGateway(session)
                val active = settings.settings.value.activeServiceId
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
                assertEquals("switch_server", session.state.value.activeTool)
                backend.onMessage(socket, """{"kind":"tool.cancel","id":"other"}""")
                assertFalse(canceled)
                backend.onMessage(socket, """{"kind":"tool.cancel","id":"pending"}""")
                assertTrue(canceled)
                assertNull(session.state.value.activeTool)
                assertTrue(session.state.value.connected)
                assertEquals(active, settings.settings.value.activeServiceId)
                assertFalse(socket.sent.any { it.contains("pending") })
            } finally {
                store.beforeWrite = {}
                session.close()
            }
        }

    @Test
    fun `device microphone levels follow live input and reset on mute error and disconnect`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                connectGateway(session)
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
                session.setError(userText(R.string.voice_connection_failed))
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
    fun `runtime language recovery removes the fault and preserves unrelated errors`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                connectGateway(session)
                val backend = requireNotNull(listener)
                backend.onOpen(socket, upgradeResponse())
                backend.onMessage(socket, """{"kind":"session.ready"}""")
                backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                assertTrue(speech.listening)
                speech.languageState.value = SpeechLanguageState.Missing
                requireNotNull(speech.errorCallback).invoke(userText(R.string.voice_speech_language_missing, "en-US"))
                assertFalse(session.state.value.connected)
                assertNull(session.state.value.failure)
                session.downloadSpeechLanguage()
                assertEquals(SpeechLanguageState.Ready, speech.languageState.value)
                assertNull(session.state.value.failure)
                assertFalse(session.state.value.connected)
                session.setError(userText(R.string.voice_connection_failed))
                session.downloadSpeechLanguage()
                assertEquals(userText(R.string.voice_connection_failed), session.state.value.failure)
            } finally {
                session.close()
            }
        }

    @Test
    fun `websocket timeouts retain typed causes without parsing provider text`() =
        runTest {
            val failures =
                listOf(
                    SocketTimeoutException("Private network detail") to "TIMED_OUT",
                    gatewayNetworkError(SocketTimeoutException("Private nested detail")) to "TIMED_OUT",
                    IOException("Private failure mentioning timeout") to "FAILED",
                )
            for ((failure, expected) in failures) {
                ShadowLog.clear()
                val timing = VoiceStartupTiming(VoiceStartupSource.MANUAL)
                val socket = FakeWebSocket()
                var listener: WebSocketListener? = null
                val session =
                    createSession(FakeSpeech(), startupTiming = { timing }) { _, callbacks ->
                        listener = callbacks
                        socket
                    }
                try {
                    connectGateway(session)
                    requireNotNull(listener).onFailure(socket, failure, null)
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

    @Test
    fun `unavailable speech language reports failed startup without changing idle recovery state`() =
        runTest {
            for (language in listOf(
                SpeechLanguageState.Missing,
                SpeechLanguageState.Pending,
                SpeechLanguageState.Unsupported,
                SpeechLanguageState.Failed(userText(R.string.voiceui_speech_language_check_timed_out)),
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
    fun `missing speech language blocks transport and download does not start voice`() =
        runTest {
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
                connectGateway(session)
                assertTrue(opened)
            } finally {
                session.close()
            }
        }

    @Test
    fun `Android speech end sends recognized text to the remote LLM without a final callback`() =
        runTest {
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
                val opened = transports
                session.connect()
                shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())).triggerSupportResult(
                    android.speech.RecognitionSupport
                        .Builder()
                        .addInstalledOnDeviceLanguage("en-US")
                        .build(),
                )
                // The support result reaches the session through the main executor.
                shadowOf(Looper.getMainLooper()).idle()
                awaitTransport(opened)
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
            run {
                val http =
                    TestHttp(testScheduler) { request ->
                        200 to
                            if (request.url.encodedPath == "/.well-known/gomode.json") {
                                """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,"toolGroups":[],
                        "voiceGateway":{"url":"/","required":false,"authRequired":false}}}"""
                            } else {
                                """{"choices":[{"id":"text","label":"Text","transports":["text"]}],""" +
                                    """"defaults":[{"transport":"text","id":"text"}]}"""
                            }
                    }
                val repository = settingsRepository()
                val second = repository.addService("Tools only", "https://second.invalid")
                val first = repository.addService("Sponsor", "https://sponsor.test/")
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
                val catalog =
                    ServiceCatalog(backgroundScope, uses = MutableStateFlow(1), glassesExtensions = { null })
                val owner =
                    VoiceConversation(
                        repository,
                        ServiceSettingsClient(http.client(credentialedHTTPClient)),
                        catalog,
                        PhoneNotifications(),
                        gatewayHTTPClient = http.client(voiceGatewayHTTPClient),
                    ) { entries }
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
                        owner,
                        languageTag = "en-US",
                        issues = VoiceIssues(),
                        speech = speech,
                        chimePlayer = VoiceChimeTest.RecordingVoiceChimePlayer(),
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
                    runCurrent()
                    val backend = listener.getCompleted()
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
                    backend.onMessage(socket, """{"kind":"interrupted"}""")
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
                        backend.onMessage(socket, """{"kind":"interrupted"}""")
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
                    assertEquals(com.fghbuild.voicegateway.sdk.v3.TurnState.Thinking, session.state.value.turnState)
                    backend.onMessage(socket, """{"kind":"interrupted"}""")
                    assertEquals(com.fghbuild.voicegateway.sdk.v3.TurnState.Thinking, session.state.value.turnState)
                    assertEquals(usersBefore, socket.sent.count { it.contains("user.message") })
                    finishSwitch.complete(Unit)
                    socket.awaitSent { frames ->
                        frames.last().contains("user.message") && frames.last().contains("Continue after the switch")
                    }
                    assertTrue(socket.sent[socket.sent.lastIndex - 2].contains("tool.result"))
                    assertTrue(socket.sent[socket.sent.lastIndex - 1].contains("context.update"))
                    assertTrue(socket.sent.last().contains("user.message"))
                    assertEquals(com.fghbuild.voicegateway.sdk.v3.TurnState.Thinking, session.state.value.turnState)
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
    fun `listens throughout assistant generation and playback`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }

            connectGateway(session)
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
    fun `speech fragments do not split a gateway reply and muted replies finalize on idle`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session)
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
    fun `speech off shows gateway replies without speaking but with the connection chimes`() =
        runTest {
            val chimes = VoiceChimeTest.RecordingVoiceChimePlayer()
            val repository = settingsRepository()
            val gateway = gateway(repository)
            repository.updateSavedVoiceSetup(null) { it.copy(preference = it.preference.withSpeechOff()) }
            repository.settings.first { it.voiceSetup.speechOff }
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(
                    speech,
                    settingsRepo = repository,
                    conversation = gateway.conversation,
                    chimes = chimes,
                ) { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session)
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
            assertEquals(
                listOf(
                    VoiceChimeNote.CONNECTING,
                    VoiceChimeNote.CONNECTED,
                    VoiceChimeNote.DISCONNECTING,
                    VoiceChimeNote.DISCONNECTED,
                ),
                chimes.events,
            )
        }

    // A stream such as the glasses' microphone has no echo cancellation, so the conversation plays no speech.
    @Test
    fun `a conversation that starts hearing a stream shows gateway replies without speaking`() =
        runTest {
            val input = (RuntimeEnvironment.getApplication() as GoModeApplication).voiceAudioInput
            input.offer(
                object : VoiceAudioSource.Stream {
                    override fun open(
                        sink: PcmSink,
                        onEnd: () -> Unit,
                    ) = AutoCloseable {}
                },
            )
            try {
                val repository = settingsRepository()
                val gateway = gateway(repository)
                val speech = FakeSpeech()
                val socket = FakeWebSocket()
                var listener: WebSocketListener? = null
                val session =
                    createSession(
                        speech,
                        settingsRepo = repository,
                        conversation = gateway.conversation,
                    ) { _, captured ->
                        listener = captured
                        socket
                    }
                connectGateway(session)
                val connected = requireNotNull(listener)
                connected.onOpen(socket, upgradeResponse())
                connected.onMessage(socket, """{"kind":"session.ready"}""")
                connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Silent reply."}""")
                connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                assertEquals(
                    "Silent reply.",
                    session.state.value.transcript
                        .single()
                        .text,
                )
                assertTrue(speech.spoken.isEmpty())
                session.close()
            } finally {
                input.offer(null)
            }
        }

    // Picking the glasses mid-call silences the reply that plays; picking the phone again lets the next one speak.
    @Test
    fun `hearing a stream mid-call stops the speech, and the phone path speaks again`() =
        runTest {
            val input = (RuntimeEnvironment.getApplication() as GoModeApplication).voiceAudioInput
            val stream =
                object : VoiceAudioSource.Stream {
                    override fun open(
                        sink: PcmSink,
                        onEnd: () -> Unit,
                    ) = AutoCloseable {}
                }
            try {
                val speech = FakeSpeech(completeSpeechImmediately = false)
                val socket = FakeWebSocket()
                var listener: WebSocketListener? = null
                val session =
                    createSession(speech) { _, captured ->
                        listener = captured
                        socket
                    }
                connectGateway(session)
                val connected = requireNotNull(listener)
                connected.onOpen(socket, upgradeResponse())
                connected.onMessage(socket, """{"kind":"session.ready"}""")
                connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"First line. "}""")
                connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Second line. "}""")
                val spoken = speech.spoken.size
                assertTrue(spoken > 0)
                assertTrue(session.state.value.speaking)
                val stops = speech.stops

                input.offer(stream)
                input.choose(VoiceAudioChoice.STREAM)
                assertFalse(session.state.value.speaking)
                assertEquals(stops + 1, speech.stops)
                connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Third line. Fourth. "}""")
                connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                assertEquals(spoken, speech.spoken.size)
                assertFalse(session.state.value.speaking)

                input.choose(VoiceAudioChoice.PHONE)
                connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Heard again. Yes. "}""")
                assertTrue(speech.spoken.size > spoken)
                session.close()
            } finally {
                input.choose(VoiceAudioChoice.AUTOMATIC)
                input.offer(null)
            }
        }

    // A call that hangs up or fails leaves its pick of the phone microphone behind; the next call hears the stream.
    @Test
    fun `ending or failing the call returns voice to the offered stream`() =
        runTest {
            val input = (RuntimeEnvironment.getApplication() as GoModeApplication).voiceAudioInput
            val stream =
                object : VoiceAudioSource.Stream {
                    override fun open(
                        sink: PcmSink,
                        onEnd: () -> Unit,
                    ) = AutoCloseable {}
                }
            try {
                input.offer(stream)
                val hangsUp = createSession(FakeSpeech())
                input.choose(VoiceAudioChoice.PHONE)
                assertEquals(VoiceAudioSource.PhoneMicrophone, input.source.value)
                hangsUp.disconnect("test")
                assertEquals(stream, input.source.value)
                hangsUp.close()
                // Without on-device recognition, connecting fails.
                val fails = createSession(FakeSpeech(available = false))
                input.choose(VoiceAudioChoice.PHONE)
                fails.connect()
                runCurrent()
                assertNotNull(fails.state.value.failure)
                assertEquals(stream, input.source.value)
                fails.close()
            } finally {
                input.choose(VoiceAudioChoice.AUTOMATIC)
                input.offer(null)
            }
        }

    // Each case starts voice with [bluetooth] and worn glasses as given, then runs its steps; the failure that
    // ended voice is expected, or null while voice goes on.
    @Test
    fun `voice ends when it loses its last hands-free device`() =
        runTest {
            val input = (RuntimeEnvironment.getApplication() as GoModeApplication).voiceAudioInput
            val stream =
                object : VoiceAudioSource.Stream {
                    override fun open(
                        sink: PcmSink,
                        onEnd: () -> Unit,
                    ) = AutoCloseable {}
                }
            val headsetOff = { input.bluetoothConnected(false) }
            val glassesOff = { input.offer(null) }
            val pickPhone = { input.choose(VoiceAudioChoice.PHONE) }

            suspend fun failureAfter(
                bluetooth: Boolean,
                glasses: Boolean,
                vararg steps: () -> Unit,
            ): UserText? {
                input.bluetoothConnected(bluetooth)
                input.offer(stream.takeIf { glasses })
                val calls = FakeVoiceCallController()
                val (session, ready) = readyGatewaySession(calls, VoiceChimeTest.RecordingVoiceChimePlayer())
                ready()
                runCurrent()
                steps.forEach {
                    it()
                    runCurrent()
                }
                val state = session.state.value
                assertEquals(state.failure == null, state.connected)
                assertEquals(if (state.failure == null) 0 else 1, calls.endedLocal)
                session.close()
                return state.failure
            }
            try {
                assertEquals(VOICE_BLUETOOTH_LOST_ERROR, failureAfter(true, false, headsetOff))
                assertEquals(VOICE_GLASSES_LOST_ERROR, failureAfter(false, true, glassesOff))
                assertNull(failureAfter(true, true, headsetOff))
                assertNull(failureAfter(true, true, glassesOff))
                assertEquals(VOICE_GLASSES_LOST_ERROR, failureAfter(true, true, headsetOff, glassesOff))
                assertEquals(VOICE_BLUETOOTH_LOST_ERROR, failureAfter(true, true, glassesOff, headsetOff))
                assertNull(failureAfter(true, true, pickPhone, headsetOff, glassesOff))
            } finally {
                input.choose(VoiceAudioChoice.AUTOMATIC)
                glassesOff()
                headsetOff()
            }
        }

    // Telecom switches the audio route as the call becomes active, which swallowed a chime played before.
    @Test
    fun `the connection chime waits until Telecom has the call active`() =
        runTest {
            val chimes = VoiceChimeTest.RecordingVoiceChimePlayer()
            val calls = FakeVoiceCallController(answerActivation = false)
            val (session, ready) = readyGatewaySession(calls, chimes)
            ready()
            assertEquals(1, calls.activated)
            assertEquals(listOf(VoiceChimeNote.CONNECTING), chimes.events)
            calls.answerActivation()
            assertEquals(listOf(VoiceChimeNote.CONNECTING, VoiceChimeNote.CONNECTED), chimes.events)
            session.close()
        }

    // A hang-up while starting still marks its command and completion, and a late activation adds nothing.
    @Test
    fun `voice that ends before Telecom has the call active chimes its end without its readiness`() =
        runTest {
            val chimes = VoiceChimeTest.RecordingVoiceChimePlayer()
            val calls = FakeVoiceCallController(answerActivation = false)
            val (session, ready) = readyGatewaySession(calls, chimes)
            ready()
            session.disconnect("test")
            calls.answerActivation()
            assertEquals(
                listOf(VoiceChimeNote.CONNECTING, VoiceChimeNote.DISCONNECTING, VoiceChimeNote.DISCONNECTED),
                chimes.events,
            )
            session.close()
        }

    // The end's second note marks the call's end, which Telecom completes after the hang-up command.
    @Test
    fun `the end's completion note waits until Telecom has ended the call`() =
        runTest {
            val chimes = VoiceChimeTest.RecordingVoiceChimePlayer()
            val calls = FakeVoiceCallController(answerEnd = false)
            val (session, ready) = readyGatewaySession(calls, chimes)
            ready()
            session.disconnect("test")
            assertEquals(VoiceChimeNote.DISCONNECTING, chimes.events.last())
            calls.answerEnd()
            assertEquals(VoiceChimeNote.DISCONNECTED, chimes.events.last())
            session.close()
            assertEquals(1, chimes.events.count { it == VoiceChimeNote.DISCONNECTED })
        }

    // A failure ends voice like a hang-up does.
    @Test
    fun `a failure chimes the end once Telecom has ended the call`() =
        runTest {
            val chimes = VoiceChimeTest.RecordingVoiceChimePlayer()
            val calls = FakeVoiceCallController()
            val (session, ready) = readyGatewaySession(calls, chimes)
            ready()
            session.setError(userText(R.string.voice_connection_failed))
            assertEquals(
                listOf(
                    VoiceChimeNote.CONNECTING,
                    VoiceChimeNote.CONNECTED,
                    VoiceChimeNote.DISCONNECTING,
                    VoiceChimeNote.DISCONNECTED,
                ),
                chimes.events,
            )
            session.close()
        }

    // A gateway session through [calls], opened, and the action that makes its gateway report it ready.
    private suspend fun TestScope.readyGatewaySession(
        calls: VoiceCallController,
        chimes: VoiceChimePlayer,
    ): Pair<DeviceVoiceSession, () -> Unit> {
        val repository = settingsRepository()
        val gateway = gateway(repository)
        val socket = FakeWebSocket()
        var listener: WebSocketListener? = null
        val session =
            createSession(
                FakeSpeech(),
                calls,
                settingsRepo = repository,
                conversation = gateway.conversation,
                chimes = chimes,
            ) {
                _,
                captured,
                ->
                listener = captured
                socket
            }
        connectGateway(session)
        val connected = requireNotNull(listener)
        connected.onOpen(socket, upgradeResponse())
        return session to { connected.onMessage(socket, """{"kind":"session.ready"}""") }
    }

    @Test
    fun `gateway reply finalizes while playback and listening overlap`() =
        runTest {
            val speech = FakeSpeech(completeSpeechImmediately = false)
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session)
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
    fun `interruption closes the reply without leaking its unfinished speech into the next reply`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session)
            val connected = requireNotNull(listener)
            connected.onOpen(socket, upgradeResponse())
            connected.onMessage(socket, """{"kind":"session.ready"}""")
            connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Interrupted fragment"}""")
            connected.onMessage(socket, """{"kind":"interrupted"}""")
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
    fun `local reply remains one finalized row across speech fragments and tool rounds`() =
        runTest {
            val speech = FakeSpeech()
            val repo = settingsRepository()
            val conversation = localConversation(repo)
            val owner =
                preparedLocalModel(repo, conversation) { request ->
                    if (request.text().isEmpty()) {
                        flowOf(Message.model("Second sentence."))
                    } else {
                        flowOf(Message.model("First sentence. "), callMessage(MUTE_TOOL_NAME))
                    }
                }
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    conversation = conversation,
                    localModelOwner = owner,
                )
            session.connect()
            awaitListening(speech)
            requireNotNull(speech.resultCallback)("Hello")
            val finished =
                session.state.first {
                    it.transcript.lastOrNull()?.final == true &&
                        it.transcript.size == 2
                }
            assertEquals(
                listOf(
                    Triple(TranscriptSpeaker.USER, "Hello", true),
                    Triple(TranscriptSpeaker.ASSISTANT, "First sentence. Second sentence.", true),
                ),
                finished.transcript.map { Triple(it.speaker, it.text, it.final) },
            )
            session.close()
        }

    @Test
    fun `setup retains conversation identity on recovery and renews it for new conversations`() =
        runTest {
            val sockets = mutableListOf<FakeWebSocket>()
            val listeners = mutableListOf<WebSocketListener>()
            val session =
                createSession(speech = FakeSpeech()) { _, captured ->
                    listeners += captured
                    FakeWebSocket().also { sockets += it }
                }
            try {
                val ids = mutableListOf<String>()
                for ((preserve, inheritedID) in listOf(
                    false to null,
                    true to null,
                    false to "handoff-id",
                    false to null,
                )) {
                    connectGateway(session, preserveTranscript = preserve, conversationID = inheritedID)
                    listeners.last().onOpen(sockets.last(), upgradeResponse())
                    val setup =
                        Json.decodeFromString<com.fghbuild.voicegateway.sdk.v3.SessionSetup>(
                            sockets.last().sent.single(),
                        )
                    ids += checkNotNull(setup.conversationID)
                }
                assertTrue(listOf(ids[0], ids[1], ids[3]).all { it.matches(Regex("[0-9a-f-]{36}")) })
                assertEquals(ids[0], ids[1])
                assertEquals("handoff-id", ids[2])
                assertFalse(ids[0] == ids[3])
            } finally {
                session.close()
            }
        }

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
            connectGateway(session)
            val connected = requireNotNull(listener)
            connected.onOpen(socket, upgradeResponse())
            connected.onMessage(socket, """{"kind":"session.ready"}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
            connected.onMessage(socket, """{"kind":"error","message":"llm: out of memory","recoverable":false}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
            // The gateway answers the close the failure sent; neither callback ends the failed session.
            connected.onClosing(socket, 1000, "")
            connected.onClosed(socket, 1000, "")

            assertEquals(gatewayReported("llm: out of memory"), session.state.value.failure)
            assertFalse(session.state.value.connected)
            assertFalse(speech.listening)
            assertTrue(socket.closed)
            session.disconnect("test")
            assertEquals(
                gatewayReported("llm: out of memory"),
                issues.state.value.message(VoiceIssueKey.CONNECTION),
            )

            connectGateway(session)
            assertEquals(null, session.state.value.failure)
            assertEquals(
                gatewayReported("llm: out of memory"),
                issues.state.value.message(VoiceIssueKey.CONNECTION),
            )
            val retried = requireNotNull(listener)
            retried.onOpen(socket, upgradeResponse())
            retried.onMessage(socket, """{"kind":"session.ready"}""")
            assertTrue(session.state.value.connected)
            assertEquals(emptyList<VoiceIssue>(), issues.state.value.entries)
            session.close()
        }

    @Test
    fun `a close the gateway starts reconnects on a restart code and disconnects on a normal one`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            for ((code, reconnects) in listOf(1012 to true, 1000 to false)) {
                val sockets = mutableListOf<FakeWebSocket>()
                var listener: WebSocketListener? = null
                val session =
                    createSession(FakeSpeech()) { _, captured ->
                        listener = captured
                        FakeWebSocket().also { sockets += it }
                    }
                try {
                    connectGateway(session)
                    val socket = sockets.single()
                    val connected = requireNotNull(listener)
                    connected.onOpen(socket, upgradeResponse())
                    connected.onMessage(socket, """{"kind":"session.ready"}""")
                    runCurrent()
                    assertTrue(session.state.value.connected)

                    // OkHttp delivers a close the gateway starts only to onClosing.
                    connected.onClosing(socket, code, "closing")
                    runCurrent()
                    assertEquals("answers the close instead of cancelling", 1000, socket.closeCode)
                    assertFalse(socket.cancelled)
                    assertFalse(session.state.value.connected)
                    assertNull(session.state.value.failure)
                    if (reconnects) {
                        assertEquals(
                            VoiceConnectStatus(userText(R.string.state_reconnecting_progress)),
                            session.state.value.connectStatus,
                        )
                        // The first retry waits one second.
                        advanceTimeBy(1_000)
                        runCurrent()
                        assertEquals(2, sockets.size)
                    } else {
                        assertNull(session.state.value.connectStatus)
                        advanceTimeBy(60_000)
                        runCurrent()
                        assertEquals(1, sockets.size)
                    }
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun `a connection dropped after ready resumes the session and a network change moves it`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val sockets = mutableListOf<FakeWebSocket>()
            val listeners = mutableListOf<WebSocketListener>()
            val session =
                createSession(FakeSpeech()) { _, captured ->
                    listeners += captured
                    FakeWebSocket().also { sockets += it }
                }
            try {
                connectGateway(session)
                listeners[0].onOpen(sockets[0], upgradeResponse())
                listeners[0].onMessage(sockets[0], """{"kind":"session.ready","resumeToken":"t1"}""")
                runCurrent()
                assertTrue(session.state.value.connected)

                listeners[0].onFailure(sockets[0], IOException("reset"), null)
                runCurrent()
                // The conversation stays on its gateway session while the channel resumes it.
                assertTrue(session.state.value.connected)
                assertEquals(
                    VoiceConnectStatus(userText(R.string.state_reconnecting_progress)),
                    session.state.value.connectStatus,
                )
                assertEquals(2, sockets.size)
                listeners[1].onOpen(sockets[1], upgradeResponse())
                runCurrent()
                assertEquals("""{"kind":"session.resume","resumeToken":"t1","received":1}""", sockets[1].sent.single())
                listeners[1].onMessage(sockets[1], """{"kind":"session.resumed","resumeToken":"t2","received":1}""")
                runCurrent()
                assertNull(session.state.value.connectStatus)

                val connectivity =
                    shadowOf(RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java))
                val callback = connectivity.networkCallbacks.single()
                callback.onBlockedStatusChanged(ShadowNetwork.newInstance(7), false)
                runCurrent()
                // A network change resumes on a new connection; the old one closes without ending the session.
                assertEquals(4000, sockets[1].closeCode)
                assertEquals(3, sockets.size)
                assertTrue(session.state.value.connected)
            } finally {
                session.close()
            }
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
            connectGateway(session)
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
            assertEquals(gatewayReported("llm: out of memory"), issues.state.value.message(VoiceIssueKey.GATEWAY))
            session.disconnect("test")
            assertEquals(null, issues.state.value.message(VoiceIssueKey.GATEWAY))
            session.close()
        }

    @Test
    fun `partial recognition replaces draft and final recognition submits one message`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session)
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
    fun `mute preserves drafts while idle and disconnect discard them and retired callbacks are ignored`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session)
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
    fun `barge in stops queued playback and suppresses stale reply until replacement turn`() =
        runTest {
            val speech = FakeSpeech(completeSpeechImmediately = false)
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session)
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
            connected.onMessage(socket, """{"kind":"interrupted"}""")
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
    fun `rapid utterances cancel pending turns and acknowledge only their own cancellations`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session)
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
            connected.onMessage(socket, """{"kind":"interrupted"}""")
            connected.onMessage(socket, """{"kind":"turn.status","state":"thinking"}""")
            requireNotNull(speech.partialCallback)("C")
            assertEquals(
                "Cancel replacement B before its first delta",
                2,
                socket.sent.count { it.contains("turn.cancel") },
            )
            connected.onMessage(socket, """{"kind":"assistant.text.delta","text":"Discard B."}""")
            assertTrue(speech.spoken.isEmpty())
            requireNotNull(speech.resultCallback)("C")
            connected.onMessage(socket, """{"kind":"interrupted"}""")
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
            val repo = settingsRepository()
            val conversation = localConversation(repo)
            val release = CompletableDeferred<Unit>()
            val requests = mutableListOf<String>()
            var drained = false
            val owner =
                preparedLocalModel(repo, conversation) { request ->
                    requests += request.text()
                    if (request.text() == "First") {
                        flow {
                            emit(Message.model("First reply."))
                            release.await()
                            emit(Message.model("Stale reply."))
                            emit(callMessage(HANG_UP_TOOL_NAME))
                            drained = true
                        }
                    } else if (request.text().isEmpty()) {
                        // The interrupted turn's tool round: its call was refused, and the reply is stale.
                        flowOf(Message.model("Stale tail."))
                    } else {
                        flowOf(Message.model("Replacement."))
                    }
                }
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    conversation = conversation,
                    localModelOwner = owner,
                )
            session.connect()
            awaitListening(speech)
            requireNotNull(speech.resultCallback)("First")
            requireNotNull(speech.partialCallback)("Second")
            session.announce("Focus while canceling")
            requireNotNull(speech.resultCallback)("Second")
            assertEquals(listOf("First"), requests)
            release.complete(Unit)
            assertTrue(drained)
            assertEquals(listOf("First", ""), requests.take(2))
            assertEquals(3, requests.size)
            assertTrue(requests.last().contains("Focus while canceling"))
            assertTrue(requests.last().endsWith("Second"))
            assertTrue("the stale hang-up was not dispatched", session.state.value.connected)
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
            val repo = settingsRepository()
            val conversation = localConversation(repo)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val owner =
                preparedLocalModel(repo, conversation) {
                    flow {
                        started.complete(Unit)
                        release.await()
                        emit(Message.model("Late reply."))
                    }
                }
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    conversation = conversation,
                    localModelOwner = owner,
                )
            session.connect()
            awaitListening(speech)
            requireNotNull(speech.resultCallback)("Hello")
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(started.isCompleted)
            session.close()
            release.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("the turn outlived its session", speech.spoken.isEmpty())
            assertTrue(
                session.state.value.transcript
                    .none { it.text.contains("Late") },
            )
        }

    @Test
    fun `canceled local inference releases queued alerts when recognition ends without final speech`() =
        runTest {
            val speech = FakeSpeech()
            val repo = settingsRepository()
            val conversation = localConversation(repo)
            val release = CompletableDeferred<Unit>()
            val requests = mutableListOf<String>()
            val owner =
                preparedLocalModel(repo, conversation) { request ->
                    requests += request.text()
                    flow {
                        if (request.text() == "First") release.await()
                        emit(Message.model("Noted."))
                    }
                }
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    conversation = conversation,
                    localModelOwner = owner,
                )
            session.connect()
            awaitListening(speech)
            requireNotNull(speech.resultCallback)("First")
            requireNotNull(speech.partialCallback)("Unfinished")
            session.announce("Alert after cancellation")
            requireNotNull(speech.idle)()
            assertEquals(listOf("First"), requests)
            release.complete(Unit)
            assertEquals(2, requests.size)
            assertTrue(requests.last().contains("Alert after cancellation"))
            session.announce("Next alert")
            assertTrue(requests.last().contains("Next alert"))
            session.close()
        }

    @Test
    fun `device session sends the selected speech language`() =
        runTest {
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech(), languageTag = "fr-CA") { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session)
            requireNotNull(listener).onOpen(socket, upgradeResponse())
            val setup =
                kotlinx.serialization.json.Json.decodeFromString<com.fghbuild.voicegateway.sdk.v3.SessionSetup>(
                    socket.sent.single(),
                )
            assertEquals("fr-CA", setup.voice.language)
            session.close()
        }

    @Test
    fun `device session setup carries its conversation identity`() =
        runTest {
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech()) { _, captured ->
                    listener = captured
                    socket
                }
            connectGateway(session, conversationID = "conversation-1")
            requireNotNull(listener).onOpen(socket, upgradeResponse())
            val setup =
                kotlinx.serialization.json.Json.decodeFromString<com.fghbuild.voicegateway.sdk.v3.SessionSetup>(
                    socket.sent.single(),
                )
            assertEquals("conversation-1", setup.conversationID)
            session.close()
        }

    @Test
    fun `mute stops listening until unmuted`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }

            connectGateway(session)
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
    fun `mute once returns to listening after the whole reply and full mute preserves speaker output`() =
        runTest {
            val speech = FakeSpeech(completeSpeechImmediately = false)
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                connectGateway(session)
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
                connected.onMessage(socket, """{"kind":"interrupted"}""")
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
    fun `mute tool ignores one utterance after acknowledgment playback`() =
        runTest {
            val speech = FakeSpeech(completeSpeechImmediately = false)
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }
            try {
                connectGateway(session)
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
    fun `restarts listening after an empty recognition result`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }

            connectGateway(session)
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
    fun `ignores recognition callbacks from a superseded attempt`() =
        runTest {
            val speech = FakeSpeech()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(speech) { _, captured ->
                    listener = captured
                    socket
                }

            connectGateway(session)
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
    fun `starts and activates the Telecom call and ends it on overlay disconnect`() =
        runTest {
            val calls = FakeVoiceCallController()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val repo = settingsRepository()
            val gateway = gateway(repo)
            val session =
                createSession(
                    FakeSpeech(),
                    calls,
                    settingsRepo = repo,
                    conversation = gateway.conversation,
                ) { _, captured ->
                    listener = captured
                    socket
                }

            connectGateway(session)
            requireNotNull(listener).onOpen(socket, upgradeResponse())
            requireNotNull(listener).onMessage(socket, """{"kind":"session.ready"}""")
            assertEquals(1, calls.started)
            assertEquals("Test Server", calls.serverName)
            assertEquals(gateway.serviceID, calls.serverID)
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
    fun `reports a rejected Telecom call before opening the session`() =
        runTest {
            val calls = FakeVoiceCallController(startResult = false)
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech(), calls) { _, captured ->
                    listener = captured
                    FakeWebSocket()
                }

            session.connect()
            runCurrent()

            assertTrue(session.state.value.failure != null)
            assertEquals(1, calls.started)
            assertEquals(0, calls.activated)
            assertTrue("WebSocket must not open when Telecom rejects the call", listener == null)
        }

    @Test
    fun `telecom hang-up disconnects once and ignores duplicates`() =
        runTest {
            val calls = FakeVoiceCallController()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech(), calls) { _, captured ->
                    listener = captured
                    socket
                }

            connectGateway(session)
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
    fun `telecom yielding to another call reports why voice ended`() =
        runTest {
            val calls = FakeVoiceCallController()
            val socket = FakeWebSocket()
            var listener: WebSocketListener? = null
            val session =
                createSession(FakeSpeech(), calls) { _, captured ->
                    listener = captured
                    socket
                }

            connectGateway(session)
            requireNotNull(listener).onOpen(socket, upgradeResponse())
            requireNotNull(listener).onMessage(socket, """{"kind":"session.ready"}""")

            calls.telecomDisconnect(VOICE_CALL_PREEMPTED_ERROR)
            assertFalse(session.state.value.connected)
            assertEquals(VOICE_CALL_PREEMPTED_ERROR, session.state.value.failure)
        }

    @Test
    fun `text handshake pins selected choice and preserves authentication headers`() =
        runTest {
            val repo = settingsRepository()
            val gateway = gateway(repo, bearer = "scoped")
            var request: Request? = null
            val session =
                createSession(FakeSpeech(), settingsRepo = repo, conversation = gateway.conversation) { captured, _ ->
                    request = captured
                    FakeWebSocket()
                }
            connectGateway(session)
            val handshake = requireNotNull(request)
            assertEquals("text", handshake.url.queryParameter("choiceID"))
            assertEquals("Bearer scoped", handshake.header("Authorization"))
            session.close()
        }

    @Test
    fun `an external gateway handshake carries the service identity and its token`() =
        runTest {
            val repo = settingsRepository()
            val gateway =
                gateway(repo) {
                    200 to """{"kind":"test","instanceID":"one","baseURL":"https://service.example","token":"t"}"""
                }
            var request: Request? = null
            val session =
                createSession(FakeSpeech(), settingsRepo = repo, conversation = gateway.conversation) { captured, _ ->
                    request = captured
                    FakeWebSocket()
                }
            connectGateway(session)
            val handshake = requireNotNull(request)
            assertEquals("Bearer t", handshake.header("Authorization"))
            assertEquals("test", handshake.header("X-Service-Kind"))
            assertEquals("one", handshake.header("X-Service-Instance"))
            assertEquals("https://service.example", handshake.header("X-Service-Origin"))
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
    fun `missing local LLM model waits for installation without starting speech`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val speech = FakeSpeech()
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)

            val conversation = localConversation(repo)
            val owner =
                uninstalledLocalModels(dispatcher)
            owner.select(
                LocalModelSelection("en-US", { localSetup(conversation) }, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    localModelOwner = owner,
                    conversation = conversation,
                )
            session.connect()
            testScheduler.runCurrent()
            assertFalse(session.state.value.connected)
            assertEquals(LocalModelState.AwaitingDownload, owner.state.value)
            assertTrue(
                session.state.value.failure
                    .english()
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
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)

            var failTurn = false
            var allocations = 0
            var discoveries = 0
            val calls = FakeVoiceCallController()
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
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

            val issues = VoiceIssues()
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    calls = calls,
                    localModelOwner = owner,
                    conversation = conversation,
                    issues = issues,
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
            assertEquals(
                UserText.Failure(
                    R.string.voice_model_failed,
                    ErrorDescription(ErrorCause.REMOTE, "Local model repeated a malformed tool-call prefix"),
                ),
                session.state.value.failure,
            )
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
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val finishSetup = CompletableDeferred<Unit>()
            val calls = FakeVoiceCallController()
            val application = RuntimeEnvironment.getApplication()
            var allocations = 0
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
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
                    localModelOwner = owner,
                    conversation = conversation,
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
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val finishTurn = CompletableDeferred<Unit>()
            var allocations = 0
            val events = mutableListOf<String>()
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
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
                    localModelOwner = owner,
                    conversation = conversation,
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
    fun `sign-in change while the local model loads fails voice before the call starts`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            // The engine loads on its own scheduler, so the load stays in progress until the test runs it.
            val loading = kotlinx.coroutines.test.TestCoroutineScheduler()
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val serviceID = repo.addService("Home", "https://home.example")
            repo.settings.first { it.activeServiceId == serviceID }
            val key = ServiceShellKey(serviceID, repo.settings.value.activeServiceURL)
            val page = readyPage(key)
            val conversation = localConversation(repo, mapOf(key to page))
            val owner =
                LocalModelOwner(
                    localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                    dispatcher,
                ) {
                    LocalLlmEngine(RuntimeEnvironment.getApplication(), { _, _ ->
                        object : EdgeLlmRunner {
                            override val isModelLoaded = true
                            override val backendName = "test"

                            override fun getUsage(): EngineUsage? = null

                            override suspend fun generateStream(message: Message) = flowOf(Message.model("Hello"))

                            override fun replaceConversation(config: ConversationConfig) = Unit

                            override fun close() = Unit
                        }
                    }, StandardTestDispatcher(loading))
                }
            owner.select(
                LocalModelSelection("en-US", conversation::prepareLocal, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )
            val calls = FakeVoiceCallController()
            val session =
                createSession(
                    speech = FakeSpeech(),
                    calls = calls,
                    settingsRepo = repo,
                    localModelOwner = owner,
                    conversation = conversation,
                )
            try {
                session.connect()
                testScheduler.runCurrent()
                assertEquals(LocalModelState.Preparing, owner.state.value)
                // Another account signs in on the page; the prepared conversation admitted the previous one.
                assertTrue(
                    page.bearerStore.receive(
                        Uri.parse(key.url),
                        true,
                        key.url,
                        """{"authChanged":true,"nativeAccess":true}""",
                    ),
                )
                assertFalse("Waiting for the model checks only authority", session.conversationChanged())
                // Both schedulers use virtual time; a bounded number of rounds finishes the load and connect.
                for (round in 1..20) {
                    if (session.state.value.failure != null) break
                    loading.advanceUntilIdle()
                    testScheduler.runCurrent()
                }
                assertEquals(VOICE_CONVERSATION_ENDED_ERROR, session.state.value.failure)
                assertEquals(0, calls.started)
                assertEquals(0, calls.activated)
            } finally {
                session.close()
                owner.close()
                loading.advanceUntilIdle()
                testScheduler.runCurrent()
            }
        }

    @Test
    fun `idle session reports an idle preparation whose conversation changed and leaves it to its owner`() =
        runTest {
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val conversation = localConversation(repo)
            val session = createSession(FakeSpeech(), settingsRepo = repo, conversation = conversation)
            try {
                assertFalse("No preparation began a conversation", session.conversationChanged())
                val prepared = conversation.prepareLocal()
                assertFalse(session.conversationChanged())
                // LocalModelOwner ends its preparation's lifetime when it prepares again.
                prepared.lifetime.finish()
                assertTrue(session.conversationChanged())
                // The idle session neither ends itself nor finishes the preparation's conversation.
                session.announce("Build is waiting")
                session.disconnect("test")
                assertNull(session.state.value.failure)
                assertNotNull(conversation.state.value)
            } finally {
                session.close()
            }
        }

    @Test
    fun `alert during a reconnect while the local model loads reaches the model once it is ready`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            // The engine loads on its own scheduler, so the load stays in progress until the test runs it.
            val loading = kotlinx.coroutines.test.TestCoroutineScheduler()
            val speech = FakeSpeech()
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val requests = mutableListOf<String>()
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
                    localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                    dispatcher,
                ) {
                    LocalLlmEngine(RuntimeEnvironment.getApplication(), { _, _ ->
                        object : EdgeLlmRunner {
                            override val isModelLoaded = true
                            override val backendName = "test"

                            override fun getUsage(): EngineUsage? = null

                            override suspend fun generateStream(message: Message) =
                                flowOf(Message.model("Noted")).also { requests += message.text() }

                            override fun replaceConversation(config: ConversationConfig) = Unit

                            override fun close() = Unit
                        }
                    }, StandardTestDispatcher(loading))
                }
            owner.select(
                LocalModelSelection("en-US", conversation::prepareLocal, { true }, model = LocalLlmModel.GEMMA_4_E2B),
            )
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    localModelOwner = owner,
                    conversation = conversation,
                )
            try {
                session.connect()
                testScheduler.runCurrent()
                assertEquals(LocalModelState.Preparing, owner.state.value)
                // Disconnect ends the conversation the loading preparation began. The reconnect waits for
                // that load, then prepares a new conversation.
                session.disconnect("test")
                session.connect()
                testScheduler.runCurrent()
                session.announce("Build is waiting")
                assertNull(session.state.value.failure)
                // The connected session sends the alert to the model as a turn, on the engine's scheduler.
                while (requests.isEmpty() && session.state.value.failure == null) {
                    loading.advanceUntilIdle()
                    testScheduler.runCurrent()
                }
                assertNull(session.state.value.failure)
                assertTrue(session.state.value.connected)
                assertTrue(requests.single().contains("Build is waiting"))
            } finally {
                session.close()
                owner.close()
                loading.advanceUntilIdle()
                testScheduler.runCurrent()
            }
        }

    @Test
    fun `selection before disconnect invalidates native turn before async disposal`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val speech = FakeSpeech()
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val finishTurn = CompletableDeferred<Unit>()
            var generations = 0
            var closes = 0
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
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
                    localModelOwner = owner,
                    conversation = conversation,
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
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            var generations = 0
            var resets = 0
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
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
                    localModelOwner = owner,
                    conversation = conversation,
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
            val repo = settingsRepository()
            val serverId = repo.addService("Home", "https://home.example")
            val other = repo.addService("Work", "https://work.example")
            repo.settings.first { it.activeServiceId == other }
            val conversation =
                localConversation(
                    repo,
                    repo.settings.value.services.associate { service ->
                        ServiceShellKey(service.id, service.url).let { it to readyPage(it) }
                    },
                )
            val toolResults = mutableListOf<String>()
            val owner =
                preparedLocalModel(repo, conversation) { request ->
                    if (request.text() == "hang up the call") {
                        flowOf(callMessage(SWITCH_SERVER_TOOL_NAME, mapOf("server_id" to serverId)))
                    } else {
                        toolResults += request.toString()
                        flowOf(callMessage(HANG_UP_TOOL_NAME))
                    }
                }
            val session =
                createSession(
                    speech = speech,
                    settingsRepo = repo,
                    conversation = conversation,
                    localModelOwner = owner,
                )
            session.connect()
            awaitListening(speech)
            requireNotNull(speech.resultCallback)("hang up the call")
            assertEquals(serverId, repo.settings.first { it.activeServiceId == serverId }.activeServiceId)
            assertTrue("the switch result reached the model", toolResults.single().contains(serverId))
            assertFalse("hang up tool disconnected session", session.state.value.connected)
            session.close()
        }

    @Test
    fun `conversation change during voice reports why voice ended`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            val conversation = localConversation(repo)
            val owner =
                LocalModelOwner(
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
                    localModelOwner = owner,
                    conversation = conversation,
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
    fun `closing a session that never connected leaves the conversation current`() =
        runTest {
            val repo = settingsRepository()
            selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
            // LocalModelOwner begins the conversation when it prepares the selected local model.
            val conversation = localConversation(repo).also { it.begin(false) }
            val session =
                createSession(
                    FakeSpeech(),
                    settingsRepo = repo,
                    conversation = conversation,
                )
            session.close()
            assertTrue(conversation.isCurrent())
            conversation.finish()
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
        // Saving preferences does not wait for the repository's scope to publish them.
        repository.settings.first { it.voiceSetup.effectiveLanguageModel == engine }
    }

    private suspend fun localSetup(
        conversation: VoiceConversation,
        setup: VoiceSetup = testSetup(),
    ) = conversation.prepareLocal().copy(setup = setup)

    /** Selects and prepares the local model for [conversation]; its runner answers each request through [reply]. */
    private suspend fun preparedLocalModel(
        repo: SettingsRepository,
        conversation: VoiceConversation,
        reply: (Message) -> kotlinx.coroutines.flow.Flow<Message>,
    ): LocalModelOwner {
        selectEngine(repo, VoiceLanguageModel.LOCAL_LLM)
        val app = RuntimeEnvironment.getApplication()
        val owner =
            LocalModelOwner(
                localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                Dispatchers.Unconfined,
            ) {
                LocalLlmEngine(app, { _, _ ->
                    object : EdgeLlmRunner {
                        override val isModelLoaded = true
                        override val backendName = "test"

                        override fun getUsage(): EngineUsage? = null

                        override suspend fun generateStream(message: Message) = reply(message)

                        override fun replaceConversation(config: ConversationConfig) = Unit

                        override fun close() = Unit
                    }
                }, Dispatchers.Unconfined)
            }
        cleanup += owner::close
        owner.select(
            LocalModelSelection("en-US", conversation::prepareLocal, { true }, model = LocalLlmModel.GEMMA_4_E2B),
        )
        return owner
    }

    private fun Message.text(): String =
        contents.contents
            .filterIsInstance<com.google.ai.edge.litertlm.Content.Text>()
            .joinToString("") { it.text }

    private fun callMessage(
        name: String,
        args: Map<String, Any?> = emptyMap(),
    ) = Message.model(
        toolCalls =
            listOf(
                com.google.ai.edge.litertlm
                    .ToolCall(name, args),
            ),
    )

    private fun localConversation(
        settingsRepo: SettingsRepository,
        entries: Map<ServiceShellKey, ServiceShellSession> = emptyMap(),
    ) = VoiceConversation(
        settingsRepo,
        ServiceSettingsClient(),
        ServiceCatalog(
            kotlinx.coroutines.CoroutineScope(
                Dispatchers.Main,
            ),
            uses = MutableStateFlow(1),
            glassesExtensions = {
                null
            },
        ),
        PhoneNotifications(),
    ) { entries }

    // Settings publish in the test's background scope, in the test's time; they have once this returns.
    private fun TestScope.settingsRepository(store: DataStore<Preferences> = MemoryPreferences()) =
        SettingsRepository(store, backgroundScope).also { runCurrent() }

    // Without [conversation], the session joins its [defaultConversation].
    private suspend fun TestScope.createSession(
        speech: DeviceSpeech,
        calls: VoiceCallController = NoopVoiceCallController(),
        languageTag: String = "en-US",
        settingsRepo: SettingsRepository = settingsRepository(),
        conversation: VoiceConversation? = null,
        localModelOwner: LocalModelOwner = (RuntimeEnvironment.getApplication() as GoModeApplication).localModelOwner,
        thinkingEarcon: ThinkingEarcon = RecordingThinkingEarcon(),
        chimes: VoiceChimePlayer = VoiceChimeTest.RecordingVoiceChimePlayer(),
        startupTiming: () -> VoiceStartupTiming? = { null },
        issues: VoiceIssues = VoiceIssues(),
        factory: (Request, WebSocketListener) -> WebSocket = { _, _ -> FakeWebSocket() },
    ): DeviceVoiceSession =
        DeviceVoiceSession(
            appContext = RuntimeEnvironment.getApplication(),
            settingsRepository = settingsRepo,
            conversation = conversation ?: defaultConversation(settingsRepo),
            speech = speech,
            languageTag = languageTag,
            issues = issues,
            localModelOwner = localModelOwner,
            thinkingEarcon = thinkingEarcon,
            chimePlayer = chimes,
            startupTiming = startupTiming,
            callController = calls,
            webSocketFactory = { request, listener ->
                factory(request, listener).also { transports++ }
            },
        )

    // Local-model sessions join a begun local conversation; others run against a gateway fixture.
    private suspend fun TestScope.defaultConversation(settingsRepo: SettingsRepository): VoiceConversation =
        if (settingsRepo.settings.value.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.LOCAL_LLM) {
            localConversation(settingsRepo).also { it.begin(false) }
        } else {
            gateway(settingsRepo).conversation
        }

    private val cleanup = mutableListOf<() -> Unit>()

    /**
     * A service whose gateway offers one text choice, selected with device recognition and speech, and
     * whose page is ready and signed in, with [bearer] when given. [gateway] saves the service as
     * [serviceID] at [url]; [http] answers its requests.
     */
    private inner class Gateway(
        val http: TestHttp,
        val url: String,
        val serviceID: String,
        repository: SettingsRepository,
        bearer: String?,
    ) {
        val page: ServiceShellSession
        val conversation: VoiceConversation

        init {
            val key = ServiceShellKey(serviceID, url)
            page = readyPage(key, bearer)
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)
            val catalog = ServiceCatalog(scope, uses = MutableStateFlow(1), glassesExtensions = { null })
            cleanup += { catalog.close() }
            cleanup += { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
            conversation =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(http.client(credentialedHTTPClient)),
                    catalog,
                    PhoneNotifications(),
                    voiceTokenClient = VoiceTokenClient(http.client(credentialedHTTPClient), http.dispatcher),
                    gatewayHTTPClient = http.client(voiceGatewayHTTPClient),
                ) {
                    mapOf(key to page)
                }
        }
    }

    // A loaded page whose frontend is prepared and whose user signed in, with [bearer] when given.
    private fun readyPage(
        key: ServiceShellKey,
        bearer: String? = null,
    ): ServiceShellSession =
        ServiceShellSession(key) {}.also { entry ->
            prepareSignedInPage(entry, bearer)
            cleanup += entry::close
        }

    /**
     * Serves a [Gateway] and saves it to [repository] as the active service, waiting until settings
     * publish it. With [token], the gateway is external: its choices come from another origin and
     * each token request takes the status and body [token] returns for its zero-based attempt.
     */
    private suspend fun TestScope.gateway(
        repository: SettingsRepository,
        bearer: String? = null,
        token: ((Int) -> Pair<Int, String>)? = null,
    ): Gateway {
        var tokenRequests = 0
        val manifest =
            if (token == null) {
                GATEWAY_MANIFEST
            } else {
                """{"service":"Test Server","apiVersion":1,"webShell":{"bridgeVersion":3,"toolGroups":[],
                "voiceGateway":{"url":"https://$GATEWAY_HOST/","tokenEndpoint":"/token","required":false}}}"""
            }
        val http =
            TestHttp(testScheduler) { request ->
                val service = request.url.host == SERVICE_HOST
                when (request.url.encodedPath) {
                    "/.well-known/gomode.json" -> if (service) 200 to manifest else 404 to ""
                    "/api/voicegateway/v3/voice/choices" -> 200 to TEXT_CHOICES
                    "/token" -> if (service && token != null) token(tokenRequests++) else 404 to ""
                    else -> 404 to ""
                }
            }
        val url = "https://$SERVICE_HOST"
        val id = repository.addService("Test Server", url)
        repository.updateSavedVoiceSetup(null) {
            it.copy(
                preference =
                    it.preference.copy(
                        mode = VoiceSetupMode.SEPARATE_STAGES,
                        recognition = SpeechStageLocation.DEVICE,
                        speech = SpeechOutput.DEVICE,
                        languageModel = VoiceLanguageModel.GATEWAY,
                    ),
            )
        }
        repository.settings.first { it.activeServiceId == id && it.voiceSetup.deviceSpeech }
        return Gateway(http, url, id, repository, bearer)
    }

    // Transports that sessions' factories have returned.
    private var transports = 0

    // Connects; gateway setup's requests answer in the test's current tasks, so it has opened a transport after them.
    private fun TestScope.connectGateway(
        session: DeviceVoiceSession,
        preserveTranscript: Boolean = false,
        conversationID: String? = null,
    ) {
        val opened = transports
        session.connect(preserveTranscript, conversationID)
        awaitTransport(opened)
    }

    // Runs current tasks, then requires a transport opened after the [opened] ones.
    private fun TestScope.awaitTransport(opened: Int) {
        runCurrent()
        check(transports > opened) { "Gateway setup never opened a transport" }
    }

    // Runs current tasks, then requires that the session started listening on [speech].
    private fun TestScope.awaitListening(speech: FakeSpeech) {
        runCurrent()
        check(speech.listeningStarts > 0) { "The session never started listening" }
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
            val repo = settingsRepository()
            val conversation = localConversation(repo)
            val owner =
                preparedLocalModel(repo, conversation) {
                    val pending = finish
                    flow {
                        pending.await()
                        emit(Message.model("Done."))
                    }
                }
            val session =
                createSession(
                    speech,
                    settingsRepo = repo,
                    thinkingEarcon = earcon,
                    conversation = conversation,
                    localModelOwner = owner,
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
            connectGateway(session)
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
            connected.onMessage(socket, """{"kind":"interrupted"}""")
            assertFalse(earcon.playing)
            requireNotNull(speech.resultCallback)("Again")
            thinking()
            session.setError(userText(R.string.voice_connection_failed))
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
                connectGateway(session)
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
            val repo = settingsRepository()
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
                connectGateway(session)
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

    @Test
    fun `a switch to a server that stays unready lists it and gives the current session the handoff once`() =
        runTest {
            // The switch deadline runs on Main, in test time.
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val repo = settingsRepository()
            // No page serves Birch, so its tools never become declarable.
            val birch = repo.addService("Birch", "https://birch.example")
            val gateway = gateway(repo)
            repo.updateServerTools(ServerTools.DECLARE)
            repo.settings.first { it.serverTools == ServerTools.DECLARE }
            val issues = VoiceIssues()
            val sockets = mutableListOf<Pair<FakeWebSocket, WebSocketListener>>()
            val session =
                createSession(FakeSpeech(), settingsRepo = repo, conversation = gateway.conversation, issues = issues) {
                    _,
                    listener,
                    ->
                    FakeWebSocket().also { sockets += it to listener }
                }
            val handoff = "The user asked about birch bark."

            fun FakeWebSocket.contextUpdates() = sent.filter { it.contains("context.update") }
            try {
                connectGateway(session)
                val (first, firstListener) = sockets.single()
                firstListener.onOpen(first, upgradeResponse())
                firstListener.onMessage(first, """{"kind":"session.ready"}""")
                firstListener.onMessage(
                    first,
                    """{"kind":"tool.call","id":"switch","name":"switch_server",""" +
                        """"args":{"server_id":"$birch","handoff":"$handoff"}}""",
                )
                repo.settings.first { it.activeServiceId == birch }
                runCurrent()
                firstListener.onMessage(first, """{"kind":"turn.status","state":"idle"}""")
                session.contextChanged()
                awaitTransport(1)
                val (interim, interimListener) = sockets.last()
                interimListener.onOpen(interim, upgradeResponse())
                interimListener.onMessage(interim, """{"kind":"session.ready"}""")
                runCurrent()
                assertTrue(interim.contextUpdates().any { it.contains("Birch [$birch] is still loading") })
                assertFalse("the handoff waits for the deadline", interim.sent.any { it.contains(handoff) })

                advanceTimeBy(SWITCH_READY_DEADLINE_MS - 1)
                session.contextChanged()
                runCurrent()
                assertNull(issues.state.value.message(VoiceIssueKey.SERVER_NOT_READY))
                assertFalse(interim.sent.any { it.contains(handoff) })

                advanceTimeBy(2)
                session.contextChanged()
                runCurrent()
                assertEquals(
                    english(R.string.voice_server_not_ready, "Birch"),
                    issues.state.value
                        .message(VoiceIssueKey.SERVER_NOT_READY)
                        .english(),
                )
                session.contextChanged()
                runCurrent()
                val heard = interim.contextUpdates().filter { it.contains(handoff) }
                assertEquals("the current session hears the handoff once", 1, heard.size)
                assertTrue(heard.single().contains("Birch [$birch] did not become ready"))
                assertEquals(2, sockets.size)
                assertFalse(first.sent.any { it.contains(handoff) })

                session.disconnect("test")
                assertNull(issues.state.value.message(VoiceIssueKey.SERVER_NOT_READY))
            } finally {
                session.close()
            }
        }

    private fun testSetup(): VoiceSetup =
        VoiceSetup(
            caller = VoiceCaller("Test Server", "https://service.example.com"),
            serverID = "test-server",
            gatewayEndpointURL = "https://gateway.example.com",
            service = null,
            tokenEndpointURL = null,
            gatewayHeaders = emptyMap(),
            tools = emptyList(),
            systemInstruction = "be terse",
            serviceContextText = "",
        )

    internal class FakeSpeech(
        private val completeSpeechImmediately: Boolean = true,
        private val available: Boolean = true,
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
            private set
        var idle: (() -> Unit)? = null
        var resultCallback: ((String) -> Unit)? = null
        var partialCallback: ((String) -> Unit)? = null
        var errorCallback: ((UserText) -> Unit)? = null

        override fun isAvailable(): Boolean = available

        override fun startListening(
            onResult: (String) -> Unit,
            onPartial: (String) -> Unit,
            onIdle: () -> Unit,
            onError: (UserText) -> Unit,
        ) {
            listening = true
            resultCallback = onResult
            partialCallback = onPartial
            errorCallback = onError
            idle = onIdle
            listeningStarts++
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
            onError: (UserText) -> Unit,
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
        var closeCode: Int? = null
        var cancelled = false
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
            closeCode = closeCode ?: code
            return true
        }

        override fun cancel() {
            closed = true
            cancelled = true
        }
    }

    // With [answerActivation] false, Telecom answers activate only when the test calls answerActivation();
    // with [answerEnd] false, it reports a local end only when the test calls answerEnd().
    private class FakeVoiceCallController(
        private val supported: Boolean = true,
        private val startResult: Boolean = true,
        private val answerActivation: Boolean = true,
        private val answerEnd: Boolean = true,
        private val onStart: () -> Unit = {},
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
        private var disconnectHandler: ((UserText?) -> Unit)? = null
        private var telecomEnded = false

        override fun isSupported(): Boolean = supported

        override suspend fun start(
            serverName: String,
            serverID: String?,
            onTelecomDisconnect: (error: UserText?) -> Unit,
        ): Boolean {
            this.serverName = serverName
            this.serverID = serverID
            started++
            onStart()
            telecomEnded = false
            disconnectHandler = { error ->
                telecomEnded = true
                onTelecomDisconnect(error)
            }
            return supported && startResult
        }

        private var pendingActivation: (() -> Unit)? = null

        override fun activate(onActive: () -> Unit) {
            activated++
            if (answerActivation) onActive() else pendingActivation = onActive
        }

        fun answerActivation() {
            pendingActivation?.invoke()
            pendingActivation = null
        }

        private var pendingEnd: (() -> Unit)? = null

        override fun endLocal(onEnded: () -> Unit) {
            if (telecomEnded) return onEnded()
            endedLocal++
            if (answerEnd) onEnded() else pendingEnd = onEnded
        }

        fun answerEnd() {
            pendingEnd?.invoke()
            pendingEnd = null
        }

        fun telecomDisconnect(error: UserText? = null) {
            disconnectHandler?.invoke(error)
        }
    }

    private companion object {
        const val GATEWAY_MANIFEST =
            """{"service":"Test Server","apiVersion":1,"webShell":{"bridgeVersion":3,"toolGroups":[],
            "voiceGateway":{"url":"/","required":false,"authRequired":false}}}"""
        const val TEXT_CHOICES =
            """{"choices":[{"id":"text","label":"Text","transports":["text"]}],
            "defaults":[{"transport":"text","id":"text"}]}"""
        const val SERVICE_HOST = "service.test"
        const val GATEWAY_HOST = "gateway.test"
    }
}
