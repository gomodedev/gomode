// Turn input, session context, and usage that LocalLlmEngine exchanges with its owners.
package com.fghbuild.gomode.voice

import com.fghbuild.mcp.sdk.v1.ToolDescriptor

/**
 * UserTurnInput provides recognized user text or an explicit service update to respond to. context
 * holds the service context changes since the previous turn; it precedes the text.
 */
data class UserTurnInput(
    val text: String,
    val serviceUpdate: Boolean = false,
    val context: String? = null,
)

/** EngineSessionContext encapsulates active tools and system instructions for a voice session. */
data class EngineSessionContext(
    val languageTag: String,
    val systemInstruction: String,
    val serviceContextText: String,
    val tools: List<ToolDescriptor>,
)

/** Runtime-measured prefill and decode counts with the latest context occupancy. */
data class EngineUsage(
    val inputTokens: Long,
    val outputTokens: Long,
    val contextTokens: Long,
    val contextWindow: Long,
)
