// Tests native tool availability, call control, server selection, arguments, and schema compatibility.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.data.VoiceSetupPreference
import com.fghbuild.gomode.testing.MemoryPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeVoiceToolsTest {
    @Test
    fun `conversational tools offer hang up and require multiple servers for switching`() {
        val oneServer = SettingsState(services = listOf(ServiceInstance("one")))
        assertEquals(listOf("hang_up", "mute"), nativeVoiceTools(SettingsState()).map { it.name })
        assertEquals(listOf("hang_up", "mute"), nativeVoiceTools(oneServer).map { it.name })
        val multiple = oneServer.copy(services = oneServer.services + ServiceInstance("two"))
        for (engine in listOf(VoiceLanguageModel.LOCAL_LLM, VoiceLanguageModel.GATEWAY)) {
            val device =
                multiple.copy(
                    voiceSetup = VoiceSetupPreference(mode = VoiceSetupMode.SEPARATE_STAGES, languageModel = engine),
                )
            assertEquals(
                listOf("hang_up", "list_servers", "mute", "switch_server"),
                nativeVoiceTools(device).map { it.name },
            )
        }
        assertEquals(
            listOf("hang_up", "list_servers", "mute", "switch_server"),
            nativeVoiceTools(multiple).map { it.name },
        )
        assertTrue(
            nativeVoiceTools(
                multiple.copy(
                    voiceSetup =
                        VoiceSetupPreference(
                            mode = VoiceSetupMode.SEPARATE_STAGES,
                            languageModel = VoiceLanguageModel.NEEDLE_WHISTLE,
                        ),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun `lists servers by id and switches the selected instance`() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences())
            val first = repository.addService("Home", "https://first.example")
            val second = repository.addService("Work", "https://second.example")
            repository.awaitSettings { it.activeServiceId == second }
            val result =
                requireNotNull(
                    executeNativeVoiceTool(
                        "list_servers",
                        JsonObject(emptyMap()),
                        repository,
                        { id, _ -> repository.switchService(id) },
                        {},
                    ) {},
                )
            val servers = result.getValue("servers").jsonArray.map { it.jsonObject }
            assertEquals(listOf(first, second), servers.map { it.getValue("id").jsonPrimitive.content })
            assertEquals(listOf("Home", "Work"), servers.map { it.getValue("name").jsonPrimitive.content })
            assertFalse(servers[0].getValue("active").jsonPrimitive.boolean)
            assertTrue(servers[1].getValue("active").jsonPrimitive.boolean)
            assertEquals(setOf("id", "name", "active"), servers[0].keys)

            var ended = false
            val switched =
                executeNativeVoiceTool(
                    "switch_server",
                    args("""{"server_id":"$first"}"""),
                    repository,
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
            val repository = SettingsRepository(MemoryPreferences())
            val first = repository.addService("Home", "https://first.example")
            val second = repository.addService("Work", "https://second.example")
            repository.awaitSettings { it.activeServiceId == second }
            val discover = repository.settings.value
            val handoffIn = { settings: SettingsState ->
                nativeVoiceTools(settings)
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
                switch,
                {},
            ) {}
            assertEquals(first to "The user wants the cedar report.", received)
            executeNativeVoiceTool(
                "switch_server",
                args("""{"server_id":"$second","handoff":" "}"""),
                repository,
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
            val repository = SettingsRepository(MemoryPreferences())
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
                            { id, _ -> repository.switchService(id) },
                            {},
                        ) {}
                    }.exceptionOrNull() is IllegalArgumentException,
                )
                assertEquals(id, repository.settings.value.activeServiceId)
            }
            assertTrue(
                runCatching {
                    executeNativeVoiceTool(
                        "list_servers",
                        args("""{"extra":true}"""),
                        repository,
                        { id, _ -> repository.switchService(id) },
                        {},
                    ) {}
                }.isFailure,
            )
            assertNull(
                executeNativeVoiceTool(
                    "host_tool",
                    args(
                        "{}",
                    ),
                    repository,
                    { id, _ -> repository.switchService(id) },
                    {
                    },
                ) {},
            )
        }

    @Test
    fun `empty saved server catalog is discoverable and schemas validate local calls`() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences())
            repository.awaitSettings { it.loadState == SettingsLoadState.Ready }
            val result =
                executeNativeVoiceTool(
                    "list_servers",
                    args("{}"),
                    repository,
                    { id, _ -> repository.switchService(id) },
                    {},
                ) {}
            assertTrue(requireNotNull(result).getValue("servers").jsonArray.isEmpty())
            val validator =
                ToolCallValidator(
                    nativeVoiceTools(SettingsState(services = listOf(ServiceInstance("one"), ServiceInstance("two")))),
                )
            assertNull(validator.validate("list_servers", args("{}")))
            assertNull(validator.validate("switch_server", args("""{"server_id":"saved-id"}""")))
            assertTrue(validator.validate("switch_server", args("{}")) != null)
        }

    @Test
    fun `mute needs no loaded settings and repeated calls keep the microphone muted`() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences())
            var mode = MicrophoneMode.LISTENING
            repeat(2) {
                val result =
                    executeNativeVoiceTool(
                        "mute",
                        args("{}"),
                        repository,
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
