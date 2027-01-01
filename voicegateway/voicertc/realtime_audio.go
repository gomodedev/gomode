// Shared incremental microphone gating for manual turns and server VAD.

package voicertc

import (
	"encoding/binary"
	"iter"
	"slices"
)

type realtimeAudioMode uint8

// quietRMS is the PCM16 RMS at or below which audio is near-silent, about
// -50 dBFS.
const quietRMS = 100

const (
	realtimeAudioManual realtimeAudioMode = iota
	realtimeAudioServer
)

type realtimeAudioChunk struct {
	audio      []byte
	start, end bool
}

// realtimeAudioGate frames PCM into 20ms chunks and retains at most 200ms of
// preroll plus one partial frame. Manual turns require 100ms of speech
// and end after 200ms of quiet. Server VAD receives even brief quiet speech and
// a 1s tail before pausing, so the provider owns turns and interruptions.
// Its owner serializes pushes. Yielded audio is borrowed until advancing the
// iterator; streaming never waits for a complete utterance.
//
// TODO: Judge the end of a manual turn with a turn-completion model, such as
// https://github.com/pipecat-ai/smart-turn, if 200ms of quiet ends turns at the
// wrong time. Record consented microphone turns with mid-sentence pauses, noise,
// and short commands, and count the turns cut early or ended late. If either is
// common, run the model on the last seconds of audio only after a pause, and
// keep a maximum wait and a manual cancel. energyVAD ends staged audio turns
// after the same quiet, so change both.
type realtimeAudioGate struct {
	frameBytes int
	mode       realtimeAudioMode
	partial    []byte
	preroll    []byte
	onset      int
	quiet      int
	active     bool
}

func newRealtimeAudioGate(rate int, mode realtimeAudioMode) realtimeAudioGate {
	return realtimeAudioGate{frameBytes: rate * 2 / 50, mode: mode}
}

func (g *realtimeAudioGate) push(pcm []byte) iter.Seq[realtimeAudioChunk] {
	return func(yield func(realtimeAudioChunk) bool) {
		onsetFrames, tailFrames := 5, 10
		if g.mode == realtimeAudioServer {
			onsetFrames, tailFrames = 1, 50
		}
		for len(pcm) > 0 {
			n := min(g.frameBytes-len(g.partial), len(pcm))
			g.partial = append(g.partial, pcm[:n]...)
			pcm = pcm[n:]
			if len(g.partial) != g.frameBytes {
				continue
			}
			frame := g.partial
			g.partial = g.partial[:0]
			voiced := g.voiced(frame)
			if !g.active {
				if voiced {
					g.onset++
				} else {
					g.onset = 0
				}
				// Manual onset audio belongs to the bounded preroll. Server VAD
				// instead receives its full idle prefix before the trigger frame.
				if g.onset < onsetFrames || g.mode == realtimeAudioManual {
					if len(g.preroll) == 10*g.frameBytes {
						copy(g.preroll, g.preroll[g.frameBytes:])
						g.preroll = g.preroll[:len(g.preroll)-g.frameBytes]
					}
					g.preroll = append(g.preroll, frame...)
				}
				if g.onset < onsetFrames {
					continue
				}
				g.active = true
				g.quiet = 0
				start := true
				if len(g.preroll) > 0 {
					if !yield(realtimeAudioChunk{audio: g.preroll, start: true}) {
						return
					}
					start = false
				}
				g.preroll = g.preroll[:0]
				if g.mode == realtimeAudioServer && !yield(realtimeAudioChunk{audio: frame, start: start}) {
					return
				}
			} else {
				if voiced {
					g.quiet = 0
				} else {
					g.quiet++
				}
				end := g.quiet >= tailFrames
				if !yield(realtimeAudioChunk{audio: frame, end: end}) {
					return
				}
				if end {
					g.active = false
					g.onset = 0
					g.quiet = 0
				}
			}
		}
	}
}

// silenceTurn replaces audio through the end of an utterance with silence.
// Stop at that boundary even when one packet contains several frames.
func (g *realtimeAudioGate) silenceTurn(pcm []byte) bool {
	for len(pcm) > 0 {
		n := min(g.frameBytes-len(g.partial), len(pcm))
		var ended bool
		for chunk := range g.push(pcm[:n]) {
			ended = chunk.end
		}
		clear(pcm[:n])
		if ended {
			return true
		}
		pcm = pcm[n:]
	}
	return false
}

// clone returns a copy that later pushes to g leave unchanged.
func (g *realtimeAudioGate) clone() realtimeAudioGate {
	c := *g
	c.partial = slices.Clone(g.partial)
	c.preroll = slices.Clone(g.preroll)
	return c
}

func (g *realtimeAudioGate) voiced(frame []byte) bool {
	if g.mode == realtimeAudioServer {
		// Noise and quiet speech pass through so the provider owns
		// classification. This gate only suppresses near-silent audio.
		return frameRMS(frame) > quietRMS
	}
	var energy int64
	for i := 0; i < len(frame); i += 2 {
		sample := int64(int16(binary.LittleEndian.Uint16(frame[i:]))) //nolint:gosec // PCM16LE samples are signed bit patterns.
		if sample < 0 {
			sample = -sample
		}
		energy += sample
	}
	return energy/int64(len(frame)/2) >= 500
}

// finish preserves an active turn's partial frame before an ordered text turn.
// Zero padding retains its samples while honoring the provider's PCM framing.
func (g *realtimeAudioGate) finish() []byte {
	var tail []byte
	if len(g.partial) > 0 {
		tail = make([]byte, g.frameBytes)
		copy(tail, g.partial)
	}
	g.partial, g.preroll = nil, nil
	g.onset, g.quiet = 0, 0
	g.active = false
	return tail
}
