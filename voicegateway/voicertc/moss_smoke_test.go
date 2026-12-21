// Real MOSS-Live sync and async tool round trips and spoken continuations through the gateway bridge.

//go:build smoke

package voicertc

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

//nolint:paralleltest // Smoke tests call live providers one at a time to stay within rate limits and keep timings uncontended.
func TestSmokeMOSSBridgeSession(t *testing.T) {
	key := os.Getenv("MOSS_API_KEY")
	if key == "" {
		t.Skip("MOSS_API_KEY required")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 120*time.Second)
	t.Cleanup(cancel)
	sink := &realtimeEventSink{events: make(chan struct{}, 1)}
	backend := &realtimeBridgeBackend{log: testlog.New(t), provider: "moss", model: "moss-live-1.1"}
	session, err := backend.connect(ctx, "gateway-moss-tools", sink)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := session.close(); err != nil {
			t.Error(err)
		}
	})
	send := func(msg any) {
		data, err := json.Marshal(msg)
		if err != nil {
			t.Fatal(err)
		}
		if err := session.acceptClientMessage(ctx, data); err != nil {
			t.Fatal(strings.ReplaceAll(err.Error(), key, "[redacted]"))
		}
	}
	send(&voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup,
		Voice: voicev3.VoiceConfig{Language: "en-US"},
		Context: voicev3.Context{SystemInstruction: "Answer in English. When asked for the code, call lookup_code then speak the returned code briefly. " +
			"When asked where the parcel is, call track_parcel, say you are checking, and speak its location once it arrives. Never guess."},
		Tools: []voicev3.ToolDeclaration{
			{Name: "lookup_code", Description: "Look up the current code.", Parameters: jsontext.Value(`{"type":"object","properties":{}}`)},
			{Name: "track_parcel", Description: "Find where the user's parcel is.", Parameters: jsontext.Value(`{"type":"object","properties":{}}`), ReadOnly: true, Async: true},
		}})
	// await feeds each new gateway message to f until f reports done.
	next := 0
	// seen lists the message kinds, without text deltas, for a timeout report.
	var seen []voicev3.MessageKind
	await := func(what string, f func(kind voicev3.MessageKind, data []byte) bool) {
		for {
			sink.mu.Lock()
			messages := append([][]byte(nil), sink.msgs...)
			sink.mu.Unlock()
			for next < len(messages) {
				data := messages[next]
				next++
				var env voicev3.MessageEnvelope
				if err := json.Unmarshal(data, &env); err != nil {
					t.Fatal(err)
				}
				if env.Kind == voicev3.MessageKindError {
					t.Fatalf("MOSS gateway reported an error: %s", strings.ReplaceAll(string(data), key, "[redacted]"))
				}
				if env.Kind != voicev3.MessageKindAssistantTextDelta {
					seen = append(seen, env.Kind)
				}
				if f(env.Kind, data) {
					return
				}
			}
			select {
			case <-ctx.Done():
				t.Fatalf("timed out waiting for %s; text=%q kinds=%v", what, sink.assistantText(), seen)
			case <-sink.events:
			}
		}
	}
	toolCall := func(data []byte, name string) voicev3.ToolCall {
		var call voicev3.ToolCall
		if err := json.Unmarshal(data, &call); err != nil {
			t.Fatal(err)
		}
		if call.Name != name || call.ID == "" {
			t.Fatalf("unexpected tool call %s, want %s", data, name)
		}
		return call
	}

	// A sync call holds the reply until its result.
	send(&voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "What is the code? Use lookup_code before answering."})
	called := false
	await("the sync tool continuation", func(kind voicev3.MessageKind, data []byte) bool {
		switch kind {
		case voicev3.MessageKindToolCall:
			call := toolCall(data, "lookup_code")
			send(&voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: jsontext.Value(`{"code":"violet seven"}`)})
			called = true
		case voicev3.MessageKindSpeechEnded:
			return called && sink.pcmLen() > 0 && strings.Contains(strings.ToLower(sink.assistantText()), "violet")
		default:
		}
		return false
	})

	// An async call lets the turn end first; its late result starts a new reply.
	// The model may answer without calling the tool, then the test asks again.
	var call voicev3.ToolCall
	for range 3 {
		send(&voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Where is my parcel? Use track_parcel before answering."})
		await("the async turn to end before its result", func(kind voicev3.MessageKind, data []byte) bool {
			if kind == voicev3.MessageKindToolCall {
				call = toolCall(data, "track_parcel")
			}
			return kind == voicev3.MessageKindSpeechEnded
		})
		if call.ID != "" {
			break
		}
		t.Logf("the model answered without calling the tool; text=%q", sink.assistantText())
	}
	if call.ID == "" {
		t.Fatal("the model never called the async tool, in 3 turns")
	}
	before := len(sink.assistantText())
	send(&voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: jsontext.Value(`{"location":"harbor depot"}`)})
	await("the late async result", func(kind voicev3.MessageKind, _ []byte) bool {
		return kind == voicev3.MessageKindSpeechEnded && strings.Contains(strings.ToLower(sink.assistantText()[before:]), "harbor")
	})

	// session.close reports the billed time before it returns.
	data, err := json.Marshal(&voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
	if err != nil {
		t.Fatal(err)
	}
	if err := session.acceptClientMessage(ctx, data); !errors.Is(err, errSessionClosed) {
		t.Fatalf("session.close = %v, want %v", err, errSessionClosed)
	}
	await("the final usage", func(kind voicev3.MessageKind, data []byte) bool {
		if kind != voicev3.MessageKindSessionUsage {
			return false
		}
		var usage voicev3.SessionUsage
		if err := json.Unmarshal(data, &usage); err != nil {
			t.Fatal(err)
		}
		if s := usage.Totals.SessionSeconds; s != nil {
			t.Logf("final usage: %g s billed", *s)
			return *s > 0
		}
		return false
	})
}
