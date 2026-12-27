// Maps a service failure to one short cause the shell states, and keeps its raw detail for Details and logcat.
//
// Each cause names what the user can act on, and [FailureCause.retry] says whether a Retry can succeed without a
// change in Go Mode: the service may come up, recover, or let the user sign in again. A cause without Retry clears
// only after a change elsewhere: the network returns (Go Mode then retries by itself), the address or service changes
// in Settings, or Go Mode, the service, or Android System WebView updates. Classifiers read the failure's type, never
// its message; the message is the detail that users running their own service need to fix it.
package com.fghbuild.gomode.service

import com.fghbuild.gomode.voice.GatewayConnectionException
import kotlinx.serialization.SerializationException
import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

internal enum class FailureCause(
    val summary: String,
    val retry: Boolean,
) {
    ACCOUNT_CHANGED("Your account on this service changed.", retry = true),
    CERTIFICATE("The service's certificate is not trusted.", retry = false),
    INCOMPATIBLE("This service does not work with this version of Go Mode.", retry = false),
    INVALID_ADDRESS("The service address is not valid.", retry = false),
    NO_NETWORK("No network connection.", retry = false),
    NO_VOICE("This service offers no voice.", retry = false),
    PAGE_STOPPED("The service page stopped.", retry = true),
    SERVICE_ERROR("The service answered with an error.", retry = true),
    UNREACHABLE("Can't reach the service.", retry = true),
    WEBVIEW_OUTDATED("Update Android System WebView to open this service.", retry = false),
    ;

    /** Whether the failure may clear with no change in Settings or an update: a retry, or the network returning. */
    val recovers: Boolean get() = retry || this == NO_NETWORK
}

/** A failure's cause, and the raw [detail] that Details shows, or null when the cause says everything. */
internal data class ServiceFailure(
    val cause: FailureCause,
    val detail: String? = null,
) {
    /** A service that cannot be reached while the phone has no network shows the missing network instead. */
    fun onNetwork(available: Boolean): ServiceFailure =
        if (!available && cause == FailureCause.UNREACHABLE) copy(cause = FailureCause.NO_NETWORK) else this
}

/**
 * Classifies a failed request to a service or its voice gateway: a status the gateway answered with or any other
 * answer is an error, a response that does not parse is incompatible, a TLS handshake or peer check that failed is a
 * certificate problem, and any other I/O failure got no answer. Callers classify an invalid address themselves, since
 * an IllegalArgumentException elsewhere means other things.
 */
internal fun Throwable.toServiceFailure(): ServiceFailure {
    // The voice gateway's client reports its HTTP status and a network failure alike as an IOException; a network
    // failure wraps the I/O failure that names the address.
    if (this is GatewayConnectionException) {
        if (httpStatus != null) return ServiceFailure(FailureCause.SERVICE_ERROR, message)
        val network = cause?.toServiceFailure()
        return ServiceFailure(
            network?.cause ?: FailureCause.UNREACHABLE,
            listOfNotNull(message, network?.detail).joinToString(" "),
        )
    }
    val cause =
        when (this) {
            is SerializationException -> FailureCause.INCOMPATIBLE
            is SSLHandshakeException, is SSLPeerUnverifiedException -> FailureCause.CERTIFICATE
            is IOException -> FailureCause.UNREACHABLE
            else -> FailureCause.SERVICE_ERROR
        }
    return ServiceFailure(cause, message ?: javaClass.simpleName)
}
