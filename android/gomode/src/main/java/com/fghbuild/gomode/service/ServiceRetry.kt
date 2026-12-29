// Paces and logs the retries of one request to a service, such as its settings, MCP discovery, or a resource read.
package com.fghbuild.gomode.service

import android.util.Log
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "GoModeServiceRetry"

private const val INITIAL_DELAY_MS = 1_000L
private const val MAX_DELAY_MS = 30_000L

// For a missing endpoint, which returns only once its server changes, yet a server that redeploys can answer 404
// briefly; and for any failure while Go Mode is not in use, which can last days on a server that is off or out of reach.
private const val MAX_SLOW_DELAY_MS = 600_000L

/**
 * The retries of one [request] to the service [serviceID], which name it in the log. [uses] counts the ways Go Mode is
 * in use: a started Activity, and each owner of connected voice.
 */
internal class ServiceRetry(
    private val request: String,
    private val serviceID: String,
    private val uses: StateFlow<Int>,
) {
    private var nextMs = INITIAL_DELAY_MS
    private var logged: ErrorCause? = null

    /** Restarts the waits at 1 s, and logs the next failure whatever its cause. */
    fun succeeded() {
        nextMs = INITIAL_DELAY_MS
        logged = null
    }

    /**
     * The request works again, for now: logs that once after a logged failure, and the next failure whatever its cause.
     * An earlier outage no longer stretches the next wait beyond 30 s, yet a service that keeps failing soon after it
     * answers does not restart the waits at 1 s.
     */
    fun recovered() {
        nextMs = nextMs.coerceAtMost(MAX_DELAY_MS)
        if (logged != null) Log.i(TAG, "$request for $serviceID recovered")
        logged = null
    }

    /** Logs [failure] only when its cause differs from the last one logged: the retries can repeat it for days. */
    fun logFailure(failure: ErrorDescription) {
        if (failure.cause == logged) return
        Log.w(TAG, "$request for $serviceID failed: $failure")
        logged = failure.cause
    }

    /**
     * Logs [failure] and waits before the next attempt after it, or after a stream that ended as planned when null.
     * The wait doubles to 30 s, and to 10 minutes after a failure while Go Mode is not in use or the endpoint does
     * not exist. It ends early once [uses] rises or [invalidated] completes, but never before a server's
     * Retry-After, which lengthens this wait and leaves the later ones as they were.
     */
    suspend fun awaitNext(
        failure: ErrorDescription?,
        invalidated: Job = Job(),
    ) {
        failure?.let(::logFailure)
        val slow = failure != null && (failure.cause == ErrorCause.NOT_FOUND || uses.value == 0)
        val maxMs = if (slow) MAX_SLOW_DELAY_MS else MAX_DELAY_MS
        val delayMs = nextMs.coerceAtMost(maxMs)
        nextMs = (delayMs * 2).coerceAtMost(maxMs)
        val retryAfterMs = (failure?.server?.retryAfterSeconds ?: 0).coerceAtMost(Long.MAX_VALUE / 1_000) * 1_000
        coroutineScope {
            // Started now, so that it also sees Go Mode open during the server's Retry-After.
            val opened =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    var last = uses.value
                    uses.first { now -> (now > last).also { last = now } }
                }
            delay(retryAfterMs)
            withTimeoutOrNull(delayMs - retryAfterMs) {
                select {
                    opened.onJoin {}
                    invalidated.onJoin {}
                }
            }
            opened.cancel()
        }
    }
}
