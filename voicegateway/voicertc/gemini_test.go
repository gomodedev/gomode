// Tests Gemini gateway policy through genai's actual realtime transport.

package voicertc

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"reflect"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/maruel/genai"

	"github.com/gomodedev/gomode/internal/testlog"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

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
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Goog-Api-Key") != "test-key" || r.URL.RawQuery != "" {
			t.Error("provider authentication did not use the HTTP header")
		}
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

func readGeminiFixture(t *testing.T, ctx context.Context, ws *websocket.Conn) map[string]any {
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

func writeGeminiFixture(t *testing.T, ctx context.Context, ws *websocket.Conn, data string) {
	if err := ws.Write(ctx, websocket.MessageBinary, []byte(data)); err != nil {
		t.Error(err)
	}
}

func TestGeminiBridgeBackend(t *testing.T) {
	t.Parallel()
	t.Run("connect", func(t *testing.T) {
		t.Parallel()
		setupSeen := make(chan map[string]any, 1)
		accept := make(chan struct{})
		s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
			setupSeen <- readGeminiFixture(t, ctx, ws)
			select {
			case <-accept:
			case <-ctx.Done():
				return
			}
			writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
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
		voice := as[map[string]any](t, as[map[string]any](t, as[map[string]any](t, generation["speechConfig"])["voiceConfig"])["prebuiltVoiceConfig"])["voiceName"]
		if voice != "orus" {
			t.Fatalf("selected voice: %v", voice)
		}
		instruction := as[string](t, as[map[string]any](t, as[[]any](t, as[map[string]any](t, setup["systemInstruction"])["parts"])[0])["text"])
		//nolint:gosmopolitan // Assert the actual provider received the non-Latin fixture unchanged.
		if !strings.Contains(instruction, "この書庫の資料だけを説明してください。\n\nSpeak in fr-CA.") || !strings.Contains(instruction, "Bonjour 東京") {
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
		if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.close"}`)); !errors.Is(err, errSessionClosed) {
			t.Fatalf("session.close: %v", err)
		}
	})
}

func TestGeminiBridgeSession(t *testing.T) {
	t.Parallel()
	t.Run("response usage", func(t *testing.T) {
		t.Parallel()
		s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
			readGeminiFixture(t, ctx, ws)
			for _, frame := range []string{
				`{"setupComplete":{}}`,
				`{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]},"outputTranscription":{"text":"First reply.","finished":true},"generationComplete":true}}`,
				`{"serverContent":{"turnComplete":true},"usageMetadata":{"promptTokenCount":10,"responseTokenCount":2,"totalTokenCount":12}}`,
				`{"usageMetadata":{"promptTokenCount":3,"responseTokenCount":1,"totalTokenCount":4}}`,
				`{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]},"outputTranscription":{"text":"Second reply.","finished":true},"generationComplete":true}}`,
				`{"serverContent":{"turnComplete":true},"usageMetadata":{"promptTokenCount":20,"responseTokenCount":4,"totalTokenCount":24}}`,
			} {
				writeGeminiFixture(t, ctx, ws, frame)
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
	t.Run("cancelled host tools finish without ending voice", func(t *testing.T) {
		t.Parallel()
		for _, race := range []bool{false, true} {
			t.Run(map[bool]string{false: "after cancellation", true: "during cancellation delivery"}[race], func(t *testing.T) {
				t.Parallel()
				cancelCall := make(chan struct{})
				sent := make(chan map[string]any, 1)
				s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
					readGeminiFixture(t, ctx, ws)
					writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
					writeGeminiFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]}},"toolCall":{"functionCalls":[{"id":"cancelled-1","name":"lookup","args":{}}]}}`)
					select {
					case <-cancelCall:
					case <-ctx.Done():
						return
					}
					// Gemini has removed its correlation before the first normalized event
					// reaches the gateway; the tool-cancellation event follows the transcript.
					writeGeminiFixture(t, ctx, ws, `{"serverContent":{"interrupted":true,"outputTranscription":{"text":"stopping"}},"toolCallCancellation":{"ids":["cancelled-1"]}}`)
					sent <- readGeminiFixture(t, ctx, ws)
					writeGeminiFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AwA="}}]},"outputTranscription":{"text":"next","finished":true},"turnComplete":true}}`)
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
			setups <- readGeminiFixture(t, ctx, ws)
			writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
			// The turn ends while the async call is pending.
			writeGeminiFixture(t, ctx, ws, `{"toolCall":{"functionCalls":[{"id":"bg-1","name":"find","args":{}}]}}`)
			writeGeminiFixture(t, ctx, ws, `{"serverContent":{"outputTranscription":{"text":"Checking.","finished":true},"turnComplete":true}}`)
			sent <- readGeminiFixture(t, ctx, ws)
			writeGeminiFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQA="}}]},"outputTranscription":{"text":"Found it.","finished":true},"turnComplete":true}}`)
			writeGeminiFixture(t, ctx, ws, `{"toolCall":{"functionCalls":[{"id":"bg-2","name":"find","args":{}}]}}`)
			writeGeminiFixture(t, ctx, ws, `{"toolCallCancellation":{"ids":["bg-2"]}}`)
			sent <- readGeminiFixture(t, ctx, ws)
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

	t.Run("resumption", func(t *testing.T) {
		t.Parallel()
		t.Run("go away waits for a resumable point", func(t *testing.T) {
			t.Parallel()
			setups := make(chan map[string]any, 2)
			replaced := make(chan error, 1)
			var conns atomic.Int32
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				setups <- readGeminiFixture(t, ctx, ws)
				writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
				if conns.Add(1) == 2 {
					writeGeminiFixture(t, ctx, ws, `{"serverContent":{"outputTranscription":{"text":"resumed","finished":true},"turnComplete":true}}`)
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
					writeGeminiFixture(t, ctx, ws, frame)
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
						setups <- readGeminiFixture(t, ctx, ws)
						second := conns.Add(1) == 2
						if second {
							select {
							case <-release:
							case <-ctx.Done():
								return
							}
						}
						writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
						if second {
							sent <- readGeminiFixture(t, ctx, ws)
							_, _, _ = ws.Read(ctx)
							return
						}
						for _, frame := range []string{
							`{"toolCall":{"functionCalls":[{"id":"bg-1","name":"find","args":{}}]}}`,
							`{"serverContent":{"outputTranscription":{"text":"Checking.","finished":true},"turnComplete":true},"sessionResumptionUpdate":{"newHandle":"idle","resumable":true}}`,
							`{"goAway":{"timeLeft":"50s"}}`,
						} {
							writeGeminiFixture(t, ctx, ws, frame)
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
		t.Run("lost connection cancels unresumable work", func(t *testing.T) {
			t.Parallel()
			setups := make(chan map[string]any, 2)
			sent := make(chan map[string]any, 1)
			connected := make(chan struct{})
			var conns atomic.Int32
			s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
				setups <- readGeminiFixture(t, ctx, ws)
				writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
				if conns.Add(1) == 2 {
					sent <- readGeminiFixture(t, ctx, ws)
					_, _, _ = ws.Read(ctx)
					return
				}
				select {
				case <-connected:
				case <-ctx.Done():
					return
				}
				writeGeminiFixture(t, ctx, ws, `{"sessionResumptionUpdate":{"newHandle":"before-call","resumable":true}}`)
				writeGeminiFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]}},"toolCall":{"functionCalls":[{"id":"call-1","name":"lookup","args":{}}]}}`)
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
				readGeminiFixture(t, ctx, ws)
				writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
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
	t.Run("acceptClientMessage", func(t *testing.T) {
		t.Parallel()
		sent := make(chan []map[string]any, 1)
		s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
			readGeminiFixture(t, ctx, ws)
			writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
			messages := []map[string]any{readGeminiFixture(t, ctx, ws), readGeminiFixture(t, ctx, ws)}
			writeGeminiFixture(t, ctx, ws, `{"toolCall":{"functionCalls":[{"name":"lookup","args":{"key":7}}]}}`)
			messages = append(messages, readGeminiFixture(t, ctx, ws))
			sent <- messages
			writeGeminiFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQACAA=="}}]},"outputTranscription":{"text":"done","finished":true},"turnComplete":true}}`)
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
	t.Run("handleEvent", func(t *testing.T) {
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
	t.Run("empty server instructions", func(t *testing.T) {
		t.Parallel()
		setups := make(chan map[string]any, 1)
		s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
			setups <- readGeminiFixture(t, ctx, ws)
			writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
			_, _, _ = ws.Read(ctx)
		})
		if err := s.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup","context":{}}`)); err != nil {
			t.Fatal(err)
		}
		setup := as[map[string]any](t, (<-setups)["setup"])
		instruction := as[string](t, as[map[string]any](t, as[[]any](t, as[map[string]any](t, setup["systemInstruction"])["parts"])[0])["text"])
		if strings.Count(instruction, "Speak in en-US.") != 1 {
			t.Fatalf("empty server instructions must receive common policy exactly once: %q", instruction)
		}
		if !sink.isReady() {
			t.Fatal("empty server instructions prevented readiness")
		}
	})
	t.Run("close during setup", func(t *testing.T) {
		t.Parallel()
		seen := make(chan struct{})
		s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
			readGeminiFixture(t, ctx, ws)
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
	t.Run("receive failure", func(t *testing.T) {
		t.Parallel()
		s, sink := newGeminiGateway(t, func(ctx context.Context, ws *websocket.Conn) {
			readGeminiFixture(t, ctx, ws)
			writeGeminiFixture(t, ctx, ws, `{"setupComplete":{}}`)
			writeGeminiFixture(t, ctx, ws, `{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"bad","data":"AAAA"}}]}}}`)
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
	t.Run("validation", func(t *testing.T) {
		t.Parallel()
		s, _ := newGeminiGateway(t, func(context.Context, *websocket.Conn) { t.Error("invalid setup reached provider") })
		for _, data := range []string{`{"kind":"session.setup","voice":{"language":"en_US"},"context":{"systemInstruction":"test"}}`, `{"kind":"session.setup","tools":[{"name":"bad","parameters":[]}],"context":{"systemInstruction":"test"}}`, `{"provider":"wire"}`} {
			if err := s.acceptClientMessage(t.Context(), []byte(data)); err == nil {
				t.Fatalf("accepted %s", data)
			}
		}
	})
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
