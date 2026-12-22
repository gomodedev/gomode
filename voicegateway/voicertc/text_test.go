// WebSocket text session behavior tests.

package voicertc

import (
	"bytes"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
	"github.com/maruel/apisdkgen/apidto"
	"github.com/maruel/genai"
)

var update = flag.Bool("update", false, "rewrite internal/voicetest/testdata/text_session.jsonl")

// lifecycleRecorder records ordered lifecycle events from test doubles.
type lifecycleRecorder struct {
	mu     sync.Mutex
	events []string
}

func (r *lifecycleRecorder) add(event string) {
	r.mu.Lock()
	r.events = append(r.events, event)
	r.mu.Unlock()
}

func (r *lifecycleRecorder) snapshot() []string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return slices.Clone(r.events)
}

type recordingBackendRuntime struct {
	rec *lifecycleRecorder
}

func (r recordingBackendRuntime) Close() error {
	r.rec.add("backend-close")
	return nil
}

// blockingTurnConversation blocks its turn until the turn context is cancelled.
type blockingTurnConversation struct {
	rec      *lifecycleRecorder
	entered  chan struct{}
	canceled chan struct{}
	release  chan struct{}
}

func (c *blockingTurnConversation) user(ctx context.Context, _ string) (llmStep, error) {
	close(c.entered)
	<-ctx.Done()
	close(c.canceled)
	<-c.release
	c.rec.add("turn-returned")
	return llmStep{}, ctx.Err()
}

func (c *blockingTurnConversation) toolResult(context.Context, string, string, jsontext.Value) (llmStep, error) {
	return llmStep{}, nil
}

func (c *blockingTurnConversation) addContext(string) {}

func (c *blockingTurnConversation) respond(ctx context.Context) (llmStep, error) {
	return c.user(ctx, "")
}

// blockingFirstConversation blocks its first turn until that turn's context is
// cancelled, then answers later turns with text.
type blockingFirstConversation struct {
	mu            sync.Mutex
	calls         int
	finished      atomic.Int32
	started       chan struct{}
	finishedFirst chan struct{}
	startOnce     sync.Once
	finishOnce    sync.Once
}

func (c *blockingFirstConversation) user(ctx context.Context, _ string) (llmStep, error) {
	c.mu.Lock()
	c.calls++
	call := c.calls
	c.mu.Unlock()
	if call == 1 {
		c.startOnce.Do(func() { close(c.started) })
		return llmStep{
			stream: func(func(llmFragment) bool) {
				<-ctx.Done()
			},
			finish: func() (llmReply, error) {
				c.finished.Add(1)
				c.finishOnce.Do(func() { close(c.finishedFirst) })
				return llmReply{text: "cancelled"}, nil
			},
		}, nil
	}
	return newLLMStep([]string{"second"}, llmReply{text: "second"}, nil), nil
}

func (c *blockingFirstConversation) toolResult(context.Context, string, string, jsontext.Value) (llmStep, error) {
	return llmStep{}, nil
}

func (c *blockingFirstConversation) addContext(string) {}

func (c *blockingFirstConversation) respond(ctx context.Context) (llmStep, error) {
	return c.user(ctx, "")
}

// newTestTextBridge closes the bridge at cleanup, which waits for its text
// sessions: httptest does not wait for hijacked WebSocket handlers. Tests that
// call CloseAll themselves use buildTestTextBridge.
func newTestTextBridge(t *testing.T, llm llmAdapter) *Bridge {
	b := buildTestTextBridge(t, llm)
	t.Cleanup(func() { b.CloseAll(t.Context()) })
	return b
}

func buildTestTextBridge(t *testing.T, llm llmAdapter) *Bridge {
	textCtx, textCancel := context.WithCancel(t.Context())
	t.Cleanup(textCancel)
	backend := newTestLocalStackBackend(t, nil, llm, nil)
	choices, choiceErr := defaultBackendChoices(t.Context(), backend)
	if choiceErr != nil {
		t.Fatal(choiceErr)
	}
	return &Bridge{
		log:            testlog.New(t),
		backends:       map[string]backendConnector{"default": backend},
		choices:        choices,
		activityLogDir: t.TempDir(),
		textCtx:        textCtx,
		textCancel:     textCancel,
		sessions:       make(map[string]*session),
	}
}

type textlessBackend struct{}

func (textlessBackend) Close() error { return nil }

func (textlessBackend) connect(context.Context, string, backendSink) (backendSession, error) {
	return nil, errors.New("backend does not connect")
}

type protocolLLMSpy struct{ reasoning chan bool }

func (s protocolLLMSpy) newConversation(_ string, _ []voicev3.ToolDeclaration, includeReasoning bool) llmConversation {
	s.reasoning <- includeReasoning
	return protocolConversation{}
}

type protocolConversation struct{ reasoningConversation }

func (protocolConversation) user(context.Context, string) (llmStep, error) {
	return llmStep{stream: slices.Values([]llmFragment{
		{reasoning: "Thinking"}, {text: "Ready"},
		{usage: &usageObservation{provider: "fixture", model: "synthetic", counts: genai.Usage{InputTokens: 5, OutputTokens: 2}}},
	}), finish: func() (llmReply, error) { return llmReply{text: "Ready"}, nil }}, nil
}

func TestServeTextChoice(t *testing.T) {
	t.Parallel()
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		t.Run("queues messages that answer session.ready", func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, func(t *testing.T) {
				conv := &fakeConversation{userStep: fakeLLMStep{deltas: []string{"Ready."}, reply: llmReply{text: "Ready."}}}
				bridge := newTestTextBridge(t, fixedConversationLLM{conv: conv})
				client, server := net.Pipe()
				gate := &readyGateConn{Conn: server, release: make(chan struct{}), closed: make(chan struct{})}
				conn := dialTextSessionInMemory(t, bridge, client, gate)
				ctx := t.Context()
				writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
				expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
				writeMessage(t, ctx, conn, voicev3.ContextUpdate{Kind: voicev3.MessageKindContextUpdate, Context: voicev3.Context{Text: "Server switched"}})
				writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "hi"})
				// The reader has consumed both answers while the setup message
				// still holds the session loop in its session.ready write.
				synctest.Wait()
				close(gate.release)
				if got := expectAssistantTextSkippingStatus(t, ctx, conn); got != "Ready." {
					t.Fatalf("assistant text = %q, want %q", got, "Ready.")
				}
				if got, n := conv.contextsSnapshot(), conv.userCalls(); !slices.Equal(got, []string{"Server switched"}) || n != 1 {
					t.Fatalf("contexts = %q, user turns = %d; want the update and one turn", got, n)
				}
			})
		})
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		for name, message := range map[string]string{
			"rejects duplicate member names": `{"kind":"session.setup","kind":"user.message"}`,
			"rejects invalid UTF-8":          "{\"kind\":\"session.setup\",\"context\":{\"text\":\"\xff\"}}",
		} {
			t.Run(name, func(t *testing.T) {
				t.Parallel()
				b := buildTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
				conn := dialTextSession(t, b)
				ctx := t.Context()
				if err := conn.Write(ctx, websocket.MessageText, []byte(message)); err != nil {
					t.Fatal(err)
				}
				kind, data := readMessage(t, ctx, conn)
				var e voicev3.Error
				if err := json.Unmarshal(data, &e); err != nil {
					t.Fatal(err)
				}
				if kind != voicev3.MessageKindError || !strings.HasPrefix(e.Message, "session: decode client message: ") {
					t.Fatalf("reply = %s, want a session error", data)
				}
				b.CloseAll(ctx)
				paths, err := filepath.Glob(filepath.Join(b.activityLogDir, "*.jsonl.zst"))
				if err != nil || len(paths) != 1 {
					t.Fatalf("activity archives = %v, %v", paths, err)
				}
				if logged := readActivityArchive(t, paths[0]); bytes.Contains(logged, []byte(`"src":"client"`)) {
					t.Fatalf("rejected message recorded: %s", logged)
				}
			})
		}
		t.Run("client leaving during cold startup cancels the session", func(t *testing.T) {
			t.Parallel()
			for _, action := range []string{"disconnect", "overflow", "overflow-disconnect", "session.close"} {
				t.Run(action, func(t *testing.T) {
					t.Parallel()
					ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
					t.Cleanup(cancel)
					started := make(chan struct{}, 1)
					model := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
						started <- struct{}{}
						<-r.Context().Done()
					}))
					t.Cleanup(model.Close)
					p := newLocalStackPool(testlog.New(t), testRuntime)
					b := p.backend(&voicegateway.PipelineConfig{TextOnly: true, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServer(model.URL), Model: "chat"}}})
					t.Cleanup(func() { _ = b.Close() })
					done := make(chan error, 1)
					logDir := t.TempDir()
					server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
						done <- serveTextSession(r.Context(), testlog.New(t), w, r, "cancel-loading", logDir, b)
					}))
					t.Cleanup(server.Close)
					conn, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(server.URL, "http"), nil)
					if resp != nil && resp.Body != nil {
						_ = resp.Body.Close()
					}
					if err != nil {
						t.Fatal(err)
					}
					t.Cleanup(func() { _ = conn.CloseNow() })
					writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
					expectKind(t, ctx, conn, voicev3.MessageKindSessionStatus)
					select {
					case <-started:
					case <-ctx.Done():
						t.Fatal("provider did not start")
					}
					if action != "disconnect" {
						writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
						if action == "session.close" {
							writeMessage(t, ctx, conn, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
						} else {
							writeMessage(t, ctx, conn, voicev3.ContextUpdate{Kind: voicev3.MessageKindContextUpdate})
						}
					}
					if action == "disconnect" || action == "overflow-disconnect" {
						if err := conn.CloseNow(); err != nil {
							t.Fatal(err)
						}
					}
					select {
					case err := <-done:
						if !errors.Is(err, context.Canceled) {
							t.Fatalf("startup = %v", err)
						}
					case <-ctx.Done():
						t.Fatal("disconnected text session kept waiting on startup")
					}
				})
			}
		})
	})

	t.Run("logs abnormal closes", func(t *testing.T) {
		t.Parallel()
		for _, tc := range []struct {
			name    string
			status  websocket.StatusCode
			abrupt  bool
			wantLog bool
		}{
			{name: "normal closure", status: websocket.StatusNormalClosure},
			{name: "going away", status: websocket.StatusGoingAway},
			{name: "policy violation", status: websocket.StatusPolicyViolation, wantLog: true},
			{name: "abrupt disconnect", abrupt: true, wantLog: true},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				var logs bytes.Buffer
				bridge := newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
				bridge.log = slog.New(slog.NewTextHandler(&logs, nil))
				done := make(chan error, 1)
				server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					done <- bridge.ServeTextChoice(r.Context(), w, r, "")
				}))
				t.Cleanup(server.Close)
				ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
				t.Cleanup(cancel)
				conn, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(server.URL, "http"), nil)
				if resp != nil && resp.Body != nil {
					_ = resp.Body.Close()
				}
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = conn.CloseNow() })
				// Wait until the server owns the socket: an immediate disconnect
				// can cancel the HTTP request context before Hijack completes.
				writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
				expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
				if tc.abrupt {
					err = conn.CloseNow()
				} else {
					err = conn.Close(tc.status, "")
				}
				if err != nil {
					t.Fatal(err)
				}
				select {
				case err := <-done:
					if err != nil {
						t.Fatal(err)
					}
				case <-ctx.Done():
					t.Fatal("text session did not end")
				}
				if got := strings.Contains(logs.String(), "voicertc: text session closed"); got != tc.wantLog {
					t.Fatalf("disconnect log = %t, want %t; logs: %s", got, tc.wantLog, logs.String())
				}
			})
		}
	})

	// trace records a production text session, through its activity log, for the
	// client tests and fixtures that replay internal/voicetest/testdata/text_session.jsonl. Those
	// clients speak v3, so the session does.
	t.Run("trace", func(t *testing.T) {
		t.Parallel()
		conv := &fakeConversation{userStep: fakeLLMStep{deltas: []string{"Ready."}, reply: llmReply{text: "Ready."}}}
		bridge := newTestTextBridge(t, fixedConversationLLM{conv: conv})
		conn := dialTextSession(t, bridge)
		ctx := t.Context()
		var wire []activitydata.Record
		for _, msg := range []any{
			voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup},
			voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Hello"},
			voicev3.ContextUpdate{Kind: voicev3.MessageKindContextUpdate, Context: voicev3.Context{Text: "Build is waiting"}, Generate: true},
		} {
			writeMessage(t, ctx, conn, msg)
			data, err := json.Marshal(msg)
			if err != nil {
				t.Fatal(err)
			}
			wire = append(wire, activitydata.Record{Source: activitydata.SourceClient, Message: data})
			// Each client message ends at readiness or at the turn it starts.
			for done := false; !done; {
				kind, data := readMessage(t, ctx, conn)
				switch kind {
				case voicev3.MessageKindSessionReady:
					done = true
				case voicev3.MessageKindTurnStatus:
					var status voicev3.TurnStatus
					if err := json.Unmarshal(data, &status); err != nil {
						t.Fatal(err)
					}
					done = status.State == voicev3.TurnStateIdle
				default:
				}
				wire = append(wire, activitydata.Record{Source: activitydata.SourceGateway, Message: data})
			}
		}
		// The gateway writes each record before acting on a client message or delivering its own.
		paths, err := filepath.Glob(filepath.Join(bridge.activityLogDir, "*.jsonl"))
		if err != nil || len(paths) != 1 {
			t.Fatalf("activity logs = %v, %v", paths, err)
		}
		data, err := os.ReadFile(paths[0])
		if err != nil {
			t.Fatal(err)
		}
		var b bytes.Buffer
		responseIDs := map[string]string{}
		for i, line := range bytes.Split(bytes.TrimSuffix(data, []byte{'\n'}), []byte{'\n'}) {
			var record activitydata.Record
			if err := json.Unmarshal(line, &record); err != nil {
				t.Fatal(err)
			}
			if i >= len(wire) || record.Source != wire[i].Source || !bytes.Equal(record.Message, wire[i].Message) {
				t.Fatalf("activity record %d = %s %s, want the wire message %+v", i, record.Source, record.Message, wire[min(i, len(wire)-1)])
			}
			// Timestamps and response IDs vary between runs; keep only their order and identity.
			record.Timestamp = apidto.UnixMilli(int64(i + 1))
			if record.Kind == string(voicev3.MessageKindAssistantTextDelta) {
				var delta voicev3.AssistantTextDelta
				if err := json.Unmarshal(record.Message, &delta); err != nil {
					t.Fatal(err)
				}
				id, ok := responseIDs[delta.ResponseID]
				if !ok {
					id = fmt.Sprintf("response-%d", len(responseIDs)+1)
					responseIDs[delta.ResponseID] = id
				}
				delta.ResponseID = id
				if record.Message, err = json.Marshal(delta); err != nil {
					t.Fatal(err)
				}
			}
			line, err := json.Marshal(record)
			if err != nil {
				t.Fatal(err)
			}
			b.Write(line)
			b.WriteByte('\n')
		}
		if n := bytes.Count(data, []byte{'\n'}); n != len(wire) {
			t.Fatalf("activity log has %d records, want the %d wire messages", n, len(wire))
		}
		const path = "../../internal/voicetest/testdata/text_session.jsonl"
		if *update {
			if err := os.WriteFile(path, b.Bytes(), 0o600); err != nil {
				t.Fatal(err)
			}
			return
		}
		want, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		if got := b.String(); got != string(want) {
			t.Fatalf("text session differs from %s; rerun with -update and review the diff\nwant:\n%s\ngot:\n%s", path, want, got)
		}
	})

	t.Run("reasoning and usage", func(t *testing.T) {
		t.Parallel()
		for _, transport := range []string{"browser", "native"} {
			t.Run(transport, func(t *testing.T) {
				t.Parallel()
				ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
				t.Cleanup(cancel)
				llm := protocolLLMSpy{reasoning: make(chan bool, 1)}
				bridge := newTestTextBridge(t, llm)
				h := voicegateway.NewEmbeddedHandler(testlog.New(t), bridge, voicegateway.SingleUser{})
				server := httptest.NewServer(h)
				t.Cleanup(server.Close)
				// Browsers redeem a ticket; native clients name the session in the query.
				prefix := server.URL + "/api/voicegateway/v3/voice/session"
				address := "ws" + strings.TrimPrefix(prefix, "http") + "?transport=text"
				options := &websocket.DialOptions{Subprotocols: []string{"gomode.session.v3"}}
				if transport == "browser" {
					request, err := http.NewRequestWithContext(ctx, http.MethodPost, prefix+"/ticket", strings.NewReader(`{"transport":"text"}`))
					if err != nil {
						t.Fatal(err)
					}
					response, err := server.Client().Do(request)
					if err != nil {
						t.Fatal(err)
					}
					var ticket voicev3.VoiceSessionTicketResp
					err = json.UnmarshalRead(response.Body, &ticket)
					_ = response.Body.Close()
					if err != nil {
						t.Fatal(err)
					}
					address = "ws" + strings.TrimPrefix(prefix, "http") + "/browser"
					options = &websocket.DialOptions{Subprotocols: []string{"gomode.session.future", "gomode.session.v3", "gomode.ticket." + ticket.Ticket}}
				}
				conn, response, err := websocket.Dial(ctx, address, options)
				if response != nil && response.Body != nil {
					_ = response.Body.Close()
				}
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = conn.CloseNow() })
				if conn.Subprotocol() != "gomode.session.v3" {
					t.Fatalf("negotiated %q", conn.Subprotocol())
				}
				writeMessage(t, ctx, conn, map[string]any{"kind": "session.setup", "voice": map[string]any{"name": "", "language": "en-US"}, "includeReasoning": true, "conversationID": "conversation-1"})
				expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
				// The setup is recorded before the backend starts, so it is on disk once ready arrives.
				setup := recordedSetup(t, bridge.activityLogDir)
				var message voicev3.SessionSetup
				if err := json.Unmarshal(setup.Message, &message); err != nil {
					t.Fatal(err)
				}
				if setup.Protocol != "v3" || !message.IncludeReasoning || message.ConversationID != "conversation-1" {
					t.Fatalf("recorded setup = %s %s, want v3 with reasoning enabled and its conversation", setup.Protocol, setup.Message)
				}
				select {
				case got := <-llm.reasoning:
					if !got {
						t.Fatalf("reasoning preference = %v", got)
					}
				case <-ctx.Done():
					t.Fatal(ctx.Err())
				}
				writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Hello"})
				var kinds []voicev3.MessageKind
				for {
					_, data, err := conn.Read(ctx)
					if err != nil {
						t.Fatal(err)
					}
					var env voicev3.MessageEnvelope
					if err := json.Unmarshal(data, &env); err != nil {
						t.Fatal(err)
					}
					kinds = append(kinds, env.Kind)
					if env.Kind == voicev3.MessageKindTurnStatus {
						var status voicev3.TurnStatus
						if err := json.Unmarshal(data, &status); err != nil {
							t.Fatal(err)
						}
						if status.State == voicev3.TurnStateIdle {
							break
						}
					}
				}
				if !slices.Contains(kinds, voicev3.MessageKindAssistantTextDelta) {
					t.Fatalf("no answer in %v", kinds)
				}
				for _, kind := range []voicev3.MessageKind{voicev3.MessageKindReasoningDelta, voicev3.MessageKindSessionUsage} {
					if !slices.Contains(kinds, kind) {
						t.Fatalf("missing %s in %v", kind, kinds)
					}
				}
				_ = conn.Close(websocket.StatusNormalClosure, "")
			})
		}
	})
}

// readyGateConn holds the gateway's session.ready write after the client has
// received it, until the test releases it or the session closes the conn.
type readyGateConn struct {
	net.Conn

	release chan struct{}
	closed  chan struct{}
}

func (c *readyGateConn) Write(b []byte) (int, error) {
	n, err := c.Conn.Write(b)
	if err == nil && bytes.Contains(b, []byte(`"session.ready"`)) {
		select {
		case <-c.release:
		case <-c.closed:
		}
	}
	return n, err
}

func (c *readyGateConn) Close() error {
	close(c.closed)
	return c.Conn.Close()
}

// recordedSetup returns the only session.setup record in dir's single activity log.
func recordedSetup(t *testing.T, dir string) activitydata.Record {
	paths, err := filepath.Glob(filepath.Join(dir, "*.jsonl"))
	if err != nil || len(paths) != 1 {
		t.Fatalf("activity logs = %v, %v", paths, err)
	}
	data, err := os.ReadFile(paths[0])
	if err != nil {
		t.Fatal(err)
	}
	for line := range bytes.SplitSeq(data, []byte{'\n'}) {
		var record activitydata.Record
		if len(line) != 0 && json.Unmarshal(line, &record) == nil && record.Kind == string(voicev3.MessageKindSessionSetup) {
			return record
		}
	}
	t.Fatalf("no session.setup in %s", data)
	return activitydata.Record{}
}

// dialTextSession opens a v3 text session, as the gateway handler's v3 route does.
func dialTextSession(t *testing.T, bridge *Bridge) *websocket.Conn {
	httpServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ctx := voiceapi.WithProtocolVersion(r.Context(), voiceapi.ProtocolV3)
		if err := bridge.ServeTextChoice(ctx, w, r.WithContext(ctx), ""); err != nil {
			t.Errorf("ServeTextChoice() error = %v", err)
		}
	}))
	t.Cleanup(httpServer.Close)
	return dialTextTestWebSocket(t, "ws"+strings.TrimPrefix(httpServer.URL, "http"), &websocket.DialOptions{Subprotocols: []string{voiceapi.ProtocolV3.TextSubprotocol()}})
}

// dialTextSessionInMemory serves one text session on server and dials it over
// client.
func dialTextSessionInMemory(t *testing.T, bridge *Bridge, client, server net.Conn) *websocket.Conn {
	serve := func(ctx context.Context, w http.ResponseWriter, r *http.Request) error {
		return bridge.ServeTextChoice(ctx, w, r, "")
	}
	return dialInMemory(t, serve, client, server, nil)
}

// dialInMemory serves one WebSocket with serve on server and dials it over
// client with opts. A net.Pipe keeps the HTTP upgrade and WebSocket I/O inside
// the virtual clock.
func dialInMemory(t *testing.T, serve func(context.Context, http.ResponseWriter, *http.Request) error, client, server net.Conn, opts *websocket.DialOptions) *websocket.Conn {
	ln := &textTestListener{incoming: make(chan net.Conn, 1), closed: make(chan struct{})}
	ln.incoming <- server
	srv := &http.Server{
		ReadHeaderTimeout: 5 * time.Second,
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if err := serve(r.Context(), w, r); err != nil {
				t.Errorf("serve error = %v", err)
			}
		}),
	}
	var wg sync.WaitGroup
	wg.Go(func() {
		if err := srv.Serve(ln); !errors.Is(err, http.ErrServerClosed) {
			t.Errorf("Serve() error = %v", err)
		}
	})
	t.Cleanup(func() {
		_ = client.Close()
		_ = srv.Close()
		wg.Wait()
	})
	var dialed atomic.Bool
	transport := &http.Transport{DialContext: func(context.Context, string, string) (net.Conn, error) {
		if dialed.Swap(true) {
			return nil, errors.New("unexpected second text test connection")
		}
		return client, nil
	}}
	if opts == nil {
		opts = &websocket.DialOptions{}
	}
	opts.HTTPClient = &http.Client{Transport: transport}
	return dialTextTestWebSocket(t, "ws://text.test", opts)
}

type textTestListener struct {
	incoming chan net.Conn
	closed   chan struct{}
}

func (l *textTestListener) Accept() (net.Conn, error) {
	select {
	case c := <-l.incoming:
		return c, nil
	case <-l.closed:
		return nil, net.ErrClosed
	}
}

func (l *textTestListener) Close() error {
	close(l.closed)
	return nil
}

func (l *textTestListener) Addr() net.Addr { return &net.TCPAddr{} }

func dialTextTestWebSocket(t *testing.T, url string, opts *websocket.DialOptions) *websocket.Conn {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	conn, resp, err := websocket.Dial(ctx, url, opts)
	if resp != nil && resp.Body != nil {
		_ = resp.Body.Close()
	}
	if err != nil {
		t.Fatalf("dial text session: %v", err)
	}
	t.Cleanup(func() { _ = conn.CloseNow() })
	return conn
}

func writeMessage(t *testing.T, ctx context.Context, conn *websocket.Conn, msg any) {
	data, err := json.Marshal(msg)
	if err != nil {
		t.Fatalf("marshal message: %v", err)
	}
	if err := conn.Write(ctx, websocket.MessageText, data); err != nil {
		t.Fatalf("write message: %v", err)
	}
}

func readMessage(t *testing.T, ctx context.Context, conn *websocket.Conn) (kind voicev3.MessageKind, data []byte) {
	_, data, err := conn.Read(ctx)
	if err != nil {
		t.Fatalf("read message: %v", err)
	}
	var env voicev3.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		t.Fatalf("decode message envelope: %v", err)
	}
	return env.Kind, data
}

func expectKind(t *testing.T, ctx context.Context, conn *websocket.Conn, want voicev3.MessageKind) []byte {
	kind, data := readMessage(t, ctx, conn)
	for kind == voicev3.MessageKindSessionStatus && want == voicev3.MessageKindSessionReady {
		var status voicev3.SessionStatus
		if err := json.Unmarshal(data, &status); err != nil || status.Message == "" {
			t.Fatalf("invalid startup status: %s (%v)", data, err)
		}
		kind, data = readMessage(t, ctx, conn)
	}
	if kind != want {
		t.Fatalf("message kind = %q, want %q (%s)", kind, want, data)
	}
	return data
}

func expectTurnStatus(t *testing.T, ctx context.Context, conn *websocket.Conn, want voicev3.TurnState) {
	data := expectKind(t, ctx, conn, voicev3.MessageKindTurnStatus)
	var msg voicev3.TurnStatus
	if err := json.Unmarshal(data, &msg); err != nil {
		t.Fatal(err)
	}
	if msg.State != want {
		t.Fatalf("turn state = %q, want %q", msg.State, want)
	}
}

func expectAssistantText(t *testing.T, ctx context.Context, conn *websocket.Conn, want string) {
	data := expectKind(t, ctx, conn, voicev3.MessageKindAssistantTextDelta)
	var msg voicev3.AssistantTextDelta
	if err := json.Unmarshal(data, &msg); err != nil {
		t.Fatal(err)
	}
	if msg.Text != want {
		t.Fatalf("assistant text = %q, want %q", msg.Text, want)
	}
}

// expectAssistantTextSkippingStatus returns the next assistant text, ignoring
// turn-status and interrupted notices from a cancelled turn.
func expectAssistantTextSkippingStatus(t *testing.T, ctx context.Context, conn *websocket.Conn) string {
	for {
		kind, data := readMessage(t, ctx, conn)
		switch kind {
		case voicev3.MessageKindAssistantTextDelta:
			var msg voicev3.AssistantTextDelta
			if err := json.Unmarshal(data, &msg); err != nil {
				t.Fatal(err)
			}
			return msg.Text
		case voicev3.MessageKindTurnStatus, voicev3.MessageKindInterrupted:
			continue
		default:
			t.Fatalf("unexpected message kind %q (%s)", kind, data)
		}
	}
}

func expectToolCall(t *testing.T, ctx context.Context, conn *websocket.Conn) voicev3.ToolCall {
	data := expectKind(t, ctx, conn, voicev3.MessageKindToolCall)
	var msg voicev3.ToolCall
	if err := json.Unmarshal(data, &msg); err != nil {
		t.Fatal(err)
	}
	return msg
}

func TestTextSink(t *testing.T) {
	t.Parallel()
	t.Run("sendTurnError", func(t *testing.T) {
		t.Parallel()
		t.Run("escalates an activity log failure", func(t *testing.T) {
			t.Parallel()
			log, err := openActivityLog(t.TempDir(), "closed", voiceapi.ProtocolV3)
			if err != nil {
				t.Fatal(err)
			}
			if err := log.close(); err != nil {
				t.Fatal(err)
			}
			accepted := make(chan *websocket.Conn, 1)
			release := make(chan struct{})
			handlerDone := make(chan struct{})
			var handlerErr error
			httpServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				defer close(handlerDone)
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					handlerErr = err
					return
				}
				defer func() { _ = conn.CloseNow() }()
				accepted <- conn
				<-release
			}))
			t.Cleanup(httpServer.Close)
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)
			client, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(httpServer.URL, "http"), nil)
			if resp != nil && resp.Body != nil {
				_ = resp.Body.Close()
			}
			if err != nil {
				t.Fatal(err)
			}
			conn := <-accepted
			sessionCtx, sessionCancel := context.WithCancel(t.Context())
			sink := &textSink{log: testlog.New(t), conn: conn, activityLog: log, cancel: sessionCancel}
			t.Cleanup(func() {
				sessionCancel()
				_ = client.CloseNow()
				close(release)
				<-handlerDone
				if handlerErr != nil {
					t.Error(handlerErr)
				}
			})

			sink.sendTurnError(sessionCtx, "llm: out of memory")

			_, data, err := client.Read(ctx)
			if err != nil {
				t.Fatal(err)
			}
			var msg voicev3.Error
			if err := json.Unmarshal(data, &msg); err != nil {
				t.Fatal(err)
			}
			if !strings.HasPrefix(msg.Message, "activity log: ") || msg.Recoverable {
				t.Fatalf("error = %+v, want a fatal activity-log failure", msg)
			}
			if sessionCtx.Err() == nil {
				t.Fatal("log failure left the session running")
			}
		})
	})
}
