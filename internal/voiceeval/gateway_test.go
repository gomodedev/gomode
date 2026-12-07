// Plays each recording's scenario through the production text gateway over a language model scripted from the recording.

package voiceeval

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"

	"github.com/klauspost/compress/zstd"
	"github.com/maruel/apisdkgen/apidto"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/internal/voicetest"
	"github.com/gomodedev/gomode/voicegateway"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	configdata "github.com/gomodedev/gomode/voicegateway/data/v1"
	"github.com/gomodedev/gomode/voicegateway/voicertc"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
)

// TestProductionGateway plays each recording's scenario through voicertc's
// production text session, whose OpenAI-compatible language model answers each
// request with the recording's next tool call or reply, then a fixed reply.
// The client messages the gateway logged in each session must begin with the
// recorded ones, and its logs, in recording form, must replay through the
// client and pass the scenario's checks. The production gateway adds
// session.status and session.usage frames that the recordings leave out.
func TestProductionGateway(t *testing.T) {
	t.Parallel()
	scenarios := voicetest.Scenarios()
	for _, rec := range voicetest.Recordings() {
		t.Run(rec.Scenario+"/"+string(rec.ServerTools), func(t *testing.T) {
			t.Parallel()
			s := scenarios[rec.Scenario]
			live := playProductionGateway(t, s, rec)
			if len(live.Sessions) != len(rec.Sessions) {
				t.Fatalf("the gateway logged %d sessions, recorded %d", len(live.Sessions), len(rec.Sessions))
			}
			// The gateway frames are the recording's model output, in the production gateway's shape.
			for i, records := range rec.Sessions {
				got, want := clientRecords(live.Sessions[i]), clientRecords(records)
				for j := range want {
					if j >= len(got) || len(jsonDiff(t, "$", got[j].Message, want[j].Message)) != 0 {
						t.Errorf("session %d: client message %d: logged %s, recorded %s", i+1, j+1, recordAt(got, j), want[j].Message)
					}
				}
			}
			replay(t, s, live)
			// The scripted model does what the recording did, which passes the scenario's checks.
			run, err := Measure(s, &live)
			if err != nil {
				t.Fatal(err)
			}
			if len(run.Failed) != 0 {
				t.Errorf("failed checks: %q", run.Failed)
			}
		})
	}
}

// playProductionGateway plays s's turns through a production gateway scripted
// from rec and returns its activity logs in recording form.
func playProductionGateway(t *testing.T, s *voicetest.Scenario, rec voicetest.Recording) voicetest.Recording {
	log := testlog.New(t)
	model := httptest.NewServer(newScriptedModel(t, rec))
	t.Cleanup(model.Close)
	cfg := voicegateway.Config{LLM: []voicegateway.LLMConfig{{
		ID: "eval", Label: "Eval", ModelConfig: voicegateway.ModelConfig{Provider: "openaicompatible", Remote: model.URL + "/v1/chat/completions", Model: "scripted"},
	}}}
	resolved, err := cfg.Resolve()
	if err != nil {
		t.Fatal(err)
	}
	logDir := t.TempDir()
	bridge, err := voicertc.NewBridge(t.Context(), log, &resolved, configdata.WebRTC{DisableUPnP: true}, logDir)
	if err != nil {
		t.Fatal(err)
	}
	gateway := httptest.NewServer(voicegateway.NewEmbeddedHandler(log, func() voicegateway.MediaBridge { return bridge }, bridge))
	t.Cleanup(gateway.Close)
	recorded := map[string]string{}
	servers := make([]Server, 0, len(s.Services))
	for i := range s.Services {
		svc := &s.Services[i]
		h, err := svc.Handler(log)
		if err != nil {
			t.Fatal(err)
		}
		srv := httptest.NewServer(h)
		t.Cleanup(srv.Close)
		servers = append(servers, Server{ID: svc.ID, Label: svc.Label, URL: srv.URL})
		recorded[srv.URL] = "https://" + svc.ID + ".invalid"
	}
	d := &setupDialer{TextDialer: TextDialer{URL: "ws" + strings.TrimPrefix(gateway.URL, "http") + "/api/voicegateway/v2/voice/text?choiceID=eval"}}
	c := &Client{ServerTools: rec.ServerTools, Servers: servers, Language: "en-US", HTTP: &http.Client{}, Gateway: d, Log: log}
	if err := c.Run(t.Context(), slices.Values(s.Turns)); err != nil {
		t.Fatal(err)
	}
	setups := d.setups
	// Closing waits for the text sessions, which close their logs.
	bridge.CloseAll(t.Context())
	var got, want voicev2.SessionSetup
	if err := json.Unmarshal(setups[0].setup, &got); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(rec.Sessions[0][0].Message, &want); err != nil {
		t.Fatal(err)
	}
	recorded[got.ConversationID] = want.ConversationID
	return readActivityLogs(t, logDir, rec, setups, recorded)
}

// setupDialer dials the gateway and keeps each session's connection, in order: their setups
// identify the logs of the client's sessions.
type setupDialer struct {
	TextDialer
	setups []*setupConn
}

func (d *setupDialer) Dial(ctx context.Context) (Conn, error) {
	conn, err := d.TextDialer.Dial(ctx)
	if err != nil {
		return nil, err
	}
	d.setups = append(d.setups, &setupConn{Conn: conn})
	return d.setups[len(d.setups)-1], nil
}

// setupConn keeps the first message the client sent, its session.setup.
type setupConn struct {
	Conn
	setup []byte
}

func (c *setupConn) Write(ctx context.Context, msg []byte) error {
	if c.setup == nil {
		c.setup = bytes.Clone(msg)
	}
	return c.Conn.Write(ctx, msg)
}

// readActivityLogs reads the gateway's log of each of setups' sessions as a
// recording: with timestamps a millisecond apart, response IDs numbered per
// session, and the services' URLs and the conversationID replaced by recorded ones.
func readActivityLogs(t *testing.T, dir string, rec voicetest.Recording, setups []*setupConn, recorded map[string]string) voicetest.Recording {
	// Closing a session archived its log.
	paths, err := filepath.Glob(filepath.Join(dir, "*.jsonl.zst"))
	if err != nil {
		t.Fatal(err)
	}
	dec, err := zstd.NewReader(nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(dec.Close)
	if len(paths) != len(setups) {
		t.Fatalf("the gateway logged %d sessions, the client opened %d", len(paths), len(setups))
	}
	out := voicetest.Recording{Scenario: rec.Scenario, ServerTools: rec.ServerTools, Sessions: make([][]activitydata.Record, len(setups))}
	for _, path := range paths {
		data, err := os.ReadFile(path) //nolint:gosec // Test-owned path inside t.TempDir.
		if err != nil {
			t.Fatal(err)
		}
		if data, err = dec.DecodeAll(data, nil); err != nil {
			t.Fatal(err)
		}
		lines := bytes.Split(bytes.TrimSuffix(data, []byte{'\n'}), []byte{'\n'})
		var first activitydata.Record
		if err := json.Unmarshal(lines[0], &first); err != nil {
			t.Fatal(err)
		}
		index := slices.IndexFunc(setups, func(c *setupConn) bool { return bytes.Equal(c.setup, first.Message) })
		if index < 0 || out.Sessions[index] != nil {
			t.Fatalf("%s starts with %s, which no other session's setup matches", path, first.Message)
		}
		responseIDs := map[string]string{}
		for i, line := range lines {
			for actual, value := range recorded {
				line = bytes.ReplaceAll(line, []byte(actual), []byte(value))
			}
			var r activitydata.Record
			if err := json.Unmarshal(line, &r, json.RejectUnknownMembers(true)); err != nil {
				t.Fatal(err)
			}
			r.Timestamp = apidto.UnixMilli(int64(i + 1))
			if r.Kind == string(voicev2.MessageKindAssistantTextDelta) {
				var delta voicev2.AssistantTextDelta
				if err := json.Unmarshal(r.Message, &delta); err != nil {
					t.Fatal(err)
				}
				if _, ok := responseIDs[delta.ResponseID]; !ok {
					responseIDs[delta.ResponseID] = fmt.Sprintf("response-%d", len(responseIDs)+1)
				}
				delta.ResponseID = responseIDs[delta.ResponseID]
				if r.Message, err = json.Marshal(&delta); err != nil {
					t.Fatal(err)
				}
			}
			out.Sessions[index] = append(out.Sessions[index], r)
		}
	}
	return out
}

func clientRecords(records []activitydata.Record) []activitydata.Record {
	return slices.DeleteFunc(slices.Clone(records), func(r activitydata.Record) bool { return r.Source != activitydata.SourceClient })
}

func recordAt(records []activitydata.Record, i int) string {
	if i >= len(records) {
		return "nothing"
	}
	return string(records[i].Message)
}

// scriptedModel is an OpenAI-compatible chat completions endpoint that streams
// the recording's model output in order, one step per request, then a fixed reply.
type scriptedModel struct {
	t     *testing.T
	mu    sync.Mutex
	steps []modelStep
}

// newScriptedModel scripts rec's gateway tool.call and assistant.text.delta frames.
func newScriptedModel(t *testing.T, rec voicetest.Recording) *scriptedModel {
	m := &scriptedModel{t: t}
	for _, session := range rec.Sessions {
		for _, r := range session {
			switch r.Kind {
			case string(voicev2.MessageKindToolCall):
				var call voicev2.ToolCall
				if err := json.Unmarshal(r.Message, &call); err != nil {
					t.Fatal(err)
				}
				m.steps = append(m.steps, modelStep{call: &call})
			case string(voicev2.MessageKindAssistantTextDelta):
				var delta voicev2.AssistantTextDelta
				if err := json.Unmarshal(r.Message, &delta); err != nil {
					t.Fatal(err)
				}
				m.steps = append(m.steps, modelStep{reply: delta.Text})
			default:
			}
		}
	}
	return m
}

func (m *scriptedModel) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost || r.URL.Path != "/v1/chat/completions" {
		http.NotFound(w, r)
		return
	}
	_, _ = io.Copy(io.Discard, r.Body)
	m.mu.Lock()
	step := modelStep{reply: "That is all I know."}
	if len(m.steps) != 0 {
		step, m.steps = m.steps[0], m.steps[1:]
	}
	m.mu.Unlock()
	delta, finish := map[string]any{"role": "assistant", "content": step.reply}, "stop"
	if step.call != nil {
		delta = map[string]any{"role": "assistant", "tool_calls": []any{map[string]any{
			"index": 0, "id": step.call.ID, "type": "function",
			"function": map[string]any{"name": step.call.Name, "arguments": string(step.call.Args)},
		}}}
		finish = "tool_calls"
	}
	w.Header().Set("Content-Type", "text/event-stream")
	for _, chunk := range []any{
		map[string]any{"choices": []any{map[string]any{"index": 0, "delta": delta, "finish_reason": nil}}},
		map[string]any{"choices": []any{map[string]any{"index": 0, "delta": map[string]any{}, "finish_reason": finish}}},
	} {
		data, err := json.Marshal(chunk)
		if err != nil {
			m.t.Error(err)
			return
		}
		_, _ = fmt.Fprintf(w, "data: %s\n\n", data)
	}
	_, _ = io.WriteString(w, "data: [DONE]\n\n")
}

// modelStep is a tool call, or else a reply.
type modelStep struct {
	call  *voicev2.ToolCall
	reply string
}
