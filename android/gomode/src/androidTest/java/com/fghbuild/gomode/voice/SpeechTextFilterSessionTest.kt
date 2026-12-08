// Exercises streamed speech filtering and raw transcripts on an emulator with controlled device speech.
package com.fghbuild.gomode.voice

import android.Manifest
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.completeFixtureFrontend
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.voicegateway.sdk.v2.AssistantTextDelta
import com.fghbuild.voicegateway.sdk.v2.MessageKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpeechTextFilterSessionTest {
    @get:Rule
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)

    @Test
    fun streamedMarkdownChangesSpeechNotTranscriptAndResetsBetweenTurns(): Unit =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val server = gatewayServer()
            val url = server.url("/").toString().trimEnd('/')
            val repository = SettingsRepository(MemoryPreferences())
            val id = repository.addService("Gateway", url)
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
            repository.settings.first { it.activeServiceId == id && it.voiceSetup.deviceSpeech }
            val fixtures = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val page = withContext(Dispatchers.Main) { readyPage(ServiceShellKey(id, url)) }
            val catalog = ServiceCatalog(fixtures, glassesExtensions = { null })
            val speech = RecordingSpeech()
            val socket = ControlledSocket()
            var ready = CompletableDeferred<WebSocketListener>()
            val activity = ActivityScenario.launch(MainActivity::class.java)
            val session =
                DeviceVoiceSession(
                    appContext = context,
                    settingsRepository = repository,
                    conversation =
                        VoiceConversation(
                            repository,
                            ServiceSettingsClient(),
                            catalog,
                            PhoneNotifications("com.fghbuild.gomode"),
                        ) { mapOf(page.key to page) },
                    languageTag = "en-US",
                    issues = VoiceIssues(),
                    speech = speech,
                    thinkingEarcon =
                        object : ThinkingEarcon {
                            override fun setThinking(active: Boolean) = Unit
                        },
                    webSocketFactory = { _, listener ->
                        ready.complete(listener)
                        socket
                    },
                )

            suspend fun connect(): WebSocketListener {
                withContext(Dispatchers.Main) { session.connect() }
                val backend = withTimeout(10_000) { ready.await() }
                withContext(Dispatchers.Main) {
                    backend.onOpen(socket, socket.upgradeResponse())
                    backend.onMessage(socket, """{"kind":"session.ready"}""")
                    yield()
                }
                return backend
            }

            suspend fun delta(
                backend: WebSocketListener,
                text: String,
            ) {
                backend.onMessage(socket, Json.encodeToString(AssistantTextDelta(MessageKind.AssistantTextDelta, text)))
                yield()
            }
            try {
                val backend = connect()
                withContext(Dispatchers.Main) {
                    val raw =
                        "## Result\n- **Read** [the guide](https://example.com/a.b) and `snake_case` 1.25; " +
                            "2 * 3 = 6, _private \\*literal\\* **open"
                    raw.forEach { delta(backend, it.toString()) }
                    assertEquals(listOf("Result"), speech.spoken)
                    backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                    yield()
                    assertEquals(
                        listOf("Result", "Read the guide and snake_case 1.25; 2 * 3 = 6, _private *literal* **open"),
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
                    boundaries.forEach { delta(backend, it.toString()) }
                    backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                    yield()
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
                    delta(backend, "123")
                    backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                    yield()
                    assertEquals("123", speech.spoken.last())
                    delta(backend, "[unfinished](https://")
                    backend.onMessage(socket, """{"kind":"interrupted","source":"user"}""")
                    yield()
                    delta(backend, "**Fresh**")
                    backend.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                    yield()
                    assertEquals("Fresh", speech.spoken.last())
                    val before = speech.spoken.size
                    delta(backend, "word ".repeat(1000))
                    assertTrue("Long unpunctuated text must speak before idle", speech.spoken.size > before)
                    delta(backend, "\n```kotlin")
                    session.disconnect("test")
                    ready = CompletableDeferred()
                }
                val replacement = connect()
                withContext(Dispatchers.Main) {
                    delta(replacement, "**New reply**")
                    replacement.onMessage(socket, """{"kind":"turn.status","state":"idle"}""")
                    yield()
                    assertEquals("New reply", speech.spoken.last())
                }
            } finally {
                withContext(Dispatchers.Main) {
                    session.close()
                    catalog.close()
                    page.close()
                    fixtures.cancel()
                }
                activity.close()
                server.shutdown()
            }
        }

    // Serves a manifest whose same-origin gateway offers one text choice.
    private fun gatewayServer(): MockWebServer =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        when (request.requestUrl?.encodedPath) {
                            "/.well-known/gomode.json" -> {
                                MockResponse().setBody(
                                    """{"service":"Gateway","apiVersion":1,"webShell":{"bridgeVersion":3,
                                    "toolGroups":[],"voiceGateway":{"url":"/","required":false}}}""",
                                )
                            }

                            "/api/voicegateway/v2/voice/choices" -> {
                                MockResponse().setBody(
                                    """{"choices":[{"id":"text","label":"Text","transports":["text"]}],
                                    "defaults":[{"transport":"text","id":"text"}]}""",
                                )
                            }

                            else -> {
                                MockResponse().setResponseCode(404)
                            }
                        }
                }
            start()
        }

    // A loaded page whose user signed in and whose frontend is prepared.
    private fun readyPage(key: ServiceShellKey): ServiceShellSession =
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
            completeFixtureFrontend(entry)
        }

    private class RecordingSpeech : DeviceSpeech {
        override val microphoneRms = MutableStateFlow(0f)
        override val languageState = MutableStateFlow<SpeechLanguageState>(SpeechLanguageState.Ready)
        val spoken = mutableListOf<String>()

        override suspend fun checkLanguage() = languageState.value

        override suspend fun downloadLanguage() = Unit

        override fun isAvailable() = true

        override fun startListening(
            onResult: (String) -> Unit,
            onPartial: (String) -> Unit,
            onIdle: () -> Unit,
            onError: (String) -> Unit,
        ) = Unit

        override fun stopListening() = Unit

        override fun speak(
            text: String,
            onDone: () -> Unit,
            onError: (String) -> Unit,
        ) {
            spoken.add(text)
            onDone()
        }

        override fun stopSpeaking() = Unit

        override fun close() = Unit
    }

    private class ControlledSocket : WebSocket {
        override fun request(): Request = Request.Builder().url("https://gateway.example").build()

        fun upgradeResponse(): Response =
            Response
                .Builder()
                .request(request())
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .build()

        override fun queueSize() = 0L

        override fun send(text: String) = true

        override fun send(bytes: ByteString) = true

        override fun close(
            code: Int,
            reason: String?,
        ) = true

        override fun cancel() = Unit
    }
}
