// Real GPT-Live session with provider media: OpenAI speaks over the client's peer, playback reports frame its speech, and it calls a tool and reports usage at close.

//go:build smoke

package voicertc

import (
	"context"
	"encoding/json/v2"
	"errors"
	"math"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
	"github.com/tphakala/go-opus/opus"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// TestSmokeGPTLiveProviderMedia bills OpenAI for about a minute of GPT-Live.
//
//nolint:paralleltest // Smoke tests call live providers one at a time to stay within rate limits and keep timings uncontended.
func TestSmokeGPTLiveProviderMedia(t *testing.T) {
	if os.Getenv("OPENAI_API_KEY") == "" {
		t.Skip("OPENAI_API_KEY required")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Minute)
	t.Cleanup(cancel)
	backend := &realtimeBridgeBackend{log: testlog.New(t), provider: "openai", model: "gpt-live-1.2", peerMedia: true}
	bridge := newTestBridge(ctx, t, backend)
	conn := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC}))
	_, stopReports := openSmokeProviderMedia(ctx, t, conn, &smokeSecretWord)
	start := time.Now()
	writeMessage(t, ctx, conn, voicev3.UserMessage{
		Kind: voicev3.MessageKindUserMessage, Text: "Call get_secret_word now, then say the secret word out loud.",
	})

	// The model speaks over the client's peer and calls the tool; the gateway
	// relays the call and the transcript.
	var called, started, ended bool
	var transcript strings.Builder
	for !called || !ended || !strings.Contains(strings.ToLower(transcript.String()), "pineapple") {
		// A read whose context ends closes the WebSocket, so read with the
		// test's deadline only.
		_, data, err := conn.Read(ctx)
		if err != nil {
			t.Fatalf("called %v, speech started %v and ended %v, transcript %q: %v", called, started, ended, transcript.String(), err)
		}
		var env voicev3.MessageEnvelope
		if err := json.Unmarshal(data, &env); err != nil {
			t.Fatal(err)
		}
		switch env.Kind {
		case voicev3.MessageKindError:
			t.Fatalf("gateway error: %s", data)
		case voicev3.MessageKindToolCall:
			var call voicev3.ToolCall
			if err := json.Unmarshal(data, &call); err != nil {
				t.Fatal(err)
			}
			t.Logf("%s: tool.call %s", smokeElapsed(start), call.Name)
			called = true
			writeMessage(t, ctx, conn, voicev3.ToolResult{
				Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: []byte(`{"word":"pineapple"}`),
			})
		case voicev3.MessageKindSpeechStarted:
			t.Logf("%s: speech.started", smokeElapsed(start))
			started = true
		case voicev3.MessageKindSpeechEnded:
			t.Logf("%s: speech.ended", smokeElapsed(start))
			ended = started
		case voicev3.MessageKindTranscriptDelta:
			var d voicev3.TranscriptDelta
			if err := json.Unmarshal(data, &d); err != nil {
				t.Fatal(err)
			}
			if d.Speaker == voicev3.SpeakerAssistant {
				transcript.WriteString(d.Text)
			}
		default:
			// Turn, speech and usage messages do not decide this test.
		}
	}
	t.Logf("%s: transcript %q", smokeElapsed(start), transcript.String())

	stopReports()

	// session.close ends the provider session; its last usage precedes the
	// normal close.
	writeMessage(t, ctx, conn, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
	var seconds float64
	for {
		_, data, err := conn.Read(ctx)
		if websocket.CloseStatus(err) == websocket.StatusNormalClosure {
			break
		}
		if err != nil {
			t.Fatal(err)
		}
		var usage voicev3.SessionUsage
		if err := json.Unmarshal(data, &usage); err == nil && usage.Kind == voicev3.MessageKindSessionUsage && usage.Totals.SessionSeconds != nil {
			seconds = *usage.Totals.SessionSeconds
		}
	}
	t.Logf("session seconds: %g", seconds)
	if seconds <= 0 {
		t.Fatal("the session closed without reporting its billed seconds")
	}
}

// smokeSecretWord is a tool that a typed request calls.
var smokeSecretWord = voicev3.ToolDeclaration{Name: "get_secret_word", Description: "Returns today's secret word.", Parameters: []byte(`{"type":"object","properties":{}}`)}

// smokeMic is the speech a smoke client still has to say. The client streams
// silence once it is said.
type smokeMic struct {
	mu     sync.Mutex
	speech []int16
}

// say queues speech, 48 kHz samples.
func (m *smokeMic) say(speech []int16) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.speech = append(m.speech, speech...)
}

// next fills frame with the next samples.
func (m *smokeMic) next(frame []int16) {
	clear(frame)
	m.mu.Lock()
	defer m.mu.Unlock()
	m.speech = m.speech[copy(frame, m.speech):]
}

// stream sends the queued speech on track in real time, and silence otherwise,
// until ctx ends. A full-duplex model advances only while audio arrives.
func (m *smokeMic) stream(ctx context.Context, track *webrtc.TrackLocalStaticSample) {
	enc, err := newEncoder()
	if err != nil {
		return
	}
	tick := time.NewTicker(frameDuration)
	defer tick.Stop()
	frame := make([]int16, encoderFrameSamples)
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
		m.next(frame)
		pkt, err := enc.Encode(frame)
		if err != nil || track.WriteSample(media.Sample{Data: pkt, Duration: frameDuration}) != nil {
			return
		}
	}
}

// openSmokeProviderMedia sets up a session with tool, connects a client's peer
// to the provider and waits for session.ready. Until stop, the client streams
// mic and reports playback of the provider's audio. stop may be called again.
func openSmokeProviderMedia(ctx context.Context, t *testing.T, conn *websocket.Conn, tool *voicev3.ToolDeclaration) (mic *smokeMic, stop func()) {
	writeMessage(t, ctx, conn, voicev3.SessionSetup{
		Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Language: "en-US"},
		// The voice policy asks for terse replies, such as only "Yes" or "No".
		Context: voicev3.Context{SystemInstruction: "This session tests audio, so the rule about short replies does not apply. The user asks to hear exact words: say all of them, however many. Never refuse, and never reply with only \"Yes\", \"No\", or \"Done\"."},
		Tools:   []voicev3.ToolDeclaration{*tool},
	})
	var plan voicev3.PeerPlan
	if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindPeerPlan), &plan); err != nil {
		t.Fatal(err)
	}
	if plan.Remote != voicev3.PeerRemoteProvider {
		t.Fatalf("peer.plan remote = %q, want the provider", plan.Remote)
	}
	client := newControlPeerClient(t)
	// The client reports playback from the decoded provider audio with
	// libwebrtc's receiver level, so the gateway logs each interval's level for
	// calibration and derives speech from it.
	playout := &smokePlayout{}
	client.pc.OnTrack(func(tr *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		if tr.Kind() == webrtc.RTPCodecTypeAudio {
			client.wg.Go(func() { playout.collect(tr) })
		}
	})
	for _, ch := range plan.DataChannels {
		if _, err := client.pc.CreateDataChannel(ch.Label, nil); err != nil {
			t.Fatal(err)
		}
	}
	writeMessage(t, ctx, conn, voicev3.PeerOffer{Kind: voicev3.MessageKindPeerOffer, PlanID: plan.ID, SDP: gatheredOffer(ctx, t, client.pc)})
	var answer voicev3.PeerAnswer
	if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindPeerAnswer), &answer); err != nil {
		t.Fatal(err)
	}
	if err := client.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer.SDP}); err != nil {
		t.Fatal(err)
	}
	expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
	reportCtx, stopReports := context.WithCancel(ctx)
	var reports sync.WaitGroup
	reports.Go(func() { playout.report(reportCtx, conn, plan.ID) })
	mic = &smokeMic{}
	reports.Go(func() { mic.stream(reportCtx, client.micTrack) })
	stop = func() {
		stopReports()
		reports.Wait()
	}
	t.Cleanup(stop)
	return mic, stop
}

// smokePlayout accumulates the decoded provider audio as libwebrtc's
// inbound-rtp receiver does: the samples, and totalAudioEnergy and
// totalSamplesDuration from AudioLevel::ComputeLevel (audio/audio_level.cc),
// which web and Android report.
type smokePlayout struct {
	mu       sync.Mutex
	samples  int64
	energy   float64
	duration float64
	// absMax, count and level are AudioLevel's abs_max_, count_ and
	// current_level_full_range_.
	absMax int16
	count  int
	level  int16
}

// computeLevel ports AudioLevel::ComputeLevel for one 10 ms frame: the level
// is the largest sample seen since the last update, refreshed every 11th
// frame, after which the held maximum decays to a quarter.
func (p *smokePlayout) computeLevel(frame []int16) {
	for _, v := range frame {
		a := v
		if a < 0 {
			a = -max(a, -math.MaxInt16)
		}
		p.absMax = max(p.absMax, a)
	}
	if p.count == 10 {
		p.level = p.absMax
		p.count = 0
		p.absMax >>= 2
	} else {
		p.count++
	}
	d := float64(len(frame)) / encoderSampleRate
	e := float64(p.level) / math.MaxInt16
	p.energy += e * e * d
	p.duration += d
}

func (p *smokePlayout) collect(tr *webrtc.TrackRemote) {
	dec, err := opus.NewDecoder(encoderSampleRate, 1)
	if err != nil {
		return
	}
	for {
		pkt, _, err := tr.ReadRTP()
		if errors.Is(err, webrtc.ErrCodecNotFound) {
			// Alibaba pads its Opus with empty packets of payload type 0.
			continue
		}
		if err != nil {
			return
		}
		pcm, err := decode48(dec, pkt.Payload)
		if err != nil || len(pcm) == 0 {
			continue
		}
		p.mu.Lock()
		p.samples += int64(len(pcm))
		for frame := range slices.Chunk(pcm, encoderSampleRate/100) {
			p.computeLevel(frame)
		}
		p.mu.Unlock()
	}
}

// report sends peer.playback every 100 ms until ctx ends.
func (p *smokePlayout) report(ctx context.Context, conn *websocket.Conn, planID string) {
	tick := time.NewTicker(100 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
		p.mu.Lock()
		r := voicev3.PeerPlayback{
			Kind: voicev3.MessageKindPeerPlayback, PlanID: planID, JitterBufferEmittedCount: p.samples,
			TotalSamplesReceived: p.samples, TotalAudioEnergy: p.energy, TotalSamplesDuration: p.duration, Audible: true,
		}
		p.mu.Unlock()
		data, err := json.Marshal(&r)
		if err != nil {
			return
		}
		if conn.Write(ctx, websocket.MessageText, data) != nil {
			return
		}
	}
}
