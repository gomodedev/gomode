// Tests native tool availability, call control, server selection, arguments, and schema compatibility.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.data.VoiceSetupPreference
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.testing.MemoryPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeVoiceToolsTest {
    private val notifications = ConversationNotifications(PhoneNotifications("com.fghbuild.gomode"))

    @Test
    fun `conversational tools offer hang up and require multiple servers for switching`() {
        val oneServer = SettingsState(services = listOf(ServiceInstance("one")))
        assertEquals(
            listOf(
                "hang_up",
                "mute",
            ),
            nativeVoiceTools(SettingsState(), emptyList(), readNotifications = false).map {
                it.name
            },
        )
        assertEquals(
            listOf(
                "hang_up",
                "mute",
            ),
            nativeVoiceTools(oneServer, oneServer.services, readNotifications = false).map {
                it.name
            },
        )
        val multiple = oneServer.copy(services = oneServer.services + ServiceInstance("two"))
        for (engine in listOf(VoiceLanguageModel.LOCAL_LLM, VoiceLanguageModel.GATEWAY)) {
            val device =
                multiple.copy(
                    voiceSetup = VoiceSetupPreference(mode = VoiceSetupMode.SEPARATE_STAGES, languageModel = engine),
                )
            assertEquals(
                listOf("hang_up", "mute", "switch_server"),
                nativeVoiceTools(device, device.services, readNotifications = false).map { it.name },
            )
        }
        val switch =
            nativeVoiceTools(multiple, multiple.services, readNotifications = false).single {
                it.name ==
                    "switch_server"
            }
        val serverID =
            requireNotNull(
                switch.inputSchema,
            ).jsonObject.getValue("properties").jsonObject.getValue("server_id")
        assertEquals(
            "every saved server, the active one included",
            listOf("one", "two"),
            serverID.jsonObject
                .getValue("enum")
                .jsonArray
                .map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `the notification tools are declared only when the session's readNotifications flag says the store captures`() {
        val settings = SettingsState()
        assertFalse(
            nativeVoiceTools(settings, emptyList(), readNotifications = false).any { "notification" in it.name },
        )
        assertEquals(
            listOf("hang_up", "mute", "read_notifications", "dismiss_notification"),
            nativeVoiceTools(settings, emptyList(), readNotifications = true).map { it.name },
        )
    }

    @Test
    fun `the notification tools check their arguments and answer without notification access`() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)

            suspend fun read(payload: String) =
                executeNativeVoiceTool(
                    "read_notifications",
                    args(payload),
                    repository,
                    notifications,
                    "conversation",
                    { _, _ -> error("Reading must not switch servers") },
                    onMute = { error("Reading must not mute") },
                    onDisconnect = { error("Reading must keep the conversation connected") },
                )
            assertEquals(setOf("unavailable"), read("{}")?.keys)
            assertTrue(runCatching { read("""{"app":"chat"}""") }.exceptionOrNull() is IllegalArgumentException)
            for (payload in listOf("{}", """{"id":""}""", """{"id":1}""", """{"id":"n1","extra":true}""")) {
                assertTrue(
                    payload,
                    runCatching {
                        executeNativeVoiceTool(
                            "dismiss_notification",
                            args(payload),
                            repository,
                            notifications,
                            "conversation",
                            { _, _ -> error("Dismissing must not switch servers") },
                            onMute = { error("Dismissing must not mute") },
                            onDisconnect = { error("Dismissing must keep the conversation connected") },
                        )
                    }.exceptionOrNull() is IllegalArgumentException,
                )
            }
        }

    @Test
    fun `switches the selected instance`() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val first = repository.addService("Home", "https://first.example")
            val second = repository.addService("Work", "https://second.example")
            repository.awaitSettings { it.activeServiceId == second }
            var ended = false
            val switched =
                executeNativeVoiceTool(
                    "switch_server",
                    args("""{"server_id":"$first"}"""),
                    repository,
                    notifications,
                    "conversation",
                    { id, _ -> repository.switchService(id) },
                    {},
                ) {
                    ended = true
                }
            assertFalse(ended)
            assertEquals(first, switched?.getValue("server_id")?.jsonPrimitive?.content)
            val state = repository.awaitSettings { it.activeServiceId == first }
            assertEquals("https://first.example", state.activeServiceURL)
            // Selecting the active server is harmless.
            executeNativeVoiceTool(
                "switch_server",
                args("""{"server_id":"$first"}"""),
                repository,
                notifications,
                "conversation",
                { id, _ -> repository.switchService(id) },
                {},
            ) {
                error("Selecting the active server must keep voice connected")
            }
            assertEquals(first, repository.settings.value.activeServiceId)
        }

    @Test
    fun `declared server tools let switch_server carry a bounded handoff`() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val first = repository.addService("Home", "https://first.example")
            val second = repository.addService("Work", "https://second.example")
            repository.awaitSettings { it.activeServiceId == second }
            val discover = repository.settings.value
            val handoffIn = { settings: SettingsState ->
                nativeVoiceTools(settings, settings.services, readNotifications = false)
                    .single { it.name == "switch_server" }
                    .inputSchema
                    .toString()
                    .contains("handoff")
            }
            assertFalse(handoffIn(discover))
            var received: Pair<String, String?>? = null
            val switch: suspend (String, String?) -> Unit = { id, handoff ->
                received = id to handoff
                repository.switchService(id)
            }
            assertTrue(
                "discovered tools keep the conversation, so they take no handoff",
                runCatching {
                    executeNativeVoiceTool(
                        "switch_server",
                        args("""{"server_id":"$first","handoff":"The user wants the cedar report."}"""),
                        repository,
                        notifications,
                        "conversation",
                        switch,
                        {},
                    ) {}
                }.exceptionOrNull() is IllegalArgumentException,
            )
            assertNull(received)

            repository.updateServerTools(ServerTools.DECLARE)
            assertTrue(handoffIn(repository.awaitSettings { it.serverTools == ServerTools.DECLARE }))
            executeNativeVoiceTool(
                "switch_server",
                args("""{"server_id":"$first","handoff":" The user wants the cedar report. "}"""),
                repository,
                notifications,
                "conversation",
                switch,
                {},
            ) {}
            assertEquals(first to "The user wants the cedar report.", received)
            executeNativeVoiceTool(
                "switch_server",
                args("""{"server_id":"$second","handoff":" "}"""),
                repository,
                notifications,
                "conversation",
                switch,
                {},
            ) {}
            assertEquals("a blank handoff carries nothing", second to null, received)
            repository.awaitSettings { it.activeServiceId == second }
            val oversized = "x".repeat(HANDOFF_MAX_CHARS + 1)
            assertTrue(
                runCatching {
                    executeNativeVoiceTool(
                        "switch_server",
                        args("""{"server_id":"$first","handoff":"$oversized"}"""),
                        repository,
                        notifications,
                        "conversation",
                        switch,
                        {},
                    ) {}
                }.exceptionOrNull() is IllegalArgumentException,
            )
            assertEquals(second, repository.settings.value.activeServiceId)
        }

    @Test
    fun `invalid arguments never change the active server`() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            val id = repository.addService("Home", "https://example.com")
            repository.awaitSettings { it.activeServiceId == id }
            listOf(
                "{}",
                """{"server_id":1}""",
                """{"server_id":null}""",
                """{"server_id":""}""",
                """{"server_id":"missing"}""",
                """{"server_id":"$id","extra":true}""",
            ).forEach { payload ->
                assertTrue(
                    runCatching {
                        executeNativeVoiceTool(
                            "switch_server",
                            args(payload),
                            repository,
                            notifications,
                            "conversation",
                            { _, _ -> error("Invalid arguments must not reach the switch") },
                            {},
                        ) {}
                    }.exceptionOrNull() is IllegalArgumentException,
                )
                assertEquals(id, repository.settings.value.activeServiceId)
            }
            assertNull(
                executeNativeVoiceTool(
                    "host_tool",
                    args(
                        "{}",
                    ),
                    repository,
                    notifications,
                    "conversation",
                    { id, _ -> repository.switchService(id) },
                    {
                    },
                ) {},
            )
        }

    @Test
    fun `schemas limit local switches to the saved server IDs`() {
        val validator =
            ToolCallValidator(
                nativeVoiceTools(
                    SettingsState(),
                    listOf(ServiceInstance("one"), ServiceInstance("two")),
                    readNotifications = false,
                ),
            )
        assertNull(validator.validate("switch_server", args("""{"server_id":"one"}""")))
        assertTrue(validator.validate("switch_server", args("""{"server_id":"unsaved"}""")) != null)
        assertTrue(validator.validate("switch_server", args("{}")) != null)
    }

    @Test
    fun `mute needs no loaded settings and repeated calls keep the microphone muted`() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            var mode = MicrophoneMode.LISTENING
            repeat(2) {
                val result =
                    executeNativeVoiceTool(
                        "mute",
                        args("{}"),
                        repository,
                        notifications,
                        "conversation",
                        { id, _ -> repository.switchService(id) },
                        onMute = { mode = MicrophoneMode.MUTE_ONCE },
                        onDisconnect = { error("Mute must keep the conversation connected") },
                    )
                assertEquals(JsonObject(emptyMap()), result)
                assertEquals(MicrophoneMode.MUTE_ONCE, mode)
            }
            mode = MicrophoneMode.LISTENING
            assertTrue(
                runCatching {
                    executeNativeVoiceTool(
                        "mute",
                        args("""{"extra":true}"""),
                        repository,
                        notifications,
                        "conversation",
                        { id, _ -> repository.switchService(id) },
                        onMute = { mode = MicrophoneMode.MUTE_ONCE },
                        onDisconnect = {},
                    )
                }.isFailure,
            )
            assertEquals(MicrophoneMode.LISTENING, mode)
        }

    private suspend fun SettingsRepository.awaitSettings(predicate: (SettingsState) -> Boolean): SettingsState =
        withContext(Dispatchers.Default) {
            withTimeout(10_000) { settings.first(predicate) }
        }

    private fun args(payload: String): JsonObject = Json.parseToJsonElement(payload).jsonObject
}
