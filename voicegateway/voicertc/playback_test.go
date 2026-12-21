// Tests speech completion against paced PCM frame ownership, and speech derived from provider-media playback reports.

package voicertc

import (
	"slices"
	"testing"

	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

func TestAssistantSpeechPlayback(t *testing.T) {
	t.Parallel()
	t.Run("tick", func(t *testing.T) {
		t.Parallel()
		t.Run("completion follows last full and partial frame", func(t *testing.T) {
			t.Parallel()
			var p assistantSpeechPlayback
			p.append(2*backendOutputFrameBytes + 2)
			if pad := p.finish(); pad != backendOutputFrameBytes-2 {
				t.Fatalf("partial tail padding: %d", pad)
			}
			if events := p.tick(false); len(events) != 0 {
				t.Fatalf("started without RTP: %v", events)
			}
			if events := p.tick(true); !slices.Equal(events, []voicev3.MessageKind{voicev3.MessageKindSpeechStarted}) {
				t.Fatalf("start: %v", events)
			}
			for range 2 {
				if events := p.tick(true); len(events) != 0 {
					t.Fatalf("ended with PCM pending: %v", events)
				}
			}
			if !p.pending() {
				t.Fatal("last frame still playing must remain pending")
			}
			if events := p.tick(false); !slices.Equal(events, []voicev3.MessageKind{voicev3.MessageKindSpeechEnded}) {
				t.Fatalf("completion: %v", events)
			}
			if p.pending() {
				t.Fatal("completed audio retained")
			}
			if events := p.tick(false); len(events) != 0 {
				t.Fatalf("duplicate completion: %v", events)
			}
		})
		t.Run("queued generations retain distinct playback boundaries", func(t *testing.T) {
			t.Parallel()
			var p assistantSpeechPlayback
			for range 2 {
				p.append(backendOutputFrameBytes)
				if p.finish() != 0 {
					t.Fatal("unexpected padding")
				}
			}
			p.tick(true)
			if events := p.tick(true); !slices.Equal(events, []voicev3.MessageKind{voicev3.MessageKindSpeechEnded, voicev3.MessageKindSpeechStarted}) {
				t.Fatalf("boundary order: %v", events)
			}
			if events := p.tick(false); !slices.Equal(events, []voicev3.MessageKind{voicev3.MessageKindSpeechEnded}) {
				t.Fatalf("second completion: %v", events)
			}
		})
		t.Run("generation gap does not finish open speech", func(t *testing.T) {
			t.Parallel()
			var p assistantSpeechPlayback
			p.append(backendOutputFrameBytes)
			p.tick(true)
			if events := p.tick(false); len(events) != 0 {
				t.Fatalf("gap ended open stream: %v", events)
			}
			p.append(backendOutputFrameBytes)
			p.finish()
			if events := p.tick(true); len(events) != 0 {
				t.Fatalf("gap duplicated start: %v", events)
			}
			if events := p.tick(false); len(events) != 1 || events[0] != voicev3.MessageKindSpeechEnded {
				t.Fatalf("final end: %v", events)
			}
		})
	})
}

func TestProviderPlayback(t *testing.T) {
	t.Parallel()
	// playback feeds 100 ms reports at level, cumulatively, and returns the
	// kinds of the messages they cause, with peer.output's muted flag.
	type playback struct {
		p      providerPlayback
		report voicev3.PeerPlayback
	}
	newPlayback := func() *playback {
		pb := &playback{}
		if msgs := pb.p.replan("p1"); len(msgs) != 0 {
			t.Fatalf("first plan: %v", kinds(msgs))
		}
		pb.report = voicev3.PeerPlayback{Kind: voicev3.MessageKindPeerPlayback, PlanID: "p1", Audible: true}
		return pb
	}
	feed := func(pb *playback, level float64, n int) []string {
		out := make([]string, 0, 2)
		for range n {
			pb.report.TotalSamplesDuration += 0.1
			pb.report.TotalAudioEnergy += level * level * 0.1
			pb.report.TotalSamplesReceived += 4800
			out = append(out, kinds(pb.p.report(&pb.report))...)
		}
		return out
	}
	t.Run("report", func(t *testing.T) {
		t.Parallel()
		t.Run("speech starts on loud audio and ends after a quiet second", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			if got := feed(pb, 0, 5); len(got) != 0 {
				t.Fatalf("silence: %v", got)
			}
			if got := feed(pb, 0.2, 3); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("speech: %v", got)
			}
			// A pause shorter than the tail stays within the speech.
			if got := feed(pb, 0, 9); len(got) != 0 {
				t.Fatalf("pause: %v", got)
			}
			if got := feed(pb, 0.2, 1); len(got) != 0 {
				t.Fatalf("resumed speech: %v", got)
			}
			if got := feed(pb, 0, 10); !slices.Equal(got, []string{"speech.ended"}) {
				t.Fatalf("tail: %v", got)
			}
		})
		t.Run("inaudible speech is not heard", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 1)
			pb.report.Audible = false
			if got := feed(pb, 0.2, 2); len(got) != 0 {
				t.Fatalf("inaudible: %v", got)
			}
			pb.report.Audible = true
			if got := feed(pb, 0.2, 1); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("audible: %v", got)
			}
		})
		t.Run("another plan is ignored", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 1)
			other := pb.report
			other.PlanID = "p0"
			other.TotalSamplesDuration += 0.1
			other.TotalAudioEnergy += 0.2 * 0.2 * 0.1
			if msgs := pb.p.report(&other); len(msgs) != 0 {
				t.Fatalf("another plan: %v", kinds(msgs))
			}
			if got := feed(pb, 0, 1); len(got) != 0 {
				t.Fatalf("after another plan: %v", got)
			}
		})
		t.Run("counter resets set no speech", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 1)
			pb.report.TotalSamplesDuration = 0
			pb.report.TotalAudioEnergy = 0
			if msgs := pb.p.report(&pb.report); len(msgs) != 0 {
				t.Fatalf("reset counters: %v", kinds(msgs))
			}
			if got := feed(pb, 0.2, 1); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("after reset: %v", got)
			}
		})
	})
	t.Run("replan", func(t *testing.T) {
		t.Parallel()
		t.Run("speech continues on the new connection", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 1)
			if got := feed(pb, 0.2, 2); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("speech: %v", got)
			}
			if msgs := pb.p.replan("p2"); len(msgs) != 0 {
				t.Fatalf("replan: %v", kinds(msgs))
			}
			// The new connection's counters start over.
			pb.report = voicev3.PeerPlayback{Kind: voicev3.MessageKindPeerPlayback, PlanID: "p2", Audible: true}
			if got := feed(pb, 0.2, 3); len(got) != 0 {
				t.Fatalf("continued speech: %v", got)
			}
			if got := feed(pb, 0, 11); !slices.Equal(got, []string{"speech.ended"}) {
				t.Fatalf("tail: %v", got)
			}
		})
		t.Run("muted speech stays muted", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 1)
			feed(pb, 0.2, 2)
			pb.p.cancel()
			if got := kinds(pb.p.replan("p2")); !slices.Equal(got, []string{"peer.output muted"}) {
				t.Fatalf("replan: %v", got)
			}
			pb.report = voicev3.PeerPlayback{Kind: voicev3.MessageKindPeerPlayback, PlanID: "p2"}
			feed(pb, 0.2, 2)
			// Eleven reports: ten 0.1 s intervals from zero sum below 1.
			if got := feed(pb, 0, 11); !slices.Equal(got, []string{"peer.output unmuted"}) {
				t.Fatalf("speech end: %v", got)
			}
		})
	})
	t.Run("cancel", func(t *testing.T) {
		t.Parallel()
		t.Run("mutes speech until it ends", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 1)
			feed(pb, 0.2, 2)
			if got := kinds(pb.p.cancel()); !slices.Equal(got, []string{"peer.output muted", "speech.ended", "interrupted"}) {
				t.Fatalf("cancel: %v", got)
			}
			if got := pb.p.cancel(); len(got) != 0 {
				t.Fatalf("second cancel: %v", got)
			}
			// The provider keeps speaking; the client hears nothing.
			if got := feed(pb, 0.2, 5); len(got) != 0 {
				t.Fatalf("muted speech: %v", got)
			}
			pb.report.Audible = false
			if got := feed(pb, 0, 10); !slices.Equal(got, []string{"peer.output unmuted"}) {
				t.Fatalf("speech end: %v", got)
			}
			pb.report.Audible = true
			if got := feed(pb, 0.2, 1); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("next speech: %v", got)
			}
		})
		t.Run("mute outlasts a dropped reply", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 1)
			feed(pb, 0.2, 2)
			pb.p.cancel()
			if got := pb.p.drop(); len(got) != 0 {
				t.Fatalf("drop: %v", kinds(got))
			}
			// The dropped reply pauses: the mute holds until the new one follows.
			if got := slices.Concat(feed(pb, 0.2, 2), feed(pb, 0, 1), feed(pb, 0.2, 2)); len(got) != 0 {
				t.Fatalf("buffered audio: %v", got)
			}
			pb.p.replying = true
			if got := feed(pb, 0, 1); !slices.Equal(got, []string{"peer.output unmuted"}) {
				t.Fatalf("quiet: %v", got)
			}
		})
		t.Run("silence is not cancelled", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 3)
			if got := pb.p.cancel(); len(got) != 0 {
				t.Fatalf("cancel: %v", got)
			}
		})
	})
	t.Run("drop", func(t *testing.T) {
		t.Parallel()
		// spoken returns the playback of a reply that the provider dropped.
		spoken := func(t *testing.T) *playback {
			pb := newPlayback()
			feed(pb, 0, 1)
			feed(pb, 0.2, 2)
			if got := kinds(pb.p.drop()); !slices.Equal(got, []string{"speech.ended"}) {
				t.Fatalf("drop: %v", got)
			}
			return pb
		}
		t.Run("next reply is heard well within a second", func(t *testing.T) {
			t.Parallel()
			pb := spoken(t)
			// The client's jitter buffer still plays the dropped reply.
			if got := feed(pb, 0.2, 3); len(got) != 0 {
				t.Fatalf("buffered audio: %v", got)
			}
			pb.p.replying = true
			if got := feed(pb, 0, 1); len(got) != 0 {
				t.Fatalf("quiet: %v", got)
			}
			if got := feed(pb, 0.2, 1); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("next reply: %v", got)
			}
		})
		t.Run("pause in the dropped reply", func(t *testing.T) {
			t.Parallel()
			pb := spoken(t)
			if got := slices.Concat(feed(pb, 0.2, 1), feed(pb, 0, 2), feed(pb, 0.2, 3)); len(got) != 0 {
				t.Fatalf("buffered audio: %v", got)
			}
			// Without news of a reply, the tail bounds the wait.
			if got := feed(pb, 0, 6); len(got) != 0 {
				t.Fatalf("quiet: %v", got)
			}
			if got := feed(pb, 0.2, 1); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("next reply: %v", got)
			}
		})
		t.Run("next reply without a quiet interval", func(t *testing.T) {
			t.Parallel()
			pb := spoken(t)
			pb.p.replying = true
			// Twelve reports: ten 0.1 s intervals may sum below 1.
			if got := feed(pb, 0.2, 12); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("next reply: %v", got)
			}
		})
		t.Run("before the first loud report", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 3)
			if got := pb.p.drop(); len(got) != 0 {
				t.Fatalf("drop: %v", kinds(got))
			}
			if got := slices.Concat(feed(pb, 0.2, 3), feed(pb, 0, 1), feed(pb, 0.2, 1)); len(got) != 0 {
				t.Fatalf("buffered audio: %v", got)
			}
			pb.p.replying = true
			feed(pb, 0, 1)
			if got := feed(pb, 0.2, 1); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("next reply: %v", got)
			}
		})
		t.Run("a second drop forgets the reply it dropped", func(t *testing.T) {
			t.Parallel()
			pb := spoken(t)
			pb.p.replying = true
			if got := pb.p.drop(); len(got) != 0 {
				t.Fatalf("second drop: %v", kinds(got))
			}
			if got := slices.Concat(feed(pb, 0, 1), feed(pb, 0.2, 2)); len(got) != 0 {
				t.Fatalf("buffered audio: %v", got)
			}
		})
	})
}

// kinds names msgs by kind, and peer.output by its muted flag.
func kinds(msgs []any) []string {
	out := make([]string, 0, len(msgs))
	for _, m := range msgs {
		switch m := m.(type) {
		case *voicev3.PeerOutput:
			out = append(out, map[bool]string{true: "peer.output muted", false: "peer.output unmuted"}[m.Muted])
		case *voicev3.SpeechStarted:
			out = append(out, string(m.Kind))
		case *voicev3.SpeechEnded:
			out = append(out, string(m.Kind))
		case *voicev3.Interrupted:
			out = append(out, string(m.Kind))
		default:
			out = append(out, "unexpected")
		}
	}
	return out
}
