// Tests how the waits between attempts to reach a service grow and end early, and which failures log.
package com.fghbuild.gomode.service

import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.ServerFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ServiceRetryTest {
    private val notFound = ErrorDescription(ErrorCause.NOT_FOUND, server = ServerFailure(404))
    private val offline = ErrorDescription(ErrorCause.NETWORK, "refused")
    private val uses = MutableStateFlow(1)
    private val retry = ServiceRetry("Test", "service", uses)

    private fun limited(seconds: Long) =
        ErrorDescription(ErrorCause.RATE_LIMITED, server = ServerFailure(429, retryAfterSeconds = seconds))

    // How long the wait after [failure] lasts while [during] runs beside it.
    private suspend fun TestScope.waitSeconds(
        failure: ErrorDescription?,
        during: suspend () -> Unit = {},
    ): Long {
        val started = currentTime
        val beside = launch { during() }
        retry.awaitNext(failure)
        val waited = (currentTime - started) / 1_000
        beside.join()
        return waited
    }

    @Test
    fun aMissingEndpointWaitsUpToTenMinutesAndOtherFailuresThirtySeconds() =
        runTest {
            assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 30L, 30L), List(7) { waitSeconds(offline) })
            assertEquals(listOf(30L, 60L, 120L, 240L, 480L, 600L, 600L), List(7) { waitSeconds(notFound) })
            assertEquals("the endpoint is back but its server fails", 30L, waitSeconds(offline))
            retry.succeeded()
            assertEquals(1L, waitSeconds(notFound))
        }

    @Test
    fun aFailureWhileNotInUseWaitsUpToTenMinutesButAPlannedStreamEndThirtySeconds() =
        runTest {
            uses.value = 0
            assertEquals(
                listOf(1L, 2L, 4L, 8L, 16L, 32L, 64L, 128L, 256L, 512L, 600L, 600L),
                List(12) { waitSeconds(offline) },
            )
            assertEquals("a healthy server ends idle streams", 30L, waitSeconds(null))
        }

    @Test
    fun openingGoModeEndsTheWaitButNotBeforeRetryAfter() =
        runTest {
            suspend fun open() {
                uses.value = 0
                delay(5_000)
                uses.value = 1
            }
            repeat(12) { waitSeconds(notFound) }
            val voice = waitSeconds(notFound) { delay(3_000).also { uses.value = 2 } }
            assertEquals("voice connected while Go Mode was open", 3L, voice)
            uses.value = 1
            assertEquals("closed and opened again during the wait", 5L, waitSeconds(notFound) { open() })
            uses.value = 0
            assertEquals(5L, waitSeconds(notFound) { open() })
            uses.value = 0
            assertEquals("opened during Retry-After", 60L, waitSeconds(limited(60)) { open() })
        }

    @Test
    fun anInvalidationEndsTheWaitButNotBeforeRetryAfter() =
        runTest {
            val invalidated = CompletableDeferred(Unit)
            retry.awaitNext(offline, invalidated)
            assertEquals(0L, currentTime)
            retry.awaitNext(limited(60), invalidated)
            assertEquals(60_000L, currentTime)
        }

    @Test
    fun retryAfterLengthensOnlyItsOwnWait() =
        runTest {
            assertEquals(60L, waitSeconds(limited(60)))
            assertEquals(2L, waitSeconds(null))
        }

    @Test
    fun aFailureLogsOncePerChangeOfCauseAndRecovery() {
        ShadowLog.clear()
        for (failure in listOf(notFound, notFound, offline, offline)) retry.logFailure(failure)
        assertEquals(2, ShadowLog.getLogsForTag("GoModeServiceRetry").size)
        retry.recovered()
        retry.recovered()
        assertEquals("a recovery logs once", 3, ShadowLog.getLogsForTag("GoModeServiceRetry").size)
        retry.logFailure(offline)
        assertEquals(4, ShadowLog.getLogsForTag("GoModeServiceRetry").size)
    }
}
