// Tests chronological local-stack events with controlled transport and speech barriers.

package voicertc

import (
	"context"
	"encoding/base64"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"iter"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	"github.com/maruel/genai"
	"github.com/maruel/genai/base"
	"github.com/maruel/genai/httprecord"
	"github.com/maruel/genai/providers/openairesponses"
	"github.com/maruel/genaipy/providers/crispasr"
)

func TestLocalStackModelsForConfigCodex(t *testing.T) {
	t.Setenv("OPENAI_API_KEY", "")
	dir := t.TempDir()
	t.Setenv("CODEX_HOME", dir)
	payload := base64.RawURLEncoding.EncodeToString([]byte(`{"exp":4102444800,"https://api.openai.com/auth":{"chatgpt_account_id":"runtime-account","chatgpt_user_id":"runtime-user"}}`))
	doc := fmt.Sprintf(`{"auth_mode":"chatgpt","tokens":{"access_token":"header.%s.signature","account_id":"runtime-account"}}`, payload)
	if err := os.WriteFile(filepath.Join(dir, "auth.json"), []byte(doc), 0o600); err != nil {
		t.Fatal(err)
	}
	transport := &codexModelTransport{test: t}
	previousTransport := base.DefaultTransport
	base.DefaultTransport = transport
	t.Cleanup(func() { base.DefaultTransport = previousTransport })
	cfg := &voicegateway.PipelineConfig{TextOnly: true, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "openai", Auth: openairesponses.AuthCodex, Model: "gpt-6-luna", Effort: genai.EffortLow}}}
	models, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), cfg, llamaLauncher(func(context.Context, string, int) (managedServer, error) {
		t.Fatal("subscription LLM started a managed runtime")
		return nil, errors.New("unexpected managed runtime")
	}))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := models.runtime.Close(); err != nil {
			t.Error(err)
		}
	})
	step, err := models.llm.newConversation("Be brief.", nil, false).user(t.Context(), "Hi")
	if err != nil {
		t.Fatal(err)
	}
	var text strings.Builder
	step.stream(func(fragment llmFragment) bool { text.WriteString(fragment.text); return true })
	reply, err := step.finish()
	if err != nil {
		t.Fatal(err)
	}
	if reply.text != "Luna works." || text.String() != reply.text || transport.requests != 2 {
		t.Fatalf("subscription reply = %q, stream = %q, requests = %d", reply.text, text.String(), transport.requests)
	}
}

type codexModelTransport struct {
	test     *testing.T
	requests int
}

func (t *codexModelTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	t.requests++
	if r.URL.Host != "chatgpt.com" || r.Header.Get("Originator") != "gomode" || r.Header.Get("User-Agent") != "gomode" || r.Header.Get("Chatgpt-Account-Id") != "runtime-account" {
		t.test.Error("runtime request lost subscription endpoint or gomode/account identity")
	}
	contentType, body := "application/json", `{"models":[{"slug":"gpt-6-luna","display_name":"Luna"}]}`
	if r.URL.Path == "/backend-api/codex/responses" {
		var request struct {
			Model        string `json:"model"`
			Instructions string `json:"instructions"`
			Store        bool   `json:"store"`
			Stream       bool   `json:"stream"`
			Reasoning    struct {
				Effort string `json:"effort"`
			} `json:"reasoning"`
		}
		if err := json.UnmarshalRead(r.Body, &request); err != nil {
			t.test.Error(err)
		}
		if request.Model != "gpt-6-luna" || request.Store || !request.Stream || request.Instructions != "Be brief." || request.Reasoning.Effort != "low" {
			t.test.Errorf("runtime request policy = %+v", request)
		}
		contentType = "text/event-stream"
		body = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"Luna works.\"}\n\ndata: {\"type\":\"response.metadata\",\"metadata\":{}}\n\ndata: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":3,\"total_tokens\":13}}}\n\n"
	} else if r.URL.Path != "/backend-api/codex/models" {
		t.test.Errorf("unexpected subscription path %q", r.URL.Path)
	}
	return &http.Response{StatusCode: http.StatusOK, Header: http.Header{"Content-Type": {contentType}}, Body: io.NopCloser(strings.NewReader(body))}, nil
}

func TestManagedLlamaReleaseCache(t *testing.T) {
	t.Parallel()
	synctest.Test(t, func(t *testing.T) {
		r := newManagedLlamaReleaseCache()
		// Another choice owns the shared release download.
		r.gate <- struct{}{}
		ctx, cancel := context.WithCancel(t.Context())
		t.Cleanup(cancel)
		done := make(chan error, 1)
		go func() { _, err := r.executable(ctx, t.TempDir(), "unused"); done <- err }()
		synctest.Wait()
		cancel()
		if err := <-done; !errors.Is(err, context.Canceled) {
			t.Fatalf("queued initialization = %v", err)
		}
		<-r.gate
	})
}

type chronologicalWireMessage struct {
	Role       string `json:"role"`
	Content    string `json:"content"`
	ToolCallID string `json:"tool_call_id"`
	ToolCalls  []struct {
		ID       string `json:"id"`
		Function struct {
			Name      string `json:"name"`
			Arguments string `json:"arguments"`
		} `json:"function"`
	} `json:"tool_calls"`
}

type controlledRequest struct {
	messages  []chronologicalWireMessage
	release   chan string
	cancelled chan struct{}
}

type barrierSink struct {
	captureSink

	messages chan []byte
}

func (s *barrierSink) backendReady(ctx context.Context) {
	_ = s.sendGatewayMessage(ctx, gatewaySessionReady())
}

func (s *barrierSink) sendGatewayError(ctx context.Context, message string) {
	s.reportError(ctx, message, false)
}

func (s *barrierSink) sendTurnError(ctx context.Context, message string) {
	s.reportError(ctx, message, true)
}

func (s *barrierSink) reportError(ctx context.Context, message string, recoverable bool) {
	_ = s.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev2.Error{
		Kind: voicev2.MessageKindError, Message: message, Recoverable: recoverable,
	}))
}

func (s *barrierSink) sendGatewayMessage(ctx context.Context, data []byte) error {
	if err := s.captureSink.sendGatewayMessage(ctx, data); err != nil {
		return err
	}
	select {
	case s.messages <- slices.Clone(data):
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// interruptibleSpeech holds synthesis until cancellation, proving tools remain
// session-owned while speech and generation are superseded.
type interruptibleSpeech struct {
	anyLanguage
	noVoiceSelection

	started chan struct{}
	stopped chan struct{}
	once    sync.Once
}

func (s *interruptibleSpeech) synthesize(ctx context.Context, _, _, _ string) iter.Seq2[[]byte, error] {
	return func(yield func([]byte, error) bool) {
		hold := false
		s.once.Do(func() { hold = true })
		if hold {
			close(s.started)
			yield([]byte{1, 2}, nil)
			<-ctx.Done()
			close(s.stopped)
			return
		}
		yield([]byte{1, 2}, nil)
	}
}

//nolint:tparallel // The managed case sets process environment variables with t.Setenv, which forbids t.Parallel.
func TestStartSpeechServer(t *testing.T) {
	t.Run("managed server starts when a session selects it", func(t *testing.T) {
		for _, asr := range []voicegateway.ASRConfig{
			{ID: "cohere-nano", Engine: voicegateway.ASREngineCrispASR, Server: voicegateway.ModelServerManaged, Model: string(crispasr.Nano)},
			{ID: "parakeet", Engine: voicegateway.ASREngineNemoSpeech, Server: voicegateway.ModelServerManaged, Model: "parakeet-tdt"},
		} {
			t.Run(string(asr.Engine), func(t *testing.T) {
				// Without a user cache directory, a managed start fails before it
				// downloads anything, which makes each attempt observable offline.
				for _, name := range []string{"HOME", "XDG_CACHE_HOME", "LocalAppData"} {
					t.Setenv(name, "")
				}
				p := newLocalStackPool(testlog.New(t), testRuntime)
				p.recognition = []voicegateway.ASRConfig{asr}
				b := p.llmBackend(&poolTestConfig("llm").LLM)
				t.Cleanup(func() {
					if err := b.Close(); err != nil {
						t.Error(err)
					}
				})
				text := b.newTextSession(t.Context(), "text", &captureSink{})
				if err := text.acceptClientMessage(t.Context(), mustJSON(t, voicev2.SessionSetup{Kind: voicev2.MessageKindSessionSetup})); err != nil {
					t.Fatalf("client speech session: %v", err)
				}
				if err := text.close(); err != nil {
					t.Fatal(err)
				}
				s, err := b.connect(t.Context(), "audio", &captureSink{})
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = s.close() })
				setup := voicev2.SessionSetup{Kind: voicev2.MessageKindSessionSetup, RecognitionModelID: asr.ID, Speech: &voicev2.SpeechConfig{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationClient}}
				if err := s.acceptClientMessage(t.Context(), mustJSON(t, setup)); err == nil || !strings.Contains(err.Error(), "get user cache dir") {
					t.Fatalf("selecting session = %v, want the managed start to fail on the cache directory", err)
				}
			})
		}
	})
	t.Run("operator server", func(t *testing.T) {
		t.Parallel()
		launch := func(context.Context, serverSpec) (managedServer, error) {
			t.Error("an operator server started a managed server")
			return nil, errors.New("unexpected launch")
		}
		const operator = "http://127.0.0.1:8080/asr"
		srv, err := startSpeechServer(t.Context(), operator, engineCrispASR, string(crispasr.Transcribe2), launch)
		if err != nil {
			t.Fatal(err)
		}
		if srv != (speechServer{url: operator}) {
			t.Fatalf("server %+v, want the operator server at %s", srv, operator)
		}
	})
}

func TestLocalStackChronologicalTransport(t *testing.T) {
	t.Parallel()
	for _, path := range []string{"text", "voice"} {
		t.Run(path, func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
			t.Cleanup(cancel)
			requests := make(chan controlledRequest, 10)
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				var body struct {
					Messages []chronologicalWireMessage `json:"messages"`
				}
				if err := json.UnmarshalRead(r.Body, &body); err != nil {
					t.Error(err)
					return
				}
				req := controlledRequest{messages: body.Messages, release: make(chan string), cancelled: make(chan struct{})}
				select {
				case requests <- req:
				case <-ctx.Done():
					return
				}
				select {
				case data := <-req.release:
					w.Header().Set("Content-Type", "text/event-stream")
					_, err := io.WriteString(w, "data: "+data+"\n\ndata: [DONE]\n\n")
					if err != nil {
						t.Error(err)
					}
				case <-r.Context().Done():
					close(req.cancelled)
				case <-ctx.Done():
				}
			}))
			t.Cleanup(server.Close)
			endpoint, err := localStackGenAIEndpoint(ctx, &voicegateway.ModelConfig{Provider: "openaicompatible", Server: voicegateway.ModelServer(server.URL + "/v1/chat/completions"), Model: "fake-supported"})
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				if err := endpoint.runtime.Close(); err != nil {
					t.Error(err)
				}
			})
			a := &genaiLLMAdapter{provider: endpoint.provider}
			recognitions := make(chan *fakeTranscription, 8)
			asr := newFakeLiveASR(recognitions)
			speech := &interruptibleSpeech{started: make(chan struct{}), stopped: make(chan struct{})}
			sink := &barrierSink{messages: make(chan []byte, 100)}
			backend := newTestLocalStackBackend(t, asr, a, speech)
			var conn *websocket.Conn
			var sess *localStackSession
			if path == "text" {
				conn = dialTextSession(t, newTestTextBridge(t, a))
			} else {
				sess = as[*localStackRuntime](t, stackVariant(t, backend, gatewaySpeechConfig()).loaded).newSession(ctx, "chronology", sink, false)
				t.Cleanup(func() {
					if sess != nil {
						if err := sess.close(); err != nil {
							t.Error(err)
						}
					}
				})
			}
			send := func(msg any) {
				if conn != nil {
					writeMessage(t, ctx, conn, msg)
					return
				}
				if err := sess.acceptClientMessage(ctx, mustJSON(t, msg)); err != nil {
					t.Fatal(err)
				}
			}
			readKind := func(want voicev2.MessageKind) []byte {
				for {
					var data []byte
					if conn != nil {
						_, data = readMessage(t, ctx, conn)
					} else {
						select {
						case data = <-sink.messages:
						case <-ctx.Done():
							t.Fatal("missing gateway event", want)
						}
					}
					var env voicev2.MessageEnvelope
					if err := json.Unmarshal(data, &env); err != nil {
						t.Fatal(err)
					}
					if env.Kind == want {
						return data
					}
					if env.Kind == voicev2.MessageKindError {
						t.Fatalf("unexpected gateway error: %s", data)
					}
				}
			}
			nextRequest := func() controlledRequest {
				select {
				case req := <-requests:
					return req
				case <-ctx.Done():
					t.Fatal("missing model request")
					return controlledRequest{}
				}
			}
			release := func(req controlledRequest, delta string) {
				select {
				case req.release <- `{"choices":[{"index":0,"delta":` + delta + `,"finish_reason":"stop"}]}`:
				case <-ctx.Done():
					t.Fatal("transport release blocked")
				}
			}
			utterance := func(text string) {
				if conn != nil {
					send(voicev2.UserMessage{Kind: voicev2.MessageKindUserMessage, Text: text})
					return
				}
				recognition := newFakeTranscription()
				recognitions <- recognition
				if err := sess.acceptMicPCM(ctx, loudPCM(120)); err != nil {
					t.Fatal(err)
				}
				if err := sess.acceptMicPCM(ctx, silencePCM(240)); err != nil {
					t.Fatal(err)
				}
				select {
				case <-recognition.committed:
				case <-ctx.Done():
					t.Fatal("utterance was not committed")
				}
				recognition.final(text, true)
			}
			send(voicev2.SessionSetup{Kind: voicev2.MessageKindSessionSetup, Context: voicev2.Context{SystemInstruction: "Follow latest intent; do not replay tools."}, Tools: []voicev2.ToolDeclaration{{Name: "task_status", Description: "Read a task state", Parameters: jsontext.Value(`{"type":"object","properties":{"task_id":{"type":"integer"}}}`)}}})
			readKind(voicev2.MessageKindSessionReady)
			utterance("Check task 3.")
			superseded := nextRequest()
			utterance("Actually, check task 7 instead.")
			latest := nextRequest()
			select {
			case <-superseded.cancelled:
			case <-ctx.Done():
				t.Fatal("generation was not cancelled")
			}
			wantUsers := []string{"Check task 3.", "Actually, check task 7 instead.", "Only status and reference. Do not change anything.", "Thanks."}
			assertChronologicalUsers(t, latest.messages, wantUsers[:2])
			// An active request's snapshot is unchanged by later event admission.
			assertChronologicalUsers(t, superseded.messages, wantUsers[:1])
			release(latest, `{"tool_calls":[{"index":0,"id":"A","type":"function","function":{"name":"task_status","arguments":"{\"task_id\":7}"}},{"index":1,"id":"C","type":"function","function":{"name":"task_status","arguments":"{\"task_id\":9}"}}]}`)
			readKind(voicev2.MessageKindToolCall)
			readKind(voicev2.MessageKindToolCall)
			// Input during host tools waits for the whole batch: providers reject
			// a user turn between a tool call and its result.
			utterance(wantUsers[2])
			if path == "voice" {
				// A live transcript is admitted asynchronously, under the event lock
				// that tool results take after its final transcript is emitted.
				for {
					var d voicev2.TranscriptDelta
					if err := json.Unmarshal(readKind(voicev2.MessageKindTranscriptDelta), &d); err != nil {
						t.Fatal(err)
					}
					if d.Speaker == voicev2.SpeakerUser && d.Text == wantUsers[2] {
						break
					}
				}
			}
			result := func(id, name, state string) {
				send(voicev2.ToolResult{Kind: voicev2.MessageKindToolResult, ID: id, Name: name, Result: jsontext.Value(fmt.Sprintf(`{"state":%q}`, state))})
			}
			for _, invalid := range []struct{ id, name string }{{"unknown", "task_status"}, {"A", "wrong"}} {
				result(invalid.id, invalid.name, "invalid")
				readKind(voicev2.MessageKindError)
			}
			result("C", "task_status", "paused-cobalt")
			result("A", "task_status", "running-amber")
			batch := nextRequest()
			assertChronologicalUsers(t, batch.messages, wantUsers[:3])
			assertWireResults(t, batch.messages, []string{"C", "A"})
			roles := make([]string, 0, len(batch.messages))
			for _, msg := range batch.messages {
				roles = append(roles, msg.Role)
			}
			if !slices.Equal(roles, []string{"system", "user", "user", "assistant", "tool", "tool", "user"}) {
				t.Fatalf("event chronology = %v", roles)
			}
			release(batch, `{"tool_calls":[{"index":0,"id":"B","type":"function","function":{"name":"task_status","arguments":"{\"task_id\":3}"}}]}`)
			data := readKind(voicev2.MessageKindToolCall)
			var b voicev2.ToolCall
			if err := json.Unmarshal(data, &b); err != nil {
				t.Fatal(err)
			}
			if b.ID != "B" || b.Name != "task_status" || string(b.Args) != `{"task_id":3}` {
				t.Fatalf("latest call = %+v", b)
			}
			// Interruption neither cancels the host tool nor drops its late result.
			send(voicev2.TurnCancel{Kind: voicev2.MessageKindTurnCancel})
			readKind(voicev2.MessageKindInterrupted)
			result("B", "task_status", "waiting-violet")
			late := nextRequest()
			assertWireResults(t, late.messages, []string{"C", "A", "B"})
			release(late, `{"content":"Waiting, violet."}`)
			if path == "voice" {
				select {
				case <-speech.started:
				case <-ctx.Done():
					t.Fatal("speech did not start")
				}
				send(voicev2.TurnCancel{Kind: voicev2.MessageKindTurnCancel})
				select {
				case <-speech.stopped:
				case <-ctx.Done():
					t.Fatal("speech waiter leaked")
				}
			} else {
				readKind(voicev2.MessageKindAssistantTextDelta)
				send(voicev2.TurnCancel{Kind: voicev2.MessageKindTurnCancel})
			}
			readKind(voicev2.MessageKindInterrupted)
			result("B", "task_status", "duplicate")
			readKind(voicev2.MessageKindError)
			utterance(wantUsers[3])
			final := nextRequest()
			assertChronologicalUsers(t, final.messages, wantUsers)
			var callIDs []string
			for _, msg := range final.messages {
				for _, call := range msg.ToolCalls {
					callIDs = append(callIDs, call.ID)
					if call.Function.Name != "task_status" {
						t.Fatal("unexpected tool", call.Function.Name)
					}
				}
			}
			if !slices.Equal(callIDs, []string{"A", "C", "B"}) {
				t.Fatalf("tool replay or invented call: %v", callIDs)
			}
			// Leave this generation in transport, then shut down. No tool waiter or
			// generation may keep the session alive.
			if sess != nil {
				if err := sess.close(); err != nil {
					t.Fatal(err)
				}
				sess = nil
			} else {
				send(voicev2.SessionClose{Kind: voicev2.MessageKindSessionClose})
			}
			select {
			case <-final.cancelled:
			case <-ctx.Done():
				t.Fatal("shutdown leaked generation")
			}
			select {
			case req := <-requests:
				t.Fatalf("deferred, invalid or duplicate event started extra generation: %+v", req.messages)
			default:
			}
		})
	}
}

func assertChronologicalUsers(t *testing.T, messages []chronologicalWireMessage, want []string) {
	var got []string
	for _, msg := range messages {
		if msg.Role == "user" {
			got = append(got, msg.Content)
		}
	}
	if !slices.Equal(got, want) {
		t.Fatalf("users = %q, want %q", got, want)
	}
}

func assertWireResults(t *testing.T, messages []chronologicalWireMessage, want []string) {
	var got []string
	for _, msg := range messages {
		if msg.Role == "tool" {
			got = append(got, msg.ToolCallID)
			expected := map[string]string{"A": "running-amber", "B": "waiting-violet", "C": "paused-cobalt"}[msg.ToolCallID]
			if msg.Content != fmt.Sprintf(`{"state":%q}`, expected) {
				t.Fatalf("misattributed result: %+v", msg)
			}
		}
	}
	if !slices.Equal(got, want) {
		t.Fatalf("results = %v, want %v", got, want)
	}
}

func TestGenaiConversationReasoning(t *testing.T) {
	t.Parallel()
	p := &fakeGenAIProvider{firstReplies: []genai.Reply{
		{Reasoning: "Weigh both dates. "},
		{Reasoning: "Compare them. "},
		{Text: "The first date is earlier."},
	}}
	conv := (&genaiLLMAdapter{provider: p}).newConversation("Answer briefly.", nil, false)
	step, err := conv.user(t.Context(), "Which date is earlier?")
	if err != nil {
		t.Fatal(err)
	}
	var fragments []llmFragment
	for fragment := range step.stream {
		fragments = append(fragments, fragment)
	}
	if reply, err := step.finish(); err != nil || reply.text != "The first date is earlier." {
		t.Fatalf("reply = %+v, err = %v", reply, err)
	}
	want := []llmFragment{
		{reasoning: "Weigh both dates. "},
		{reasoning: "Compare them. "},
		{text: "The first date is earlier."},
		{usage: &usageObservation{provider: "fake", model: "fake-model"}},
	}
	if !reflect.DeepEqual(fragments, want) {
		t.Fatalf("fragments = %v, want %v", fragments, want)
	}

	// A staged LFM3 model that reopens its think block repeats the answer
	// after the second end tag; none of it may be spoken or committed.
	p = &fakeGenAIProvider{firstReplies: []genai.Reply{
		{Reasoning: "Count them."},
		{Text: "Five are waiting.\n</think>\nFive are waiting."},
	}}
	conv = (&genaiLLMAdapter{provider: p, audioInput: true}).newConversation("Answer briefly.", nil, false)
	if step, err = conv.user(t.Context(), "How many are waiting?"); err != nil {
		t.Fatal(err)
	}
	for range step.stream {
	}
	if reply, err := step.finish(); err == nil {
		t.Fatalf("spoke unparsed reasoning: %+v", reply)
	}
	if n := len(as[*genaiConversation](t, conv).messages); n != 1 {
		t.Fatalf("committed %d messages, want only the user message", n)
	}
}

func TestGenaiConversationStreamStop(t *testing.T) {
	t.Parallel()
	p := &fakeGenAIProvider{firstReplies: []genai.Reply{{Text: "First."}, {Text: "Second."}}}
	conv := (&genaiLLMAdapter{provider: p}).newConversation("Answer briefly.", nil, false)
	step, err := conv.user(t.Context(), "Hello")
	if err != nil {
		t.Fatal(err)
	}
	for range step.stream {
		break
	}
	if _, err := step.finish(); err != nil {
		t.Fatal(err)
	}
}

func TestGenaiConversationFailedUsage(t *testing.T) {
	t.Parallel()
	for _, usage := range []genai.Usage{
		{InputCachedTokens: 12}, {ReasoningTokens: 7}, {ContextTokens: 55}, {ContextWindow: 1024},
	} {
		t.Run(usage.String(), func(t *testing.T) {
			t.Parallel()
			p := &fakeGenAIProvider{firstReplies: []genai.Reply{}, usage: usage, resultError: context.Canceled}
			conv := (&genaiLLMAdapter{provider: p}).newConversation("Answer briefly.", nil, false)
			step, err := conv.user(t.Context(), "Hello")
			if err != nil {
				t.Fatal(err)
			}
			var observations []usageObservation
			for fragment := range step.stream {
				if fragment.usage != nil {
					observations = append(observations, *fragment.usage)
				}
			}
			if !reflect.DeepEqual(observations, []usageObservation{{provider: "fake", model: "fake-model", counts: usage}}) {
				t.Fatalf("usage lost on cancellation: %+v", observations)
			}
			if _, err := step.finish(); !errors.Is(err, context.Canceled) {
				t.Fatalf("error = %v", err)
			}
		})
	}
}

func TestGenaiConversationConsecutiveResults(t *testing.T) {
	t.Parallel()
	p := &fakeGenAIProvider{firstReplies: []genai.Reply{
		{ToolCall: genai.ToolCall{ID: "A", Name: "task_status", Arguments: `{"task_id":3}`}},
		{ToolCall: genai.ToolCall{ID: "B", Name: "task_status", Arguments: `{"task_id":7}`}},
	}}
	conv := (&genaiLLMAdapter{provider: p}).newConversation("", nil, false)
	step, err := conv.user(t.Context(), "Check both")
	if err != nil {
		t.Fatal(err)
	}
	first, _ := finishLLMStep(t, step)
	if len(first.toolCalls) != 2 {
		t.Fatalf("calls = %+v", first.toolCalls)
	}
	for _, r := range []struct{ id, name string }{{"unknown", "task_status"}, {"A", "other"}} {
		if _, err := conv.toolResult(t.Context(), r.id, r.name, jsontext.Value(`{}`)); err == nil {
			t.Fatal("invalid result admitted")
		}
	}
	held := func(step llmStep, err error) {
		if err != nil {
			t.Fatal(err)
		}
		if reply, _ := finishLLMStep(t, step); reply.text != "" || len(reply.toolCalls) != 0 {
			t.Fatalf("pending batch generated %+v", reply)
		}
	}
	held(conv.toolResult(t.Context(), "B", "task_status", jsontext.Value(`{"state":"waiting-violet"}`)))
	held(conv.user(t.Context(), "Only the status."))
	final, err := conv.toolResult(t.Context(), "A", "task_status", jsontext.Value(`{"state":"running-amber"}`))
	if err != nil {
		t.Fatal(err)
	}
	finishLLMStep(t, final)
	if _, err := conv.toolResult(t.Context(), "B", "task_status", jsontext.Value(`{}`)); err == nil {
		t.Fatal("duplicate admitted")
	}
	calls := p.callsSnapshot()
	if len(calls) != 2 {
		t.Fatalf("provider requests = %d", len(calls))
	}
	// Results follow their calls in arrival order, then the deferred input.
	h := calls[1].messages
	if len(h) != 5 || len(h[2].ToolCallResults) != 1 || h[2].ToolCallResults[0].ID != "B" ||
		len(h[3].ToolCallResults) != 1 || h[3].ToolCallResults[0].ID != "A" || h[4].String() != "Only the status." {
		t.Fatalf("history = %+v", h)
	}
}

// TestGenaiConversationAnthropic replays a recorded Claude conversation in which
// the user speaks while a host tool runs. Anthropic rejects a history where a
// tool_use is not followed by its tool_result in the next message.
func TestGenaiConversationAnthropic(t *testing.T) {
	t.Parallel()
	opts := []genai.ProviderOption{genai.ProviderOptionTransportWrapper(httprecord.Wrap(t))}
	if os.Getenv("ANTHROPIC_API_KEY") == "" {
		opts = append(opts, genai.ProviderOptionAPIKey("<insert_api_key_here>"))
	}
	cfg := voicegateway.ModelConfig{Provider: "anthropic", Model: "claude-haiku-5-5"}
	p, err := cfg.NewProvider(t.Context(), opts...)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := p.Close(); err != nil {
			t.Error(err)
		}
	})
	tools := []voicev2.ToolDeclaration{{
		Name:        "task_create",
		Description: "Create a coding task that an agent works on in the background.",
		Parameters:  jsontext.Value(`{"type":"object","properties":{"prompt":{"type":"string"}},"required":["prompt"],"additionalProperties":false}`),
	}}
	a := &genaiLLMAdapter{provider: p, effort: genai.EffortLow}
	conv := as[*genaiConversation](t, a.newConversation("You are a terse voice assistant. Call task_create when the user asks for a new task.", tools, true))
	step, err := conv.user(t.Context(), "Create a new task to investigate Android speech recognition error code 5.")
	if err != nil {
		t.Fatal(err)
	}
	call, _ := finishLLMStep(t, step)
	if len(call.toolCalls) != 1 || call.toolCalls[0].name != "task_create" {
		t.Fatalf("reply = %+v", call)
	}
	step, err = conv.user(t.Context(), "Do it.")
	if err != nil {
		t.Fatal(err)
	}
	if held, _ := finishLLMStep(t, step); held.text != "" || len(held.toolCalls) != 0 {
		t.Fatalf("input during a pending tool generated %+v", held)
	}
	step, err = conv.toolResult(t.Context(), call.toolCalls[0].id, "task_create", jsontext.Value(`{"taskNumber":15}`))
	if err != nil {
		t.Fatal(err)
	}
	if answer, _ := finishLLMStep(t, step); answer.text == "" || len(answer.toolCalls) != 0 {
		t.Fatalf("answer = %+v", answer)
	}
	step, err = conv.user(t.Context(), "What is its task number?")
	if err != nil {
		t.Fatal(err)
	}
	if answer, _ := finishLLMStep(t, step); !strings.Contains(answer.text, "15") {
		t.Fatalf("answer = %+v", answer)
	}
	roles := make([]string, 0, len(conv.messages))
	for i := range conv.messages {
		m := &conv.messages[i]
		roles = append(roles, m.Role())
		if slices.ContainsFunc(m.Replies, func(r genai.Reply) bool { return !r.ToolCall.IsZero() }) &&
			(i+1 == len(conv.messages) || len(conv.messages[i+1].ToolCallResults) == 0) {
			t.Fatalf("message #%d: tool call not followed by its result; roles %v", i, roles)
		}
	}
}

func TestLocalStackASRShutdown(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	t.Cleanup(cancel)
	first, second := newFakeTranscription(), newFakeTranscription()
	recognitions := make(chan *fakeTranscription, 2)
	recognitions <- first
	recognitions <- second
	backend := newTestLocalStackBackend(t, newFakeLiveASR(recognitions), echoLLM{}, &recordingTTS{})
	sink := &barrierSink{messages: make(chan []byte, 20)}
	sess := as[*localStackRuntime](t, stackVariant(t, backend, gatewaySpeechConfig()).loaded).newSession(ctx, "asr-shutdown", sink, false)
	if err := sess.acceptClientMessage(ctx, mustJSON(t, voicev2.SessionSetup{Kind: voicev2.MessageKindSessionSetup})); err != nil {
		t.Fatal(err)
	}
	for _, recognition := range []*fakeTranscription{first, second} {
		mustAcceptMic(t, sess, loudPCM(200))
		mustAcceptMic(t, sess, silencePCM(vadSilenceHangoverMS+vadFrameMS))
		select {
		case <-recognition.committed:
		case <-ctx.Done():
			t.Fatal("utterance was not committed")
		}
	}
	// The second transcript waits behind the first, which never completes.
	second.final("Second.", true)
	if err := sess.close(); err != nil {
		t.Fatal(err)
	}
	for _, recognition := range []*fakeTranscription{first, second} {
		select {
		case <-recognition.closed:
		default:
			t.Fatal("recognition session leaked")
		}
	}
	if sink.assistantText() != "" || kindCount(sink.kinds(), voicev2.MessageKindTranscriptDelta) != 0 {
		t.Fatal("shutdown utterance reached the conversation")
	}
}
