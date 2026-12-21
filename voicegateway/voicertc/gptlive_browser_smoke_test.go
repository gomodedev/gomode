// Tests a real Chromium client on GPT-Live and Qwen-Audio-Live provider media with its microphone muted, billing the provider.

//go:build integration && smoke

package voicertc

import (
	"context"
	"encoding/json/jsontext"
	"fmt"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
)

// TestSmokeGPTLiveBrowserMutedMicrophone bills OpenAI for under a minute of
// GPT-Live. Clients mute by disabling the microphone track, which sends
// silence; GPT-Live advances only while audio arrives, so a typed request must
// still get a spoken answer and a tool call.
//
//nolint:paralleltest // Smoke tests call live providers one at a time to stay within rate limits and keep timings uncontended.
func TestSmokeGPTLiveBrowserMutedMicrophone(t *testing.T) {
	smokeBrowserMutedMicrophone(t, "OPENAI_API_KEY", "openai", "gpt-live-1.2", 0)
}

// TestSmokeQwenLiveBrowserMutedMicrophone bills Alibaba for under a minute of
// Qwen-Audio-Live.
//
//nolint:paralleltest // Smoke tests call live providers one at a time to stay within rate limits and keep timings uncontended.
func TestSmokeQwenLiveBrowserMutedMicrophone(t *testing.T) {
	// With a silent microphone, the model was observed to answer a first text
	// sent 5 s after the media connected, and to ignore earlier and later ones.
	smokeBrowserMutedMicrophone(t, "DASHSCOPE_API_KEY_INTL", "alibaba", "qwen-audio-3.1-live", 5*time.Second)
}

func smokeBrowserMutedMicrophone(t *testing.T, keyName, provider, model string, wait time.Duration) {
	if os.Getenv(keyName) == "" {
		t.Skip(keyName + " required")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 90*time.Second)
	t.Cleanup(cancel)
	backend := &realtimeBridgeBackend{log: testlog.New(t), provider: provider, model: model, peerMedia: true}
	srv := newBrowserGateway(t, newTestBridge(ctx, t, backend))
	c := newDTXBrowser(ctx, t)
	c.navigate(srv.URL)
	var res struct {
		Result struct {
			Value struct {
				Events     []string `json:"events"`
				Transcript string   `json:"transcript"`
				Sent       int      `json:"sent"`
			} `json:"value"`
		} `json:"result"`
		ExceptionDetails jsontext.Value `json:"exceptionDetails"`
	}
	c.call("Runtime.evaluate", map[string]any{
		"expression": browserGatewayClient + fmt.Sprintf(browserMutedProviderSession, wait.Milliseconds()), "awaitPromise": true, "returnByValue": true,
	}, c.session, &res)
	v := res.Result.Value
	if len(res.ExceptionDetails) != 0 {
		t.Fatalf("browser session failed: %s", res.ExceptionDetails)
	}
	t.Logf("events %q, transcript %q, %d microphone packets sent", v.Events, v.Transcript, v.Sent)
	for _, want := range []string{"tool.call", "speech.started", "speech.ended"} {
		if !slices.Contains(v.Events, want) {
			t.Errorf("events = %q, want %s", v.Events, want)
		}
	}
	if v.Sent == 0 {
		t.Error("the muted microphone sent no packets")
	}
	if !strings.Contains(strings.ToLower(v.Transcript), "pineapple") {
		t.Errorf("transcript = %q, want the tool's word", v.Transcript)
	}
}

// browserMutedProviderSession opens a provider plan with a muted microphone,
// waits the given milliseconds, asks by text for a tool, answers it, and reports playback until the spoken
// answer ends.
const browserMutedProviderSession = `(async () => {
  // A running source keeps the track producing frames, as a microphone does;
  // the track stays disabled, as a muted client's is.
  const ac = new AudioContext({sampleRate: 48000});
  const source = new ConstantSourceNode(ac, {offset: 0});
  const dest = ac.createMediaStreamDestination();
  source.connect(dest);
  source.start();
  await ac.resume();
  const track = dest.stream.getAudioTracks()[0];
  track.enabled = false;
  const s = await gw.session('webrtc');
  gw.send(s, {kind: 'session.setup', voice: {name: '', language: 'en-US'}, tools: [{
    name: 'get_secret_word', description: "Returns today's secret word.", parameters: {type: 'object', properties: {}},
  }]});
  const {pc, plan} = await gw.media(s, track, {remote: 'provider'});
  await gw.next(s, 'session.ready');
  await gw.sleep(%d);
  gw.send(s, {kind: 'user.message', text: 'Call get_secret_word now, then say the secret word out loud.'});
  const events = [];
  let transcript = '', sent = 0, answered = false;
  try {
    for (const deadline = Date.now() + 60000; !answered && Date.now() < deadline; await gw.sleep(100)) {
      await gw.playback(s, pc, plan.id);
      for (const msg of s.queue.splice(0)) {
        if (msg.kind === 'error') throw new Error(msg.message);
        if (msg.kind === 'tool.call') {
          events.push(msg.kind);
          gw.send(s, {kind: 'tool.result', id: msg.id, name: msg.name, result: {word: 'pineapple'}});
        }
        if (msg.kind === 'speech.started' || msg.kind === 'speech.ended') events.push(msg.kind);
        // The model may speak, and stop, before it calls the tool.
        if (msg.kind === 'speech.ended' && /pineapple/i.test(transcript)) answered = true;
        if (msg.kind === 'transcript.delta' && msg.speaker === 'assistant') transcript += msg.text;
      }
    }
    sent = (await gw.outbound(pc)).packetsSent;
  } finally {
    s.ws.close(1000);
    pc.close();
    source.stop();
    await ac.close();
  }
  return {events, transcript, sent};
})()`
