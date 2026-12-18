// Opus codec contract tests; they run in race builds too.

package voicertc

import (
	"encoding/binary"
	"math"
	"testing"

	"github.com/tphakala/go-opus/opus"
)

func TestOpusEncoder(t *testing.T) {
	t.Parallel()
	tone := make([]int16, encoderFrameSamples)
	for i := range tone {
		tone[i] = int16(12000 * math.Sin(2*math.Pi*440*float64(i)/float64(encoderSampleRate)))
	}

	t.Run("Encode", func(t *testing.T) {
		t.Parallel()
		t.Run("constrained vbr holds the bitrate target", func(t *testing.T) {
			t.Parallel()
			enc, err := newEncoder()
			if err != nil {
				t.Fatal(err)
			}
			const frames = 50
			total := 0
			for range frames {
				pkt, err := enc.Encode(tone)
				if err != nil {
					t.Fatal(err)
				}
				total += len(pkt)
			}
			// 20ms at 40kbps is 100 bytes. Unconstrained VBR, the go-opus zero
			// value, spends 193 bytes on this tone.
			if avg := total / frames; avg > 140 {
				t.Errorf("average packet = %d bytes, want 140 or less: is ConstrainedVBR set?", avg)
			}
		})

		t.Run("packet decodes back to audio", func(t *testing.T) {
			t.Parallel()
			enc, err := newEncoder()
			if err != nil {
				t.Fatal(err)
			}
			dec, err := newDecoder(defaultInputSampleRate)
			if err != nil {
				t.Fatal(err)
			}
			pkt, err := enc.Encode(tone)
			if err != nil {
				t.Fatal(err)
			}
			pcm, err := dec.Decode(pkt)
			if err != nil {
				t.Fatal(err)
			}
			if len(pcm) != defaultInputSampleRate/50 {
				t.Fatalf("samples = %d, want %d", len(pcm), defaultInputSampleRate/50)
			}
			var energy float64
			for _, s := range pcm {
				energy += float64(s) * float64(s)
			}
			if energy /= float64(len(pcm)); energy < 1e6 {
				t.Errorf("energy = %.0f, want audible audio", energy)
			}
		})

		t.Run("upsampled tone survives a decode round trip", func(t *testing.T) {
			t.Parallel()
			const (
				freq       = 440.0
				durationMs = 200
				amplitude  = 28000.0
				samples24  = 24000 * durationMs / 1000
			)

			pcm24Bytes := make([]byte, samples24*2)
			for i := range samples24 {
				ts := float64(i) / 24000.0
				s := math.Sin(2 * math.Pi * freq * ts)
				binary.LittleEndian.PutUint16(pcm24Bytes[i*2:], uint16(int16(s*amplitude))) //nolint:gosec // fits in int16
			}

			// 24kHz → 48kHz upsampling.
			pcm48 := upsample24to48(pcm24Bytes, make([]int16, len(pcm24Bytes)))
			if len(pcm48) != samples24*2 {
				t.Fatalf("upsample: got %d samples, want %d", len(pcm48), samples24*2)
			}

			// Encode at 48kHz, 20ms frames (960 samples).
			enc, err := newEncoder()
			if err != nil {
				t.Fatalf("newEncoder: %v", err)
			}
			var packets [][]byte
			for i := 0; i+encoderFrameSamples <= len(pcm48); i += encoderFrameSamples {
				pkt, encErr := enc.Encode(pcm48[i : i+encoderFrameSamples])
				if encErr != nil {
					t.Fatalf("Encode at %d: %v", i, encErr)
				}
				packets = append(packets, pkt)
			}
			frames := len(pcm48) / encoderFrameSamples
			if len(packets) != frames {
				t.Fatalf("packets: got %d, want %d", len(packets), frames)
			}

			// Decode at 48kHz.
			dec, err := opus.NewDecoder(48000, 1)
			if err != nil {
				t.Fatalf("opus.NewDecoder: %v", err)
			}
			var decoded []int16
			for _, pkt := range packets {
				samples, decErr := decode48(dec, pkt)
				if decErr != nil {
					t.Fatalf("Decode: %v", decErr)
				}
				decoded = append(decoded, samples...)
			}

			expectedLen := frames * encoderFrameSamples
			if len(decoded) < expectedLen-1 || len(decoded) > expectedLen+1 {
				t.Fatalf("decoded length: got %d, want ~%d", len(decoded), expectedLen)
			}

			var energy float64
			for _, s := range decoded {
				energy += float64(s) * float64(s)
			}
			energy /= float64(len(decoded))
			if energy < 5e6 {
				t.Errorf("signal too quiet: energy=%.0f", energy)
			}

			crossings := countZeroCrossings(decoded)
			expectedZC := int(freq * float64(durationMs) / 1000 * 2)
			if percentDiff(crossings, expectedZC) > 25 {
				t.Errorf("zero-crossings: got %d, want %d (±25%%)", crossings, expectedZC)
			}

			t.Logf("roundtrip OK: %d frames, %d samples, energy=%.0f, zc=%d",
				frames, len(decoded), energy, crossings)
		})
	})
}

func TestOpusDecoder(t *testing.T) {
	t.Parallel()
	t.Run("Decode", func(t *testing.T) {
		t.Parallel()
		t.Run("dtx packet decodes one quiet frame", func(t *testing.T) {
			t.Parallel()
			d, err := newDecoder(defaultInputSampleRate)
			if err != nil {
				t.Fatal(err)
			}
			// A usedtx=1 client sends a TOC-only packet while the user is silent.
			// The frame length drives the microphone audio clock, so a comfort
			// noise frame must decode to exactly one 20ms frame.
			pcm, err := d.Decode([]byte{0xF8})
			if err != nil {
				t.Fatal(err)
			}
			if len(pcm) != defaultInputSampleRate/50 {
				t.Fatalf("samples = %d, want %d", len(pcm), defaultInputSampleRate/50)
			}
			for i, s := range pcm {
				if s < -100 || s > 100 {
					t.Fatalf("sample %d = %d, want quiet concealment", i, s)
				}
			}
		})

		t.Run("decodes at the negotiated rate", func(t *testing.T) {
			t.Parallel()
			d, err := newDecoder(24000)
			if err != nil {
				t.Fatal(err)
			}
			pcm, err := d.Decode([]byte{0xF8})
			if err != nil {
				t.Fatal(err)
			}
			if len(pcm) != 24000/50 {
				t.Fatalf("samples = %d, want %d", len(pcm), 24000/50)
			}
		})

		t.Run("truncated packet is an error", func(t *testing.T) {
			t.Parallel()
			d, err := newDecoder(defaultInputSampleRate)
			if err != nil {
				t.Fatal(err)
			}
			// Code 3 announces multiple frames without their length bytes.
			if _, err := d.Decode([]byte{0xFF}); err == nil {
				t.Fatal("Decode returned a nil error for a truncated packet")
			}
		})

		t.Run("empty packet is an error", func(t *testing.T) {
			t.Parallel()
			d, err := newDecoder(defaultInputSampleRate)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := d.Decode(nil); err == nil {
				t.Fatal("Decode returned a nil error for an empty packet")
			}
		})
	})
}

func countZeroCrossings(samples []int16) int {
	if len(samples) < 2 {
		return 0
	}
	n := 0
	for i := 1; i < len(samples); i++ {
		if (samples[i-1] < 0) != (samples[i] < 0) {
			n++
		}
	}
	return n
}

func percentDiff(a, b int) int {
	if b == 0 {
		if a == 0 {
			return 0
		}
		return 100
	}
	d := a - b
	if d < 0 {
		d = -d
	}
	return d * 100 / b
}
