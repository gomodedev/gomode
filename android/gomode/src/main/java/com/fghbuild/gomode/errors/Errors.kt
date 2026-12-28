// Classifies a failure from its type, HTTP status, server error code, and Retry-After, never from its message.
//
// The causes mirror describeError in web/src/Errors.ts, so a failure reads alike in the browser and the native
// shell, and add the causes only the shell meets: a WebView, a certificate, or a service that Go Mode cannot use.
// Each cause words one sentence that follows the sentence naming the failed action; see UserText.Failure.
package com.fghbuild.gomode.errors

import androidx.annotation.StringRes
import com.fghbuild.gomode.R
import com.fghbuild.gomode.service.VoiceTokenException
import com.fghbuild.gomode.voice.GatewayConnectionException
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import com.fghbuild.gomode.sdk.v1.ApiException as GoModeApiException
import com.fghbuild.mcp.sdk.v1.ApiException as McpApiException
import com.fghbuild.voicegateway.sdk.v3.ApiException as VoiceGatewayApiException

/** What caused a failure, with [text] as its sentence. The causes after [UNEXPECTED] have no browser counterpart. */
enum class ErrorCause(
    @param:StringRes val text: Int,
) {
    CONFLICT(R.string.error_conflict),
    DEVICE(R.string.error_device),
    FORBIDDEN(R.string.error_forbidden),
    INVALID_RESPONSE(R.string.error_invalid_response),

    /** The phone has no network. The web words any request without an answer so, unable to tell the two apart. */
    NETWORK(R.string.error_network),
    NOT_FOUND(R.string.error_not_found),
    PERMISSION(R.string.error_permission),
    RATE_LIMITED(R.string.error_rate_limited),
    REJECTED(R.string.error_rejected),
    SERVER(R.string.error_server),
    STORAGE(R.string.error_storage),
    TIMEOUT(R.string.error_timeout),
    UNAUTHORIZED(R.string.error_unauthorized),
    UNAVAILABLE(R.string.error_unavailable),
    UNEXPECTED(R.string.error_unexpected),

    /** The user's account on the service changed while a page or voice used it. */
    ACCOUNT_CHANGED(R.string.error_account_changed),

    /** A TLS handshake or peer check failed. */
    CERTIFICATE(R.string.error_certificate),

    /** The service answered in a shape this version of Go Mode does not accept. */
    INCOMPATIBLE(R.string.error_incompatible),

    /** The saved service address is not one Go Mode can open. */
    INVALID_ADDRESS(R.string.error_invalid_address),

    /** The service advertises no voice gateway. */
    NO_VOICE(R.string.error_no_voice),

    /** The service page's renderer stopped. */
    PAGE_STOPPED(R.string.error_page_stopped),

    /** No answer while the phone has a network; NETWORK states a missing network. See ErrorDescription.onNetwork. */
    UNREACHABLE(R.string.error_unreachable),

    /** Android System WebView lacks a feature the shell needs. */
    WEBVIEW_OUTDATED(R.string.error_webview_outdated),
}

/**
 * A classified failure. [retryAfterSeconds] is the server's Retry-After wait, rounded up, or null without one.
 * [detail] is text that a collapsed Details shows: a remote's own message, or the raw failure that users running
 * their own service need to fix it; null when the cause says everything.
 */
data class ErrorDescription(
    val cause: ErrorCause,
    val detail: String? = null,
    val retryAfterSeconds: Long? = null,
) {
    /** A server that got no answer while the phone has no network states the missing network instead. */
    fun onNetwork(available: Boolean): ErrorDescription =
        if (!available && cause == ErrorCause.UNREACHABLE) copy(cause = ErrorCause.NETWORK) else this
}

// Server error codes with a cause of their own, as the voice gateway's ErrorCode names them.
private val CODE_CAUSES =
    mapOf(
        "FORBIDDEN" to ErrorCause.FORBIDDEN,
        "RATE_LIMITED" to ErrorCause.RATE_LIMITED,
        "UNAUTHORIZED" to ErrorCause.UNAUTHORIZED,
        "VOICE_BRIDGE_UNAVAILABLE" to ErrorCause.UNAVAILABLE,
    )

/** The cause of an HTTP error [status]; a known server error [code] decides first. */
internal fun httpCause(
    status: Int,
    code: String?,
): ErrorCause =
    code?.let { CODE_CAUSES[it] } ?: when (status) {
        401 -> ErrorCause.UNAUTHORIZED
        403 -> ErrorCause.FORBIDDEN
        404, 410 -> ErrorCause.NOT_FOUND
        408, 504 -> ErrorCause.TIMEOUT
        409, 412 -> ErrorCause.CONFLICT
        429 -> ErrorCause.RATE_LIMITED
        502, 503 -> ErrorCause.UNAVAILABLE
        in 500..599 -> ErrorCause.SERVER
        else -> ErrorCause.REJECTED
    }

// An HTTP error that a generated client reports; the clients share no type.
private class HttpFailure(
    val status: Int,
    val code: String?,
    val message: String?,
    val retryAfter: String?,
)

private fun Throwable.httpFailure(): HttpFailure? =
    when (this) {
        is GoModeApiException -> HttpFailure(statusCode, code, message, retryAfter)
        is McpApiException -> HttpFailure(statusCode, code, message, retryAfter)
        is VoiceGatewayApiException -> HttpFailure(statusCode, code.value, message, retryAfter)
        is GatewayConnectionException -> httpStatus?.let { HttpFailure(it, null, null, retryAfter) }
        is VoiceTokenException -> httpStatus?.let { HttpFailure(it, null, null, retryAfter) }
        else -> null
    }

/**
 * Classifies this failure and its causes by type: the first HTTP error in the chain decides with its status,
 * code, and Retry-After, then a certificate, a response that does not parse, and any other I/O failure, a timeout
 * included, as an unreachable server, as WebView reads a page load's timeout. Its detail is the server's message
 * for a client error, which may say what to change; a server failure's message names internals instead.
 */
internal fun Throwable.describeError(): ErrorDescription {
    val chain = generateSequence(this) { it.cause }.toList()
    chain.firstNotNullOfOrNull { it.httpFailure() }?.let { http ->
        val detail = http.message?.trim()?.takeIf { it.isNotEmpty() && it != http.code && http.status < 500 }
        return httpError(http.status, http.code, http.retryAfter).copy(detail = detail)
    }
    val cause =
        chain.firstNotNullOfOrNull {
            when (it) {
                is SSLHandshakeException, is SSLPeerUnverifiedException -> ErrorCause.CERTIFICATE

                // A service's answer that this build cannot parse stays so until Go Mode or the service updates.
                // TODO: Classify an HTML page, such as a captive portal's or a sign-in proxy's, apart from
                // INCOMPATIBLE with a cause that says to sign in to the network. Check it with a service behind a
                // proxy that answers its API routes with a sign-in page.
                is SerializationException -> ErrorCause.INCOMPATIBLE

                is VoiceTokenException -> ErrorCause.INVALID_RESPONSE

                is SecurityException -> ErrorCause.PERMISSION

                else -> null
            }
        } ?: if (chain.any { it is IOException }) ErrorCause.UNREACHABLE else ErrorCause.UNEXPECTED
    return ErrorDescription(cause)
}

/** Classifies a failure of the phone's storage, such as a settings write, where any I/O failure is the storage's. */
internal fun Throwable.describeStorageError(): ErrorDescription = describeLocalError(ErrorCause.STORAGE)

/** Classifies a failure of the phone's hardware, such as its microphone or glasses, where I/O failures are its own. */
internal fun Throwable.describeDeviceError(): ErrorDescription = describeLocalError(ErrorCause.DEVICE)

private fun Throwable.describeLocalError(io: ErrorCause): ErrorDescription =
    if (generateSequence(this) { it.cause }.any { it is IOException }) ErrorDescription(io) else describeError()

/**
 * Classifies a failed request to a service or its voice gateway, keeping the raw failure as detail: users who run
 * their own service need the address, port, and timeout it names. Logcat keeps it too.
 */
internal fun Throwable.describeServiceFailure(): ErrorDescription {
    val described = describeError()
    val raw =
        generateSequence(this) { it.cause }
            .mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .joinToString(" ")
            .ifEmpty { javaClass.simpleName }
    return described.copy(detail = described.detail ?: raw)
}

/** An HTTP error [status] with the server's error [code] and raw [retryAfter] header, without detail. */
internal fun httpError(
    status: Int,
    code: String?,
    retryAfter: String?,
): ErrorDescription =
    ErrorDescription(
        httpCause(status, code),
        retryAfterSeconds = retryAfterMs(retryAfter, Instant.now())?.let { it / 1_000 + if (it % 1_000 > 0) 1 else 0 },
    )

/** The Retry-After of the first HTTP error in this failure's causes, as milliseconds from [now]. */
internal fun Throwable.retryAfterMs(now: Instant): Long? =
    generateSequence(
        this,
    ) { it.cause }.firstNotNullOfOrNull { it.httpFailure() }?.let { retryAfterMs(it.retryAfter, now) }

/**
 * A Retry-After [value] of delay seconds or an HTTP date, as milliseconds from [now]; null when absent, invalid, or
 * past.
 */
internal fun retryAfterMs(
    value: String?,
    now: Instant,
): Long? {
    val trimmed = value?.trim() ?: return null
    if (trimmed.isNotEmpty() && trimmed.all { it in '0'..'9' }) {
        return trimmed.toLongOrNull()?.takeIf { it <= Long.MAX_VALUE / 1_000 }?.times(1_000) ?: Long.MAX_VALUE
    }
    val at =
        try {
            ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        } catch (_: DateTimeParseException) {
            return null
        }
    return Duration.between(now, at).toMillis().takeIf { it > 0 }
}

// TODO: Offer Retry for CERTIFICATE and INCOMPATIBLE: the service's owner can renew a certificate or update the
// service without any change on the phone, and today only a restart or a Settings change loads it again.

/**
 * Whether a retry of a service request that failed this way can succeed with no change in Go Mode: the server may
 * come up, recover, or let the user sign in again. The other causes clear only after a change elsewhere: the network
 * returns (Go Mode then retries by itself), the address or service changes in Settings, or Go Mode, the service, or
 * Android System WebView updates.
 */
internal val ErrorCause.retry: Boolean
    get() =
        when (this) {
            ErrorCause.CERTIFICATE,
            ErrorCause.INCOMPATIBLE,
            ErrorCause.INVALID_ADDRESS,
            ErrorCause.NETWORK,
            ErrorCause.NO_VOICE,
            ErrorCause.PERMISSION,
            ErrorCause.WEBVIEW_OUTDATED,
            -> false

            else -> true
        }

/** Whether the failure may clear with no change in Settings or an update: a retry, or the network returning. */
internal val ErrorCause.recovers: Boolean get() = retry || this == ErrorCause.NETWORK
