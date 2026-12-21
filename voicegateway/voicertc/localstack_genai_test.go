// Tests local-stack model construction and genai conversations, including chronological events under transport barriers.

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
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	"github.com/maruel/genai"
	"github.com/maruel/genai/base"
	"github.com/maruel/genai/httprecord"
	"github.com/maruel/genai/providers"
	"github.com/maruel/genai/providers/anthropic"
	"github.com/maruel/genai/providers/openairesponses"
	"github.com/maruel/genai/providers/openrouter"
	"github.com/maruel/genaipy/providers/crispasr"
)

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
	_ = s.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev3.Error{
		Kind: voicev3.MessageKindError, Message: message, Recoverable: recoverable,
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
				if err := text.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})); err != nil {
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
				setup := voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, RecognitionModelID: asr.ID, Speech: &voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient}}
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

func TestGenaiConversation(t *testing.T) {
	t.Parallel()
	t.Run("user", func(t *testing.T) {
		t.Parallel()
		t.Run("OpenRouter sorting survives turns", func(t *testing.T) {
			t.Parallel()
			for _, sort := range []openrouter.ProviderSort{"", "latency", "price", "throughput"} {
				t.Run(string(sort), func(t *testing.T) {
					t.Parallel()
					p := &fakeGenAIProvider{firstReplies: []genai.Reply{{Text: "Hello."}}}
					conv := (&genaiLLMAdapter{provider: p, openRouterSort: sort}).newConversation("Answer briefly.", nil, false)
					for range 2 {
						step, err := conv.user(t.Context(), "Hello")
						if err != nil {
							t.Fatal(err)
						}
						finishLLMStep(t, step)
					}
					for _, call := range p.callsSnapshot() {
						var req openrouter.ChatRequest
						if err := req.Init(call.messages, "test/model", call.opts...); err != nil {
							t.Fatal(err)
						}
						data, err := json.Marshal(&req)
						if err != nil {
							t.Fatal(err)
						}
						var wire map[string]jsontext.Value
						if err := json.Unmarshal(data, &wire); err != nil {
							t.Fatal(err)
						}
						want := ""
						if sort != "" {
							want = fmt.Sprintf(`{"sort":%q}`, sort)
						}
						if got := string(wire["provider"]); got != want {
							t.Fatalf("wire provider = %s, want %s", got, want)
						}
					}
				})
			}
		})

		t.Run("user after unanswered user", func(t *testing.T) {
			t.Parallel()
			// A new utterance cancels the turn in flight, as when speech interrupts
			// a client greeting or the VAD splits a sentence at a pause.
			p := &fakeGenAIProvider{}
			conv := (&genaiLLMAdapter{provider: p}).newConversation("Answer briefly.", nil, false)
			ctx, cancel := context.WithCancel(t.Context())
			cancel()
			step, err := conv.user(ctx, "Set a timer")
			if err != nil {
				t.Fatal(err)
			}
			for range step.stream {
			}
			if _, err := step.finish(); !errors.Is(err, context.Canceled) {
				t.Fatalf("cancelled finish error = %v, want context.Canceled", err)
			}

			step, err = conv.user(t.Context(), "for five minutes.")
			if err != nil {
				t.Fatal(err)
			}
			if reply, _ := finishLLMStep(t, step); reply.text != "Done." {
				t.Errorf("reply.text = %q, want Done.", reply.text)
			}
			calls := p.callsSnapshot()
			if got := calls[len(calls)-1].messages; len(got) != 2 || got[0].String() != "Set a timer" || got[1].String() != "for five minutes." {
				t.Fatalf("history = %#v, want separate chronological utterances", got)
			}
		})

		t.Run("separates reasoning from the reply", func(t *testing.T) {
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
		})

		t.Run("finishes after the stream stops early", func(t *testing.T) {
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
		})

		t.Run("keeps usage when generation fails", func(t *testing.T) {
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
		})
	})

	t.Run("toolResult", func(t *testing.T) {
		t.Parallel()
		t.Run("continues after a tool call", func(t *testing.T) {
			t.Parallel()
			p := &fakeGenAIProvider{}
			conv := (&genaiLLMAdapter{provider: p, effort: genai.EffortOff}).newConversation("Answer briefly.", []voicev3.ToolDeclaration{{
				Name:        "tasks_list",
				Description: "List tasks",
				Parameters:  jsontext.Value(`{"type":"object"}`),
			}}, true)
			conv.addContext("Project: example")

			step, err := conv.user(t.Context(), "What is next?")
			if err != nil {
				t.Fatal(err)
			}
			reply, deltas := finishLLMStep(t, step)
			if len(deltas) != 0 {
				t.Fatalf("initial text deltas = %#v, want none before tool call", deltas)
			}
			if len(reply.toolCalls) == 0 {
				t.Fatal("toolCall = nil, want tool call")
			}
			if reply.toolCalls[0].id == "" {
				t.Fatal("toolCall.id is empty")
			}
			if reply.toolCalls[0].name != "tasks_list" {
				t.Errorf("toolCall.name = %q, want tasks_list", reply.toolCalls[0].name)
			}
			if string(reply.toolCalls[0].args) != `{"limit":1}` {
				t.Errorf("toolCall.args = %s, want limit argument", reply.toolCalls[0].args)
			}
			callID := reply.toolCalls[0].id

			step, err = conv.toolResult(t.Context(), reply.toolCalls[0].id, reply.toolCalls[0].name, jsontext.Value(`{"tasks":[]}`))
			if err != nil {
				t.Fatal(err)
			}
			reply, deltas = finishLLMStep(t, step)
			if want := []string{"Done."}; !slices.Equal(deltas, want) {
				t.Fatalf("post-tool text deltas = %#v, want %#v", deltas, want)
			}
			if reply.text != "Done." {
				t.Errorf("reply.text = %q, want Done.", reply.text)
			}

			calls := p.callsSnapshot()
			if len(calls) != 2 {
				t.Fatalf("calls = %d, want 2", len(calls))
			}
			for _, call := range calls {
				if !slices.Contains(call.opts, genai.GenOption(genai.EffortOff)) {
					t.Fatal("generation omitted configured effort")
				}
				if !slices.Contains(call.opts, genai.GenOption(genai.IncludeReasoning)) {
					t.Fatal("generation omitted requested reasoning output")
				}
			}
			if got := calls[0].messages[0].String(); got != "Current context:\nProject: example\n\nUser said:\nWhat is next?" {
				t.Errorf("first user message = %q", got)
			}
			if len(calls[1].messages) != 3 {
				t.Fatalf("second call messages = %d, want user, assistant tool call, tool result", len(calls[1].messages))
			}
			if got := calls[1].messages[1].Replies[0].ToolCall.ID; got != callID {
				t.Errorf("assistant history tool call ID = %q, want %q", got, callID)
			}
			if len(calls[1].messages[2].ToolCallResults) != 1 {
				t.Fatalf("second call last message = %#v, want tool result", calls[1].messages[2])
			}
			if calls[1].messages[2].ToolCallResults[0].Result != `{"tasks":[]}` {
				t.Errorf("tool result = %q, want JSON object", calls[1].messages[2].ToolCallResults[0].Result)
			}
			if !calls[0].hasSystemPrompt("Answer briefly.") {
				t.Fatal("missing system prompt option")
			}
			if !calls[0].hasTools() {
				t.Fatal("missing tools option")
			}
			if !calls[1].hasTools() {
				t.Fatal("post-tool generation omitted tools")
			}
		})

		t.Run("consecutive results", func(t *testing.T) {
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
		})

		// Anthropic replays a recorded Claude conversation in which
		// the user speaks while a host tool runs. Anthropic rejects a history where a
		// tool_use is not followed by its tool_result in the next message.
		t.Run("Anthropic", func(t *testing.T) {
			t.Parallel()
			opts := []genai.ProviderOption{genai.ProviderOptionModel("claude-haiku-5-5"), genai.ProviderOptionTransportWrapper(httprecord.Wrap(t))}
			if os.Getenv("ANTHROPIC_API_KEY") == "" {
				opts = append(opts, genai.ProviderOptionAPIKey("<insert_api_key_here>"))
			}
			p, err := anthropic.New(t.Context(), opts...)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				if err := p.Close(); err != nil {
					t.Error(err)
				}
			})
			tools := []voicev3.ToolDeclaration{{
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
		})
	})

	t.Run("keeps transport events chronological", func(t *testing.T) {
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
				readKind := func(want voicev3.MessageKind) []byte {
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
						var env voicev3.MessageEnvelope
						if err := json.Unmarshal(data, &env); err != nil {
							t.Fatal(err)
						}
						if env.Kind == want {
							return data
						}
						if env.Kind == voicev3.MessageKindError {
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
						send(voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: text})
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
				send(voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Context: voicev3.Context{SystemInstruction: "Follow latest intent; do not replay tools."}, Tools: []voicev3.ToolDeclaration{{Name: "task_status", Description: "Read a task state", Parameters: jsontext.Value(`{"type":"object","properties":{"task_id":{"type":"integer"}}}`)}}})
				readKind(voicev3.MessageKindSessionReady)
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
				readKind(voicev3.MessageKindToolCall)
				readKind(voicev3.MessageKindToolCall)
				// Input during host tools waits for the whole batch: providers reject
				// a user turn between a tool call and its result.
				utterance(wantUsers[2])
				if path == "voice" {
					// A live transcript is admitted asynchronously, under the event lock
					// that tool results take after its final transcript is emitted.
					for {
						var d voicev3.TranscriptDelta
						if err := json.Unmarshal(readKind(voicev3.MessageKindTranscriptDelta), &d); err != nil {
							t.Fatal(err)
						}
						if d.Speaker == voicev3.SpeakerUser && d.Text == wantUsers[2] {
							break
						}
					}
				}
				result := func(id, name, state string) {
					send(voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: id, Name: name, Result: jsontext.Value(fmt.Sprintf(`{"state":%q}`, state))})
				}
				for _, invalid := range []struct{ id, name string }{{"unknown", "task_status"}, {"A", "wrong"}} {
					result(invalid.id, invalid.name, "invalid")
					readKind(voicev3.MessageKindError)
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
				data := readKind(voicev3.MessageKindToolCall)
				var b voicev3.ToolCall
				if err := json.Unmarshal(data, &b); err != nil {
					t.Fatal(err)
				}
				if b.ID != "B" || b.Name != "task_status" || string(b.Args) != `{"task_id":3}` {
					t.Fatalf("latest call = %+v", b)
				}
				// Interruption neither cancels the host tool nor drops its late result.
				send(voicev3.TurnCancel{Kind: voicev3.MessageKindTurnCancel})
				readKind(voicev3.MessageKindInterrupted)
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
					send(voicev3.TurnCancel{Kind: voicev3.MessageKindTurnCancel})
					select {
					case <-speech.stopped:
					case <-ctx.Done():
						t.Fatal("speech waiter leaked")
					}
				} else {
					readKind(voicev3.MessageKindAssistantTextDelta)
					send(voicev3.TurnCancel{Kind: voicev3.MessageKindTurnCancel})
				}
				readKind(voicev3.MessageKindInterrupted)
				result("B", "task_status", "duplicate")
				readKind(voicev3.MessageKindError)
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
					send(voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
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
	})
}

//nolint:tparallel // Some cases replace process-wide provider factories or set environment variables, which forbids t.Parallel.
func TestLocalStackModelsForConfigWithStarter(t *testing.T) {
	t.Run("Gemini speech with local reasoning", func(t *testing.T) { //nolint:paralleltest // Replaces the process-wide Gemini factory for this transport test.
		entry := providers.All["gemini"]
		t.Cleanup(func() { providers.All["gemini"] = entry })
		configured := entry
		configured.Factory = func(ctx context.Context, opts ...genai.ProviderOption) (genai.Provider, error) {
			opts = append(opts, genai.ProviderOptionAPIKey("test-key"), genai.ProviderOptionModalities{genai.ModalityText}, genai.ProviderOptionTransportWrapper(func(http.RoundTripper) http.RoundTripper {
				return geminiSpeechTestTransport{t: t}
			}))
			return entry.Factory(ctx, opts...)
		}
		providers.All["gemini"] = configured
		cfg := voicegateway.PipelineConfig{
			ID:    "gemini-speech",
			Label: "Gemini speech with local reasoning",
			ASR:   voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "gemini", Model: "gemini-3.5-transcribe-live"},
			LLM:   voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "owner/chat"}, ContextSize: 65536},
			TTS:   voicegateway.TTSConfig{Engine: voicegateway.TTSEngineGenAI, Provider: "gemini", Model: "gemini-3.8-flash-lite-tts", Voice: "Kore"},
		}
		config := voicegateway.ResolvedConfig{Runtime: testRuntime, Pipelines: []voicegateway.PipelineConfig{cfg}}
		if err := config.Validate(); err != nil {
			t.Fatal(err)
		}
		var models []string
		runtime, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), &cfg, llamaLauncher(func(_ context.Context, model string, _ int) (managedServer, error) {
			models = append(models, model)
			return &fakeManagedLlamaServer{url: "http://localhost:8080"}, nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			if err := runtime.runtime.Close(); err != nil {
				t.Error(err)
			}
		})
		if runtime.liveASR == nil || !runtime.liveASR.inputLanguage {
			t.Fatal("Gemini recognition is not a live recognizer receiving the session language")
		}
		var pcm []byte
		for chunk, err := range runtime.tts.synthesize(t.Context(), "en", "", "Hello.") {
			if err != nil {
				t.Fatal(err)
			}
			pcm = append(pcm, chunk...)
		}
		if !bytes.Equal(pcm, []byte{1, 0, 2, 0}) || !slices.Equal(models, []string{"owner/chat"}) {
			t.Fatalf("mixed speech PCM %v, managed models %v", pcm, models)
		}
	})

	//nolint:paralleltest // Registers process-wide provider factories.
	t.Run("closes providers", func(t *testing.T) {
		const llmName, asrName = "gomode-test-llm-cleanup", "gomode-test-asr-cleanup"
		t.Cleanup(func() { delete(providers.All, llmName); delete(providers.All, asrName) })
		closeErr := errors.New("provider close failed")
		pingErr := errors.New("provider ping failed")
		initErr := errors.New("provider construction failed")
		create := func(t *testing.T, failure string) (localStackModels, []*cleanupGenAIProvider, error) {
			var created []*cleanupGenAIProvider
			for _, role := range []string{"asr", "llm"} {
				name := asrName
				if role == "llm" {
					name = llmName
				}
				providers.All[name] = providers.Config{Factory: func(context.Context, ...genai.ProviderOption) (genai.Provider, error) {
					p := &cleanupGenAIProvider{closeErr: closeErr}
					created = append(created, p)
					if failure == role+" ping" {
						p.pingErr = pingErr
					}
					if failure == role+" constructor" {
						return p, initErr
					}
					return p, nil
				}}
			}
			cfg := &voicegateway.PipelineConfig{
				ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: asrName},
				LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: llmName}},
			}
			models, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), cfg, nil)
			return models, created, err
		}
		t.Run("shutdown", func(t *testing.T) {
			models, created, err := create(t, "")
			if err != nil {
				t.Fatal(err)
			}
			if err := models.runtime.Close(); !errors.Is(err, closeErr) {
				t.Fatalf("runtime close = %v", err)
			}
			if len(created) != 2 || !created[0].closed || !created[1].closed {
				t.Fatal("runtime did not close both model providers")
			}
		})
		t.Run("error", func(t *testing.T) {
			for _, failure := range []string{"asr constructor", "asr ping", "llm constructor", "llm ping"} {
				t.Run(failure, func(t *testing.T) {
					_, created, err := create(t, failure)
					if !errors.Is(err, closeErr) {
						t.Fatalf("initialization error = %v, want cleanup error", err)
					}
					expected := initErr
					if strings.HasSuffix(failure, " ping") {
						expected = pingErr
					}
					if !errors.Is(err, expected) {
						t.Fatalf("initialization error = %v, want %v", err, expected)
					}
					want := 1
					if strings.HasPrefix(failure, "asr ") {
						want = 2
					}
					if len(created) != want {
						t.Fatalf("created providers = %d, want %d", len(created), want)
					}
					for _, p := range created {
						if !p.closed {
							t.Error("initialized provider was not closed")
						}
					}
				})
			}
			t.Run("unknown LLM prevents ASR startup", func(t *testing.T) {
				providers.All[asrName] = providers.Config{Factory: func(context.Context, ...genai.ProviderOption) (genai.Provider, error) {
					t.Fatal("ASR started without an available LLM")
					return nil, initErr
				}}
				cfg := &voicegateway.PipelineConfig{ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: asrName}, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "unknown"}}}
				if _, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), cfg, nil); err == nil || !strings.Contains(err.Error(), "unsupported provider") {
					t.Fatalf("unknown LLM = %v", err)
				}
			})
		})
	})

	t.Run("configured models", func(t *testing.T) {
		t.Parallel()
		remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/tokenize" {
				// A vocabulary without Qwen3-TTS language tokens.
				if _, err := io.WriteString(w, `{"tokens":[{"id":1,"piece":"<|"}]}`); err != nil {
					t.Error(err)
				}
				return
			}
			if r.URL.Path != "/v1/audio/speech" {
				t.Errorf("unexpected request %s", r.URL.Path)
			}
			var req struct {
				Input  string `json:"input"`
				Voice  string `json:"voice"`
				Stream bool   `json:"stream"`
			}
			if err := json.UnmarshalRead(r.Body, &req); err != nil {
				t.Error(err)
				return
			}
			if req.Input != "Hello." || req.Voice != "" || !req.Stream {
				t.Errorf("TTS request: %+v", req)
			}
			w.Header().Set("Content-Type", "audio/pcm;rate=24000;encoding=signed-int;bits=16")
			if _, err := w.Write([]byte{0, 64}); err != nil {
				t.Error(err)
			}
		}))
		t.Cleanup(remote.Close)
		var startedModels []string
		var contextSizes, slots []int
		var servers []*fakeManagedLlamaServer
		models, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), &voicegateway.PipelineConfig{ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "owner/asr", ContextSize: 8192, Slots: 4}, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "owner/chat"}, ContextSize: 65536}, TTS: voicegateway.TTSConfig{Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "owner/tts", ContextSize: 32768}}, func(_ context.Context, spec serverSpec) (managedServer, error) {
			if spec.engine != engineLlamaCPP {
				return nil, fmt.Errorf("unexpected managed server %+v", spec)
			}
			startedModels = append(startedModels, spec.model)
			contextSizes = append(contextSizes, spec.contextSize)
			slots = append(slots, spec.slots)
			srv := &fakeManagedLlamaServer{url: remote.URL}
			servers = append(servers, srv)
			return srv, nil
		})
		if err != nil {
			t.Fatal(err)
		}
		if models.liveASR == nil {
			t.Fatal("asr is not a live recognizer")
		}
		if _, ok := models.llm.(*genaiLLMAdapter); !ok {
			t.Fatalf("llm = %T, want genaiLLMAdapter", models.llm)
		}
		wantModels := []string{"owner/chat", "owner/asr", "owner/tts"}
		if !slices.Equal(startedModels, wantModels) {
			t.Errorf("started models = %v, want %v", startedModels, wantModels)
		}
		// The chat history grows with the conversation; speech requests carry one utterance.
		if want := []int{65536, 8192, 32768}; !slices.Equal(contextSizes, want) {
			t.Errorf("context sizes = %v, want %v", contextSizes, want)
		}
		// Omitted slots start the default; recognition sets its own.
		if want := []int{voicegateway.DefaultSlots, 4, voicegateway.DefaultSlots}; !slices.Equal(slots, want) {
			t.Errorf("slots = %v, want %v", slots, want)
		}
		if models.runtime == nil {
			t.Fatal("runtime = nil, want managed server closer")
		}
		var pcm []byte
		for chunk, err := range models.tts.synthesize(t.Context(), "en", "", "Hello.") {
			if err != nil {
				t.Fatal(err)
			}
			pcm = append(pcm, chunk...)
		}
		if !slices.Equal(pcm, []byte{0, 64}) {
			t.Fatalf("TTS PCM = %v", pcm)
		}
		if err := models.runtime.Close(); err != nil {
			t.Fatal(err)
		}
		for i, srv := range servers {
			if !srv.closed {
				t.Errorf("managed server %d (%s) was not closed", i, startedModels[i])
			}
		}
	})

	t.Run("TTS startup failure closes earlier models", func(t *testing.T) {
		t.Parallel()
		sentinel := errors.New("TTS process failed")
		var servers []*fakeManagedLlamaServer
		cfg := voicegateway.PipelineConfig{
			ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "owner/asr", ContextSize: 32768},
			LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "owner/chat"}, ContextSize: 65536},
			TTS: voicegateway.TTSConfig{Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "owner/tts", ContextSize: 32768},
		}
		_, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), &cfg, llamaLauncher(func(_ context.Context, model string, _ int) (managedServer, error) {
			if model == "owner/tts" {
				return nil, sentinel
			}
			s := &fakeManagedLlamaServer{url: "http://127.0.0.1:12345"}
			servers = append(servers, s)
			return s, nil
		}))
		if !errors.Is(err, sentinel) {
			t.Fatalf("initialization error = %v", err)
		}
		if len(servers) != 2 || !servers[0].closed || !servers[1].closed {
			t.Fatal("ASR/LLM processes leaked after TTS failure")
		}
	})

	t.Run("Codex", func(t *testing.T) {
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
	})

	t.Run("OpenAI compatible", func(t *testing.T) {
		const envName = "GOMODE_TEST_LLM_KEY"
		// Setenv requires this test and its ancestors to run serially.
		t.Setenv(envName, "test-llm-key")
		for _, redirect := range []bool{false, true} {
			t.Run(fmt.Sprintf("redirect=%t", redirect), func(t *testing.T) { //nolint:paralleltest // The parent test sets an environment variable.
				destination := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
					t.Error("authenticated request followed redirect to another endpoint")
				}))
				t.Cleanup(destination.Close)
				srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					if r.URL.Path != "/v1/chat/completions" || r.Method != http.MethodPost {
						t.Errorf("request = %s %s", r.Method, r.URL.Path)
					}
					if r.Header.Get("Authorization") != "Bearer test-llm-key" {
						t.Error("missing bearer authentication")
					}
					var body struct {
						Model  string `json:"model"`
						Stream bool   `json:"stream"`
						Tools  []struct {
							Type     string `json:"type"`
							Function struct {
								Name string `json:"name"`
							} `json:"function"`
						} `json:"tools"`
						Messages []struct {
							Role       string `json:"role"`
							Content    string `json:"content"`
							ToolCallID string `json:"tool_call_id"`
							ToolCalls  []struct {
								ID string `json:"id"`
							} `json:"tool_calls"`
						} `json:"messages"`
					}
					if err := json.UnmarshalRead(r.Body, &body); err != nil {
						t.Error(err)
					}
					if body.Model != "qwen3-8-27b" || !body.Stream {
						t.Errorf("request body = %+v", body)
					}
					if len(body.Tools) != 1 || body.Tools[0].Type != "function" || body.Tools[0].Function.Name != "tasks_list" {
						t.Errorf("tool declarations = %+v, want tasks_list function", body.Tools)
					}
					if redirect {
						http.Redirect(w, r, destination.URL+"/other", http.StatusTemporaryRedirect)
						return
					}
					w.Header().Set("Content-Type", "text/event-stream")
					if len(body.Messages) == 2 {
						_, _ = io.WriteString(w, "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call-1\",\"type\":\"function\",\"function\":{\"name\":\"tasks_list\",\"arguments\":\"{\\\"limit\\\":\"}}]},\"finish_reason\":null}]}\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"1}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n")
						return
					}
					if len(body.Messages) != 4 {
						t.Errorf("message count = %d, want system, user, assistant, tool", len(body.Messages))
					} else {
						call, result := body.Messages[2], body.Messages[3]
						if call.Role != "assistant" || len(call.ToolCalls) != 1 || call.ToolCalls[0].ID != "call-1" {
							t.Errorf("assistant tool call = %+v", call)
						}
						if result.Role != "tool" || result.ToolCallID != "call-1" || result.Content != `{"tasks":["Task one"]}` {
							t.Errorf("tool result = %+v", result)
						}
					}
					_, _ = io.WriteString(w, "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Task one.\"},\"finish_reason\":null}]}\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
				}))
				t.Cleanup(srv.Close)
				cfg := &voicegateway.PipelineConfig{
					ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "openaicompatible", Server: voicegateway.ModelServer(srv.URL + "/asr"), Model: "asr"},
					LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "openaicompatible", Server: voicegateway.ModelServer(srv.URL + "/v1/chat/completions"), Model: "qwen3-8-27b", APIKeyName: envName}},
				}
				models, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), cfg, llamaLauncher(func(context.Context, string, int) (managedServer, error) {
					t.Fatal("remote LLM must not start a managed model")
					return nil, errors.New("unexpected managed model startup")
				}))
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() {
					if err := models.runtime.Close(); err != nil {
						t.Error(err)
					}
				})
				conv := models.llm.newConversation("Answer briefly.", []voicev3.ToolDeclaration{{Name: "tasks_list", Description: "List tasks"}}, false)
				step, err := conv.user(t.Context(), "List tasks")
				if err != nil {
					t.Fatal(err)
				}
				text := collectLLMText(step)
				reply, err := step.finish()
				if redirect {
					if err == nil || !strings.Contains(err.Error(), "different endpoint") {
						t.Fatalf("redirect error = %v", err)
					}
					return
				}
				if err != nil {
					t.Fatal(err)
				}
				if len(text) != 0 || len(reply.toolCalls) == 0 || reply.toolCalls[0].id != "call-1" || reply.toolCalls[0].name != "tasks_list" || string(reply.toolCalls[0].args) != `{"limit":1}` {
					t.Fatalf("text = %v, tool reply = %+v", text, reply.toolCalls)
				}
				step, err = conv.toolResult(t.Context(), reply.toolCalls[0].id, reply.toolCalls[0].name, jsontext.Value(`{"tasks":["Task one"]}`))
				if err != nil {
					t.Fatal(err)
				}
				text = collectLLMText(step)
				reply, err = step.finish()
				if err != nil {
					t.Fatal(err)
				}
				if strings.Join(text, "") != "Task one." || reply.text != "Task one." || len(reply.toolCalls) != 0 {
					t.Fatalf("text = %v, reply = %+v", text, reply)
				}
			})
		}
		t.Run("missing key fails before starting models", func(t *testing.T) {
			t.Setenv(envName, "")
			cfg := &voicegateway.PipelineConfig{LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "openaicompatible", Server: "https://example.com/v1/chat/completions", APIKeyName: envName}}}
			_, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), cfg, llamaLauncher(func(context.Context, string, int) (managedServer, error) {
				t.Fatal("missing key must fail before starting a managed model")
				return nil, errors.New("unexpected managed model startup")
			}))
			if err == nil || !strings.Contains(err.Error(), envName) {
				t.Fatalf("missing key error = %v", err)
			}
		})
	})

	t.Run("text only starts only the LLM", func(t *testing.T) {
		t.Parallel()
		cfg := &voicegateway.PipelineConfig{TextOnly: true, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "owner/chat"}, ContextSize: 65536}}
		var started []string
		server := &fakeManagedLlamaServer{url: "http://127.0.0.1:12345"}
		models, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), cfg, llamaLauncher(func(_ context.Context, model string, _ int) (managedServer, error) {
			started = append(started, model)
			return server, nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		if len(started) != 1 || started[0] != "owner/chat" {
			t.Fatalf("started models = %v, want only the LLM", started)
		}
		if models.liveASR != nil {
			t.Fatal("text-only model setup initialized ASR")
		}
		if err := models.runtime.Close(); err != nil {
			t.Fatal(err)
		}
		if !server.closed {
			t.Fatal("LLM server was not closed")
		}
	})
}

func TestManagedLlamaReleaseCache(t *testing.T) {
	t.Parallel()
	t.Run("executable", func(t *testing.T) {
		t.Parallel()
		t.Run("queued initialization stops on cancellation", func(t *testing.T) {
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
		})
	})
}
