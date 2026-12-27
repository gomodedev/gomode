// Shared voice controller and buffering of service context changes and actionable alerts.
//
// Connected voice also reads gomode://notifications. The opening snapshot, repeated occurrence IDs,
// withdrawals, and expiry send nothing. Each new alert reaches the model as one "New notification:
// title: body [itemId]" line with context.update.generate: true, without inventing a user
// utterance. Native multi-server alerts carry the same server header as context. Updates wait for
// the active model, tool, and playback turn. Ending voice or replacing the authenticated scope
// stops monitoring.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.sdk.v1.Widget
import com.fghbuild.gomode.service.MODEL_CONTEXT_LIMIT
import kotlinx.coroutines.flow.StateFlow

/**
 * VoiceSessionController is the shell-facing surface of an active voice mode.
 *
 * A controller owns one session lifetime. Creating a new controller or calling
 * [connect] again replaces the previous session.
 */
internal interface VoiceSessionController {
    val state: StateFlow<VoiceState>

    /** The widget of the server this session talks to, which the glasses draw beside their clock; see widget.go. */
    val widget: StateFlow<Widget?>

    /** The list this session raises its problems into, which its creator supplies; see VoiceIssues. */
    val issues: VoiceIssues

    // Recovery preserves transcript and conversation identity. A server handoff
    // supplies the existing ID to its new controller; an ordinary start makes one.
    fun connect(
        preserveTranscript: Boolean = false,
        conversationID: String? = null,
    )

    /** disconnect ends voice without an error; reason names the caller in the log. */
    fun disconnect(reason: String)

    fun setMicrophoneMode(mode: MicrophoneMode)

    fun selectAudioDevice(deviceId: Int)

    fun clearTranscript()

    /** announce sends an actionable service alert; the model responds to it once its turn ends. */
    fun announce(text: String)

    /**
     * contextChanged reports that the conversation's service context changed. The session sends
     * VoiceConversation.contextUpdate() once the model can take it, so the diff is computed at
     * delivery.
     */
    fun contextChanged()

    /**
     * setError ends the session with [message], which [VoiceState.failure] and the CONNECTION issue carry. [detail]
     * is a remote's own text, such as a voice gateway's error, that the issue's Details shows.
     */
    fun setError(
        message: UserText,
        detail: String? = null,
    )

    /**
     * conversationChanged reports whether the VoiceConversation of the attempt that [connect] started is
     * no longer current. While the attempt waits to begin or acquire that conversation, it reports only
     * whether the conversation's owner withdrew its authority. While voice is off, it reports whether a
     * VoiceConversation that another owner began, such as an idle local model preparation, is no longer
     * current.
     */
    fun conversationChanged(): Boolean

    /** close ends the session and releases resources the controller owns. */
    fun close()
}

internal data class VoiceContextUpdate(
    val text: String,
    val generate: Boolean,
)

// Holds what reaches the model once the active turn ends. The conversation's context is diffed
// when this drains, against what the model already received, so each changed section arrives
// once, newest. Alerts keep their order after it.
internal class PendingVoiceContext(
    private val conversation: () -> VoiceConversation?,
) {
    private var contextChanged = false
    private val alerts = mutableListOf<String>()

    fun markContextChanged() {
        contextChanged = true
    }

    fun addAlert(text: String): Boolean {
        if (alerts.size >= MAX_PENDING_ALERTS) return false
        alerts.add(text)
        return true
    }

    fun isNotEmpty() = contextChanged || alerts.isNotEmpty()

    /** Whether drain() would ask the model to respond: an alert or an unrequested server switch. */
    fun announces() = alerts.isNotEmpty() || (contextChanged && conversation()?.announcesSwitch() == true)

    fun clear() {
        contextChanged = false
        alerts.clear()
    }

    /**
     * drain takes the context diff, then alerts in order while the text fits MODEL_CONTEXT_LIMIT;
     * the rest stay pending for the next drain. [announce] takes the first alert regardless, so an
     * update that requests a turn has an alert to respond to and each drain makes progress.
     */
    fun drain(announce: Boolean): VoiceContextUpdate? {
        val context = if (contextChanged) conversation()?.contextUpdate() else null
        contextChanged = false
        val texts = listOfNotNull(context?.text).toMutableList()
        var length = context?.text?.length ?: 0
        var taken = 0
        while (alerts.isNotEmpty()) {
            val next = alerts.first().length + if (texts.isEmpty()) 0 else 2
            if (length + next > MODEL_CONTEXT_LIMIT && !(announce && taken == 0)) break
            texts += alerts.removeAt(0)
            length += next
            taken++
        }
        if (texts.isEmpty()) return null
        val generate = context?.generate == true || taken > 0
        return VoiceContextUpdate(texts.joinToString("\n\n"), generate)
    }

    private companion object {
        const val MAX_PENDING_ALERTS = 64
    }
}

/**
 * endForSignInChange ends voice after the service identity changed. An active
 * session reports why; an idle one has nothing to report.
 */
internal fun VoiceSessionController.endForSignInChange() {
    if (state.value.active) endForConversationChange() else disconnect("service sign-in changed while idle")
}

/**
 * endForConversationChange ends an active session whose service identity or
 * conversation changed underneath it, with an error naming the cause.
 */
internal fun VoiceSessionController.endForConversationChange() = setError(VOICE_CONVERSATION_ENDED_ERROR)
