// Tests provider media whose client relays the provider's data channels, against fake Gemini Live Interactions and MOSS-Live endpoints.

package voicertc

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json/v2"
	"io"
	"log/slog"
	"net/url"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/gomodedev/gomode/internal/geminilivetest"
	"github.com/gomodedev/gomode/internal/mosslivetest"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"
	"github.com/maruel/genai/providers/moss"
	"github.com/pion/webrtc/v4"
)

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
