// Real Qwen-Audio-Live session with provider media: Alibaba takes context, is muted by turn.cancel, is interrupted over the client's peer by a spoken request, calls a tool, and reports its usage at close.

//go:build smoke

package voicertc

import (
	"context"
	"encoding/json/v2"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// TestSmokeQwenLiveProviderMedia bills Alibaba for about a minute of
// Qwen-Audio-Live.
//
//nolint:paralleltest // Smoke tests call live providers one at a time to stay within rate limits and keep timings uncontended.
func TestSmokeQwenLiveProviderMedia(t *testing.T) {
	if os.Getenv("DASHSCOPE_API_KEY_INTL") == "" {
		t.Skip("DASHSCOPE_API_KEY_INTL required")
	}
	speech, err := smokeSpeech()
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Minute)
	t.Cleanup(cancel)
	backend := &realtimeBridgeBackend{log: testlog.New(t), provider: "alibaba", model: "qwen-audio-3.1-live", peerMedia: true}
	bridge := newTestBridge(ctx, t, backend)
	conn := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC}))
	mic, stopReports := openSmokeProviderMedia(ctx, t, conn, &voicev3.ToolDeclaration{
		Name: "lookup_code", Description: "Look up the current access code.", Parameters: []byte(`{"type":"object","properties":{}}`),
	})
	start := time.Now()
	var seconds float64
	var transcript strings.Builder
	calls := 0
	received := make(chan []byte, 64)
	readErr := make(chan error, 1)
	go func() {
		for {
			_, data, err := conn.Read(ctx)
			if err != nil {
				readErr <- err
				close(received)
				return
			}
			received <- data
		}
	}()
	// handle logs a message, accumulates its usage and transcript, and answers
	// a tool call.
	handle := func(data []byte) voicev3.MessageKind {
		var env voicev3.MessageEnvelope
		if err := json.Unmarshal(data, &env); err != nil {
			t.Fatal(err)
		}
		switch env.Kind {
		case voicev3.MessageKindError:
			t.Fatalf("gateway error: %s", data)
		case voicev3.MessageKindToolCall:
			var call voicev3.ToolCall
			if err := json.Unmarshal(data, &call); err != nil {
				t.Fatal(err)
			}
			calls++
			writeMessage(t, ctx, conn, voicev3.ToolResult{
				Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: []byte(`{"code":"violet seven"}`),
			})
		case voicev3.MessageKindSessionUsage:
			var usage voicev3.SessionUsage
			if err := json.Unmarshal(data, &usage); err != nil {
				t.Fatal(err)
			}
			if usage.Totals.SessionSeconds != nil {
				seconds = *usage.Totals.SessionSeconds
			}
		case voicev3.MessageKindTranscriptDelta:
			var d voicev3.TranscriptDelta
			if err := json.Unmarshal(data, &d); err != nil {
				t.Fatal(err)
			}
			if d.Speaker == voicev3.SpeakerAssistant {
				transcript.WriteString(d.Text)
				return env.Kind
			}
		case voicev3.MessageKindAssistantTextDelta:
			return env.Kind
		default:
			// The caller decides on turn and speech messages.
		}
		t.Logf("%s: %s", smokeElapsed(start), data)
		return env.Kind
	}
	next := func() voicev3.MessageKind {
		data, ok := <-received
		if !ok {
			t.Fatalf("transcript %q: %v", transcript.String(), <-readErr)
		}
		return handle(data)
	}
	// spoken waits for the end of a reply that says want, and returns the
	// transcript since the previous one.
	spoken := func(want string) string {
		for ended := false; !ended || !strings.Contains(strings.ToLower(transcript.String()), want); {
			ended = next() == voicev3.MessageKindSpeechEnded
		}
		said := transcript.String()
		t.Logf("%s: transcript %q", smokeElapsed(start), said)
		transcript.Reset()
		return said
	}

	// Alibaba has no passive context; the session asks the model not to answer
	// it, which is likely, not certain.
	writeMessage(t, ctx, conn, voicev3.ContextUpdate{Kind: voicev3.MessageKindContextUpdate, Context: voicev3.Context{Text: "The user is called Zork."}})
	for quiet := time.After(5 * time.Second); quiet != nil; {
		select {
		case data := <-received:
			handle(data)
		case <-quiet:
			quiet = nil
		}
	}
	if transcript.Len() != 0 {
		t.Errorf("the model answered the context: %q", transcript.String())
		transcript.Reset()
	}

	// The model may ignore typed text. It was observed to answer a first text
	// sent 5 s after the media connected, and later ones until the first spoken
	// turn.
	writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "What is my name?"})
	spoken("zork")

	// count makes the model speak a long reply, up to some 5 s of it.
	count := func() {
		writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Count out loud from one to eighty, saying every number."})
		for started := false; !started || transcript.Len() < 40; {
			started = next() == voicev3.MessageKindSpeechStarted || started
		}
	}
	// turn.cancel mutes the reply, which goes on at Alibaba until the next
	// message replaces it.
	count()
	t.Logf("%s: canceling after transcript %q", smokeElapsed(start), transcript.String())
	transcript.Reset()
	writeMessage(t, ctx, conn, voicev3.TurnCancel{Kind: voicev3.MessageKindTurnCancel})
	writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Stop counting. Say only the word banana."})
	muted, interrupted := false, false
	for unmuted := false; !unmuted; {
		data, ok := <-received
		if !ok {
			t.Fatalf("transcript %q: %v", transcript.String(), <-readErr)
		}
		switch handle(data) {
		case voicev3.MessageKindPeerOutput:
			var output voicev3.PeerOutput
			if err := json.Unmarshal(data, &output); err != nil {
				t.Fatal(err)
			}
			muted = muted || output.Muted
			unmuted = !output.Muted
		case voicev3.MessageKindInterrupted:
			interrupted = true
		default:
		}
	}
	if !muted || !interrupted {
		t.Errorf("turn.cancel: muted %t, interrupted %t", muted, interrupted)
	}
	t.Logf("%s: unmuted, transcript since the cancel %q", smokeElapsed(start), transcript.String())
	transcript.Reset()
	writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Say only the word pineapple."})
	spoken("pineapple")

	// Speech over a reply replaces it: the model hears the request, calls the
	// tool and speaks its result.
	count()
	t.Logf("%s: interrupting after transcript %q", smokeElapsed(start), transcript.String())
	mic.say(speech)
	// The transcript spells numbers as words or digits.
	if said := strings.ToLower(spoken("violet")); strings.Contains(said, "eighty") || strings.Contains(said, "80") {
		t.Errorf("the reply reached its end despite the speech over it: %q", said)
	}
	if calls != 1 {
		t.Errorf("%d tool calls, want 1", calls)
	}
	stopReports()

	// session.close ends the billing; its last usage precedes the normal close.
	before := seconds
	writeMessage(t, ctx, conn, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
	for data := range received {
		handle(data)
	}
	if err := <-readErr; websocket.CloseStatus(err) != websocket.StatusNormalClosure {
		t.Fatal(err)
	}
	t.Logf("%s: %g s billed, %g s before session.close", smokeElapsed(start), seconds, before)
	if seconds <= before {
		t.Errorf("session.close reported no usage after %g s", before)
	}
}
