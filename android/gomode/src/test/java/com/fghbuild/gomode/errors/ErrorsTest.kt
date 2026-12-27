// Tests that describeError classifies each failure family by type, status, code, and Retry-After, never by message.
package com.fghbuild.gomode.errors

import com.fghbuild.gomode.voice.GatewayConnectionException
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

class ErrorsTest {
    private val now = Instant.parse("2026-12-27T12:00:00Z")

    @Test
    fun failuresWithoutAnAnswerReadAsAnUnreachableServerTimeoutsIncluded() {
        for (failure in listOf(
            UnknownHostException("gomode.invalid"),
            ConnectException("refused"),
            IOException("reset"),
            SocketTimeoutException("read timed out"),
            IllegalStateException("wrapped", SocketTimeoutException("connect timed out")),
        )) {
            assertEquals(ErrorDescription(ErrorCause.UNREACHABLE), failure.describeError())
        }
    }

    @Test
    fun aRejectedCertificateReadsAsTheCertificate() {
        assertEquals(ErrorCause.CERTIFICATE, SSLHandshakeException("bad cert").describeError().cause)
        assertEquals(ErrorCause.CERTIFICATE, SSLPeerUnverifiedException("no peer").describeError().cause)
    }

    @Test
    fun anUnparsableAnswerIsIncompatibleAndAnythingElseIsUnexpected() {
        assertEquals(ErrorCause.INCOMPATIBLE, SerializationException("bad json").describeError().cause)
        assertEquals(ErrorCause.INCOMPATIBLE, IOException("fetch", SerializationException("bad")).describeError().cause)
        assertEquals(ErrorCause.PERMISSION, SecurityException("denied").describeError().cause)
        assertEquals(ErrorDescription(ErrorCause.UNEXPECTED), IllegalStateException("Bearer secret").describeError())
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
            McpApiException(400, "RATE_LIMITED", "slow down").describeError().cause,
        )
    }

    @Test
    fun retryAfterRoundsUpToWholeSeconds() {
        assertEquals(7L, McpApiException(429, "UNKNOWN", "", retryAfter = "7").describeError().retryAfterSeconds)
        assertNull(McpApiException(429, "UNKNOWN", "", retryAfter = "soon").describeError().retryAfterSeconds)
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
    fun aClientErrorKeepsTheServersMessageAsDetailAndAServerErrorDoesNot() {
        assertEquals(
            "Choose another voice.",
            GoModeApiException(400, "BAD_VOICE", "Choose another voice.").describeError().detail,
        )
        assertNull(GoModeApiException(500, "INTERNAL", "nil pointer at handler.go:12").describeError().detail)
        assertNull(GoModeApiException(404, "NOT_FOUND", "NOT_FOUND").describeError().detail)
    }

    @Test
    fun theVoiceGatewaysStatusAndRetryAfterSurviveItsIOException() {
        val busy =
            GatewayConnectionException("Voice gateway busy (HTTP 429).", true, httpStatus = 429, retryAfter = "3")
        assertEquals(ErrorDescription(ErrorCause.RATE_LIMITED, retryAfterSeconds = 3), busy.describeError())
        val refused = GatewayConnectionException("Voice gateway unreachable.", true, ConnectException("refused"))
        assertEquals(ErrorCause.UNREACHABLE, refused.describeError().cause)
        val handshake = GatewayConnectionException("Voice gateway unreachable.", true, SSLHandshakeException("bad"))
        assertEquals(ErrorCause.CERTIFICATE, handshake.describeError().cause)
    }

    @Test
    fun aServiceFailureKeepsTheRawChainAsDetailForSelfHosters() {
        val refused = GatewayConnectionException("Voice gateway unreachable.", true, ConnectException("refused"))
        assertEquals(
            ErrorDescription(ErrorCause.UNREACHABLE, "Voice gateway unreachable. refused"),
            refused.describeServiceFailure(),
        )
    }

    @Test
    fun anUnansweredServerWithoutANetworkStatesTheMissingNetwork() {
        val unreachable = ErrorDescription(ErrorCause.UNREACHABLE)
        assertEquals(unreachable, unreachable.onNetwork(available = true))
        assertEquals(ErrorCause.NETWORK, unreachable.onNetwork(available = false).cause)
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
