// Microphone RTP decoding and bounded silence reconstruction for Opus DTX gaps.

package voicertc

import (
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
	deadline  time.Time
	// rate is the decoded PCM rate the backend selected.
	rate int
}

func (c *micAudioClock) newer(sequence uint16) bool {
	return !c.started || int16(sequence-c.sequence) > 0 //nolint:gosec // RTP sequence comparison wraps at 16 bits.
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
