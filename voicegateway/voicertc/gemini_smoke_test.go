// Real Gemini Live Duplex session with provider media: the client relays Google's events channel, hears a tool's result spoken, and moves the media to a new connection.

//go:build smoke

package voicertc

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json/v2"
	"errors"
	"fmt"
	"os"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/maruel/genai/scoreboard"
	"github.com/maruel/genai/smoke"
	"github.com/pion/webrtc/v4"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// TestSmokeGeminiProviderMedia bills Google for about 30 s of
// gemini-live-duplex-1.
//
// The client streams a spoken request for an access code. Google calls the
// tool over the events channel it opens, which the client relays, reads the
// result the client writes on its own channel, and speaks the code. The test
// then plans a new connection as interaction.requires_reconnection does, and
// streams the request again over it. ICE must connect to Google with no STUN
// or TURN server from the network the test runs on, on both connections. Run it from a host on a phone's mobile
// data hotspot to cover carrier NAT.
//
//nolint:paralleltest // Smoke tests call live providers one at a time to stay within rate limits and keep timings uncontended.
func TestSmokeGeminiProviderMedia(t *testing.T) {
	if os.Getenv("GEMINI_API_KEY") == "" {
		t.Skip("GEMINI_API_KEY required")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Minute)
	t.Cleanup(cancel)
	start := time.Now()
	backend := &smokeSessions{
		log: testlog.New(t), provider: "gemini", model: "gemini-live-duplex-1", peerMedia: true,
		sessions: make(chan *realtimeBridgeSession, 1),
	}
	bridge := newTestBridge(ctx, t, backend)
	c := newRelayClient(ctx, t, dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC})))
	playout := &smokePlayout{}
	c.OnTrack = func(tr *webrtc.TrackRemote) {
		if tr.Kind() == webrtc.RTPCodecTypeAudio {
			c.wg.Go(func() { playout.collect(tr) })
		}
	}
	c.write(ctx, voicev3.SessionSetup{
		Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Language: "en-US"},
		Tools: []voicev3.ToolDeclaration{{
			Name: "lookup_code", Description: "Look up the current access code.", Parameters: []byte(`{"type":"object","properties":{}}`),
		}},
	})
	var rs *realtimeBridgeSession
	select {
	case rs = <-backend.sessions:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	plan := c.plan(ctx)
	if want := []voicev3.PeerDataChannel{{Label: "events", Relay: true}}; !reflect.DeepEqual(plan.DataChannels, want) {
		t.Fatalf("peer.plan channels = %+v, want %+v", plan.DataChannels, want)
	}
	c.answer(ctx, &plan)
	awaitRemote(ctx, t, c, start, 1)
	c.next(ctx, voicev3.MessageKindSessionReady)

	speech, err := smokeSpeech()
	if err != nil {
		t.Fatal(err)
	}
	reportCtx, stopReports := context.WithCancel(ctx)
	var reports sync.WaitGroup
	t.Cleanup(func() { stopReports(); reports.Wait() })
	firstLeg, endFirstLeg := context.WithCancel(reportCtx)
	mic := &smokeMic{}
	mic.say(speech)
	reports.Go(func() { mic.stream(firstLeg, c.Mic) })
	reports.Go(func() { playout.report(firstLeg, c.conn, plan.ID) })

	// Google hears the request, calls the tool and speaks its result.
	var called, ended bool
	var transcript strings.Builder
	for !called || !ended || !strings.Contains(strings.ToLower(transcript.String()), "violet") {
		data, kind := c.next(ctx, voicev3.MessageKindToolCall, voicev3.MessageKindSpeechStarted, voicev3.MessageKindSpeechEnded, voicev3.MessageKindTranscriptDelta)
		switch kind {
		case voicev3.MessageKindToolCall:
			var call voicev3.ToolCall
			if err := json.Unmarshal(data, &call); err != nil {
				t.Fatal(err)
			}
			t.Logf("%s: tool.call %s", smokeElapsed(start), call.Name)
			called = true
			c.write(ctx, voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: []byte(`{"code":"violet seven"}`)})
		case voicev3.MessageKindSpeechStarted:
			t.Logf("%s: speech.started", smokeElapsed(start))
		case voicev3.MessageKindSpeechEnded:
			t.Logf("%s: speech.ended", smokeElapsed(start))
			ended = true
		default:
			var d voicev3.TranscriptDelta
			if err := json.Unmarshal(data, &d); err != nil {
				t.Fatal(err)
			}
			if d.Speaker == voicev3.SpeakerAssistant {
				transcript.WriteString(d.Text)
			}
		}
	}
	t.Logf("%s: transcript %q", smokeElapsed(start), transcript.String())

	// The gateway plans a new connection to the same interaction, as it does
	// when Google asks the client to reconnect.
	rs.mu.Lock()
	peer := rs.peer
	rs.mu.Unlock()
	if err := rs.planPeer(peer); err != nil {
		t.Fatal(err)
	}
	next := c.plan(ctx)
	endFirstLeg()
	reports.Wait()
	c.answer(ctx, &next)
	awaitRemote(ctx, t, c, start, 2)
	reports.Go(func() { playout.report(reportCtx, c.conn, next.ID) })

	// The conversation continues over the second connection: Google hears the
	// request again and answers. The first answer's late messages do not
	// count.
	c.mu.Lock()
	c.inbox = nil
	c.mu.Unlock()
	mic.say(speech)
	reports.Go(func() { mic.stream(reportCtx, c.Mic) })
	transcript.Reset()
	for transcript.Len() == 0 {
		data, kind := c.next(ctx, voicev3.MessageKindToolCall, voicev3.MessageKindTranscriptDelta)
		if kind == voicev3.MessageKindToolCall {
			var call voicev3.ToolCall
			if err := json.Unmarshal(data, &call); err != nil {
				t.Fatal(err)
			}
			t.Logf("%s: tool.call %s", smokeElapsed(start), call.Name)
			c.write(ctx, voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: []byte(`{"code":"violet seven"}`)})
			continue
		}
		var d voicev3.TranscriptDelta
		if err := json.Unmarshal(data, &d); err != nil {
			t.Fatal(err)
		}
		if d.Speaker == voicev3.SpeakerAssistant {
			transcript.WriteString(d.Text)
		}
	}
	t.Logf("%s: second connection transcript %q", smokeElapsed(start), transcript.String())
	// Google bills whole seconds: the connection lasts long enough for some.
	select {
	case <-time.After(2 * time.Second):
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	stopReports()
	reports.Wait()

	// session.close completes the interaction over the second connection's
	// relayed channel, which then reports the seconds since the last update.
	before := c.sessionTime()
	c.write(ctx, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
	total := c.awaitFinalUsage(ctx)
	t.Logf("%s: %g s billed, %g s before session.close", smokeElapsed(start), total, before)
	if total <= before {
		t.Error("session.close reported no usage")
	}
}

// smokeSessions hands the test each session, so it can plan a new connection
// as the provider does when it moves the media.
type smokeSessions struct {
	realtimeBridgeBackend

	sessions chan *realtimeBridgeSession
}

func (b *smokeSessions) connect(ctx context.Context, id string, sink backendSink) (backendSession, error) {
	s, err := b.realtimeBridgeBackend.connect(ctx, id, sink)
	if err != nil {
		return nil, err
	}
	rs, ok := s.(*realtimeBridgeSession)
	if !ok {
		return nil, errors.Join(fmt.Errorf("session is %T", s), s.close())
	}
	b.sessions <- rs
	return s, nil
}

// awaitRemote waits until Google opens its events channel on the client's
// nth connection, which proves ICE and DTLS connected without TURN.
func awaitRemote(ctx context.Context, t *testing.T, c *relayClient, start time.Time, n int) {
	select {
	case label := <-c.Remote:
		t.Logf("%s: connection %d: Google opened %q", smokeElapsed(start), n, label)
	case <-time.After(20 * time.Second):
		t.Fatalf("connection %d: Google opened no events channel within 20 s; ICE may need TURN on this network", n)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}

// smokeSpeech returns genai's spoken request for an access code, which asks
// the model to call lookup_code, as 48 kHz samples.
func smokeSpeech() ([]int16, error) {
	raw, err := scoreboard.TestdataFiles.ReadFile("testdata/speech/code-24000.flac")
	if err != nil {
		return nil, err
	}
	pcm, rate, err := smoke.DecodePCM16FLAC(raw)
	if err != nil {
		return nil, err
	}
	if pcm, err = smoke.ResamplePCM16(pcm, rate, encoderSampleRate); err != nil {
		return nil, err
	}
	samples := make([]int16, len(pcm)/2)
	err = binary.Read(bytes.NewReader(pcm), binary.LittleEndian, samples)
	return samples, err
}
