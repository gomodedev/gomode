// Tests that describeError classifies failures by type, status, code, and Retry-After, not message, and keeps Details.
package com.fghbuild.gomode.errors

import com.fghbuild.gomode.service.VoiceTokenException
import com.fghbuild.gomode.voice.gatewayNetworkError
import com.fghbuild.voicegateway.sdk.v3.ErrorCode
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import com.fghbuild.gomode.sdk.v1.ApiException as GoModeApiException
import com.fghbuild.mcp.sdk.v1.ApiException as McpApiException
import com.fghbuild.voicegateway.sdk.v3.ApiException as VoiceGatewayApiException

class ErrorsTest {
    private val now = Instant.parse("2026-12-27T12:00:00Z")

    @Test
    fun failuresWithoutAnAnswerReadAsTheNetworkTimeoutsIncluded() {
        for (failure in listOf(
            UnknownHostException("gomode.invalid"),
            ConnectException("refused"),
            IOException("reset"),
            SocketTimeoutException("read timed out"),
            IllegalStateException("wrapped", SocketTimeoutException("connect timed out")),
        )) {
            assertEquals(ErrorDescription(ErrorCause.NETWORK), failure.describeError())
        }
    }

    @Test
    fun aRejectedCertificateReadsAsTheCertificate() {
        assertEquals(ErrorCause.CERTIFICATE, SSLHandshakeException("bad cert").describeError().cause)
        assertEquals(ErrorCause.CERTIFICATE, SSLPeerUnverifiedException("no peer").describeError().cause)
    }

    @Test
    fun anUnparsableAnswerIsIncompatibleAndAnythingElseIsUnexpectedWithItsNameAndMessage() {
        assertEquals(ErrorCause.INCOMPATIBLE, SerializationException("bad json").describeError().cause)
        assertEquals(ErrorCause.INCOMPATIBLE, IOException("fetch", SerializationException("bad")).describeError().cause)
        assertEquals(ErrorCause.PERMISSION, SecurityException("denied").describeError().cause)
        assertEquals(
            ErrorDescription(ErrorCause.UNEXPECTED, "IllegalStateException: Bearer secret"),
            IllegalStateException("Bearer secret").describeError(),
        )
        assertEquals(ErrorDescription(ErrorCause.UNEXPECTED), IllegalStateException(" ").describeError())
    }

    @Test
    fun httpStatusesMapAsTheBrowserMapsThem() {
        val expected =
            mapOf(
                400 to ErrorCause.REJECTED,
                401 to ErrorCause.UNAUTHORIZED,
                403 to ErrorCause.FORBIDDEN,
                404 to ErrorCause.NOT_FOUND,
                408 to ErrorCause.TIMEOUT,
                409 to ErrorCause.CONFLICT,
                410 to ErrorCause.NOT_FOUND,
                412 to ErrorCause.CONFLICT,
                413 to ErrorCause.TOO_LARGE,
                429 to ErrorCause.RATE_LIMITED,
                500 to ErrorCause.SERVER,
                502 to ErrorCause.UNAVAILABLE,
                503 to ErrorCause.UNAVAILABLE,
                504 to ErrorCause.TIMEOUT,
            )
        for ((status, cause) in expected) {
            assertEquals("HTTP $status", cause, GoModeApiException(status, "UNKNOWN", "").describeError().cause)
        }
    }

    @Test
    fun aKnownServerCodeDecidesBeforeTheStatus() {
        assertEquals(
            ErrorCause.UNAVAILABLE,
            McpApiException(500, "VOICE_BRIDGE_UNAVAILABLE", "bridge down").describeError().cause,
        )
        assertEquals(
            ErrorCause.RATE_LIMITED,
            VoiceGatewayApiException(400, ErrorCode.RateLimited, "slow down").describeError().cause,
        )
    }

    @Test
    fun retryAfterRoundsUpToWholeSecondsAndAtLeastOne() {
        for ((header, seconds) in listOf("7" to 7L, "0" to 1L, "Sun, 27 Dec 2026 12:01:30 GMT" to 90L)) {
            assertEquals(header, seconds, retryAfterSeconds(header, now))
        }
        assertEquals(1L, retryAfterSeconds("Sun, 27 Dec 2026 12:00:00 GMT", now.minusMillis(1)))
        // A past date asks for no wait; the browser words it as the shortest one, and so does Android.
        assertEquals(1L, retryAfterSeconds("Sun, 27 Dec 2026 11:00:00 GMT", now))
        assertNull(retryAfterSeconds("soon", now))
        assertEquals(
            7L,
            McpApiException(429, "UNKNOWN", "", retryAfter = "7").describeError().server?.retryAfterSeconds,
        )
    }

    @Test
    fun retryAfterReadsDelaySecondsOrAFutureHttpDate() {
        assertEquals(7_000L, retryAfterMs(" 7 ", now))
        assertEquals(90_000L, retryAfterMs("Sun, 27 Dec 2026 12:01:30 GMT", now))
        assertNull(retryAfterMs("Sun, 27 Dec 2026 11:00:00 GMT", now))
        assertNull(retryAfterMs("soon", now))
        assertNull(retryAfterMs(null, now))
    }

    @Test
    fun aServerAnswerKeepsItsCodeMessageAndRequestIdButNotABodyOutsideTheErrorModel() {
        assertEquals(
            ServerFailure(500, "INTERNAL", "nil pointer at handler.go:12", "req-1"),
            GoModeApiException(500, "INTERNAL", "nil pointer at handler.go:12", requestId = "req-1")
                .describeError()
                .server,
        )
        assertEquals(
            ServerFailure(404, "NOT_FOUND"),
            GoModeApiException(404, "NOT_FOUND", "NOT_FOUND").describeError().server,
        )
        assertEquals(
            ServerFailure(502, requestId = "req-2"),
            VoiceGatewayApiException(502, ErrorCode.Other("UNKNOWN"), "<html>token=secret</html>", requestId = "req-2")
                .describeError()
                .server,
        )
    }

    @Test
    fun aHostsVoiceTokenAnswerKeepsItsStatusRetryAfterAndRequestId() {
        val busy = VoiceTokenException("Voice token request failed: HTTP 429", 429, "3", "req-3")
        assertEquals(
            ErrorDescription(ErrorCause.RATE_LIMITED, server = ServerFailure(429, null, null, "req-3", 3)),
            busy.describeError(),
        )
        assertEquals(ErrorCause.INVALID_RESPONSE, VoiceTokenException("empty").describeError().cause)
    }

    @Test
    fun aGatewayRequestWithoutAnAnswerKeepsItsCause() {
        val refused = gatewayNetworkError(ConnectException("refused"))
        assertEquals(ErrorCause.NETWORK, refused.describeError().cause)
        val handshake = gatewayNetworkError(SSLHandshakeException("bad"))
        assertEquals(ErrorCause.CERTIFICATE, handshake.describeError().cause)
    }

    @Test
    fun aServiceFailureWithoutAnAnswerKeepsTheRawChainAsDetailForSelfHosters() {
        val refused = gatewayNetworkError(ConnectException("refused"))
        assertEquals(
            ErrorDescription(ErrorCause.NETWORK, "Voice gateway unreachable. refused"),
            refused.describeServiceFailure(),
        )
        val answered = IllegalStateException("Service settings request failed", GoModeApiException(503, "UNKNOWN", ""))
        assertEquals(
            ErrorDescription(ErrorCause.UNAVAILABLE, server = ServerFailure(503)),
            answered.describeServiceFailure(),
        )
    }

    @Test
    fun anUnansweredServerWithoutANetworkStatesThePhoneIsOffline() {
        val unanswered = ErrorDescription(ErrorCause.NETWORK)
        assertEquals(unanswered, unanswered.onNetwork(available = true))
        assertEquals(ErrorCause.OFFLINE, unanswered.onNetwork(available = false).cause)
        assertEquals(ErrorCause.SERVER, ErrorDescription(ErrorCause.SERVER).onNetwork(available = false).cause)
    }

    @Test
    fun localIOFailuresAreTheStoragesOrTheDevicesAndOtherFailuresClassifyAsUsual() {
        val disk = IllegalStateException(IOException("disk full"))
        assertEquals(ErrorDescription(ErrorCause.STORAGE), disk.describeStorageError())
        assertEquals(ErrorDescription(ErrorCause.DEVICE), disk.describeDeviceError())
        assertEquals(ErrorCause.PERMISSION, SecurityException("denied").describeDeviceError().cause)
    }
}
