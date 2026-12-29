// Tests how the waits between attempts to reach a service grow by the kind of failure, and which failures log.
package com.fghbuild.gomode.service

import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.ServerFailure
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
class ServiceRetryTest {
    private val notFound = ErrorDescription(ErrorCause.NOT_FOUND, server = ServerFailure(404))
    private val offline = ErrorDescription(ErrorCause.NETWORK, "refused")
    private val retry = ServiceRetry("Test")

    @Test
    fun aMissingEndpointWaitsUpToTenMinutesAndOtherFailuresThirtySeconds() {
        assertEquals(
            listOf(1L, 2L, 4L, 8L, 16L, 30L, 30L),
            List(7) { retry.delayAfter(offline) / 1_000 },
        )
        assertEquals(
            listOf(30L, 60L, 120L, 240L, 480L, 600L, 600L),
            List(7) { retry.delayAfter(notFound) / 1_000 },
        )
        assertEquals("the endpoint is back but its server fails", 30_000L, retry.delayAfter(offline))
        retry.succeeded()
        assertEquals(1_000L, retry.delayAfter(notFound))
    }

    @Test
    fun retryAfterLengthensOnlyItsOwnWait() {
        fun limited(seconds: Long) =
            ErrorDescription(ErrorCause.RATE_LIMITED, server = ServerFailure(429, retryAfterSeconds = seconds))
        assertEquals(60_000L, retry.delayAfter(limited(60)))
        assertEquals(2_000L, retry.delayAfter(null))
        assertEquals("no overflow", Long.MAX_VALUE / 1_000 * 1_000, retry.delayAfter(limited(Long.MAX_VALUE)))
    }

    @Test
    fun aFailureLogsOncePerChangeOfCause() {
        ShadowLog.clear()
        for (failure in listOf(notFound, notFound, null, notFound, offline, offline)) retry.delayAfter(failure)
        assertEquals(2, ShadowLog.getLogsForTag("GoModeServiceRetry").size)
        retry.succeeded()
        retry.delayAfter(offline)
        assertEquals(3, ShadowLog.getLogsForTag("GoModeServiceRetry").size)
    }
}
