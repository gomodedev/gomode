// Joins a voice session to its VoiceConversation: attempts, tool dispatch, pending context, and teardown.
package com.fghbuild.gomode.voice

import android.util.Log
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeError
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.sdk.v1.Widget
import com.fghbuild.voicegateway.sdk.v3.ToolCall
import com.fghbuild.voicegateway.sdk.v3.TurnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * ConversationVoiceSession owns what DeviceVoiceSession and VoiceSession share about the
 * VoiceConversation they join; each subclass owns its transport.
 *
 * Role: while voice is off the session never finishes [conversation] or ends itself because of it;
 * LocalModelOwner may have begun it for a prepared local model, and [conversationChanged] only reports
 * whether that conversation is no longer current. From connect until voice ends, the session ends it with
 * voice. Its currency checks apply once the attempt holds it, after begin() for the gateway or once
 * LocalModelOwner.acquire returns, which may wait for a model load. Until then, service alerts and context
 * changes stay pending, and [conversationChanged] reports only a lost authority. Disconnect and setError
 * finish the conversation once.
 *
 * Attempts: each connect starts an attempt; a callback acts only while its attempt owns the session,
 * and starting another cancels the tool work of earlier ones. Gateway tool calls of the current attempt
 * hold back context updates until they end or tool.cancel stops them.
 *
 * Audio devices: once a Bluetooth voice device or the glasses' microphone was there for voice, the
 * disconnection of the last one ends voice, so a conversation never moves to the phone's speaker by itself;
 * see [followAudioDevices].
 */
internal abstract class ConversationVoiceSession(
    protected val settingsRepository: SettingsRepository,
    protected val conversation: VoiceConversation,
    protected val languageTag: String,
    final override val issues: VoiceIssues,
    protected val callController: VoiceCallController,
    // The store the notification tools read and dismiss from.
    phoneNotifications: PhoneNotifications,
    // Runs before switch_server changes the active server.
    private val beforeServerSwitch: suspend () -> Unit,
    private val logTag: String,
) : VoiceSessionController {
    protected val voiceState = MutableStateFlow(VoiceState())
    final override val state: StateFlow<VoiceState> = voiceState.asStateFlow()
    final override val widget: StateFlow<Widget?> = conversation.widget

    // The client-owned identity every model session of one conversation sends.
    protected var conversationID = UUID.randomUUID().toString()

    private var role = Role.NONE

    /** The VoiceConversation once the attempt holds it; null while voice is off or joining. */
    protected val joinedConversation: VoiceConversation?
        get() = conversation.takeIf { role == Role.JOINED }

    private val attemptGeneration = AtomicLong()
    private var toolWork = SupervisorJob()
    private val pendingGatewayTools = mutableMapOf<Long, Int>()

    // The gateway tool calls in flight, by call ID, that tool.cancel can stop.
    private val gatewayToolCalls = mutableMapOf<String, Job>()

    // The notification tools of this session's conversation, with the IDs its reads returned.
    private val notifications = ConversationNotifications(phoneNotifications)

    /** Context and alerts waiting for the model to take them; see [flushPendingNotifications]. */
    protected val pendingNotifications = PendingVoiceContext { joinedConversation?.takeIf { it.isCurrent() } }

    /** Marks that connect started; teardown now finishes [conversation]. */
    protected fun startJoining() {
        role = Role.JOINING
    }

    /** Marks that the attempt holds [conversation]; its currency checks now apply. */
    protected fun finishJoining() {
        role = Role.JOINED
    }

    private fun leaveConversation() {
        if (role != Role.NONE) conversation.finish()
        role = Role.NONE
    }

    final override fun conversationChanged() =
        when (role) {
            Role.NONE -> conversation.state.value != null && !conversation.isCurrent()
            Role.JOINING -> !conversation.hasAuthority()
            Role.JOINED -> !conversation.isCurrent()
        }

    /** Ends the session when the conversation it joined changed, and reports whether it did. */
    protected fun endIfConversationChanged(): Boolean {
        if (role == Role.NONE || !conversationChanged()) return false
        endForConversationChange()
        return true
    }

    protected val currentAttempt: Long
        get() = attemptGeneration.get()

    /** Starts an attempt: earlier ones stop owning the session and their tool work is cancelled. */
    protected fun nextAttempt(): Long {
        val attempt = attemptGeneration.incrementAndGet()
        toolWork.cancel()
        toolWork = SupervisorJob()
        return attempt
    }

    protected open fun ownsAttempt(attempt: Long): Boolean = attemptGeneration.get() == attempt

    /** Fails [attempt], while it still owns the session, when Android refuses its microphone foreground. */
    protected fun microphoneRefused(attempt: Long): () -> Unit =
        { if (ownsAttempt(attempt)) setError(MICROPHONE_REFUSED) }

    /** Runs [block] as tool work of the current attempt, which the next attempt cancels. */
    protected suspend fun <T> asToolWork(block: suspend () -> T): T =
        coroutineScope {
            val invocation = currentCoroutineContext().job
            val cancellation = toolWork.invokeOnCompletion { invocation.cancel() }
            try {
                block()
            } finally {
                cancellation.dispose()
            }
        }

    /**
     * Runs gateway tool call [id] of [attempt] as tool work, then [afterEach] if the attempt still owns the
     * session. [afterEach] learns whether [cancelGatewayTool] stopped the call, which then sent no result.
     */
    protected suspend fun runGatewayTool(
        attempt: Long,
        id: String,
        afterEach: (cancelled: Boolean) -> Unit,
        dispatch: suspend () -> Unit,
    ) {
        if (!ownsAttempt(attempt)) return
        asToolWork {
            val call = currentCoroutineContext().job
            gatewayToolCalls[id] = call
            pendingGatewayTools[attempt] = (pendingGatewayTools[attempt] ?: 0) + 1
            try {
                dispatch()
            } finally {
                // cancelGatewayTool removes the call it stops.
                val cancelled = gatewayToolCalls[id] !== call
                if (!cancelled) gatewayToolCalls.remove(id)
                val pending = (pendingGatewayTools[attempt] ?: 1) - 1
                if (pending == 0) pendingGatewayTools.remove(attempt) else pendingGatewayTools[attempt] = pending
                if (ownsAttempt(attempt)) afterEach(cancelled)
            }
        }
    }

    /**
     * Stops gateway tool call [id] for tool.cancel: its coroutine is cancelled, which cancels its MCP HTTP
     * request or frontend invocation, and it sends no result. The gateway drops one that still arrives.
     */
    protected fun cancelGatewayTool(id: String) {
        val call = gatewayToolCalls.remove(id) ?: return
        voiceState.update { it.copy(activeTool = null) }
        call.cancel()
    }

    protected fun gatewayToolPending(attempt: Long = currentAttempt) = pendingGatewayTools.containsKey(attempt)

    protected sealed interface ToolOutcome {
        /** The tool's result; [native] when a native voice tool produced it. */
        data class Result(
            val result: JsonElement,
            val native: Boolean,
        ) : ToolOutcome

        /** The tool threw: [message] tells the model, and [error] words the failure for the user. */
        data class Failed(
            val message: String,
            val error: ErrorDescription,
        ) : ToolOutcome

        /** The call's attempt or turn ended; nothing reaches the model. */
        data object Stale : ToolOutcome

        /** The conversation changed and the session ended. */
        data object Ended : ToolOutcome
    }

    /**
     * Dispatches [call] to the native voice tools, then to [conversation], while [isCurrent] holds.
     * A conversation that changed ends the session.
     */
    protected suspend fun runTool(
        call: ToolCall,
        isCurrent: () -> Boolean,
    ): ToolOutcome {
        if (!isCurrent()) return ToolOutcome.Stale
        if (endIfConversationChanged()) return ToolOutcome.Ended
        val name = call.name
        // Pin this call to its conversation before native/frontend dispatch can suspend.
        val sessionID = conversationID
        try {
            voiceState.update { it.withToolCall(name) }
            val native =
                executeNativeVoiceTool(
                    name,
                    call.args,
                    settingsRepository,
                    notifications,
                    sessionID,
                    switchServer = ::switchServer,
                    onMute = ::muteNextUtterance,
                    onDisconnect = { disconnect("assistant hang_up tool") },
                )
            if (native != null) {
                if (!isCurrent()) return ToolOutcome.Stale
                voiceState.update { it.copy(activeTool = null) }
                return ToolOutcome.Result(native, native = true)
            }
            val args = call.args as? JsonObject ?: JsonObject(emptyMap())
            val result = conversation.execute(name, args, sessionID, languageTag, isCurrent)
            if (!isCurrent()) return ToolOutcome.Stale
            voiceState.update { it.copy(activeTool = null).withUserContent(result?.userContent, result?.input) }
            return ToolOutcome.Result(result?.structuredContent ?: errorJson("Unknown catalog tool"), native = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isCurrent()) return ToolOutcome.Stale
            if (e is VoiceSetupException || e is VoiceMcpAuthChangedException) {
                Log.i(logTag, "Conversation identity changed during tool call", e)
                endForConversationChange()
                return ToolOutcome.Ended
            }
            if (endIfConversationChanged()) return ToolOutcome.Ended
            voiceState.update { it.copy(activeTool = null) }
            val message = e.message ?: "Unknown error"
            Log.e(logTag, "Tool $name threw: $message", e)
            return ToolOutcome.Failed(message, e.describeError())
        }
    }

    private suspend fun switchServer(
        id: String,
        handoff: String?,
    ) {
        beforeServerSwitch()
        conversation.switchTo(id, handoff)
    }

    /** Ignores the next utterance, for the mute tool. */
    protected abstract fun muteNextUtterance()

    final override fun announce(text: String) {
        if (voiceState.value.failure != null) return
        if (!pendingNotifications.addAlert(text)) {
            setError(userText(R.string.voice_too_many_alerts))
            return
        }
        flushPendingNotifications()
    }

    final override fun contextChanged() {
        if (voiceState.value.failure != null) return
        listOverdueServer()
        pendingNotifications.markContextChanged()
        flushPendingNotifications()
    }

    // Lists the server the model switched to that missed its deadline, while it stays the unready active one.
    private fun listOverdueServer() {
        val label = joinedConversation?.overdueServer()
        if (label == null) {
            issues.resolve(VoiceIssueKey.SERVER_NOT_READY)
            return
        }
        val message = serverNotReadyMessage(label)
        if (issues.state.value.message(VoiceIssueKey.SERVER_NOT_READY) != message) {
            issues.raise(VoiceIssueKey.SERVER_NOT_READY, message)
        }
    }

    /**
     * Delivers pending context once the model can take it. A model session that declared another server's
     * tools is replaced first; the replacement takes what stays pending.
     * [allowResponse] false delivers alerts as context when a user utterance about to be sent already
     * requests the next response.
     */
    protected fun flushPendingNotifications(allowResponse: Boolean = true) {
        if (endIfConversationChanged() || contextUpdateBlocked()) return
        if (joinedConversation?.needsModelRestart() == true) {
            restartModelSession()
            return
        }
        deliverPendingContext(allowResponse)
    }

    /** Whether the active model, tool, playback, or user turn holds pending context back. */
    protected abstract fun contextUpdateBlocked(): Boolean

    /** Starts a new model session that declares the active server's tools and hears withSwitchContext(). */
    protected abstract fun restartModelSession()

    /** Sends what [pendingNotifications] holds to the model. */
    protected abstract fun deliverPendingContext(allowResponse: Boolean)

    /** The process's voice source, whose choice lasts for one call: either end returns it to automatic. */
    protected abstract val audioInput: VoiceAudioInput

    /**
     * Ends voice when its last hands-free device disconnects, until cancelled. While the other one stays, voice
     * moves to it. A pick of the phone keeps voice there, and so does taking the glasses off, until they
     * disconnect. Glasses count once they offered their microphone while voice was on.
     */
    protected suspend fun followAudioDevices() {
        var hadBluetooth = false
        var hadGlasses = false
        combine(audioInput.bluetooth, audioInput.streamConnected, audioInput.offered, ::Triple)
            .collect { (bluetooth, glasses, stream) ->
                val lostBluetooth = hadBluetooth && !bluetooth
                val lostGlasses = hadGlasses && !glasses
                hadBluetooth = bluetooth
                hadGlasses = glasses && (stream != null || (hadGlasses && role != Role.NONE))
                if (role == Role.NONE || audioInput.phoneChosen) return@collect
                when {
                    lostGlasses && bluetooth -> routeToBluetooth()
                    stream != null -> Unit
                    lostBluetooth -> setError(VOICE_BLUETOOTH_LOST_ERROR)
                    lostGlasses -> setError(VOICE_GLASSES_LOST_ERROR)
                }
            }
    }

    // The route can still be the speaker that the user picked before the glasses.
    private fun routeToBluetooth() {
        val audio = voiceState.value
        val devices = audio.availableDevices.filter { it.bluetooth }
        if (devices.none { it.id == audio.selectedDeviceId }) devices.firstOrNull()?.let { selectAudioDevice(it.id) }
    }

    final override fun setError(
        message: UserText,
        detail: String?,
    ) {
        issues.resolve(VoiceIssueKey.AUDIO_ROUTE, VoiceIssueKey.GATEWAY, VoiceIssueKey.SERVER_NOT_READY)
        issues.raise(VoiceIssueKey.CONNECTION, message, detail = detail)
        leaveConversation()
        Log.e(logTag, "setError: $message${detail?.let { " ($it)" }.orEmpty()}")
        stopAfterFailure()
        audioInput.choose(VoiceAudioChoice.AUTOMATIC)
        voiceState.update {
            it.copy(
                connectStatus = null,
                connected = false,
                listening = false,
                speaking = false,
                turnState = TurnState.Idle,
                activeTool = null,
                failure = message,
            )
        }
    }

    final override fun disconnect(reason: String) {
        Log.i(logTag, "Voice ended: $reason")
        leaveConversation()
        stopAfterDisconnect()
        audioInput.choose(VoiceAudioChoice.AUTOMATIC)
        // Preserve transcript so the user can review it after disconnecting. The failure stays
        // until the next attempt starts, whatever ends the session; its issue stays listed.
        issues.resolve(VoiceIssueKey.AUDIO_ROUTE, VoiceIssueKey.GATEWAY, VoiceIssueKey.SERVER_NOT_READY)
        val ended = voiceState.value
        voiceState.value =
            VoiceState(
                failure = ended.failure,
                usage = ended.usage,
                toolHistory = ended.toolHistory,
                transcript = ended.transcript.map { it.copy(final = true) },
            ).withCallAudio(callController.audioState.value)
    }

    /** Stops the transport and the attempt after a failure; the failure state follows. */
    protected abstract fun stopAfterFailure()

    /**
     * Stops the transport and the attempt and resets what recovery keeps; the idle state follows, with the
     * transcript's entries made final.
     */
    protected abstract fun stopAfterDisconnect()

    private enum class Role { NONE, JOINING, JOINED }
}
