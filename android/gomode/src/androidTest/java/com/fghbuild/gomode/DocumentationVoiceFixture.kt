// Serves the demo frontend with a controlled WebRTC voice gateway so documentation captures show a live call.
package com.fghbuild.gomode

import com.fghbuild.gomode.voice.ControlledRtcGateway
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A host that serves [page], the demo frontend, as its own origin with a voice gateway at its root. The
 * gateway is a [ControlledRtcGateway]: it answers the session setup and sends only what the capture
 * scripts through [send], so the call shows a fixed transcript without any speech or language model.
 */
internal class DocumentationVoiceFixture(
    private val page: String,
) : Dispatcher(),
    AutoCloseable {
    private var gateway: ControlledRtcGateway? = null
    private val sessions = LinkedBlockingQueue<(String) -> Boolean>()
    private var session: ((String) -> Boolean)? = null

    override fun dispatch(request: RecordedRequest): MockResponse =
        when (request.requestUrl?.encodedPath) {
            "/.well-known/gomode.json" -> {
                json(
                    """
                    {"service":"gomode-demo","serviceVersion":"1.0.0","apiVersion":1,"webShell":{
                    "bridgeVersion":3,"toolGroups":[{"name":"demo","endpoint":"/api/mcp",
                    "protocolVersion":"2026-07-28","authRequired":false}],
                    "voiceGateway":{"required":false,"url":"/","authRequired":false}}}
                    """.trimIndent(),
                )
            }

            "/api/voicegateway/v2/voice/choices" -> {
                json(
                    """{"choices":[{"id":"demo-live","label":"Demo Live","transports":["webrtc"]}],""" +
                        """"defaults":[{"transport":"webrtc","id":"demo-live"}]}""",
                )
            }

            "/api/voicegateway/v2/voice/rtc/offer" -> {
                val answerer = gateway ?: ControlledRtcGateway(onMessage = ::receive).also { gateway = it }
                json(answerer.answer(JSONObject(request.body.readUtf8()).getString("sdp")))
            }

            else -> {
                if (request.method == "POST") {
                    mcp(JSONObject(request.body.readUtf8()))
                } else {
                    MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody(page)
                }
            }
        }

    /** Sends gateway messages to the session the client set up, waiting for that setup first. */
    fun send(vararg messages: String) {
        val transport =
            session ?: checkNotNull(sessions.poll(GOMODE_DEFAULT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                "The client did not set up a voice session"
            }.also { session = it }
        for (message in messages) check(transport(message)) { "Could not send $message" }
    }

    override fun close() {
        gateway?.close()
    }

    private fun receive(
        text: String,
        send: (String) -> Boolean,
    ) {
        when (JSONObject(text).getString("kind")) {
            "session.setup" -> {
                send("""{"kind":"session.ready"}""")
                sessions += send
            }

            "context.update" -> {
                if (JSONObject(text).optBoolean("generate")) send("""{"kind":"turn.status","state":"idle"}""")
            }
        }
    }

    // The demo host offers no tools or resources, as the Python fixture behind the other scenes.
    private fun mcp(rpc: JSONObject): MockResponse {
        val result =
            when (rpc.getString("method")) {
                "server/discover" -> {
                    JSONObject()
                        .put("supportedVersions", listOf("2026-07-28"))
                        .put("capabilities", JSONObject().put("tools", JSONObject()))
                        .put("serverInfo", JSONObject().put("name", "android-demo").put("version", "1"))
                        .put("instructions", "Demonstration host for Go Mode documentation captures.")
                }

                "tools/list" -> {
                    JSONObject().put("tools", listOf<Any>())
                }

                else -> {
                    JSONObject().put("resources", listOf<Any>())
                }
            }.put("resultType", "complete").put("ttlMs", 60_000).put("cacheScope", "private")
        return json(
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", rpc.opt("id"))
                .put("result", result)
                .toString(),
        )
    }

    private fun json(body: String): MockResponse =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)
}
