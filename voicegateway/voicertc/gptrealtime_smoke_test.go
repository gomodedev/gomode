// Real gpt-realtime session with provider media: OpenAI speaks over the client's peer, calls a tool, and drops the reply that turn.cancel stops.

//go:build smoke

package voicertc

import (
	"context"
	"encoding/json/v2"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// TestSmokeGPTRealtimeProviderMedia bills OpenAI for under a minute of
// gpt-realtime-2.1-mini.
//
//nolint:paralleltest // Smoke tests call live providers one at a time to stay within rate limits and keep timings uncontended.
func TestSmokeGPTRealtimeProviderMedia(t *testing.T) {
	if os.Getenv("OPENAI_API_KEY") == "" {
		t.Skip("OPENAI_API_KEY required")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Minute)
	t.Cleanup(cancel)
	backend := &realtimeBridgeBackend{log: testlog.New(t), provider: "openai", model: "gpt-realtime-2.1-mini", effort: "low", peerMedia: true}
	bridge := newTestBridge(ctx, t, backend)
	conn := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC}))
	_, stopReports := openSmokeProviderMedia(ctx, t, conn, &smokeSecretWord)
	start := time.Now()
	var outputTokens int64
	var transcript strings.Builder
	// next returns the next message, after it logged it, accumulated its
	// usage and transcript, and answered a tool call.
	next := func() voicev3.MessageKind {
		_, data, err := conn.Read(ctx)
		if err != nil {
			t.Fatalf("transcript %q: %v", transcript.String(), err)
		}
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
			writeMessage(t, ctx, conn, voicev3.ToolResult{
				Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: []byte(`{"word":"pineapple"}`),
			})
		case voicev3.MessageKindSessionUsage:
			var usage voicev3.SessionUsage
			if err := json.Unmarshal(data, &usage); err != nil {
				t.Fatal(err)
			}
			if usage.Totals.OutputTokens != nil {
				outputTokens = *usage.Totals.OutputTokens
			}
		case voicev3.MessageKindTranscriptDelta:
			var d voicev3.TranscriptDelta
			if err := json.Unmarshal(data, &d); err != nil {
				t.Fatal(err)
			}
			if d.Speaker == voicev3.SpeakerAssistant {
				transcript.WriteString(d.Text)
			}
			return env.Kind
		default:
			// The caller decides on turn and speech messages.
		}
		t.Logf("%s: %s", smokeElapsed(start), data)
		return env.Kind
	}

	// The model calls the tool over the sideband and speaks its result over
	// the client's peer.
	writeMessage(t, ctx, conn, voicev3.UserMessage{
		Kind: voicev3.MessageKindUserMessage, Text: "Call get_secret_word now, then say the secret word out loud.",
	})
	called := false
	for ended := false; !called || !ended || !strings.Contains(strings.ToLower(transcript.String()), "pineapple"); {
		kind := next()
		called = called || kind == voicev3.MessageKindToolCall
		ended = ended || kind == voicev3.MessageKindSpeechEnded
	}
	t.Logf("%s: transcript %q", smokeElapsed(start), transcript.String())

	// turn.cancel stops a long reply at OpenAI. Cancel once OpenAI generated
	// 100 bytes of transcript, which is at most half of the count in words or
	// digits, and the client hears its start, and send the next message at once:
	// its reply is heard, and nothing mutes the client.
	transcript.Reset()
	writeMessage(t, ctx, conn, voicev3.UserMessage{
		Kind: voicev3.MessageKindUserMessage, Text: "Count out loud from one to eighty, saying every number.",
	})
	for started := false; !started || transcript.Len() < 100; {
		kind := next()
		started = started || kind == voicev3.MessageKindSpeechStarted
		if kind == voicev3.MessageKindSpeechEnded {
			t.Fatalf("the reply ended before the cancel: %q", transcript.String())
		}
	}
	t.Logf("%s: canceling after transcript %q", smokeElapsed(start), transcript.String())
	canceled := time.Now()
	writeMessage(t, ctx, conn, voicev3.TurnCancel{Kind: voicev3.MessageKindTurnCancel})
	writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Say only the word banana."})
	transcript.Reset()
	var events []voicev3.MessageKind
	for !slices.Contains(events, voicev3.MessageKindSpeechStarted) || events[len(events)-1] != voicev3.MessageKindSpeechEnded {
		kind := next()
		switch kind {
		case voicev3.MessageKindInterrupted, voicev3.MessageKindPeerOutput, voicev3.MessageKindSpeechStarted, voicev3.MessageKindSpeechEnded:
			t.Logf("%s after the cancel: %s", smokeElapsed(canceled), kind)
			events = append(events, kind)
		default:
		}
	}
	if want := []voicev3.MessageKind{voicev3.MessageKindSpeechEnded, voicev3.MessageKindInterrupted, voicev3.MessageKindSpeechStarted, voicev3.MessageKindSpeechEnded}; !slices.Equal(events, want) {
		t.Errorf("after the cancel: %q, want %q", events, want)
	}
	if !strings.Contains(strings.ToLower(transcript.String()), "banana") {
		t.Errorf("reply after the cancel: %q", transcript.String())
	}

	// A cancel with no reply to stop is harmless.
	writeMessage(t, ctx, conn, voicev3.TurnCancel{Kind: voicev3.MessageKindTurnCancel})
	t.Logf("%s: transcript %q, %d output tokens", smokeElapsed(start), transcript.String(), outputTokens)
	if outputTokens == 0 {
		t.Error("the session reported no output tokens")
	}
	stopReports()
	writeMessage(t, ctx, conn, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
	for {
		if _, _, err := conn.Read(ctx); err != nil {
			if websocket.CloseStatus(err) != websocket.StatusNormalClosure {
				t.Fatal(err)
			}
			return
		}
	}
}
