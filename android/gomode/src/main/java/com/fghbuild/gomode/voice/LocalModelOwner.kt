// Owns local model preparation and drained replacement across activity and voice lifetimes.
//
// Local LLM preparation is keyed by model and language, independently of server focus; switching
// during preparation or a live turn preserves the prepared model, LiteRT conversation, tool
// history, and transcript. Disconnect resets conversation state and keeps loaded weights. Each
// prepared conversation is bound to its authorization lifetime, so a cancel before preparation
// completes cannot let a later connection reuse ended authorization or its prefill. Model or
// language changes drain and replace the native owner, and account replacement ends the
// conversation before a fresh preparation admits new context.
package com.fghbuild.gomode.voice

import android.util.Log
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.LocalLlmModel
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeError
import com.fghbuild.gomode.errors.userText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class LocalModelSelection(
    val languageTag: String,
    val prepareSetup: suspend () -> LocalConversationPreparation,
    val isCurrent: () -> Boolean,
    val model: LocalLlmModel,
)

internal data class PreparedLocalModel(
    val generation: Long,
    val engine: LocalLlmEngine,
    val setup: VoiceSetup,
    val lifetime: VoiceConversationLifetime,
)

internal sealed interface LocalModelState {
    data object Idle : LocalModelState

    data object AwaitingDownload : LocalModelState

    data object Preparing : LocalModelState

    data object Ready : LocalModelState

    data class Failed(
        val message: UserText,
    ) : LocalModelState
}

/** A local model failure that [text] words for the user; the message keeps its diagnostics for logs. */
internal open class LocalModelException(
    val text: UserText,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

// What the user reads when preparing the local model failed with [failure].
private fun preparationFailureText(failure: Exception): UserText =
    when (failure) {
        is LocalModelException -> failure.text
        is VoiceSetupException -> failure.text
        else -> UserText.Failure(R.string.voiceui_local_model_prepare_failed, failure.describeError())
    }

/** Prepares the selected model's engines, each created by [engineFactory], on [ioDispatcher]. */
internal class LocalModelOwner(
    private val installation: StateFlow<Map<LocalLlmModel, ModelDownloadState>>,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val engineFactory: (LocalLlmModel) -> LocalLlmEngine,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operations = Mutex()
    private val mutableState = MutableStateFlow<LocalModelState>(LocalModelState.Idle)
    val state = mutableState.asStateFlow()

    // Selection and generation are changed synchronously at the UI/auth boundary, not by late workers.
    private var selection: LocalModelSelection? = null
    private var generation = 0L
    private var closed = false
    private var preparation: Deferred<PreparedLocalModel?>? = null
    private var preparationLifetime: VoiceConversationLifetime? = null

    // Workers mutate the handle under operations. Selection changes read it only to invalidate turns.
    // Disposal failure retains the handle and prevents replacement.
    @Volatile
    private var allocated: LocalLlmEngine? = null

    @Synchronized
    fun select(next: LocalModelSelection?) {
        if (closed || selection === next) return
        selection = next
        schedule()
    }

    @Synchronized
    fun clearSelection(expected: LocalModelSelection?) {
        // An older activity's disposal/auth callback cannot invalidate a newer activity's selection.
        if (selection === expected) select(null)
    }

    @Synchronized
    fun retry() {
        if (!closed && selection != null && mutableState.value is LocalModelState.Failed) {
            schedule(reuseAllocated = true)
        }
    }

    @Synchronized
    fun modelInstalled(model: LocalLlmModel) {
        if (!closed && selection?.model == model && mutableState.value != LocalModelState.Ready) {
            // Queue after an in-flight missing-file failure as well as an already-published failure.
            schedule(reuseAllocated = true)
        }
    }

    suspend fun removeModel(
        model: LocalLlmModel,
        removeFiles: () -> Unit,
    ) {
        operations.withLock {
            try {
                if (allocated?.model == model) {
                    synchronized(this) {
                        if (selection?.model == model) {
                            preparationLifetime?.finish()
                            preparationLifetime = null
                            generation++
                            mutableState.value = LocalModelState.AwaitingDownload
                        }
                        allocated?.invalidateTurns()
                    }
                    // Native work must drain before unlinking its mapped weights.
                    allocated?.closeAndJoin()
                    allocated = null
                }
                removeFiles()
                synchronized(this) {
                    if (selection?.model == model) mutableState.value = LocalModelState.AwaitingDownload
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                // Preserve a failed native cleanup handle.
                synchronized(this) {
                    if (selection?.model == model) {
                        mutableState.value =
                            LocalModelState.Failed(userText(R.string.voiceui_local_model_unload_failed))
                    }
                }
                throw failure
            }
        }
    }

    suspend fun acquire(): PreparedLocalModel {
        while (true) {
            val pending =
                synchronized(this) {
                    check(!closed && selection?.isCurrent() == true) { "Local model service credentials are not ready" }
                    if (mutableState.value == LocalModelState.AwaitingDownload) {
                        throw LocalModelUnavailableException(checkNotNull(selection).model)
                    }
                    if (mutableState.value is LocalModelState.Failed) schedule(reuseAllocated = true)
                    checkNotNull(preparation)
                }
            val prepared =
                pending.await() ?: synchronized(this) {
                    if (pending === preparation && mutableState.value == LocalModelState.AwaitingDownload) {
                        throw LocalModelUnavailableException(checkNotNull(selection).model)
                    }
                    error("Local model selection changed")
                }
            synchronized(this) {
                requireCurrent(prepared.generation)
                if (prepared.lifetime.isCurrent) return prepared
                // Acquisition may have been canceled before a controller received the prepared handle.
                // A finished authorization cannot reuse that handle's native conversation or prefill.
                schedule(reuseAllocated = true)
            }
        }
    }

    @Synchronized
    fun restartConversation() {
        if (!closed && selection != null) schedule(reuseAllocated = true)
    }

    @Synchronized
    fun release(prepared: PreparedLocalModel) {
        // Drain and reset the conversation, retaining selected weights across ordinary voice disconnects.
        if (!closed && prepared.generation == generation) {
            schedule(reuseAllocated = true)
        }
    }

    private fun schedule(reuseAllocated: Boolean = false) {
        // Invalidate before the disposal worker can run, including selection-before-disconnect.
        preparationLifetime?.finish()
        preparationLifetime = null
        allocated?.invalidateTurns()
        val request = ++generation
        val selected = selection
        mutableState.value = if (selected == null) LocalModelState.Idle else LocalModelState.Preparing
        preparation =
            scope.async {
                operations.withLock {
                    if (!owns(request)) return@withLock null
                    var authorizedLifetime: VoiceConversationLifetime? = null
                    var retained = false
                    try {
                        val reusable = allocated?.takeIf { reuseAllocated && it.isModelLoaded }
                        if (reusable == null) {
                            allocated?.closeAndJoin()
                            allocated = null
                        }
                        if (selected == null || !selected.isCurrent() || !owns(request)) return@withLock null
                        if (installation.value[selected.model] !is ModelDownloadState.Ready) {
                            publish(request, LocalModelState.AwaitingDownload)
                            return@withLock null
                        }
                        val authorized = selected.prepareSetup()
                        authorizedLifetime = authorized.lifetime
                        val setup = authorized.setup
                        synchronized(this@LocalModelOwner) {
                            if (!selected.isCurrent() || !owns(request)) return@withLock null
                            preparationLifetime = authorized.lifetime
                        }
                        val engine =
                            try {
                                val context =
                                    EngineSessionContext(
                                        selected.languageTag,
                                        setup.systemInstruction,
                                        setup.serviceContextText,
                                        setup.tools,
                                    )
                                if (reusable != null) {
                                    reusable.resetConversation(context)
                                    reusable
                                } else {
                                    engineFactory(selected.model).also { engine ->
                                        allocated = engine
                                        engine.initialize(context)
                                    }
                                }
                            } catch (e: LinkageError) {
                                throw LocalModelException(
                                    userText(R.string.voiceui_local_model_runtime_unavailable),
                                    "Local model native runtime is unavailable",
                                    e,
                                )
                            }
                        if (!selected.isCurrent() || !owns(request)) {
                            engine.closeAndJoin()
                            allocated = null
                            return@withLock null
                        }
                        publish(request, LocalModelState.Ready)
                        PreparedLocalModel(request, engine, setup, authorized.lifetime).also { retained = true }
                    } catch (_: LocalModelUnavailableException) {
                        allocated?.closeAndJoin()
                        allocated = null
                        publish(request, LocalModelState.AwaitingDownload)
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Preparation is an actionable UI boundary.
                        try {
                            allocated?.closeAndJoin()
                            allocated = null
                        } catch (cleanupFailure: Exception) {
                            // Retain a failed disposal handle rather than allocating a replacement.
                            if (cleanupFailure !== e) e.addSuppressed(cleanupFailure)
                        }
                        publish(
                            request,
                            LocalModelState.Failed(preparationFailureText(e)),
                        )
                        throw e
                    } finally {
                        if (!retained) {
                            authorizedLifetime?.finish()
                            synchronized(this@LocalModelOwner) {
                                if (preparationLifetime === authorizedLifetime) preparationLifetime = null
                            }
                        }
                    }
                }
            }
    }

    @Synchronized
    private fun requireCurrent(request: Long) {
        if (closed || request != generation || selection?.isCurrent() != true) {
            throw VoiceMcpAuthChangedException()
        }
    }

    @Synchronized
    private fun owns(request: Long): Boolean = request == generation

    @Synchronized
    private fun publish(
        request: Long,
        next: LocalModelState,
    ) {
        if (request == generation) mutableState.value = next
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        selection = null
        schedule()
        // Never cancel a LiteRT collector: native inference outlives Flow cancellation.
        // Cancel the owned worker scope only after its serialized disposal completes.
        preparation?.invokeOnCompletion { failure ->
            if (failure != null) Log.e("LocalModelOwner", "Local model disposal failed", failure)
            scope.cancel()
        }
    }
}
