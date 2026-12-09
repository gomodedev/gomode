// Real Gemini Live recall across a synthetic server focus change in one gateway conversation.

//go:build smoke

package voicertc

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	"github.com/maruel/genai"
)

//nolint:paralleltest // Smoke tests call live providers one at a time to stay within rate limits and keep timings uncontended.
func TestSmokeGatewayServerFocusRecall(t *testing.T) {
	key := os.Getenv("GEMINI_API_KEY")
	if key == "" {
		t.Fatal("GEMINI_API_KEY is required for real gateway recall smoke")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 90*time.Second)
	t.Cleanup(cancel)
	sink := &realtimeEventSink{events: make(chan struct{}, 1)}
	backend := &realtimeBridgeBackend{log: testlog.New(t), provider: "gemini", apiKey: key, model: "gemini-4-live"}
	session, err := backend.connect(ctx, "synthetic-server-focus-recall", sink)
	if err != nil {
		t.Fatal(strings.ReplaceAll(err.Error(), key, "[redacted]"))
	}
	t.Cleanup(func() {
		if err := session.close(); err != nil {
			t.Error(err)
		}
	})
	send := func(message any) {
		data, marshalErr := json.Marshal(message)
		if marshalErr != nil {
			t.Fatal(marshalErr)
		}
		if sendErr := session.acceptClientMessage(ctx, data); sendErr != nil {
			t.Fatal(strings.ReplaceAll(sendErr.Error(), key, "[redacted]"))
		}
	}
	wait := func(ready bool, completedTurns int) {
		for {
			sink.mu.Lock()
			var providerError string
			for _, data := range sink.msgs {
				var message voicev2.Error
				if json.Unmarshal(data, &message) == nil && message.Kind == voicev2.MessageKindError {
					providerError = message.Message
					break
				}
			}
			sink.mu.Unlock()
			if providerError != "" {
				t.Fatal(strings.ReplaceAll(providerError, key, "[redacted]"))
			}
			if sink.wasCanceled() {
				t.Fatal("Gateway provider canceled the synthetic conversation")
			}
			if ready && sink.isReady() {
				return
			}
			if !ready {
				count := 0
				for _, kind := range sink.kinds() {
					if kind == voicev2.MessageKindSpeechEnded {
						count++
					}
				}
				if count >= completedTurns {
					return
				}
			}
			select {
			case <-ctx.Done():
				t.Fatal("Timed out waiting for unchanged Gemini Live backend")
			case <-sink.events:
			}
		}
	}
	send(voicev2.SessionSetup{Kind: voicev2.MessageKindSessionSetup,
		Voice:   voicev2.VoiceConfig{Language: "en-US"},
		Context: voicev2.Context{SystemInstruction: "Answer synthetic test questions briefly. Preserve facts across server focus changes.", Text: "Selected server: A. Servers A and B are connected."}})
	wait(true, 0)
	send(voicev2.UserMessage{Kind: voicev2.MessageKindUserMessage, Text: "On server A my code word is cedar. Repeat only that word."})
	wait(false, 1)
	first := sink.assistantText()
	if !strings.Contains(strings.ToLower(first), "cedar") {
		t.Fatalf("First synthetic turn did not establish the fact: %q", first)
	}
	send(voicev2.ContextUpdate{Kind: voicev2.MessageKindContextUpdate, Context: voicev2.Context{Text: "Selected server (focus only): B. The same conversation continues; all servers remain connected."}})
	send(voicev2.UserMessage{Kind: voicev2.MessageKindUserMessage, Text: "What code word did I give you while focused on server A? Reply with only that word."})
	wait(false, 2)
	recall := strings.TrimPrefix(sink.assistantText(), first)
	if !strings.Contains(strings.ToLower(recall), "cedar") {
		t.Fatalf("Synthetic fact was lost after switching focus: %q", recall)
	}
}

// TODO: Add voice-policy smoke cases against real Gemini Live. Unit, e2e, and emulator
// tests all passed while the policy regressed: a plain alert line got only "Okay." or
// a restated second sentence in about half of runs, and only live trials showed it.
// A throwaway harness that caught it: realtimeBridgeBackend{provider: "gemini",
// model: "gemini-4-live"} connected to a realtimeEventSink, session.setup with a
// host instruction (caic's caicVoiceSystemInstruction) and catalog context, no input
// for 10s (expect no assistant.text.delta), then a context.update with generate:true
// and "New notification: Task #2 is waiting: Fix login flake [task-123]" (expect one
// sentence naming the task). Model output varies, so assert over repeated runs, e.g.
// at least 9 of 10 pass. Results then: previous policy 11/11; flattened policy
// ~4/8; current policy with caic's instruction 10/10. Use it to A/B any change to
// voicegateway/policy/instructions.txt or a host's voice instruction.
//
//nolint:paralleltest // Smoke tests call live providers one at a time to stay within rate limits and keep timings uncontended.
func TestSmokeGeminiBridgeSession(t *testing.T) {
	// The contributed choices: the fast mode, and the thinking mode, whose tools
	// are non-blocking.
	for _, tc := range []struct {
		name   string
		effort genai.EffortLevel
	}{{"fast", genai.EffortMinimal}, {"thinking", genai.EffortLow}} {
		t.Run(tc.name+" tool continuation emits native audio", func(t *testing.T) {
			key := os.Getenv("GEMINI_API_KEY")
			if key == "" {
				t.Skip("GEMINI_API_KEY required")
			}
			ctx, cancel := context.WithTimeout(t.Context(), 60*time.Second)
			t.Cleanup(cancel)
			sink := &realtimeEventSink{events: make(chan struct{}, 1)}
			backend := &realtimeBridgeBackend{log: testlog.New(t), provider: "gemini", apiKey: key, model: "gemini-4-live", effort: tc.effort}
			session, err := backend.connect(ctx, "gateway-tools-audio", sink)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				if err := session.close(); err != nil {
					t.Error(err)
				}
			})
			for _, msg := range []any{&voicev2.SessionSetup{Kind: voicev2.MessageKindSessionSetup, Context: voicev2.Context{SystemInstruction: "When asked for the code, call lookup_code then speak the returned code briefly. Never guess."}, Tools: []voicev2.ToolDeclaration{{Name: "lookup_code", Parameters: jsontext.Value(`{"type":"object","properties":{}}`)}}}, &voicev2.UserMessage{Kind: voicev2.MessageKindUserMessage, Text: "What is the code? Use lookup_code before answering."}} {
				data, err := json.Marshal(msg)
				if err != nil {
					t.Fatal(err)
				}
				if err := session.acceptClientMessage(ctx, data); err != nil {
					t.Fatal(err)
				}
			}
			next := 0
			called := false
			for {
				sink.mu.Lock()
				messages := append([][]byte(nil), sink.msgs...)
				sink.mu.Unlock()
				for next < len(messages) {
					data := messages[next]
					next++
					var env voicev2.MessageEnvelope
					if err := json.Unmarshal(data, &env); err != nil {
						t.Fatal(err)
					}
					switch env.Kind {
					case voicev2.MessageKindError:
						t.Fatal("Gemini gateway reported a provider error")
					case voicev2.MessageKindToolCall:
						var call voicev2.ToolCall
						if err := json.Unmarshal(data, &call); err != nil {
							t.Fatal(err)
						}
						if call.Name != "lookup_code" || call.ID == "" {
							t.Fatal("unexpected tool call")
						}
						result, err := json.Marshal(&voicev2.ToolResult{Kind: voicev2.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: jsontext.Value(`{"code":"violet seven"}`)})
						if err != nil {
							t.Fatal(err)
						}
						if err := session.acceptClientMessage(ctx, result); err != nil {
							t.Fatal(err)
						}
						called = true
					case voicev2.MessageKindSpeechEnded:
						if called && sink.pcmLen() > 0 && sink.assistantText() != "" {
							return
						}
					default:
					}
				}
				select {
				case <-ctx.Done():
					t.Fatal("timed out waiting for Gemini tool/audio continuation")
				case <-sink.events:
				}
			}
		})
	}
}
