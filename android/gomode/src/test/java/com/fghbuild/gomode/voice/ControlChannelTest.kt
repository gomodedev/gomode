// Tests the control WebSocket channel: its upgrade request, resume, replay, and the close codes that end it.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.testing.upgradeResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ControlChannelTest {
    @Test
    fun `upgrade names the transport and an escaped choice with the session subprotocol`() {
        val request =
            controlSessionRequest(
                "https://gateway.example/",
                "webrtc",
                "local&other=value",
                mapOf("Authorization" to "Bearer scoped"),
            )
        assertEquals(
            "https://gateway.example/api/voicegateway/v3/voice/session?transport=webrtc&choiceID=local%26other%3Dvalue",
            request.url.toString(),
        )
        assertEquals("gomode.session.v3", request.header("Sec-WebSocket-Protocol"))
        assertEquals("Bearer scoped", request.header("Authorization"))
        assertNull(
            controlSessionRequest("http://127.0.0.1:3479", "text", null, emptyMap()).url.queryParameter("choiceID"),
        )
    }

    @Test
    fun `a drop after ready resumes and sends again what the gateway missed`() =
        runTest {
            val h = Harness(this)
            h.channel.start()
            val first = h.open()
            assertTrue(h.channel.send("""{"kind":"session.setup"}"""))
            h.receive(first, """{"kind":"session.ready","resumeToken":"t1"}""")
            assertTrue(h.channel.send("""{"kind":"user.message","text":"a"}"""))
            h.fail(first)
            assertEquals(listOf("resuming"), h.events)
            // Messages sent while resuming wait for the new connection.
            assertTrue(h.channel.send("""{"kind":"user.message","text":"b"}"""))
            val second = h.open()
            assertEquals("""{"kind":"session.resume","resumeToken":"t1","received":1}""", second.sent.single())
            // The gateway received the setup only.
            h.receive(second, """{"kind":"session.resumed","resumeToken":"t2","received":1}""")
            assertEquals(
                listOf(
                    """{"kind":"session.resume","resumeToken":"t1","received":1}""",
                    """{"kind":"user.message","text":"a"}""",
                    """{"kind":"user.message","text":"b"}""",
                ),
                second.sent,
            )
            assertEquals(listOf("resuming", "resumed"), h.events)
            h.receive(second, """{"kind":"turn.status","state":"idle"}""")
            assertEquals(
                listOf("""{"kind":"session.ready","resumeToken":"t1"}""", """{"kind":"turn.status","state":"idle"}"""),
                h.messages,
            )
        }

    @Test
    fun `reports stay outside the resume sequence and are dropped while resuming`() =
        runTest {
            val h = Harness(this)
            h.channel.start()
            assertFalse(h.channel.sendIfConnected("""{"kind":"peer.playback","n":0}"""))
            val first = h.open()
            h.receive(first, """{"kind":"session.ready","resumeToken":"t1"}""")
            assertTrue(h.channel.send("""{"kind":"user.message","text":"hi"}"""))
            // More reports than the outbox holds neither push the message out nor count toward resume.
            repeat(300) { assertTrue(h.channel.sendIfConnected("""{"kind":"peer.playback","n":$it}""")) }
            assertEquals("""{"kind":"peer.playback","n":299}""", first.sent.last())
            h.fail(first)
            assertFalse(h.channel.sendIfConnected("""{"kind":"peer.playback","n":300}"""))
            val second = h.open()
            h.receive(second, """{"kind":"session.resumed","resumeToken":"t2","received":0}""")
            // The gateway missed the message; no report is replayed.
            assertEquals(
                listOf(
                    """{"kind":"session.resume","resumeToken":"t1","received":1}""",
                    """{"kind":"user.message","text":"hi"}""",
                ),
                second.sent,
            )
            assertEquals(listOf("resuming", "resumed"), h.events)
            assertTrue(h.channel.sendIfConnected("""{"kind":"peer.playback","n":301}"""))
            assertEquals("""{"kind":"peer.playback","n":301}""", second.sent.last())
        }

    @Test
    fun `a drop before ready ends the channel`() =
        runTest {
            val h = Harness(this)
            h.channel.start()
            val first = h.open()
            h.fail(first)
            assertEquals(listOf("ended LOST 1006"), h.events)
            assertEquals(1, h.sockets.size)
            assertFalse(h.channel.send("{}"))
        }

    @Test
    fun `a normal close ends the session and going away is lost`() =
        runTest {
            for ((code, want) in listOf(1000 to "ended CLOSED 1000", 1001 to "ended LOST 1001")) {
                val h = Harness(this)
                h.channel.start()
                val first = h.open()
                h.receive(first, """{"kind":"session.ready","resumeToken":"t1"}""")
                h.listeners.last().onClosing(first, code, "")
                runCurrent()
                assertEquals(listOf(want), h.events)
                assertEquals(1, h.sockets.size)
            }
        }

    @Test
    fun `a rejected resume ends the channel with a normal close`() =
        runTest {
            val h = Harness(this)
            h.channel.start()
            val first = h.open()
            h.receive(first, """{"kind":"session.ready","resumeToken":"t1"}""")
            h.fail(first)
            val second = h.open()
            h.receive(second, """{"kind":"error","message":"session cannot resume"}""")
            assertEquals(listOf("resuming", "ended LOST 1006"), h.events)
            assertEquals(1000, second.closeCode)
        }

    @Test
    fun `resume retries until its window ends`() =
        runTest {
            val h = Harness(this)
            h.channel.start()
            val first = h.open()
            h.receive(first, """{"kind":"session.ready","resumeToken":"t1"}""")
            h.fail(first)
            // Each attempt fails at once; the next one waits a second.
            while (h.events.last() == "resuming") {
                h.fail(h.sockets.last())
                advanceTimeBy(1_001)
            }
            assertEquals("ended LOST 1006", h.events.last())
            assertTrue(currentTime >= CONTROL_RESUME_WINDOW_MS)
            assertTrue(h.sockets.size in 20..27)
        }

    @Test
    fun `reconnect replaces a working connection and keeps the session`() =
        runTest {
            val h = Harness(this)
            h.channel.start()
            val first = h.open()
            assertFalse(h.channel.reconnect())
            h.receive(first, """{"kind":"session.ready","resumeToken":"t1"}""")
            assertTrue(h.channel.reconnect())
            // Any status but 1000 and 1001 keeps the session for resume.
            assertEquals(4000, first.closeCode)
            val second = h.open()
            assertEquals("""{"kind":"session.resume","resumeToken":"t1","received":1}""", second.sent.single())
            h.channel.close()
            assertEquals(1000, second.closeCode)
            assertEquals(listOf("resuming"), h.events)
        }

    @Test
    fun `end carries the last messages until the gateway closes the session`() =
        runTest {
            val h = Harness(this)
            h.channel.start()
            val first = h.open()
            h.receive(first, """{"kind":"session.ready","resumeToken":"t1"}""")
            assertTrue(h.channel.end())
            assertEquals("""{"kind":"session.close"}""", first.sent.last())
            assertFalse(h.channel.end())
            // A network change does not move an ending session.
            assertFalse(h.channel.reconnect())
            h.receive(first, """{"kind":"session.usage"}""")
            assertEquals("""{"kind":"session.usage"}""", h.messages.last())
            assertNull(first.closeCode)
            h.listeners.last().onClosing(first, 1000, "")
            runCurrent()
            assertEquals(listOf("ended CLOSED 1000"), h.events)
            advanceTimeBy(CONTROL_END_TIMEOUT_MS * 2)
            assertEquals(1, h.events.size)
        }

    @Test
    fun `an ending session neither resumes nor outlives its timeout`() =
        runTest {
            for (drop in listOf(true, false)) {
                val h = Harness(this)
                h.channel.start()
                val first = h.open()
                h.receive(first, """{"kind":"session.ready","resumeToken":"t1"}""")
                assertTrue(h.channel.end())
                if (drop) {
                    h.fail(first)
                } else {
                    advanceTimeBy(CONTROL_END_TIMEOUT_MS)
                    assertEquals(emptyList<String>(), h.events)
                    runCurrent()
                    assertTrue(first.closeCode != null)
                }
                assertEquals(listOf("ended LOST 1006"), h.events)
                assertEquals(1, h.sockets.size)
            }
        }

    @Test
    fun `end needs a connection that carries a ready session`() =
        runTest {
            val h = Harness(this)
            h.channel.start()
            val first = h.open()
            assertFalse(h.channel.end())
            h.receive(first, """{"kind":"session.ready","resumeToken":"t1"}""")
            h.fail(first)
            assertFalse(h.channel.end())
            h.channel.close()
            assertFalse(h.channel.end())
        }

    private class Harness(
        private val scope: TestScope,
    ) {
        val sockets = mutableListOf<FakeSocket>()
        val listeners = mutableListOf<WebSocketListener>()
        val events = mutableListOf<String>()
        val messages = mutableListOf<String>()
        val channel =
            ControlChannel(
                scope,
                { listener ->
                    listeners += listener
                    FakeSocket().also { sockets += it }
                },
                object : ControlEvents {
                    override fun open(control: ControlChannel) = Unit

                    override suspend fun message(
                        control: ControlChannel,
                        text: String,
                    ) {
                        messages += text
                    }

                    override fun resuming(control: ControlChannel) {
                        events += "resuming"
                    }

                    override fun resumed(control: ControlChannel) {
                        events += "resumed"
                    }

                    override fun ended(
                        control: ControlChannel,
                        end: ControlEnd,
                        code: Int,
                        failure: Throwable?,
                        response: Response?,
                    ) {
                        events += "ended $end $code"
                    }
                },
            )

        // Opens the latest connection.
        fun open(): FakeSocket {
            scope.runCurrent()
            val socket = sockets.last()
            listeners.last().onOpen(socket, upgradeResponse())
            scope.runCurrent()
            return socket
        }

        fun receive(
            socket: FakeSocket,
            text: String,
        ) {
            listeners[sockets.indexOf(socket)].onMessage(socket, text)
            scope.runCurrent()
        }

        fun fail(socket: FakeSocket) {
            listeners[sockets.indexOf(socket)].onFailure(socket, IOException("dropped"), null)
            scope.runCurrent()
        }
    }

    private class FakeSocket : WebSocket {
        val sent = mutableListOf<String>()
        var closeCode: Int? = null

        override fun request(): Request = Request.Builder().url("https://gateway.example").build()

        override fun queueSize(): Long = 0

        override fun send(text: String): Boolean {
            if (closeCode != null) return false
            sent += text
            return true
        }

        override fun send(bytes: ByteString): Boolean = false

        override fun close(
            code: Int,
            reason: String?,
        ): Boolean {
            closeCode = closeCode ?: code
            return true
        }

        override fun cancel() {
            closeCode = closeCode ?: ABNORMAL_CLOSURE
        }
    }
}
