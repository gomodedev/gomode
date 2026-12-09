// A loaded local model runner that answers nothing, for tests that need an engine but no inference.
package com.fghbuild.gomode.voice

import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Message
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

internal class IdleRunner : EdgeLlmRunner {
    override val isModelLoaded = true
    override val backendName = "idle"

    override fun getUsage(): EngineUsage? = null

    override suspend fun generateStream(message: Message): Flow<Message> = emptyFlow()

    override fun replaceConversation(config: ConversationConfig) = Unit

    override fun close() = Unit
}
