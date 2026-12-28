// Fixed voice problems as UserText, so the shared constants that sessions and voice calls compare stay one value.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.service.boundedModelText

internal val VOICE_CALL_PREEMPTED_ERROR = userText(R.string.voice_ended_call)
internal val VOICE_CONVERSATION_ENDED_ERROR = userText(R.string.voice_ended_sign_in)
internal val VOICE_AUDIO_FOCUS_LOST_ERROR = userText(R.string.voice_ended_audio_focus)
internal val VOICE_BLUETOOTH_LOST_ERROR = userText(R.string.voice_ended_bluetooth)
internal val VOICE_GLASSES_LOST_ERROR = userText(R.string.voice_ended_glasses)
internal val VOICE_MESSAGE_DELIVERY_ERROR = userText(R.string.voice_message_delivery_failed)
internal val VOICE_TOOL_RESULT_DELIVERY_ERROR = userText(R.string.voice_tool_result_delivery_failed)
internal val RECOVERY_EXHAUSTED_ERROR = userText(R.string.voice_connection_lost)
internal val FRONTEND_NOT_READY = userText(R.string.voice_setup_frontend_not_ready)
internal val MICROPHONE_REFUSED = userText(R.string.voice_microphone_refused)
internal val VOICE_SETTINGS_CHANGED = userText(R.string.voice_setup_settings_changed)

/** "The voice gateway reported a problem.", with the gateway's own [message] as the Details' text. */
internal fun gatewayReported(message: String): UserText =
    UserText.Failure(R.string.voice_gateway_reported, ErrorDescription(ErrorCause.REMOTE, message))

/** "Voice connection failed." followed by [error]'s cause. */
internal fun voiceConnectionFailed(error: ErrorDescription): UserText =
    UserText.Failure(R.string.voice_connection_failed, error)

// A saved server label is user text of any length; past this, the label is cut so the problem list, which cuts
// at 160 characters, and the glasses still show why.
private const val NOT_READY_LABEL_CHARS = 48

/** The problem listed when the server [label] that the model switched to does not become ready. */
internal fun serverNotReadyMessage(label: String): UserText {
    val shown =
        if (label.length <= NOT_READY_LABEL_CHARS) {
            label
        } else {
            "${label.boundedModelText(NOT_READY_LABEL_CHARS - 1).trimEnd()}…"
        }
    return userText(R.string.voice_server_not_ready, shown)
}
