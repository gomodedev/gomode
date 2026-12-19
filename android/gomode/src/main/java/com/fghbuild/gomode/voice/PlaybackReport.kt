// Reads the remote audio's playout counters from WebRTC stats into the peer.playback report of a provider peer.
package com.fghbuild.gomode.voice

import com.fghbuild.voicegateway.sdk.v3.MessageKind
import com.fghbuild.voicegateway.sdk.v3.PeerPlayback
import org.webrtc.RTCStatsReport

/** How often a session with a provider peer reports its playback, as voicev3.PeerPlayback requires. */
internal const val PEER_PLAYBACK_INTERVAL_MS = 100L

/**
 * Returns the peer.playback report of the inbound audio in [report], or null until libwebrtc reports
 * every counter the gateway needs. libwebrtc exposes uint64 counters as BigInteger and others as Long.
 */
internal fun peerPlayback(
    report: RTCStatsReport,
    planID: String,
    audible: Boolean,
): PeerPlayback? {
    val stat =
        report.statsMap.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }
            ?: return null

    fun count(name: String): Long? = (stat.members[name] as? Number)?.toLong()

    fun seconds(name: String): Double? = (stat.members[name] as? Number)?.toDouble()?.takeIf { it.isFinite() }
    return PeerPlayback(
        kind = MessageKind.PeerPlayback,
        planID = planID,
        jitterBufferEmittedCount = count("jitterBufferEmittedCount") ?: return null,
        removedSamplesForAcceleration = count("removedSamplesForAcceleration") ?: return null,
        insertedSamplesForDeceleration = count("insertedSamplesForDeceleration") ?: return null,
        concealedSamples = count("concealedSamples") ?: return null,
        totalSamplesReceived = count("totalSamplesReceived") ?: return null,
        totalAudioEnergy = seconds("totalAudioEnergy") ?: return null,
        totalSamplesDuration = seconds("totalSamplesDuration") ?: return null,
        audible = audible,
    )
}
