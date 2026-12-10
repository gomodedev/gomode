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
 * Serves the requests of the clients [client] builds with [answer], which returns the status and body
 * for each, and holds those of [holding] clients. Calls run as tasks on [scheduler], so a test that
 * runs its current tasks gets every response a call issued, and deadlines move only when the test
 * advances time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TestHttp(
    scheduler: TestCoroutineScheduler,
    private val answer: (Request) -> Pair<Int, String>,
) {
    /** Runs blocking calls, such as VoiceTokenClient's, on the test scheduler. */
    val dispatcher: TestDispatcher = StandardTestDispatcher(scheduler)

    private val received = mutableListOf<Request>()

    // Its executor drops every call it is given, so each stays in flight until cancelled.
    private val holdingDispatcher = Dispatcher(TestExecutor {})

    /** The requests served so far, in order. */
    val requests: List<Request> get() = received.toList()

    /** The requests that [holding] clients hold. */
    val held: List<Request>
        get() = (holdingDispatcher.runningCalls() + holdingDispatcher.queuedCalls()).map { it.request() }

    /**
     * [base] whose enqueued calls never run: none answers, fails, or reaches an interceptor. A blocking
     * execute() bypasses the dispatcher and reaches the network.
     */
    fun holding(base: OkHttpClient): OkHttpClient = base.newBuilder().dispatcher(holdingDispatcher).build()

    /** [base] with its interceptors, such as the gateway's error classification, answered here. */
    fun client(base: OkHttpClient): OkHttpClient =
        base
            .newBuilder()
            .dispatcher(Dispatcher(TestExecutor { dispatcher.dispatch(EmptyCoroutineContext, it) }))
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

    // OkHttp's dispatcher hands each enqueued call to this executor; it never shuts down.
    private class TestExecutor(
        private val run: (Runnable) -> Unit,
    ) : AbstractExecutorService() {
        override fun execute(command: Runnable) = run(command)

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
