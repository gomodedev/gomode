// Tests the server context and the tool declarations of a conversation, and plays each voicetest recording through the eval client and the production gateway.

package voiceeval

import (
	"bytes"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"fmt"
	"io"
	"iter"
	"maps"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/internal/voicetest"
	"github.com/gomodedev/gomode/mcp"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"
	"github.com/gomodedev/gomode/voicegateway/voicertc"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
	"github.com/klauspost/compress/zstd"
	"github.com/maruel/apisdkgen/apidto"
)

func TestConversation(t *testing.T) {
	t.Parallel()
	t.Run("declarations", func(t *testing.T) {
		t.Parallel()
		// Mirrors VoiceSessionTest.voiceToolDeclarationsMarkOnlyReadOnlyToolsReadOnlyAndAsync.
		tools := []mcp.ToolDescriptor{
			{Name: "lookup", Annotations: &mcp.ToolAnnotations{ReadOnlyHint: true}},
			{Name: "write", Annotations: &mcp.ToolAnnotations{IdempotentHint: true}},
			{Name: "plain"},
		}
		hints := func(mode voicetest.ServerTools) map[string][2]bool {
			v := &conversation{
				c:        &Client{ServerTools: mode},
				services: []*service{{ID: "a", Label: "A", tools: tools}},
				activeID: "a",
			}
			got := map[string][2]bool{}
			for _, d := range v.declarations() {
				got[d.Name] = [2]bool{d.ReadOnly, d.Async}
			}
			return got
		}
		want := map[string][2]bool{"hang_up": {}, "mute": {}, "lookup": {true, true}, "write": {}, "plain": {}}
		if got := hints(voicetest.ServerToolsDeclare); !maps.Equal(got, want) {
			t.Fatalf("Declare all: ReadOnly, Async = %v, want %v", got, want)
		}
		want = map[string][2]bool{
			"hang_up": {}, "mute": {}, discoverTool: {}, dispatchTool: {}, queryTool: {true, true}, readResourceTool: {},
		}
		if got := hints(voicetest.ServerToolsDiscover); !maps.Equal(got, want) {
			t.Fatalf("Discover on demand: ReadOnly, Async = %v, want %v", got, want)
		}
	})
	t.Run("catalog", func(t *testing.T) {
		t.Parallel()
		// Mirrors ServiceCatalogTest's query of a tool that is not read-only: it is refused before any call.
		schemas := map[string]jsontext.Value{}
		for _, d := range catalogTools {
			schemas[d.Name] = d.Parameters
		}
		catalog, err := newValidator(schemas)
		if err != nil {
			t.Fatal(err)
		}
		v := &conversation{
			c:                &Client{ServerTools: voicetest.ServerToolsDiscover},
			services:         []*service{{ID: "a", URL: "https://a.invalid", tools: []mcp.ToolDescriptor{{Name: "write"}}}},
			activeID:         "a",
			catalogValidator: catalog,
		}
		got := v.catalog(t.Context(), queryTool, jsontext.Value(`{"tool":"write","arguments":{}}`))
		want := `{"server_id":"a","url":"https://a.invalid","result":` +
			`{"error":"write is not a read-only MCP tool. Call it with dispatch_service_tool."}}`
		if string(got) != want {
			t.Fatalf("got %s\nwant %s", got, want)
		}
	})
	t.Run("serverContext", func(t *testing.T) {
		t.Parallel()
		t.Run("one server", func(t *testing.T) {
			t.Parallel()
			v := &conversation{services: []*service{{ID: "a", Label: "A"}}, activeID: "a"}
			if got, want := v.serverContext(), "Active server: A [a]"; got != want {
				t.Fatalf("got %q, want %q", got, want)
			}
		})
		t.Run("bounded", func(t *testing.T) {
			t.Parallel()
			// Mirrors VoiceConversationTest.otherServersAreBoundedAndTheCutIsMarked.
			v := &conversation{activeID: "active"}
			for i := range 11 {
				label := fmt.Sprintf("S%d", i)
				if i == 0 {
					label = strings.Repeat("x", 63) + "😀tail"
				}
				v.services = append(v.services, &service{ID: fmt.Sprintf("id%d", i), Label: label})
			}
			v.services = append(v.services, &service{ID: "active", Label: "Active"})
			listed := []string{strings.Repeat("x", 63) + " [id0]"}
			for i := 1; i < 10; i++ {
				listed = append(listed, fmt.Sprintf("S%d [id%d]", i, i))
			}
			want := "Active server: Active [active]\nOther servers: " + strings.Join(listed, ", ") + ", …"
			if got := v.serverContext(); got != want {
				t.Fatalf("got %q\nwant %q", got, want)
			}
		})
	})
}

// TestReplay plays every checked-in recording. Each scenario service runs on its
// own origin through voicetest.Service.Handler. The fake gateway hands the
// client each recorded gateway frame once the client reads, and a scenario turn
// once the client asks for one where the recording holds a user.message. The
// client is sequential, so a read or a request for a turn means it sent
// everything the previous input caused: no quiet window decides it. Each client
// frame must equal the next client record once the service URLs and the
// conversationID are replaced by the recorded ones; the first difference fails
// the test. Each dial takes the next session file.
func TestReplay(t *testing.T) {
	t.Parallel()
	scenarios := voicetest.Scenarios()
	for _, rec := range voicetest.Recordings() {
		t.Run(rec.Scenario+"/"+string(rec.ServerTools), func(t *testing.T) {
			t.Parallel()
			replay(t, scenarios[rec.Scenario], rec)
		})
	}
}

// replay plays rec, recorded against s, through a [Client].
func replay(t *testing.T, s *voicetest.Scenario, rec voicetest.Recording) {
	ctx, cancel := context.WithCancel(t.Context())
	g := &fakeGateway{
		events:  make(chan *event),
		gateway: make(chan []byte),
		turns:   make(chan string),
		ctx:     ctx,
	}
	recorded := map[string]string{}
	servers := make([]Server, 0, len(s.Services))
	for i := range s.Services {
		svc := &s.Services[i]
		h, err := svc.Handler(testlog.New(t))
		if err != nil {
			t.Fatal(err)
		}
		srv := httptest.NewServer(h)
		t.Cleanup(srv.Close)
		servers = append(servers, Server{ID: svc.ID, Label: svc.Label, URL: srv.URL})
		recorded[srv.URL] = "https://" + svc.ID + ".invalid"
	}
	c := &Client{ServerTools: rec.ServerTools, Servers: servers, Language: "en-US", HTTP: &http.Client{}, Gateway: g, Log: testlog.New(t)}
	nextTurn, stop := iter.Pull(slices.Values(s.Turns))
	t.Cleanup(stop)
	var run sync.WaitGroup
	var runErr error
	run.Go(func() { runErr = c.Run(ctx, g.userTurns()) })
	t.Cleanup(func() {
		cancel()
		run.Wait()
	})

	where := func(session, line int) string {
		return fmt.Sprintf("%s/%s session-%d.jsonl line %d", rec.Scenario, rec.ServerTools, session+1, line+1)
	}
	for i, records := range rec.Sessions {
		if ev := g.next(t); ev.kind != eventDial {
			t.Fatalf("%s: the client %s, want it to open session %d", where(i, 0), ev, i+1)
		}
		for j, r := range records {
			ev := g.next(t)
			if r.Source == activitydata.SourceGateway {
				if ev.kind != eventRead {
					t.Fatalf("%s (gateway %s): the client %s, want it to read", where(i, j), r.Kind, ev)
				}
				g.gateway <- r.Message
				continue
			}
			if ev.kind == eventTurn {
				// The client sends what follows a user.message among the client records from here only
				// once the user spoke.
				k := j
				for k < len(records) && records[k].Source == activitydata.SourceClient && records[k].Kind != string(voicev3.MessageKindUserMessage) {
					k++
				}
				if k == len(records) || records[k].Source != activitydata.SourceClient {
					t.Fatalf("%s (client %s): the client asks for a user turn, want it to send\n%s", where(i, j), r.Kind, r.Message)
				}
				text, ok := nextTurn()
				if !ok {
					t.Fatalf("%s: the scenario has no turn left", where(i, k))
				}
				g.turns <- text
				ev = g.next(t)
			}
			if ev.kind != eventWrite {
				t.Fatalf("%s (client %s): the client %s, want it to send\n%s", where(i, j), r.Kind, ev, r.Message)
			}
			if r.Kind == string(voicev3.MessageKindSessionSetup) && i == 0 {
				var got, want voicev3.SessionSetup
				if err := json.Unmarshal(ev.frame, &got); err != nil {
					t.Fatal(err)
				}
				if err := json.Unmarshal(r.Message, &want); err != nil {
					t.Fatal(err)
				}
				recorded[got.ConversationID] = want.ConversationID
			}
			frame := string(ev.frame)
			for actual, value := range recorded {
				frame = strings.ReplaceAll(frame, actual, value)
			}
			if diffs := jsonDiff(t, "$", []byte(frame), r.Message); len(diffs) != 0 {
				t.Fatalf("%s (client %s): the client's frame differs from the recording\n%s\nrecorded:    %s\nclient sent: %s",
					where(i, j), r.Kind, strings.Join(diffs, "\n"), r.Message, frame)
			}
		}
	}
	if ev := g.next(t); ev.kind != eventTurn {
		t.Fatalf("%s/%s: after the recording, the client %s, want it to wait for the user", rec.Scenario, rec.ServerTools, ev)
	}
	close(g.turns)
	run.Wait()
	if runErr != nil {
		t.Fatal(runErr)
	}
}

type eventKind int

const (
	eventDial eventKind = iota
	eventRead
	eventWrite
	eventTurn
)

// event is one thing the client did; it blocks until the replay takes it.
type event struct {
	kind  eventKind
	frame []byte
}

func (e *event) String() string {
	switch e.kind {
	case eventDial:
		return "opens a gateway session"
	case eventRead:
		return "reads"
	case eventWrite:
		return "sends " + string(e.frame)
	default:
		return "asks for a user turn"
	}
}

// fakeGateway is every gateway session of one replay. Its connections report
// each client action as an [event] and wait for the replay's input.
type fakeGateway struct {
	events  chan *event
	gateway chan []byte
	turns   chan string
	ctx     context.Context
}

func (g *fakeGateway) Dial(ctx context.Context) (Conn, error) {
	g.post(&event{kind: eventDial})
	return &fakeConn{g}, ctx.Err()
}

func (g *fakeGateway) post(ev *event) {
	select {
	case g.events <- ev:
	case <-g.ctx.Done():
	}
}

// next returns the client's next action, failing when the client stalls on something else.
func (g *fakeGateway) next(t *testing.T) *event {
	select {
	case ev := <-g.events:
		return ev
	case <-time.After(10 * time.Second):
		t.Fatal("the client did not act")
		return nil
	}
}

// userTurns asks the replay for each user turn, posting the request as an event.
func (g *fakeGateway) userTurns() iter.Seq[string] {
	return func(yield func(string) bool) {
		for {
			g.post(&event{kind: eventTurn})
			select {
			case text, ok := <-g.turns:
				if !ok || !yield(text) {
					return
				}
			case <-g.ctx.Done():
				return
			}
		}
	}
}

type fakeConn struct{ g *fakeGateway }

func (c *fakeConn) Read(ctx context.Context) ([]byte, error) {
	c.g.post(&event{kind: eventRead})
	select {
	case frame := <-c.g.gateway:
		return frame, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (c *fakeConn) Write(_ context.Context, msg []byte) error {
	c.g.post(&event{kind: eventWrite, frame: msg})
	return nil
}

func (*fakeConn) Close() error { return nil }

// jsonDiff returns each JSON path at which got and want differ, with both values.
func jsonDiff(t *testing.T, path string, got, want []byte) []string {
	var g, w any
	if err := json.Unmarshal(got, &g); err != nil {
		t.Fatalf("%s: %v", got, err)
	}
	if err := json.Unmarshal(want, &w); err != nil {
		t.Fatalf("%s: %v", want, err)
	}
	return diffValues(path, g, w)
}

func diffValues(path string, got, want any) []string {
	gm, gok := got.(map[string]any)
	wm, wok := want.(map[string]any)
	if gok && wok {
		keys := slices.Sorted(maps.Keys(gm))
		for k := range wm {
			if _, ok := gm[k]; !ok {
				keys = append(keys, k)
			}
		}
		out := make([]string, 0, len(keys))
		for _, k := range keys {
			out = append(out, diffValues(path+"."+k, gm[k], wm[k])...)
		}
		return out
	}
	ga, gok := got.([]any)
	wa, wok := want.([]any)
	if gok && wok && len(ga) == len(wa) {
		out := make([]string, 0, len(ga))
		for i := range ga {
			out = append(out, diffValues(fmt.Sprintf("%s[%d]", path, i), ga[i], wa[i])...)
		}
		return out
	}
	if reflect.DeepEqual(got, want) {
		return nil
	}
	show := func(v any) string {
		if v == nil {
			return "nothing"
		}
		data, err := json.Marshal(v)
		if err != nil {
			return fmt.Sprintf("%v (%v)", v, err)
		}
		return string(data)
	}
	return []string{fmt.Sprintf("%s: recorded %s, client sent %s", path, show(want), show(got))}
}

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
		ID: "eval", Label: "Eval", Provider: "openaicompatible", Server: voicegateway.ModelServer(model.URL + "/v1/chat/completions"), Model: "scripted",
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
	gateway := httptest.NewServer(voicegateway.NewEmbeddedHandler(log, bridge, voicegateway.SingleUser{}))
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
	d := &setupDialer{URL: "ws" + strings.TrimPrefix(gateway.URL, "http") + "/api/voicegateway/v3/voice/session?transport=text&choiceID=eval"}
	c := &Client{ServerTools: rec.ServerTools, Servers: servers, Language: "en-US", HTTP: &http.Client{}, Gateway: d, Log: log}
	if err := c.Run(t.Context(), slices.Values(s.Turns)); err != nil {
		t.Fatal(err)
	}
	setups := d.setups
	// Closing waits for the text sessions, which close their logs.
	bridge.CloseAll(t.Context())
	var got, want voicev3.SessionSetup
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
			if r.Kind == string(voicev3.MessageKindAssistantTextDelta) {
				var delta voicev3.AssistantTextDelta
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
			case string(voicev3.MessageKindToolCall):
				var call voicev3.ToolCall
				if err := json.Unmarshal(r.Message, &call); err != nil {
					t.Fatal(err)
				}
				m.steps = append(m.steps, modelStep{call: &call})
			case string(voicev3.MessageKindAssistantTextDelta):
				var delta voicev3.AssistantTextDelta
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
	call  *voicev3.ToolCall
	reply string
}
