// Decodes and writes the voice eval recordings that internal/voicetest owns; its package comment defines the format.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.data.ServerTools
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

internal const val RECORDED_FROM_CLIENT = "client"
internal const val RECORDED_FROM_GATEWAY = "gateway"

/** One activity-log record: a message [src] sent, in the [protocol] of voicegateway/api. */
@Serializable
internal data class RecordedFrame(
    val ts: Double,
    val src: String,
    val protocol: String,
    val kind: String,
    val msg: JsonObject,
)

/** The gateway sessions of one conversation recorded against [scenario] in [serverTools] mode. */
internal data class VoiceRecording(
    val scenario: String,
    val serverTools: ServerTools,
    val sessions: List<List<RecordedFrame>>,
) {
    val name: String get() = "$scenario/${serverTools.name.lowercase()}"
}

// The default Json rejects unknown keys, as the Go decoder does.
internal fun decodeRecordedFrames(text: String): List<RecordedFrame> =
    text.lines().filter { it.isNotEmpty() }.map { line ->
        Json.decodeFromString<RecordedFrame>(line).also {
            require(it.src == RECORDED_FROM_CLIENT || it.src == RECORDED_FROM_GATEWAY) { "Unknown source ${it.src}" }
            require(it.kind == it.msg["kind"]?.jsonPrimitive?.content) { "Record kind ${it.kind} differs from msg" }
        }
    }

/** One record per line, numbered by fixed timestamps a millisecond apart, as the Go recordings are. */
internal fun encodeRecordedFrames(frames: List<RecordedFrame>): String =
    frames
        .mapIndexed { i, frame -> Json.encodeToString(frame.copy(ts = (i + 1) / 1000.0)) + "\n" }
        .joinToString("")

internal fun recordingSessionFile(
    scenarios: File,
    recording: VoiceRecording,
    session: Int,
): File = scenarios.resolve("${recording.name}/session-${session + 1}.jsonl")

// Gradle adds internal/voicetest/testdata to the unit-test resources, as a directory.
internal fun checkedInVoiceRecordings(): List<VoiceRecording> {
    val root = File(checkNotNull(VoiceRecording::class.java.getResource("/scenarios")).toURI())
    return checkNotNull(root.listFiles()).filter { it.isDirectory }.sortedBy { it.name }.flatMap { scenario ->
        ServerTools.entries.mapNotNull { mode ->
            val recording = VoiceRecording(scenario.name, mode, emptyList())
            val sessions =
                generateSequence(0) { it + 1 }
                    .map { recordingSessionFile(root, recording, it) }
                    .takeWhile { it.isFile }
                    .map { decodeRecordedFrames(it.readText()) }
                    .toList()
            recording.copy(sessions = sessions).takeIf { sessions.isNotEmpty() }
        }
    }
}
