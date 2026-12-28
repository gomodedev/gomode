// Tests provider-neutral gateway policy through genai's realtime transport, and provider media whose client relays the provider's data channels.

package voicertc

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"reflect"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/pion/webrtc/v4"

	"github.com/gomodedev/gomode/internal/geminilivetest"
	"github.com/gomodedev/gomode/internal/mosslivetest"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"
	"github.com/maruel/genai"
	"github.com/maruel/genai/providers/gemini"
	"github.com/maruel/genai/providers/moss"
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

func TestGatewayRealtimeTools(t *testing.T) {
	t.Parallel()
	t.Run("cancel", func(t *testing.T) {
		t.Parallel()
		t.Run("history is bounded without unsafe ID reuse", func(t *testing.T) {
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

		t.Run("metadata is bounded", func(t *testing.T) {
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

		t.Run("does not wait for an in-flight send", func(t *testing.T) {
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
		})
	})

	t.Run("sendResult", func(t *testing.T) {
		t.Parallel()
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
	})
}

// attachedPeer is a provider peer that answers and attaches at once.
type attachedPeer struct{ session genai.RealtimeSession }

func (attachedPeer) Close() error { return nil }
func (attachedPeer) Plan(context.Context) (genai.RealtimePeerPlan, error) {
	return genai.RealtimePeerPlan{}, nil
}
func (attachedPeer) Answer(context.Context, string) (string, error) {
	return "answer", nil
}

func (p attachedPeer) Session(context.Context, genai.RealtimeRelay) (genai.RealtimeSession, error) {
	return p.session, nil
}

// playbackPeer is a realtimePeer that takes playback reports.
type playbackPeer struct {
	*realtimePeer

	reports chan int64
}

func (p playbackPeer) Send(ctx context.Context, input genai.RealtimeInput) error {
	if r, ok := input.(genai.RealtimePlayback); ok {
		p.reports <- r.JitterBufferEmittedCount
		return nil
	}
	return p.realtimePeer.Send(ctx, input)
}

// peerSink records, in order, the readiness and the answers a provider-media
// session sends. Each answer takes until every other goroutine blocks, as a
// slow client's would.
type peerSink struct {
	captureSink
	// providerPeerSink is nil: a test that uses it otherwise panics.
	providerPeerSink

	calls []string
}

func (s *peerSink) backendReady(context.Context) { s.calls = append(s.calls, "ready") }

func (s *peerSink) answerProviderPeer(_ context.Context, planID, _ string) error {
	synctest.Wait()
	s.calls = append(s.calls, "answer "+planID)
	return nil
}

var _ providerPeerSink = (*peerSink)(nil)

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

func TestRealtimeBridgeBackend(t *testing.T) {
	t.Parallel()
	t.Run("setupOptions", func(t *testing.T) {
		t.Parallel()
		setup := &voicev3.SessionSetup{Voice: voicev3.VoiceConfig{Language: "fr-CA"}}
		if opts := (&realtimeBridgeBackend{log: testlog.New(t), provider: "openai", effort: genai.EffortLow}).setupOptions(setup); !reflect.DeepEqual(opts, []genai.RealtimeOption{genai.EffortLow}) {
			t.Fatalf("effort options = %v", opts)
		}
		setup.IncludeReasoning = true
		if opts := (&realtimeBridgeBackend{log: testlog.New(t), provider: "gemini"}).setupOptions(setup); !reflect.DeepEqual(opts, []genai.RealtimeOption{genai.IncludeReasoning}) {
			t.Fatalf("reasoning options = %v", opts)
		}
	})
	t.Run("policy", func(t *testing.T) {
		t.Parallel()
		resumed := []genai.ToolCall{{ID: "bg-1", Name: "find"}}
		geminiOpt := (&realtimeBridgeBackend{provider: "gemini"}).policy().options("handle", resumed)
		if o := as[*gemini.RealtimeOption](t, geminiOpt); !o.SessionResumption || o.ResumeHandle != "handle" || !reflect.DeepEqual(o.ResumeToolCalls, resumed) {
			t.Fatalf("Gemini option = %+v", o)
		}
		openAIOpt := (&realtimeBridgeBackend{provider: "openai"}).policy().options("", nil)
		if o := as[*openairesponses.RealtimeOption](t, openAIOpt); *o.Truncation != (openaibase.Truncation{Strategy: openaibase.TruncationRetentionRatio, Ratio: 0.8}) {
			t.Fatalf("OpenAI option = %+v", o)
		}
	})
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
		log: testlog.New(t), provider: "gemini", model: "gemini-3.8-live",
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

//nolint:paralleltest,tparallel // setFixtureKeys sets process environment variables, which forbids t.Parallel.
func TestRealtimeBridgeSession(t *testing.T) {
	setFixtureKeys(t)
	t.Run("setup", func(t *testing.T) {
		t.Parallel()
		t.Run("dials only after setup", func(t *testing.T) {
			t.Parallel()
			setupSeen := make(chan map[string]any, 1)
			accept := make(chan struct{})
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				setupSeen <- readRealtimeFixture(t, ctx, ws)
				select {
				case <-accept:
				case <-ctx.Done():
					return
				}
				writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
				_, _, _ = ws.Read(ctx)
			})
			if sink.isReady() {
				t.Fatal("ready before setup")
			}
			select {
			case <-setupSeen:
				t.Fatal("provider connected before setup")
			default:
			}
			if err := s.acceptMicPCM(t.Context(), testPCM(500, 2000)); err != nil {
				t.Fatal(err)
			}
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"user.message","text":"too early"}`)); err == nil {
				t.Fatal("accepted user message before setup")
			}
			done := make(chan error, 1)
			var workers sync.WaitGroup
			workers.Go(func() {
				//nolint:gosmopolitan // Non-Latin fixture verifies provider instructions and data remain unchanged.
				done <- s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","voice":{"name":"orus","language":"fr-CA"},"context":{"systemInstruction":"この書庫の資料だけを説明してください。","text":"Bonjour 東京"},"tools":[{"name":"lookup","parameters":{"type":"object"}}]}`))
			})
			t.Cleanup(func() { s.cancel(); workers.Wait() })
			setup := as[map[string]any](t, (<-setupSeen)["setup"])
			if sink.isReady() {
				t.Fatal("ready before provider accepted setup")
			}
			if setup["model"] != "models/gemini-3.8-live" {
				t.Fatalf("model: %v", setup)
			}
			generation := as[map[string]any](t, setup["generationConfig"])
			if !slices.Equal(as[[]any](t, generation["responseModalities"]), []any{"AUDIO"}) {
				t.Fatalf("response modalities: %v", generation["responseModalities"])
			}
			if _, ok := setup["outputAudioTranscription"].(map[string]any); !ok {
				t.Fatalf("output transcription must be enabled: %v", setup["outputAudioTranscription"])
			}
			speech := as[map[string]any](t, generation["speechConfig"])
			voice := as[map[string]any](t, as[map[string]any](t, speech["voiceConfig"])["prebuiltVoiceConfig"])["voiceName"]
			if voice != "orus" {
				t.Fatalf("selected voice: %v", voice)
			}
			if speech["languageCode"] != "fr-CA" {
				t.Fatalf("speech language: %v", speech["languageCode"])
			}
			instruction := as[string](t, as[map[string]any](t, as[[]any](t, as[map[string]any](t, setup["systemInstruction"])["parts"])[0])["text"])
			//nolint:gosmopolitan // Assert the actual provider received the non-Latin fixture unchanged.
			if !strings.Contains(instruction, "この書庫の資料だけを説明してください。\n\nThe user speaks Canadian French. Reply in Canadian French.") || !strings.Contains(instruction, "Bonjour 東京") {
				t.Fatalf("instruction: %s", instruction)
			}
			hints := as[[]any](t, as[map[string]any](t, setup["inputAudioTranscription"])["languageCodes"])
			if !slices.Equal(hints, []any{"fr-CA"}) {
				t.Fatalf("language hint: %v", hints)
			}
			if c := setup["contextWindowCompression"]; !reflect.DeepEqual(c, map[string]any{"slidingWindow": map[string]any{}}) {
				t.Fatalf("server-default compression: %v", c)
			}
			decl := as[map[string]any](t, as[[]any](t, as[map[string]any](t, as[[]any](t, setup["tools"])[0])["functionDeclarations"])[0])
			if decl["description"] != "lookup" || decl["behavior"] != "BLOCKING" {
				t.Fatalf("tool policy: %v", decl)
			}
			close(accept)
			if err := <-done; err != nil {
				t.Fatal(err)
			}
			if !sink.isReady() {
				t.Fatal("not ready after accepted setup")
			}
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"again"}}`)); err == nil {
				t.Fatal("accepted duplicate setup")
			}
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.close"}`)); !errors.Is(err, errClientEnded) {
				t.Fatalf("session.close: %v", err)
			}
		})

		t.Run("retries without output language", func(t *testing.T) {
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
						log: testlog.New(t), provider: provider, model: "gpt-realtime-2.1",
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
		})

		t.Run("retries without input language", func(t *testing.T) {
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
				log: testlog.New(t), provider: "moss", model: "moss-live-1.1",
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
		})

		t.Run("empty server instructions", func(t *testing.T) {
			t.Parallel()
			setups := make(chan map[string]any, 1)
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				setups <- readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
				_, _, _ = ws.Read(ctx)
			})
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{}}`)); err != nil {
				t.Fatal(err)
			}
			setup := as[map[string]any](t, (<-setups)["setup"])
			instruction := as[string](t, as[map[string]any](t, as[[]any](t, as[map[string]any](t, setup["systemInstruction"])["parts"])[0])["text"])
			if strings.Count(instruction, "Reply in American English.") != 1 {
				t.Fatalf("empty server instructions must receive common policy exactly once: %q", instruction)
			}
			if !sink.isReady() {
				t.Fatal("empty server instructions prevented readiness")
			}
		})

		t.Run("duplex session without turn events", func(t *testing.T) {
			t.Parallel()
			// genai opens gpt-live-* over OpenAI's Live protocol, which rejects
			// a turn mode, languages and truncation before dialing.
			var dials atomic.Int32
			starts := make(chan map[string]any, 1)
			mic := make(chan struct{}, 1)
			sent := make(chan struct{})
			silence := testPCMAtRate(500, 0, 24000)
			speech := testPCMAtRate(200, 2000, 24000)
			pause := testPCMAtRate(500, 0, 24000)
			endpoint := newRealtimeFixtureEndpoint(t, func(r *http.Request) {
				dials.Add(1)
				if r.URL.Path != "/v1/live/sessions" {
					t.Errorf("path = %q", r.URL.Path)
				}
			}, func(ctx context.Context, ws *websocket.Conn) {
				starts <- readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"type":"session.started","event_id":"e0","session":{"id":"live_1","model":"gpt-live-1.2","audio":{"format":{"type":"audio/pcm","rate":24000}}}}`)
				n := 0
				for n < len(silence) {
					msg := readRealtimeFixture(t, ctx, ws)
					if msg == nil {
						return
					}
					audio, ok := msg["audio"].(string)
					if !ok {
						t.Errorf("microphone message: %v", msg)
						return
					}
					pcm, err := base64.StdEncoding.DecodeString(audio)
					if err != nil {
						t.Error(err)
						return
					}
					n += len(pcm)
				}
				mic <- struct{}{}
				// Output streams silence around speech and its pauses.
				for _, pcm := range [][]byte{silence, speech, pause, speech, silence, silence, silence} {
					b, err := json.Marshal(map[string]any{"type": "session.output_audio.delta", "delta": pcm})
					if err != nil {
						t.Error(err)
						return
					}
					writeRealtimeFixture(t, ctx, ws, string(b))
				}
				close(sent)
				_, _, _ = ws.Read(ctx)
			})
			backend := &realtimeFixtureBackend{
				log: testlog.New(t), provider: "openai", model: "gpt-live-1.2",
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
			if n := dials.Load(); n != 1 {
				t.Fatalf("%d connections dialed, want 1", n)
			}
			start := as[map[string]any](t, (<-starts)["session"])
			if instruction := as[string](t, start["instructions"]); !strings.HasSuffix(instruction, "Reply in Canadian French.") {
				t.Fatalf("instructions: %q", instruction)
			}
			// The model paces itself on input, so silence is not gated.
			if err := s.acceptMicPCM(t.Context(), silence); err != nil {
				t.Fatal(err)
			}
			select {
			case <-mic:
			case <-time.After(5 * time.Second):
				t.Fatal("microphone silence did not reach the provider")
			}
			// Speech ends before the trailing silence is sent; closing the session then would fail those writes.
			select {
			case <-sent:
			case <-time.After(5 * time.Second):
				t.Fatal("the provider did not finish its output")
			}
			sink.waitForKind(t, voicev3.MessageKindSpeechEnded, 1)
			want := []voicev3.MessageKind{voicev3.MessageKindSpeechStarted, voicev3.MessageKindSpeechEnded}
			if got := sink.kinds(); !slices.Equal(got, want) {
				t.Fatalf("kinds = %v, want %v", got, want)
			}
			if got := sink.pcmLen(); got != 2*len(speech)+len(pause) {
				t.Fatalf("played %d bytes, want speech and its pause: %d", got, 2*len(speech)+len(pause))
			}
		})

		t.Run("rejects client speech without a provider", func(t *testing.T) {
			t.Parallel()
			for _, mode := range []voicev3.SpeechConfig{
				{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway},
				{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
				{Input: "invalid"},
			} {
				msg := voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &mode, Context: voicev3.Context{SystemInstruction: "Test"}}
				var provider realtimeBridgeSession
				if err := provider.setup(&msg); err == nil {
					t.Fatal("native provider accepted client speech without a provider connection")
				}
			}
		})
	})

	t.Run("acceptClientMessage", func(t *testing.T) {
		t.Parallel()
		t.Run("sends context updates and tool results", func(t *testing.T) {
			t.Parallel()
			sent := make(chan []map[string]any, 1)
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
				messages := []map[string]any{readRealtimeFixture(t, ctx, ws), readRealtimeFixture(t, ctx, ws)}
				writeRealtimeFixture(t, ctx, ws, `{"toolCall":{"functionCalls":[{"name":"lookup","args":{"key":7}}]}}`)
				messages = append(messages, readRealtimeFixture(t, ctx, ws))
				sent <- messages
				writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]},"outputTranscription":{"text":"done","finished":true},"turnComplete":true}}`)
				_, _, _ = ws.Read(ctx)
			})
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","voice":{"name":"Kore"},"context":{"systemInstruction":"test"},"tools":[{"name":"lookup"}]}`)); err != nil {
				t.Fatal(err)
			}
			for _, data := range []string{`{"kind":"context.update","context":{"text":"passive"}}`, `{"kind":"context.update","context":{"text":"new alert"},"generate":true}`} {
				if err := s.acceptClientMessage(t.Context(), []byte(data)); err != nil {
					t.Fatal(err)
				}
			}
			sink.waitForKind(t, voicev3.MessageKindToolCall, 1)
			call := decodeToolCall(t, &sink.captureSink)
			if call.ID == "" || call.Name != "lookup" || string(call.Args) != `{"key":7}` {
				t.Fatalf("tool call: %+v", call)
			}
			result, err := json.Marshal(&voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: jsontext.Value(`{"value":"done"}`)})
			if err != nil {
				t.Fatal(err)
			}
			if err := s.acceptClientMessage(t.Context(), result); err != nil {
				t.Fatal(err)
			}
			messages := <-sent
			if as[map[string]any](t, messages[0]["clientContent"])["turnComplete"] != false || as[map[string]any](t, messages[1]["clientContent"])["turnComplete"] != true {
				t.Fatalf("passive and generating text: %v", messages)
			}
			response := as[map[string]any](t, as[[]any](t, as[map[string]any](t, messages[2]["toolResponse"])["functionResponses"])[0])
			if _, ok := response["id"]; ok {
				t.Fatal("local synthetic tool ID leaked onto provider wire")
			}
			sink.waitForKind(t, voicev3.MessageKindSpeechEnded, 1)
			if sink.pcmLen() != 4 || sink.assistantText() != "done" {
				t.Fatalf("tool continuation: audio=%d text=%q", sink.pcmLen(), sink.assistantText())
			}
		})

		t.Run("cancelled host tools finish without ending voice", func(t *testing.T) {
			t.Parallel()
			for _, race := range []bool{false, true} {
				t.Run(map[bool]string{false: "after cancellation", true: "during cancellation delivery"}[race], func(t *testing.T) {
					t.Parallel()
					cancelCall := make(chan struct{})
					sent := make(chan map[string]any, 1)
					s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
						readRealtimeFixture(t, ctx, ws)
						writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
						writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]}},"toolCall":{"functionCalls":[{"id":"cancelled-1","name":"lookup","args":{}}]}}`)
						select {
						case <-cancelCall:
						case <-ctx.Done():
							return
						}
						// Gemini has removed its correlation before the first normalized event
						// reaches the gateway; the tool-cancellation event follows the transcript.
						writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"interrupted":true,"outputTranscription":{"text":"stopping"}},"toolCallCancellation":{"ids":["cancelled-1"]}}`)
						sent <- readRealtimeFixture(t, ctx, ws)
						writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AwA="}}]},"outputTranscription":{"text":"next","finished":true},"turnComplete":true}}`)
						_, _, _ = ws.Read(ctx)
					})
					reached, release := make(chan struct{}, 1), make(chan struct{})
					if race {
						s.sink = &geminiTranscriptBarrier{realtimeEventSink: sink, reached: reached, release: release}
					}
					if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"},"tools":[{"name":"lookup"}]}`)); err != nil {
						t.Fatal(err)
					}
					sink.waitForKind(t, voicev3.MessageKindToolCall, 1)
					if sink.pcmLen() != 4 {
						t.Fatal("initial audio was not delivered")
					}
					close(cancelCall)
					if race {
						select {
						case <-reached:
						case <-time.After(5 * time.Second):
							t.Fatal("transcript barrier not reached")
						}
					} else {
						sink.waitForKind(t, voicev3.MessageKindToolCancel, 1)
					}
					if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"tool.result","id":"cancelled-1","name":"lookup","result":{"value":"late"}}`)); err != nil {
						t.Fatalf("late cancelled result ended voice: %v", err)
					}
					if race {
						close(release)
					}
					if sink.pcmLen() != 0 {
						t.Fatal("cancelled playback was retained")
					}
					for _, data := range []string{`{"kind":"tool.result","id":"cancelled-1","name":"wrong","result":{}}`, `{"kind":"tool.result","id":"unknown","name":"lookup","result":{}}`} {
						if err := s.acceptClientMessage(t.Context(), []byte(data)); err == nil {
							t.Fatal("genuine correlation error was suppressed")
						}
					}
					if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"user.message","text":"next turn"}`)); err != nil {
						t.Fatal(err)
					}
					if _, ok := (<-sent)["clientContent"]; !ok {
						t.Fatal("cancelled result was forwarded to provider")
					}
					sink.waitForKind(t, voicev3.MessageKindSpeechEnded, 1)
					if sink.wasCanceled() || slices.Contains(sink.kinds(), voicev3.MessageKindError) || sink.pcmLen() != 2 || !strings.HasSuffix(sink.assistantText(), "next") {
						t.Fatalf("next turn failed: cancelled=%t audio=%d kinds=%v", sink.wasCanceled(), sink.pcmLen(), sink.kinds())
					}
					// A result that won the race answered the call, so the client has nothing to stop.
					want := []string{"cancelled-1"}
					if race {
						want = nil
					}
					if got := sink.toolCancels(t); !slices.Equal(got, want) {
						t.Fatalf("tool.cancel IDs = %v, want %v", got, want)
					}
				})
			}
		})

		t.Run("async tools answer after their turn and stop when cancelled", func(t *testing.T) {
			t.Parallel()
			setups := make(chan map[string]any, 1)
			sent := make(chan map[string]any, 1)
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				setups <- readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
				// The turn ends while the async call is pending.
				writeRealtimeFixture(t, ctx, ws, `{"toolCall":{"functionCalls":[{"id":"bg-1","name":"find","args":{}}]}}`)
				writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"outputTranscription":{"text":"Checking.","finished":true},"turnComplete":true}}`)
				sent <- readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQA="}}]},"outputTranscription":{"text":"Found it.","finished":true},"turnComplete":true}}`)
				writeRealtimeFixture(t, ctx, ws, `{"toolCall":{"functionCalls":[{"id":"bg-2","name":"find","args":{}}]}}`)
				writeRealtimeFixture(t, ctx, ws, `{"toolCallCancellation":{"ids":["bg-2"]}}`)
				sent <- readRealtimeFixture(t, ctx, ws)
				_, _, _ = ws.Read(ctx)
			})
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"},"tools":[{"name":"lookup"},{"name":"find","readOnly":true,"async":true}]}`)); err != nil {
				t.Fatal(err)
			}
			setup := as[map[string]any](t, (<-setups)["setup"])
			got := map[any]any{}
			for _, d := range as[[]any](t, as[map[string]any](t, as[[]any](t, setup["tools"])[0])["functionDeclarations"]) {
				decl := as[map[string]any](t, d)
				got[decl["name"]] = decl["behavior"]
			}
			if !reflect.DeepEqual(got, map[any]any{"lookup": "BLOCKING", "find": "NON_BLOCKING"}) {
				t.Fatalf("declared behaviors = %v", got)
			}
			sink.waitForKind(t, voicev3.MessageKindSpeechEnded, 1)
			if !slices.Contains(sink.kinds(), voicev3.MessageKindToolCall) {
				t.Fatalf("turn ended before its call: %v", sink.kinds())
			}
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"tool.result","id":"bg-1","name":"find","result":{"value":"shelf"}}`)); err != nil {
				t.Fatal(err)
			}
			response := as[map[string]any](t, as[[]any](t, as[map[string]any](t, (<-sent)["toolResponse"])["functionResponses"])[0])
			if response["name"] != "find" {
				t.Fatalf("late result = %v", response)
			}
			sink.waitForKind(t, voicev3.MessageKindToolCancel, 1)
			if got := sink.toolCancels(t); !slices.Equal(got, []string{"bg-2"}) {
				t.Fatalf("tool.cancel IDs = %v, want [bg-2]", got)
			}
			// The client may still answer the cancelled call; the gateway drops it.
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"tool.result","id":"bg-2","name":"find","result":{"value":"late"}}`)); err != nil {
				t.Fatalf("late cancelled result ended voice: %v", err)
			}
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"user.message","text":"next turn"}`)); err != nil {
				t.Fatal(err)
			}
			if _, ok := (<-sent)["clientContent"]; !ok {
				t.Fatal("cancelled result was forwarded to provider")
			}
			if sink.wasCanceled() || slices.Contains(sink.kinds(), voicev3.MessageKindError) || sink.assistantText() != "Checking.Found it." {
				t.Fatalf("session failed: cancelled=%t text=%q kinds=%v", sink.wasCanceled(), sink.assistantText(), sink.kinds())
			}
		})

		t.Run("rejects invalid input before dialing", func(t *testing.T) {
			t.Parallel()
			s, _ := newGeminiGateway(t, func(context.Context, *websocket.Conn) { t.Error("invalid setup reached provider") })
			for _, data := range []string{`{"kind":"session.setup","voice":{"language":"en_US"},"context":{"systemInstruction":"test"}}`, `{"kind":"session.setup","tools":[{"name":"bad","parameters":[]}],"context":{"systemInstruction":"test"}}`, `{"provider":"wire"}`} {
				if err := s.acceptClientMessage(t.Context(), []byte(data)); err == nil {
					t.Fatalf("accepted %s", data)
				}
			}
		})
	})

	t.Run("acceptPlayback passes a send in progress", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		release := make(chan struct{})
		peer := playbackPeer{realtimePeer: newRealtimePeer(), reports: make(chan int64, 1)}
		peer.info.Capabilities.PlaybackReports = true
		peer.sendStarted = make(chan struct{}, 1)
		peer.sendRelease = release
		s := &realtimeBridgeSession{ctx: ctx, realtime: peer}
		var wg sync.WaitGroup
		wg.Go(func() {
			if err := s.send(ctx, genai.RealtimeInputContent{Text: "Hi."}); err != nil {
				t.Error(err)
			}
		})
		waitRealtimeSignal(t, peer.sendStarted)
		wg.Go(func() { s.acceptPlayback(ctx, &voicev3.PeerPlayback{JitterBufferEmittedCount: 480}) })
		select {
		case n := <-peer.reports:
			if n != 480 {
				t.Errorf("reported %d samples", n)
			}
		case <-time.After(5 * time.Second):
			t.Error("the report waits for the send in progress")
		}
		close(release)
		wg.Wait()
	})
	t.Run("acceptMicPCM", func(t *testing.T) {
		t.Parallel()
		t.Run("suppresses silence upstream", func(t *testing.T) {
			t.Parallel()
			received := make(chan []map[string]any, 1)
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
				var messages []map[string]any
				for {
					msg := readRealtimeFixture(t, ctx, ws)
					if msg == nil {
						return
					}
					if _, ok := msg["clientContent"]; ok {
						break
					}
					messages = append(messages, msg)
				}
				received <- messages
				if err := ws.Close(websocket.StatusPolicyViolation, "fixture transport ended"); err != nil {
					t.Error(err)
				}
			})
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"}}`)); err != nil {
				t.Fatal(err)
			}
			// Preserve quiet audio, prefix, pauses and resumption while output speaks.
			s.assistantSpeaking = true
			noise := testPCM(3000, 25)
			quietSpeech := testPCM(40, 150)
			pause := testPCM(300, 0)
			speech := testPCM(20, 2000)
			idle := testPCM(3000, 0)
			input := bytes.Join([][]byte{noise, quietSpeech, pause, speech, idle, speech, idle}, nil)
			for len(input) > 0 {
				n := min(317, len(input))
				if err := s.acceptMicPCM(t.Context(), input[:n]); err != nil {
					t.Fatal(err)
				}
				input = input[n:]
			}
			// A typed user-message barrier proves no extra idle audio was sent.
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"user.message","text":"barrier"}`)); err != nil {
				t.Fatal(err)
			}
			var streams [][]byte
			var audio []byte
			for _, msg := range <-received {
				raw, err := json.Marshal(msg)
				if err != nil {
					t.Fatal(err)
				}
				var chunk struct {
					RealtimeInput struct {
						Audio *struct {
							MIMEType string `json:"mimeType"`
							Data     []byte `json:"data"`
						} `json:"audio"`
						End bool `json:"audioStreamEnd"`
					} `json:"realtimeInput"`
				}
				if err := json.Unmarshal(raw, &chunk); err != nil {
					t.Fatal(err)
				}
				if chunk.RealtimeInput.End {
					streams = append(streams, audio)
					audio = nil
					continue
				}
				if chunk.RealtimeInput.Audio == nil || chunk.RealtimeInput.Audio.MIMEType != "audio/pcm;rate=16000" {
					t.Fatalf("audio input: %s", raw)
				}
				audio = append(audio, chunk.RealtimeInput.Audio.Data...)
			}
			want := [][]byte{bytes.Join([][]byte{testPCM(200, 25), quietSpeech, pause, speech, testPCM(1000, 0)}, nil), bytes.Join([][]byte{testPCM(200, 0), speech, testPCM(1000, 0)}, nil)}
			if len(streams) != len(want) || len(audio) != 0 {
				t.Fatalf("streams=%d trailing=%d", len(streams), len(audio))
			}
			for i := range want {
				if !bytes.Equal(streams[i], want[i]) {
					t.Errorf("stream %d: got %d bytes want %d", i, len(streams[i]), len(want[i]))
				}
			}
			sink.waitForKind(t, voicev3.MessageKindError, 1)
			if err := s.acceptMicPCM(t.Context(), speech); err == nil {
				t.Fatal("closed provider accepted audio")
			}
		})

		t.Run("uses negotiated microphone rate", func(t *testing.T) {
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
		})

		t.Run("honors audio commit", func(t *testing.T) {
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
		})
	})

	t.Run("send", func(t *testing.T) {
		t.Parallel()
		t.Run("serializes microphone audio and client messages", func(t *testing.T) {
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
		})
	})

	t.Run("handleEvent", func(t *testing.T) {
		t.Parallel()
		t.Run("translates provider events", func(t *testing.T) {
			t.Parallel()
			sink := &realtimeEventSink{events: make(chan struct{}, 1)}
			s := &realtimeBridgeSession{ctx: t.Context(), sink: sink}
			events := []genai.RealtimeEvent{{Kind: genai.RealtimeEventContentAudio, Content: genai.RealtimeContent{Audio: []byte{1, 0}}}, {Kind: genai.RealtimeEventContentReasoning, Content: genai.RealtimeContent{Reasoning: "weigh the request"}}, {Kind: genai.RealtimeEventContentAudio, Content: genai.RealtimeContent{Audio: []byte{2, 0}}}, {Kind: genai.RealtimeEventTranscriptOutput, Content: genai.RealtimeContent{Text: "hello"}}, {Kind: genai.RealtimeEventTranscriptOutput, Content: genai.RealtimeContent{Text: "hello world", Final: true}}, {Kind: genai.RealtimeEventGenerationDone}, {Kind: genai.RealtimeEventTranscriptInput, Content: genai.RealtimeContent{Text: "user", Final: true}}, {Kind: genai.RealtimeEventTranscriptOutput, Content: genai.RealtimeContent{Text: "again"}}, {Kind: genai.RealtimeEventTranscriptOutput, Content: genai.RealtimeContent{Text: "correction", Final: true}}}
			for i := range events {
				if err := s.handleEvent(&events[i]); err != nil {
					t.Fatal(err)
				}
			}
			if sink.reasoningText() != "weigh the request" || sink.assistantText() != "hello worldagain" || slices.Contains(sink.kinds(), voicev3.MessageKindSpeechEnded) {
				t.Fatalf("transcript/completion: %q %v", sink.assistantText(), sink.kinds())
			}
			if err := s.handleEvent(&genai.RealtimeEvent{Kind: genai.RealtimeEventInterrupted}); err != nil {
				t.Fatal(err)
			}
			if sink.pcmLen() != 0 || s.assistantSpeaking {
				t.Fatal("interruption did not discard pending playback")
			}
			// A cancellation that names no pending call has nothing for the client to stop.
			for _, event := range []genai.RealtimeEvent{{Kind: genai.RealtimeEventToolCallsCancelled, Content: genai.RealtimeContent{ToolCallIDs: []string{"answered"}}}, {Kind: genai.RealtimeEventTurnDone}} {
				if err := s.handleEvent(&event); err != nil {
					t.Fatal(err)
				}
			}
			want := []voicev3.MessageKind{voicev3.MessageKindSpeechStarted, voicev3.MessageKindReasoningDelta, voicev3.MessageKindTranscriptDelta, voicev3.MessageKindAssistantTextDelta, voicev3.MessageKindTranscriptDelta, voicev3.MessageKindAssistantTextDelta, voicev3.MessageKindTranscriptDelta, voicev3.MessageKindTranscriptDelta, voicev3.MessageKindAssistantTextDelta, voicev3.MessageKindInterrupted, voicev3.MessageKindSpeechEnded}
			if !slices.Equal(sink.kinds(), want) {
				t.Fatalf("gateway ordering: %v", sink.kinds())
			}
		})

		t.Run("user speech start precedes its late transcript", func(t *testing.T) {
			t.Parallel()
			// Input transcription has no order with responses; the speech start does.
			sink := &realtimeEventSink{events: make(chan struct{}, 1)}
			s := &realtimeBridgeSession{ctx: t.Context(), sink: sink}
			for _, event := range []genai.RealtimeEvent{
				{Kind: genai.RealtimeEventInputSpeechStart},
				{Kind: genai.RealtimeEventTranscriptOutput, Content: genai.RealtimeContent{Text: "Done."}},
				{Kind: genai.RealtimeEventTranscriptInput, Content: genai.RealtimeContent{Text: "Show the build.", Final: true}},
			} {
				if err := s.handleEvent(&event); err != nil {
					t.Fatal(err)
				}
			}
			want := []voicev3.MessageKind{voicev3.MessageKindUserSpeechStarted, voicev3.MessageKindTranscriptDelta, voicev3.MessageKindAssistantTextDelta, voicev3.MessageKindTranscriptDelta}
			if !slices.Equal(sink.kinds(), want) {
				t.Fatalf("gateway ordering: %v, want %v", sink.kinds(), want)
			}
		})

		t.Run("correlates response usage", func(t *testing.T) {
			t.Parallel()
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				readRealtimeFixture(t, ctx, ws)
				for _, frame := range []string{
					`{"setupComplete":{}}`,
					`{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]},"outputTranscription":{"text":"First reply.","finished":true},"generationComplete":true}}`,
					`{"serverContent":{"turnComplete":true},"usageMetadata":{"promptTokenCount":10,"responseTokenCount":2,"totalTokenCount":12}}`,
					`{"usageMetadata":{"promptTokenCount":3,"responseTokenCount":1,"totalTokenCount":4}}`,
					`{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]},"outputTranscription":{"text":"Second reply.","finished":true},"generationComplete":true}}`,
					`{"serverContent":{"turnComplete":true},"usageMetadata":{"promptTokenCount":20,"responseTokenCount":4,"totalTokenCount":24}}`,
				} {
					writeRealtimeFixture(t, ctx, ws, frame)
				}
				_, _, _ = ws.Read(ctx)
			})
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"}}`)); err != nil {
				t.Fatal(err)
			}
			sink.waitForKind(t, voicev3.MessageKindSessionUsage, 3)
			sink.mu.Lock()
			defer sink.mu.Unlock()
			var transcripts []voicev3.TranscriptDelta
			var usages []voicev3.SessionUsage
			for _, data := range sink.msgs {
				var envelope voicev3.MessageEnvelope
				if err := json.Unmarshal(data, &envelope); err != nil {
					t.Fatal(err)
				}
				switch envelope.Kind {
				case voicev3.MessageKindTranscriptDelta:
					var transcript voicev3.TranscriptDelta
					if err := json.Unmarshal(data, &transcript); err != nil {
						t.Fatal(err)
					}
					transcripts = append(transcripts, transcript)
				case voicev3.MessageKindSessionUsage:
					var usage voicev3.SessionUsage
					if err := json.Unmarshal(data, &usage); err != nil {
						t.Fatal(err)
					}
					usages = append(usages, usage)
				default:
				}
			}
			if len(transcripts) != 2 || len(usages) != 3 {
				t.Fatalf("transcripts=%+v usages=%+v", transcripts, usages)
			}
			if transcripts[0].ResponseID == "" || transcripts[1].ResponseID == "" || transcripts[0].ResponseID == transcripts[1].ResponseID {
				t.Fatalf("response identities=%+v", transcripts)
			}
			if usages[0].ResponseID != transcripts[0].ResponseID || usages[2].ResponseID != transcripts[1].ResponseID || usages[0].ResponseUsage == nil || usages[2].ResponseUsage == nil {
				t.Fatalf("usage associations=%+v", usages)
			}
			if usages[1].ResponseID != "" || usages[1].ResponseUsage != nil {
				t.Fatalf("standalone usage acquired an identity: %+v", usages[1])
			}
			if usages[2].Totals.InputTokens == nil || *usages[2].Totals.InputTokens != 33 || usages[2].Totals.OutputTokens == nil || *usages[2].Totals.OutputTokens != 7 {
				t.Fatalf("connection totals=%+v", usages[2].Totals)
			}
		})

		t.Run("reports ready after the provider peer's answer", func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, func(t *testing.T) {
				sink := &peerSink{}
				ctx, cancel := context.WithCancel(t.Context())
				s := &realtimeBridgeSession{
					ctx: ctx, providerCtx: ctx, cancel: cancel, sink: sink, peer: attachedPeer{newRealtimePeer()}, peerSink: sink,
					backend: &realtimeBridgeBackend{log: testlog.New(t), provider: "openai"},
				}
				if err := s.answerPeer(ctx, "p1", "offer"); err != nil {
					t.Fatal(err)
				}
				synctest.Wait()
				if want := []string{"answer p1", "ready"}; !slices.Equal(sink.calls, want) {
					t.Errorf("sink calls %q, want %q", sink.calls, want)
				}
				cancel()
				s.workers.Wait()
			})
		})

		t.Run("reports provider errors as recoverable", func(t *testing.T) {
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
		})
	})

	t.Run("resume", func(t *testing.T) {
		t.Parallel()
		t.Run("go away waits for a resumable point", func(t *testing.T) {
			t.Parallel()
			setups := make(chan map[string]any, 2)
			replaced := make(chan error, 1)
			var conns atomic.Int32
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				setups <- readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
				if conns.Add(1) == 2 {
					writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"outputTranscription":{"text":"resumed","finished":true},"turnComplete":true}}`)
					_, _, _ = ws.Read(ctx)
					return
				}
				for _, frame := range []string{
					`{"sessionResumptionUpdate":{"newHandle":"stale","resumable":true}}`,
					`{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]}}}`,
					`{"goAway":{"timeLeft":"50s"}}`,
					`{"sessionResumptionUpdate":{"resumable":false}}`,
					`{"serverContent":{"outputTranscription":{"text":"before","finished":true},"turnComplete":true},"sessionResumptionUpdate":{"newHandle":"idle","resumable":true}}`,
				} {
					writeRealtimeFixture(t, ctx, ws, frame)
				}
				// The gateway, not the fixture's deadline, must end this connection.
				_, _, err := ws.Read(ctx)
				replaced <- errors.Join(err, ctx.Err())
			})
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"}}`)); err != nil {
				t.Fatal(err)
			}
			first := as[map[string]any](t, (<-setups)["setup"])
			second := as[map[string]any](t, (<-setups)["setup"])
			if !reflect.DeepEqual(first["sessionResumption"], map[string]any{}) || !reflect.DeepEqual(second["sessionResumption"], map[string]any{"handle": "idle"}) {
				t.Fatalf("resumption: first %v, second %v", first["sessionResumption"], second["sessionResumption"])
			}
			delete(first, "sessionResumption")
			delete(second, "sessionResumption")
			if !reflect.DeepEqual(first, second) {
				t.Fatalf("resumed setup changed policy:\n%v\n%v", first, second)
			}
			if err := <-replaced; err == nil || errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("gateway did not close the replaced connection: %v", err)
			}
			sink.waitForKind(t, voicev3.MessageKindSpeechEnded, 2)
			if got := sink.assistantText(); got != "beforeresumed" {
				t.Fatalf("assistant text = %q", got)
			}
			if slices.Contains(sink.kinds(), voicev3.MessageKindError) || slices.Contains(sink.kinds(), voicev3.MessageKindInterrupted) || sink.wasCanceled() {
				t.Fatalf("lossless move disturbed the client: %v", sink.kinds())
			}
		})

		t.Run("lossless resume", func(t *testing.T) {
			t.Parallel()
			// The resumed connection accepts an async call's late result; a sync call held the
			// previous connection's turn, so it is cancelled and its result dropped.
			for _, async := range []bool{true, false} {
				t.Run(fmt.Sprintf("async=%t", async), func(t *testing.T) {
					t.Parallel()
					setups := make(chan map[string]any, 2)
					sent := make(chan map[string]any, 1)
					// The resumed connection completes setup only once the test releases it, so the
					// client's result below is sent while the swap is still in progress.
					release := make(chan struct{})
					var conns atomic.Int32
					s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
						setups <- readRealtimeFixture(t, ctx, ws)
						second := conns.Add(1) == 2
						if second {
							select {
							case <-release:
							case <-ctx.Done():
								return
							}
						}
						writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
						if second {
							sent <- readRealtimeFixture(t, ctx, ws)
							_, _, _ = ws.Read(ctx)
							return
						}
						for _, frame := range []string{
							`{"toolCall":{"functionCalls":[{"id":"bg-1","name":"find","args":{}}]}}`,
							`{"serverContent":{"outputTranscription":{"text":"Checking.","finished":true},"turnComplete":true},"sessionResumptionUpdate":{"newHandle":"idle","resumable":true}}`,
							`{"goAway":{"timeLeft":"50s"}}`,
						} {
							writeRealtimeFixture(t, ctx, ws, frame)
						}
						_, _, _ = ws.Read(ctx)
					})
					setup := fmt.Sprintf(`{"kind":"session.setup","context":{"systemInstruction":"test"},"tools":[{"name":"find","readOnly":true,"async":%t}]}`, async)
					if err := s.acceptClientMessage(t.Context(), []byte(setup)); err != nil {
						t.Fatal(err)
					}
					as[map[string]any](t, (<-setups)["setup"])
					if second := as[map[string]any](t, (<-setups)["setup"]); !reflect.DeepEqual(second["sessionResumption"], map[string]any{"handle": "idle"}) {
						t.Fatalf("resumed setup: %v", second["sessionResumption"])
					}
					if !async {
						sink.waitForKind(t, voicev3.MessageKindInterrupted, 1)
						if got := sink.toolCancels(t); !slices.Equal(got, []string{"bg-1"}) {
							t.Fatalf("tool.cancel IDs = %v, want [bg-1]", got)
						}
					}
					// A kept call's result reaches send during the swap and waits for it; a cancelled
					// call's result is dropped before send. sendLocked first asks for ctx.Done() when
					// it waits for the swap, so the swap is released only once the send waits.
					waiting := &doneSignal{signal: make(chan struct{})}
					hook := func(ctx context.Context, input genai.RealtimeInput) error {
						waiting.Context = ctx
						return s.send(waiting, input) //nolint:contextcheck // waiting embeds ctx to observe the wait.
					}
					result := make(chan error, 1)
					go func() {
						result <- s.tools.sendResult(t.Context(), hook, genai.ToolCallResult{ID: "bg-1", Name: "find", Result: `{"value":"shelf"}`})
					}()
					if async {
						select {
						case <-waiting.signal:
						case err := <-result:
							t.Fatalf("the kept result did not wait for the swap: %v", err)
						case <-time.After(10 * time.Second):
							t.Fatal("the kept result never waited for the swap")
						}
					}
					close(release)
					if err := <-result; err != nil {
						t.Fatalf("late result ended voice: %v", err)
					}
					if !async {
						// The gateway drops the cancelled call's result; the next frame is this turn.
						if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"user.message","text":"again"}`)); err != nil {
							t.Fatal(err)
						}
					}
					var first map[string]any
					select {
					case first = <-sent:
					case <-time.After(10 * time.Second):
						t.Fatal("the resumed connection received no frame")
					}
					if _, ok := first["toolResponse"]; ok != async {
						t.Fatalf("first frame on the resumed connection = %v; want a toolResponse: %t", first, async)
					}
					if async {
						responses := as[[]any](t, as[map[string]any](t, first["toolResponse"])["functionResponses"])
						if id := as[map[string]any](t, responses[0])["id"]; len(responses) != 1 || id != "bg-1" {
							t.Fatalf("functionResponses = %v, want bg-1", responses)
						}
						if got := sink.toolCancels(t); len(got) != 0 || slices.Contains(sink.kinds(), voicev3.MessageKindInterrupted) {
							t.Fatalf("lossless resume disturbed the async call: cancels %v, kinds %v", got, sink.kinds())
						}
					}
					if slices.Contains(sink.kinds(), voicev3.MessageKindError) || sink.wasCanceled() {
						t.Fatalf("resume ended voice: %v", sink.kinds())
					}
				})
			}
		})

		t.Run("ends a resumable interaction", func(t *testing.T) {
			t.Parallel()
			// The gateway resumes the interaction on a new connection, but a
			// session that ends must not leave it detached.
			ended := make(chan any, 1)
			backend := newGeminiFixtureBackend(t, func(ctx context.Context, ws *websocket.Conn) {
				readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"event_type":"interaction.created","interaction_id":"v1_test"}`)
				writeRealtimeFixture(t, ctx, ws, `{"event_type":"interaction.status_update","status":"idle","usage":{"total_audio_seconds":1}}`)
				for {
					m := readRealtimeFixture(t, ctx, ws)
					if m == nil {
						return
					}
					if m["event_type"] != "input.audio.append" {
						ended <- m["event_type"]
						break
					}
				}
				writeRealtimeFixture(t, ctx, ws, `{"event_type":"interaction.completed","usage":{"total_audio_seconds":3}}`)
				_, _, _ = ws.Read(ctx)
			})
			backend.model = "gemini-live-duplex-1"
			sink := &realtimeEventSink{events: make(chan struct{}, 1)}
			session, err := backend.connect(t.Context(), "gateway-fixture", sink)
			if err != nil {
				t.Fatal(err)
			}
			if err := session.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"}}`)); err != nil {
				t.Fatal(err)
			}
			sink.waitForKind(t, voicev3.MessageKindSessionUsage, 1)
			if err := session.acceptClientMessage(t.Context(), []byte(`{"kind":"session.close"}`)); !errors.Is(err, errClientEnded) {
				t.Fatalf("session.close = %v", err)
			}
			if got := <-ended; got != "interaction.complete" {
				t.Fatalf("the gateway sent %v", got)
			}
			if n := len(sink.kinds()); n != 2 {
				t.Fatalf("no final usage in %v", sink.kinds())
			}
			if err := session.close(); err != nil {
				t.Fatal(err)
			}
		})
		t.Run("completes the interaction after the gateway session ended", func(t *testing.T) {
			t.Parallel()
			for _, lost := range []bool{false, true} {
				t.Run(fmt.Sprintf("while resuming=%t", lost), func(t *testing.T) {
					t.Parallel()
					ended := make(chan any, 2)
					resuming := make(chan struct{})
					release := make(chan struct{})
					var conns atomic.Int32
					backend := newGeminiFixtureBackend(t, func(ctx context.Context, ws *websocket.Conn) {
						m := readRealtimeFixture(t, ctx, ws)
						if conns.Add(1) == 1 {
							writeRealtimeFixture(t, ctx, ws, `{"event_type":"interaction.created","interaction_id":"v1_test"}`)
							if lost {
								_ = ws.CloseNow()
								return
							}
						} else {
							if m["event_type"] != "interaction.connect" {
								t.Errorf("resumed with %v", m)
							}
							close(resuming)
							<-release
							writeRealtimeFixture(t, ctx, ws, `{"event_type":"interaction.connected"}`)
						}
						for {
							_, data, err := ws.Read(ctx)
							if err != nil {
								ended <- err
								return
							}
							if bytes.Contains(data, []byte(`"interaction.complete"`)) {
								break
							}
						}
						ended <- "interaction.complete"
						writeRealtimeFixture(t, ctx, ws, `{"event_type":"interaction.completed"}`)
						_, _, _ = ws.Read(ctx)
					})
					backend.model = "gemini-live-duplex-1"
					ctx, cancel := context.WithCancel(t.Context())
					t.Cleanup(cancel)
					session, err := backend.connect(ctx, "gateway-fixture", &realtimeEventSink{events: make(chan struct{}, 1)})
					if err != nil {
						t.Fatal(err)
					}
					if err := session.acceptClientMessage(ctx, []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"}}`)); err != nil {
						t.Fatal(err)
					}
					if lost {
						<-resuming
					}
					// The bridge cancels its session, then closes the backend.
					cancel()
					closed := make(chan error, 1)
					go func() { closed <- session.close() }()
					rs := as[*realtimeBridgeSession](t, session)
					for !rs.isClosed() {
						runtime.Gosched()
					}
					close(release)
					if got := <-ended; got != "interaction.complete" {
						t.Fatalf("the interaction ended with %v", got)
					}
					// The lost connection's own close may fail.
					if err := <-closed; err != nil && !lost {
						t.Fatal(err)
					}
				})
			}
		})
		t.Run("lost connection cancels unresumable work", func(t *testing.T) {
			t.Parallel()
			setups := make(chan map[string]any, 2)
			sent := make(chan map[string]any, 1)
			connected := make(chan struct{})
			var conns atomic.Int32
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				setups <- readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
				if conns.Add(1) == 2 {
					sent <- readRealtimeFixture(t, ctx, ws)
					_, _, _ = ws.Read(ctx)
					return
				}
				select {
				case <-connected:
				case <-ctx.Done():
					return
				}
				writeRealtimeFixture(t, ctx, ws, `{"sessionResumptionUpdate":{"newHandle":"before-call","resumable":true}}`)
				writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]}},"toolCall":{"functionCalls":[{"id":"call-1","name":"lookup","args":{}}]}}`)
				_ = ws.Close(websocket.StatusPolicyViolation, "connection reset")
			})
			// The barrier holds the swap after it starts, so the host result below
			// is in flight when the turn is abandoned and must wait for the swap.
			barrier := &geminiSwapBarrier{realtimeEventSink: sink, reached: make(chan struct{}), release: make(chan struct{})}
			s.sink = barrier
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"},"tools":[{"name":"lookup"}]}`)); err != nil {
				t.Fatal(err)
			}
			close(connected)
			as[map[string]any](t, (<-setups)["setup"])
			<-barrier.reached
			result := make(chan error, 1)
			go func() {
				result <- s.acceptClientMessage(t.Context(), []byte(`{"kind":"tool.result","id":"call-1","name":"lookup","result":{}}`))
			}()
			for {
				s.tools.mu.Lock()
				_, sending := s.tools.sending["call-1"]
				s.tools.mu.Unlock()
				if sending {
					break
				}
				runtime.Gosched()
			}
			close(barrier.release)
			if second := as[map[string]any](t, (<-setups)["setup"]); !reflect.DeepEqual(second["sessionResumption"], map[string]any{"handle": "before-call"}) {
				t.Fatalf("resumed setup: %v", second["sessionResumption"])
			}
			if err := <-result; err != nil {
				t.Fatalf("abandoned tool result ended voice: %v", err)
			}
			sink.waitForKind(t, voicev3.MessageKindInterrupted, 1)
			// The client already answered the abandoned call, so it has nothing to stop.
			if sink.pcmLen() != 0 || !slices.Contains(sink.kinds(), voicev3.MessageKindSpeechEnded) || slices.Contains(sink.kinds(), voicev3.MessageKindToolCancel) {
				t.Fatalf("abandoned work: audio=%d kinds=%v", sink.pcmLen(), sink.kinds())
			}
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"user.message","text":"again"}`)); err != nil {
				t.Fatal(err)
			}
			if _, ok := (<-sent)["clientContent"]; !ok {
				t.Fatal("abandoned tool result reached the resumed connection")
			}
			if slices.Contains(sink.kinds(), voicev3.MessageKindError) || sink.wasCanceled() {
				t.Fatalf("resumed session failed: %v", sink.kinds())
			}
		})

		t.Run("lost connection without a handle ends the session", func(t *testing.T) {
			t.Parallel()
			connected := make(chan struct{})
			var conns atomic.Int32
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				conns.Add(1)
				readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
				select {
				case <-connected:
				case <-ctx.Done():
					return
				}
				_ = ws.Close(websocket.StatusPolicyViolation, "connection reset")
			})
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"}}`)); err != nil {
				t.Fatal(err)
			}
			close(connected)
			sink.waitForKind(t, voicev3.MessageKindError, 1)
			if n := conns.Load(); n != 1 {
				t.Fatalf("connections = %d", n)
			}
		})
	})

	t.Run("receive", func(t *testing.T) {
		t.Parallel()
		t.Run("invalid audio reports an error", func(t *testing.T) {
			t.Parallel()
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				readRealtimeFixture(t, ctx, ws)
				writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
				writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"bad","data":"AAAA"}}]}}}`)
				_, _, _ = ws.Read(ctx)
			})
			if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"}}`)); err != nil {
				t.Fatal(err)
			}
			sink.waitForKind(t, voicev3.MessageKindError, 1)
			if sink.wasCanceled() || sink.pcmLen() != 0 {
				t.Fatal("failure canceled before error delivery or accepted invalid audio")
			}
		})
	})

	t.Run("close", func(t *testing.T) {
		t.Parallel()
		t.Run("during setup", func(t *testing.T) {
			t.Parallel()
			seen := make(chan struct{})
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				readRealtimeFixture(t, ctx, ws)
				close(seen)
				_, _, _ = ws.Read(ctx)
			})
			done := make(chan error, 1)
			var workers sync.WaitGroup
			workers.Go(func() {
				done <- s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{"systemInstruction":"test"}}`))
			})
			t.Cleanup(func() { s.cancel(); workers.Wait() })
			<-seen
			if err := s.close(); err != nil {
				t.Fatal(err)
			}
			if err := <-done; err == nil {
				t.Fatal("setup survived close")
			}
			if sink.isReady() || sink.wasCanceled() || len(sink.kinds()) != 0 {
				t.Fatalf("close emitted gateway events: %v", sink.kinds())
			}
		})
	})
}

func newGeminiGateway(t *testing.T, script func(context.Context, *websocket.Conn)) (*realtimeBridgeSession, *realtimeEventSink) {
	sink := &realtimeEventSink{events: make(chan struct{}, 1)}
	backend := newGeminiFixtureBackend(t, script)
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
	return s, sink
}

// geminiSwapBarrier pauses a connection swap after it holds client sends.
type geminiSwapBarrier struct {
	*realtimeEventSink

	reached chan struct{}
	release chan struct{}
}

func (s *geminiSwapBarrier) clearAssistantAudio() {
	close(s.reached)
	<-s.release
	s.realtimeEventSink.clearAssistantAudio()
}

// geminiTranscriptBarrier pauses gateway delivery after genai has decoded a
// frame, exposing the cancellation/result race without scheduling assumptions.
type geminiTranscriptBarrier struct {
	*realtimeEventSink

	reached chan struct{}
	release chan struct{}
}

func (s *geminiTranscriptBarrier) sendGatewayMessage(ctx context.Context, data []byte) error {
	var msg voicev3.TranscriptDelta
	if err := json.Unmarshal(data, &msg); err != nil {
		return err
	}
	if msg.Kind == voicev3.MessageKindTranscriptDelta && msg.Text == "stopping" {
		select {
		case s.reached <- struct{}{}:
		case <-ctx.Done():
			return ctx.Err()
		}
		select {
		case <-s.release:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	return s.realtimeEventSink.sendGatewayMessage(ctx, data)
}

// doneSignal closes signal the first time a caller asks for Done.
type doneSignal struct {
	context.Context

	once   sync.Once
	signal chan struct{}
}

func (d *doneSignal) Done() <-chan struct{} {
	d.once.Do(func() { close(d.signal) })
	return d.Context.Done()
}

//nolint:paralleltest,tparallel // setFixtureKeys sets process environment variables, which forbids t.Parallel.
func TestPeerRelay(t *testing.T) {
	setFixtureKeys(t)
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		t.Run("tools and renegotiation", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
			t.Cleanup(cancel)
			fake, c := newGeminiPeerSession(ctx, t)
			plan := c.plan(ctx)
			if want := []voicev3.PeerDataChannel{{Label: "events", Relay: true}}; !reflect.DeepEqual(plan.DataChannels, want) {
				t.Fatalf("peer.plan channels = %+v, want %+v", plan.DataChannels, want)
			}
			c.answer(ctx, &plan)
			in := <-fake.Interactions()
			leg := <-in.Legs()
			c.next(ctx, voicev3.MessageKindSessionReady)
			if got := in.Config.Tools; len(got) != 1 || got[0].Name != "lookup" {
				t.Fatalf("interaction tools = %+v", got)
			}
			<-leg.Connected()

			// Google's binary events reach the gateway through the client, and
			// the tool result returns to Google through it.
			sendEvent(ctx, t, in, `{"event_type":"function_call","call_id":"c1","name":"lookup","arguments":{"q":"x"}}`)
			var call voicev3.ToolCall
			data, _ := c.next(ctx, voicev3.MessageKindToolCall)
			if err := json.Unmarshal(data, &call); err != nil {
				t.Fatal(err)
			}
			if call.ID != "c1" || call.Name != "lookup" || string(call.Args) != `{"q":"x"}` {
				t.Fatalf("tool.call = %+v", call)
			}
			c.write(ctx, voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: "c1", Name: "lookup", Result: []byte(`{"a":1}`)})
			if ev := readEvent(ctx, t, in); ev["event_type"] != "function_result" || ev["call_id"] != "c1" {
				t.Fatalf("relayed result = %v", ev)
			}
			if got := leg.DataChannels(); !slices.Equal(got, []string{"events"}) {
				t.Fatalf("client channels = %q", got)
			}

			// Google drains the leg: the gateway plans a new connection to
			// the same interaction, and the conversation continues on it.
			sendEvent(ctx, t, in, `{"event_type":"interaction.requires_reconnection"}`)
			next := c.plan(ctx)
			if next.ID == plan.ID || !reflect.DeepEqual(next.DataChannels, plan.DataChannels) {
				t.Fatalf("replacement plan = %+v after %+v", next, plan)
			}
			c.answer(ctx, &next)
			leg2 := <-in.Legs()
			<-leg2.Connected()
			sendEvent(ctx, t, in, `{"event_type":"output.transcript.delta","text":"Hi","transcript_id":"t1","transcription_type":"final"}`)
			var delta voicev3.TranscriptDelta
			data, _ = c.next(ctx, voicev3.MessageKindTranscriptDelta)
			if err := json.Unmarshal(data, &delta); err != nil {
				t.Fatal(err)
			}
			if delta.Speaker != voicev3.SpeakerAssistant || delta.Text != "Hi" {
				t.Fatalf("transcript.delta = %+v", delta)
			}

			// session.close completes the interaction through the relay.
			c.write(ctx, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
			if ev := readEvent(ctx, t, in); ev["event_type"] != "interaction.complete" {
				t.Fatalf("close sent %v", ev)
			}
			if s := c.awaitFinalUsage(ctx); s != 1 {
				t.Errorf("final usage = %g s, want 1", s)
			}
		})
		t.Run("held while no channel is open", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
			t.Cleanup(cancel)
			fake, c := newGeminiPeerSession(ctx, t)
			plan := c.plan(ctx)
			c.answer(ctx, &plan)
			in := <-fake.Interactions()
			<-(<-in.Legs()).Connected()
			c.next(ctx, voicev3.MessageKindSessionReady)
			sendEvent(ctx, t, in, `{"event_type":"function_call","call_id":"c1","name":"lookup","arguments":{}}`)
			c.next(ctx, voicev3.MessageKindToolCall)
			sendEvent(ctx, t, in, `{"event_type":"interaction.requires_reconnection"}`)
			next := c.plan(ctx)
			// The result goes out before the new connection exists; the
			// client writes it once the new channel opens.
			c.closePeer()
			c.write(ctx, voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: "c1", Name: "lookup", Result: []byte(`{}`)})
			c.answer(ctx, &next)
			if ev := readEvent(ctx, t, in); ev["event_type"] != "function_result" {
				t.Fatalf("relayed result = %v", ev)
			}
		})
		t.Run("MOSS tools and interruption", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
			t.Cleanup(cancel)
			m := newMOSSPeerSession(ctx, t)
			plan, live := m.open(ctx, t)
			want := []voicev3.PeerDataChannel{
				{Label: "control", NegotiatedID: new(0), Relay: true},
				{Label: "rtc-ctl", NegotiatedID: new(1), Relay: true},
				{Label: "telemetry", NegotiatedID: new(2), Unordered: true, MaxRetransmits: new(0), Relay: true},
			}
			if !plan.RelayOnly || !reflect.DeepEqual(plan.DataChannels, want) {
				t.Fatalf("peer.plan = %+v", plan)
			}

			m.send(t, live, "control", `{"action":"response.created","data":{"run_id":"r1","turn_id":"1"}}`)
			m.send(t, live, "control", `{"action":"response.function_call_arguments.done","data":{"response_id":"r1","call_id":"c1","name":"lookup","arguments":"{\"q\":\"x\"}"}}`)
			var call voicev3.ToolCall
			m.c.nextAs(ctx, voicev3.MessageKindToolCall, &call)
			if call.ID != "c1" || call.Name != "lookup" || string(call.Args) != `{"q":"x"}` {
				t.Fatalf("tool.call = %+v", call)
			}
			m.c.write(ctx, voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: "c1", Name: "lookup", Result: []byte(`{"a":1}`)})
			m.expect(ctx, t, live, "control", `{"action":"conversation.item.create","item":{"type":"function_call_output","call_id":"c1","output":"{\"a\":1}"}}`)

			// The reply plays, then the user interrupts it: MOSS learns at once
			// how much of it the client played.
			m.send(t, live, "rtc-ctl", `{"action":"rtc.scope_start","data":{"run_id":"r1","turn_id":"1","start_sample":0}}`)
			m.play(ctx, t, live, plan, "r1", 4800)
			m.send(t, live, "control", `{"action":"response.audio.stop","data":{"run_id":"r1","turn_id":"1"}}`)
			m.expectPlayed(ctx, t, live, "rtc-ctl", "rtc.settle", "r1", 4800)
			m.c.next(ctx, voicev3.MessageKindInterrupted)

			m.c.write(ctx, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
			m.awaitClosed(ctx, t, live)
			if s := m.c.awaitFinalUsage(ctx); s != 1.5 {
				t.Errorf("final usage = %g s, want 1.5", s)
			}
		})
		t.Run("MOSS while the control connection is lost", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
			t.Cleanup(cancel)
			m := newMOSSPeerSession(ctx, t)
			plan, live := m.open(ctx, t)
			m.send(t, live, "rtc-ctl", `{"action":"rtc.scope_start","data":{"run_id":"r1","turn_id":"1","start_sample":0}}`)
			m.play(ctx, t, live, plan, "r1", 4800)
			m.c.drop()
			// The client keeps what MOSS sends meanwhile, and no report.
			m.send(t, live, "control", `{"action":"response.audio.stop","data":{"run_id":"r1","turn_id":"1"}}`)
			m.send(t, live, "control", `{"action":"response.interrupted","data":{"run_id":"r1","turn_id":"1","reason":"barge-in"}}`)
			m.c.awaitSent(ctx, "response.interrupted")
			m.c.resume(ctx, dialControl(ctx, t, m.url))
			m.expectPlayed(ctx, t, live, "rtc-ctl", "rtc.settle", "r1", 4800)
			m.c.next(ctx, voicev3.MessageKindInterrupted)
			m.send(t, live, "rtc-ctl", `{"action":"rtc.scope_start","data":{"run_id":"r2","turn_id":"2","start_sample":4800}}`)
			m.play(ctx, t, live, plan, "r2", 9600)
			m.c.write(ctx, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
			m.awaitClosed(ctx, t, live)
		})
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		t.Run("channel outside the plan", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
			t.Cleanup(cancel)
			fake, c := newGeminiPeerSession(ctx, t)
			plan := c.plan(ctx)
			c.answer(ctx, &plan)
			<-fake.Interactions()
			c.write(ctx, voicev3.PeerData{Kind: voicev3.MessageKindPeerData, Label: "other", Data: "{}"})
			var e voicev3.Error
			c.nextAs(ctx, voicev3.MessageKindError, &e)
			if !strings.Contains(e.Message, `"other"`) {
				t.Fatalf("error = %q", e.Message)
			}
		})
		t.Run("MOSS connection limit", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
			t.Cleanup(cancel)
			m := newMOSSPeerSession(ctx, t)
			m.fake.AtLimit.Store(true)
			plan := m.c.plan(ctx)
			m.c.offer(ctx, &plan)
			var e voicev3.Error
			m.c.nextAs(ctx, voicev3.MessageKindError, &e)
			if !strings.Contains(e.Message, "too many concurrent MOSS connections") {
				t.Fatalf("error = %q", e.Message)
			}
		})
		t.Run("MOSS session limit", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
			t.Cleanup(cancel)
			m := newMOSSPeerSession(ctx, t)
			_, live := m.open(ctx, t)
			// MOSS offers a resume, which the gateway does not take.
			m.send(t, live, "control", `{"action":"session.closing","data":{"reason":"max_connection_duration","reconnect":true}}`)
			m.send(t, live, "control", `{"action":"session.closed","data":{"usage":{"audio_duration_ms":3600000,"video_duration_ms":0,"web_search_count":0}}}`)
			data, kind := m.c.next(ctx, voicev3.MessageKindError, voicev3.MessageKindPeerPlan)
			var e voicev3.Error
			if err := json.Unmarshal(data, &e); err != nil || kind != voicev3.MessageKindError || e.Message != "moss: session closed: max_connection_duration" {
				t.Fatalf("the gateway sent %s", data)
			}
			select {
			case <-m.c.done:
			case <-ctx.Done():
				t.Fatal("the control connection stayed open")
			}
			m.awaitClosed(ctx, t, live)
		})
	})
}

// mossPeerSession is a control session on a provider-media choice of
// moss-live-1.1 whose provider is a fake MOSS-Live endpoint. It fails the test
// when a credential that the endpoint issued reaches the gateway's logs or
// activity log.
type mossPeerSession struct {
	fake *mosslivetest.Server
	c    *relayClient
	url  string
}

// newMOSSPeerSession opens the session and sends session.setup with one tool.
func newMOSSPeerSession(ctx context.Context, t *testing.T) *mossPeerSession {
	fake, err := mosslivetest.New(ctx, testlog.New(t), "127.0.0.1")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(fake.Close)
	endpoint, err := url.Parse(fake.URL)
	if err != nil {
		t.Fatal(err)
	}
	var logs lockedBuffer
	log := slog.New(slog.NewTextHandler(io.MultiWriter(t.Output(), &logs), &slog.HandlerOptions{Level: slog.LevelDebug}))
	dir := t.TempDir()
	bridge, err := newBridgeWithBackend(ctx, log, &realtimeFixtureBackend{log: log, provider: "moss", model: "moss-live-1.1", peerMedia: true, endpoint: endpoint}, configdata.WebRTC{DisableUPnP: true}, dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		bridge.CloseAll(context.WithoutCancel(ctx))
		paths, err := filepath.Glob(filepath.Join(dir, "*.zst"))
		if err != nil || len(paths) != 1 {
			t.Fatalf("activity logs %q, %v", paths, err)
		}
		activity := readActivityArchive(t, paths[0])
		if !bytes.Contains(activity, []byte("session.setup")) {
			t.Errorf("activity log = %s", activity)
		}
		if bytes.Contains(activity, []byte(mosslivetest.SecretPrefix)) {
			t.Errorf("the activity log holds a credential: %s", activity)
		}
		if strings.Contains(logs.String(), mosslivetest.SecretPrefix) {
			t.Error("the logs hold a credential")
		}
	})
	u := controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC})
	c := newRelayClient(ctx, t, dialControl(ctx, t, u))
	c.write(ctx, lookupSetup())
	return &mossPeerSession{fake: fake, c: c, url: u}
}

// open connects the client to MOSS and waits for session.ready.
func (m *mossPeerSession) open(ctx context.Context, t *testing.T) (*voicev3.PeerPlan, *mosslivetest.Session) {
	plan := m.c.plan(ctx)
	m.c.answer(ctx, &plan)
	live := <-m.fake.Sessions()
	select {
	case <-live.Connected():
	case <-m.c.peerFailed():
		t.Fatal("MOSS peer connection failed")
	case <-ctx.Done():
		t.Fatalf("MOSS peer did not connect: %v", ctx.Err())
	}
	m.expectSettings(ctx, t, live)
	m.c.next(ctx, voicev3.MessageKindSessionReady)
	return &plan, live
}

// expectSettings checks what the gateway sends first.
func (m *mossPeerSession) expectSettings(ctx context.Context, t *testing.T, live *mosslivetest.Session) {
	m.expect(ctx, t, live, "rtc-ctl", `{"action":"rtc.timing","data":{"enabled":true}}`)
	var update struct {
		Action  moss.ClientAction `json:"action"`
		Session struct {
			Instructions string      `json:"instructions"`
			Tools        []moss.Tool `json:"tools"`
		} `json:"session"`
	}
	readMOSS(ctx, t, live, "control", &update)
	if s := &update.Session; update.Action != moss.ClientSessionUpdate || s.Instructions == "" || len(s.Tools) != 1 || s.Tools[0].Name != "lookup" {
		t.Fatalf("settings = %+v", update)
	}
}

func (*mossPeerSession) send(t *testing.T, live *mosslivetest.Session, label, message string) {
	if err := live.Send(label, message); err != nil {
		t.Fatal(err)
	}
}

// expect checks the next message of the gateway on a channel.
func (*mossPeerSession) expect(ctx context.Context, t *testing.T, live *mosslivetest.Session, label, want string) {
	got, err := live.Read(ctx, label)
	if err != nil {
		t.Fatal(err)
	}
	if string(got) != want {
		t.Fatalf("%s message %s, want %s", label, got, want)
	}
}

// play reports that the client played n samples of plan's connection until
// MOSS hears of it for run. The first reports may precede the relayed start of
// the run.
func (m *mossPeerSession) play(ctx context.Context, t *testing.T, live *mosslivetest.Session, plan *voicev3.PeerPlan, run string, n int64) {
	got := make(chan struct{})
	var wg sync.WaitGroup
	wg.Go(func() {
		tick := time.NewTicker(20 * time.Millisecond)
		defer tick.Stop()
		for {
			if err := m.c.report(ctx, plan, n); err != nil {
				if ctx.Err() == nil {
					t.Errorf("report: %v", err)
				}
				return
			}
			select {
			case <-tick.C:
			case <-got:
				return
			case <-ctx.Done():
				return
			}
		}
	})
	defer wg.Wait()
	defer close(got)
	m.expectPlayed(ctx, t, live, "telemetry", moss.PlaybackPosition, run, n)
}

// expectPlayed checks the count of run's played samples in the next message
// about run on a channel.
func (*mossPeerSession) expectPlayed(ctx context.Context, t *testing.T, live *mosslivetest.Session, label string, action moss.PlaybackAction, run string, n int64) {
	for {
		var msg moss.PlaybackMessage
		readMOSS(ctx, t, live, label, &msg)
		if msg.Data.RunID != run {
			continue
		}
		if msg.Action != action || msg.Data.JitterBufferEmittedCount != n {
			t.Fatalf("%s message %+v, want %s of %d samples", label, msg.Data, action, n)
		}
		return
	}
}

func (*mossPeerSession) awaitClosed(ctx context.Context, t *testing.T, live *mosslivetest.Session) {
	select {
	case <-live.Closed():
	case <-ctx.Done():
		t.Fatal("the MOSS session stayed open")
	}
}

// readMOSS decodes the next message of the gateway on a channel into v.
func readMOSS(ctx context.Context, t *testing.T, live *mosslivetest.Session, label string, v any) {
	b, err := live.Read(ctx, label)
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(b, v); err != nil {
		t.Fatalf("%s: %v", b, err)
	}
}

// newGeminiPeerSession opens a control session on a provider-media choice of
// gemini-live-duplex-1 whose provider is a fake Live Interactions endpoint,
// and sends session.setup with one tool.
func newGeminiPeerSession(ctx context.Context, t *testing.T) (*geminilivetest.Server, *relayClient) {
	fake, err := geminilivetest.New(testlog.New(t))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(fake.Close)
	_, conn := openProviderMediaSession(ctx, t, fake.URL, "gemini", "gemini-live-duplex-1")
	return fake, newRelayClient(ctx, t, conn)
}

func sendEvent(ctx context.Context, t *testing.T, in *geminilivetest.Interaction, event string) {
	if err := in.Send(ctx, event); err != nil {
		t.Fatal(err)
	}
}

// readEvent returns the next event the client wrote to the interaction,
// skipping none.
func readEvent(ctx context.Context, t *testing.T, in *geminilivetest.Interaction) map[string]any {
	b, err := in.Read(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var ev map[string]any
	if err := json.Unmarshal(b, &ev); err != nil {
		t.Fatal(err)
	}
	return ev
}

// relayClient is a provider-media client of the control WebSocket: it opens
// each peer.plan's peer connection with a microphone track and the plan's
// channels, and relays the relayed ones with peer.data, as the web and
// Android clients do.
type relayClient struct {
	// Mic is the microphone track, added to each peer connection.
	Mic *webrtc.TrackLocalStaticSample
	// OnTrack, when set before answer, receives each peer connection's
	// remote tracks.
	OnTrack func(*webrtc.TrackRemote)
	// Remote receives the label of each relayed channel the remote opens.
	Remote chan string

	t       *testing.T
	arrived chan struct{}
	// done is closed once the connection ends, with err.
	done chan struct{}
	err  error
	wg   sync.WaitGroup

	// outMu orders the writes on conn, which is nil while dropped. sent keeps
	// the messages of the resume sequence.
	outMu sync.Mutex
	conn  *websocket.Conn
	sent  [][]byte

	mu sync.Mutex
	// inbox holds the gateway messages other than peer.data that next has not
	// returned.
	inbox [][]byte
	// billed is the session time of the latest session.usage.
	billed float64
	pc     *webrtc.PeerConnection
	failed chan struct{}
	// open maps each relayed label to the current peer connection's open
	// channel; held keeps the peer.data for labels without one.
	open map[string]*webrtc.DataChannel
	held []voicev3.PeerData
	// received counts the gateway messages of the resume sequence, and token is
	// the latest resume token.
	received int64
	token    string
}

func newRelayClient(ctx context.Context, t *testing.T, conn *websocket.Conn) *relayClient {
	mic, err := webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 2}, "audio", "relay-client")
	if err != nil {
		t.Fatal(err)
	}
	c := &relayClient{Mic: mic, Remote: make(chan string, 8), t: t, conn: conn, arrived: make(chan struct{}, 1), done: make(chan struct{}), open: map[string]*webrtc.DataChannel{}}
	t.Cleanup(func() {
		c.drop()
		c.closePeer()
		c.wg.Wait()
	})
	c.wg.Go(func() { c.read(ctx, conn) })
	return c
}

// drop loses the control WebSocket without a close frame. Until resume, the
// client keeps what it would write.
func (c *relayClient) drop() {
	c.outMu.Lock()
	conn := c.conn
	c.conn = nil
	c.outMu.Unlock()
	if conn != nil {
		_ = conn.CloseNow()
		<-c.done
	}
}

// resume continues a dropped session on conn, as [voicev3.SessionResume]
// describes.
func (c *relayClient) resume(ctx context.Context, conn *websocket.Conn) {
	c.mu.Lock()
	msg := voicev3.SessionResume{Kind: voicev3.MessageKindSessionResume, ResumeToken: c.token, Received: c.received}
	c.mu.Unlock()
	writeMessage(c.t, ctx, conn, msg)
	var resumed voicev3.SessionResumed
	if err := json.Unmarshal(expectKind(c.t, ctx, conn, voicev3.MessageKindSessionResumed), &resumed); err != nil {
		c.t.Fatal(err)
	}
	c.mu.Lock()
	c.token = resumed.ResumeToken
	c.mu.Unlock()
	c.outMu.Lock()
	c.done = make(chan struct{})
	c.outMu.Unlock()
	c.wg.Go(func() { c.read(ctx, conn) })
	c.outMu.Lock()
	defer c.outMu.Unlock()
	for _, data := range c.sent[resumed.Received:] {
		if err := conn.Write(ctx, websocket.MessageText, data); err != nil {
			c.t.Fatal(err)
		}
	}
	c.conn = conn
}

// read dispatches the gateway's messages until conn ends.
func (c *relayClient) read(ctx context.Context, conn *websocket.Conn) {
	for {
		_, data, err := conn.Read(ctx)
		if err != nil {
			c.err = err
			close(c.done)
			return
		}
		var env voicev3.MessageEnvelope
		if err := json.Unmarshal(data, &env); err != nil {
			c.t.Errorf("gateway message %s: %v", data, err)
			return
		}
		c.mu.Lock()
		c.received++
		if env.Kind == voicev3.MessageKindSessionReady {
			var ready voicev3.SessionReady
			_ = json.Unmarshal(data, &ready)
			c.token = ready.ResumeToken
		}
		if env.Kind == voicev3.MessageKindSessionUsage {
			var usage voicev3.SessionUsage
			if json.Unmarshal(data, &usage) == nil && usage.Totals.SessionSeconds != nil {
				c.billed = *usage.Totals.SessionSeconds
			}
		}
		c.mu.Unlock()
		if env.Kind != voicev3.MessageKindPeerData {
			c.mu.Lock()
			c.inbox = append(c.inbox, data)
			c.mu.Unlock()
			select {
			case c.arrived <- struct{}{}:
			default:
			}
			continue
		}
		var msg voicev3.PeerData
		if err := json.Unmarshal(data, &msg); err != nil {
			c.t.Errorf("peer.data %s: %v", data, err)
			return
		}
		c.mu.Lock()
		if dc := c.open[msg.Label]; dc != nil {
			c.sendLocked(dc, &msg)
		} else {
			c.held = append(c.held, msg)
		}
		c.mu.Unlock()
	}
}

func (c *relayClient) sendLocked(dc *webrtc.DataChannel, msg *voicev3.PeerData) {
	if err := dc.SendText(msg.Data); err != nil {
		c.t.Errorf("write %q: %v", msg.Label, err)
	}
}

// next returns the first unread gateway message of one of kinds, and its
// kind, failing on an error message unless kinds lists it.
func (c *relayClient) next(ctx context.Context, kinds ...voicev3.MessageKind) ([]byte, voicev3.MessageKind) {
	for {
		c.mu.Lock()
		for i, data := range c.inbox {
			var env voicev3.MessageEnvelope
			_ = json.Unmarshal(data, &env)
			if slices.Contains(kinds, env.Kind) {
				c.inbox = slices.Delete(c.inbox, i, i+1)
				c.mu.Unlock()
				return data, env.Kind
			}
			if env.Kind == voicev3.MessageKindError {
				c.mu.Unlock()
				c.t.Fatalf("gateway error while waiting for %v: %s", kinds, data)
			}
		}
		c.mu.Unlock()
		select {
		case <-c.arrived:
		case <-ctx.Done():
			c.t.Fatalf("no %v: %v", kinds, ctx.Err())
		}
	}
}

// write sends msg, or keeps it for resume while the connection is dropped.
func (c *relayClient) write(ctx context.Context, msg any) {
	data, err := json.Marshal(msg)
	if err != nil {
		c.t.Fatal(err)
	}
	if err := c.send(ctx, data); err != nil {
		c.t.Fatal(err)
	}
}

func (c *relayClient) send(ctx context.Context, data []byte) error {
	c.outMu.Lock()
	defer c.outMu.Unlock()
	c.sent = append(c.sent, data)
	if c.conn == nil {
		return nil
	}
	return c.conn.Write(ctx, websocket.MessageText, data)
}

// report tells the gateway that plan's peer connection played n samples.
func (c *relayClient) report(ctx context.Context, plan *voicev3.PeerPlan, n int64) error {
	data, err := json.Marshal(voicev3.PeerPlayback{Kind: voicev3.MessageKindPeerPlayback, PlanID: plan.ID, JitterBufferEmittedCount: n, TotalSamplesReceived: n, Audible: true})
	if err != nil {
		return err
	}
	c.outMu.Lock()
	defer c.outMu.Unlock()
	return c.conn.Write(ctx, websocket.MessageText, data)
}

// nextAs decodes the next message of kind into v.
func (c *relayClient) nextAs(ctx context.Context, kind voicev3.MessageKind, v any) {
	data, _ := c.next(ctx, kind)
	if err := json.Unmarshal(data, v); err != nil {
		c.t.Fatal(err)
	}
}

// sessionTime returns the session time of the latest session.usage.
func (c *relayClient) sessionTime() float64 {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.billed
}

// awaitFinalUsage waits until the gateway closes the session, and returns the
// billed seconds of its last session.usage.
func (c *relayClient) awaitFinalUsage(ctx context.Context) float64 {
	select {
	case <-c.done:
	case <-ctx.Done():
		c.t.Fatal("the control connection stayed open")
	}
	if websocket.CloseStatus(c.err) != websocket.StatusNormalClosure {
		c.t.Fatalf("control connection ended with %v", c.err)
	}
	return c.sessionTime()
}

// awaitSent waits until the client sent, or keeps, a message that holds text.
func (c *relayClient) awaitSent(ctx context.Context, text string) {
	for {
		c.outMu.Lock()
		found := slices.ContainsFunc(c.sent, func(data []byte) bool { return bytes.Contains(data, []byte(text)) })
		c.outMu.Unlock()
		if found {
			return
		}
		select {
		case <-time.After(5 * time.Millisecond):
		case <-ctx.Done():
			c.t.Fatalf("the client sent no %q", text)
		}
	}
}

// plan returns the next peer.plan, whose remote must be the provider.
func (c *relayClient) plan(ctx context.Context) voicev3.PeerPlan {
	var plan voicev3.PeerPlan
	data, _ := c.next(ctx, voicev3.MessageKindPeerPlan)
	if err := json.Unmarshal(data, &plan); err != nil {
		c.t.Fatal(err)
	}
	if plan.Remote != voicev3.PeerRemoteProvider {
		c.t.Fatalf("peer.plan remote = %q", plan.Remote)
	}
	return plan
}

// closePeer closes the current peer connection.
func (c *relayClient) closePeer() {
	c.mu.Lock()
	pc := c.pc
	c.pc = nil
	c.failed = nil
	clear(c.open)
	c.mu.Unlock()
	if pc != nil {
		_ = pc.Close()
	}
}

// peerFailed returns a channel closed if the current peer connection fails.
func (c *relayClient) peerFailed() <-chan struct{} {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.failed
}

// offer replaces the peer connection with plan's and offers it.
func (c *relayClient) offer(ctx context.Context, plan *voicev3.PeerPlan) {
	c.closePeer()
	cfg := webrtc.Configuration{}
	for _, srv := range plan.ICEServers {
		cfg.ICEServers = append(cfg.ICEServers, webrtc.ICEServer{URLs: srv.URLs, Username: srv.Username, Credential: srv.Credential})
	}
	var se webrtc.SettingEngine
	if plan.RelayOnly {
		cfg.ICETransportPolicy = webrtc.ICETransportPolicyRelay
		// Pion waits 2 s for a better candidate than a relay by default.
		se.SetRelayAcceptanceMinWait(0)
	}
	pc, err := webrtc.NewAPI(webrtc.WithSettingEngine(se)).NewPeerConnection(cfg)
	if err != nil {
		c.t.Fatal(err)
	}
	failed := make(chan struct{})
	var failOnce sync.Once
	c.mu.Lock()
	c.pc = pc
	c.failed = failed
	c.mu.Unlock()
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		c.mu.Lock()
		if c.pc == pc {
			c.t.Logf("relay peer state: %s", state)
		}
		c.mu.Unlock()
		if state == webrtc.PeerConnectionStateFailed {
			failOnce.Do(func() { close(failed) })
		}
	})
	pc.OnICEConnectionStateChange(func(state webrtc.ICEConnectionState) {
		c.mu.Lock()
		if c.pc == pc {
			c.t.Logf("relay ice state: %s", state)
		}
		c.mu.Unlock()
		if state == webrtc.ICEConnectionStateFailed {
			failOnce.Do(func() { close(failed) })
		}
	})
	if _, err := pc.AddTrack(c.Mic); err != nil {
		c.t.Fatal(err)
	}
	relayed := func(label string) bool {
		return slices.ContainsFunc(plan.DataChannels, func(d voicev3.PeerDataChannel) bool { return d.Relay && d.Label == label })
	}
	forward := func(dc *webrtc.DataChannel) {
		dc.OnMessage(func(m webrtc.DataChannelMessage) {
			msg := voicev3.PeerData{Kind: voicev3.MessageKindPeerData, Label: dc.Label(), Data: string(m.Data)}
			if !m.IsString {
				msg.Data = base64.StdEncoding.EncodeToString(m.Data)
				msg.Binary = true
			}
			c.t.Logf("relayed %s: %.200s", dc.Label(), m.Data)
			// Each channel's callbacks run in order on one goroutine.
			data, err := json.Marshal(&msg)
			if err == nil {
				err = c.send(ctx, data)
			}
			if err == nil {
				return
			}
			// The provider may still write once the gateway closed the session.
			c.outMu.Lock()
			done := c.done
			c.outMu.Unlock()
			select {
			case <-done:
			case <-ctx.Done():
			case <-time.After(time.Second):
				c.t.Errorf("relay %q: %v", dc.Label(), err)
			}
		})
	}
	for _, ch := range plan.DataChannels {
		init := webrtc.DataChannelInit{Ordered: new(!ch.Unordered)}
		if ch.NegotiatedID != nil {
			init.Negotiated = new(true)
			init.ID = new(uint16(*ch.NegotiatedID)) //nolint:gosec // The gateway sends an SCTP stream ID.
		}
		if ch.MaxRetransmits != nil {
			init.MaxRetransmits = new(uint16(*ch.MaxRetransmits)) //nolint:gosec // The gateway sends an RTCDataChannelInit value.
		}
		dc, err := pc.CreateDataChannel(ch.Label, &init)
		if err != nil {
			c.t.Fatal(err)
		}
		if !ch.Relay {
			continue
		}
		forward(dc)
		dc.OnOpen(func() {
			c.mu.Lock()
			defer c.mu.Unlock()
			if c.pc != pc {
				return
			}
			c.open[dc.Label()] = dc
			rest := c.held[:0]
			for i := range c.held {
				if c.held[i].Label == dc.Label() {
					c.sendLocked(dc, &c.held[i])
				} else {
					rest = append(rest, c.held[i])
				}
			}
			c.held = rest
		})
	}
	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		if relayed(dc.Label()) {
			forward(dc)
			select {
			case c.Remote <- dc.Label():
			default:
			}
		}
	})
	if c.OnTrack != nil {
		pc.OnTrack(func(tr *webrtc.TrackRemote, _ *webrtc.RTPReceiver) { c.OnTrack(tr) })
	}
	c.write(ctx, voicev3.PeerOffer{Kind: voicev3.MessageKindPeerOffer, PlanID: plan.ID, SDP: gatheredOffer(ctx, c.t, pc)})
}

// answer replaces the peer connection with plan's, offers it and applies the
// answer.
func (c *relayClient) answer(ctx context.Context, plan *voicev3.PeerPlan) {
	c.offer(ctx, plan)
	var answer voicev3.PeerAnswer
	data, _ := c.next(ctx, voicev3.MessageKindPeerAnswer)
	if err := json.Unmarshal(data, &answer); err != nil {
		c.t.Fatal(err)
	}
	if answer.PlanID != plan.ID {
		c.t.Fatalf("peer.answer for %q, want %q", answer.PlanID, plan.ID)
	}
	c.mu.Lock()
	pc := c.pc
	c.mu.Unlock()
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer.SDP}); err != nil {
		c.t.Fatal(err)
	}
}

// lockedBuffer is a log destination that a test reads while the gateway logs.
type lockedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *lockedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}
