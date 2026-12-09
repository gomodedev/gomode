// Replays each internal/voicetest recording through the eval client and compares its frames, as Android's replay does.

package voiceeval

import (
	"context"
	"encoding/json/v2"
	"fmt"
	"iter"
	"maps"
	"net/http"
	"net/http/httptest"
	"reflect"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/internal/voicetest"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
)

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
				for k < len(records) && records[k].Source == activitydata.SourceClient && records[k].Kind != string(voicev2.MessageKindUserMessage) {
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
			if r.Kind == string(voicev2.MessageKindSessionSetup) && i == 0 {
				var got, want voicev2.SessionSetup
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
