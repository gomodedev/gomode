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
		pb := &playback{p: providerPlayback{planID: "p1"}}
		pb.report = voicev3.PeerPlayback{Kind: voicev3.MessageKindPeerPlayback, PlanID: "p1", Audible: true}
		return pb
	}
	feed := func(pb *playback, level float64, n int) []string {
		out := make([]string, 0, 2)
		for range n {
			pb.report.TotalSamplesDuration += 0.1
			pb.report.TotalAudioEnergy += level * level * 0.1
			pb.report.TotalSamplesReceived += 4800
			msgs, err := pb.p.report(&pb.report)
			if err != nil {
				t.Fatal(err)
			}
			out = append(out, kinds(msgs)...)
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
		t.Run("another plan is an error", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			other := pb.report
			other.PlanID = "p0"
			if _, err := pb.p.report(&other); err == nil {
				t.Fatal("a report for another plan was accepted")
			}
		})
		t.Run("counter resets set no speech", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 1)
			pb.report.TotalSamplesDuration = 0
			pb.report.TotalAudioEnergy = 0
			if msgs, err := pb.p.report(&pb.report); err != nil || len(msgs) != 0 {
				t.Fatalf("reset counters: %v, %v", msgs, err)
			}
			if got := feed(pb, 0.2, 1); !slices.Equal(got, []string{"speech.started"}) {
				t.Fatalf("after reset: %v", got)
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
		t.Run("silence is not cancelled", func(t *testing.T) {
			t.Parallel()
			pb := newPlayback()
			feed(pb, 0, 3)
			if got := pb.p.cancel(); len(got) != 0 {
				t.Fatalf("cancel: %v", got)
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
