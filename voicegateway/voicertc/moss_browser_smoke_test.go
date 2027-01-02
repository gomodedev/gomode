// Real MOSS-Live sessions with provider media in Chromium: a long reply, a tool call, a spoken interruption, and a muted output, billing MOSS.

//go:build integration && smoke

package voicertc

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"fmt"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
)

// mossTURNHost serves the TURN relays of MOSS's grants, checked 2026-12-21.
const mossTURNHost = "moss-live-turn.moss.cn"

// mossLongReply is the least audio of a reply that proves playback: MOSS sends
// about 1.8 s past what the client reported, and ends the reply 15 s after the
// reports stop.
const mossLongReply = 20 * time.Second

// TestSmokeMOSSBrowserProviderMedia bills MOSS for about four minutes of
// moss-live-1.1. A failure logs each second of the connection, which tells a
// bad network path from a defect.
//
//nolint:paralleltest // MOSS limits the account's concurrent sessions.
func TestSmokeMOSSBrowserProviderMedia(t *testing.T) {
	if os.Getenv("MOSS_API_KEY") == "" {
		t.Skip("MOSS_API_KEY required")
	}
	t.Run("long reply", func(t *testing.T) {
		b := openMOSSBrowser(t)
		b.longReply()
		// The audio ends the speech a second after the reply.
		b.await("speech.ended", func(s *mossBrowserState) bool { return strings.HasSuffix(s.Speech, "started ended") })
	})
	t.Run("tool and interruption", func(t *testing.T) {
		b := openMOSSBrowser(t)
		b.say()
		b.await("the spoken tool result", func(s *mossBrowserState) bool {
			return s.Calls == 1 && len(s.Ends) == 1 && strings.Contains(strings.ToLower(s.Text), "violet")
		})
		b.ask("Count out loud from one to sixty, without stopping.")
		// The transcript spells numbers as words or digits.
		before := b.await("the count", func(s *mossBrowserState) bool {
			text := strings.ToLower(s.Text)
			return strings.Contains(text, "six") || strings.Contains(text, "6")
		})
		start := time.Now()
		b.say()
		s := b.await("the interruption", func(s *mossBrowserState) bool { return s.Interrupted > before.Interrupted && len(s.Stops) == 1 })
		// MOSS hears the clip's first words before it stops, then waits at most
		// 15 s for reports.
		if d := time.Since(start); s.Stops[0].Reason != "barge-in" || d > 10*time.Second {
			t.Fatalf("interrupted after %s: %+v", d, s.Stops)
		}
		// The model may announce "one to sixty" first.
		heard := strings.ToLower(s.Stops[0].Text)
		if !strings.Contains(heard, "one") && !strings.Contains(heard, "1") || strings.Contains(heard, "fifty") || strings.Contains(heard, "50") {
			t.Fatalf("MOSS confirmed %q", heard)
		}
		// The conversation goes on: MOSS answers what interrupted it, from
		// memory or with another call.
		s = b.await("the next reply", func(s *mossBrowserState) bool { return len(s.Ends) == 2 })
		if s.Ends[1].Status != "completed" || !strings.Contains(strings.ToLower(s.Ends[1].Text), "violet") {
			t.Fatalf("next reply %+v", s.Ends[1])
		}
	})
	t.Run("muted output", func(t *testing.T) {
		b := openMOSSBrowser(t)
		b.eval("live.audio.muted = true", nil)
		for range 2 {
			if s := b.longReply(); s.Speech != "" || !s.Muted {
				t.Fatalf("the client heard speech %q, muted %t", s.Speech, s.Muted)
			}
		}
	})
}

// mossBrowser is one session of a Chromium page with MOSS.
type mossBrowser struct {
	*dtxBrowser

	// net describes the latest seconds of the connection.
	net []string
}

// openMOSSBrowser opens the page, connects it to MOSS and waits for
// session.ready.
func openMOSSBrowser(t *testing.T) *mossBrowser {
	ctx, cancel := context.WithTimeout(t.Context(), 9*time.Minute)
	t.Cleanup(cancel)
	backend := &realtimeBridgeBackend{log: testlog.New(t), provider: "moss", model: "moss-live-1.1", peerMedia: true}
	srv := newBrowserGateway(t, newTestBridge(ctx, t, backend))
	b := &mossBrowser{dtxBrowser: newDTXBrowser(ctx, t, mossTURNHost)}
	t.Cleanup(func() {
		if t.Failed() {
			t.Logf("connection:\n%s", strings.Join(b.net, "\n"))
		}
	})
	b.navigate(srv.URL)
	b.eval(browserGatewayClient+browserMOSSClient, nil)
	var refusal string
	for range 12 {
		b.eval("live.open().then(() => '', err => err.message)", &refusal)
		if refusal == "" {
			return b
		}
		if !strings.Contains(refusal, "too many concurrent MOSS connections") {
			break
		}
		// MOSS can count a closed connection for minutes.
		t.Logf("not a playback failure: %s", refusal)
		select {
		case <-time.After(15 * time.Second):
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
	}
	t.Fatalf("no session: %s", refusal)
	return nil
}

// eval evaluates a JavaScript expression in the page and decodes its value
// into v, unless nil.
func (b *mossBrowser) eval(expr string, v any) {
	var res struct {
		Result struct {
			Value jsontext.Value `json:"value"`
		} `json:"result"`
		ExceptionDetails jsontext.Value `json:"exceptionDetails"`
	}
	b.call("Runtime.evaluate", map[string]any{"expression": expr, "awaitPromise": true, "returnByValue": true}, b.session, &res)
	if len(res.ExceptionDetails) != 0 {
		b.t.Fatalf("page: %s", res.ExceptionDetails)
	}
	if v != nil {
		if err := json.Unmarshal(res.Result.Value, v); err != nil {
			b.t.Fatal(err)
		}
	}
}

// ask types a request.
func (b *mossBrowser) ask(text string) {
	b.eval(fmt.Sprintf("live.ask(%q)", text), nil)
}

// say speaks a request for the access code into the page's microphone.
func (b *mossBrowser) say() {
	speech, err := smokeSpeech()
	if err != nil {
		b.t.Fatal(err)
	}
	var buf bytes.Buffer
	if err := binary.Write(&buf, binary.LittleEndian, speech); err != nil {
		b.t.Fatal(err)
	}
	b.eval(fmt.Sprintf("live.say(%q)", base64.StdEncoding.EncodeToString(buf.Bytes())), nil)
}

// longReply asks for a reply of at least [mossLongReply] and checks that the
// page plays all of it. The model may complete a reply early, which says nothing
// about playback: longReply then asks again.
func (b *mossBrowser) longReply() *mossBrowserState {
	var before mossBrowserState
	b.eval("live.state()", &before)
	for n := len(before.Ends); n < len(before.Ends)+3; n++ {
		b.ask("Count out loud from one to sixty, without stopping.")
		s := b.await("the end of the reply", func(s *mossBrowserState) bool { return len(s.Ends)+len(s.Stops) > n })
		if len(s.Stops) != 0 {
			b.t.Fatalf("playback failure: MOSS stopped the reply after %.1f s: %s", s.Stops[0].Played, s.Stops[0].Reason)
		}
		r := &s.Ends[n]
		if r.Status != "completed" || r.Played < r.Audio {
			b.t.Fatalf("playback failure: MOSS ended the reply as %q once the page played %.1f of %.1f s", r.Status, r.Played, r.Audio)
		}
		if r.Audio >= mossLongReply.Seconds() {
			return s
		}
		b.t.Logf("not a playback failure: the model completed its reply after %.1f s, at %q", r.Audio, r.Text)
	}
	b.t.Fatalf("not a playback failure: the model completed 3 replies within %s, which prove nothing", mossLongReply)
	return nil
}

// await polls the page until done accepts its state, which it returns.
func (b *mossBrowser) await(what string, done func(*mossBrowserState) bool) *mossBrowserState {
	timeout := time.After(100 * time.Second)
	for {
		var s mossBrowserState
		b.eval("live.state()", &s)
		b.net, s.Net = s.Net, nil
		switch {
		case s.Failure != "":
			b.t.Fatalf("gateway error while waiting for %s: %s; state %+v", what, s.Failure, s)
		case done(&s):
			b.t.Logf("%s: %+v", what, s)
			return &s
		}
		select {
		case <-time.After(100 * time.Millisecond):
		case <-timeout:
			b.t.Fatalf("timed out waiting for %s; state %+v", what, s)
		}
	}
}

// mossBrowserState is what the page observed so far.
type mossBrowserState struct {
	// Failure is the gateway's error, if any.
	Failure string `json:"failure"`
	// Text is the assistant's transcript, and Speech lists the gateway's speech
	// boundaries.
	Text   string `json:"text"`
	Speech string `json:"speech"`
	// Interrupted counts the gateway's interrupted messages, and Calls its tool
	// calls.
	Interrupted int  `json:"interrupted"`
	Calls       int  `json:"calls"`
	Muted       bool `json:"muted"`
	// Ends lists MOSS's completed replies, and Stops its interrupted ones.
	Ends  []mossBrowserReply `json:"ends"`
	Stops []mossBrowserReply `json:"stops"`
	Net   []string           `json:"net"`
}

// mossBrowserReply is a reply as MOSS and the page saw it.
type mossBrowserReply struct {
	Status string `json:"status"`
	Reason string `json:"reason"`
	// Text is what MOSS counts as heard for an interrupted reply, and the
	// transcript of a completed one.
	Text string `json:"text"`
	// Audio is the seconds of speech that MOSS sent, 0 for an interrupted reply,
	// and Played those that the page played.
	Audio  float64 `json:"audio"`
	Played float64 `json:"played"`
}

// browserMOSSClient defines live, a page with a microphone that reports its
// playback every 100 ms, answers tool calls, and records what MOSS and the
// gateway say about each reply.
const browserMOSSClient = `const live = {
  text: '', speech: [], interrupted: 0, calls: 0, failure: '', ends: [], stops: [], transcript: '', played: 0, start: 0, end: 0, net: [],
  async open() {
    live.ac = new AudioContext({sampleRate: 48000});
    live.mic = live.ac.createMediaStreamDestination();
    live.mic.channelCount = 1;
    const silence = new ConstantSourceNode(live.ac, {offset: 0});
    silence.connect(live.mic);
    silence.start();
    await live.ac.resume();
    live.s = await gw.session('webrtc');
    live.s.relayed = (label, data) => {
      const {action, data: d} = JSON.parse(data);
      if (action === 'output.transcript.updated' || action === 'output.transcript.done') live.transcript = d.text;
      if (action === 'rtc.scope_start') { live.start = d.start_sample; live.end = 0; }
      if (action === 'rtc.scope_end') live.end = d.end_sample;
      if (label === 'rtc-ctl') live.net.push(live.time() + action + ' ' + Object.entries(d).filter(([k]) => k.endsWith('_sample')).join(' '));
      if (action !== 'response.ended' && action !== 'response.interrupted') return;
      if (d.status === 'aborted' && !live.end) return; // MOSS gave up a reply before it spoke.
      const played = Math.min(live.played, live.end || Infinity) - live.start;
      (action === 'response.ended' ? live.ends : live.stops).push({status: d.status, reason: d.reason, text: d.text || live.transcript,
        audio: live.end ? (live.end - live.start) / 48000 : 0, played: played / 48000});
      live.end = 0;
    };
    gw.send(live.s, {kind: 'session.setup', voice: {name: '', language: 'en-US'},
      context: {systemInstruction: 'This session tests audio, so the rule about short replies does not apply. When the user asks to count, say every number. When the user asks for the access code, call lookup_code, then say the code it returns.'},
      tools: [{name: 'lookup_code', description: 'Look up the current access code.', parameters: {type: 'object', properties: {}}}]});
    await live.connect();
    await gw.next(live.s, 'session.ready');
  },
  // connect answers the plan and starts the playback reports.
  async connect() {
    const {pc, plan, audio} = await gw.media(live.s, live.mic.stream.getAudioTracks()[0], {remote: 'provider'});
    live.audio = audio;
    setInterval(async () => {
      const r = await gw.playback(live.s, pc, plan.id, !audio.muted);
      if (r) live.played = r.jitterBufferEmittedCount + r.removedSamplesForAcceleration - r.insertedSamplesForDeceleration;
    }, 100);
    setInterval(async () => live.net.push(await live.connection(pc)), 1000);
  },
  time() { return (performance.now() / 1000).toFixed(1) + ' s: '; },
  // connection describes the network path and the playback of pc, one line.
  async connection(pc) {
    const stats = await pc.getStats();
    const find = (type, label) => [...stats.values()].find(r => r.type === type && (!label || r.label === label)) || {};
    const pair = stats.get(find('transport').selectedCandidatePairId) || {}, rx = find('inbound-rtp'), mic = find('remote-inbound-rtp');
    return live.time() + pc.iceConnectionState + ' relay=' + stats.get(pair.localCandidateId)?.relayProtocol + ' rtt=' + pair.currentRoundTripTime +
      ' checks=' + pair.responsesReceived + '/' + pair.requestsSent + ' received=' + rx.packetsReceived + ' lost=' + rx.packetsLost +
      ' micLost=' + mic.packetsLost + ' played=' + live.played + ' concealed=' + rx.concealedSamples +
      ' positions=' + find('data-channel', 'telemetry').messagesSent + ' buffered=' + live.s.relay.get('telemetry')?.bufferedAmount;
  },
  ask(text) { gw.send(live.s, {kind: 'user.message', text}); },
  say(pcm) {
    const samples = new Int16Array(Uint8Array.from(atob(pcm), c => c.charCodeAt(0)).buffer);
    const buffer = live.ac.createBuffer(1, samples.length, 48000);
    buffer.getChannelData(0).set(Float32Array.from(samples, v => v / 32768));
    const source = live.ac.createBufferSource();
    source.buffer = buffer;
    source.connect(live.mic);
    source.start();
  },
  // state handles the messages that arrived, and returns what the page saw.
  state() {
    for (const msg of live.s.queue.splice(0)) {
      if (msg.kind === 'error') live.failure = msg.message;
      if (msg.kind === 'interrupted') live.interrupted++;
      if (msg.kind === 'speech.started' || msg.kind === 'speech.ended') live.speech.push(msg.kind.slice(7));
      if (msg.kind === 'transcript.delta' && msg.speaker === 'assistant') live.text += msg.text;
      if (msg.kind === 'tool.call') {
        live.calls++;
        gw.send(live.s, {kind: 'tool.result', id: msg.id, name: msg.name, result: {code: 'violet seven'}});
      }
    }
    return {text: live.text, speech: live.speech.join(' '), interrupted: live.interrupted, calls: live.calls,
      failure: live.failure, muted: live.audio.muted, ends: live.ends, stops: live.stops, net: live.net.slice(-60)};
  },
};
`
