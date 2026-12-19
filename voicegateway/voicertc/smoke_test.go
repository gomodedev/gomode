// Smoke tests for managed local-stack voice sessions and gateway tool calls.
//
// Run `make test-smoke`. To exercise managed llama.cpp ASR, LLM, and TTS alone:
// `go test -tags=smoke -run '^TestSmokeLlamaSpeech$' -v -timeout 30m ./voicegateway/voicertc`.
// Allow for cold runtime setup and model downloads; HF_HOME selects the shared model cache. A fully
// local stack needs stages without provider API keys. Linux CPU runs verify runtime integration.

// Copyright 2026 Marc-Antoine Ruel. All Rights Reserved. Use of this
// source code is governed by the GNU Affero General Public License v3 that
// can be found in the LICENSE file.

//go:build smoke

package voicertc

import (
	"bytes"
	"cmp"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/binary"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"

	"github.com/coder/websocket"
	"github.com/maruel/apisdkgen/apidto"
	"github.com/maruel/genai"
	"github.com/maruel/genaipy/providers/kittentts"
	"github.com/maruel/genaipy/providers/kittentts/kittenttssrv"
	"github.com/maruel/genaipy/providers/nemospeech"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/voicegateway"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// TestSmokeVoiceRTCLocalAudio verifies the managed local-stack ASR, LLM, and
// TTS paths with direct queries, managed tool calls, and WebRTC turns.
//
//nolint:paralleltest,contextcheck // Smoke tests isolate host directories with t.Setenv and share real model runtimes; each step bounds its calls by t.Context while runtimeCtx owns the runtimes.
func TestSmokeVoiceRTCLocalAudio(t *testing.T) {
	isolateSmokeHost(t)
	runtimeCtx, runtimeCancel := context.WithCancel(context.WithoutCancel(t.Context()))
	t.Cleanup(runtimeCancel)
	root := t

	var spokenPCM24 []byte
	var tts *kittenTTSAdapter
	var asr *liveASR
	var llm *genaiLLMAdapter

	t.Run("Audio", func(t *testing.T) {
		t.Run("TTS", func(t *testing.T) {
			startup := time.Now()
			srv, err := kittenttssrv.New(runtimeCtx, testlog.New(root), kittenttssrv.Config{Model: "KittenML/kitten-tts-2"})
			t.Logf("KittenTTS startup setup time, excluded from latency measurements: %s", smokeElapsed(startup))
			if err != nil {
				t.Fatal(err)
			}
			root.Cleanup(func() {
				if err := srv.Close(); err != nil {
					root.Fatal(err)
				}
			})
			adapter, err := newKittenTTSAdapter(srv.URL(), "KittenML/kitten-tts-2", kittentts.DefaultVoice)
			if err != nil {
				t.Fatal(err)
			}
			tts = adapter

			const smokeSentence = "I love bananas"
			synthesis := time.Now()
			var pcm []byte
			first := true
			for chunk, err := range adapter.synthesizer.Synthesize(t.Context(), kittentts.Voice{}, smokeSentence) {
				if err != nil {
					t.Fatal(err)
				}
				if first {
					first = false
					t.Logf("KittenTTS first-audio latency: %s", smokeElapsed(synthesis))
				}
				pcm = append(pcm, chunk...)
			}
			t.Logf("KittenTTS synthesis latency: %s", smokeElapsed(synthesis))
			if len(pcm) < backendOutputSampleRate {
				t.Fatalf("TTS PCM length = %d bytes, want at least %d", len(pcm), backendOutputSampleRate)
			}
			if energy := pcmS16LEEnergy(pcm); energy < 1_000 {
				t.Fatalf("TTS PCM energy = %.0f, want audible signal", energy)
			}
			spokenPCM24 = pcm
		})

		t.Run("ASR", func(t *testing.T) {
			if len(spokenPCM24) == 0 {
				t.Fatal("TTS did not produce ASR input")
			}
			startup := time.Now()
			var runtime io.Closer
			var err error
			asr, runtime, err = newLocalStackASR(runtimeCtx, &voicegateway.ASRConfig{Engine: voicegateway.ASREngineNemoSpeech, Server: voicegateway.ModelServerManaged, Model: string(nemospeech.ParakeetTDT)}, startTestServer(t))
			t.Logf("managed Parakeet TDT startup setup time, excluded from latency measurements: %s", smokeElapsed(startup))
			if err != nil {
				t.Fatal(err)
			}
			root.Cleanup(func() {
				if err := runtime.Close(); err != nil {
					root.Fatal(err)
				}
			})

			// The utterance is spoken at real time; latency includes its duration.
			transcription := time.Now()
			_, text, failed := smokeLiveUtterance(t, asr, "en", downsample24to16(spokenPCM24))
			t.Logf("Parakeet TDT utterance to transcript latency: %s", smokeElapsed(transcription))
			if failed != "" {
				t.Fatal(failed)
			}
			if smokeWords(text) != "i love bananas" {
				t.Fatalf("ASR transcript = %q, want %q", text, "I love bananas")
			}
			t.Logf("ASR transcript: %s", text)
		})
	})

	t.Run("LLM", func(t *testing.T) {
		startup := time.Now()
		endpoint, err := localStackLlamaEndpoint(runtimeCtx, "", "unsloth/gemma-4-E2B-it-GGUF:UD-Q4_K_XL", 32768, 1, startTestServer(t))
		t.Logf("managed Gemma startup setup time, excluded from latency measurements: %s", smokeElapsed(startup))
		if err != nil {
			t.Fatal(err)
		}
		if endpoint.runtime != nil {
			root.Cleanup(func() {
				if err := endpoint.runtime.Close(); err != nil {
					root.Fatal(err)
				}
			})
		}
		llm = &genaiLLMAdapter{provider: endpoint.provider}

		conv := llm.newConversation(
			"Answer with a short plain text sentence.",
			nil,
			false,
		)
		firstReply := time.Now()
		step, err := conv.user(t.Context(), "Reply with the word banana.")
		if err != nil {
			t.Fatal(err)
		}
		var text strings.Builder
		for fragment := range step.stream {
			text.WriteString(fragment.text)
		}
		reply, err := step.finish()
		t.Logf("Gemma first text reply latency: %s", smokeElapsed(firstReply))
		if err != nil {
			t.Fatal(err)
		}
		if text.Len() == 0 {
			text.WriteString(reply.text)
		}
		replyText := strings.TrimSpace(text.String())
		if replyText == "" {
			t.Fatal("llama.cpp query returned empty text")
		}
		if !strings.Contains(strings.ToLower(replyText), "banana") {
			t.Fatalf("llama.cpp reply = %q, want banana", replyText)
		}
		t.Logf("llama.cpp reply: %s", replyText)

		verifyManagedLLMToolCall(t, endpoint.provider)

		s := newVoiceRTCTestSession(t.Context(), t, newTestLocalStackBackend(t, newFixedLiveASR("hello"), llm, placeholderTTS{}))
		turn := time.Now()
		s.writeMicAudio(t.Context(), t, 24)
		data := s.waitMessage(t.Context(), t, voicev3.MessageKindAssistantTextDelta)
		t.Logf("WebRTC local turn to assistant text latency: %s", smokeElapsed(turn))
		var msg voicev3.AssistantTextDelta
		if err := json.Unmarshal(data, &msg); err != nil {
			t.Fatal(err)
		}
		if strings.TrimSpace(msg.Text) == "" {
			t.Fatal("assistant text is empty")
		}
	})

	t.Run("FullWebRTC", func(t *testing.T) {
		if len(spokenPCM24) == 0 {
			t.Fatal("missing TTS-generated microphone input")
		}
		if asr == nil {
			t.Fatal("missing managed ASR adapter")
		}
		if llm == nil {
			t.Fatal("missing managed LLM adapter")
		}
		if tts == nil {
			t.Fatal("missing KittenTTS adapter")
		}
		ctx, cancel := context.WithTimeout(t.Context(), 5*time.Minute)
		t.Cleanup(cancel)
		s := newVoiceRTCTestSession(ctx, t, newTestLocalStackBackend(t, asr, llm, tts))
		turn := time.Now()
		writePCM24MicAudio(ctx, t, s.micTrack, spokenPCM24)
		data := s.waitMessage(ctx, t, voicev3.MessageKindTranscriptDelta)
		var transcript voicev3.TranscriptDelta
		if err := json.Unmarshal(data, &transcript); err != nil {
			t.Fatal(err)
		}
		if transcript.Speaker != voicev3.SpeakerUser || smokeWords(transcript.Text) != "i love bananas" {
			t.Fatalf("user transcript = %+v, want user saying I love bananas", transcript)
		}
		t.Logf("full WebRTC user transcript: %s", transcript.Text)

		data = s.waitMessage(ctx, t, voicev3.MessageKindAssistantTextDelta)
		var assistant voicev3.AssistantTextDelta
		if err := json.Unmarshal(data, &assistant); err != nil {
			t.Fatal(err)
		}
		if strings.TrimSpace(assistant.Text) == "" {
			t.Fatal("full WebRTC assistant text is empty")
		}
		t.Logf("full WebRTC assistant text: %s", strings.TrimSpace(assistant.Text))

		select {
		case energy := <-s.remoteAudioEnergy:
			if energy < 1_000 {
				t.Fatalf("full WebRTC assistant RTP audio energy = %.0f, want audible signal", energy)
			}
			t.Logf("full WebRTC assistant RTP audio energy: %.0f", energy)
		case err := <-s.mediaErrs:
			t.Fatal(err)
		case err := <-s.signalErrs:
			t.Fatal(err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		t.Logf("full WebRTC turn to audible RTP latency: %s", smokeElapsed(turn))
	})
}

// TestSmokeVoiceGatewayToolCall serves the standalone gateway API over HTTP
// with an explicitly configured local stack, speaks a request that needs a client tool
// through WebRTC, and answers the resulting tool call.
//
//nolint:paralleltest // Smoke tests isolate host directories with t.Setenv and share real model runtimes.
func TestSmokeVoiceGatewayToolCall(t *testing.T) {
	isolateSmokeHost(t)
	runtimeCtx, runtimeCancel := context.WithCancel(context.WithoutCancel(t.Context()))
	t.Cleanup(runtimeCancel)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Minute)
	t.Cleanup(cancel)

	// Synthesize the microphone input before the gateway starts its own
	// KittenTTS worker, so only one worker runs at a time.
	worker, err := kittenttssrv.New(runtimeCtx, testlog.New(t), kittenttssrv.Config{Model: "KittenML/kitten-tts-2"})
	if err != nil {
		t.Fatal(err)
	}
	tts, err := kittentts.New(http.DefaultClient, worker.URL())
	if err != nil {
		t.Fatal(errors.Join(err, worker.Close()))
	}
	var speech []byte
	for chunk, err := range tts.Synthesize(ctx, kittentts.Voice{}, "Set a timer for five minutes.") {
		if err != nil {
			t.Fatal(errors.Join(err, worker.Close()))
		}
		speech = append(speech, chunk...)
	}
	if err := worker.Close(); err != nil {
		t.Fatal(err)
	}

	publicKey, privateKey, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	encodedPublicKey, err := gomode.EncodeServiceSigningPublicKey(publicKey)
	if err != nil {
		t.Fatal(err)
	}
	service := voicev3.ServiceAuthorization{Kind: "smoke", InstanceID: "local", BaseURL: "https://smoke.example.com"}
	service.Token, err = gomode.IssueServiceScopedToken(&gomode.ScopedTokenClaims{
		ServiceKind:       service.Kind,
		ServiceInstanceID: service.InstanceID,
		BackendOrigin:     service.BaseURL,
		Subject:           "smoke-user",
		Capabilities:      []string{voicegateway.DefaultVoiceScope},
		Audience:          gomode.ScopedTokenAudience,
		Expiry:            apidto.FromTime(time.Now().Add(time.Hour)),
	}, privateKey)
	if err != nil {
		t.Fatal(err)
	}
	cfg := voicegateway.ResolvedConfig{Runtime: testRuntime}
	cfg.Realtime = nil
	cfg.Pipelines = []voicegateway.PipelineConfig{{
		ID:    "local",
		Label: "Local",
		ASR:   voicegateway.ASRConfig{Engine: voicegateway.ASREngineNemoSpeech, Server: voicegateway.ModelServerManaged, Model: string(nemospeech.ParakeetTDT)},
		LLM:   voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "unsloth/gemma-4-E2B-it-GGUF:UD-Q4_K_XL"}, ContextSize: 65536},
		TTS:   voicegateway.TTSConfig{Engine: voicegateway.TTSEngineKittenTTS, Voice: "Jasper", Server: voicegateway.ModelServerManaged, Model: "KittenML/kitten-tts-2"},
	}}
	issuers := []voicegateway.TrustedIssuerConfig{{Service: service.Kind, Issuer: service.BaseURL, PublicKey: encodedPublicKey}}
	if err := cfg.Validate(); err != nil {
		t.Fatal(err)
	}

	startup := time.Now()
	bridge, err := NewBridge(runtimeCtx, testlog.New(t), &cfg, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
	t.Logf("local stack startup: %s", smokeElapsed(startup))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { bridge.CloseAll(runtimeCtx) })
	handler, err := voicegateway.NewHandler(testlog.New(t), issuers, bridge, bridge, nil)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(handler)
	t.Cleanup(srv.Close)
	api := srv.URL + "/api/voicegateway/v3/voice"

	var health voicegateway.HealthResp
	if err := smokeGatewayCall(ctx, http.MethodGet, api+"/health", "", nil, &health); err != nil {
		t.Fatal(err)
	}
	if health.Status != "ok" {
		t.Fatalf("health status = %q, want ok", health.Status)
	}

	header := http.Header{}
	header.Set("Authorization", "Bearer "+service.Token)
	header.Set("X-Service-Kind", service.Kind)
	header.Set("X-Service-Instance", service.InstanceID)
	header.Set("X-Service-Origin", service.BaseURL)
	var conn *websocket.Conn
	dial := func(ctx context.Context) (*websocket.Conn, error) {
		var resp *http.Response
		var err error
		conn, resp, err = websocket.Dial(ctx, "ws"+strings.TrimPrefix(api, "http")+"/session?transport=webrtc", &websocket.DialOptions{
			HTTPHeader:   header,
			Subprotocols: []string{voiceapi.ProtocolV3.SessionSubprotocol()},
		})
		if resp != nil && resp.Body != nil {
			_ = resp.Body.Close()
		}
		return conn, err
	}
	s := connectVoiceRTCClient(ctx, t, dial, &voicev3.SessionSetup{
		Kind:  voicev3.MessageKindSessionSetup,
		Voice: voicev3.VoiceConfig{Name: "local", Language: "en"},
		Tools: []voicev3.ToolDeclaration{{
			Name:        "set_timer",
			Description: "Start a countdown timer.",
			Parameters:  jsontext.Value(`{"type":"object","properties":{"minutes":{"type":"integer","minimum":1,"description":"Timer duration in minutes."}},"required":["minutes"],"additionalProperties":false}`),
		}},
		Context: voicev3.Context{SystemInstruction: "You are a terse voice assistant. Call set_timer whenever the user asks for a timer. After the tool result, confirm in one short sentence."},
	})

	turn := time.Now()
	writePCM24MicAudio(ctx, t, s.micTrack, speech)
	waitForSmokeTurnState(ctx, t, s, voicev3.TurnStateTranscribing)
	data := s.waitMessage(ctx, t, voicev3.MessageKindTranscriptDelta)
	var transcript voicev3.TranscriptDelta
	if err := json.Unmarshal(data, &transcript); err != nil {
		t.Fatal(err)
	}
	if transcript.Speaker != voicev3.SpeakerUser || smokeWords(transcript.Text) != "set a timer for five minutes" {
		t.Fatalf("user transcript = %+v, want user saying set a timer for five minutes", transcript)
	}
	t.Logf("user transcript after %s: %s", smokeElapsed(turn), transcript.Text)
	waitForSmokeTurnState(ctx, t, s, voicev3.TurnStateThinking)

	data = s.waitMessage(ctx, t, voicev3.MessageKindToolCall)
	var call voicev3.ToolCall
	if err := json.Unmarshal(data, &call); err != nil {
		t.Fatal(err)
	}
	t.Logf("tool call after %s: %s %s", smokeElapsed(turn), call.Name, call.Args)
	if call.Name != "set_timer" || call.ID == "" {
		t.Fatalf("tool call = %+v, want set_timer with an ID", call)
	}
	var args struct {
		Minutes int `json:"minutes"`
	}
	if err := json.Unmarshal(call.Args, &args); err != nil {
		t.Fatalf("set_timer args %s: %v", call.Args, err)
	}
	if args.Minutes != 5 {
		t.Fatalf("set_timer minutes = %d, want 5", args.Minutes)
	}

	s.send(ctx, t, &voicev3.ToolResult{
		Kind:   voicev3.MessageKindToolResult,
		ID:     call.ID,
		Name:   call.Name,
		Result: jsontext.Value(`{"status":"started","minutes":5}`),
	})
	data = s.waitMessage(ctx, t, voicev3.MessageKindAssistantTextDelta)
	var assistant voicev3.AssistantTextDelta
	if err := json.Unmarshal(data, &assistant); err != nil {
		t.Fatal(err)
	}
	if strings.TrimSpace(assistant.Text) == "" {
		t.Fatal("assistant text after tool result is empty")
	}
	t.Logf("assistant reply after %s: %s", smokeElapsed(turn), assistant.Text)
	select {
	case energy := <-s.remoteAudioEnergy:
		t.Logf("assistant RTP audio energy: %.0f", energy)
	case err := <-s.mediaErrs:
		t.Fatal(err)
	case err := <-s.signalErrs:
		t.Fatal(err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}

	waitForSmokeTurnState(ctx, t, s, voicev3.TurnStateIdle)

	closed := sessionClosed(bridge)
	if err := conn.Close(websocket.StatusNormalClosure, ""); err != nil {
		t.Fatal(err)
	}
	waitClosed(ctx, t, closed)
}

// waitForSmokeTurnState requires the next turn.status message to report want.
func waitForSmokeTurnState(ctx context.Context, t *testing.T, s *voiceRTCTestSession, want voicev3.TurnState) {
	data := s.waitMessage(ctx, t, voicev3.MessageKindTurnStatus)
	var status voicev3.TurnStatus
	if err := json.Unmarshal(data, &status); err != nil {
		t.Fatal(err)
	}
	if status.State != want {
		t.Fatalf("turn state = %q, want %q", status.State, want)
	}
}

// smokeGatewayCall sends an optional JSON body with an optional bearer token
// and decodes a 200 JSON response into out.
func smokeGatewayCall(ctx context.Context, method, url, token string, in, out any) error {
	var body io.Reader
	if in != nil {
		data, err := json.Marshal(in)
		if err != nil {
			return err
		}
		body = bytes.NewReader(data)
	}
	req, err := http.NewRequestWithContext(ctx, method, url, body)
	if err != nil {
		return err
	}
	if in != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return err
	}
	defer func() { _ = resp.Body.Close() }()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		return err
	}
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("%s %s: %s: %s", method, url, resp.Status, bytes.TrimSpace(data))
	}
	return json.Unmarshal(data, out)
}

// isolateSmokeHost gives the test its own home, cache, configuration, data,
// and state directories. Managed runtimes, uv, and the gateway then never read
// or write host files such as the voice gateway configuration or runtime caches.
// Only the Hugging Face and NeMo-Speech.cpp model caches stay shared, through
// HF_HOME and NEMO_SPEECH_MODEL_DIR, so runs reuse multi-gigabyte model
// downloads.
func isolateSmokeHost(t *testing.T) {
	cache := os.Getenv("XDG_CACHE_HOME")
	if cache == "" {
		home, err := os.UserHomeDir()
		if err != nil {
			t.Fatal(err)
		}
		cache = filepath.Join(home, ".cache")
	}
	t.Setenv("HF_HOME", cmp.Or(os.Getenv("HF_HOME"), filepath.Join(cache, "huggingface")))
	t.Setenv("NEMO_SPEECH_MODEL_DIR", cmp.Or(os.Getenv("NEMO_SPEECH_MODEL_DIR"), filepath.Join(cache, "nemo-speech", "models")))
	root := t.TempDir()
	for _, name := range []string{"HOME", "XDG_CACHE_HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME"} {
		dir := filepath.Join(root, strings.ToLower(name))
		if err := os.Mkdir(dir, 0o700); err != nil {
			t.Fatal(err)
		}
		t.Setenv(name, dir)
	}
	// Platforms that ignore these variables, such as Windows, fail here
	// instead of writing host directories.
	for _, userDir := range []func() (string, error){os.UserCacheDir, os.UserConfigDir} {
		dir, err := userDir()
		if err != nil {
			t.Fatal(err)
		}
		if !strings.HasPrefix(dir, root+string(filepath.Separator)) {
			t.Fatalf("user directory %s is outside the isolated root %s", dir, root)
		}
	}
}

// smokeWords lowercases text and keeps only its words, so transcripts compare
// independently of punctuation and spacing.
func smokeWords(text string) string {
	return strings.Join(strings.FieldsFunc(strings.ToLower(text), func(r rune) bool {
		return (r < 'a' || r > 'z') && (r < '0' || r > '9')
	}), " ")
}

func smokeElapsed(start time.Time) time.Duration {
	return time.Since(start).Round(time.Millisecond)
}

func genStreamResult(t *testing.T, provider genai.Provider, messages genai.Messages, options ...genai.GenOption) genai.Result {
	fragments, finish := provider.GenStream(t.Context(), messages, options...)
	for range fragments {
	}
	res, err := finish()
	if err != nil {
		t.Fatal(err)
	}
	return res
}

func verifyManagedLLMToolCall(t *testing.T, provider genai.Provider) {
	t.Run("ToolCall", func(t *testing.T) {
		tools, err := genaiTools([]voicev3.ToolDeclaration{{
			Name:        "tasks_list",
			Description: "List current tasks.",
			Parameters:  jsontext.Value(`{"type":"object","properties":{"limit":{"type":"integer","minimum":1,"maximum":5}},"required":["limit"],"additionalProperties":false}`),
		}})
		if err != nil {
			t.Fatal(err)
		}
		toolOptions := &genai.GenOptionTools{Tools: toolDefs(tools), Force: genai.ToolCallRequired}
		options := []genai.GenOption{
			&genai.GenOptionText{SystemPrompt: "Use tools when required, then answer briefly after tool results."},
			genai.EffortOff,
			toolOptions,
		}
		messages := make(genai.Messages, 0, 3)
		messages = append(messages, genai.NewTextMessage("Call tasks_list now with limit 1."))

		toolCall := time.Now()
		res := genStreamResult(t, provider, messages, options...)
		t.Logf("Gemma forced tool-call latency: %s", smokeElapsed(toolCall))
		call, ok := firstGenAIToolCall(&res.Message)
		if !ok {
			t.Fatalf("Gemma response = %#v, want tool call", res.Message)
		}
		if call.Name != "tasks_list" {
			t.Fatalf("tool call name = %q, want tasks_list", call.Name)
		}
		if call.ID == "" {
			call.ID = "smoke-tool-call-1"
		}
		if call.Arguments == "" {
			call.Arguments = "{}"
		}
		var args map[string]jsontext.Value
		if err := json.Unmarshal([]byte(call.Arguments), &args); err != nil {
			t.Fatalf("tool call arguments = %q: %v", call.Arguments, err)
		}
		if _, ok := args["limit"]; !ok {
			t.Fatalf("tool call arguments = %s, want limit", call.Arguments)
		}
		t.Logf("Gemma tool call: name=%s args=%s", call.Name, call.Arguments)

		messages = append(messages, res.Message, genai.Message{ToolCallResults: []genai.ToolCallResult{{
			ID:     call.ID,
			Name:   call.Name,
			Result: `{"tasks":[{"id":"smoke","title":"smoke task"}]}`,
		}}})
		toolOptions.Force = genai.ToolCallAny
		toolResult := time.Now()
		followup := genStreamResult(t, provider, messages, options...)
		t.Logf("Gemma after tool-result latency: %s", smokeElapsed(toolResult))
		if call, ok := firstGenAIToolCall(&followup.Message); ok {
			t.Fatalf("follow-up tool call = %+v, want text", call)
		}
		text := strings.TrimSpace(genAIText(&followup.Message))
		if text == "" {
			t.Fatalf("follow-up response = %#v, want text", followup.Message)
		}
		t.Logf("Gemma tool result reply: %s", text)
	})
}

func firstGenAIToolCall(msg *genai.Message) (*genai.ToolCall, bool) {
	for i := range msg.Replies {
		if !msg.Replies[i].ToolCall.IsZero() {
			return &msg.Replies[i].ToolCall, true
		}
	}
	return nil, false
}

func genAIText(msg *genai.Message) string {
	text := strings.Builder{}
	for i := range msg.Replies {
		text.WriteString(msg.Replies[i].Text)
	}
	return text.String()
}

func writePCM24MicAudio(ctx context.Context, t *testing.T, track *webrtc.TrackLocalStaticSample, pcm []byte) {
	enc, err := newEncoder()
	if err != nil {
		t.Fatal(err)
	}
	pcm48 := upsample24PCMTo48Samples(pcm, vadSilenceHangoverMS+200)
	for off := 0; off < len(pcm48); off += encoderFrameSamples {
		frame := make([]int16, encoderFrameSamples)
		copy(frame, pcm48[off:min(off+encoderFrameSamples, len(pcm48))])
		pkt, err := enc.Encode(frame)
		if err != nil {
			t.Fatal(err)
		}
		if err := track.WriteSample(media.Sample{Data: pkt, Duration: frameDuration}); err != nil {
			t.Fatal(err)
		}
		if !sleepCtx(ctx, frameDuration) {
			t.Fatal(ctx.Err())
		}
	}
}

func upsample24PCMTo48Samples(pcm []byte, trailingSilenceMS int) []int16 {
	samples24 := len(pcm) / 2
	trailingSilenceSamples := encoderSampleRate * trailingSilenceMS / 1000
	out := make([]int16, samples24*2+trailingSilenceSamples)
	for i := range samples24 {
		sample := int16(binary.LittleEndian.Uint16(pcm[i*2:])) //nolint:gosec // PCM uint16 to int16 reinterpret
		out[i*2] = sample
		out[i*2+1] = sample
	}
	return out
}

func downsample24to16(pcm []byte) []byte {
	samples24 := len(pcm) / 2
	samples16 := samples24 * defaultInputSampleRate / backendOutputSampleRate
	out := make([]byte, samples16*2)
	for i := range samples16 {
		src := i * backendOutputSampleRate / defaultInputSampleRate
		copy(out[i*2:], pcm[src*2:src*2+2])
	}
	return out
}

func pcmS16LEEnergy(pcm []byte) float64 {
	samples := len(pcm) / 2
	if samples == 0 {
		return 0
	}
	var energy float64
	for i := range samples {
		sample := int16(binary.LittleEndian.Uint16(pcm[i*2:])) //nolint:gosec // PCM uint16 to int16 reinterpret
		energy += float64(sample) * float64(sample)
	}
	return math.Sqrt(energy / float64(samples))
}

// startTestServer starts managed servers that log to t.
func startTestServer(t testing.TB) serverLauncher {
	log := testlog.New(t)
	return func(ctx context.Context, spec serverSpec) (managedServer, error) {
		return startServer(ctx, log, spec)
	}
}
