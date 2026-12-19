// Tests that peer.playback carries the inbound audio's counters and waits until libwebrtc reports all of them.
package com.fghbuild.gomode.voice

import com.fghbuild.voicegateway.sdk.v3.MessageKind
import com.fghbuild.voicegateway.sdk.v3.PeerPlayback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.webrtc.RTCStats
import org.webrtc.RTCStatsReport
import java.math.BigInteger

class PlaybackReportTest {
    private val counters =
        mapOf(
            "kind" to "audio",
            "jitterBufferEmittedCount" to BigInteger.valueOf(4_800),
            "removedSamplesForAcceleration" to BigInteger.valueOf(3),
            "insertedSamplesForDeceleration" to BigInteger.valueOf(5),
            "concealedSamples" to BigInteger.valueOf(7),
            "totalSamplesReceived" to BigInteger.valueOf(48_000),
            "totalAudioEnergy" to 0.25,
            "totalSamplesDuration" to 1.0,
        )

    private fun report(vararg stats: RTCStats) = RTCStatsReport(0, stats.associateBy { it.id })

    @Test
    fun `the inbound audio's counters make the report`() {
        val outbound = RTCStats(0, "outbound-rtp", "out", counters)
        val video = RTCStats(0, "inbound-rtp", "video", counters + ("kind" to "video"))
        val audio = RTCStats(0, "inbound-rtp", "audio", counters)
        assertEquals(
            PeerPlayback(MessageKind.PeerPlayback, "plan-1", 4_800, 3, 5, 7, 48_000, 0.25, 1.0, audible = false),
            peerPlayback(report(outbound, video, audio), "plan-1", audible = false),
        )
    }

    @Test
    fun `a stream without every counter reports nothing`() {
        assertNull(peerPlayback(report(), "plan-1", audible = true))
        for (name in counters.keys - "kind") {
            assertNull(name, peerPlayback(report(RTCStats(0, "inbound-rtp", "a", counters - name)), "plan-1", true))
        }
    }
}
