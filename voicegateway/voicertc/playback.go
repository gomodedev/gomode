// Assistant speech boundaries: byte-positioned in the paced RTP playback loop, or derived from provider-media playback reports.

package voicertc

import (
	"math"

	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// backendSpeechSink opts native realtime speech into common playback events.
// Generation completion queues a boundary; it does not mean PCM has played.
type backendSpeechSink interface {
	addAssistantSpeechPCM(pcm []byte)
	finishAssistantSpeech()
	assistantAudioPending() bool
}

type speechBoundary struct {
	offset int64
	kind   voicev3.MessageKind
}

// assistantSpeechPlayback is protected by session.audioMu. Each tick completes
// the preceding RTP frame, then starts the next. No backend maintains a second
// playback clock. Clear discards the entire state together with queued PCM.
type assistantSpeechPlayback struct {
	queued     int64
	played     int64
	inflight   int
	open       bool
	boundaries []speechBoundary
}

func (p *assistantSpeechPlayback) append(n int) {
	if n == 0 {
		return
	}
	if !p.open {
		p.boundaries = append(p.boundaries, speechBoundary{offset: p.queued, kind: voicev3.MessageKindSpeechStarted})
		p.open = true
	}
	p.queued += int64(n)
}

func (p *assistantSpeechPlayback) finish() int {
	if !p.open {
		return 0
	}
	pad := int((int64(backendOutputFrameBytes) - p.queued%int64(backendOutputFrameBytes)) % int64(backendOutputFrameBytes))
	p.queued += int64(pad)
	p.boundaries = append(p.boundaries, speechBoundary{offset: p.queued, kind: voicev3.MessageKindSpeechEnded})
	p.open = false
	return pad
}

func (p *assistantSpeechPlayback) tick(frameAvailable bool) []voicev3.MessageKind {
	p.played += int64(p.inflight)
	p.inflight = 0
	var events []voicev3.MessageKind
	for len(p.boundaries) > 0 {
		b := p.boundaries[0]
		if b.offset > p.played || b.kind == voicev3.MessageKindSpeechStarted && !frameAvailable {
			break
		}
		events = append(events, b.kind)
		p.boundaries = p.boundaries[1:]
	}
	if frameAvailable {
		p.inflight = backendOutputFrameBytes
	}
	return events
}

func (p *assistantSpeechPlayback) pending() bool { return p.played < p.queued || p.inflight != 0 }

// Speech thresholds of provider-media playback reports.
//
// One gpt-live-1.2 session of TestSmokeGPTLiveProviderMedia (2026-12-19), whose
// gateway logs each report interval at debug as "voicertc: provider playback",
// supports both values: the 100 ms intervals before speech peaked at a level
// of 0.003, speech ran from 0.08 to 0.24 with its onset and fade crossing
// 0.01, and the pause between the reply's two sentences lasted 0.3 s. Rerun it
// to recalibrate for another model or voice.
const (
	// playbackSpeechLevel is the mean audio level above which a report
	// interval carries speech: about -40 dBFS. libwebrtc derives the level of
	// each 10 ms block from its peak sample, so decoded silence stays far
	// below it.
	playbackSpeechLevel = 0.01
	// playbackSpeechTail is the quiet audio, in seconds, that ends assistant
	// speech, as assistantSpeechTail does for gateway media.
	playbackSpeechTail = 1.0
	// playbackDropTail bounds the audio, in seconds, that a client still plays
	// from its jitter buffer after the provider dropped a reply. In a
	// gpt-realtime-2.1-mini session of TestSmokeGPTRealtimeProviderMedia
	// (2026-12-20), it turned quiet for good 0.4 s after the drop, and may pause
	// before that. The same log shows a quiet interval between the first text of
	// each reply that follows silence and its audio.
	playbackDropTail = 1.0
)

// providerPlayback derives the assistant's speech.started and speech.ended
// from the peer.playback reports of a provider-media client, and mutes the
// speech of a provider that cannot cancel, which a turn.cancel interrupts,
// until that speech ends.
//
// The provider's audio is speech while the audio level of the reported
// intervals exceeds playbackSpeechLevel, and for playbackSpeechTail of audio
// after it. The client hears speech while it is speech, audible and not
// muted; speech.started and speech.ended mark that. A replacement plan
// carries the state over to its new peer connection. session.playbackMu
// guards it.
type providerPlayback struct {
	// planID is the session's current provider plan.
	planID string
	// last is the previous report of planID, valid when have is set.
	last voicev3.PeerPlayback
	have bool
	// loud reports provider speech; quiet is the audio time, in seconds,
	// since its last loud interval.
	loud  bool
	quiet float64
	// dropped is the rest, in seconds, of the audio that may still come from a
	// reply the provider dropped, and is no new speech. replying reports that
	// the provider produced output since: the next quiet interval then separates
	// the dropped reply from the new one.
	// A new reply that follows without a quiet interval is reported late, or not
	// at all when it is shorter than this rest.
	dropped  float64
	replying bool
	// speaking reports that speech.started was sent without its speech.ended.
	speaking bool
	// muted reports that peer.output muted the plan's audio.
	muted bool
	// level and interval are the audio level and the duration, in seconds, of
	// the interval the last report closed; interval is 0 when it set the
	// baseline. They feed the calibration log.
	level, interval float64
}

// report folds r into the state and returns the gateway messages it causes,
// in order. It ignores a report for another plan: one in flight when a
// replacement plan reached the client.
func (p *providerPlayback) report(r *voicev3.PeerPlayback) []any {
	if r.PlanID != p.planID {
		return nil
	}
	prev, have := p.last, p.have
	p.last = *r
	p.have = true
	dd := r.TotalSamplesDuration - prev.TotalSamplesDuration
	de := r.TotalAudioEnergy - prev.TotalAudioEnergy
	// A first report, or counters that went backwards, only set the baseline.
	p.level, p.interval = 0, 0
	if have && dd > 0 && de >= 0 {
		p.level, p.interval = math.Sqrt(de/dd), dd
		loud := de/dd > playbackSpeechLevel*playbackSpeechLevel
		switch {
		case p.dropped > 0:
			p.dropped -= dd
			if !loud && p.replying {
				p.dropped = 0
			}
		case loud:
			p.loud = true
			p.quiet = 0
		case p.loud:
			p.quiet += dd
			if p.quiet >= playbackSpeechTail {
				p.loud = false
			}
		}
	}
	var out []any
	if p.muted && !p.loud && p.dropped <= 0 {
		p.muted = false
		out = append(out, &voicev3.PeerOutput{Kind: voicev3.MessageKindPeerOutput, PlanID: p.planID, Muted: false})
	}
	return p.update(out, r.Audible)
}

// replan moves the state to plan id, whose new peer connection replaces the
// previous one; speech, if any, continues on it. The new connection's
// counters start over, so its first report sets a new baseline. It returns
// the peer.output that keeps muted speech muted on the new connection, whose
// playback starts unmuted.
func (p *providerPlayback) replan(id string) []any {
	p.planID = id
	p.have = false
	if !p.muted {
		return nil
	}
	return []any{&voicev3.PeerOutput{Kind: voicev3.MessageKindPeerOutput, PlanID: id, Muted: true}}
}

// cancel mutes the provider's speech, if any, until it ends, and returns the
// gateway messages it causes, in order: peer.output, speech.ended and
// interrupted.
func (p *providerPlayback) cancel() []any {
	if !p.loud || p.muted {
		return nil
	}
	p.muted = true
	out := p.update([]any{&voicev3.PeerOutput{Kind: voicev3.MessageKindPeerOutput, PlanID: p.planID, Muted: true}}, false)
	return append(out, &voicev3.Interrupted{Kind: voicev3.MessageKindInterrupted})
}

// drop ends the provider's speech, if any, whose rest the provider dropped, and
// returns the speech.ended it causes, if any. The reports lag the provider: the
// client may play the start of the dropped reply only after this.
func (p *providerPlayback) drop() []any {
	p.loud = false
	p.dropped = playbackDropTail
	p.replying = false
	return p.update(nil, true)
}

// update appends to out the speech event that a change of what the client
// hears causes.
func (p *providerPlayback) update(out []any, audible bool) []any {
	speaking := p.loud && audible && !p.muted
	if speaking == p.speaking {
		return out
	}
	p.speaking = speaking
	if speaking {
		return append(out, &voicev3.SpeechStarted{Kind: voicev3.MessageKindSpeechStarted, Speaker: voicev3.SpeakerAssistant})
	}
	return append(out, &voicev3.SpeechEnded{Kind: voicev3.MessageKindSpeechEnded, Speaker: voicev3.SpeakerAssistant})
}
