// Tests that failures map to their cause by type, including the voice gateway's IOException for an HTTP status.
package com.fghbuild.gomode.service

import com.fghbuild.gomode.voice.GatewayConnectionException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.ConnectException
import javax.net.ssl.SSLHandshakeException

class ServiceFailureTest {
    @Test
    fun aGatewayThatAnsweredIsAnErrorAndOneWithoutAnswerIsUnreachable() {
        val answered = GatewayConnectionException("Voice gateway unavailable (HTTP 503).", true, httpStatus = 503)
        assertEquals(
            ServiceFailure(FailureCause.SERVICE_ERROR, "Voice gateway unavailable (HTTP 503)."),
            answered.toServiceFailure(),
        )
        val refused = GatewayConnectionException("Voice gateway unreachable.", true, ConnectException("refused"))
        assertEquals(
            ServiceFailure(FailureCause.UNREACHABLE, "Voice gateway unreachable. refused"),
            refused.toServiceFailure(),
        )
        val handshake =
            GatewayConnectionException("Voice gateway unreachable.", true, SSLHandshakeException("bad cert"))
        assertEquals(FailureCause.CERTIFICATE, handshake.toServiceFailure().cause)
    }
}
