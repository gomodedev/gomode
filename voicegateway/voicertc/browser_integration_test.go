// Tests real Chromium sessions on the control WebSocket: Opus DTX and rate, resume, provider media playback, and the DevTools connection.

//go:build integration

package voicertc

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/gomodedev/gomode/internal/geminilivetest"
	"github.com/gomodedev/gomode/internal/gptlivetest"
	"github.com/gomodedev/gomode/internal/gptrealtimetest"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// TestIntegrationBrowserOpusDTX measures Chromium's real libwebrtc encoder.
func TestIntegrationBrowserOpusDTX(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	t.Cleanup(cancel)
	srv := newBrowserGateway(t, newTestBridge(ctx, t, &fakeBackendConnector{}))
	c := newDTXBrowser(ctx, t)
	c.navigate(srv.URL)
	var res struct {
		Result struct {
			Value struct {
				Answer string             `json:"answer"`
				Runs   []browserDTXResult `json:"runs"`
			} `json:"value"`
		} `json:"result"`
		ExceptionDetails jsontext.Value `json:"exceptionDetails"`
	}
	c.call("Runtime.evaluate", map[string]any{
		"expression": browserGatewayClient + browserDTXMeasurement, "awaitPromise": true, "returnByValue": true,
	}, c.session, &res)
	if len(res.ExceptionDetails) != 0 || len(res.Result.Value.Runs) != 2 {
		t.Fatalf("browser measurement failed: %+v", res)
	}
	if got, ok := opusFmtp(res.Result.Value.Answer); !ok || !strings.Contains(got, "usedtx=1") {
		t.Errorf("answer opus fmtp = %q, want usedtx=1", got)
	}
	ctl, dtx := res.Result.Value.Runs[0], res.Result.Value.Runs[1]
	t.Logf("continuous: %+v; DTX: %+v", ctl, dtx)
	if ctl.Quiet.Packets < 30 || dtx.Quiet.Packets*2 >= ctl.Quiet.Packets || dtx.Quiet.Bytes*2 >= ctl.Quiet.Bytes {
		t.Fatal("DTX did not halve quiet-uplink packets and bytes")
	}
	if dtx.Speech.Packets < 15 || dtx.Resumed.Packets < 15 {
		t.Fatal("DTX suppressed active or resumed speech")
	}
}

// TestIntegrationBrowserOpusMaxPlaybackRate measures Chromium's real libwebrtc encoder
// under the gateway's first answer, which requests its 16 kHz microphone rate.
func TestIntegrationBrowserOpusMaxPlaybackRate(t *testing.T) {
	t.Parallel()
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	t.Cleanup(cancel)
	srv := newBrowserGateway(t, newTestBridge(ctx, t, &fakeBackendConnector{}))
	c := newDTXBrowser(ctx, t)
	c.navigate(srv.URL)
	var res struct {
		Result struct {
			Value []uint64 `json:"value"`
		} `json:"result"`
		ExceptionDetails jsontext.Value `json:"exceptionDetails"`
	}
	c.call("Runtime.evaluate", map[string]any{
		"expression": browserGatewayClient + browserMaxPlaybackRateMeasurement, "awaitPromise": true, "returnByValue": true,
	}, c.session, &res)
	if len(res.ExceptionDetails) != 0 || len(res.Result.Value) != 2 {
		t.Fatalf("browser measurement failed: %+v", res)
	}
	full, capped := res.Result.Value[0], res.Result.Value[1]
	t.Logf("uplink over 1.5s: 48 kHz %d bytes; maxplaybackrate=16000 %d bytes", full, capped)
	// libwebrtc's default Opus bitrate drops from 32 to 20 kbit/s.
	if full == 0 || capped*4 >= full*3 {
		t.Fatal("maxplaybackrate did not cut uplink bytes by a quarter")
	}
}

// TestIntegrationBrowserControlSession runs browser sessions through the
// embedded gateway handler's control WebSocket, and resumes each on a new
// connection.
//
//nolint:paralleltest,tparallel // setFixtureKeys sets process environment variables, which forbids t.Parallel.
func TestIntegrationBrowserControlSession(t *testing.T) {
	setFixtureKeys(t)
	t.Run("text", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
		t.Cleanup(cancel)
		conv := &fakeConversation{userStep: fakeLLMStep{deltas: []string{"Ready."}, reply: llmReply{text: "Ready."}}}
		srv := newBrowserGateway(t, newTestTextBridge(t, fixedConversationLLM{conv: conv}))
		c := newDTXBrowser(ctx, t)
		c.navigate(srv.URL)
		var res struct {
			Result struct {
				Value struct {
					Replies       []string `json:"replies"`
					Resumed       int64    `json:"resumed"`
					Sent          int64    `json:"sent"`
					StaleRejected bool     `json:"staleRejected"`
				} `json:"value"`
			} `json:"result"`
			ExceptionDetails jsontext.Value `json:"exceptionDetails"`
		}
		c.call("Runtime.evaluate", map[string]any{
			"expression": browserGatewayClient + browserTextResume, "awaitPromise": true, "returnByValue": true,
		}, c.session, &res)
		v := res.Result.Value
		if len(res.ExceptionDetails) != 0 {
			t.Fatalf("browser session failed: %s", res.ExceptionDetails)
		}
		if len(v.Replies) != 2 || v.Replies[0] != "Ready." || v.Replies[1] != "Ready." {
			t.Fatalf("replies = %q, want one before and one after resume", v.Replies)
		}
		if v.Resumed != v.Sent || !v.StaleRejected {
			t.Fatalf("resume acknowledged %d of %d messages, stale token rejected %v", v.Resumed, v.Sent, v.StaleRejected)
		}
	})
	t.Run("gateway media", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
		t.Cleanup(cancel)
		srv := newBrowserGateway(t, newTestBridge(ctx, t, &fakeBackendConnector{}))
		c := newDTXBrowser(ctx, t)
		c.navigate(srv.URL)
		var res struct {
			Result struct {
				Value struct {
					Before uint64 `json:"before"`
					After  uint64 `json:"after"`
					State  string `json:"state"`
					Plans  int    `json:"plans"`
				} `json:"value"`
			} `json:"result"`
			ExceptionDetails jsontext.Value `json:"exceptionDetails"`
		}
		c.call("Runtime.evaluate", map[string]any{
			"expression": browserGatewayClient + browserMediaResume, "awaitPromise": true, "returnByValue": true,
		}, c.session, &res)
		v := res.Result.Value
		if len(res.ExceptionDetails) != 0 {
			t.Fatalf("browser session failed: %s", res.ExceptionDetails)
		}
		t.Logf("assistant audio bytes per second: %d before resume, %d after; peer %s", v.Before, v.After, v.State)
		// The fake backend echoes the microphone, so assistant audio flows only
		// while the session and its media peer live.
		if v.Before == 0 || v.After*2 < v.Before || v.State != "connected" || v.Plans != 1 {
			t.Fatalf("session = %+v, want one plan whose peer kept carrying audio across resume", v)
		}
	})
	providerMedia := func(ctx context.Context, t *testing.T, origin, model string, channels []string, speak func()) {
		endpoint, err := url.Parse(origin)
		if err != nil {
			t.Fatal(err)
		}
		backend := &realtimeFixtureBackend{
			log: testlog.New(t), provider: "openai", model: model, peerMedia: true,
			endpoint: endpoint,
		}
		srv := newBrowserGateway(t, newTestBridge(ctx, t, backend))
		// The provider speaks once its sideband attaches and the page's peer
		// connects; the page reports playback until the gateway ends speech.
		var wg sync.WaitGroup
		t.Cleanup(wg.Wait)
		wg.Go(speak)
		c := newDTXBrowser(ctx, t)
		c.navigate(srv.URL)
		var res struct {
			Result struct {
				Value struct {
					Channels []string           `json:"channels"`
					Events   []string           `json:"events"`
					Reports  int                `json:"reports"`
					Last     map[string]float64 `json:"last"`
				} `json:"value"`
			} `json:"result"`
			ExceptionDetails jsontext.Value `json:"exceptionDetails"`
		}
		c.call("Runtime.evaluate", map[string]any{
			"expression": browserGatewayClient + browserProviderPlayback, "awaitPromise": true, "returnByValue": true,
		}, c.session, &res)
		v := res.Result.Value
		if len(res.ExceptionDetails) != 0 {
			t.Fatalf("browser session failed: %s", res.ExceptionDetails)
		}
		t.Logf("%d playback reports, last %v", v.Reports, v.Last)
		if !slices.Equal(v.Channels, channels) {
			t.Errorf("plan data channels = %q, want %q", v.Channels, channels)
		}
		if len(v.Events) != 2 || v.Events[0] != string(voicev3.MessageKindSpeechStarted) || v.Events[1] != string(voicev3.MessageKindSpeechEnded) {
			t.Errorf("speech events = %q, want started then ended", v.Events)
		}
		for _, k := range []string{
			"jitterBufferEmittedCount", "removedSamplesForAcceleration", "insertedSamplesForDeceleration",
			"concealedSamples", "totalSamplesReceived", "totalAudioEnergy", "totalSamplesDuration",
		} {
			if _, ok := v.Last[k]; !ok {
				t.Errorf("Chromium's inbound-rtp stats lack %s", k)
			}
		}
		if v.Last["totalSamplesReceived"] == 0 || v.Last["totalAudioEnergy"] == 0 {
			t.Errorf("last report = %v, want received audio with energy", v.Last)
		}
	}
	t.Run("provider media", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
		t.Cleanup(cancel)
		fake, err := gptlivetest.New(testlog.New(t))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(fake.Close)
		providerMedia(ctx, t, fake.URL, "gpt-live-1.2", []string{"oai-events"}, func() {
			select {
			case sess, ok := <-fake.Sessions():
				if ok && awaitAll(ctx, sess.Attached(), sess.Connected()) {
					sess.Speak(time.Second)
				}
			case <-ctx.Done():
			}
		})
	})
	t.Run("provider media without data channel", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
		t.Cleanup(cancel)
		fake, err := gptrealtimetest.New(testlog.New(t))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(fake.Close)
		providerMedia(ctx, t, fake.URL, "gpt-realtime-2.1-mini", nil, func() {
			select {
			case call, ok := <-fake.Calls():
				if ok && awaitAll(ctx, call.Attached(), call.Connected()) {
					call.Speak(time.Second)
				}
			case <-ctx.Done():
			}
		})
	})
	t.Run("provider relay", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
		t.Cleanup(cancel)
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
		srv := newBrowserGateway(t, newTestBridge(ctx, t, backend))
		// Google calls the tool over Chromium's first connection, reads the
		// result, moves the media, and speaks over the second connection.
		var wg sync.WaitGroup
		t.Cleanup(wg.Wait)
		results := make(chan string, 1)
		wg.Go(func() {
			var in *geminilivetest.Interaction
			select {
			case in = <-fake.Interactions():
			case <-ctx.Done():
			}
			connected := func() bool {
				select {
				case leg := <-in.Legs():
					select {
					case <-leg.Connected():
						return true
					case <-ctx.Done():
					}
				case <-ctx.Done():
				}
				return false
			}
			if in == nil || !connected() {
				return
			}
			if err := in.Send(ctx, `{"event_type":"function_call","call_id":"c1","name":"lookup","arguments":{}}`); err != nil {
				t.Error(err)
				return
			}
			b, err := in.Read(ctx)
			if err != nil {
				return
			}
			results <- string(b)
			if err := in.Send(ctx, `{"event_type":"interaction.requires_reconnection"}`); err != nil {
				t.Error(err)
				return
			}
			if !connected() {
				return
			}
			if err := in.Send(ctx, `{"event_type":"output.transcript.delta","text":"Forty-two","transcript_id":"t1","transcription_type":"final"}`); err != nil {
				t.Error(err)
			}
		})
		c := newDTXBrowser(ctx, t)
		c.navigate(srv.URL)
		var res struct {
			Result struct {
				Value struct {
					Plans []struct {
						ID           string                    `json:"id"`
						DataChannels []voicev3.PeerDataChannel `json:"dataChannels"`
					} `json:"plans"`
					Call       string `json:"call"`
					Transcript string `json:"transcript"`
				} `json:"value"`
			} `json:"result"`
			ExceptionDetails jsontext.Value `json:"exceptionDetails"`
		}
		c.call("Runtime.evaluate", map[string]any{
			"expression": browserGatewayClient + browserProviderRelay, "awaitPromise": true, "returnByValue": true,
		}, c.session, &res)
		v := res.Result.Value
		if len(res.ExceptionDetails) != 0 {
			t.Fatalf("browser session failed: %s", res.ExceptionDetails)
		}
		if len(v.Plans) != 2 || v.Plans[0].ID == v.Plans[1].ID {
			t.Fatalf("plans = %+v, want a replacement", v.Plans)
		}
		if want := []voicev3.PeerDataChannel{{Label: "events", Relay: true}}; !slices.Equal(v.Plans[0].DataChannels, want) {
			t.Errorf("plan channels = %+v, want %+v", v.Plans[0].DataChannels, want)
		}
		if v.Call != "lookup" || v.Transcript != "Forty-two" {
			t.Errorf("call %q, transcript %q", v.Call, v.Transcript)
		}
		select {
		case r := <-results:
			var ev struct {
				EventType string `json:"event_type"`
				CallID    string `json:"call_id"`
				Result    struct {
					Answer int `json:"answer"`
				} `json:"result"`
			}
			if err := json.Unmarshal([]byte(r), &ev); err != nil {
				t.Fatalf("relayed tool result %s: %v", r, err)
			}
			if ev.EventType != "function_result" || ev.CallID != "c1" || ev.Result.Answer != 42 {
				t.Errorf("relayed tool result = %s", r)
			}
		default:
			t.Error("the provider got no tool result")
		}
	})
}

// newBrowserGateway serves an empty page beside the embedded gateway handler
// for bridge, so the page's requests are same-origin.
func newBrowserGateway(t *testing.T, bridge *Bridge) *httptest.Server {
	h := voicegateway.NewEmbeddedHandler(testlog.New(t), bridge, voicegateway.SingleUser{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" {
			h.ServeHTTP(w, r)
			return
		}
		w.Header().Set("Content-Type", "text/html")
		if _, err := w.Write([]byte("<!doctype html><title>Voice gateway test</title>")); err != nil {
			t.Error(err)
		}
	}))
	t.Cleanup(srv.Close)
	return srv
}

// browserGatewayClient defines gw, a minimal browser client of the control
// WebSocket that counts messages for resume and relays the data channels a
// peer.plan marks relayed.
const browserGatewayClient = `const gw = {
  sleep: ms => new Promise(resolve => setTimeout(resolve, ms)),
  // open attaches a new control WebSocket to session s.
  async open(s) {
    const res = await fetch('/api/voicegateway/v3/voice/session/ticket', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({transport: s.transport})});
    if (!res.ok) throw new Error(await res.text());
    const {ticket} = await res.json();
    const ws = new WebSocket(location.origin.replace('http', 'ws') + '/api/voicegateway/v3/voice/session/browser', ['gomode.session.v3', 'gomode.ticket.' + ticket]);
    s.ws = ws;
    ws.onmessage = ev => {
      if (s.ws !== ws) return;
      const msg = JSON.parse(ev.data);
      if (msg.kind !== 'session.resumed') s.received++;
      if (msg.kind === 'peer.data') {
        const dc = s.relay.get(msg.label);
        if (dc && dc.readyState === 'open') dc.send(msg.data); else s.held.push(msg);
        return;
      }
      s.queue.push(msg);
    };
    await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = () => reject(new Error('control WebSocket failed')); });
  },
  async session(transport) {
    const s = {transport, received: 0, sent: 0, queue: [], ws: null, pc: null, relay: new Map(), held: []};
    await gw.open(s);
    return s;
  },
  send(s, msg) { s.sent++; s.ws.send(JSON.stringify(msg)); },
  // next returns the next message of kind and drops the ones before it.
  async next(s, kind) {
    for (const deadline = Date.now() + 10000; Date.now() < deadline; await gw.sleep(20)) {
      while (s.queue.length) {
        const msg = s.queue.shift();
        if (msg.kind === kind) return msg;
        if (msg.kind === 'error') throw new Error(msg.message);
      }
    }
    throw new Error('timed out waiting for ' + kind);
  },
  // resume moves s to a new control WebSocket, dropping the old one as a network change would.
  async resume(s, token) {
    s.ws.close(4000);
    s.queue = [];
    await gw.open(s);
    s.ws.send(JSON.stringify({kind: 'session.resume', resumeToken: token, received: s.received}));
    return gw.next(s, 'session.resumed');
  },
  // media answers the next peer.plan, whose remote must be remote, with
  // track and the plan's data channels, replacing s's previous peer, plays
  // the remote audio, and returns the peer, the plan, the labels of the
  // channels it created, the audio element and the answer. s.relayed, when set,
  // observes each message it relays.
  async media(s, track, {remote = 'gateway', rewrite = sdp => sdp} = {}) {
    const plan = await gw.next(s, 'peer.plan');
    if (plan.remote !== remote) throw new Error('unexpected remote ' + plan.remote);
    if (s.pc) s.pc.close();
    s.relay.clear();
    const pc = new RTCPeerConnection({iceServers: plan.iceServers || [], iceTransportPolicy: plan.relayOnly ? 'relay' : 'all'});
    s.pc = pc;
    pc.addTrack(track);
    const relayed = new Set((plan.dataChannels || []).filter(c => c.relay).map(c => c.label));
    const forward = dc => {
      dc.binaryType = 'arraybuffer';
      dc.onmessage = ev => {
        if (s.pc !== pc) return;
        const binary = typeof ev.data !== 'string';
        const data = binary ? btoa(String.fromCharCode(...new Uint8Array(ev.data))) : ev.data;
        s.relayed?.(dc.label, data);
        gw.send(s, {kind: 'peer.data', label: dc.label, data, ...(binary ? {binary} : {})});
      };
    };
    const channels = (plan.dataChannels || []).map(c => {
      const init = {ordered: !c.unordered};
      if (c.negotiatedID !== undefined) { init.negotiated = true; init.id = c.negotiatedID; }
      if (c.maxRetransmits !== undefined) init.maxRetransmits = c.maxRetransmits;
      const dc = pc.createDataChannel(c.label, init);
      if (relayed.has(c.label)) {
        forward(dc);
        dc.onopen = () => {
          if (s.pc !== pc) return;
          s.relay.set(dc.label, dc);
          for (const msg of s.held.filter(m => m.label === dc.label)) dc.send(msg.data);
          s.held = s.held.filter(m => m.label !== dc.label);
        };
      }
      return dc.label;
    });
    pc.ondatachannel = ev => { if (relayed.has(ev.channel.label)) forward(ev.channel); };
    const audio = new Audio();
    pc.ontrack = ev => { audio.srcObject = new MediaStream([ev.track]); audio.play(); };
    await pc.setLocalDescription(await pc.createOffer());
    if (pc.iceGatheringState !== 'complete') await new Promise(resolve => {
      pc.onicegatheringstatechange = () => { if (pc.iceGatheringState === 'complete') resolve(); };
    });
    gw.send(s, {kind: 'peer.offer', planID: plan.id, sdp: pc.localDescription.sdp});
    const answer = await gw.next(s, 'peer.answer');
    if (answer.planID !== plan.id) throw new Error('answer for plan ' + answer.planID);
    await pc.setRemoteDescription({type: 'answer', sdp: rewrite(answer.sdp)});
    return {pc, plan, channels, audio, answer: answer.sdp};
  },
  // playback sends peer.playback with pc's inbound-rtp audio counters, as a
  // client does every 100 ms, and returns them; it sends nothing before the
  // first inbound audio.
  async playback(s, pc, planID, audible = true) {
    const r = [...(await pc.getStats()).values()].find(r => r.type === 'inbound-rtp' && r.kind === 'audio');
    if (!r) return null;
    const keys = ['jitterBufferEmittedCount', 'removedSamplesForAcceleration', 'insertedSamplesForDeceleration',
      'concealedSamples', 'totalSamplesReceived', 'totalAudioEnergy', 'totalSamplesDuration'];
    const counters = Object.fromEntries(keys.filter(k => k in r).map(k => [k, r[k]]));
    gw.send(s, {kind: 'peer.playback', planID, ...counters, audible});
    return counters;
  },
  async outbound(pc) {
    const r = [...(await pc.getStats()).values()].find(r => r.type === 'outbound-rtp' && r.kind === 'audio');
    if (!r) throw new Error('No outbound audio stats');
    return r;
  },
  async inbound(pc) {
    const r = [...(await pc.getStats()).values()].find(r => r.type === 'inbound-rtp' && r.kind === 'audio');
    return r ? r.bytesReceived : 0;
  },
};
`

// browserTextResume answers a user message before and after resume, and
// checks that the replaced resume token no longer works.
const browserTextResume = `(async () => {
  const s = await gw.session('text');
  gw.send(s, {kind: 'session.setup', voice: {name: '', language: 'en-US'}});
  const ready = await gw.next(s, 'session.ready');
  const replies = [];
  gw.send(s, {kind: 'user.message', text: 'hi'});
  replies.push((await gw.next(s, 'assistant.text.delta')).text);
  await gw.next(s, 'turn.status');
  const sent = s.sent;
  const resumed = await gw.resume(s, ready.resumeToken);
  gw.send(s, {kind: 'user.message', text: 'again'});
  replies.push((await gw.next(s, 'assistant.text.delta')).text);
  const stale = {transport: 'text', received: 0, sent: 0, queue: [], ws: null};
  await gw.open(stale);
  stale.ws.send(JSON.stringify({kind: 'session.resume', resumeToken: ready.resumeToken, received: 0}));
  const rejection = await gw.next(stale, 'error');
  s.ws.close(1000);
  return {replies, resumed: resumed.received, sent, staleRejected: rejection.message === 'session cannot resume'};
})()`

// browserMediaResume negotiates gateway media, enables the microphone at
// session.ready, and resumes the control WebSocket while audio flows.
const browserMediaResume = `(async () => {
  const ac = new AudioContext({sampleRate: 48000});
  const source = ac.createOscillator();
  const dest = ac.createMediaStreamDestination();
  dest.channelCount = 1;
  source.connect(dest);
  source.start();
  await ac.resume();
  const track = dest.stream.getAudioTracks()[0];
  track.enabled = false;
  try {
    const s = await gw.session('webrtc');
    gw.send(s, {kind: 'session.setup', voice: {name: 'local', language: 'en'}});
    const {pc} = await gw.media(s, track);
    const ready = await gw.next(s, 'session.ready');
    track.enabled = true;
    async function received(ms) {
      const start = await gw.inbound(pc); await gw.sleep(ms); return (await gw.inbound(pc)) - start;
    }
    await gw.sleep(500);
    const before = await received(1000);
    await gw.resume(s, ready.resumeToken);
    const after = await received(1000);
    let plans = 1;
    for (const msg of s.queue) if (msg.kind === 'peer.plan') plans++;
    const state = pc.connectionState;
    s.ws.close(1000);
    pc.close();
    return {before, after, state, plans};
  } finally {
    source.stop(); await ac.close();
  }
})()`

// awaitAll waits until every channel is closed, and reports whether that came
// before ctx ended.
func awaitAll(ctx context.Context, channels ...<-chan struct{}) bool {
	for _, ch := range channels {
		select {
		case <-ch:
		case <-ctx.Done():
			return false
		}
	}
	return true
}

// browserProviderPlayback opens a provider media plan the way a client does:
// it creates the plan's data channels, plays the remote audio, and reports
// receiver stats every 100 ms until the gateway ends the speech they show.
const browserProviderPlayback = `(async () => {
  const ac = new AudioContext({sampleRate: 48000});
  const track = ac.createMediaStreamDestination().stream.getAudioTracks()[0];
  track.enabled = false;
  const s = await gw.session('webrtc');
  gw.send(s, {kind: 'session.setup', voice: {name: '', language: 'en-US'}});
  const {pc, plan, channels} = await gw.media(s, track, {remote: 'provider'});
  await gw.next(s, 'session.ready');
  track.enabled = true;
  const events = [];
  let reports = 0, last = {};
  try {
    for (const deadline = Date.now() + 20000; events.length < 2 && Date.now() < deadline; await gw.sleep(100)) {
      const counters = await gw.playback(s, pc, plan.id);
      if (counters) { last = counters; reports++; }
      for (const msg of s.queue.splice(0)) {
        if (msg.kind === 'error') throw new Error(msg.message);
        if (msg.kind === 'speech.started' || msg.kind === 'speech.ended') events.push(msg.kind);
      }
    }
  } finally {
    s.ws.close(1000);
    pc.close();
    await ac.close();
  }
  return {channels, events, reports, last};
})()`

// browserProviderRelay opens a provider media plan whose channel the page
// relays, answers the tool call the provider makes through it, answers the
// replacement plan the provider's reconnection causes, and returns once the
// provider's transcript arrives over the new connection.
const browserProviderRelay = `(async () => {
  const ac = new AudioContext({sampleRate: 48000});
  const track = ac.createMediaStreamDestination().stream.getAudioTracks()[0];
  track.enabled = false;
  const s = await gw.session('webrtc');
  gw.send(s, {kind: 'session.setup', voice: {name: '', language: 'en-US'}, tools: [{
    name: 'lookup', description: 'Looks up a fact.', parameters: {type: 'object'},
  }]});
  const plans = [];
  try {
    const first = await gw.media(s, track, {remote: 'provider'});
    plans.push(first.plan);
    await gw.next(s, 'session.ready');
    track.enabled = true;
    const call = await gw.next(s, 'tool.call');
    gw.send(s, {kind: 'tool.result', id: call.id, name: call.name, result: {answer: 42}});
    plans.push((await gw.media(s, track, {remote: 'provider'})).plan);
    const delta = await gw.next(s, 'transcript.delta');
    return {plans, call: call.name, transcript: delta.text};
  } finally {
    s.ws.close(1000);
    if (s.pc) s.pc.close();
    await ac.close();
  }
})()`

// browserMaxPlaybackRateMeasurement sends white noise, which needs every bit the
// encoder allows, and returns the Opus payload bytes sent over 1.5 seconds
// without and with the gateway's maxplaybackrate.
const browserMaxPlaybackRateMeasurement = `(async () => {
  async function run(capped) {
    const ac = new AudioContext({sampleRate: 48000});
    const noise = ac.createBuffer(1, 48000, 48000);
    const samples = noise.getChannelData(0);
    for (let i = 0; i < samples.length; i++) samples[i] = (Math.random() * 2 - 1) * 0.3;
    const source = ac.createBufferSource();
    source.buffer = noise;
    source.loop = true;
    const dest = ac.createMediaStreamDestination();
    dest.channelCount = 1;
    source.connect(dest);
    let pc = null;
    try {
      source.start();
      await ac.resume();
      const s = await gw.session('webrtc');
      gw.send(s, {kind: 'session.setup', voice: {name: 'local', language: 'en'}});
      // The uncapped control drops the preference from the gateway's answer.
      ({pc} = await gw.media(s, dest.stream.getAudioTracks()[0], {rewrite: sdp => capped ? sdp : sdp.replace(/;?maxplaybackrate=\d+/, '')}));
      await gw.next(s, 'session.ready');
      await gw.sleep(500);
      const start = (await gw.outbound(pc)).bytesSent;
      await gw.sleep(1500);
      const bytes = (await gw.outbound(pc)).bytesSent - start;
      s.ws.close(1000);
      return bytes;
    } finally {
      pc?.close(); source.stop(); await ac.close();
    }
  }
  return [await run(false), await run(true)];
})()`

type browserDTXResult struct {
	Speech  browserDTXCount `json:"speech"`
	Quiet   browserDTXCount `json:"quiet"`
	Resumed browserDTXCount `json:"resumed"`
}

type browserDTXCount struct {
	Packets uint64 `json:"packets"`
	Bytes   uint64 `json:"bytes"`
}

func TestIntegrationDTXBrowser(t *testing.T) {
	t.Parallel()
	c := newDTXBrowser(t.Context(), t)
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, _, err := c.ws.Read(ctx); !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled DevTools read: %v", err)
	}
}

// dtxBrowser owns an isolated Chromium process and its synchronous DevTools connection.
type dtxBrowser struct {
	t       *testing.T
	ctx     context.Context
	cmd     *exec.Cmd
	ws      *websocket.Conn
	addr    string
	session string
	id      int
	loaded  bool
	wg      sync.WaitGroup
	exited  chan struct{}
	exitErr error
}

func newDTXBrowser(ctx context.Context, t *testing.T, hosts ...string) *dtxBrowser {
	exe := os.Getenv("CHROME_BIN")
	if exe == "" {
		var err error
		exe, err = exec.LookPath("chromium")
		if err != nil {
			t.Skip("Chromium is not installed; set CHROME_BIN or run this test on a browser-equipped host")
		}
	}
	t.Logf("browser executable: %s", exe)
	dir := t.TempDir()
	// Cleanup owns shutdown; test cancellation must not kill Chromium before its children exit.
	// The resolver rule fails every name lookup but hosts, so Chromium's update,
	// variations, and sign-in fetches cannot leave the host; only the loopback
	// gateway and hosts stay reachable.
	rules := make([]string, 0, 2+2*len(hosts))
	rules = append(rules, "MAP * ~NOTFOUND", "EXCLUDE 127.0.0.1")
	for _, host := range hosts {
		// Chromium looks up a TURN server over UDP by its absolute name.
		rules = append(rules, "EXCLUDE "+host, "EXCLUDE "+host+".")
	}
	cmd := exec.CommandContext(context.WithoutCancel(ctx), exe, "--headless", "--no-sandbox", "--disable-gpu", //nolint:gosec // Test executable from CHROME_BIN or LookPath, with fixed flags and a test-owned profile.
		"--disable-background-networking", "--host-resolver-rules="+strings.Join(rules, ", "),
		"--autoplay-policy=no-user-gesture-required", "--remote-debugging-port=0", "--user-data-dir="+dir, "about:blank")
	cmd.Stderr = os.Stderr
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	c := &dtxBrowser{t: t, ctx: ctx, cmd: cmd, exited: make(chan struct{})}
	c.wg.Go(func() { c.exitErr = cmd.Wait(); close(c.exited) })
	t.Cleanup(c.close)
	for c.addr == "" {
		data, err := os.ReadFile(filepath.Join(dir, "DevToolsActivePort")) //nolint:gosec // Chromium writes this fixed filename inside the test-owned temporary profile.
		if err != nil && !errors.Is(err, os.ErrNotExist) {
			t.Fatal(err)
		}
		if lines := strings.Fields(string(data)); len(lines) == 2 {
			c.addr = "ws://127.0.0.1:" + lines[0] + lines[1]
			break
		}
		select {
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		case <-c.exited:
			t.Fatalf("Chromium exited before opening DevTools: %v", c.exitErr)
		case <-time.After(20 * time.Millisecond):
		}
	}
	ws, res, err := websocket.Dial(ctx, c.addr, nil)
	if res != nil && res.Body != nil {
		if err := res.Body.Close(); err != nil {
			t.Error(err)
		}
	}
	if err != nil {
		t.Fatal(err)
	}
	c.ws = ws
	ws.SetReadLimit(1 << 20)
	var dst struct {
		TargetID string `json:"targetId"`
	}
	c.call("Target.createTarget", map[string]string{"url": "about:blank"}, "", &dst)
	var att struct {
		SessionID string `json:"sessionId"`
	}
	c.call("Target.attachToTarget", map[string]any{"targetId": dst.TargetID, "flatten": true}, "", &att)
	c.session = att.SessionID
	return c
}

func (c *dtxBrowser) close() {
	if c.addr != "" {
		// A cancelled DevTools read closes its connection. Shutdown needs its own
		// connection and deadline so a failed measurement can still stop Chromium.
		ctx, cancel := context.WithTimeout(context.WithoutCancel(c.ctx), time.Second)
		ws, res, err := websocket.Dial(ctx, c.addr, nil)
		if res != nil && res.Body != nil {
			if err := res.Body.Close(); err != nil {
				c.t.Error(err)
			}
		}
		if err == nil {
			err = ws.Write(ctx, websocket.MessageText, []byte(`{"id":1000000,"method":"Browser.close"}`))
			if err := ws.CloseNow(); err != nil {
				c.t.Errorf("close shutdown DevTools: %v", err)
			}
		}
		cancel()
		if err != nil {
			c.t.Errorf("request Chromium shutdown: %v", err)
		}
	}
	if c.ws != nil {
		if err := c.ws.CloseNow(); err != nil {
			c.t.Errorf("close DevTools: %v", err)
		}
	}
	select {
	case <-c.exited:
		if c.exitErr != nil {
			c.t.Errorf("Chromium exit: %v", c.exitErr)
		}
	case <-time.After(5 * time.Second):
		c.t.Error("Chromium did not stop within five seconds")
		if err := c.cmd.Process.Kill(); err != nil && !errors.Is(err, os.ErrProcessDone) {
			c.t.Error(err)
		}
	}
	c.wg.Wait()
}

func (c *dtxBrowser) navigate(u string) {
	c.loaded = false
	c.call("Page.enable", nil, c.session, nil)
	c.call("Page.navigate", map[string]string{"url": u}, c.session, nil)
	for !c.loaded {
		c.call("Runtime.evaluate", map[string]string{"expression": "document.readyState"}, c.session, nil)
	}
}

func (c *dtxBrowser) call(m string, p any, sid string, v any) {
	c.id++
	data, err := json.Marshal(struct {
		ID        int    `json:"id"`
		Method    string `json:"method"`
		Params    any    `json:"params,omitempty"`
		SessionID string `json:"sessionId,omitempty"`
	}{c.id, m, p, sid})
	if err != nil {
		c.t.Fatal(err)
	}
	if err := c.ws.Write(c.ctx, websocket.MessageText, data); err != nil {
		c.t.Fatalf("DevTools %s request: %v", m, err)
	}
	for {
		_, data, err := c.ws.Read(c.ctx)
		if err != nil {
			c.t.Fatalf("DevTools %s response: %v", m, err)
		}
		var msg struct {
			ID        int            `json:"id"`
			Method    string         `json:"method"`
			SessionID string         `json:"sessionId"`
			Result    jsontext.Value `json:"result"`
			Error     jsontext.Value `json:"error"`
		}
		if err := json.Unmarshal(data, &msg); err != nil {
			c.t.Fatal(err)
		}
		if msg.Method == "Page.loadEventFired" && msg.SessionID == c.session {
			c.loaded = true
		}
		if msg.ID != c.id {
			continue
		}
		if len(msg.Error) != 0 {
			c.t.Fatalf("DevTools %s: %s", m, msg.Error)
		}
		if v != nil {
			if err := json.Unmarshal(msg.Result, v); err != nil {
				c.t.Fatal(err, string(msg.Result))
			}
		}
		return
	}
}

// browserDTXMeasurement returns the gateway's answer and the uplink of a tone,
// silence and the tone again, without and with DTX. The control drops DTX from
// the answer, which changes only the receive preference.
const browserDTXMeasurement = `(async () => {
  let answer = '';
  async function run(dtx) {
    const ac = new AudioContext({sampleRate: 48000});
    const source = ac.createOscillator();
    const gain = ac.createGain();
    const dest = ac.createMediaStreamDestination();
    dest.channelCount = 1;
    source.frequency.value = 440;
    gain.gain.value = 0.2;
    source.connect(gain).connect(dest);
    let pc = null;
    try {
      source.start();
      await ac.resume();
      const s = await gw.session('webrtc');
      gw.send(s, {kind: 'session.setup', voice: {name: 'local', language: 'en'}});
      const media = await gw.media(s, dest.stream.getAudioTracks()[0], {rewrite: sdp => dtx ? sdp : sdp.replaceAll('usedtx=1', 'usedtx=0')});
      pc = media.pc;
      answer = media.answer;
      await gw.next(s, 'session.ready');
      async function stats() {
        const r = await gw.outbound(pc);
        return {packets: r.packetsSent, bytes: r.bytesSent};
      }
      async function measure(ms) {
        const a = await stats(); await gw.sleep(ms); const b = await stats();
        return {packets: b.packets-a.packets, bytes: b.bytes-a.bytes};
      }
      await gw.sleep(300);
      const speech = await measure(600);
      gain.gain.value = 0;
      await gw.sleep(400);
      const quiet = await measure(1200);
      gain.gain.value = 0.2;
      const resumed = await measure(600);
      s.ws.close(1000);
      return {speech, quiet, resumed};
    } finally {
      pc?.close(); source.stop(); await ac.close();
    }
  }
  const runs = await Promise.all([run(false), run(true)]);
  return {answer, runs};
})()`
