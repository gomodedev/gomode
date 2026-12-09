// A Main dispatcher on the test scheduler that lets the test thread wait for real threads to resume it.
package com.fghbuild.gomode.voice

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

// The time after which a signal that never came fails the test; no test waits for it to pass.
private const val DEADLOCK_GUARD_SECONDS = 10L

/**
 * Queues coroutines on [scheduler] as [StandardTestDispatcher] does, so virtual time stays under the
 * test's control. Startup alternates between Main and real threads, such as OkHttp calls to a
 * MockWebServer, which resume on Main without any other event. Suspending the test body to wait for
 * them would let runTest skip virtual time and fire startup deadlines, so [runUntil] blocks the test
 * thread until a coroutine is dispatched here, then runs the scheduler's current tasks. Prefer
 * [TestHttp] where the code under test takes its HTTP clients; CarDialVoiceOwner and ServiceShellOwner
 * build their own.
 *
 * Delays delegate to the test dispatcher; kotlinx-coroutines-test offers no public way to observe a
 * dispatch to its own dispatchers.
 */
@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
internal class SteppedMain private constructor(
    private val queue: TestDispatcher,
) : CoroutineDispatcher(),
    Delay by queue {
    constructor(scheduler: TestCoroutineScheduler) : this(StandardTestDispatcher(scheduler))

    private val dispatched = Semaphore(0)

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = queue.isDispatchNeeded(context)

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        queue.dispatch(context, block)
        dispatched.release()
    }

    /**
     * Runs current tasks until [ready] holds, blocking between rounds until another coroutine is
     * dispatched here. [ready] may run other schedulers. Fails with [failure] if no dispatch comes
     * within a deadlock guard.
     */
    fun runUntil(
        failure: () -> String,
        ready: () -> Boolean,
    ) {
        while (true) {
            queue.scheduler.runCurrent()
            if (ready()) return
            check(dispatched.tryAcquire(DEADLOCK_GUARD_SECONDS, TimeUnit.SECONDS), failure)
        }
    }
}
