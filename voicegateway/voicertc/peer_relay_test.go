// Tests provider media whose client relays the provider's data channels, against a fake Gemini Live Interactions endpoint.

package voicertc

import (
	"context"
	"encoding/base64"
	"encoding/json/v2"
	"net/url"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/gomodedev/gomode/internal/geminilivetest"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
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
			if want := []voicev3.PeerDataChannel{{Label: "events", Relay: true}}; !slices.Equal(plan.DataChannels, want) {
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
			if next.ID == plan.ID || !slices.Equal(next.DataChannels, plan.DataChannels) {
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
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
		t.Cleanup(cancel)
		fake, c := newGeminiPeerSession(ctx, t)
		plan := c.plan(ctx)
		c.answer(ctx, &plan)
		<-fake.Interactions()
		c.write(ctx, voicev3.PeerData{Kind: voicev3.MessageKindPeerData, Label: "other", Data: "{}"})
		var e voicev3.Error
		data, _ := c.next(ctx, voicev3.MessageKindError)
		if err := json.Unmarshal(data, &e); err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(e.Message, `"other"`) {
			t.Fatalf("error = %q", e.Message)
		}
	})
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
	endpoint, err := url.Parse(fake.URL)
	if err != nil {
		t.Fatal(err)
	}
	backend := &realtimeFixtureBackend{
		log: testlog.New(t), provider: "gemini", model: "gemini-live-duplex-1", peerMedia: true,
		endpoint: endpoint,
	}
	bridge := newTestBridge(ctx, t, backend)
	u := controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC})
	c := newRelayClient(ctx, t, dialControl(ctx, t, u))
	c.write(ctx, voicev3.SessionSetup{
		Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Language: "en-US"},
		Tools: []voicev3.ToolDeclaration{{Name: "lookup", Description: "Looks up a fact.", Parameters: []byte(`{"type":"object"}`)}},
	})
	return fake, c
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
	conn    *websocket.Conn
	arrived chan struct{}
	// done is closed once the connection ends, with err.
	done chan struct{}
	err  error
	wg   sync.WaitGroup

	mu sync.Mutex
	// inbox holds the gateway messages other than peer.data that next has not
	// returned.
	inbox [][]byte
	pc    *webrtc.PeerConnection
	// open maps each relayed label to the current peer connection's open
	// channel; held keeps the peer.data for labels without one.
	open map[string]*webrtc.DataChannel
	held []voicev3.PeerData
}

func newRelayClient(ctx context.Context, t *testing.T, conn *websocket.Conn) *relayClient {
	mic, err := webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 2}, "audio", "relay-client")
	if err != nil {
		t.Fatal(err)
	}
	c := &relayClient{Mic: mic, Remote: make(chan string, 8), t: t, conn: conn, arrived: make(chan struct{}, 1), done: make(chan struct{}), open: map[string]*webrtc.DataChannel{}}
	t.Cleanup(func() {
		_ = conn.CloseNow()
		c.closePeer()
		c.wg.Wait()
	})
	c.wg.Go(func() { c.read(ctx) })
	return c
}

// read dispatches the gateway's messages until the connection ends.
func (c *relayClient) read(ctx context.Context) {
	for {
		_, data, err := c.conn.Read(ctx)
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

func (c *relayClient) write(ctx context.Context, msg any) {
	writeMessage(c.t, ctx, c.conn, msg)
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
	clear(c.open)
	c.mu.Unlock()
	if pc != nil {
		_ = pc.Close()
	}
}

// answer replaces the peer connection with plan's, offers it and applies the
// answer.
func (c *relayClient) answer(ctx context.Context, plan *voicev3.PeerPlan) {
	c.closePeer()
	pc, err := webrtc.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		c.t.Fatal(err)
	}
	c.mu.Lock()
	c.pc = pc
	c.mu.Unlock()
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
				err = c.conn.Write(ctx, websocket.MessageText, data)
			}
			if err != nil && ctx.Err() == nil {
				c.t.Errorf("relay %q: %v", dc.Label(), err)
			}
		})
	}
	for _, ch := range plan.DataChannels {
		dc, err := pc.CreateDataChannel(ch.Label, nil)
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
	var answer voicev3.PeerAnswer
	data, _ := c.next(ctx, voicev3.MessageKindPeerAnswer)
	if err := json.Unmarshal(data, &answer); err != nil {
		c.t.Fatal(err)
	}
	if answer.PlanID != plan.ID {
		c.t.Fatalf("peer.answer for %q, want %q", answer.PlanID, plan.ID)
	}
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer.SDP}); err != nil {
		c.t.Fatal(err)
	}
}
