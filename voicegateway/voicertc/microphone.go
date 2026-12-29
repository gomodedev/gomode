// Microphone RTP timing, bounded silence reconstruction for Opus DTX gaps, and one-utterance mute.

package voicertc

import (
	"sync/atomic"
	"time"
)

const (
	opusRTPClockRate = 48000
	// Allow the largest Opus packet duration plus scheduling jitter before
	// advancing silence without a packet. This does not delay received audio.
	micIdleGrace = 120 * time.Millisecond
	// Only enough missing audio to finish backend silence tails is needed.
	// Bound work even after a long mute, scheduler stall, or timestamp jump.
	maxMicGapDuration = time.Second
)

// micAudioClock tracks media already delivered, including synthesized silence.
// RTP timestamps prevent counting an idle gap twice when packets resume.
// Deadlines advance silence even if no further comfort-noise packet arrives.
// Missing network audio also becomes silence; this is not a jitter buffer or
// a claim that packet absence always means the user stopped speaking.
type micAudioClock struct {
	started   bool
	sequence  uint16
	timestamp uint32
	// mediaEnd is the RTP time at which the last received packet ends.
	// timestamp runs ahead of it while idle synthesizes silence.
	mediaEnd uint32
	deadline time.Time
	// rate is the decoded PCM rate the backend selected.
	rate int
}

func (c *micAudioClock) newer(sequence uint16) bool {
	return !c.started || int16(sequence-c.sequence) > 0 //nolint:gosec // RTP sequence comparison wraps at 16 bits.
}

// readDeadline returns when to stop waiting for a packet, zero before the
// first one. It is always after now: once a deadline passes, pion reports a
// timeout without returning the packets it holds, so a reader that fell behind
// would insert silence before speech that already arrived.
func (c *micAudioClock) readDeadline(now time.Time) time.Time {
	if least := now.Add(frameDuration); c.started && c.deadline.Before(least) {
		return least
	}
	return c.deadline
}

// silentBefore returns the samples of silence between the last received packet
// and a newer one of the given length. A sender that pauses for silence advances
// only the timestamp, so a skipped sequence number is a lost packet, which may
// have held speech. Lost packets count as long as the newer one.
func (c *micAudioClock) silentBefore(sequence uint16, timestamp uint32, samples int) int {
	if !c.started {
		return 0
	}
	missing := int(int32(timestamp-c.mediaEnd)) / (opusRTPClockRate / c.rate) //nolint:gosec // RTP timestamp comparison wraps at 32 bits.
	lost := int(sequence - c.sequence - 1)
	return min(max(missing-lost*samples, 0), c.rate)
}

func (c *micAudioClock) receive(sequence uint16, timestamp uint32, samples int, now time.Time) int {
	gap := 0
	if c.started {
		delta := int32(timestamp - c.timestamp) //nolint:gosec // RTP timestamp comparison wraps at 32 bits.
		if delta > 0 {
			gap = min(int(delta)/(opusRTPClockRate/c.rate), c.rate)
		}
	}
	c.started = true
	c.sequence = sequence
	c.timestamp = timestamp + uint32(samples*(opusRTPClockRate/c.rate)) //nolint:gosec // Decoded packets are bounded to 120ms; RTP timestamps wrap.
	c.mediaEnd = c.timestamp
	c.deadline = now.Add(time.Duration(samples)*time.Second/time.Duration(c.rate) + micIdleGrace)
	return gap
}

func (c *micAudioClock) idle(now time.Time) int {
	if !c.started || now.Before(c.deadline) {
		return 0
	}
	frames := int64(now.Sub(c.deadline)/frameDuration) + 1
	c.deadline = c.deadline.Add(time.Duration(frames) * frameDuration)
	c.timestamp += uint32(frames * (opusRTPClockRate / 50)) //nolint:gosec // RTP media time intentionally wraps, including across long idle gaps.
	maxGap := c.rate * int(maxMicGapDuration/time.Second)
	return int(min(frames*int64(c.rate)/50, int64(maxGap)))
}

// micMute silences one microphone utterance before it reaches the backend.
//
// Silence synthesized while no packet arrives ends the utterance only until the
// next packet, which shows how much of that time was silence. When it was not
// enough to end the utterance, the mute resumes, so speech after a stall or a
// loss stays muted.
type micMute struct {
	// pending is set by the client's request and cleared at the utterance's end.
	pending *atomic.Bool
	gate    realtimeAudioGate
	// beforeIdle is the gate at the last packet, once a pending mute has gone
	// through synthesized silence. idleEnded reports that this silence ended it.
	beforeIdle *realtimeAudioGate
	idleEnded  bool
}

// apply silences pcm up to the end of the utterance to ignore, and reports
// whether pcm reached that end.
func (m *micMute) apply(pcm []byte) bool {
	if !m.pending.Load() || !m.gate.silenceTurn(pcm) {
		return false
	}
	m.pending.Store(false)
	return true
}

// idle accounts for silence synthesized while no packet arrives.
func (m *micMute) idle(samples int) {
	if !m.pending.Load() {
		return
	}
	if m.beforeIdle == nil {
		g := m.gate.clone()
		m.beforeIdle = &g
	}
	if m.apply(make([]byte, samples*2)) {
		m.idleEnded = true
	}
}

// packet accounts for the silence before a received packet, in place of the
// silence synthesized since the previous one.
func (m *micMute) packet(silent int) {
	// The client asked again after the synthesized silence ended the utterance.
	again := m.idleEnded && m.pending.Load()
	if m.beforeIdle != nil {
		m.gate = *m.beforeIdle
		m.pending.Store(true)
	}
	m.beforeIdle = nil
	m.idleEnded = false
	if m.apply(make([]byte, silent*2)) && again {
		m.pending.Store(true)
	}
}
