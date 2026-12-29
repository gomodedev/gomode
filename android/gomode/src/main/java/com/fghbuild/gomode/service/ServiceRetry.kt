// Paces and logs the retries of one request to a service, such as its settings, MCP discovery, or a resource read.
package com.fghbuild.gomode.service

import android.util.Log
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription

private const val TAG = "GoModeServiceRetry"

private const val INITIAL_DELAY_MS = 1_000L
private const val MAX_DELAY_MS = 30_000L

// A missing endpoint returns only once its server changes, yet a server that redeploys can answer 404 briefly.
private const val MAX_NOT_FOUND_DELAY_MS = 600_000L

/** The retries of one [request], which names it in the log. */
internal class ServiceRetry(
    private val request: String,
) {
    private var nextMs = INITIAL_DELAY_MS
    private var logged: ErrorCause? = null

    /** Restarts the waits at 1 s, and logs the next failure whatever its cause. */
    fun succeeded() {
        nextMs = INITIAL_DELAY_MS
        logged = null
    }

    /**
     * Returns the wait before the next attempt after [failure], or after a stream that ended as planned when null.
     * It doubles to 30 s, and to 10 minutes while the service answers that the endpoint does not exist. A server's
     * Retry-After lengthens this wait and leaves the later ones as they were.
     *
     * Logs [failure] only when its cause differs from the last one logged: the retries can repeat it for days.
     */
    fun delayAfter(failure: ErrorDescription?): Long {
        if (failure != null && failure.cause != logged) {
            Log.w(TAG, "$request failed: $failure")
            logged = failure.cause
        }
        val maxMs = if (failure?.cause == ErrorCause.NOT_FOUND) MAX_NOT_FOUND_DELAY_MS else MAX_DELAY_MS
        val delayMs = nextMs.coerceAtMost(maxMs)
        nextMs = (delayMs * 2).coerceAtMost(maxMs)
        val retryAfterSeconds = failure?.server?.retryAfterSeconds ?: 0
        return maxOf(delayMs, retryAfterSeconds.coerceAtMost(Long.MAX_VALUE / 1_000) * 1_000)
    }
}
