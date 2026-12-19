// Controlled local WebRTC gateway for continuity tests using the production Android control WebSocket.
package com.fghbuild.gomode.voice

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Serves WebRTC sessions on control WebSockets as the gateway does: session.setup gets a peer.plan,
 * the client's peer.offer gets a peer.answer, and once media connects [onMessage] receives the setup
 * and every later client message with a function that sends on that control WebSocket. Sessions
 * carry no resume token. [replaceable] accepts a later offer as a new model session in place of the
 * current transport.
 */
internal class ControlledRtcGateway(
    private val replaceable: Boolean = false,
    private val onMessage: (String, (String) -> Boolean) -> Unit,
) : AutoCloseable {
    private val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    private val plans = AtomicInteger()
    private var peer: PeerConnection? = null

    /** Returns the listener of one control WebSocket. */
    fun session(): WebSocketListener =
        object : WebSocketListener() {
            private var setup: String? = null
            private var plan: String? = null

            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                val message = JSONObject(text)
                when (message.getString("kind")) {
                    "session.setup" -> {
                        setup = text
                        val id = "plan-${plans.incrementAndGet()}"
                        plan = id
                        webSocket.send(
                            JSONObject()
                                .put("kind", "peer.plan")
                                .put("id", id)
                                .put("remote", "gateway")
                                .toString(),
                        )
                    }

                    "peer.offer" -> {
                        val id = checkNotNull(plan) { "peer.offer preceded session.setup" }
                        check(message.getString("planID") == id) { "peer.offer answers another plan" }
                        val (sdp, connected) = answer(message.getString("sdp"))
                        webSocket.send(
                            JSONObject()
                                .put("kind", "peer.answer")
                                .put("planID", id)
                                .put("sdp", sdp)
                                .toString(),
                        )
                        check(connected.await(10, TimeUnit.SECONDS)) { "Gateway media did not connect" }
                        onMessage(checkNotNull(setup), webSocket::send)
                    }

                    else -> {
                        onMessage(text, webSocket::send)
                    }
                }
            }

            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                webSocket.close(code, reason)
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?,
            ) = Unit
        }

    // Returns the answer SDP and a latch that opens once media connects: the gateway sends
    // session.ready only after its media connects.
    private fun answer(sdp: String): Pair<String, CountDownLatch> {
        check(peer == null || replaceable) { "The conversation unexpectedly created a second WebRTC transport" }
        closePeer()
        val gathered = CountDownLatch(1)
        val connected = CountDownLatch(1)
        val connection =
            requireNotNull(
                factory.createPeerConnection(
                    PeerConnection.RTCConfiguration(emptyList()),
                    object : PeerConnection.Observer {
                        override fun onIceCandidate(candidate: IceCandidate) = Unit

                        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                            if (state == PeerConnection.IceConnectionState.CONNECTED) connected.countDown()
                        }

                        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

                        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

                        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.countDown()
                        }

                        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

                        override fun onAddStream(stream: MediaStream) = Unit

                        override fun onRemoveStream(stream: MediaStream) = Unit

                        override fun onRenegotiationNeeded() = Unit

                        override fun onAddTrack(
                            receiver: RtpReceiver,
                            streams: Array<out MediaStream>,
                        ) = Unit

                        override fun onDataChannel(dc: org.webrtc.DataChannel) = Unit
                    },
                ),
            )
        peer = connection
        val remote = CompletableFuture<Unit>()
        connection.setRemoteDescription(
            DescriptionObserver(onSet = { remote.complete(Unit) }, onError = remote::completeExceptionally),
            SessionDescription(SessionDescription.Type.OFFER, sdp),
        )
        remote.get(10, TimeUnit.SECONDS)
        val answer = CompletableFuture<SessionDescription>()
        connection.createAnswer(
            DescriptionObserver(onCreate = {
                answer.complete(it)
            }, onError = answer::completeExceptionally),
            MediaConstraints(),
        )
        val local = CompletableFuture<Unit>()
        connection.setLocalDescription(
            DescriptionObserver(onSet = {
                local.complete(Unit)
            }, onError = local::completeExceptionally),
            answer.get(10, TimeUnit.SECONDS),
        )
        local.get(10, TimeUnit.SECONDS)
        check(gathered.await(10, TimeUnit.SECONDS)) { "Gateway ICE gathering timed out" }
        return connection.localDescription.description to connected
    }

    override fun close() {
        closePeer()
        factory.dispose()
    }

    private fun closePeer() {
        peer?.close()
        peer?.dispose()
        peer = null
    }
}

private class DescriptionObserver(
    private val onCreate: (SessionDescription) -> Unit = {},
    private val onSet: () -> Unit = {},
    private val onError: (Throwable) -> Boolean,
) : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) = onCreate(description)

    override fun onSetSuccess() = onSet()

    override fun onCreateFailure(message: String) {
        onError(IllegalStateException(message))
    }

    override fun onSetFailure(message: String) {
        onError(IllegalStateException(message))
    }
}
