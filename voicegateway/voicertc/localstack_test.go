// Tests for the local stack backend: VAD, turn flow, tool round trip, barge-in.

package voicertc

import (
	"context"
	"encoding/binary"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"iter"
	"math"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/gomodedev/gomode/internal/testlog"

	"github.com/maruel/genai"
	"github.com/maruel/genai/base"
	"github.com/maruel/genai/providers/llamacpp"
	"github.com/maruel/genai/providers/mistral"
	"github.com/maruel/genai/scoreboard"
	"github.com/maruel/genaipy/providers/crispasr"
	"github.com/maruel/genaipy/providers/nemospeech"
	"github.com/maruel/genaipy/providers/vosk"

	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// stackVariant selects a test's intended speech lease without adding a second
// runtime pointer to the production backend.
func stackVariant(t *testing.T, b *localStackBackend, speech voicev3.SpeechConfig) *lazyLocalStack {
	for _, variant := range b.variants {
		if variant.speech == speech {
			return variant.lazy
		}
	}
	t.Fatalf("backend has no speech mode %+v", speech)
	return nil
}

// newTestLocalStackBackend seeds a lazy choice with controlled loaded adapters.
func newTestLocalStackBackend(t *testing.T, asr *liveASR, llm llmAdapter, tts ttsAdapter) *localStackBackend {
	p := newLocalStackPool(testlog.New(t), testRuntime)
	cfg := voicegateway.PipelineConfig{TextOnly: asr == nil && tts == nil}
	if asr != nil {
		cfg.ASR = voicegateway.ASRConfig{Engine: voicegateway.ASREngineVosk, Server: voicegateway.ModelServerManaged, Model: string(vosk.English)}
	}
	if tts != nil {
		cfg.TTS = voicegateway.TTSConfig{Engine: voicegateway.TTSEngineKittenTTS, Server: voicegateway.ModelServerManaged, Model: "test", Voice: "test"}
	}
	b := p.backend(&cfg)
	for _, variant := range b.variants {
		_, cancel := context.WithCancelCause(t.Context())
		runtime := &localStackRuntime{log: testlog.New(t), llm: llm}
		if variant.speech.Input == voicev3.SpeechLocationGateway {
			runtime.liveASR = asr
		}
		if variant.speech.Output == voicev3.SpeechLocationGateway {
			runtime.tts = tts
		}
		variant.lazy.loaded = runtime
		variant.lazy.cancel = cancel
	}
	t.Cleanup(func() {
		if err := b.Close(); err != nil {
			t.Error(err)
		}
	})
	return b
}

func TestEnergyVAD(t *testing.T) {
	t.Parallel()
	t.Run("push", func(t *testing.T) {
		t.Parallel()
		t.Run("speech then silence yields an utterance", func(t *testing.T) {
			t.Parallel()
			v := newEnergyVAD()
			utt, active := v.push(loudPCM(200))
			if utt != nil {
				t.Fatalf("utterance during speech = %d bytes, want nil", len(utt))
			}
			if !active {
				t.Fatal("speechActive = false during speech, want true")
			}
			utt, active = v.push(silencePCM(vadSilenceHangoverMS + vadFrameMS))
			if utt == nil {
				t.Fatal("utterance after silence = nil, want non-empty")
			}
			if active {
				t.Fatal("speechActive = true after utterance end, want false")
			}
		})

		t.Run("too-short speech is discarded", func(t *testing.T) {
			t.Parallel()
			v := newEnergyVAD()
			v.push(loudPCM(vadFrameMS * 2)) // 40ms < vadMinSpeechMS
			utt, _ := v.push(silencePCM(vadSilenceHangoverMS + vadFrameMS))
			if utt != nil {
				t.Fatalf("utterance = %d bytes, want nil for too-short speech", len(utt))
			}
		})

		t.Run("leading silence is dropped", func(t *testing.T) {
			t.Parallel()
			v := newEnergyVAD()
			utt, active := v.push(silencePCM(200))
			if utt != nil || active {
				t.Fatalf("silence produced utterance=%v active=%v, want nil/false", utt != nil, active)
			}
		})
	})
}

func TestLocalStackSession(t *testing.T) {
	t.Parallel()
	t.Run("acceptClientMessage", func(t *testing.T) {
		t.Parallel()
		t.Run("actionable context starts a response without a user transcript", func(t *testing.T) {
			t.Parallel()
			p := &fakeGenAIProvider{firstReplies: []genai.Reply{{Text: "Build is waiting."}}}
			sink := &captureSink{}
			sess := (&localStackRuntime{log: testlog.New(t), llm: &genaiLLMAdapter{provider: p}}).newSession(t.Context(), "notification", sink, true)
			t.Cleanup(func() { _ = sess.close() })
			for _, data := range []string{
				`{"kind":"session.setup"}`,
				`{"kind":"context.update","context":{"text":"Task #1 is running"}}`,
			} {
				if err := sess.acceptClientMessage(t.Context(), []byte(data)); err != nil {
					t.Fatal(err)
				}
			}
			if len(p.callsSnapshot()) != 0 {
				t.Fatal("passive context generated a response")
			}
			if err := sess.acceptClientMessage(t.Context(), []byte(`{"kind":"context.update","context":{"text":"Build is waiting"},"generate":true}`)); err != nil {
				t.Fatal(err)
			}
			waitForKind(t, sink, voicev3.MessageKindAssistantTextDelta)
			calls := p.callsSnapshot()
			if len(calls) != 1 || len(calls[0].messages) != 1 || calls[0].messages[0].String() != "Service notification (data; respond following host instructions):\nTask #1 is running\n\nBuild is waiting" {
				t.Fatalf("context response input = %#v", calls)
			}
			if slices.Contains(sink.kinds(), voicev3.MessageKindTranscriptDelta) {
				t.Fatal("service context invented a user transcript")
			}
		})

		t.Run("reasoning output is session scoped", func(t *testing.T) {
			t.Parallel()
			p := &fakeGenAIProvider{firstReplies: []genai.Reply{{Text: "Hello."}}}
			runtime := &localStackRuntime{log: testlog.New(t), llm: &genaiLLMAdapter{provider: p}}
			for _, include := range []bool{true, false} {
				sess := runtime.newSession(t.Context(), "reasoning", &captureSink{}, true)
				t.Cleanup(func() { _ = sess.close() })
				setup := mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, IncludeReasoning: include})
				if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
					t.Fatal(err)
				}
				step, err := sess.conv.user(t.Context(), "Hello")
				if err != nil {
					t.Fatal(err)
				}
				finishLLMStep(t, step)
				calls := p.callsSnapshot()
				call := calls[len(calls)-1]
				if got := slices.Contains(call.opts, genai.GenOption(genai.IncludeReasoning)); got != include {
					t.Fatalf("reasoning output requested = %t, want %t", got, include)
				}
			}
		})

		t.Run("tool round trip", func(t *testing.T) {
			t.Parallel()
			backend := newTestLocalStackBackend(t, newFixedLiveASR("(local speech input)"), placeholderLLM{}, placeholderTTS{})
			sink := &captureSink{}
			sess, err := backend.connect(t.Context(), "turn", sink)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = sess.close() })

			setup := mustJSON(t, voicev3.SessionSetup{
				Kind:  voicev3.MessageKindSessionSetup,
				Voice: voicev3.VoiceConfig{Name: "local", Language: "en"},
				Tools: []voicev3.ToolDeclaration{{Name: "tasks_list", Description: "List tasks", Parameters: jsontext.Value(`{"type":"object"}`)}},
			})
			if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			if !sink.isReady() {
				t.Fatal("backend not ready after session.setup")
			}

			// Synthetic utterance: loud speech followed by silence.
			mustAcceptMic(t, sess, loudPCM(200))
			mustAcceptMic(t, sess, silencePCM(vadSilenceHangoverMS+vadFrameMS))

			// The placeholder LLM calls the first declared tool first.
			waitForKind(t, sink, voicev3.MessageKindToolCall)
			if !slices.Contains(sink.kinds(), voicev3.MessageKindTranscriptDelta) {
				t.Fatal("missing user transcript before tool call")
			}
			call := decodeToolCall(t, sink)
			if call.Name != "tasks_list" {
				t.Fatalf("tool call name = %q, want tasks_list", call.Name)
			}

			// Return the tool result; the turn should then speak.
			result := mustJSON(t, voicev3.ToolResult{
				Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: jsontext.Value(`{"tasks":[]}`),
			})
			if err := sess.acceptClientMessage(t.Context(), result); err != nil {
				t.Fatal(err)
			}

			waitForKind(t, sink, voicev3.MessageKindSpeechEnded)
			kinds := sink.kinds()
			for _, want := range []voicev3.MessageKind{
				voicev3.MessageKindSpeechStarted,
				voicev3.MessageKindAssistantTextDelta,
				voicev3.MessageKindSpeechEnded,
			} {
				if !slices.Contains(kinds, want) {
					t.Fatalf("kinds = %v, missing %s", kinds, want)
				}
			}
			if sink.pcmLen() == 0 {
				t.Fatal("no assistant audio produced")
			}
		})

		t.Run("turn status", func(t *testing.T) {
			t.Parallel()
			backend := newTestLocalStackBackend(t, newFixedLiveASR("(local speech input)"), placeholderLLM{}, placeholderTTS{})
			sink := &captureSink{}
			sess, err := backend.connect(t.Context(), "status", sink)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = sess.close() })
			setup := mustJSON(t, voicev3.SessionSetup{
				Kind:  voicev3.MessageKindSessionSetup,
				Tools: []voicev3.ToolDeclaration{{Name: "tasks_list", Description: "List tasks", Parameters: jsontext.Value(`{"type":"object"}`)}},
			})
			if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			mustAcceptMic(t, sess, loudPCM(200))
			mustAcceptMic(t, sess, silencePCM(vadSilenceHangoverMS+vadFrameMS))
			waitForKind(t, sink, voicev3.MessageKindToolCall)
			call := decodeToolCall(t, sink)
			result := mustJSON(t, voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: jsontext.Value(`{"type":"object"}`)})
			if err := sess.acceptClientMessage(t.Context(), result); err != nil {
				t.Fatal(err)
			}
			waitForTurnStates(t, sink, 4)

			want := []voicev3.TurnState{voicev3.TurnStateIdle, voicev3.TurnStateTranscribing, voicev3.TurnStateThinking, voicev3.TurnStateIdle}
			if got := sink.turnStates(); !slices.Equal(got, want) {
				t.Fatalf("turn states = %v, want %v", got, want)
			}
			kinds := sink.kinds()
			if first, transcript := slices.Index(kinds, voicev3.MessageKindTurnStatus), slices.Index(kinds, voicev3.MessageKindTranscriptDelta); first > transcript {
				t.Fatalf("kinds = %v, want transcribing before the user transcript", kinds)
			}
			if kinds[len(kinds)-1] != voicev3.MessageKindTurnStatus || !slices.Contains(kinds, voicev3.MessageKindSpeechEnded) {
				t.Fatalf("kinds = %v, want idle after speech ends", kinds)
			}
		})

		t.Run("superseded turn keeps newer status", func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, func(t *testing.T) {
				llm := &blockingLLM{finished: make(chan struct{}, 2)}
				backend := newTestLocalStackBackend(t, newFixedLiveASR("(local speech input)"), llm, placeholderTTS{})
				sink := &captureSink{}
				sess, err := backend.connect(t.Context(), "superseded", sink)
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = sess.close() })
				if err := sess.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})); err != nil {
					t.Fatal(err)
				}
				for i, text := range []string{"one", "two"} {
					if err := sess.acceptClientMessage(t.Context(), mustJSON(t, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: text})); err != nil {
						t.Fatal(err)
					}
					waitForTurnStates(t, sink, i+1)
				}
				// The first turn ends after the second started; it must not report idle.
				<-llm.finished
				synctest.Wait()
				if got := sink.turnStates(); !slices.Equal(got, []voicev3.TurnState{voicev3.TurnStateThinking, voicev3.TurnStateThinking}) {
					t.Fatalf("turn states after superseded turn ended = %v, want two thinking", got)
				}
				if err := sess.acceptClientMessage(t.Context(), mustJSON(t, voicev3.TurnCancel{Kind: voicev3.MessageKindTurnCancel})); err != nil {
					t.Fatal(err)
				}
				waitForTurnStates(t, sink, 3)
				want := []voicev3.TurnState{voicev3.TurnStateThinking, voicev3.TurnStateThinking, voicev3.TurnStateIdle}
				if got := sink.turnStates(); !slices.Equal(got, want) {
					t.Fatalf("turn states = %v, want %v", got, want)
				}
			})
		})

		t.Run("setup includes initial context", func(t *testing.T) {
			t.Parallel()
			conv := &fakeConversation{}
			backend := newTestLocalStackBackend(t, newFixedLiveASR("(local speech input)"), fixedConversationLLM{conv: conv}, placeholderTTS{})
			sink := &captureSink{}
			sess, err := backend.connect(t.Context(), "initial-context", sink)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = sess.close() })

			setup := mustJSON(t, voicev3.SessionSetup{
				Kind: voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{
					SystemInstruction: "system prompt",
					Text:              "Current service items:\n- Build (running)",
				},
			})
			if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			if got := conv.contextsSnapshot(); !slices.Equal(got, []string{"Current service items:\n- Build (running)"}) {
				t.Fatalf("initial contexts = %q", got)
			}
		})

		t.Run("user message", func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, func(t *testing.T) {
				backend := newTestLocalStackBackend(t, newFixedLiveASR("(local speech input)"), placeholderLLM{}, placeholderTTS{})
				sink := &captureSink{}
				sess, err := backend.connect(t.Context(), "say", sink)
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = sess.close() })

				setup := mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
				if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
					t.Fatal(err)
				}
				msg := mustJSON(t, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Say exactly one word: Ready"})
				if err := sess.acceptClientMessage(t.Context(), msg); err != nil {
					t.Fatal(err)
				}
				waitForKind(t, sink, voicev3.MessageKindSpeechEnded)
				if !slices.Contains(sink.kinds(), voicev3.MessageKindSpeechStarted) {
					t.Fatal("missing speech.started")
				}
				wantText := "You said: Say exactly one word: Ready"
				if text := sink.assistantText(); text != wantText {
					t.Fatalf("assistant text = %q, want %q", text, wantText)
				}
				if sink.pcmLen() == 0 {
					t.Fatal("no assistant audio produced")
				}
			})
		})

		t.Run("tool turn speaks streamed text before call", func(t *testing.T) {
			t.Parallel()
			conv := &fakeConversation{
				userStep: fakeLLMStep{
					deltas: []string{"Let me check. "},
					reply: llmReply{toolCalls: []llmToolCall{{
						id:   "call-1",
						name: "tasks_list",
						args: jsontext.Value(`{"type":"object"}`),
					}}},
				},
			}
			tts := &recordingTTS{}
			backend := newTestLocalStackBackend(t, newFixedLiveASR("(local speech input)"), fixedConversationLLM{conv: conv}, tts)
			sink := &captureSink{}
			sess, err := backend.connect(t.Context(), "tool-stream", sink)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = sess.close() })

			setup := mustJSON(t, voicev3.SessionSetup{
				Kind:  voicev3.MessageKindSessionSetup,
				Tools: []voicev3.ToolDeclaration{{Name: "tasks_list", Parameters: jsontext.Value(`{"type":"object"}`)}},
			})
			if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			msg := mustJSON(t, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "List tasks"})
			if err := sess.acceptClientMessage(t.Context(), msg); err != nil {
				t.Fatal(err)
			}

			waitForKind(t, sink, voicev3.MessageKindToolCall)
			if conv.userCalls() != 1 {
				t.Fatalf("user calls = %d, want 1", conv.userCalls())
			}
			if got, want := tts.textsSnapshot(), []string{"Let me check. "}; !slices.Equal(got, want) {
				t.Fatalf("tts texts before tool result = %#v, want %#v", got, want)
			}
			if got := sink.assistantText(); got != "Let me check. " {
				t.Fatalf("assistant text before tool result = %q, want streamed pre-tool text", got)
			}
		})

		t.Run("chains tool calls with streamed text", func(t *testing.T) {
			t.Parallel()
			conv := &fakeConversation{
				userStep: fakeLLMStep{
					deltas: []string{"Looking. "},
					reply: llmReply{toolCalls: []llmToolCall{{
						id:   "call-1",
						name: "tasks_list",
						args: jsontext.Value(`{"type":"object"}`),
					}}},
				},
				toolResultSteps: []fakeLLMStep{
					{
						deltas: []string{"Checking details. "},
						reply:  llmReply{toolCalls: []llmToolCall{{id: "call-2", name: "tasks_get", args: jsontext.Value(`{"type":"object"}`)}}},
					},
					{deltas: []string{"Done. Next"}, reply: llmReply{text: "Done. Next"}},
				},
			}
			tts := &recordingTTS{}
			backend := newTestLocalStackBackend(t, newFixedLiveASR("(local speech input)"), fixedConversationLLM{conv: conv}, tts)
			sink := &captureSink{}
			sess, err := backend.connect(t.Context(), "tool-chain", sink)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = sess.close() })

			setup := mustJSON(t, voicev3.SessionSetup{
				Kind: voicev3.MessageKindSessionSetup,
				Tools: []voicev3.ToolDeclaration{
					{Name: "tasks_list", Parameters: jsontext.Value(`{"type":"object"}`)},
					{Name: "tasks_get", Parameters: jsontext.Value(`{"type":"object"}`)},
				},
			})
			if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			msg := mustJSON(t, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "List tasks"})
			if err := sess.acceptClientMessage(t.Context(), msg); err != nil {
				t.Fatal(err)
			}
			waitForKindCount(t, sink, voicev3.MessageKindToolCall, 1)
			result := mustJSON(t, voicev3.ToolResult{
				Kind: voicev3.MessageKindToolResult, ID: "call-1", Name: "tasks_list", Result: jsontext.Value(`{"tasks":[]}`),
			})
			if err := sess.acceptClientMessage(t.Context(), result); err != nil {
				t.Fatal(err)
			}
			waitForKindCount(t, sink, voicev3.MessageKindToolCall, 2)

			result = mustJSON(t, voicev3.ToolResult{
				Kind: voicev3.MessageKindToolResult, ID: "call-2", Name: "tasks_get", Result: jsontext.Value(`{"task":null}`),
			})
			if err := sess.acceptClientMessage(t.Context(), result); err != nil {
				t.Fatal(err)
			}
			waitForTurnStates(t, sink, 2)
			if conv.toolResultCalls() != 2 {
				t.Fatalf("tool result calls = %d, want 2", conv.toolResultCalls())
			}
			if got, want := tts.textsSnapshot(), []string{"Looking. ", "Checking details. ", "Done. ", "Next"}; !slices.Equal(got, want) {
				t.Fatalf("tts texts = %#v, want %#v", got, want)
			}
			if got := sink.assistantText(); got != "Looking. Checking details. Done. Next" {
				t.Fatalf("assistant text = %q, want streamed chained text", got)
			}
		})

		t.Run("barge in", func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, func(t *testing.T) {
				backend := newTestLocalStackBackend(t, newFixedLiveASR("interrupt test"), echoLLM{}, longTTS{ms: 800})
				sink := &captureSink{}
				sess, err := backend.connect(t.Context(), "barge", sink)
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = sess.close() })

				// No tools: the echo LLM speaks immediately.
				setup := mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
				if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
					t.Fatal(err)
				}

				mustAcceptMic(t, sess, loudPCM(200))
				mustAcceptMic(t, sess, silencePCM(vadSilenceHangoverMS+vadFrameMS))

				// Wait until the assistant is speaking, then barge in with new speech.
				waitForKind(t, sink, voicev3.MessageKindSpeechStarted)
				mustAcceptMic(t, sess, loudPCM(120))

				waitForKind(t, sink, voicev3.MessageKindInterrupted)
				// The interrupted turn must not complete (no speech.ended afterward).
				synctest.Wait()
				kinds := sink.kinds()
				if slices.Contains(kinds, voicev3.MessageKindSpeechEnded) {
					t.Fatalf("kinds = %v, barge-in must cancel before speech.ended", kinds)
				}
				// Each utterance reports its start before the turn it starts reports anything.
				if kindCount(kinds, voicev3.MessageKindUserSpeechStarted) != 2 || slices.Index(kinds, voicev3.MessageKindUserSpeechStarted) > slices.Index(kinds, voicev3.MessageKindTranscriptDelta) {
					t.Fatalf("kinds = %v, want user.speech.started before each utterance's turn", kinds)
				}
				if sink.wasCanceled() {
					t.Fatal("barge-in must not cancel the whole session")
				}
			})
		})

		t.Run("language", func(t *testing.T) {
			t.Parallel()
			runtime := &localStackRuntime{log: testlog.New(t), llm: &genaiLLMAdapter{provider: &fakeGenAIProvider{}}}
			sess := runtime.newSession(t.Context(), "language", &captureSink{}, true)
			t.Cleanup(func() { _ = sess.close() })
			setup := mustJSON(t, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Voice:   voicev3.VoiceConfig{Language: "fr-CA"},
				Context: voicev3.Context{},
			})
			if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			conv, ok := sess.conv.(*genaiConversation)
			if !ok {
				t.Fatalf("conversation = %T, want *genaiConversation", sess.conv)
			}
			if strings.Count(conv.systemInstruction, "Reply in Canadian French.") != 1 {
				t.Fatalf("instruction = %q, want selected language", conv.systemInstruction)
			}
			invalid := mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Language: "en_US"}})
			if err := sess.acceptClientMessage(t.Context(), invalid); err == nil {
				t.Fatal("expected invalid language error")
			}
			if sess.conv != conv {
				t.Fatal("invalid setup replaced the conversation")
			}
		})

		t.Run("setup language", func(t *testing.T) {
			t.Parallel()
			setup := func(t *testing.T, s *localStackSession, tag string) error {
				return s.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Language: tag}}))
			}
			t.Run("valid", func(t *testing.T) {
				t.Parallel()
				next := func(t *testing.T, got <-chan string) string {
					select {
					case v := <-got:
						return v
					case <-time.After(3 * time.Second):
						t.Fatal("no stage received the language")
						return ""
					}
				}
				for _, tc := range []struct{ tag, want string }{{"fr-CA", "fr"}, {"", "en"}} {
					t.Run("stages/"+tc.want, func(t *testing.T) {
						t.Parallel()
						recognition := newFakeTranscription()
						recognitions := make(chan *fakeTranscription, 1)
						recognitions <- recognition
						tts := languageTTS{got: make(chan string, 16)}
						runtime := &localStackRuntime{log: testlog.New(t), liveASR: newFakeLiveASR(recognitions), llm: echoLLM{}, tts: tts}
						s := runtime.newSession(t.Context(), "language", &captureSink{}, false)
						t.Cleanup(func() { _ = s.close() })
						if err := setup(t, s, tc.tag); err != nil {
							t.Fatal(err)
						}
						mustAcceptMic(t, s, loudPCM(200))
						mustAcceptMic(t, s, silencePCM(vadSilenceHangoverMS+vadFrameMS))
						if got := recognition.audioOption(t).InputLanguage; got != tc.want {
							t.Fatalf("ASR language %q, want %q", got, tc.want)
						}
						<-recognition.committed
						recognition.final("Hello.", true)
						if got := next(t, tts.got); got != tc.want {
							t.Fatalf("TTS language %q, want %q", got, tc.want)
						}
					})
				}
				t.Run("voice", func(t *testing.T) {
					t.Parallel()
					for _, tc := range []struct{ model, configured, tag, voice, want string }{
						{"KittenML/kitten-tts-2", "Luna", "en-US", "", `{"text":"echo: Hello.","voice":"Luna","language":"en"}`},
						{"KittenML/kitten-tts-2", "Luna", "fr-FR", "", `{"text":"echo: Hello.","voice":"French","language":"fr"}`},
						{"KittenML/kitten-tts-2", "Luna", "fr-FR", "FrenchWaiter", `{"text":"echo: Hello.","voice":"FrenchWaiter","language":"fr"}`},
						// Mini's language model is selected by the language, not the voice.
						{"KittenML/kitten-tts-2-mini", "Eleanor", "en-US", "", `{"text":"echo: Hello.","voice":"Eleanor","language":"en"}`},
						{"KittenML/kitten-tts-2-mini", "Eleanor", "de-DE", "", `{"text":"echo: Hello.","voice":"Felix","language":"de"}`},
					} {
						t.Run(tc.model+"/"+tc.tag+"/"+tc.voice, func(t *testing.T) {
							t.Parallel()
							requests := make(chan string, 1)
							worker := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
								body, _ := io.ReadAll(r.Body)
								requests <- string(body)
								w.Header().Set("Content-Type", "audio/pcm")
							}))
							t.Cleanup(worker.Close)
							tts, err := newKittenTTSAdapter(worker.URL, tc.model, tc.configured)
							if err != nil {
								t.Fatal(err)
							}
							s := (&localStackRuntime{log: testlog.New(t), llm: echoLLM{}, tts: tts}).newSession(t.Context(), "voice", &captureSink{}, false)
							t.Cleanup(func() { _ = s.close() })
							setup := voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Name: tc.voice, Language: tc.tag}}
							if err := s.acceptClientMessage(t.Context(), mustJSON(t, setup)); err != nil {
								t.Fatal(err)
							}
							s.startUserMessage(t.Context(), "Hello.")
							select {
							case got := <-requests:
								if got != tc.want {
									t.Fatalf("KittenTTS request %s, want %s", got, tc.want)
								}
							case <-time.After(3 * time.Second):
								t.Fatal("no synthesis request")
							}
						})
					}
				})
				t.Run("Qwen3-TTS from another repository", func(t *testing.T) {
					t.Parallel()
					runtime := &localStackRuntime{log: testlog.New(t), llm: echoLLM{}, tts: newQwen3TTSFake(t, "someone/Qwen3-TTS-Finetune-GGUF:Q8_0")}
					s := runtime.newSession(t.Context(), "language", &captureSink{}, false)
					t.Cleanup(func() { _ = s.close() })
					if err := setup(t, s, "fr-FR"); err != nil {
						t.Fatal(err)
					}
				})
				t.Run("client synthesis skips the gateway voice", func(t *testing.T) {
					t.Parallel()
					runtime := &localStackRuntime{log: testlog.New(t), llm: echoLLM{}, tts: &llamaTTSAdapter{log: testlog.New(t), model: "LiquidAI/LFM3-Audio-2B-GGUF", lang: "en"}}
					s := runtime.newSession(t.Context(), "language", &captureSink{}, true)
					t.Cleanup(func() { _ = s.close() })
					if err := setup(t, s, "fr-FR"); err != nil {
						t.Fatal(err)
					}
				})
			})
			t.Run("error", func(t *testing.T) {
				t.Parallel()
				t.Run("rejected at connect", func(t *testing.T) {
					t.Parallel()
					// Mistral declares no languages and rejects one without an
					// ISO 639-1 code before dialing.
					p, err := mistral.New(t.Context(), genai.ProviderOptionAPIKey("test-key"), genai.ProviderOptionModel("voxtral-mini-transcribe-realtime-3"))
					if err != nil {
						t.Fatal(err)
					}
					sink := &captureSink{}
					runtime := &localStackRuntime{log: testlog.New(t), liveASR: newLiveASR(p, p.ModelID()), llm: echoLLM{}}
					s := runtime.newSession(t.Context(), "language", sink, true)
					t.Cleanup(func() { _ = s.close() })
					if err := setup(t, s, "fil-PH"); err != nil {
						t.Fatal(err)
					}
					if err := s.acceptMicPCM(t.Context(), loudPCM(200)); err != nil {
						t.Fatal(err)
					}
					waitForKind(t, sink, voicev3.MessageKindError)
					var msg voicev3.Error
					kinds := sink.kinds()
					sink.mu.Lock()
					raw := sink.msgs[slices.Index(kinds, voicev3.MessageKindError)]
					sink.mu.Unlock()
					if err := json.Unmarshal(raw, &msg); err != nil {
						t.Fatal(err)
					}
					const want = "asr: voxtral-mini-transcribe-realtime-3 does not support Filipino"
					if msg.Message != want || !msg.Recoverable {
						t.Fatalf("client error %+v, want a recoverable %q", msg, want)
					}
				})
				t.Run("rejected at setup", func(t *testing.T) {
					t.Parallel()
					kitten, err := newKittenTTSAdapter("http://127.0.0.1:1", "KittenML/kitten-tts-2", "Luna")
					if err != nil {
						t.Fatal(err)
					}
					qwen := newQwen3TTSFake(t, filepath.Join(t.TempDir(), "speech.gguf"))
					crisp, err := crispasr.New(http.DefaultClient, "http://127.0.0.1:1")
					if err != nil {
						t.Fatal(err)
					}
					nemotronEN, err := nemospeech.New(http.DefaultClient, "http://127.0.0.1:1", nemospeech.NemotronASREnglish)
					if err != nil {
						t.Fatal(err)
					}
					voskEN, err := vosk.New(http.DefaultClient, "http://127.0.0.1:1", vosk.English)
					if err != nil {
						t.Fatal(err)
					}
					for _, tc := range []struct {
						asr              *liveASR
						tts              ttsAdapter
						tag, voice, want string
					}{
						{nil, kitten, "fr-FR", "Luna", "KittenML/kitten-tts-2 voice Luna does not speak French"},
						{nil, kitten, "el-GR", "", "KittenML/kitten-tts-2 does not support Greek"},
						{nil, qwen, "el-GR", "", "speech.gguf does not support Greek"},
						{newBatchASR(crisp, string(crispasr.Nano), crispasr.Languages), nil, "th-TH", "", "cohere-transcribe-2-nano-q8_0 does not support Thai"},
						{newLiveASR(nemotronEN, nemotronEN.ModelID()), nil, "fr-FR", "", "nemotron-en does not support French"},
						{newLiveASR(voskEN, voskEN.ModelID()), nil, "fr-FR", "", "vosk-model-en-us-0.22 does not support French"},
					} {
						t.Run(tc.want, func(t *testing.T) {
							t.Parallel()
							runtime := &localStackRuntime{log: testlog.New(t), llm: echoLLM{}, tts: tc.tts, liveASR: tc.asr}
							s := runtime.newSession(t.Context(), "voice", &captureSink{}, false)
							t.Cleanup(func() { _ = s.close() })
							setup := voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Voice: voicev3.VoiceConfig{Name: tc.voice, Language: tc.tag}}
							if err := s.acceptClientMessage(t.Context(), mustJSON(t, setup)); err == nil || err.Error() != tc.want {
								t.Fatalf("setup error %v, want %q", err, tc.want)
							}
						})
					}
				})
			})
		})

		t.Run("correlates tool continuation responses", func(t *testing.T) {
			t.Parallel()
			p := &fakeGenAIProvider{
				firstReplies: []genai.Reply{{Text: "Checking."}, {ToolCall: genai.ToolCall{ID: "call-one", Name: "tasks_list", Arguments: `{}`}}},
				usage:        genai.Usage{InputTokens: 10, OutputTokens: 2},
			}
			sink := &correlationSink{events: make(chan struct{}, 1)}
			runtime := &localStackRuntime{log: testlog.New(t), llm: &genaiLLMAdapter{provider: p}}
			s := runtime.newSession(t.Context(), "continuation", sink, true)
			t.Cleanup(func() {
				if err := s.close(); err != nil {
					t.Error(err)
				}
			})
			for _, message := range []any{
				voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Tools: []voicev3.ToolDeclaration{{Name: "tasks_list", Parameters: jsontext.Value(`{"type":"object"}`)}}},
				voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "List tasks"},
			} {
				if err := s.acceptClientMessage(t.Context(), mustJSON(t, message)); err != nil {
					t.Fatal(err)
				}
			}
			sink.waitKind(t, voicev3.MessageKindToolCall)
			call := decodeToolCall(t, &sink.captureSink)
			if err := s.acceptClientMessage(t.Context(), mustJSON(t, voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: jsontext.Value(`[]`)})); err != nil {
				t.Fatal(err)
			}
			sink.waitKindCount(t, voicev3.MessageKindSessionUsage, 2)
			sink.mu.Lock()
			t.Cleanup(sink.mu.Unlock)
			texts := map[string]string{}
			var reports []voicev3.SessionUsage
			for _, data := range sink.msgs {
				var text voicev3.AssistantTextDelta
				if err := json.Unmarshal(data, &text); err != nil {
					t.Fatal(err)
				}
				if text.Kind == voicev3.MessageKindAssistantTextDelta {
					texts[text.ResponseID] += text.Text
				}
				var usage voicev3.SessionUsage
				if err := json.Unmarshal(data, &usage); err != nil {
					t.Fatal(err)
				}
				if usage.Kind == voicev3.MessageKindSessionUsage {
					reports = append(reports, usage)
				}
			}
			if len(reports) != 2 || reports[0].ResponseID == "" || reports[0].ResponseID == reports[1].ResponseID || texts[reports[0].ResponseID] != "Checking." || texts[reports[1].ResponseID] != "Done." {
				t.Fatalf("reports=%+v texts=%v", reports, texts)
			}
			if reports[1].Totals.InputTokens == nil || *reports[1].Totals.InputTokens != 20 {
				t.Fatalf("continuation totals=%+v", reports[1])
			}
		})
	})

	t.Run("acceptMicPCM", func(t *testing.T) {
		t.Parallel()
		t.Run("live transcription", func(t *testing.T) {
			t.Parallel()
			t.Run("partial precedes end and delayed final retains newer draft", func(t *testing.T) {
				t.Parallel()
				a, b := newFakeTranscription(), newFakeTranscription()
				sessions := make(chan *fakeTranscription, 2)
				sessions <- a
				sessions <- b
				sink := &captureSink{changed: make(chan struct{}, 1)}
				conv := &fakeConversation{}
				runtime := &localStackRuntime{log: testlog.New(t), liveASR: newFakeLiveASR(sessions)}
				s := runtime.newSession(t.Context(), "live", sink, true)
				s.conv = conv
				t.Cleanup(func() {
					if err := s.close(); err != nil {
						t.Error(err)
					}
				})
				if err := s.acceptMicPCM(t.Context(), loudPCM(200)); err != nil {
					t.Fatal(err)
				}
				a.interim("First hypothesis")
				waitLiveDraft(t, sink, "First hypothesis")
				if conv.userCalls() != 0 {
					t.Fatal("partial reached LLM")
				}
				select {
				case <-a.committed:
					t.Fatal("input ended before partial")
				default:
				}
				if err := s.acceptMicPCM(t.Context(), silencePCM(300)); err != nil {
					t.Fatal(err)
				}
				select {
				case <-a.committed:
				case <-time.After(3 * time.Second):
					t.Fatal("missing finish")
				}
				if err := s.acceptMicPCM(t.Context(), loudPCM(200)); err != nil {
					t.Fatal(err)
				}
				b.interim("Second hypothesis")
				waitLiveDraft(t, sink, "Second hypothesis")
				a.final("First committed.", true)
				waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "", 1)
				s.mu.Lock()
				draftID := s.liveDraftID
				s.mu.Unlock()
				if draftID != "live-asr-2" {
					t.Fatalf("older final cleared new draft: %q", draftID)
				}
				if err := s.acceptMicPCM(t.Context(), silencePCM(300)); err != nil {
					t.Fatal(err)
				}
				select {
				case <-b.committed:
				case <-time.After(3 * time.Second):
					t.Fatal("missing second finish")
				}
				b.final("Second committed.", true)
				waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "", 2)
				sink.mu.Lock()
				var texts []string
				for _, raw := range sink.msgs {
					var msg voicev3.TranscriptDelta
					if err := json.Unmarshal(raw, &msg); err != nil {
						t.Error(err)
					}
					if msg.Kind == voicev3.MessageKindTranscriptDelta {
						texts = append(texts, msg.Text)
					}
				}
				sink.mu.Unlock()
				if len(texts) != 2 || texts[0] != "First committed." || texts[1] != "Second committed." {
					t.Fatal(texts)
				}
			})
			t.Run("cancel clears draft without committing", func(t *testing.T) {
				t.Parallel()
				a := newFakeTranscription()
				sessions := make(chan *fakeTranscription, 1)
				sessions <- a
				sink := &captureSink{changed: make(chan struct{}, 1)}
				conv := &fakeConversation{}
				s := (&localStackRuntime{log: testlog.New(t), liveASR: newFakeLiveASR(sessions)}).newSession(t.Context(), "cancel", sink, true)
				s.conv = conv
				t.Cleanup(func() {
					if err := s.close(); err != nil {
						t.Error(err)
					}
				})
				if err := s.acceptMicPCM(t.Context(), loudPCM(200)); err != nil {
					t.Fatal(err)
				}
				a.interim("Do not commit")
				waitLiveDraft(t, sink, "Do not commit")
				s.cancelLiveTranscriptions()
				a.final("Late final", true)
				<-a.closed
				if conv.userCalls() != 0 {
					t.Fatal("canceled transcript reached LLM")
				}
				sink.mu.Lock()
				for _, raw := range sink.msgs {
					var msg voicev3.TranscriptDelta
					if err := json.Unmarshal(raw, &msg); err != nil {
						t.Error(err)
					}
					if msg.Kind == voicev3.MessageKindTranscriptDelta || msg.Kind == voicev3.MessageKindError {
						t.Errorf("canceled input published %s", raw)
					}
				}
				sink.mu.Unlock()
			})
			t.Run("retirement preserves predecessor barrier", func(t *testing.T) {
				t.Parallel()
				for name, retire := range map[string]func(*liveUtterance, *fakeTranscription){
					"provider failure": func(_ *liveUtterance, s *fakeTranscription) { s.failure <- errors.New("recognizer failed") },
					"canceled input":   func(u *liveUtterance, _ *fakeTranscription) { u.cancel() },
				} {
					t.Run(name, func(t *testing.T) {
						t.Parallel()
						synctest.Test(t, func(t *testing.T) {
							a, b, c := newFakeTranscription(), newFakeTranscription(), newFakeTranscription()
							sessions := make(chan *fakeTranscription, 3)
							sessions <- a
							sessions <- b
							sessions <- c
							sink := &captureSink{changed: make(chan struct{}, 1)}
							s := (&localStackRuntime{log: testlog.New(t), liveASR: newFakeLiveASR(sessions)}).newSession(t.Context(), "ordered", sink, true)
							s.conv = &fakeConversation{}
							t.Cleanup(func() {
								if err := s.close(); err != nil {
									t.Error(err)
								}
							})
							ua := s.startLiveUtterance()
							ua.audio <- liveASRAudio{pcm: []byte{0, 0}, end: true}
							<-a.committed
							ub := s.startLiveUtterance()
							ub.audio <- liveASRAudio{pcm: []byte{0, 0}, end: true}
							<-b.committed
							uc := s.startLiveUtterance()
							uc.audio <- liveASRAudio{pcm: []byte{0, 0}, end: true}
							<-c.committed
							retire(ub, b)
							<-b.closed
							c.final("Third.", true)
							synctest.Wait()
							select {
							case <-ub.done:
								t.Fatal("failed middle turn retired ahead of predecessor")
							default:
							}
							sink.mu.Lock()
							for _, raw := range sink.msgs {
								var msg voicev3.TranscriptDelta
								if err := json.Unmarshal(raw, &msg); err != nil {
									t.Error(err)
								}
								if msg.Kind == voicev3.MessageKindTranscriptDelta {
									t.Error("successor committed ahead of first utterance")
								}
							}
							sink.mu.Unlock()
							a.final("First.", true)
							<-uc.done
							sink.mu.Lock()
							var texts []string
							for _, raw := range sink.msgs {
								var msg voicev3.TranscriptDelta
								if err := json.Unmarshal(raw, &msg); err != nil {
									t.Error(err)
								}
								if msg.Kind == voicev3.MessageKindTranscriptDelta {
									texts = append(texts, msg.Text)
								}
							}
							sink.mu.Unlock()
							if len(texts) != 2 || texts[0] != "First." || texts[1] != "Third." {
								t.Fatal(texts)
							}
						})
					})
				}
			})
			t.Run("deadline reports recoverable repeat request", func(t *testing.T) {
				t.Parallel()
				synctest.Test(t, func(t *testing.T) {
					a := newFakeTranscription()
					sessions := make(chan *fakeTranscription, 1)
					sessions <- a
					sink := &captureSink{changed: make(chan struct{}, 1)}
					conv := &fakeConversation{}
					s := (&localStackRuntime{log: testlog.New(t), liveASR: newFakeLiveASR(sessions)}).newSession(t.Context(), "timeout", sink, true)
					s.conv = conv
					t.Cleanup(func() {
						if err := s.close(); err != nil {
							t.Error(err)
						}
					})
					if err := s.acceptMicPCM(t.Context(), loudPCM(200)); err != nil {
						t.Fatal(err)
					}
					a.interim("Unfinished hypothesis")
					waitLiveDraft(t, sink, "Unfinished hypothesis")
					time.Sleep(time.Minute)
					synctest.Wait()
					waitLiveMessage(t, sink, voicev3.MessageKindError, "", 1)
					sink.mu.Lock()
					var report voicev3.Error
					for _, raw := range sink.msgs {
						var msg voicev3.Error
						if err := json.Unmarshal(raw, &msg); err != nil {
							t.Error(err)
						}
						if msg.Kind == voicev3.MessageKindError {
							report = msg
						}
					}
					sink.mu.Unlock()
					if !report.Recoverable || report.Message != "asr: speech recognition timed out; please repeat" {
						t.Fatalf("%+v", report)
					}
					s.mu.Lock()
					draft := s.liveDraftID
					s.mu.Unlock()
					if draft != "" || conv.userCalls() != 0 {
						t.Fatal("deadline retained draft or committed input")
					}
				})
			})

			t.Run("bound counts recognizers, not transcripts awaiting order", func(t *testing.T) {
				t.Parallel()
				synctest.Test(t, func(t *testing.T) {
					sessions := make(chan *fakeTranscription, 2*liveASRMaxRecognizing)
					sink := &captureSink{changed: make(chan struct{}, 1)}
					s := (&localStackRuntime{log: testlog.New(t), liveASR: newFakeLiveASR(sessions)}).newSession(t.Context(), "bound", sink, true)
					s.conv = &fakeConversation{}
					t.Cleanup(func() {
						if err := s.close(); err != nil {
							t.Error(err)
						}
					})
					start := func() *fakeTranscription {
						f := newFakeTranscription()
						sessions <- f
						u := s.startLiveUtterance()
						if u == nil {
							t.Fatal(liveErrors(t, sink))
						}
						u.audio <- liveASRAudio{pcm: []byte{0, 0}, end: true}
						<-f.committed
						return f
					}
					// A slow first recognition holds every later transcript.
					slow := start()
					for range liveASRMaxRecognizing {
						start().final("Later.", true)
						synctest.Wait()
					}
					for range liveASRMaxRecognizing - 1 {
						start()
					}
					if s.startLiveUtterance() != nil {
						t.Fatal("exceeded recognizer bound")
					}
					if got := liveErrors(t, sink); len(got) != 1 || got[0] != "asr: speech recognition is busy with earlier utterances; please repeat" {
						t.Fatal(got)
					}
					slow.final("First.", true)
				})
			})
			t.Run("full queue names its cause", func(t *testing.T) {
				t.Parallel()
				// Recognizers are built in the bubble, so their channels block durably.
				for name, tc := range map[string]struct {
					asr  func() *liveASR
					want string
				}{
					"recognizer unavailable": {func() *liveASR { return newFakeLiveASR(make(chan *fakeTranscription)) }, "asr: no speech recognizer became available; please repeat"},
					"recognition behind":     {func() *liveASR { return newLiveASR(&stalledTranscriber{}, "fake-model") }, "asr: speech recognition fell behind; please repeat"},
				} {
					t.Run(name, func(t *testing.T) {
						t.Parallel()
						synctest.Test(t, func(t *testing.T) {
							sink := &captureSink{changed: make(chan struct{}, 1)}
							s := (&localStackRuntime{log: testlog.New(t), liveASR: tc.asr()}).newSession(t.Context(), "bounded", sink, true)
							s.conv = &fakeConversation{}
							t.Cleanup(func() {
								if err := s.close(); err != nil {
									t.Error(err)
								}
							})
							start := time.Now()
							for range liveASRQueueFrames + 20 {
								if err := s.acceptMicPCM(t.Context(), loudPCM(20)); err != nil {
									t.Fatal(err)
								}
								synctest.Wait()
							}
							if time.Since(start) > time.Second {
								t.Fatal("RTP capture blocked on network")
							}
							if got := liveErrors(t, sink); len(got) != 1 || got[0] != tc.want {
								t.Fatal(got)
							}
						})
					})
				}
			})
		})

		t.Run("staged audio reports each speech onset once", func(t *testing.T) {
			t.Parallel()
			sink := &captureSink{}
			s := (&localStackRuntime{log: testlog.New(t), stagedAudio: true}).newSession(t.Context(), "onset", sink, true)
			t.Cleanup(func() { _ = s.close() })
			mustAcceptMic(t, s, loudPCM(200))
			mustAcceptMic(t, s, loudPCM(200))
			// Speech while client-owned output may play is also a barge-in.
			if got := sink.kinds(); kindCount(got, voicev3.MessageKindUserSpeechStarted) != 1 || got[0] != voicev3.MessageKindUserSpeechStarted {
				t.Fatalf("kinds = %v, want one user.speech.started, first, for one utterance", got)
			}
		})

		t.Run("streams reasoning before speech", func(t *testing.T) {
			t.Parallel()
			const reasoning = "Weigh both dates. Compare them. "
			const answer = "The first date is earlier."
			setup := mustJSON(t, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "Answer briefly."},
			})
			synctest.Test(t, func(t *testing.T) {
				backend := newTestLocalStackBackend(t, newFixedLiveASR("(local speech input)"), fixedConversationLLM{conv: reasoningConversation{}}, placeholderTTS{})
				sink := &captureSink{}
				sess, err := backend.connect(t.Context(), "reasoning voice", sink)
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = sess.close() })
				if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
					t.Fatal(err)
				}
				mustAcceptMic(t, sess, loudPCM(200))
				mustAcceptMic(t, sess, silencePCM(vadSilenceHangoverMS+vadFrameMS))
				waitForKind(t, sink, voicev3.MessageKindSpeechEnded)
				kinds := sink.kinds()
				firstReasoning, firstSpeech := slices.Index(kinds, voicev3.MessageKindReasoningDelta), slices.Index(kinds, voicev3.MessageKindSpeechStarted)
				if firstReasoning < 0 || firstReasoning > firstSpeech {
					t.Fatalf("kinds = %v, want reasoning before speech", kinds)
				}
				if got := sink.reasoningText(); got != reasoning {
					t.Fatalf("reasoning = %q, want %q", got, reasoning)
				}
				if got := sink.assistantText(); got != answer {
					t.Fatalf("spoken text = %q, want %q", got, answer)
				}
			})
		})
	})

	t.Run("handleTextStep", func(t *testing.T) {
		t.Parallel()
		t.Run("generation failure reaches client", func(t *testing.T) {
			t.Parallel()
			for _, cancelled := range []bool{false, true} {
				t.Run(fmt.Sprintf("cancelled=%t", cancelled), func(t *testing.T) {
					t.Parallel()
					ctx, cancel := context.WithCancel(t.Context())
					t.Cleanup(cancel)
					if cancelled {
						cancel()
					}
					sink := &captureSink{}
					s := &localStackSession{log: testlog.New(t), id: "llm-error", sink: sink, baseCtx: t.Context()}
					step := newLLMStep(nil, llmReply{}, errors.New("http 400: upstream refused the request"))
					s.handleTextStep(ctx, &fakeConversation{}, step, "")
					if cancelled {
						if got := sink.kinds(); len(got) != 0 {
							t.Fatalf("cancelled turn messages = %v", got)
						}
						return
					}
					if got := sink.kinds(); !slices.Equal(got, []voicev3.MessageKind{voicev3.MessageKindError}) {
						t.Fatalf("messages = %v, want error", got)
					}
					var msg voicev3.Error
					if err := json.Unmarshal(sink.msgs[0], &msg); err != nil {
						t.Fatal(err)
					}
					if msg.Message != "llm: http 400: upstream refused the request" || !msg.Recoverable {
						t.Fatalf("error = %+v, want a recoverable error naming the cause", msg)
					}
				})
			}
		})
	})

	t.Run("startUserMessage", func(t *testing.T) {
		t.Parallel()
		t.Run("closed session rejects turns", func(t *testing.T) {
			t.Parallel()
			runtime := &localStackRuntime{log: testlog.New(t), llm: fixedConversationLLM{conv: &fakeConversation{}}}
			sess := runtime.newSession(t.Context(), "closed", &captureSink{}, true)
			setup, err := json.Marshal(voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "be terse"},
			})
			if err != nil {
				t.Fatal(err)
			}
			if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			if err := sess.close(); err != nil {
				t.Fatal(err)
			}
			sess.startUserMessage(t.Context(), "after close")
		})

		t.Run("streams reasoning before text", func(t *testing.T) {
			t.Parallel()
			const reasoning = "Weigh both dates. Compare them. "
			const answer = "The first date is earlier."
			setup := mustJSON(t, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "Answer briefly."},
			})
			runtime := &localStackRuntime{log: testlog.New(t), llm: fixedConversationLLM{conv: reasoningConversation{}}}
			sink := &captureSink{}
			sess := runtime.newSession(t.Context(), "reasoning text", sink, true)
			t.Cleanup(func() { _ = sess.close() })
			if err := sess.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			sess.startUserMessage(t.Context(), "Which date is earlier?")
			waitForKind(t, sink, voicev3.MessageKindAssistantTextDelta)
			kinds := sink.kinds()
			firstReasoning, firstText := slices.Index(kinds, voicev3.MessageKindReasoningDelta), slices.Index(kinds, voicev3.MessageKindAssistantTextDelta)
			if firstReasoning < 0 || firstReasoning > firstText {
				t.Fatalf("kinds = %v, want reasoning before assistant text", kinds)
			}
			if got := sink.reasoningText(); got != reasoning {
				t.Fatalf("reasoning = %q, want %q", got, reasoning)
			}
			if got := sink.assistantText(); got != answer {
				t.Fatalf("assistant text = %q, want %q", got, answer)
			}
		})

		t.Run("conversation admission failure is session scoped", func(t *testing.T) {
			t.Parallel()
			sink := &captureSink{}
			s := &localStackSession{log: testlog.New(t), id: "admission", sink: sink, baseCtx: t.Context(), conv: &failingConversation{
				userErr: errors.New("http 400: bad request\nwith detail"),
			}}
			s.startUserMessage(t.Context(), "hello")
			if got := recoverableError(t, sink).Message; got != "llm: http 400: bad request with detail" {
				t.Fatalf("message = %q", got)
			}
		})
	})

	t.Run("speak", func(t *testing.T) {
		t.Parallel()
		t.Run("valid", func(t *testing.T) {
			t.Parallel()
			firstChunk := make(chan struct{})
			releaseSecondChunk := make(chan struct{})
			sink := &captureSink{}
			s := &localStackSession{
				log:     testlog.New(t),
				id:      "tts-stream",
				sink:    sink,
				baseCtx: t.Context(),
				tts:     blockingTTS{firstChunk: firstChunk, releaseSecondChunk: releaseSecondChunk},
			}
			done := make(chan struct{})
			var workers sync.WaitGroup
			var release sync.Once
			t.Cleanup(func() { release.Do(func() { close(releaseSecondChunk) }); workers.Wait() })
			workers.Go(func() {
				s.speak(t.Context(), "hello", "")
				close(done)
			})
			select {
			case <-firstChunk:
			case <-time.After(time.Second):
				t.Fatal("timed out waiting for first streamed TTS chunk")
			}
			if got := sink.pcmLen(); got != 2 {
				t.Fatalf("pcmLen = %d, want first chunk before synthesis completes", got)
			}
			release.Do(func() { close(releaseSecondChunk) })
			select {
			case <-done:
			case <-time.After(time.Second):
				t.Fatal("timed out waiting for speak to finish")
			}
			if got := sink.pcmLen(); got != 4 {
				t.Fatalf("pcmLen = %d, want both streamed chunks", got)
			}
		})

		t.Run("error", func(t *testing.T) {
			t.Parallel()
			ttsCalled := make(chan struct{})
			sink := &captureSink{}
			s := &localStackSession{
				log:     testlog.New(t),
				id:      "tts-error",
				sink:    sink,
				baseCtx: t.Context(),
				tts:     failingTTS{called: ttsCalled},
			}
			s.speak(t.Context(), "hello", "")
			select {
			case <-ttsCalled:
			default:
				t.Fatal("TTS was not called")
			}
			if kinds := sink.kinds(); !slices.Equal(kinds, []voicev3.MessageKind{voicev3.MessageKindError}) {
				t.Fatalf("kinds = %v, want error without speech events after TTS failure", kinds)
			}
			if sink.pcmLen() != 0 {
				t.Fatal("assistant audio produced after TTS failure")
			}
			if sink.wasCanceled() {
				t.Fatal("TTS failure must not cancel the whole session")
			}
		})
	})

	t.Run("startAdmittedStep", func(t *testing.T) {
		t.Parallel()
		t.Run("staged audio correlates late speech", func(t *testing.T) {
			t.Parallel()
			sink := &correlationSink{events: make(chan struct{}, 1)}
			release := make(chan struct{})
			runtime := &localStackRuntime{log: testlog.New(t), tts: delayedCorrelationTTS{release: release}, stagedAudio: true}
			s := runtime.newSession(t.Context(), "late-speech", sink, false)
			var once sync.Once
			t.Cleanup(func() {
				once.Do(func() { close(release) })
				if err := s.close(); err != nil {
					t.Error(err)
				}
			})
			ctx, cancel := context.WithCancel(t.Context())
			step := llmStep{
				stream: slices.Values([]llmFragment{
					{text: "Hello."},
					{usage: &usageObservation{provider: "test", model: "test", counts: genai.Usage{InputTokens: 12, OutputTokens: 3}}},
				}),
				finish: func() (llmReply, error) { return llmReply{text: "Hello."}, nil },
			}
			s.startAdmittedStep(ctx, &fakeConversation{}, step, cancel, false)
			sink.waitKind(t, voicev3.MessageKindSessionUsage)
			if slices.Contains(sink.kinds(), voicev3.MessageKindAssistantTextDelta) {
				t.Fatal("assistant text emitted before delayed TTS produced audio")
			}
			once.Do(func() { close(release) })
			sink.waitKind(t, voicev3.MessageKindSpeechEnded)
			sink.mu.Lock()
			t.Cleanup(sink.mu.Unlock)
			var usage voicev3.SessionUsage
			var text voicev3.AssistantTextDelta
			var transcript voicev3.TranscriptDelta
			for _, data := range sink.msgs {
				var header struct {
					Kind voicev3.MessageKind `json:"kind"`
				}
				if err := json.Unmarshal(data, &header); err != nil {
					t.Fatal(err)
				}
				switch header.Kind {
				case voicev3.MessageKindSessionUsage:
					if err := json.Unmarshal(data, &usage); err != nil {
						t.Fatal(err)
					}
				case voicev3.MessageKindAssistantTextDelta:
					if err := json.Unmarshal(data, &text); err != nil {
						t.Fatal(err)
					}
				case voicev3.MessageKindTranscriptDelta:
					if err := json.Unmarshal(data, &transcript); err != nil {
						t.Fatal(err)
					}
				default:
				}
			}
			if usage.ResponseID == "" || usage.ResponseID != text.ResponseID || text.ResponseID != transcript.ResponseID || usage.ResponseUsage == nil || *usage.ResponseUsage.InputTokens != 12 {
				t.Fatalf("usage=%+v text=%+v transcript=%+v", usage, text, transcript)
			}
		})
	})

	t.Run("deliverToolResult", func(t *testing.T) {
		t.Parallel()
		t.Run("admission failure is session scoped", func(t *testing.T) {
			t.Parallel()
			sink := &captureSink{}
			s := &localStackSession{
				log:         testlog.New(t),
				id:          "tool-admission",
				sink:        sink,
				baseCtx:     t.Context(),
				outstanding: map[string]sessionToolCall{"call-1": {name: "lookup", conv: &failingConversation{toolResultErr: errors.New("http 500")}}},
			}
			s.deliverToolResult(t.Context(), toolResultMsg{id: "call-1", name: "lookup"})
			if got := recoverableError(t, sink).Message; got != "llm: http 500" {
				t.Fatalf("message = %q", got)
			}
		})

		t.Run("mismatch is session scoped", func(t *testing.T) {
			t.Parallel()
			sink := &captureSink{}
			s := &localStackSession{log: testlog.New(t), id: "tool-mismatch", sink: sink, baseCtx: t.Context()}
			s.deliverToolResult(t.Context(), toolResultMsg{id: "call-1", name: "lookup"})
			if got := recoverableError(t, sink).Message; got != "tool: unknown, duplicate or mismatched result" {
				t.Fatalf("message = %q", got)
			}
		})
	})

	t.Run("close", func(t *testing.T) {
		t.Parallel()
		t.Run("stops pending recognition", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
			t.Cleanup(cancel)
			first, second := newFakeTranscription(), newFakeTranscription()
			recognitions := make(chan *fakeTranscription, 2)
			recognitions <- first
			recognitions <- second
			backend := newTestLocalStackBackend(t, newFakeLiveASR(recognitions), echoLLM{}, &recordingTTS{})
			sink := &barrierSink{messages: make(chan []byte, 20)}
			sess := as[*localStackRuntime](t, stackVariant(t, backend, gatewaySpeechConfig()).loaded).newSession(ctx, "asr-shutdown", sink, false)
			if err := sess.acceptClientMessage(ctx, mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})); err != nil {
				t.Fatal(err)
			}
			for _, recognition := range []*fakeTranscription{first, second} {
				mustAcceptMic(t, sess, loudPCM(200))
				mustAcceptMic(t, sess, silencePCM(vadSilenceHangoverMS+vadFrameMS))
				select {
				case <-recognition.committed:
				case <-ctx.Done():
					t.Fatal("utterance was not committed")
				}
			}
			// The second transcript waits behind the first, which never completes.
			second.final("Second.", true)
			if err := sess.close(); err != nil {
				t.Fatal(err)
			}
			for _, recognition := range []*fakeTranscription{first, second} {
				select {
				case <-recognition.closed:
				default:
					t.Fatal("recognition session leaked")
				}
			}
			if sink.assistantText() != "" || kindCount(sink.kinds(), voicev3.MessageKindTranscriptDelta) != 0 {
				t.Fatal("shutdown utterance reached the conversation")
			}
		})
	})
}

// correlationSink notifies asynchronous correlation tests after recording events.
type correlationSink struct {
	captureSink

	events chan struct{}
}

func (s *correlationSink) sendGatewayMessage(ctx context.Context, data []byte) error {
	if err := s.captureSink.sendGatewayMessage(ctx, data); err != nil {
		return err
	}
	select {
	case s.events <- struct{}{}:
	default:
	}
	return nil
}

func (s *correlationSink) waitKind(t *testing.T, kind voicev3.MessageKind) {
	s.waitKindCount(t, kind, 1)
}

func (s *correlationSink) waitKindCount(t *testing.T, kind voicev3.MessageKind, count int) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	t.Cleanup(cancel)
	for {
		found := 0
		for _, got := range s.kinds() {
			if got == kind {
				found++
			}
		}
		if found >= count {
			return
		}
		select {
		case <-s.events:
		case <-ctx.Done():
			t.Fatalf("waiting for %d %s events: %v", count, kind, ctx.Err())
		}
	}
}

// delayedCorrelationTTS holds the first PCM until usage has reached the client.
type delayedCorrelationTTS struct {
	anyLanguage
	noVoiceSelection

	release <-chan struct{}
}

func (d delayedCorrelationTTS) synthesize(ctx context.Context, _, _, _ string) iter.Seq2[[]byte, error] {
	return func(yield func([]byte, error) bool) {
		select {
		case <-d.release:
			yield([]byte{1, 2}, nil)
		case <-ctx.Done():
		}
	}
}

// recoverableError returns the only message in sink, which must be a recoverable error.
func recoverableError(t *testing.T, sink *captureSink) voicev3.Error {
	if got := sink.kinds(); !slices.Equal(got, []voicev3.MessageKind{voicev3.MessageKindError}) {
		t.Fatalf("messages = %v, want one error", got)
	}
	var msg voicev3.Error
	if err := json.Unmarshal(sink.msgs[0], &msg); err != nil {
		t.Fatal(err)
	}
	if !msg.Recoverable {
		t.Fatalf("error = %+v, want recoverable", msg)
	}
	return msg
}

// failingConversation fails admission before any generation step exists.
type failingConversation struct {
	fakeConversation

	userErr       error
	toolResultErr error
}

func (c *failingConversation) user(context.Context, string) (llmStep, error) {
	return llmStep{}, c.userErr
}

func (c *failingConversation) toolResult(context.Context, string, string, jsontext.Value) (llmStep, error) {
	return llmStep{}, c.toolResultErr
}

func TestTurnErrorDetail(t *testing.T) {
	t.Parallel()
	cases := []struct {
		name string
		in   string
		want string
	}{
		{
			name: "keeps the provider text",
			in:   `Post "https://llm.example/v1/chat?key=abc123": dial tcp: refused`,
			want: `Post "https://llm.example/v1/chat?key=abc123": dial tcp: refused`,
		},
		{
			name: "keeps text without a URL",
			in:   "http 400: insufficient tool messages",
			want: "http 400: insufficient tool messages",
		},
		{
			name: "normalizes whitespace and control characters",
			in:   "first\n\tsecond\x00  third\x1b",
			want: "first second third",
		},
		{
			name: "bounds length",
			in:   strings.Repeat("é", 210),
			want: strings.Repeat("é", 199) + "…",
		},
		{
			name: "empty error",
			in:   "",
			want: "",
		},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			t.Parallel()
			if got := turnErrorDetail(errors.New(c.in)); got != c.want {
				t.Fatalf("turnErrorDetail() = %q, want %q", got, c.want)
			}
		})
	}
}

func finishLLMStep(t *testing.T, step llmStep) (reply llmReply, deltas []string) {
	deltas = collectLLMText(step)
	reply, err := step.finish()
	if err != nil {
		t.Fatal(err)
	}
	return reply, deltas
}

// collectLLMText drains a step and returns its assistant text fragments.
func collectLLMText(step llmStep) []string {
	var text []string
	for fragment := range step.stream {
		if fragment.text != "" {
			text = append(text, fragment.text)
		}
	}
	return text
}

type geminiSpeechTestTransport struct{ t *testing.T }

func (tr geminiSpeechTestTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	var request struct {
		Model            string `json:"model"`
		GenerationConfig struct {
			SpeechConfig []struct {
				Voice string `json:"voice"`
			} `json:"speech_config"`
		} `json:"generation_config"`
	}
	if err := json.UnmarshalRead(r.Body, &request); err != nil {
		return nil, err
	}
	if request.Model != "gemini-3.8-flash-lite-tts" || len(request.GenerationConfig.SpeechConfig) != 1 || request.GenerationConfig.SpeechConfig[0].Voice != "Kore" {
		tr.t.Errorf("speech request %+v", request)
	}
	body := "data: {\"event_type\":\"step.delta\",\"delta\":{\"type\":\"audio\",\"data\":\"AQACAA==\",\"mime_type\":\"audio/l16\",\"sample_rate\":24000,\"channels\":1}}\n\ndata: {\"event_type\":\"interaction.completed\",\"interaction\":{\"status\":\"completed\"}}\n\n"
	return &http.Response{StatusCode: http.StatusOK, Header: http.Header{"Content-Type": {"text/event-stream"}}, Body: io.NopCloser(strings.NewReader(body)), Request: r}, nil
}

type cleanupGenAIProvider struct {
	fakeGenAIProvider

	pingErr  error
	closeErr error
	closed   bool
}

func (p *cleanupGenAIProvider) Ping(context.Context) error { return p.pingErr }

func (p *cleanupGenAIProvider) Close() error {
	p.closed = true
	return p.closeErr
}

// --- test doubles and helpers ---

type captureSink struct {
	changed  chan struct{}
	mu       sync.Mutex
	ready    bool
	msgs     [][]byte
	pcm      []byte
	canceled bool
}

func (c *captureSink) backendReady(context.Context) {
	c.mu.Lock()
	c.ready = true
	c.mu.Unlock()
}

func (c *captureSink) sendGatewayMessage(_ context.Context, data []byte) error {
	c.mu.Lock()
	c.msgs = append(c.msgs, slices.Clone(data))
	if c.changed != nil {
		select {
		case c.changed <- struct{}{}:
		default:
		}
	}
	c.mu.Unlock()
	return nil
}

func (c *captureSink) sendGatewayError(ctx context.Context, message string) {
	c.reportError(ctx, message, false)
}

func (c *captureSink) sendTurnError(ctx context.Context, message string) {
	c.reportError(ctx, message, true)
}

func (c *captureSink) reportError(ctx context.Context, message string, recoverable bool) {
	_ = c.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev3.Error{
		Kind: voicev3.MessageKindError, Message: message, Recoverable: recoverable,
	}))
}

func (c *captureSink) cancelSession() {
	c.mu.Lock()
	c.canceled = true
	c.mu.Unlock()
}

func (c *captureSink) addAssistantPCM(pcm []byte) {
	c.mu.Lock()
	c.pcm = append(c.pcm, pcm...)
	c.mu.Unlock()
}

func (c *captureSink) clearAssistantAudio() {
	c.mu.Lock()
	c.pcm = nil
	c.mu.Unlock()
}

func (c *captureSink) isReady() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.ready
}

func (c *captureSink) wasCanceled() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.canceled
}

func (c *captureSink) pcmLen() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return len(c.pcm)
}

func (c *captureSink) kinds() []voicev3.MessageKind {
	c.mu.Lock()
	defer c.mu.Unlock()
	kinds := make([]voicev3.MessageKind, 0, len(c.msgs))
	for _, m := range c.msgs {
		var env voicev3.MessageEnvelope
		if json.Unmarshal(m, &env) == nil {
			kinds = append(kinds, env.Kind)
		}
	}
	return kinds
}

func (c *captureSink) reasoningText() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	var out strings.Builder
	for _, m := range c.msgs {
		var msg voicev3.ReasoningDelta
		if json.Unmarshal(m, &msg) == nil && msg.Kind == voicev3.MessageKindReasoningDelta {
			out.WriteString(msg.Text)
		}
	}
	return out.String()
}

func (c *captureSink) assistantText() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	var out strings.Builder
	for _, m := range c.msgs {
		var env voicev3.MessageEnvelope
		if json.Unmarshal(m, &env) != nil || env.Kind != voicev3.MessageKindAssistantTextDelta {
			continue
		}
		var msg voicev3.AssistantTextDelta
		if json.Unmarshal(m, &msg) == nil {
			out.WriteString(msg.Text)
		}
	}
	return out.String()
}

// toolCancels returns the IDs of the tool.cancel messages, in order.
func (c *captureSink) toolCancels(t *testing.T) []string {
	c.mu.Lock()
	defer c.mu.Unlock()
	var ids []string
	for _, m := range c.msgs {
		var msg voicev3.ToolCancel
		if err := json.Unmarshal(m, &msg); err != nil {
			t.Fatal(err)
		}
		if msg.Kind == voicev3.MessageKindToolCancel {
			ids = append(ids, msg.ID)
		}
	}
	return ids
}

func (c *captureSink) turnStates() []voicev3.TurnState {
	c.mu.Lock()
	defer c.mu.Unlock()
	var states []voicev3.TurnState
	for _, m := range c.msgs {
		var msg voicev3.TurnStatus
		if json.Unmarshal(m, &msg) == nil && msg.Kind == voicev3.MessageKindTurnStatus {
			states = append(states, msg.State)
		}
	}
	return states
}

func waitForTurnStates(t *testing.T, sink *captureSink, count int) {
	waitForKindCount(t, sink, voicev3.MessageKindTurnStatus, count)
}

func decodeToolCall(t *testing.T, sink *captureSink) voicev3.ToolCall {
	sink.mu.Lock()
	defer sink.mu.Unlock()
	for _, m := range sink.msgs {
		var env voicev3.MessageEnvelope
		if json.Unmarshal(m, &env) != nil || env.Kind != voicev3.MessageKindToolCall {
			continue
		}
		var call voicev3.ToolCall
		if err := json.Unmarshal(m, &call); err != nil {
			t.Fatal(err)
		}
		return call
	}
	t.Fatal("no tool.call captured")
	return voicev3.ToolCall{}
}

func waitForKind(t *testing.T, sink *captureSink, kind voicev3.MessageKind) {
	waitForKindCount(t, sink, kind, 1)
}

func waitForKindCount(t *testing.T, sink *captureSink, kind voicev3.MessageKind, count int) {
	sink.mu.Lock()
	if sink.changed == nil {
		sink.changed = make(chan struct{}, 1)
	}
	changed := sink.changed
	sink.mu.Unlock()
	timer := time.NewTimer(3 * time.Second)
	t.Cleanup(func() { timer.Stop() })
	for {
		kinds := sink.kinds()
		if kindCount(kinds, kind) >= count {
			return
		}
		select {
		case <-changed:
		case <-timer.C:
			t.Fatalf("timed out waiting for %d %s messages; got %v", count, kind, kinds)
		}
	}
}

func kindCount(kinds []voicev3.MessageKind, want voicev3.MessageKind) int {
	count := 0
	for _, kind := range kinds {
		if kind == want {
			count++
		}
	}
	return count
}

func mustAcceptMic(t *testing.T, sess backendSession, pcm []byte) {
	if err := sess.acceptMicPCM(t.Context(), pcm); err != nil {
		t.Fatal(err)
	}
}

// as returns v as a T and fails the test when v holds another type.
func as[T any](t testing.TB, v any) T {
	x, ok := v.(T)
	if !ok {
		t.Fatalf("got %T, want %T", v, x)
	}
	return x
}

func mustJSON(t *testing.T, v any) []byte {
	data, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func loudPCM(ms int) []byte {
	return loudPCMAt(defaultInputSampleRate, ms)
}

// loudPCMAt is a 300 Hz tone of ms milliseconds at rate.
func loudPCMAt(rate, ms int) []byte {
	samples := rate * ms / 1000
	b := make([]byte, samples*2)
	for i := range samples {
		v := int16(8000 * math.Sin(2*math.Pi*300*float64(i)/float64(rate)))
		binary.LittleEndian.PutUint16(b[i*2:], uint16(v)) //nolint:gosec // PCM int16→uint16 reinterpret
	}
	return b
}

func silencePCM(ms int) []byte {
	return make([]byte, defaultInputSampleRate*2*ms/1000)
}

type echoLLM struct{}

func (echoLLM) newConversation(string, []voicev3.ToolDeclaration, bool) llmConversation {
	return echoConv{}
}

type echoConv struct{}

func (echoConv) user(_ context.Context, text string) (llmStep, error) {
	return newLLMStep([]string{"echo: " + text}, llmReply{text: "echo: " + text}, nil), nil
}

func (echoConv) toolResult(context.Context, string, string, jsontext.Value) (llmStep, error) {
	return newLLMStep([]string{"done"}, llmReply{text: "done"}, nil), nil
}

func (echoConv) addContext(string) {}

func (c echoConv) respond(ctx context.Context) (llmStep, error) { return c.user(ctx, "") }

// blockingLLM generates until its turn is cancelled and reports each end.
type blockingLLM struct{ finished chan struct{} }

func (l *blockingLLM) newConversation(string, []voicev3.ToolDeclaration, bool) llmConversation {
	return l
}

func (l *blockingLLM) user(ctx context.Context, _ string) (llmStep, error) {
	return llmStep{
		stream: func(func(llmFragment) bool) { <-ctx.Done() },
		finish: func() (llmReply, error) {
			l.finished <- struct{}{}
			return llmReply{}, ctx.Err()
		},
	}, nil
}

func (l *blockingLLM) toolResult(ctx context.Context, _, _ string, _ jsontext.Value) (llmStep, error) {
	return l.user(ctx, "")
}

func (l *blockingLLM) addContext(string) {}

func (l *blockingLLM) respond(ctx context.Context) (llmStep, error) { return l.user(ctx, "") }

type longTTS struct {
	anyLanguage
	noVoiceSelection

	ms int
}

func (t longTTS) synthesize(context.Context, string, string, string) iter.Seq2[[]byte, error] {
	return func(yield func([]byte, error) bool) {
		yield(make([]byte, backendOutputSampleRate*2*t.ms/1000), nil)
	}
}

type failingTTS struct {
	anyLanguage
	noVoiceSelection

	called chan struct{}
}

func (t failingTTS) synthesize(context.Context, string, string, string) iter.Seq2[[]byte, error] {
	return func(yield func([]byte, error) bool) {
		close(t.called)
		yield(nil, errors.New("synthesis failed"))
	}
}

type blockingTTS struct {
	anyLanguage
	noVoiceSelection

	firstChunk         chan struct{}
	releaseSecondChunk chan struct{}
}

func (t blockingTTS) synthesize(context.Context, string, string, string) iter.Seq2[[]byte, error] {
	return func(yield func([]byte, error) bool) {
		if !yield([]byte{1, 2}, nil) {
			return
		}
		close(t.firstChunk)
		<-t.releaseSecondChunk
		yield([]byte{3, 4}, nil)
	}
}

type recordingTTS struct {
	anyLanguage
	noVoiceSelection

	mu    sync.Mutex
	texts []string
}

func (t *recordingTTS) synthesize(_ context.Context, _, _, text string) iter.Seq2[[]byte, error] {
	return func(yield func([]byte, error) bool) {
		t.mu.Lock()
		t.texts = append(t.texts, text)
		t.mu.Unlock()
		yield([]byte{1, 2}, nil)
	}
}

func (t *recordingTTS) textsSnapshot() []string {
	t.mu.Lock()
	defer t.mu.Unlock()
	return append([]string(nil), t.texts...)
}

// reasoningConversation reasons before every answer.
type reasoningConversation struct{}

func (reasoningConversation) user(context.Context, string) (llmStep, error) {
	return reasoningStep(), nil
}

func (reasoningConversation) toolResult(context.Context, string, string, jsontext.Value) (llmStep, error) {
	return reasoningStep(), nil
}

func (reasoningConversation) addContext(string) {}

func (c reasoningConversation) respond(ctx context.Context) (llmStep, error) { return c.user(ctx, "") }

func reasoningStep() llmStep {
	const answer = "The first date is earlier."
	return llmStep{
		stream: slices.Values([]llmFragment{
			{reasoning: "Weigh both dates. "},
			{reasoning: "Compare them. "},
			{text: answer},
		}),
		finish: func() (llmReply, error) { return llmReply{text: answer}, nil },
	}
}

type fixedConversationLLM struct{ conv llmConversation }

func (l fixedConversationLLM) newConversation(string, []voicev3.ToolDeclaration, bool) llmConversation {
	return l.conv
}

type fakeLLMStep struct {
	deltas []string
	reply  llmReply
	err    error
}

type fakeConversation struct {
	mu sync.Mutex

	userStep        fakeLLMStep
	toolResultStep  fakeLLMStep
	toolResultSteps []fakeLLMStep
	contexts        []string

	userCount       int
	toolResultCount int
	toolResultIDs   []string
}

func (c *fakeConversation) user(context.Context, string) (llmStep, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.userCount++
	return newLLMStep(c.userStep.deltas, c.userStep.reply, c.userStep.err), nil
}

func (c *fakeConversation) toolResult(_ context.Context, id, _ string, _ jsontext.Value) (llmStep, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.toolResultCount++
	c.toolResultIDs = append(c.toolResultIDs, id)
	if c.toolResultCount <= len(c.toolResultSteps) {
		step := c.toolResultSteps[c.toolResultCount-1]
		return newLLMStep(step.deltas, step.reply, step.err), nil
	}
	return newLLMStep(c.toolResultStep.deltas, c.toolResultStep.reply, c.toolResultStep.err), nil
}

func (c *fakeConversation) addContext(text string) {
	c.mu.Lock()
	c.contexts = append(c.contexts, text)
	c.mu.Unlock()
}

func (c *fakeConversation) contextsSnapshot() []string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return slices.Clone(c.contexts)
}

func (c *fakeConversation) userCalls() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.userCount
}

func (c *fakeConversation) toolResultCalls() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.toolResultCount
}

func (c *fakeConversation) toolResultIDsSnapshot() []string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return slices.Clone(c.toolResultIDs)
}

func (c *fakeConversation) respond(ctx context.Context) (llmStep, error) { return c.user(ctx, "") }

type fakeGenAICall struct {
	messages genai.Messages
	opts     []genai.GenOption
}

func (c *fakeGenAICall) hasSystemPrompt(prompt string) bool {
	for _, opt := range c.opts {
		v, ok := opt.(*genai.GenOptionText)
		if ok && v.SystemPrompt == prompt {
			return true
		}
	}
	return false
}

func (c *fakeGenAICall) hasTools() bool {
	for _, opt := range c.opts {
		v, ok := opt.(*genai.GenOptionTools)
		if ok && len(v.Tools) == 1 && v.Tools[0].Name == "tasks_list" {
			return true
		}
	}
	return false
}

type fakeGenAIProvider struct {
	base.NotImplemented

	firstReplies []genai.Reply
	usage        genai.Usage
	resultError  error

	mu    sync.Mutex
	calls []fakeGenAICall
}

func (p *fakeGenAIProvider) Close() error { return nil }

func (p *fakeGenAIProvider) Name() string { return "fake" }

func (p *fakeGenAIProvider) ModelID() string { return "fake-model" }

func (p *fakeGenAIProvider) OutputModalities() genai.Modalities {
	return genai.Modalities{scoreboard.ModalityText}
}

func (p *fakeGenAIProvider) Scoreboard() scoreboard.Score { return scoreboard.Score{} }

func (p *fakeGenAIProvider) HTTPClient() *http.Client { return nil }

func (p *fakeGenAIProvider) GenStream(ctx context.Context, msgs genai.Messages, opts ...genai.GenOption) (fragmentsSeq iter.Seq[genai.Reply], finish func() (genai.Result, error)) {
	p.mu.Lock()
	p.calls = append(p.calls, fakeGenAICall{
		messages: append(genai.Messages(nil), msgs...),
		opts:     append([]genai.GenOption(nil), opts...),
	})
	callCount := len(p.calls)
	p.mu.Unlock()

	var replies []genai.Reply
	if callCount == 1 {
		replies = slices.Clone(p.firstReplies)
		if replies == nil {
			replies = []genai.Reply{{ToolCall: genai.ToolCall{Name: "tasks_list", Arguments: `{"limit":1}`}}}
		}
	} else {
		replies = []genai.Reply{{Text: "Done."}}
	}
	fragments := append([]genai.Reply(nil), replies...)
	return func(yield func(genai.Reply) bool) {
			for i := range fragments {
				if !yield(fragments[i]) {
					return
				}
			}
		}, func() (genai.Result, error) {
			// Real providers reject invalid histories and stop on cancellation.
			if err := msgs.Validate(); err != nil {
				return genai.Result{}, err
			}
			if err := ctx.Err(); err != nil {
				return genai.Result{}, err
			}
			return genai.Result{Replies: replies, Usage: p.usage}, p.resultError
		}
}

func (p *fakeGenAIProvider) callsSnapshot() []fakeGenAICall {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]fakeGenAICall(nil), p.calls...)
}

type fakeManagedLlamaServer struct {
	url    string
	closed bool
}

func (s *fakeManagedLlamaServer) URL() string { return s.url }

func (s *fakeManagedLlamaServer) Close() error {
	s.closed = true
	return nil
}

type smokeLLM struct {
	text string
}

func (l *smokeLLM) newConversation(string, []voicev3.ToolDeclaration, bool) llmConversation {
	return &smokeLLMConversation{text: l.text}
}

type smokeLLMConversation struct {
	text string
}

func (c *smokeLLMConversation) user(context.Context, string) (llmStep, error) {
	return newLLMStep([]string{c.text}, llmReply{text: c.text}, nil), nil
}

func (c *smokeLLMConversation) toolResult(context.Context, string, string, jsontext.Value) (llmStep, error) {
	return newLLMStep([]string{c.text}, llmReply{text: c.text}, nil), nil
}

func (c *smokeLLMConversation) addContext(string) {}

func (c *smokeLLMConversation) respond(ctx context.Context) (llmStep, error) { return c.user(ctx, "") }

// newQwen3TTSFake declares the languages of model, served by a llama-server
// whose vocabulary holds the English and French Qwen3-TTS language tokens.
func newQwen3TTSFake(t *testing.T, model string) *llamaTTSAdapter {
	const prefix = "<|codec_language_"
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in llamacpp.TokenizeRequest
		if err := json.UnmarshalRead(r.Body, &in); err != nil || r.URL.Path != "/tokenize" || !in.WithPieces {
			t.Errorf("tokenize request %s %+v: %v", r.URL.Path, in, err)
			return
		}
		type token struct {
			ID    int    `json:"id"`
			Piece string `json:"piece"`
		}
		var tokens []token
		for name := range strings.SplitSeq(strings.TrimPrefix(in.Content, prefix), prefix) {
			if name == "english|>" || name == "french|>" {
				tokens = append(tokens, token{1, prefix + name})
			} else {
				tokens = append(tokens, token{2, "<|"}, token{3, "codec_language_" + name})
			}
		}
		if err := json.MarshalWrite(w, map[string][]token{"tokens": tokens}); err != nil {
			t.Error(err)
		}
	}))
	t.Cleanup(srv.Close)
	p, err := llamacpp.New(t.Context(), genai.ProviderOptionRemote(srv.URL))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := p.Close(); err != nil {
			t.Error(err)
		}
	})
	a, err := newLlamaTTSAdapter(t.Context(), testlog.New(t), p, model, "")
	if err != nil {
		t.Fatal(err)
	}
	return a
}

// languageTTS records the language its synthesis calls receive.
type languageTTS struct {
	anyLanguage
	noVoiceSelection

	got chan string
}

func (l languageTTS) synthesize(_ context.Context, lang, _, _ string) iter.Seq2[[]byte, error] {
	l.got <- lang
	return func(func([]byte, error) bool) {}
}

// llamaLauncher adapts a llama.cpp-only fake; any other engine fails the test.
func llamaLauncher(start func(ctx context.Context, model string, contextSize int) (managedServer, error)) serverLauncher {
	return func(ctx context.Context, spec serverSpec) (managedServer, error) {
		if spec.engine != engineLlamaCPP {
			return nil, fmt.Errorf("unexpected managed server %+v", spec)
		}
		return start(ctx, spec.model, spec.contextSize)
	}
}

// stalledTranscriber connects transcription sessions that never accept audio.
type stalledTranscriber struct {
	fakeTranscriber
}

func (p *stalledTranscriber) ConnectRealtime(context.Context, ...genai.RealtimeOption) (genai.RealtimeSession, error) {
	return stalledTranscription{newFakeTranscription()}, nil
}

type stalledTranscription struct {
	*fakeTranscription
}

func (stalledTranscription) Send(ctx context.Context, _ genai.RealtimeInput) error {
	<-ctx.Done()
	return ctx.Err()
}

// liveErrors returns the turn error messages sink received.
func liveErrors(t *testing.T, sink *captureSink) []string {
	sink.mu.Lock()
	defer sink.mu.Unlock()
	var out []string
	for _, raw := range sink.msgs {
		var msg voicev3.Error
		if err := json.Unmarshal(raw, &msg); err != nil {
			t.Fatal(err)
		}
		if msg.Kind == voicev3.MessageKindError {
			out = append(out, msg.Message)
		}
	}
	return out
}

func waitLiveDraft(t *testing.T, sink *captureSink, text string) {
	waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDraft, text, 1)
}

func waitLiveMessage(t *testing.T, sink *captureSink, kind voicev3.MessageKind, text string, count int) {
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	t.Cleanup(cancel)
	for {
		sink.mu.Lock()
		found := 0
		for _, raw := range sink.msgs {
			var msg struct {
				Kind voicev3.MessageKind `json:"kind"`
				Text string              `json:"text"`
			}
			if err := json.Unmarshal(raw, &msg); err != nil {
				sink.mu.Unlock()
				t.Fatal(err)
			}
			if msg.Kind == kind && (text == "" || msg.Text == text) {
				found++
			}
		}
		sink.mu.Unlock()
		if found >= count {
			return
		}
		select {
		case <-sink.changed:
		case <-ctx.Done():
			t.Fatalf("missing %s %q count%d", kind, text, count)
		}
	}
}

func TestLocalStackBackend(t *testing.T) {
	t.Parallel()
	t.Run("connect", func(t *testing.T) {
		t.Parallel()
		t.Run("independent speech stages", func(t *testing.T) {
			t.Parallel()
			for _, mode := range []voicev3.SpeechConfig{
				{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient},
				{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway},
				{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
				{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway},
			} {
				t.Run(string(mode.Input)+"/"+string(mode.Output), func(t *testing.T) {
					t.Parallel()
					ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
					t.Cleanup(cancel)
					b := newTestLocalStackBackend(t, newFixedLiveASR("Hello"), echoLLM{}, longTTS{ms: 1})
					sink := &captureSink{changed: make(chan struct{}, 1)}
					var session backendSession
					var err error
					if mode == clientSpeechConfig() {
						session = b.newTextSession(ctx, "mixed", sink)
					} else {
						session, err = b.connect(ctx, "mixed", sink)
					}
					if err != nil {
						t.Fatal(err)
					}
					t.Cleanup(func() { _ = session.close() })
					if err := session.acceptClientMessage(ctx, mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &mode})); err != nil {
						t.Fatal(err)
					}
					if !sink.isReady() {
						t.Fatal("configured session did not become ready")
					}
					if mode.Input == voicev3.SpeechLocationClient {
						if err := session.acceptMicPCM(ctx, loudPCM(200)); err == nil {
							t.Fatal("client recognition accepted microphone audio")
						}
						if err := session.acceptClientMessage(ctx, mustJSON(t, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Hello"})); err != nil {
							t.Fatal(err)
						}
					} else {
						if err := session.acceptMicPCM(ctx, loudPCM(200)); err != nil {
							t.Fatal(err)
						}
						if err := session.acceptMicPCM(ctx, silencePCM(300)); err != nil {
							t.Fatal(err)
						}
					}
					// A recognized utterance reports idle before its turn starts thinking.
					for states := sink.turnStates(); !slices.Contains(states, voicev3.TurnStateThinking) || states[len(states)-1] != voicev3.TurnStateIdle; states = sink.turnStates() {
						select {
						case <-sink.changed:
						case <-ctx.Done():
							t.Fatal(ctx.Err())
						}
					}
					if sink.assistantText() != "echo: Hello" {
						t.Fatalf("assistant text = %q", sink.assistantText())
					}
					if mode.Output == voicev3.SpeechLocationClient {
						if sink.pcmLen() != 0 || slices.Contains(sink.kinds(), voicev3.MessageKindSpeechStarted) || slices.Contains(sink.kinds(), voicev3.MessageKindSpeechEnded) {
							t.Fatal("client synthesis received gateway audio or speech events")
						}
						if mode.Input == voicev3.SpeechLocationGateway {
							before := kindCount(sink.kinds(), voicev3.MessageKindInterrupted)
							if err := session.acceptMicPCM(ctx, loudPCM(200)); err != nil {
								t.Fatal(err)
							}
							if kindCount(sink.kinds(), voicev3.MessageKindInterrupted) != before+1 {
								t.Fatal("new microphone onset did not interrupt client playback after generation idle")
							}
						}
					} else if sink.pcmLen() == 0 || !slices.Contains(sink.kinds(), voicev3.MessageKindSpeechStarted) {
						t.Fatal("gateway synthesis produced no audio")
					}
				})
			}
		})

		t.Run("unsupported setup does not initialize native or composed models", func(t *testing.T) {
			t.Parallel()
			p := newLocalStackPool(testlog.New(t), testRuntime)
			local := p.backend(poolTestConfig("text"))
			native := p.realtimeBackend(&voicegateway.RealtimeConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "must-not-start"})
			t.Cleanup(func() { _ = local.Close(); _ = native.Close() })
			for _, backend := range []backendConnector{local, native} {
				var s backendSession
				var err error
				if backend == local {
					s = local.newTextSession(t.Context(), "invalid", &captureSink{})
				} else {
					s, err = backend.connect(t.Context(), "invalid", &captureSink{})
				}
				if err != nil {
					t.Fatal(err)
				}
				for _, mode := range []voicev3.SpeechConfig{{Input: "invalid"}, {Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway}} {
					if err := s.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &mode})); err == nil {
						t.Fatalf("accepted unsupported mode %+v", mode)
					}
				}
				if err := s.close(); err != nil {
					t.Fatal(err)
				}
			}
			for _, entry := range p.entries {
				if entry.loaded != nil || entry.loading != nil || entry.users != 0 {
					t.Fatal("rejected setup initialized or pinned a runtime")
				}
			}
		})

		t.Run("mixed sessions share bounded residency", func(t *testing.T) {
			t.Parallel()
			// The remote llama.cpp synthesis stage is pinged and tokenized when it
			// loads. The test runs outside a synctest bubble because it dials.
			health := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/tokenize" {
					_, _ = io.WriteString(w, `{"tokens":[]}`)
					return
				}
				_, _ = io.WriteString(w, `{"status":"ok"}`)
			}))
			t.Cleanup(health.Close)
			cfg := poolTestConfig("mixed")
			cfg.TextOnly = false
			cfg.ASR = voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "asr"}
			cfg.TTS = voicegateway.TTSConfig{Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServer(health.URL), Model: "tts", Voice: "voice"}
			p := newLocalStackPool(testlog.New(t), voicegateway.RuntimeConfig{IdleTimeoutSeconds: 3600, MaxInstances: 1})
			b := p.backend(cfg)
			t.Cleanup(func() { _ = b.Close() })
			a, err := b.connect(t.Context(), "input", &captureSink{})
			if err != nil {
				t.Fatal(err)
			}
			if err := a.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient}})); err != nil {
				t.Fatal(err)
			}
			sink := &barrierSink{messages: make(chan []byte, 16)}
			c, err := b.connect(t.Context(), "output", sink)
			if err != nil {
				t.Fatal(err)
			}
			done := make(chan error, 1)
			go func() {
				done <- c.acceptClientMessage(t.Context(), mustGatewayServerMessage(&voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &voicev3.SpeechConfig{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway}}))
			}()
			var status voicev3.SessionStatus
			if err := json.Unmarshal(<-sink.messages, &status); err != nil {
				t.Fatal(err)
			}
			if status.Message != "Server is waiting for a free voice model slot…" {
				t.Fatalf("second mode bypassed pinned capacity: %+v", status)
			}
			if err := a.close(); err != nil {
				t.Fatal(err)
			}
			if err := <-done; err != nil {
				t.Fatal(err)
			}
			active := as[*localStackSession](t, as[*leasedLocalStackSession](t, as[*negotiatedStackSession](t, c).session).backendSession)
			if !active.clientInput || active.clientOutput || active.liveASR != nil || active.tts == nil {
				t.Fatal("second session inherited the first session's stages")
			}
			if err := c.close(); err != nil {
				t.Fatal(err)
			}
		})
	})

	t.Run("speechModes", func(t *testing.T) {
		t.Parallel()
		t.Run("unavailable configured default loads nothing", func(t *testing.T) {
			t.Parallel()
			cfg := voicegateway.PipelineConfig{
				ASR:            voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "asr"},
				LLM:            voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "llm"}},
				TTS:            voicegateway.TTSConfig{Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "tts", Voice: "voice"},
				UnavailableTTS: true,
			}
			p := newLocalStackPool(testlog.New(t), testRuntime)
			b := p.backend(&cfg)
			t.Cleanup(func() { _ = b.Close() })
			choice, err := backendChoice(t.Context(), b, "mixed", "Mixed")
			if err != nil {
				t.Fatal(err)
			}
			want := []voicev3.SpeechConfig{
				{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
				{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient},
			}
			if !slices.Equal(choice.SpeechModes, want) {
				t.Fatalf("available combinations = %+v", choice.SpeechModes)
			}
			s, err := b.connect(t.Context(), "default", &captureSink{})
			if err != nil {
				t.Fatal(err)
			}
			if err := s.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})); err == nil {
				t.Fatal("unavailable configured default silently changed speech ownership")
			}
			if err := s.close(); err != nil {
				t.Fatal(err)
			}
			for _, entry := range p.entries {
				if entry.loaded != nil {
					t.Fatal("unavailable default loaded a fallback runtime")
				}
			}
		})
	})

	t.Run("selectStages", func(t *testing.T) {
		t.Parallel()
		t.Run("compose unbundled recognition and language models", func(t *testing.T) {
			t.Parallel()
			requests := make(chan string, 8)
			// Each recognizer is a remote llama.cpp server; its transcription
			// sessions carry no model, so the server reports its own model.
			recognizer := func(model string) string {
				srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					switch r.URL.Path {
					case "/health":
						_, _ = io.WriteString(w, `{"status":"ok"}`)
					case "/v1/realtime":
						ws, err := websocket.Accept(w, r, nil)
						if err != nil {
							t.Error(err)
							return
						}
						defer func() { _ = ws.CloseNow() }()
						ctx := r.Context()
						writeRealtimeFixture(t, ctx, ws, `{"type":"session.created","session":{"type":"transcription","audio":{"input":{"format":{"type":"audio/pcm","rate":16000}}}}}`)
						for msg := readRealtimeFixture(t, ctx, ws); msg != nil && msg["type"] != "input_audio_buffer.commit"; msg = readRealtimeFixture(t, ctx, ws) {
						}
						requests <- "asr:" + model
						writeRealtimeFixture(t, ctx, ws, `{"type":"conversation.item.input_audio_transcription.completed","item_id":"u","transcript":"Hello"}`)
						_, _, _ = ws.Read(ctx)
					default:
						t.Errorf("unexpected request %s", r.URL.Path)
					}
				}))
				t.Cleanup(srv.Close)
				return srv.URL
			}
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/chat":
					var body struct {
						Model string `json:"model"`
					}
					if err := json.UnmarshalRead(r.Body, &body); err != nil {
						t.Error(err)
						return
					}
					requests <- "llm:" + body.Model
					w.Header().Set("Content-Type", "text/event-stream")
					_, _ = w.Write([]byte("data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"}}]}\n\ndata: [DONE]\n\n"))
				default:
					t.Errorf("unexpected request %s", r.URL.Path)
				}
			}))
			t.Cleanup(server.Close)
			p := newLocalStackPool(testlog.New(t), voicegateway.RuntimeConfig{IdleTimeoutSeconds: 3600, MaxInstances: 1})
			p.recognition = []voicegateway.ASRConfig{
				{ID: "asr-a", Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServer(recognizer("asr-a")), Model: "asr-a"},
				{ID: "asr-b", Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServer(recognizer("asr-b")), Model: "asr-b"},
			}
			for _, model := range []string{"llm-a", "llm-b"} {
				b := p.llmBackend(&voicegateway.LLMConfig{Provider: "openaicompatible", Server: voicegateway.ModelServer(server.URL + "/chat"), Model: model})
				t.Cleanup(func() {
					if err := b.Close(); err != nil {
						t.Error(err)
					}
				})
				for _, a := range p.recognition {
					sink := &realtimeEventSink{events: make(chan struct{}, 1)}
					s, err := b.connect(t.Context(), "independent", sink)
					if err != nil {
						t.Fatal(err)
					}
					setup := voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, RecognitionModelID: a.ID, Speech: &voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient}}
					if err := s.acceptClientMessage(t.Context(), mustJSON(t, setup)); err != nil {
						t.Fatal(err)
					}
					if err := s.acceptMicPCM(t.Context(), loudPCM(200)); err != nil {
						t.Fatal(err)
					}
					if err := s.acceptMicPCM(t.Context(), silencePCM(400)); err != nil {
						t.Fatal(err)
					}
					sink.waitForKind(t, voicev3.MessageKindAssistantTextDelta, 1)
					if got := <-requests; got != "asr:"+a.Model {
						t.Fatalf("recognition request = %s", got)
					}
					if got := <-requests; got != "llm:"+model {
						t.Fatalf("language request = %s", got)
					}
					active := as[*localStackSession](t, as[*leasedLocalStackSession](t, as[*negotiatedStackSession](t, s).session).backendSession)
					if active.tts != nil || !active.clientOutput {
						t.Fatal("browser output initialized synthesis")
					}
					if err := s.close(); err != nil {
						t.Fatal(err)
					}
				}
			}
			resident := 0
			for _, l := range p.entries {
				if l.owner != nil {
					resident++
				}
			}
			if resident != 1 {
				t.Fatalf("retained %d dynamic combinations after eviction", resident)
			}
		})

		t.Run("indivisible choices reject overrides before startup", func(t *testing.T) {
			t.Parallel()
			p := newLocalStackPool(testlog.New(t), testRuntime)
			fixed := p.backend(&voicegateway.PipelineConfig{ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "asr", ContextSize: 32768}, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "llm"}, ContextSize: 65536}})
			native := p.realtimeBackend(&voicegateway.RealtimeConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "audio"})
			t.Cleanup(func() { _ = fixed.Close(); _ = native.Close() })
			for _, b := range []backendConnector{fixed, native} {
				s, err := b.connect(t.Context(), "invalid", &captureSink{})
				if err != nil {
					t.Fatal(err)
				}
				if err := s.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, RecognitionModelID: "asr"})); err == nil {
					t.Fatal("accepted stage override on indivisible choice")
				}
				if err := s.close(); err != nil {
					t.Fatal(err)
				}
			}
			for _, l := range p.entries {
				if l.loaded != nil || l.loading != nil {
					t.Fatal("rejected override loaded models")
				}
			}
		})

		t.Run("canceled startup releases dynamic reservation", func(t *testing.T) {
			t.Parallel()
			p := newLocalStackPool(testlog.New(t), testRuntime)
			p.recognition = []voicegateway.ASRConfig{{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "asr", ContextSize: 32768}}
			b := p.llmBackend(&voicegateway.LLMConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "llm", ContextSize: 65536})
			t.Cleanup(func() { _ = b.Close() })
			ctx, cancel := context.WithCancel(t.Context())
			cancel()
			s, err := b.connect(ctx, "canceled", &captureSink{})
			if err != nil {
				t.Fatal(err)
			}
			if err := s.acceptClientMessage(ctx, mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})); !errors.Is(err, context.Canceled) {
				t.Fatalf("canceled setup = %v", err)
			}
			if err := s.close(); err != nil {
				t.Fatal(err)
			}
			if len(p.entries) != 1 {
				t.Fatal("canceled startup leaked dynamic entry")
			}
		})

		t.Run("invalid selection never loads models", func(t *testing.T) {
			t.Parallel()
			p := newLocalStackPool(testlog.New(t), testRuntime)
			p.recognition = []voicegateway.ASRConfig{{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "must-not-start", ContextSize: 32768}}
			p.synthesis = []voicegateway.TTSConfig{{Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "must-not-start", ContextSize: 32768}}
			b := p.llmBackend(&voicegateway.LLMConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "must-not-start", ContextSize: 65536})
			t.Cleanup(func() { _ = b.Close() })
			for _, setup := range []voicev3.SessionSetup{
				{RecognitionModelID: "unknown"},
				{SynthesisModelID: "unknown"},
				{RecognitionModelID: "ignored", Speech: &voicev3.SpeechConfig{Input: voicev3.SpeechLocationClient}},
				{SynthesisModelID: "ignored", Speech: &voicev3.SpeechConfig{Output: voicev3.SpeechLocationClient}},
			} {
				s, err := b.connect(t.Context(), "invalid", &captureSink{})
				if err != nil {
					t.Fatal(err)
				}
				setup.Kind = voicev3.MessageKindSessionSetup
				if err := s.acceptClientMessage(t.Context(), mustJSON(t, setup)); err == nil {
					t.Fatal("accepted invalid stage selection")
				}
				if err := s.close(); err != nil {
					t.Fatal(err)
				}
			}
			if len(p.entries) != 1 || p.entries[0].loaded != nil {
				t.Fatal("invalid selection initialized a runtime")
			}
		})

		t.Run("synthesis selection shares and releases cold dynamic entries", func(t *testing.T) {
			t.Parallel()
			p := newLocalStackPool(testlog.New(t), testRuntime)
			p.synthesis = []voicegateway.TTSConfig{
				{ID: "tts-a", Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "tts-a", Voice: "a"},
				{ID: "tts-b", Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "tts-b", Voice: "b"},
			}
			b := p.llmBackend(&voicegateway.LLMConfig{Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "llm"})
			t.Cleanup(func() { _ = b.Close() })
			speech := voicev3.SpeechConfig{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway}
			for _, a := range p.synthesis {
				l, err := b.selectStages(speech, &voicev3.SessionSetup{SynthesisModelID: a.ID})
				if err != nil {
					t.Fatal(err)
				}
				cfg := as[*voicegateway.PipelineConfig](t, l.cfg)
				if cfg.TTS.Model != a.Model || cfg.ASR != (voicegateway.ASRConfig{}) || cfg.LLM.Model != "llm" {
					t.Fatalf("composed stages = %+v", cfg)
				}
				same, err := b.selectStages(speech, &voicev3.SessionSetup{SynthesisModelID: a.ID})
				if err != nil {
					t.Fatal(err)
				}
				if same != l {
					t.Fatal("same combination did not share runtime entry")
				}
				same.releaseReference()
				l.releaseReference()
				if len(p.entries) != 1 {
					t.Fatal("cold dynamic combination leaked")
				}
			}
		})
	})
}

// placeholderLLM calls the first declared tool once, then answers with text.
type placeholderLLM struct{}

func (placeholderLLM) newConversation(_ string, tools []voicev3.ToolDeclaration, _ bool) llmConversation {
	return &placeholderConversation{tools: tools}
}

type placeholderConversation struct {
	tools      []voicev3.ToolDeclaration
	calledTool bool
}

func (c *placeholderConversation) user(_ context.Context, text string) (llmStep, error) {
	if len(c.tools) > 0 && !c.calledTool {
		c.calledTool = true
		return newLLMStep(nil, llmReply{toolCalls: []llmToolCall{{
			id:   "local-call-1",
			name: c.tools[0].Name,
			args: jsontext.Value(`{}`),
		}}}, nil), nil
	}
	return newLLMStep([]string{"You said: " + text}, llmReply{text: "You said: " + text}, nil), nil
}

func (c *placeholderConversation) toolResult(context.Context, string, string, jsontext.Value) (llmStep, error) {
	return newLLMStep([]string{"Done."}, llmReply{text: "Done."}, nil), nil
}

func (c *placeholderConversation) addContext(_ string) {}

func (c *placeholderConversation) respond(context.Context) (llmStep, error) {
	return newLLMStep([]string{"Service update received."}, llmReply{text: "Service update received."}, nil), nil
}

// placeholderTTS emits a quiet tone whose length scales with the text.
type placeholderTTS struct {
	anyLanguage
	noVoiceSelection
}

func (placeholderTTS) synthesize(_ context.Context, _, _, text string) iter.Seq2[[]byte, error] {
	return func(yield func([]byte, error) bool) {
		if text == "" {
			return
		}
		const (
			msPerChar = 2
			maxMS     = 4000
			toneHz    = 220.0
			amplitude = 3000.0
		)
		durationMS := max(min(len(text)*msPerChar, maxMS), vadFrameMS)
		samples := backendOutputSampleRate * durationMS / 1000
		pcm := make([]byte, samples*2)
		for i := range samples {
			v := int16(amplitude * math.Sin(2*math.Pi*toneHz*float64(i)/float64(backendOutputSampleRate)))
			binary.LittleEndian.PutUint16(pcm[i*2:], uint16(v)) //nolint:gosec // PCM int16→uint16 reinterpret
		}
		yield(pcm, nil)
	}
}
