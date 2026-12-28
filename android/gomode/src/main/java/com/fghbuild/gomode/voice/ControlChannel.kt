// The native end of a voice gateway control WebSocket: counts messages and resumes a dropped connection.
//
// web/src/VoiceControl.ts is the browser end; both follow voicev3.SessionResume in
// voicegateway/api/v3/protocol.go. Native clients open GET /api/voicegateway/v3/voice/session with
// the transport and choice in the query, the gomode.session.v3 subprotocol, and the gateway's
// authorization headers.
package com.fghbuild.gomode.voice

import android.util.Log
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeError
import com.fghbuild.gomode.errors.httpError
import com.fghbuild.gomode.errors.userText
import com.fghbuild.voicegateway.sdk.v3.MessageEnvelope
import com.fghbuild.voicegateway.sdk.v3.MessageKind
import com.fghbuild.voicegateway.sdk.v3.SessionClose
import com.fghbuild.voicegateway.sdk.v3.SessionReady
import com.fghbuild.voicegateway.sdk.v3.SessionResume
import com.fghbuild.voicegateway.sdk.v3.SessionResumed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "GoModeVoiceControl"
private const val SESSION_PATH = "/api/voicegateway/v3/voice/session"
private const val SESSION_SUBPROTOCOL = "gomode.session.v3"

/**
 * How long a dropped connection tries to resume. The gateway keeps the session 30 s; stopping
 * earlier leaves time for the last attempt's upgrade.
 */
internal const val CONTROL_RESUME_WINDOW_MS = 25_000L

// The wait before the next resume attempt, and the bound on one attempt's upgrade and answer.
private const val CONTROL_RESUME_RETRY_MS = 1_000L
private const val CONTROL_RESUME_ATTEMPT_MS = 5_000L

// How long the gateway may take to report the final usage and close an ended session.
internal const val CONTROL_END_TIMEOUT_MS = 5_000L

// Client messages kept to send again on resume. A resume that needs older ones fails.
private const val CONTROL_OUTBOX_LIMIT = 256

// The close code of a connection that dropped without a close frame.
internal const val ABNORMAL_CLOSURE = 1006

// Any close code but 1000 and 1001 keeps the session for resume.
private const val RESUMABLE_CLOSURE = 4000

/** Close codes after which a ready session starts a new one: network and server failures. */
internal val RETRYABLE_CLOSE_CODES = setOf(1001, ABNORMAL_CLOSURE, 1011, 1012, 1013, 1014)

private val controlJson = Json { ignoreUnknownKeys = true }

internal val controlWebSocketClient: OkHttpClient by lazy {
    OkHttpClient
        .Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()
}

/** controlHeaders authorizes the upgrade: a standalone gateway takes the service's bearer and identity. */
internal fun VoiceSetup.controlHeaders(): Map<String, String> =
    buildMap {
        putAll(gatewayHeaders)
        service?.let { service ->
            put("X-Service-Kind", service.kind)
            put("X-Service-Instance", service.instanceID)
            put("X-Service-Origin", service.baseURL)
            put("Authorization", "Bearer ${service.token}")
        }
    }

/** controlSessionRequest is the native control WebSocket upgrade of a gateway session. */
internal fun controlSessionRequest(
    gatewayEndpointURL: String,
    transport: String,
    choiceID: String?,
    headers: Map<String, String>,
): Request {
    val httpURL =
        (gatewayEndpointURL.trimEnd('/') + SESSION_PATH)
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("transport", transport)
            .apply { choiceID?.let { addQueryParameter("choiceID", it) } }
            .build()
    return Request
        .Builder()
        .url(httpURL)
        .apply { headers.forEach { (name, value) -> header(name, value) } }
        .header("Sec-WebSocket-Protocol", SESSION_SUBPROTOCOL)
        .build()
}

/**
 * controlEndError words a control channel that ended without the session's close: an HTTP error the gateway
 * answered the upgrade with, a connection that got no answer, or a close.
 */
internal fun controlEndError(
    code: Int,
    failure: Throwable?,
    response: Response?,
): UserText =
    when {
        response != null && response.code >= 400 -> {
            voiceConnectionFailed(
                httpError(response.code, null, null, response.header("Retry-After"), response.header("X-Request-ID")),
            )
        }

        failure is IOException -> {
            val error = failure.describeError()
            if (error.cause == ErrorCause.NETWORK) {
                userText(R.string.voice_gateway_unreachable)
            } else {
                voiceConnectionFailed(error)
            }
        }

        code == ABNORMAL_CLOSURE -> {
            userText(R.string.voice_gateway_unreachable)
        }

        else -> {
            userText(R.string.voice_connection_closed)
        }
    }

/** Why a control channel ended: the gateway closed the session, or the connection dropped for good. */
internal enum class ControlEnd { CLOSED, LOST }

/** The events of one [ControlChannel], which each names. */
internal interface ControlEvents {
    /** The first connection opened; the session sends session.setup. */
    fun open(control: ControlChannel)

    /** A gateway message, apart from session.resumed. Each runs in its own coroutine on the channel's scope. */
    suspend fun message(
        control: ControlChannel,
        text: String,
    )

    /** The connection dropped after session.ready and the channel resumes it. */
    fun resuming(control: ControlChannel)

    /** A new connection carries the session. */
    fun resumed(control: ControlChannel)

    /**
     * The channel ended. [code] is the close code of the last connection, or [ABNORMAL_CLOSURE]
     * when none closed. [failure] and [response] describe a connection that failed.
     */
    fun ended(
        control: ControlChannel,
        end: ControlEnd,
        code: Int,
        failure: Throwable?,
        response: Response?,
    )
}

/**
 * ControlChannel carries one session's messages over its control WebSocket and replaces a dropped
 * connection.
 *
 * A connection that drops before session.ready, or that the gateway closes with status 1000 or
 * 1001, ends the channel. After session.ready, a drop starts resume: the channel opens new
 * connections through [dial] until one answers session.resume with session.resumed, then sends again
 * the messages the gateway missed. Messages sent meanwhile wait for it. Resume gives up after
 * [CONTROL_RESUME_WINDOW_MS], or when the gateway rejects it. After [end], a drop ends the channel.
 *
 * [dial] opens a connection that reports to the listener. The channel's state and [events] run on
 * [scope], whose dispatcher must be single-threaded.
 */
internal class ControlChannel(
    private val scope: CoroutineScope,
    private val dial: (WebSocketListener) -> WebSocket,
    private val events: ControlEvents,
) {
    private var socket: WebSocket? = null
    private var opened = false

    // The latest resume token, null before session.ready.
    private var token: String? = null
    private var received = 0L
    private var sent = 0L

    // The latest sent messages; the last one is message number sent.
    private val outbox = ArrayDeque<String>()

    // Ends resume, or null while a connection carries the session.
    private var resumeDeadline: Job? = null

    // Runs the next resume attempt, or bounds the current one or the wait of end().
    private var timer: Job? = null
    private var ending = false
    private var done = false

    /** Opens the first connection. */
    fun start() {
        attach(resume = false)
    }

    /**
     * Sends text, or queues it while the channel resumes. Returns false when it cannot reach the
     * gateway: before session.ready, a message needs an open connection.
     */
    fun send(text: String): Boolean {
        if (done) return false
        val current = socket
        if (current != null && opened && resumeDeadline == null) {
            // After session.ready, the close resumes and sends it again.
            if (!current.send(text) && token == null) return false
        } else if (token == null) {
            return false
        }
        sent++
        outbox.addLast(text)
        if (outbox.size > CONTROL_OUTBOX_LIMIT) outbox.removeFirst()
        return true
    }

    /**
     * Sends text only while a connection carries the session, outside the resume sequence: it is
     * neither counted nor kept for replay, as peer.playback requires. For periodic reports that a
     * later one supersedes. Returns false, dropping text, while the channel connects or resumes.
     */
    fun sendIfConnected(text: String): Boolean {
        val current = socket
        if (done || current == null || !opened || resumeDeadline != null) return false
        return current.send(text)
    }

    /** Replaces a connection that may no longer work, such as after a network change. Returns whether it resumes. */
    fun reconnect(): Boolean {
        // Before session.ready there is no token, and a drop ends the channel.
        if (token == null || done || ending || resumeDeadline != null) return false
        val current = socket
        socket = null
        current?.close(RESUMABLE_CLOSURE, "network changed")
        beginResume()
        return true
    }

    /**
     * Asks the gateway to end the session. The channel then carries its last messages until the gateway
     * closes it, for up to [CONTROL_END_TIMEOUT_MS]. Returns false when no connection carries a ready
     * session: the caller closes the channel instead.
     */
    fun end(): Boolean {
        if (token == null || ending || resumeDeadline != null) return false
        val msg = controlJson.encodeToString(SessionClose.serializer(), SessionClose(MessageKind.SessionClose))
        if (!send(msg)) return false
        ending = true
        timer =
            scope.launch {
                delay(CONTROL_END_TIMEOUT_MS)
                timer = null
                finish(ControlEnd.LOST, ABNORMAL_CLOSURE)
            }
        return true
    }

    /** Ends the session at once: status 1000 tells the gateway to close it, without its final usage. */
    fun close() {
        if (done) return
        done = true
        clearTimers()
        val current = socket
        socket = null
        current?.close(1000, null)
    }

    private fun attach(resume: Boolean) {
        val listener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    scope.launch {
                        if (socket !== webSocket) return@launch
                        opened = true
                        if (!resume) {
                            events.open(this@ControlChannel)
                            return@launch
                        }
                        val msg = SessionResume(MessageKind.SessionResume, token.orEmpty(), received)
                        webSocket.send(controlJson.encodeToString(SessionResume.serializer(), msg))
                    }
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    scope.launch { if (socket === webSocket) receive(webSocket, text) }
                }

                // OkHttp delivers the gateway's close frame only to onClosing; the answer completes it.
                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    webSocket.close(1000, null)
                    scope.launch {
                        if (socket !== webSocket) return@launch
                        socket = null
                        dropped(code, null, null)
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    scope.launch {
                        if (socket !== webSocket) return@launch
                        socket = null
                        dropped(ABNORMAL_CLOSURE, t, response)
                    }
                }
            }
        opened = false
        socket = dial(listener)
    }

    private suspend fun receive(
        current: WebSocket,
        text: String,
    ) {
        // A malformed message is counted and delivered: the session reports it.
        val kind = runCatching { controlJson.decodeFromString(MessageEnvelope.serializer(), text).kind }.getOrNull()
        if (resumeDeadline != null) {
            // The first message on a resuming connection accepts or rejects the resume.
            val accepted =
                if (kind == MessageKind.SessionResumed) {
                    runCatching { controlJson.decodeFromString(SessionResumed.serializer(), text) }.getOrNull()
                } else {
                    null
                }
            if (accepted == null) {
                Log.w(TAG, "Gateway rejected the control resume: $kind")
                finish(ControlEnd.LOST, ABNORMAL_CLOSURE)
            } else {
                resumed(current, accepted)
            }
            return
        }
        received++
        if (kind == MessageKind.SessionReady) {
            runCatching { controlJson.decodeFromString(SessionReady.serializer(), text) }
                .getOrNull()
                ?.resumeToken
                ?.takeIf { it.isNotEmpty() }
                ?.let { token = it }
        }
        events.message(this, text)
    }

    private fun resumed(
        current: WebSocket,
        msg: SessionResumed,
    ) {
        val missed = sent - msg.received
        if (missed < 0 || missed > outbox.size || msg.resumeToken.isEmpty()) {
            finish(ControlEnd.LOST, ABNORMAL_CLOSURE)
            return
        }
        token = msg.resumeToken
        clearTimers()
        for (text in outbox.takeLast(missed.toInt())) current.send(text)
        events.resumed(this)
    }

    private fun dropped(
        code: Int,
        failure: Throwable?,
        response: Response?,
    ) {
        if (done) return
        if (resumeDeadline != null) {
            retry(CONTROL_RESUME_RETRY_MS)
            return
        }
        // 1001: the gateway shuts down and its sessions with it.
        if (code == 1000 || code == 1001 || token == null || ending) {
            finish(if (code == 1000) ControlEnd.CLOSED else ControlEnd.LOST, code, failure, response)
            return
        }
        beginResume()
    }

    private fun beginResume() {
        resumeDeadline =
            scope.launch {
                delay(CONTROL_RESUME_WINDOW_MS)
                resumeDeadline = null
                finish(ControlEnd.LOST, ABNORMAL_CLOSURE)
            }
        events.resuming(this)
        retry(0)
    }

    private fun retry(delayMs: Long) {
        timer?.cancel()
        timer =
            scope.launch {
                delay(delayMs)
                timer = null
                attempt()
            }
    }

    private fun attempt() {
        if (done || resumeDeadline == null) return
        attach(resume = true)
        val current = socket
        // An upgrade or answer that stalls closes the attempt and starts the next one.
        timer =
            scope.launch {
                delay(CONTROL_RESUME_ATTEMPT_MS)
                timer = null
                if (socket === current && resumeDeadline != null) {
                    socket = null
                    current?.close(RESUMABLE_CLOSURE, "resume timed out")
                    retry(0)
                }
            }
    }

    private fun finish(
        end: ControlEnd,
        code: Int,
        failure: Throwable? = null,
        response: Response? = null,
    ) {
        if (done) return
        done = true
        clearTimers()
        val current = socket
        socket = null
        current?.close(1000, null)
        events.ended(this, end, code, failure, response)
    }

    private fun clearTimers() {
        resumeDeadline?.cancel()
        resumeDeadline = null
        timer?.cancel()
        timer = null
    }
}
