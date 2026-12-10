// G2Connection: one session that G2Glasses.connect() started, which the host closes without touching a later one.

package com.fghbuild.eveng2

import kotlinx.coroutines.Job

class G2Connection internal constructor(
    private val glasses: G2Glasses,
    internal val generation: Long,
    internal val session: Job,
) {
    /**
     * Close this session's page and both links, and return once they are closed. While this session
     * is the current one, the state becomes [G2State.Closed] with [G2CloseCause.Stopped]; once a later
     * [G2Glasses.connect] replaced it, closing it leaves the state and the newer session alone.
     */
    suspend fun close() = glasses.close(this)
}
