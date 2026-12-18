// Tests provider-neutral gateway policy through genai's realtime transport.

package voicertc

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"reflect"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/gomodedev/gomode/internal/testlog"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	"github.com/maruel/genai"
	"github.com/maruel/genai/providers/gemini"
	"github.com/maruel/genai/providers/openaibase"
	"github.com/maruel/genai/providers/openairesponses"
)

func TestRealtimeTranscript(t *testing.T) {
	t.Parallel()
	t.Run("consume", func(t *testing.T) {
		t.Parallel()
		var transcript realtimeTranscript
		for _, pair := range []struct {
			event genai.RealtimeEvent
			want  string
		}{{genai.RealtimeEvent{Content: genai.RealtimeContent{Text: "a"}}, "a"}, {genai.RealtimeEvent{Content: genai.RealtimeContent{Text: "a", Final: true}}, ""}, {genai.RealtimeEvent{Content: genai.RealtimeContent{Text: "first"}}, "first"}, {genai.RealtimeEvent{Content: genai.RealtimeContent{Text: "corrected", Final: true}}, ""}, {genai.RealtimeEvent{Content: genai.RealtimeContent{Text: "new", Final: true}}, "new"}} {
			if got := transcript.consume(&pair.event); got != pair.want {
				t.Fatalf("consume: %q want %q", got, pair.want)
			}
		}
	})
}

// geminiTranscriptBarrier pauses gateway delivery after genai has decoded a
// frame, exposing the cancellation/result race without scheduling assumptions.
func TestGatewayRealtimeTools(t *testing.T) {
	t.Parallel()
	t.Run("cancellation history is bounded without unsafe ID reuse", func(t *testing.T) {
		t.Parallel()
		var tools gatewayRealtimeTools
		calls := make([]genai.ToolCall, 1024)
		ids := make([]string, len(calls))
		for i := range calls {
			ids[i] = fmt.Sprintf("call-%d", i)
			calls[i] = genai.ToolCall{ID: ids[i], Name: "lookup"}
		}
		if err := tools.register(calls); err != nil {
			t.Fatal(err)
		}
		if _, err := tools.cancel(ids); err != nil {
			t.Fatal(err)
		}
		if err := tools.register(calls[:1]); err == nil {
			t.Fatal("reused cancelled tool ID")
		}
		if err := tools.register([]genai.ToolCall{{ID: "extra", Name: "lookup"}}); err != nil {
			t.Fatal(err)
		}
		if _, err := tools.cancel([]string{"extra"}); err == nil {
			t.Fatal("evicted cancellation history to accept overflow")
		}
		if len(tools.cancelled) != 1024 || len(tools.active) != 1 {
			t.Fatal("overflow partially changed correlations")
		}
	})
	t.Run("parallel results send one batch", func(t *testing.T) {
		t.Parallel()
		var tools gatewayRealtimeTools
		calls := []genai.ToolCall{{ID: "a", Name: "lookup"}, {ID: "b", Name: "lookup"}}
		if err := tools.register(calls); err != nil {
			t.Fatal(err)
		}
		var sent []genai.RealtimeInputContent
		send := func(_ context.Context, input genai.RealtimeInput) error {
			sent = append(sent, as[genai.RealtimeInputContent](t, input))
			return nil
		}
		if err := tools.sendResult(t.Context(), send, genai.ToolCallResult{ID: "a", Name: "lookup", Result: `{"a":1}`}); err != nil {
			t.Fatal(err)
		}
		if len(sent) != 0 {
			t.Fatalf("sent before batch completed: %+v", sent)
		}
		if err := tools.sendResult(t.Context(), send, genai.ToolCallResult{ID: "b", Name: "lookup", Result: `{"b":2}`}); err != nil {
			t.Fatal(err)
		}
		if len(sent) != 1 || len(sent[0].ToolResults) != 2 || sent[0].Generate || sent[0].ToolResults[0].ID != "a" || sent[0].ToolResults[1].ID != "b" {
			t.Fatalf("batch = %+v", sent)
		}
	})
	t.Run("failed batch retries every result", func(t *testing.T) {
		t.Parallel()
		var tools gatewayRealtimeTools
		if err := tools.register([]genai.ToolCall{{ID: "a", Name: "lookup"}, {ID: "b", Name: "lookup"}}); err != nil {
			t.Fatal(err)
		}
		fail := errors.New("send failed")
		var attempts [][]genai.ToolCallResult
		send := func(_ context.Context, input genai.RealtimeInput) error {
			content := as[genai.RealtimeInputContent](t, input)
			attempts = append(attempts, content.ToolResults)
			if len(attempts) == 1 {
				return fail
			}
			return nil
		}
		if err := tools.sendResult(t.Context(), send, genai.ToolCallResult{ID: "a", Name: "lookup", Result: `{"a":1}`}); err != nil {
			t.Fatal(err)
		}
		if err := tools.sendResult(t.Context(), send, genai.ToolCallResult{ID: "b", Name: "lookup", Result: `{"b":2}`}); !errors.Is(err, fail) {
			t.Fatalf("send error = %v, want %v", err, fail)
		}
		for _, id := range []string{"a", "b"} {
			if name, ok := tools.active[id]; !ok || name != "lookup" {
				t.Fatalf("active[%s] = %q, %v", id, name, ok)
			}
		}
		if err := tools.sendResult(t.Context(), send, genai.ToolCallResult{ID: "a", Name: "lookup", Result: `{"a":1}`}); err != nil {
			t.Fatal(err)
		}
		if err := tools.sendResult(t.Context(), send, genai.ToolCallResult{ID: "b", Name: "lookup", Result: `{"b":2}`}); err != nil {
			t.Fatal(err)
		}
		if len(attempts) != 2 || len(attempts[1]) != 2 || attempts[1][0].ID != "a" || attempts[1][1].ID != "b" {
			t.Fatalf("attempts = %+v", attempts)
		}
	})

	t.Run("cancellation invalidates the whole batch", func(t *testing.T) {
		t.Parallel()
		var tools gatewayRealtimeTools
		if err := tools.register([]genai.ToolCall{{ID: "a", Name: "lookup"}, {ID: "b", Name: "lookup"}}); err != nil {
			t.Fatal(err)
		}
		sent := 0
		send := func(context.Context, genai.RealtimeInput) error {
			sent++
			return nil
		}
		if err := tools.sendResult(t.Context(), send, genai.ToolCallResult{ID: "a", Name: "lookup", Result: "{}"}); err != nil {
			t.Fatal(err)
		}
		// a was answered, so only b still runs on the client.
		running, err := tools.cancel([]string{"a"})
		if err != nil {
			t.Fatal(err)
		}
		if !slices.Equal(running, []string{"b"}) {
			t.Fatalf("running = %v, want [b]", running)
		}
		if err := tools.sendResult(t.Context(), send, genai.ToolCallResult{ID: "b", Name: "lookup", Result: "{}"}); err != nil {
			t.Fatal(err)
		}
		if sent != 0 || len(tools.cancelled) != 2 {
			t.Fatalf("sent=%d cancelled=%v", sent, tools.cancelled)
		}
	})
	t.Run("provider cancellation marks the in-flight result", func(t *testing.T) {
		t.Parallel()
		var tools gatewayRealtimeTools
		if err := tools.register([]genai.ToolCall{{ID: "call", Name: "lookup"}}); err != nil {
			t.Fatal(err)
		}
		err := tools.sendResult(t.Context(), func(context.Context, genai.RealtimeInput) error {
			return &genai.RealtimeToolCallCancelledError{ToolCallIDs: []string{"call"}}
		}, genai.ToolCallResult{ID: "call", Name: "lookup", Result: "{}"})
		if err != nil {
			t.Fatal(err)
		}
		if tools.cancelled["call"] != "lookup" || len(tools.active) != 0 || len(tools.sending) != 0 {
			t.Fatalf("cancelled=%v active=%v sending=%v", tools.cancelled, tools.active, tools.sending)
		}
	})
	t.Run("cancellation metadata is bounded", func(t *testing.T) {
		t.Parallel()
		var tools gatewayRealtimeTools
		id := strings.Repeat("x", 64*1024)
		if err := tools.register([]genai.ToolCall{{ID: id, Name: "lookup"}}); err != nil {
			t.Fatal(err)
		}
		if _, err := tools.cancel([]string{id}); err == nil {
			t.Fatal("unbounded cancellation metadata")
		}
		if len(tools.cancelled) != 0 || len(tools.active) != 1 {
			t.Fatal("overflow changed correlations")
		}
	})
}

// realtimeEventSink notifies its single assertion reader about readiness, gateway
// messages and cancellation. Notifications coalesce; the reader checks captured state.
type realtimeEventSink struct {
	captureSink

	events     chan struct{}
	speechOpen bool
}

func (s *realtimeEventSink) backendReady(ctx context.Context) {
	s.captureSink.backendReady(ctx)
	s.signal()
}

func (s *realtimeEventSink) sendGatewayMessage(ctx context.Context, data []byte) error {
	if err := s.captureSink.sendGatewayMessage(ctx, data); err != nil {
		return err
	}
	s.signal()
	return nil
}

func (s *realtimeEventSink) sendGatewayError(ctx context.Context, message string) {
	s.captureSink.sendGatewayError(ctx, message)
	s.signal()
}

func (s *realtimeEventSink) sendTurnError(ctx context.Context, message string) {
	s.captureSink.sendTurnError(ctx, message)
	s.signal()
}

func (s *realtimeEventSink) cancelSession() {
	s.captureSink.cancelSession()
	s.signal()
}

// These playback methods model immediate consumption for adapter policy tests.
// The production RTP owner's delayed boundaries are tested independently.
func (s *realtimeEventSink) addAssistantSpeechPCM(pcm []byte) {
	s.mu.Lock()
	if !s.speechOpen {
		s.msgs = append(s.msgs, mustGatewayServerMessage(&voicev3.SpeechStarted{Kind: voicev3.MessageKindSpeechStarted, Speaker: voicev3.SpeakerAssistant}))
		s.speechOpen = true
	}
	s.pcm = append(s.pcm, pcm...)
	s.mu.Unlock()
	s.signal()
}
func (s *realtimeEventSink) finishAssistantSpeech() {
	s.mu.Lock()
	if s.speechOpen {
		s.msgs = append(s.msgs, mustGatewayServerMessage(&voicev3.SpeechEnded{Kind: voicev3.MessageKindSpeechEnded, Speaker: voicev3.SpeakerAssistant}))
		s.speechOpen = false
	}
	s.mu.Unlock()
	s.signal()
}
func (s *realtimeEventSink) assistantAudioPending() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.speechOpen
}
func (s *realtimeEventSink) clearAssistantAudio() {
	s.mu.Lock()
	s.pcm = nil
	s.speechOpen = false
	s.mu.Unlock()
	s.signal()
}

func (s *realtimeEventSink) signal() {
	select {
	case s.events <- struct{}{}:
	default:
	}
}

func (s *realtimeEventSink) waitForKind(t *testing.T, kind voicev3.MessageKind, count int) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	t.Cleanup(cancel)
	for {
		seen := 0
		for _, got := range s.kinds() {
			if got == kind {
				seen++
			}
		}
		if seen >= count {
			return
		}
		select {
		case <-s.events:
		case <-ctx.Done():
			t.Fatalf("waiting for %d %s events; got %v", count, kind, s.kinds())
		}
	}
}

func TestRealtimeBridgeSessionRetriesWithoutOutputLanguage(t *testing.T) {
	t.Parallel()
	for _, provider := range []string{"openai", "openairesponses"} {
		t.Run(provider, func(t *testing.T) {
			t.Parallel()
			var dials atomic.Int32
			updates := make(chan map[string]any, 1)
			endpoint := newRealtimeFixtureEndpoint(t, func(r *http.Request) {
				dials.Add(1)
				if r.Header.Get("Authorization") != "Bearer test-key" {
					t.Error("provider authentication did not use the HTTP header")
				}
			}, func(ctx context.Context, ws *websocket.Conn) {
				writeRealtimeFixture(t, ctx, ws, `{"type":"session.created","event_id":"e0","session":{"id":"sess_1","type":"realtime","instructions":"","output_modalities":["audio"],"audio":{"input":{"format":{"type":"audio/pcm","rate":24000},"turn_detection":null,"transcription":null},"output":{"format":{"type":"audio/pcm","rate":24000}}},"tools":[]}}`)
				update := readRealtimeFixture(t, ctx, ws)
				session, ok := update["session"].(map[string]any)
				if !ok {
					t.Errorf("setup: %v", update)
					return
				}
				updates <- update
				// Echo the requested session so genai accepts every field.
				session["id"] = "sess_1"
				b, err := json.Marshal(map[string]any{"type": "session.updated", "event_id": "e1", "session": session})
				if err != nil {
					t.Error(err)
					return
				}
				writeRealtimeFixture(t, ctx, ws, string(b))
				_, _, _ = ws.Read(ctx)
			})
			backend := &realtimeFixtureBackend{
				log: testlog.New(t), provider: provider, apiKey: "test-key", model: "gpt-realtime-2.1",
				endpoint: endpoint,
			}
			sink := &realtimeEventSink{events: make(chan struct{}, 1)}
			session, err := backend.connect(t.Context(), "gateway-fixture", sink)
			if err != nil {
				t.Fatal(err)
			}
			s := as[*realtimeBridgeSession](t, session)
			t.Cleanup(func() {
				if err := s.close(); err != nil {
					t.Error(err)
				}
			})
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","voice":{"language":"fr-CA"},"context":{"systemInstruction":"Answer briefly."}}`)); err != nil {
				t.Fatal(err)
			}
			if !sink.isReady() {
				t.Fatal("session did not become ready")
			}
			config := as[map[string]any](t, (<-updates)["session"])
			output := as[map[string]any](t, as[map[string]any](t, config["audio"])["output"])
			if _, ok := output["language"]; ok {
				t.Fatalf("audio.output carries a language: %v", output)
			}
			if instruction := as[string](t, config["instructions"]); !strings.HasSuffix(instruction, "Answer briefly.\n\nThe user speaks Canadian French. Reply in Canadian French.") {
				t.Fatalf("instructions: %q", instruction)
			}
			if n := dials.Load(); n != 1 {
				t.Fatalf("%d connections dialed, want 1", n)
			}
		})
	}
}

func TestRealtimeBridgeSessionRetriesWithoutInputLanguage(t *testing.T) {
	t.Parallel()
	// MOSS transcribes without being asked and has no input language setting, so
	// genai rejects the hint before dialing and the gateway drops it.
	var dials atomic.Int32
	endpoint := newRealtimeFixtureEndpoint(t, func(*http.Request) { dials.Add(1) }, func(ctx context.Context, ws *websocket.Conn) {
		for _, reply := range []string{
			`{"action":"session_attached","data":{"session_id":"session-1","memory_scope":"session","delegation":"none"}}`,
			`{"action":"session.updated","data":{"error":"","tools":[],"reply_language":"en"}}`,
			"",
		} {
			m := readRealtimeFixture(t, ctx, ws)
			if reply == "" {
				// Accept the requested output format as is.
				b, err := json.Marshal(map[string]any{"action": "media.configured", "data": map[string]any{
					"error": "", "profile": "custom", "playback": m["playback"],
					"input_audio":  map[string]any{"format": "pcm16", "sample_rate": 16000, "channels": 1, "framing": "s16le"},
					"output_audio": m["output_audio"],
				}})
				if err != nil {
					t.Error(err)
					return
				}
				reply = string(b)
			}
			// MOSS sends control messages as text; binary frames carry audio.
			if err := ws.Write(ctx, websocket.MessageText, []byte(reply)); err != nil {
				t.Error(err)
				return
			}
		}
		_, _, _ = ws.Read(ctx)
	})
	backend := &realtimeFixtureBackend{
		log: testlog.New(t), provider: "moss", apiKey: "test-key", model: "moss-live-1.1",
		endpoint: endpoint,
	}
	sink := &realtimeEventSink{events: make(chan struct{}, 1)}
	session, err := backend.connect(t.Context(), "gateway-fixture", sink)
	if err != nil {
		t.Fatal(err)
	}
	s := as[*realtimeBridgeSession](t, session)
	t.Cleanup(func() {
		if err := s.close(); err != nil {
			t.Error(err)
		}
	})
	if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","voice":{"language":"en-US"},"context":{"systemInstruction":"Answer briefly."}}`)); err != nil {
		t.Fatal(err)
	}
	if !sink.isReady() {
		t.Fatal("session did not become ready")
	}
	if n := dials.Load(); n != 1 {
		t.Fatalf("%d connections dialed, want 1", n)
	}
}

func TestRealtimeBridgeSessionReportsProviderErrorsAsRecoverable(t *testing.T) {
	t.Parallel()
	sink := &captureSink{}
	s := &realtimeBridgeSession{
		ctx:     t.Context(),
		sink:    sink,
		backend: &realtimeBridgeBackend{log: testlog.New(t), provider: "openai"},
	}
	if err := s.handleEvent(&genai.RealtimeEvent{
		Kind:  genai.RealtimeEventError,
		Error: &genai.RealtimeError{Code: "invalid_request", Message: "unsupported modality"},
	}); err != nil {
		t.Fatal(err)
	}
	var msg voicev3.Error
	if err := json.Unmarshal(sink.msgs[0], &msg); err != nil {
		t.Fatal(err)
	}
	if msg.Message != "openai: unsupported modality" || !msg.Recoverable {
		t.Fatalf("error = %+v, want a recoverable provider error", msg)
	}
	if sink.wasCanceled() {
		t.Fatal("recoverable provider error ended the session")
	}
}

func TestRealtimeBridgeSessionSerializesSends(t *testing.T) {
	t.Parallel()
	peer := newRealtimePeer()
	release := make(chan struct{})
	peer.sendRelease = release
	peer.sendStarted = make(chan struct{}, 1)
	s := &realtimeBridgeSession{ctx: t.Context(), realtime: peer, audioGate: newRealtimeAudioGate(defaultInputSampleRate, realtimeAudioServer)}
	micDone := make(chan error, 1)
	go func() { micDone <- s.acceptMicPCM(t.Context(), testPCM(120, 2000)) }()
	select {
	case <-peer.sendStarted:
	case <-time.After(time.Second):
		t.Fatal("microphone send did not start")
	}
	msgDone := make(chan error, 1)
	go func() {
		msgDone <- s.acceptClientMessage(t.Context(), []byte(`{"kind":"user.message","text":"after"}`))
	}()
	select {
	case sent := <-peer.sent:
		t.Fatalf("client message overtook microphone audio: %+v", sent)
	case <-time.After(20 * time.Millisecond):
	}
	close(release)
	if err := <-micDone; err != nil {
		t.Fatal(err)
	}
	if err := <-msgDone; err != nil {
		t.Fatal(err)
	}
	var sawText bool
	for !sawText {
		select {
		case sent := <-peer.sent:
			sawText = sent.text == "after"
		case <-time.After(time.Second):
			t.Fatal("client message was not sent")
		}
	}
}

func TestGatewayRealtimeToolsCancelsDuringSend(t *testing.T) {
	t.Parallel()
	var tools gatewayRealtimeTools
	if err := tools.register([]genai.ToolCall{{ID: "call", Name: "lookup_code"}}); err != nil {
		t.Fatal(err)
	}
	started := make(chan struct{})
	release := make(chan struct{})
	sendDone := make(chan error, 1)
	go func() {
		sendDone <- tools.sendResult(t.Context(), func(context.Context, genai.RealtimeInput) error {
			close(started)
			<-release
			return nil
		}, genai.ToolCallResult{ID: "call", Name: "lookup_code", Result: "{}"})
	}()
	<-started
	cancelDone := make(chan error, 1)
	go func() {
		_, err := tools.cancel([]string{"call"})
		cancelDone <- err
	}()
	select {
	case err := <-cancelDone:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("tool cancellation blocked behind send")
	}
	close(release)
	if err := <-sendDone; err != nil {
		t.Fatal(err)
	}
	tools.mu.Lock()
	defer tools.mu.Unlock()
	if name, ok := tools.cancelled["call"]; !ok || name != "lookup_code" {
		t.Fatalf("cancelled = %+v", tools.cancelled)
	}
	if _, ok := tools.active["call"]; ok {
		t.Fatalf("active = %+v", tools.active)
	}
}

func TestRealtimeBridgeBackend(t *testing.T) {
	t.Parallel()
	t.Run("setupOptions", func(t *testing.T) {
		t.Parallel()
		setup := &voicev3.SessionSetup{Voice: voicev3.VoiceConfig{Language: "fr-CA"}}
		resumed := []genai.ToolCall{{ID: "bg-1", Name: "find"}}
		geminiOpts := (&realtimeBridgeBackend{log: testlog.New(t), provider: "gemini"}).setupOptions(setup, "handle", resumed)
		if o := as[*gemini.RealtimeOption](t, geminiOpts[0]); len(geminiOpts) != 1 || !o.SessionResumption || o.ResumeHandle != "handle" || !reflect.DeepEqual(o.ResumeToolCalls, resumed) {
			t.Fatalf("Gemini options = %+v", geminiOpts)
		}
		openAIOpts := (&realtimeBridgeBackend{log: testlog.New(t), provider: "openai"}).setupOptions(setup, "", nil)
		if o, ok := openAIOpts[0].(*openairesponses.RealtimeOption); len(openAIOpts) != 1 || !ok || *o.Truncation != (openaibase.Truncation{Strategy: openaibase.TruncationRetentionRatio, Ratio: 0.8}) {
			t.Fatalf("OpenAI options = %+v", openAIOpts)
		}
		for _, provider := range []string{"gemini", "openai"} {
			opts := (&realtimeBridgeBackend{log: testlog.New(t), provider: provider, effort: genai.EffortLow}).setupOptions(setup, "", nil)
			if opts[0] != genai.EffortLow {
				t.Fatalf("%s effort option = %v", provider, opts[0])
			}
		}
		setup.IncludeReasoning = true
		for _, provider := range []string{"gemini", "openai"} {
			opts := (&realtimeBridgeBackend{log: testlog.New(t), provider: provider}).setupOptions(setup, "", nil)
			if opts[0] != genai.IncludeReasoning {
				t.Fatalf("%s omitted requested reasoning output: %v", provider, opts)
			}
		}
	})
}

func TestRealtimeBridgeSessionUsesNegotiatedMicrophoneRate(t *testing.T) {
	t.Parallel()
	peer := newRealtimePeer()
	peer.info.InputFormat = genai.AudioFormat{SampleRate: 24000}
	s := &realtimeBridgeSession{ctx: t.Context(), realtime: peer, audioGate: newRealtimeAudioGate(24000, realtimeAudioServer)}
	if got := s.inputSampleRate(); got != 24000 {
		t.Fatalf("input rate = %d, want 24000", got)
	}
	if err := s.acceptMicPCM(t.Context(), testPCMAtRate(20, 2000, 24000)); err != nil {
		t.Fatal(err)
	}
	select {
	case sent := <-peer.sent:
		if len(sent.audio) != 960 {
			t.Fatalf("audio length = %d, want 960", len(sent.audio))
		}
	case <-time.After(time.Second):
		t.Fatal("microphone audio was not sent")
	}
}

func TestRealtimeBridgeSessionHonorsAudioCommit(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name   string
		commit bool
	}{
		{name: "server VAD", commit: false},
		{name: "manual turns", commit: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			peer := newRealtimePeer()
			peer.info.InputFormat = genai.AudioFormat{SampleRate: 24000}
			peer.info.Capabilities.AudioCommit = tc.commit
			s := &realtimeBridgeSession{ctx: t.Context(), realtime: peer, audioGate: newRealtimeAudioGate(24000, realtimeAudioServer)}
			pcm := append(testPCMAtRate(100, 2000, 24000), testPCMAtRate(1000, 0, 24000)...)
			if err := s.acceptMicPCM(t.Context(), pcm); err != nil {
				t.Fatal(err)
			}
			var committed bool
			for len(peer.sent) > 0 {
				committed = committed || (<-peer.sent).commit
			}
			if committed != tc.commit {
				t.Fatalf("commit = %v, want %v", committed, tc.commit)
			}
		})
	}
}

// realtimeTestTransport routes the configured HTTP transport to a local peer.
// The real provider authentication wrapper and realtime client remain active.
type realtimeTestTransport struct {
	base     http.RoundTripper
	endpoint *url.URL
}

func (t *realtimeTestTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	clone := req.Clone(req.Context())
	u := *req.URL
	u.Scheme = t.endpoint.Scheme
	u.Host = t.endpoint.Host
	clone.URL = &u
	return t.base.RoundTrip(clone)
}

type realtimeFixtureBackend struct {
	realtimeBridgeBackend

	endpoint *url.URL
}

func newGeminiFixtureBackend(t *testing.T, script func(context.Context, *websocket.Conn)) *realtimeFixtureBackend {
	endpoint := newRealtimeFixtureEndpoint(t, func(r *http.Request) {
		if r.Header.Get("X-Goog-Api-Key") != "test-key" || r.URL.RawQuery != "" {
			t.Error("provider authentication did not use the HTTP header")
		}
	}, script)
	return &realtimeFixtureBackend{
		log: testlog.New(t), provider: "gemini", apiKey: "test-key", model: "gemini-3.8-live",
		endpoint: endpoint,
	}
}

func (b *realtimeFixtureBackend) connect(ctx context.Context, id string, sink backendSink) (backendSession, error) {
	s, err := b.realtimeBridgeBackend.connect(ctx, id, sink)
	if err != nil {
		return nil, err
	}
	rs, ok := s.(*realtimeBridgeSession)
	if !ok {
		return nil, errors.Join(fmt.Errorf("session is %T", s), s.close())
	}
	hc := rs.provider.HTTPClient()
	hc.Transport = &realtimeTestTransport{base: hc.Transport, endpoint: b.endpoint}
	return s, nil
}

// newRealtimeFixtureEndpoint serves each WebSocket connection with script
// after onRequest inspects its upgrade request.
func newRealtimeFixtureEndpoint(t *testing.T, onRequest func(*http.Request), script func(context.Context, *websocket.Conn)) *url.URL {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		onRequest(r)
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			t.Error(err)
			return
		}
		t.Cleanup(func() { _ = conn.CloseNow() })
		ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
		t.Cleanup(cancel)
		script(ctx, conn)
	}))
	t.Cleanup(srv.Close)
	endpoint, err := url.Parse(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	return endpoint
}

func readRealtimeFixture(t *testing.T, ctx context.Context, ws *websocket.Conn) map[string]any {
	_, data, err := ws.Read(ctx)
	if err != nil {
		t.Error(err)
		return nil
	}
	var msg map[string]any
	if err := json.Unmarshal(data, &msg); err != nil {
		t.Error(err)
	}
	return msg
}

func writeRealtimeFixture(t *testing.T, ctx context.Context, ws *websocket.Conn, data string) {
	if err := ws.Write(ctx, websocket.MessageBinary, []byte(data)); err != nil {
		t.Error(err)
	}
}
