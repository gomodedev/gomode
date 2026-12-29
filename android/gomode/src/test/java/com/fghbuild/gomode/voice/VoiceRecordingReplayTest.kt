// Replays each internal/voicetest recording through DeviceVoiceSession's text gateway path and compares its frames.
//
// Each scenario service runs on its own MockWebServer, answering discovery and MCP as the Go
// voicetest.Service handler does; its manifest also names a voice gateway, which Android needs to
// start voice. The services are saved in scenario order, the first active, and become READY through
// the bootstrap, page load, bearer store, and frontend preparation a hosted page provides. A host
// observer calls contextChanged() as GoModeApp does. Recorded gateway frames go to the session's
// WebSocket listener, and a user.message record is spoken through FakeSpeech when the client has
// no frame left to compare. After each input the main looper runs until it, the sockets, the
// servers, and the settings stop changing. Each client frame must equal the next client record
// once Android's service IDs, service URLs, and conversation ID are replaced by the recorded ones;
// the first difference fails the test. Each WebSocket the client opens takes the next session file.
//
// Rewrite the client frames from the Kotlin client, keeping the gateway frames' messages, with the
// command below. It labels every frame with the protocol the client speaks, GATEWAY_PROTOCOL.
//
// 	cd android && VOICE_REPLAY_UPDATE=1 ./gradlew :gomode:testDebugUnitTest \
// 	    --tests '*VoiceRecordingReplayTest' --rerun
package com.fghbuild.gomode.voice

import android.net.Uri
import android.os.Looper
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.sdk.v1.Settings
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceReadiness
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.testing.jsonResponse
import com.fghbuild.gomode.testing.upgradeResponse
import com.fghbuild.gomode.ui.ServiceBootstrapState
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.completeFrontendPreparation
import com.fghbuild.gomode.voice.DeviceVoiceSessionTest.FakeSpeech
import com.fghbuild.gomode.voice.DeviceVoiceSessionTest.FakeWebSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPausedLooper
import java.io.File

// The source tree's scenarios, from the Gradle test task's working directory, the module directory.
private val SOURCE_SCENARIOS = File("../../internal/voicetest/testdata/scenarios")

// The MCP protocol version internal/voicetest's services advertise.
private const val MCP_PROTOCOL_VERSION = "2026-07-28"

// The voice gateway protocol DeviceVoiceSession speaks, which an updated recording's frames name.
private const val GATEWAY_PROTOCOL = "v3"
private const val SETTLE_POLLS = 5
private const val SETTLE_POLL_MS = 20L
private const val SETTLE_TIMEOUT_MS = 10_000L

@RunWith(ParameterizedRobolectricTestRunner::class)
class VoiceRecordingReplayTest(
    private val name: String,
) {
    // Stops the chimes the replayed session played, releasing their tracks.
    @After
    fun tearDown() {
        (RuntimeEnvironment.getApplication() as GoModeApplication).voiceChimes.close()
    }

    @Test
    fun replay() {
        val recording = checkedInVoiceRecordings().single { it.name == name }
        val scenario = checkedInVoiceScenarios().getValue(recording.scenario)
        val servers = scenario.services.map(::serve)
        try {
            Replay(recording, scenario, servers, System.getenv("VOICE_REPLAY_UPDATE") == "1").run()
        } finally {
            servers.forEach { it.close() }
        }
    }

    private class Replay(
        val recording: VoiceRecording,
        val scenario: VoiceScenario,
        val servers: List<MockWebServer>,
        val update: Boolean,
    ) {
        // The paused main looper, whose poll blocks until a message is posted.
        val looper: ShadowPausedLooper = Shadow.extract(Looper.getMainLooper())
        val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        // Publishes settings on the paused main looper, which the test runs, until the host ends.
        val repository = SettingsRepository(MemoryPreferences(), hostScope)
        val catalog = ServiceCatalog(hostScope, uses = MutableStateFlow(1), glassesExtensions = { null })
        val speech = FakeSpeech()
        val sockets = mutableListOf<FakeWebSocket>()
        val listeners = mutableListOf<WebSocketListener>()

        // Android's random values and the recorded ones they stand for.
        val recorded = mutableMapOf<String, String>()

        // Scenario service IDs and Android's, for the gateway frames.
        lateinit var androidIDs: Map<String, String>

        fun run() {
            val entries = startServices()
            val conversation =
                VoiceConversation(
                    repository,
                    ServiceSettingsClient(),
                    catalog,
                    PhoneNotifications(),
                ) { entries }
            val session =
                DeviceVoiceSession(
                    RuntimeEnvironment.getApplication(),
                    repository,
                    conversation,
                    languageTag = "en-US",
                    issues = VoiceIssues(),
                    speech = speech,
                    webSocketFactory = { _, listener ->
                        listeners += listener
                        FakeWebSocket().also { sockets += it }
                    },
                )
            // GoModeApp reports each context change of an active conversation.
            hostScope.launch {
                combine(
                    conversation.state,
                    catalog.state,
                    repository.settings.map { it.activeServiceId }.distinctUntilChanged(),
                    session.state.map { it.connected }.distinctUntilChanged(),
                ) { _, _, _, _ -> }.collect {
                    if (conversation.state.value != null && session.state.value.active) session.contextChanged()
                }
            }
            try {
                session.connect()
                recorded[conversation.sessionID] =
                    recording.sessions
                        .first()
                        .first()
                        .msg
                        .getValue("conversationID")
                        .jsonPrimitive.content
                val written = recording.sessions.indices.map { replaySession(it) }
                settle()
                if (sockets.size != recording.sessions.size) {
                    fail(
                        "${recording.name}: the client opened ${sockets.size} gateway sessions, recorded " +
                            "${recording.sessions.size}",
                    )
                }
                if (update) {
                    written.forEachIndexed { i, frames ->
                        recordingSessionFile(SOURCE_SCENARIOS, recording, i).writeText(encodeRecordedFrames(frames))
                    }
                }
            } finally {
                session.close()
                catalog.close()
                entries.values.forEach { it.close() }
                hostScope.cancel()
            }
        }

        // Saves the scenario's services and waits until the catalog has prepared each one.
        @OptIn(ExperimentalCoroutinesApi::class)
        fun startServices(): Map<ServiceShellKey, ServiceShellSession> {
            check(SOURCE_SCENARIOS.isDirectory || !update) { "Run the update from android/gomode" }
            val saving =
                hostScope.async {
                    val ids =
                        scenario.services.zip(servers).map { (service, server) ->
                            repository.addService(service.label, server.url("/").toString())
                        }
                    repository.switchService(ids.first())
                    repository.updateServerTools(recording.serverTools)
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
                    repository.settings.first {
                        it.activeServiceId == ids.first() &&
                            it.serverTools == recording.serverTools &&
                            it.voiceSetup.deviceSpeech
                    }
                }
            runLooperUntil("the scenario's services were never saved") { saving.isCompleted }
            val saved = saving.getCompleted().services
            androidIDs =
                scenario.services.zip(saved).associate { (service, savedService) -> service.id to savedService.id }
            scenario.services.zip(saved).forEach { (service, savedService) ->
                recorded[savedService.id] = service.id
                recorded[savedService.url] = "https://${service.id}.invalid"
            }
            val entries =
                saved.associate { service ->
                    val key = ServiceShellKey(service.id, service.url)
                    key to
                        ServiceShellSession(key) {}.also { entry ->
                            entry.updateBootstrap(
                                ServiceBootstrapState.Ready(
                                    manifestJson.decodeFromString<Settings>(manifest(recorded.getValue(service.id))),
                                ),
                            )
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
            catalog.reconcile(entries, saved.associate { it.id to it.label })
            runLooperUntil("the catalog never prepared the services") {
                entries.keys.all { catalog.state.value[it]?.readiness == ServiceReadiness.READY }
            }
            return entries
        }

        // Feeds one gateway session's inputs and returns its records as the client actually sent them.
        fun replaySession(index: Int): List<RecordedFrame> {
            val records = recording.sessions[index]
            runLooperUntil("the client never opened gateway session ${index + 1}") { sockets.size > index }
            val socket = sockets[index]
            val listener = listeners[index]
            listener.onOpen(socket, upgradeResponse())
            settle()
            var consumed = 0
            val written = mutableListOf<RecordedFrame>()

            fun drain() {
                socket.sent.drop(consumed).forEach { written += clientRecord(it) }
                consumed = socket.sent.size
            }

            fun speak(record: RecordedFrame) {
                val text =
                    record.msg
                        .getValue("text")
                        .jsonPrimitive.content
                requireNotNull(speech.partialCallback) { "${where(index, record)}: the client is not listening" }(text)
                requireNotNull(speech.resultCallback) { "${where(index, record)}: the client is not listening" }(text)
                settle()
            }
            if (update) drain()
            for ((i, record) in records.withIndex()) {
                if (record.src == RECORDED_FROM_GATEWAY) {
                    if (!update && consumed < socket.sent.size) {
                        mismatch(index, i, record, null, clientRecord(socket.sent[consumed]).msg)
                    }
                    written += record.copy(protocol = GATEWAY_PROTOCOL)
                    listener.onMessage(socket, toAndroid(record.msg).toString())
                    settle()
                    if (update) drain()
                } else if (update) {
                    if (record.kind == "user.message") {
                        speak(record)
                        drain()
                    }
                } else {
                    if (consumed == socket.sent.size) {
                        // A user.message among the client records from here on is spoken once the client has
                        // sent everything before it.
                        val utterance =
                            records
                                .drop(i)
                                .takeWhile { it.src == RECORDED_FROM_CLIENT }
                                .firstOrNull { it.kind == "user.message" }
                                ?: mismatch(index, i, record, record.msg, null)
                        speak(utterance)
                    }
                    val actual = socket.sent.getOrNull(consumed)?.let { clientRecord(it).msg }
                    if (actual != record.msg) mismatch(index, i, record, record.msg, actual)
                    consumed++
                }
            }
            if (update) {
                drain()
            } else if (consumed < socket.sent.size) {
                mismatch(index, records.size, null, null, clientRecord(socket.sent[consumed]).msg)
            }
            return written
        }

        // Replaces Android's random values in a client frame by the recorded ones.
        fun clientRecord(frame: String): RecordedFrame {
            val msg =
                Json
                    .parseToJsonElement(
                        recorded.entries.fold(frame) { text, (android, value) -> text.replace(android, value) },
                    ).jsonObject
            return RecordedFrame(
                0.0,
                RECORDED_FROM_CLIENT,
                GATEWAY_PROTOCOL,
                msg.getValue("kind").jsonPrimitive.content,
                msg,
            )
        }

        // Gateway frames name scenario services by ID only in whole string values, such as server_id.
        fun toAndroid(value: JsonElement): JsonElement =
            when (value) {
                is JsonObject -> {
                    JsonObject(value.mapValues { toAndroid(it.value) })
                }

                is JsonArray -> {
                    JsonArray(value.map(::toAndroid))
                }

                is JsonPrimitive -> {
                    value.takeIf { !it.isString }
                        ?: androidIDs[value.content]?.let(::JsonPrimitive) ?: value
                }
            }

        fun where(
            session: Int,
            record: RecordedFrame?,
        ) = "${recording.name} session-${session + 1}.jsonl" + (record?.let { " (${it.src} ${it.kind})" } ?: "")

        fun mismatch(
            session: Int,
            index: Int,
            record: RecordedFrame?,
            expected: JsonObject?,
            actual: JsonObject?,
        ): Nothing {
            val pretty = Json { prettyPrint = true }

            fun show(value: JsonObject?) =
                value?.let { pretty.encodeToString(JsonObject.serializer(), it) } ?: "nothing"
            throw AssertionError(
                "${where(session, record)} line ${index + 1}: the client's frame differs from the recording\n" +
                    jsonDifferences("$", expected, actual).joinToString("\n") +
                    "\nrecorded: ${show(expected)}\nclient sent: ${show(actual)}\n" +
                    "If the change is intended, rewrite the recordings as VoiceRecordingReplayTest.kt describes.",
            )
        }

        // Runs the main looper until [ready] holds, blocking between rounds until work, such as an HTTP result
        // from an IO thread, is posted to it.
        fun runLooperUntil(
            failure: String,
            ready: () -> Boolean,
        ) {
            val deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS
            while (true) {
                looper.idle()
                if (ready()) return
                val remaining = deadline - System.currentTimeMillis()
                check(remaining > 0) { "${recording.name}: $failure" }
                looper.poll(remaining)
            }
        }

        // Runs the main looper until it, the client's frames and requests, and the settings stop changing.
        // Whether to speak and whether the client sent an unrecorded frame depend on the client having
        // nothing left to send, which no signal reports: a tool call or context read can be on its way to a
        // server from an IO thread while the looper is idle. So this waits for SETTLE_POLLS quiet polls.
        fun settle() {
            val deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS
            var last: Any? = null
            var stable = 0
            while (stable < SETTLE_POLLS) {
                looper.idle()
                val progress =
                    listOf(sockets.map { it.sent.size }, servers.sumOf { it.requestCount }, repository.settings.value)
                stable = if (progress == last && looper.isIdle) stable + 1 else 0
                last = progress
                check(System.currentTimeMillis() < deadline) { "${recording.name}: the client did not settle" }
                Thread.sleep(SETTLE_POLL_MS)
            }
        }
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun recordings(): List<Array<Any>> = checkedInVoiceRecordings().map { arrayOf(it.name) }

        private val manifestJson = Json { ignoreUnknownKeys = true }

        // voicetest.Service.Handler's manifest, with the voice gateway Android requires on the same origin.
        private fun manifest(id: String) =
            """{"service":"voicetest","apiVersion":1,"webShell":{"bridgeVersion":3,"toolGroups":[{"name":"$id",""" +
                """"endpoint":"/mcp","protocolVersion":"$MCP_PROTOCOL_VERSION","authRequired":false}],""" +
                """"voiceGateway":{"url":"/","required":false,"authRequired":false}}}"""

        // Serves [service] as voicetest.Service.Handler does, plus the gateway's voice choices.
        private fun serve(service: ScenarioService): MockWebServer =
            MockWebServer().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when {
                                request.path == "/.well-known/gomode.json" -> jsonResponse(manifest(service.id))
                                request.method == "GET" -> jsonResponse(VOICE_CHOICES)
                                else -> mcp(service, Json.parseToJsonElement(request.body.readUtf8()).jsonObject)
                            }
                    }
                start()
            }

        private const val VOICE_CHOICES =
            """{"choices":[{"id":"text","label":"Text","transports":["text"]}],""" +
                """"defaults":[{"transport":"text","id":"text"}]}"""

        private fun mcp(
            service: ScenarioService,
            request: JsonObject,
        ): MockResponse {
            val id = request.getValue("id")
            val method = request.getValue("method").jsonPrimitive.content
            val cached =
                buildJsonObject {
                    put("ttlMs", 10_000)
                    put("cacheScope", "private")
                }
            val result =
                when (method) {
                    "server/discover" -> {
                        buildJsonObject {
                            put("supportedVersions", buildJsonArray { add(JsonPrimitive(MCP_PROTOCOL_VERSION)) })
                            put("capabilities", buildJsonObject { put("tools", JsonObject(emptyMap())) })
                            put(
                                "serverInfo",
                                buildJsonObject {
                                    put("name", service.id)
                                    put("version", "1")
                                },
                            )
                            put("instructions", service.instructions)
                        } +
                            cached
                    }

                    "tools/list" -> {
                        val tools =
                            service.tools.map {
                                buildJsonObject {
                                    put("name", it.name)
                                    put("description", it.description)
                                    put("inputSchema", it.inputSchema)
                                }
                            }
                        mapOf("tools" to JsonArray(tools)) + cached
                    }

                    "tools/call" -> {
                        val name =
                            request
                                .getValue("params")
                                .jsonObject
                                .getValue("name")
                                .jsonPrimitive.content
                        val tool = service.tools.firstOrNull { it.name == name } ?: return rpcError(id, -32602)
                        val text =
                            buildJsonObject {
                                put("type", "text")
                                put("text", tool.result.toString())
                            }
                        mapOf("content" to JsonArray(listOf(text)), "structuredContent" to tool.result)
                    }

                    else -> {
                        return rpcError(id, -32601)
                    }
                }
            return jsonResponse(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", JsonObject(mapOf("resultType" to JsonPrimitive("complete")) + result))
                }.toString(),
            )
        }

        // Without resources, the Go handler rejects resource methods as unknown.
        private fun rpcError(
            id: JsonElement,
            code: Int,
        ) = jsonResponse(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put(
                    "error",
                    buildJsonObject {
                        put("code", code)
                        put("message", if (code == -32601) "Method not found" else "Invalid params")
                    },
                )
            }.toString(),
        ).setResponseCode(if (code == -32601) 404 else 400)

        // Each JSON path at which [expected] and [actual] differ, with both values.
        private fun jsonDifferences(
            path: String,
            expected: JsonElement?,
            actual: JsonElement?,
        ): List<String> =
            when {
                expected == actual -> {
                    emptyList()
                }

                expected is JsonObject && actual is JsonObject -> {
                    (expected.keys + actual.keys).flatMap { jsonDifferences("$path.$it", expected[it], actual[it]) }
                }

                expected is JsonArray && actual is JsonArray && expected.size == actual.size -> {
                    expected.indices.flatMap { jsonDifferences("$path[$it]", expected[it], actual[it]) }
                }

                else -> {
                    listOf("$path: recorded ${expected ?: "nothing"}, client sent ${actual ?: "nothing"}")
                }
            }
    }
}
