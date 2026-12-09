// Answers HTTP calls in test time: on the test scheduler, with no socket and no OkHttp thread.
package com.fghbuild.gomode.voice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Serves the requests of the clients it builds with [answer], which returns the status and body
 * for each. Calls run as tasks on [scheduler], so a test that runs its current tasks gets every
 * response a call issued, and deadlines move only when the test advances time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TestHttp(
    scheduler: TestCoroutineScheduler,
    private val answer: (Request) -> Pair<Int, String>,
) {
    /** Runs blocking calls, such as VoiceTokenClient's, on the test scheduler. */
    val dispatcher: TestDispatcher = StandardTestDispatcher(scheduler)

    private val received = mutableListOf<Request>()

    /** The requests served so far, in order. */
    val requests: List<Request> get() = received.toList()

    /** [base] with its interceptors, such as the gateway's error classification, answered here. */
    fun client(base: OkHttpClient): OkHttpClient =
        base
            .newBuilder()
            .dispatcher(Dispatcher(SchedulerExecutor(dispatcher)))
            .addInterceptor { chain ->
                val request = chain.request()
                received += request
                val (code, body) = answer(request)
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("Test")
                    .body(body.toResponseBody())
                    .build()
            }.build()

    // OkHttp's dispatcher runs each enqueued call on this executor; it never shuts down.
    private class SchedulerExecutor(
        private val dispatcher: TestDispatcher,
    ) : AbstractExecutorService() {
        override fun execute(command: Runnable) = dispatcher.dispatch(EmptyCoroutineContext, command)

        override fun shutdown() = Unit

        override fun shutdownNow(): List<Runnable> = emptyList()

        override fun isShutdown() = false

        override fun isTerminated() = false

        override fun awaitTermination(
            timeout: Long,
            unit: TimeUnit,
        ) = false
    }
}
