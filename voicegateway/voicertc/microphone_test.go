// Tests for DTX media-time reconstruction, RTP wraparound, one-utterance mute, and backend turn endings.

package voicertc

import (
	"bytes"
	"sync/atomic"
	"testing"
	"time"
)

func TestMicAudioClock(t *testing.T) {
	t.Parallel()
	t.Run("readDeadline", func(t *testing.T) {
		t.Parallel()
		c := micAudioClock{rate: defaultInputSampleRate}
		now := time.Now()
		if d := c.readDeadline(now); !d.IsZero() {
			t.Fatalf("deadline before the first packet = %v, want none", d)
		}
		c.receive(0, 0, 320, now)
		// The backend took longer than the grace period, while packets queued.
		if late := now.Add(400 * time.Millisecond); !c.readDeadline(late).After(late) {
			t.Fatal("an expired deadline hides the packets that already arrived")
		}
	})
	t.Run("receive", func(t *testing.T) {
		t.Parallel()
		t.Run("continuous and DTX", func(t *testing.T) {
			t.Parallel()
			c := micAudioClock{rate: defaultInputSampleRate}
			now := time.Now()
			if c.idle(now) != 0 {
				t.Fatal("synthesized audio before the microphone started")
			}
			if gap := c.receive(10, 5000, 320, now); gap != 0 {
				t.Fatalf("first packet inserted %d samples", gap)
			}
			if gap := c.receive(11, 5960, 320, now.Add(20*time.Millisecond)); gap != 0 {
				t.Fatalf("continuous packet inserted %d samples", gap)
			}
			if c.idle(now.Add(100*time.Millisecond)) != 0 {
				t.Fatal("filled normal scheduling jitter")
			}
			filled := c.idle(now.Add(200 * time.Millisecond))
			filled += c.receive(12, 24200, 320, now.Add(400*time.Millisecond))
			if filled != 5760 { // 360ms missing between the 20ms and 400ms packets.
				t.Fatalf("DTX gap filled %d samples, want 5760", filled)
			}
			if gap := c.receive(13, 25160, 320, now.Add(420*time.Millisecond)); gap != 0 {
				t.Fatalf("resumed speech inserted %d extra samples", gap)
			}
		})

		t.Run("wraparound and late packets", func(t *testing.T) {
			t.Parallel()
			c := micAudioClock{rate: defaultInputSampleRate}
			now := time.Now()
			c.receive(65535, 0xffffff00, 320, now)
			if !c.newer(0) || c.newer(65535) || c.newer(65534) {
				t.Fatal("sequence wraparound, duplicate, or reordering handled incorrectly")
			}
			if gap := c.receive(0, 704, 320, now.Add(20*time.Millisecond)); gap != 0 {
				t.Fatalf("timestamp wrap inserted %d samples", gap)
			}
			c.idle(now.Add(300 * time.Millisecond))
			// A network-delayed speech packet is still delivered even if the idle
			// clock has already advanced beyond its timestamp.
			if !c.newer(1) || c.receive(1, 1664, 320, now.Add(310*time.Millisecond)) != 0 {
				t.Fatal("late speech was rejected or preceded by additional silence")
			}
		})

		t.Run("bounded gaps", func(t *testing.T) {
			t.Parallel()
			c := micAudioClock{rate: defaultInputSampleRate}
			now := time.Now()
			c.receive(0, 0, 320, now)
			if gap := c.idle(now.Add(10 * time.Minute)); gap != 16000 {
				t.Fatalf("long idle inserted %d samples, want one second", gap)
			}
			if gap := c.idle(now.Add(10 * time.Minute)); gap != 0 {
				t.Fatalf("long idle left %d samples of immediate catch-up work", gap)
			}
			if gap := c.receive(1, 0x70000000, 320, now.Add(10*time.Minute)); gap != 16000 {
				t.Fatalf("timestamp jump inserted %d samples, want one second", gap)
			}
		})

		t.Run("turn endings during sparse packets", func(t *testing.T) {
			t.Parallel()
			c := micAudioClock{rate: defaultInputSampleRate}
			g := newRealtimeAudioGate(defaultInputSampleRate, realtimeAudioServer)
			manual := newRealtimeAudioGate(defaultInputSampleRate, realtimeAudioManual)
			v := newEnergyVAD()
			now := time.Now()
			for i := range 10 {
				pcm := testPCM(20, 2000)
				c.receive(uint16(i), uint32(i*960), 320, now.Add(time.Duration(i)*20*time.Millisecond))
				v.push(pcm)
				for range g.push(pcm) {
				}
				for range manual.push(pcm) {
				}
			}
			var endedAt, utteranceAt, manualEndedAt time.Duration
			var ends, manualEnds int
			for elapsed := 200 * time.Millisecond; elapsed <= 1500*time.Millisecond; elapsed += 20 * time.Millisecond {
				gap := c.idle(now.Add(elapsed))
				for gap > 0 {
					n := min(gap, 320)
					pcm := make([]byte, n*2)
					if utt, _ := v.push(pcm); utt != nil {
						utteranceAt = elapsed
					}
					for chunk := range g.push(pcm) {
						if chunk.end {
							ends++
							endedAt = elapsed
						}
					}
					for chunk := range manual.push(pcm) {
						if chunk.end {
							manualEnds++
							manualEndedAt = elapsed
						}
					}
					gap -= n
				}
				if elapsed == 600*time.Millisecond || elapsed == 1000*time.Millisecond {
					// Sparse Opus comfort-noise updates must not restart the tail or
					// double count silence already advanced by the wall clock.
					sequence := uint16(elapsed / (400 * time.Millisecond))
					gap := c.receive(sequence+10, uint32(elapsed/time.Millisecond*48), 320, now.Add(elapsed)) //nolint:gosec // Bounded fixture time.
					pcm := make([]byte, (gap+320)*2)
					v.push(pcm)
					for chunk := range g.push(pcm) {
						if chunk.end {
							ends++
							endedAt = elapsed
						}
					}
				}
			}
			if utteranceAt == 0 || utteranceAt > 600*time.Millisecond {
				t.Fatalf("local utterance ended at %s, want within 400ms of speech ending", utteranceAt)
			}
			if manualEnds != 1 || manualEndedAt >= 600*time.Millisecond {
				t.Fatalf("manual stream ended %d times at %s, want one end before the first comfort-noise packet", manualEnds, manualEndedAt)
			}
			if ends != 1 || endedAt > 1400*time.Millisecond {
				t.Fatalf("Gemini stream ended %d times at %s, want one timely end", ends, endedAt)
			}
		})
	})
}

func TestMicMute(t *testing.T) {
	t.Parallel()
	const samples = defaultInputSampleRate / 50
	// stalled returns a mute whose utterance lost its packets after 100ms of
	// speech for long enough that synthesized silence ended it.
	stalled := func(t *testing.T, mode realtimeAudioMode) (*micMute, *micAudioClock) {
		c := &micAudioClock{rate: defaultInputSampleRate}
		m := &micMute{pending: &atomic.Bool{}, gate: newRealtimeAudioGate(defaultInputSampleRate, mode)}
		m.pending.Store(true)
		now := time.Now()
		for i := range 5 {
			m.packet(c.silentBefore(uint16(i), uint32(i*960), samples))
			c.receive(uint16(i), uint32(i*960), samples, now)
			m.apply(testPCM(20, 2000))
		}
		m.idle(c.idle(now.Add(1500 * time.Millisecond)))
		if m.pending.Load() {
			t.Fatal("silence did not end the utterance")
		}
		return m, c
	}
	for _, mode := range []struct {
		name string
		mode realtimeAudioMode
		// tail is the quiet that ends an utterance, in milliseconds.
		tail int
	}{
		{"manual", realtimeAudioManual, 200},
		{"server", realtimeAudioServer, 1000},
	} {
		t.Run(mode.name, func(t *testing.T) {
			t.Parallel()
			for _, tc := range []struct {
				name string
				// The first packet after the stall skips this many sequence
				// numbers and 20ms frames of media time.
				skippedPackets, skippedFrames int
				muted                         bool
			}{
				{"delayed speech", 0, 0, true},
				{"lost speech", 70, 70, true},
				{"lost speech with a short pause", 60, 65, true},
				{"pause", 0, 75, false},
				// Jitter delivers it after the synthesized silence ran past it.
				{"pause with a delayed packet", 0, 55, false},
			} {
				t.Run(tc.name, func(t *testing.T) {
					t.Parallel()
					m, c := stalled(t, mode.mode)
					pcm := testPCM(20, 2000)
					m.packet(c.silentBefore(uint16(5+tc.skippedPackets), uint32((5+tc.skippedFrames)*960), samples)) //nolint:gosec // Bounded fixture values.
					m.apply(pcm)
					if got := bytes.Equal(pcm, testPCM(20, 0)); got != tc.muted {
						t.Fatalf("speech after the stall muted = %v, want %v", got, tc.muted)
					}
					m.apply(testPCM(mode.tail, 0))
					if m.pending.Load() {
						t.Fatal("the mute outlived its utterance")
					}
				})
			}
			t.Run("second request during a pause", func(t *testing.T) {
				t.Parallel()
				m, c := stalled(t, mode.mode)
				m.pending.Store(true)
				pcm := testPCM(20, 2000)
				m.packet(c.silentBefore(5, 80*960, samples))
				m.apply(pcm)
				if !bytes.Equal(pcm, testPCM(20, 0)) {
					t.Fatal("the end of the first utterance dropped the second request")
				}
			})
		})
	}
}
