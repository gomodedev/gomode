// Decodes the voice eval scenarios that internal/voicetest owns; its package comment defines the format.
package com.fghbuild.gomode.voice

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File

internal const val VOICE_SCENARIO_VERSION = 1

@Serializable
internal data class VoiceScenario(
    val version: Int,
    val turns: List<String>,
    val services: List<ScenarioService>,
    val checks: ScenarioChecks = ScenarioChecks(),
)

// The live-run outcomes of a scenario; the Go Checks type documents them.
@Serializable
internal data class ScenarioChecks(
    val calls: List<ScenarioCallCheck> = emptyList(),
    val replies: List<String> = emptyList(),
    val handoff: List<String> = emptyList(),
)

@Serializable
internal data class ScenarioCallCheck(
    val service: String,
    val tool: String,
)

@Serializable
internal data class ScenarioService(
    val id: String,
    val label: String,
    val instructions: String,
    val tools: List<ScenarioTool>,
)

@Serializable
internal data class ScenarioTool(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val result: JsonObject,
)

// The default Json rejects unknown keys, as the Go decoder does.
internal fun decodeVoiceScenario(text: String): VoiceScenario =
    Json.decodeFromString<VoiceScenario>(text).also {
        require(it.version == VOICE_SCENARIO_VERSION) { "Unsupported scenario version ${it.version}" }
    }

// Gradle adds internal/voicetest/testdata to the unit-test resources, as a directory.
internal fun checkedInVoiceScenarios(): Map<String, VoiceScenario> {
    val root = File(checkNotNull(VoiceScenario::class.java.getResource("/scenarios")).toURI())
    return checkNotNull(root.listFiles()).filter { it.isDirectory }.associate {
        it.name to decodeVoiceScenario(it.resolve("scenario.json").readText())
    }
}
