// Tests for the WebRTC voice bridge IPv4-only network layer and audio pipeline.

package voicertc

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"
	"github.com/gomodedev/gomode/internal/testlog"
	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"

	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
	"github.com/tphakala/go-opus/opus"

	"github.com/gomodedev/gomode/voicegateway"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
)

// newTestBridge returns a bridge on an ephemeral UDP port without UPnP. It
// closes the bridge at cleanup, which waits for its sessions to finish. Tests
// that call CloseAll themselves build with newBridgeWithBackend.
func newTestBridge(ctx context.Context, t *testing.T, backend backendConnector) *Bridge {
	b, err := newBridgeWithBackend(ctx, testlog.New(t), backend, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { b.CloseAll(ctx) })
	return b
}

func writeExpiredActivityLog(t *testing.T, dir string) string {
	path := filepath.Join(dir, "2026-08-01-11-00-fedcba0987654321.jsonl.zst")
	if err := os.WriteFile(path, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	stale := time.Now().Add(-91 * 24 * time.Hour)
	if err := os.Chtimes(path, stale, stale); err != nil {
		t.Fatal(err)
	}
	return path
}

// setFixtureKeys sets the key of each realtime provider that a fixture serves
// to "test-key", whatever the environment holds.
func setFixtureKeys(t *testing.T) {
	for _, name := range []string{"DASHSCOPE_API_KEY_INTL", "GEMINI_API_KEY", "MOSS_API_KEY", "OPENAI_API_KEY"} {
		t.Setenv(name, "test-key")
	}
}

//nolint:paralleltest,tparallel // The test sets process environment variables, which forbids t.Parallel.
func TestNewBridge(t *testing.T) {
	setFixtureKeys(t)
	cfg := &voicegateway.ResolvedConfig{Runtime: testRuntime, Realtime: []voicegateway.RealtimeConfig{{ID: "gemini", Label: "Gemini", Provider: "gemini", Model: "gemini-3.8-live"}}}
	t.Run("NewBridge", func(t *testing.T) {
		t.Parallel()
		stun := []string{"stun:stun.example:3478"}
		dir := t.TempDir()
		path := writeExpiredActivityLog(t, dir)
		b, err := NewBridge(t.Context(), testlog.New(t), cfg, configdata.WebRTC{STUNServers: stun, DisableUPnP: true}, dir)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { b.CloseAll(t.Context()) })
		if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("expired activity log after startup: %v", err)
		}
		if got := b.STUNServers(); !slices.Equal(got, stun) {
			t.Fatalf("advertised STUN servers = %q, want %q", got, stun)
		}
	})

	t.Run("PeerConnection", func(t *testing.T) {
		t.Parallel()
		b, err := NewBridge(t.Context(), testlog.New(t), cfg, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { b.CloseAll(t.Context()) })

		api, err := b.ensureWebRTCAPI(t.Context())
		if err != nil {
			t.Fatal(err)
		}
		pc, err := api.NewPeerConnection(webrtc.Configuration{})
		if err != nil {
			t.Fatal("create PeerConnection:", err)
		}
		t.Cleanup(func() { _ = pc.Close() })

		if _, err := pc.CreateDataChannel("test", nil); err != nil {
			t.Fatal("create data channel:", err)
		}
		offer, err := pc.CreateOffer(nil)
		if err != nil {
			t.Fatal("create offer:", err)
		}
		if err := pc.SetLocalDescription(offer); err != nil {
			t.Fatal("set local description:", err)
		}
	})

	t.Run("configured choices", func(t *testing.T) {
		t.Parallel()
		cfg := voicegateway.ResolvedConfig{Runtime: testRuntime,
			Realtime: []voicegateway.RealtimeConfig{
				{ID: "live", Label: "Live", Provider: "gemini", Model: "gemini-3.8-live"},
				{ID: "other-live", Label: "Other live", Provider: "openai", Model: "gpt-realtime-2.1-mini"},
			},
			LLM: []voicegateway.LLMConfig{{ID: "chat", Label: "Chat", Provider: "openaicompatible", Server: "https://example.com/v1/chat/completions", Model: "model-a"}},
		}
		bridge, err := NewBridge(t.Context(), testlog.New(t), &cfg, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { bridge.CloseAll(t.Context()) })
		catalog := bridge.VoiceChoices()
		ids := make([]string, 0, len(catalog.Choices))
		for _, ch := range catalog.Choices {
			ids = append(ids, ch.ID)
		}
		if !slices.Equal(ids, []string{"live", "other-live", "chat"}) {
			t.Fatalf("choice ids = %v", ids)
		}
		for _, tc := range []struct {
			transport voicev3.VoiceTransport
			index     int
		}{
			{voicev3.VoiceTransportText, 2},
			{voicev3.VoiceTransportWebRTC, 0},
		} {
			id := catalog.Choices[tc.index].ID
			if got := catalog.DefaultChoiceID(tc.transport); got != id {
				t.Fatalf("%s default = %s, want %s", tc.transport, got, id)
			}
			backend, err := bridge.choiceBackend("", tc.transport)
			if err != nil {
				t.Fatal(err)
			}
			if backend != bridge.backends[id] {
				t.Fatalf("%s resolved the wrong backend", tc.transport)
			}
		}
		selected, err := bridge.choiceBackend(catalog.Choices[1].ID, voicev3.VoiceTransportWebRTC)
		if err != nil {
			t.Fatal(err)
		}
		if selected != bridge.backends[catalog.Choices[1].ID] {
			t.Fatal("configured ID selected the wrong backend")
		}
	})

	t.Run("provider media", func(t *testing.T) {
		t.Parallel()
		t.Run("valid", func(t *testing.T) {
			t.Parallel()
			cfg := voicegateway.ResolvedConfig{Runtime: testRuntime, Realtime: []voicegateway.RealtimeConfig{
				{ID: "gateway", Label: "Gateway", Provider: "openai", Model: "gpt-live-1.2", Media: voicegateway.RealtimeMediaGateway},
				{ID: "provider", Label: "Provider", Provider: "openai", Model: "gpt-live-1.2", Media: voicegateway.RealtimeMediaProvider},
				// The check sends no request: Gemini cannot end an interaction
				// it created, and the test key would fail one.
				{ID: "duplex", Label: "Duplex", Provider: "gemini", Model: "gemini-live-duplex-1", Media: voicegateway.RealtimeMediaProvider},
				{ID: "realtime", Label: "Realtime", Provider: "openai", Model: "gpt-realtime-2.1-mini", Media: voicegateway.RealtimeMediaProvider},
			}}
			bridge, err := NewBridge(t.Context(), testlog.New(t), &cfg, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { bridge.CloseAll(t.Context()) })
			choices := bridge.VoiceChoices().Choices
			if choices[0].Media != voicev3.PeerRemoteGateway || choices[1].Media != voicev3.PeerRemoteProvider || choices[2].Media != voicev3.PeerRemoteProvider || choices[3].Media != voicev3.PeerRemoteProvider {
				t.Fatalf("choices = %+v", choices)
			}
			if _, _, err := bridge.HandleChoiceOffer(t.Context(), "v=0\r\nm=audio ", "provider"); err == nil || !strings.Contains(err.Error(), "provider media") {
				t.Fatalf("v2 offer = %v, want rejected", err)
			}
		})
		t.Run("error", func(t *testing.T) {
			t.Parallel()
			// OpenAI accepts WebRTC peers for its conversation models only, and
			// Gemini for Live Interactions models only.
			for _, c := range []voicegateway.RealtimeConfig{
				{ID: "translate", Label: "Translate", Provider: "openai", Model: "gpt-realtime-translate", Media: voicegateway.RealtimeMediaProvider},
				{ID: "live", Label: "Live", Provider: "gemini", Model: "gemini-3.8-live", Media: voicegateway.RealtimeMediaProvider},
			} {
				cfg := voicegateway.ResolvedConfig{Runtime: testRuntime, Realtime: []voicegateway.RealtimeConfig{c}}
				if _, err := NewBridge(t.Context(), testlog.New(t), &cfg, configdata.WebRTC{DisableUPnP: true}, t.TempDir()); err == nil || !strings.Contains(err.Error(), "does not accept WebRTC peers") {
					t.Fatalf("NewBridge(%s) = %v, want the choice rejected", c.Model, err)
				}
			}
		})
	})

	t.Run("text-only pipeline", func(t *testing.T) {
		t.Parallel()
		llmServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path != "/v1/chat/completions" {
				t.Errorf("unexpected request %s", r.URL.Path)
			}
			w.Header().Set("Content-Type", "text/event-stream")
			if _, err := io.WriteString(w, `data: {"choices":[{"index":0,"delta":{"content":"Hello."},"finish_reason":null}]}

data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":120,"completion_tokens":8,"total_tokens":128}}

data: [DONE]

`); err != nil {
				t.Error(err)
			}
		}))
		t.Cleanup(llmServer.Close)
		config := voicegateway.ResolvedConfig{Runtime: testRuntime}
		config.Realtime = nil
		config.Pipelines = []voicegateway.PipelineConfig{{
			ID:       "local",
			Label:    "Local",
			TextOnly: true,
			LLM:      voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "openaicompatible", Server: voicegateway.ModelServer(llmServer.URL + "/v1/chat/completions"), Model: "test-model"}},
		}}
		bridge, err := NewBridge(t.Context(), testlog.New(t), &config, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { bridge.CloseAll(t.Context()) })
		choices := bridge.VoiceChoices()
		if len(choices.Choices) != 1 || !slices.Equal(choices.Choices[0].Transports, []voicev3.VoiceTransport{voicev3.VoiceTransportText}) {
			t.Fatalf("text-only choices = %+v", choices)
		}
		backend := bridge.backends[choices.Choices[0].ID]
		if _, err := backend.connect(t.Context(), "unsupported", &captureSink{}); err == nil {
			t.Fatal("text-only backend accepted audio")
		}
		rec := httptest.NewRecorder()
		webrtcStart := voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC}
		if err := controlServe(bridge, webrtcStart)(t.Context(), rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/", http.NoBody)); err == nil || rec.Code != http.StatusBadRequest {
			t.Fatalf("webrtc session = %d, %v; want a rejection", rec.Code, err)
		}
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		conn := dialControl(ctx, t, controlServer(t, bridge, voicegateway.SessionStart{Transport: voicev3.VoiceTransportText}))
		writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
		expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
		writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Hi"})
		expectTurnStatus(t, ctx, conn, voicev3.TurnStateThinking)
		var reply voicev3.AssistantTextDelta
		if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindAssistantTextDelta), &reply); err != nil {
			t.Fatal(err)
		}
		if reply.Text != "Hello." {
			t.Fatalf("reply = %+v", reply)
		}
		var usage voicev3.SessionUsage
		if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindSessionUsage), &usage); err != nil {
			t.Fatal(err)
		}
		if usage.Model != "test-model" || usage.Totals.InputTokens == nil || *usage.Totals.InputTokens != 120 || *usage.LastResponse.OutputTokens != 8 {
			t.Fatalf("usage = %+v", usage)
		}
		expectTurnStatus(t, ctx, conn, voicev3.TurnStateIdle)
	})

	// genai finds each provider's key at startup, or names the variable to set.
	t.Run("key", func(t *testing.T) {
		setup := func(t *testing.T, env, provider, model string, media voicegateway.RealtimeMedia) (*Bridge, error) {
			for _, name := range []string{"DASHSCOPE_API_KEY", "DASHSCOPE_API_KEY_CN", "DASHSCOPE_API_KEY_INTL", "DASHSCOPE_API_KEY_US", "GEMINI_API_KEY", "MISTRAL_API_KEY", "MOSS_API_KEY", "OPENAI_API_KEY"} {
				t.Setenv(name, "")
			}
			if env != "" {
				t.Setenv(env, "test-key")
			}
			cfg := voicegateway.ResolvedConfig{Runtime: testRuntime, Realtime: []voicegateway.RealtimeConfig{{ID: "live", Label: "Live", Provider: provider, Model: model, Media: media}}}
			return NewBridge(t.Context(), testlog.New(t), &cfg, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
		}
		const qwen = "qwen-audio-3.1-live"
		// A Beijing key selects another region, which accepts peers too.
		t.Run("valid", func(t *testing.T) {
			b, err := setup(t, "DASHSCOPE_API_KEY_CN", "alibaba", qwen, voicegateway.RealtimeMediaProvider)
			if err != nil {
				t.Fatal(err)
			}
			b.CloseAll(t.Context())
		})
		t.Run("error", func(t *testing.T) {
			for _, tc := range []struct {
				name, env, provider, model string
				media                      voicegateway.RealtimeMedia
				want                       string
			}{
				{"alibaba", "", "alibaba", qwen, voicegateway.RealtimeMediaProvider, "set environment variable DASHSCOPE_API_KEY"},
				{"alibaba US region", "DASHSCOPE_API_KEY_US", "alibaba", qwen, voicegateway.RealtimeMediaProvider, "Alibaba Qwen does not accept WebRTC peers"},
				{"gemini", "", "gemini", "gemini-3.8-live", "", "set environment variable GEMINI_API_KEY"},
				{"mistral", "", "mistral", "voxtral-mini-transcribe-realtime-2602", "", "set environment variable MISTRAL_API_KEY"},
				{"moss", "", "moss", "moss-live-1.1", "", "set environment variable MOSS_API_KEY"},
				{"openai", "", "openai", "gpt-realtime-2.1-mini", "", "set environment variable OPENAI_API_KEY"},
			} {
				t.Run(tc.name, func(t *testing.T) {
					b, err := setup(t, tc.env, tc.provider, tc.model, tc.media)
					if err == nil {
						b.CloseAll(t.Context())
					}
					if err == nil || !strings.Contains(err.Error(), tc.want) {
						t.Fatalf("got %v, want %q", err, tc.want)
					}
				})
			}
		})
	})
}

func TestRewriteSDPMappedCandidates(t *testing.T) {
	t.Parallel()
	t.Run("rewrites mapped external port", func(t *testing.T) {
		t.Parallel()
		sdp := "v=0\r\na=candidate:1 1 udp 2130706431 203.0.113.10 3478 typ srflx\r\na=candidate:2 1 udp 2130706431 192.168.1.20 3478 typ host\r\n"
		got := rewriteSDPMappedCandidates(sdp, "203.0.113.10", 40000)
		want := "v=0\r\na=candidate:1 1 udp 2130706431 203.0.113.10 40000 typ srflx\r\na=candidate:2 1 udp 2130706431 192.168.1.20 3478 typ host\r\n"
		if got != want {
			t.Fatalf("sdp = %q, want %q", got, want)
		}
	})

	t.Run("rewrites unspecified srflx candidate from pion", func(t *testing.T) {
		t.Parallel()
		sdp := "v=0\r\na=candidate:1 1 udp 2130706431 192.168.1.20 3478 typ host\r\na=candidate:2 1 udp 1694498815 0.0.0.0 34123 typ srflx raddr 192.168.1.20 rport 3478\r\n"
		got := rewriteSDPMappedCandidates(sdp, "203.0.113.10", 40000)
		want := "v=0\r\na=candidate:1 1 udp 2130706431 192.168.1.20 3478 typ host\r\na=candidate:2 1 udp 1694498815 203.0.113.10 40000 typ srflx raddr 192.168.1.20 rport 3478\r\n"
		if got != want {
			t.Fatalf("sdp = %q, want %q", got, want)
		}
	})

	t.Run("rewrites every srflx candidate", func(t *testing.T) {
		t.Parallel()
		sdp := "v=0\r\na=candidate:1 1 udp 1694498815 0.0.0.0 34123 typ srflx raddr 192.168.122.1 rport 3478\r\n"
		got := rewriteSDPMappedCandidates(sdp, "203.0.113.10", 40000)
		want := "v=0\r\na=candidate:1 1 udp 1694498815 203.0.113.10 40000 typ srflx raddr 192.168.122.1 rport 3478\r\n"
		if got != want {
			t.Fatalf("sdp = %q, want %q", got, want)
		}
	})
}

type fakeBackendConnector struct {
	closed   bool
	closeErr error

	mu        sync.Mutex
	connected bool
	session   *fakeBackendSession
}

func (b *fakeBackendConnector) Close() error {
	b.closed = true
	return b.closeErr
}

func (b *fakeBackendConnector) connect(
	_ context.Context,
	sessionID string,
	sink backendSink,
) (backendSession, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.connected = true
	b.session = &fakeBackendSession{
		id:   sessionID,
		sink: sink,
	}
	return b.session, nil
}

type fakeBackendSession struct {
	id       string
	sink     backendSink
	closed   bool
	closeErr error
}

func (s *fakeBackendSession) acceptClientMessage(ctx context.Context, _ []byte) error {
	s.sink.backendReady(ctx)
	return nil
}

func (s *fakeBackendSession) inputSampleRate() int {
	return defaultInputSampleRate
}

func (*fakeBackendSession) microphoneAudioMode() realtimeAudioMode { return realtimeAudioManual }

func (s *fakeBackendSession) acceptMicPCM(_ context.Context, pcm []byte) error {
	s.sink.addAssistantPCM(pcm)
	return nil
}

func (s *fakeBackendSession) close() error {
	s.closed = true
	return s.closeErr
}

// decode48 decodes an Opus packet at 48kHz into int16 samples.
func decode48(dec *opus.Decoder, pkt []byte) ([]int16, error) {
	pcm := make([]int16, maxFrameSamples)
	n, err := dec.Decode(pkt, pcm)
	if err != nil {
		return nil, err
	}
	return pcm[:n], nil
}

func TestUpsample24to48(t *testing.T) {
	t.Parallel()
	scratch := make([]int16, 8)
	if g := upsample24to48(nil, scratch); len(g) != 0 {
		t.Errorf("nil: got %d", len(g))
	}
	if g := upsample24to48([]byte{}, scratch); len(g) != 0 {
		t.Errorf("empty: got %d", len(g))
	}

	single := make([]byte, 2)
	binary.LittleEndian.PutUint16(single, 0x3039) // 12345
	g := upsample24to48(single, scratch)
	if len(g) != 2 {
		t.Fatalf("single: got %d, want 2", len(g))
	}
	if g[0] != 12345 || g[1] != 12345 {
		t.Errorf("single: got [%d %d], want [12345 12345]", g[0], g[1])
	}

	two := make([]byte, 4)
	binary.LittleEndian.PutUint16(two[0:], 0)
	binary.LittleEndian.PutUint16(two[2:], 1000)
	g = upsample24to48(two, scratch)
	if len(g) != 4 {
		t.Fatalf("two: got %d, want 4", len(g))
	}
	if g[0] != 0 || g[1] != 500 || g[2] != 1000 || g[3] != 1000 {
		t.Errorf("two: got [%d %d %d %d], want [0 500 1000 1000]", g[0], g[1], g[2], g[3])
	}
}

// voiceRTCTestSession is a WebRTC client of a gateway session: a peer
// connection whose microphone track the test writes and which reports the
// energy of the assistant voice, and the session's gateway messages.
type voiceRTCTestSession struct {
	wg       sync.WaitGroup
	pc       *webrtc.PeerConnection
	micTrack *webrtc.TrackLocalStaticSample
	// write sends one client message on the session's control channel.
	write             func(ctx context.Context, data []byte) error
	messages          chan voiceRTCMessage
	signalErrs        chan error
	mediaErrs         chan error
	remoteAudioEnergy chan float64
}

// newVoiceRTCTestSession connects a WebRTC session to a new bridge over b and
// returns once it is ready.
func newVoiceRTCTestSession(ctx context.Context, t *testing.T, b backendConnector) *voiceRTCTestSession {
	br := newTestBridge(ctx, t, b)
	return connectVoiceRTCClient(ctx, t, controlDialer(controlServer(t, br, voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC})), &voicev3.SessionSetup{
		Kind:  voicev3.MessageKindSessionSetup,
		Voice: voicev3.VoiceConfig{Name: "local", Language: "en"},
	})
}

// newControlPeerClient returns a client peer connection with a microphone
// track that reports the energy of the assistant voice.
func newControlPeerClient(t *testing.T) *voiceRTCTestSession {
	pc, err := webrtc.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		t.Fatal(err)
	}
	s := &voiceRTCTestSession{pc: pc, mediaErrs: make(chan error, 1), remoteAudioEnergy: make(chan float64, 1)}
	t.Cleanup(func() {
		if err := pc.Close(); err != nil {
			t.Error(err)
		}
		s.wg.Wait()
	})
	pc.OnTrack(func(tr *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		if tr.Kind() == webrtc.RTPCodecTypeAudio {
			s.wg.Go(func() { s.collectAudioEnergy(tr) })
		}
	})
	if s.micTrack, err = webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus}, "audio", "local-mic"); err != nil {
		t.Fatal(err)
	}
	if _, err := pc.AddTrack(s.micTrack); err != nil {
		t.Fatal(err)
	}
	return s
}

// newDataChannelTestSession opens a v2 data channel session on b through
// HandleChoiceOffer, sends setup, and returns once the gateway reports
// session.ready, with the gateway session ID.
func newDataChannelTestSession(ctx context.Context, t *testing.T, b *Bridge, setup *voicev2.SessionSetup) (client *voiceRTCTestSession, sessionID string) {
	s := newControlPeerClient(t)
	s.messages = make(chan voiceRTCMessage, 16)
	s.signalErrs = make(chan error, 1)
	dc, err := s.pc.CreateDataChannel("voice-gateway", nil)
	if err != nil {
		t.Fatal(err)
	}
	open := make(chan struct{})
	dc.OnOpen(func() { close(open) })
	dc.OnMessage(func(msg webrtc.DataChannelMessage) {
		var env voicev3.MessageEnvelope
		if err := json.Unmarshal(msg.Data, &env); err != nil {
			s.signal(err)
			return
		}
		select {
		case s.messages <- voiceRTCMessage{kind: env.Kind, data: msg.Data}:
		default:
			s.signal(fmt.Errorf("voice message channel full after %s", env.Kind))
		}
	})
	s.write = func(_ context.Context, data []byte) error { return dc.Send(data) }
	answer, id, err := b.HandleChoiceOffer(ctx, gatheredOffer(ctx, t, s.pc), "")
	if err != nil {
		t.Fatal(err)
	}
	if err := s.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer}); err != nil {
		t.Fatal(err)
	}
	select {
	case <-open:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	s.send(ctx, t, setup)
	s.waitMessage(ctx, t, voicev3.MessageKindSessionReady)
	return s, id
}

// readControl handles the gateway messages of conn until it closes.
func (s *voiceRTCTestSession) readControl(ctx context.Context, conn *websocket.Conn) {
	for {
		_, data, err := conn.Read(ctx)
		if err != nil {
			return
		}
		var env voicev3.MessageEnvelope
		if err := json.Unmarshal(data, &env); err != nil {
			s.signal(err)
			return
		}
		switch env.Kind {
		case voicev3.MessageKindPeerPlan:
			var plan voicev3.PeerPlan
			err = json.Unmarshal(data, &plan)
			var sdp string
			if err == nil {
				sdp, err = gatherOffer(ctx, s.pc)
			}
			if err == nil {
				err = s.write(ctx, mustGatewayServerMessage(&voicev3.PeerOffer{Kind: voicev3.MessageKindPeerOffer, PlanID: plan.ID, SDP: sdp}))
			}
		case voicev3.MessageKindPeerAnswer:
			var answer voicev3.PeerAnswer
			if err = json.Unmarshal(data, &answer); err == nil {
				err = s.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer.SDP})
			}
		default:
			select {
			case s.messages <- voiceRTCMessage{kind: env.Kind, data: data}:
			default:
				err = fmt.Errorf("voice message channel full after %s", env.Kind)
			}
		}
		if err != nil {
			s.signal(err)
			return
		}
	}
}

// signal reports the first client failure.
func (s *voiceRTCTestSession) signal(err error) {
	select {
	case s.signalErrs <- err:
	default:
	}
}

func (s *voiceRTCTestSession) collectAudioEnergy(tr *webrtc.TrackRemote) {
	dec, err := opus.NewDecoder(encoderSampleRate, 1)
	if err != nil {
		select {
		case s.mediaErrs <- err:
		default:
		}
		return
	}
	for {
		pkt, _, err := tr.ReadRTP()
		if err != nil {
			return
		}
		pcm, err := decode48(dec, pkt.Payload)
		if err != nil {
			select {
			case s.mediaErrs <- err:
			default:
			}
			continue
		}
		var energy float64
		for _, v := range pcm {
			energy += float64(v) * float64(v)
		}
		if len(pcm) != 0 {
			energy /= float64(len(pcm))
		}
		if energy > 1_000 {
			select {
			case s.remoteAudioEnergy <- energy:
			default:
			}
			return
		}
	}
}

func (s *voiceRTCTestSession) send(ctx context.Context, t *testing.T, msg any) {
	data, err := json.Marshal(msg)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.write(ctx, data); err != nil {
		t.Fatal(err)
	}
}

func (s *voiceRTCTestSession) waitMessage(ctx context.Context, t *testing.T, want voicev3.MessageKind) []byte {
	for {
		select {
		case msg := <-s.messages:
			if msg.kind == voicev3.MessageKindError {
				t.Fatalf("gateway returned error while waiting for %s: %s", want, msg.data)
			}
			if msg.kind == want {
				return msg.data
			}
		case err := <-s.signalErrs:
			t.Fatal(err)
		case <-ctx.Done():
			t.Fatalf("%v while waiting for %s; client peer: %s", ctx.Err(), want, s.describePeer())
		}
	}
}

// describePeer returns the client's connection state, ICE candidates, and
// candidate pairs, for a session that did not connect.
//
// TODO: Find why ICE stayed in "checking" for a whole test on GitHub's Windows
// runners on 2026-12-20 and 2026-12-29, then delete this. No pair means that the
// client gathered or received no candidate. Requests sent without responses
// rule that out, but not a failed send, a lost packet, or a request that the
// gateway discarded; add the gateway's side to tell those apart.
func (s *voiceRTCTestSession) describePeer() string {
	var b strings.Builder
	fmt.Fprintf(&b, "connection %s, ICE %s", s.pc.ConnectionState(), s.pc.ICEConnectionState())
	for _, stat := range s.pc.GetStats() {
		switch v := stat.(type) {
		case webrtc.ICECandidateStats:
			fmt.Fprintf(&b, "\n%s %s %s:%d", v.Type, v.ID, v.IP, v.Port)
		case webrtc.ICECandidatePairStats:
			fmt.Fprintf(&b, "\npair %s -> %s %s: requests sent %d, received %d; responses sent %d, received %d",
				v.LocalCandidateID, v.RemoteCandidateID, v.State, v.RequestsSent, v.RequestsReceived, v.ResponsesSent, v.ResponsesReceived)
		}
	}
	return b.String()
}

func (s *voiceRTCTestSession) writeMicAudio(ctx context.Context, t *testing.T, n int) {
	enc, err := newEncoder()
	if err != nil {
		t.Fatal(err)
	}
	pos := 0
	for f := range n {
		pcm := make([]int16, encoderFrameSamples)
		if f < 10 {
			for i := range pcm {
				pcm[i] = int16(12000 * math.Sin(2*math.Pi*440*float64(pos)/float64(encoderSampleRate)))
				pos++
			}
		}
		pkt, err := enc.Encode(pcm)
		if err != nil {
			t.Fatal(err)
		}
		if err := s.micTrack.WriteSample(media.Sample{Data: pkt, Duration: frameDuration}); err != nil {
			t.Fatal(err)
		}
		tm := time.NewTimer(frameDuration)
		select {
		case <-tm.C:
		case <-ctx.Done():
			tm.Stop()
			t.Fatal(ctx.Err())
		}
	}
}

// controlDial opens a control WebSocket.
type controlDial func(ctx context.Context) (*websocket.Conn, error)

// controlDialer dials the control WebSocket at url.
func controlDialer(url string) controlDial {
	return func(ctx context.Context) (*websocket.Conn, error) {
		conn, resp, err := websocket.Dial(ctx, url, &websocket.DialOptions{Subprotocols: []string{voiceapi.ProtocolV3.SessionSubprotocol()}})
		if resp != nil && resp.Body != nil {
			_ = resp.Body.Close()
		}
		return conn, err
	}
}

// connectVoiceRTCClient opens a WebRTC session through dial, sends setup, and
// returns once the gateway reports session.ready.
func connectVoiceRTCClient(ctx context.Context, t *testing.T, dial controlDial, cfg *voicev3.SessionSetup) *voiceRTCTestSession {
	s := dialVoiceRTCClient(ctx, t, dial)
	s.send(ctx, t, cfg)
	s.waitMessage(ctx, t, voicev3.MessageKindSessionReady)
	return s
}

// dialVoiceRTCClient opens a control WebSocket through dial and returns before
// any setup. The client answers each peer.plan with an offer from its peer
// connection and applies peer.answer; every other gateway message reaches
// messages.
func dialVoiceRTCClient(ctx context.Context, t *testing.T, dial controlDial) *voiceRTCTestSession {
	s := newControlPeerClient(t)
	ctx, cancel := context.WithCancel(ctx)
	t.Cleanup(cancel)
	conn, err := dial(ctx)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.CloseNow() })
	var writeMu sync.Mutex
	s.write = func(ctx context.Context, data []byte) error {
		writeMu.Lock()
		defer writeMu.Unlock()
		return conn.Write(ctx, websocket.MessageText, data)
	}
	s.messages = make(chan voiceRTCMessage, 16)
	s.signalErrs = make(chan error, 1)
	s.wg.Go(func() { s.readControl(ctx, conn) })
	return s
}

type voiceRTCMessage struct {
	kind voicev3.MessageKind
	data []byte
}

//nolint:paralleltest,tparallel // setFixtureKeys sets process environment variables, which forbids t.Parallel.
func TestBridge(t *testing.T) {
	setFixtureKeys(t)
	t.Run("maintainActivityLogs", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			b := buildTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
			b.auditMaintenance.Go(b.maintainActivityLogs)
			path := writeExpiredActivityLog(t, b.activityLogDir)
			synctest.Wait()
			time.Sleep(24 * time.Hour)
			synctest.Wait()
			b.CloseAll(t.Context())
			if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("expired activity log after daily cleanup: %v", err)
			}
		})
	})
	t.Run("VoiceChoices", func(t *testing.T) {
		t.Parallel()
		t.Run("existing audio default", func(t *testing.T) {
			t.Parallel()
			cfg := voicegateway.ResolvedConfig{Runtime: testRuntime,
				LLM:         []voicegateway.LLMConfig{{ID: "llm", Label: "LLM", Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "llm"}},
				Recognition: []voicegateway.ASRConfig{{ID: "recognition", Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "recognition"}},
				Pipelines:   []voicegateway.PipelineConfig{{ID: "preset", Label: "Preset", ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "preset-recognition"}, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "preset-llm"}}}},
			}
			b, err := NewBridge(t.Context(), testlog.New(t), &cfg, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { b.CloseAll(t.Context()) })
			catalog := b.VoiceChoices()
			if catalog.DefaultChoiceID(voicev3.VoiceTransportText) != "llm" || catalog.DefaultChoiceID(voicev3.VoiceTransportWebRTC) != "preset" {
				t.Fatalf("transport defaults = %+v", catalog.Defaults)
			}
			selected, err := b.choiceBackend("", voicev3.VoiceTransportWebRTC)
			if err != nil {
				t.Fatal(err)
			}
			if selected != b.backends["preset"] {
				t.Fatal("omitted choice displaced existing audio preset")
			}
		})
		t.Run("independent catalog", func(t *testing.T) {
			t.Parallel()
			cfg := voicegateway.ResolvedConfig{Runtime: testRuntime,
				LLM:         []voicegateway.LLMConfig{{ID: "llm", Label: "LLM", Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "llm"}},
				Recognition: []voicegateway.ASRConfig{{ID: "recognition", Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "recognition"}},
				Synthesis: []voicegateway.TTSConfig{
					{ID: "speech", Label: "Speech", Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "speech", Voice: "speaker"},
					{ID: "kitten", Engine: voicegateway.TTSEngineKittenTTS, Server: voicegateway.ModelServerManaged, Model: "KittenML/kitten-tts-2", Voice: "Luna"},
				},
			}
			b, err := NewBridge(t.Context(), testlog.New(t), &cfg, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { b.CloseAll(t.Context()) })
			catalog := b.VoiceChoices()
			if len(catalog.Choices) != 1 || catalog.Choices[0].ID != "llm" || !catalog.Choices[0].Composable || len(catalog.Choices[0].SpeechModes) != 4 ||
				!reflect.DeepEqual(catalog.RecognitionModels, []voicev3.RecognitionModel{{ID: "recognition", Label: "recognition"}}) ||
				len(catalog.SynthesisModels) != 2 ||
				!reflect.DeepEqual(catalog.SynthesisModels[0], voicev3.SynthesisModel{ID: "speech", Label: "Speech"}) {
				t.Fatalf("stage discovery = %+v", catalog)
			}
			// The configured voice is the default of its language; another
			// language defaults to its first voice.
			defaults := map[string]string{}
			for _, v := range catalog.SynthesisModels[1].Voices {
				if v.Default {
					if prev, ok := defaults[v.Language]; ok {
						t.Fatalf("%s has defaults %s and %s", v.Language, prev, v.Name)
					}
					defaults[v.Language] = v.Name
				}
			}
			if defaults["en"] != "Luna" || defaults["fr"] != "French" || len(defaults) != 16 {
				t.Fatalf("KittenTTS defaults = %v", defaults)
			}
			recognitionID, synthesisID := catalog.RecognitionModels[0].ID, catalog.SynthesisModels[0].ID
			catalog.RecognitionModels[0].ID = "changed"
			catalog.SynthesisModels[0].ID = "changed"
			fresh := b.VoiceChoices()
			if fresh.RecognitionModels[0].ID != recognitionID || fresh.SynthesisModels[0].ID != synthesisID {
				t.Fatal("discovery mutated the bridge catalogs")
			}
			cfg.Recognition[0].Model = "changed"
			backend := as[*localStackBackend](t, b.backends["llm"])
			selected, err := backend.selectStages(voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient}, &voicev3.SessionSetup{RecognitionModelID: recognitionID})
			if err != nil {
				t.Fatalf("caller mutation changed stage selection: %v", err)
			}
			if as[*voicegateway.PipelineConfig](t, selected.cfg).ASR.Model != "recognition" {
				t.Fatal("bridge retained mutable caller-owned stage config")
			}
			selected.releaseReference()
		})
		for _, tc := range []struct {
			name    string
			backend backendConnector
			voice   string
		}{
			{name: "Gemini audio", backend: &realtimeBridgeBackend{log: testlog.New(t), provider: "gemini", model: "gemini-3.8-live"}, voice: "orus"},
			{name: "OpenAI alias", backend: &realtimeBridgeBackend{log: testlog.New(t), provider: "openai", model: "gpt-realtime-2.1-mini"}, voice: "marin"},
			{name: "OpenAI Responses", backend: &realtimeBridgeBackend{log: testlog.New(t), provider: "openairesponses", model: "gpt-realtime-2.1"}, voice: "cedar"},
			{name: "unknown model", backend: &realtimeBridgeBackend{log: testlog.New(t), provider: "openai", model: "unknown"}},
			{name: "local audio", backend: newTestLocalStackBackend(t, newFixedLiveASR("test"), &smokeLLM{text: "test"}, placeholderTTS{})},
			{name: "local text", backend: newTestLocalStackBackend(t, nil, &smokeLLM{text: "test"}, nil)},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				b := newTestBridge(t.Context(), t, tc.backend)
				first := b.VoiceChoices()
				ch := first.Choices[0]
				if tc.voice == "" {
					if len(ch.Voices) != 0 {
						t.Fatalf("unexpected voice metadata: %+v", ch)
					}
					return
				}
				names := make([]string, len(ch.Voices))
				for i, v := range ch.Voices {
					if v.Language != "" {
						t.Fatalf("realtime voice %+v carries a language", v)
					}
					names[i] = v.Name
				}
				if !slices.IsSorted(names) || !slices.Contains(names, tc.voice) {
					t.Fatalf("invalid catalog: %+v", ch)
				}
				originalVoice := ch.Voices[0]
				ch.Voices[0].Name = "changed"
				ch.Transports[0] = voicev3.VoiceTransportText
				next := b.VoiceChoices().Choices[0]
				if next.Voices[0] != originalVoice || next.Transports[0] != voicev3.VoiceTransportWebRTC {
					t.Fatalf("metadata was mutated through an advertised copy: %+v", next)
				}
			})
		}
	})
	t.Run("peer.answer", func(t *testing.T) {
		t.Parallel()
		t.Run("enables Opus DTX", func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
			t.Cleanup(cancel)
			url := controlServer(t, newTestBridge(ctx, t, &fakeBackendConnector{}), voicegateway.SessionStart{Transport: voicev3.VoiceTransportWebRTC})
			for _, pt := range []webrtc.PayloadType{109, 111} {
				m := &webrtc.MediaEngine{}
				// An ordinary client offer omits usedtx and may use a payload number
				// different from the gateway's registered codec number.
				if err := m.RegisterCodec(webrtc.RTPCodecParameters{
					MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 2,
					PayloadType: pt,
				}, webrtc.RTPCodecTypeAudio); err != nil {
					t.Fatal(err)
				}
				pc, err := webrtc.NewAPI(webrtc.WithMediaEngine(m)).NewPeerConnection(webrtc.Configuration{})
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = pc.Close() })
				if _, err := pc.AddTransceiverFromKind(webrtc.RTPCodecTypeAudio); err != nil {
					t.Fatal(err)
				}
				conn := dialControl(ctx, t, url)
				writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
				var plan voicev3.PeerPlan
				if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindPeerPlan), &plan); err != nil {
					t.Fatal(err)
				}
				writeMessage(t, ctx, conn, voicev3.PeerOffer{Kind: voicev3.MessageKindPeerOffer, PlanID: plan.ID, SDP: gatheredOffer(ctx, t, pc)})
				var answer voicev3.PeerAnswer
				if err := json.Unmarshal(expectKind(t, ctx, conn, voicev3.MessageKindPeerAnswer), &answer); err != nil {
					t.Fatal(err)
				}
				// The fake backend takes 16 kHz microphone audio.
				if got, ok := opusFmtp(answer.SDP); !ok || got != "useinbandfec=1;usedtx=1;maxplaybackrate=16000" {
					t.Fatalf("answer for payload %d has opus fmtp %q, want DTX", pt, got)
				}
				if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer.SDP}); err != nil {
					t.Fatalf("client rejected answer for payload %d: %v", pt, err)
				}
			}
		})
	})

	t.Run("ServeTextChoice", func(t *testing.T) {
		t.Parallel()
		t.Run("delivers generation failures over WebSocket", func(t *testing.T) {
			t.Parallel()
			llmServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != "/v1/chat/completions" || r.Method != http.MethodPost {
					t.Errorf("LLM request = %s %s", r.Method, r.URL.Path)
				}
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(http.StatusBadRequest)
				if err := json.MarshalWrite(w, map[string]any{
					"error": map[string]string{"type": "invalid_request_error", "message": "insufficient tool messages following tool_calls message"},
				}); err != nil {
					t.Error(err)
				}
			}))
			t.Cleanup(llmServer.Close)
			endpoint, err := localStackGenAIEndpoint(t.Context(), &voicegateway.ModelConfig{Provider: "openaicompatible", Server: voicegateway.ModelServer(llmServer.URL + "/v1/chat/completions"), Model: "test-model"})
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				if err := endpoint.runtime.Close(); err != nil {
					t.Error(err)
				}
			})
			conn := dialTextSession(t, newTestTextBridge(t, &genaiLLMAdapter{provider: endpoint.provider}))
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)
			writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
			expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
			writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "status"})
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateThinking)
			kind, data := readMessage(t, ctx, conn)
			if kind != voicev3.MessageKindError {
				t.Fatalf("kind = %q, want error", kind)
			}
			var msg voicev3.Error
			if err := json.Unmarshal(data, &msg); err != nil {
				t.Fatal(err)
			}
			if !strings.HasPrefix(msg.Message, "llm: ") || !strings.Contains(msg.Message, "insufficient tool messages") || !msg.Recoverable {
				t.Fatalf("error = %+v, want a recoverable error naming the provider cause", msg)
			}
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateIdle)
		})

		t.Run("streams assistant text", func(t *testing.T) {
			t.Parallel()
			conv := &fakeConversation{
				userStep: fakeLLMStep{deltas: []string{"Hello ", "world"}, reply: llmReply{text: "Hello world"}},
			}
			conn := dialTextSession(t, newTestTextBridge(t, fixedConversationLLM{conv: conv}))
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)

			writeMessage(t, ctx, conn, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "be terse"},
			})
			expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)

			writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "hi"})
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateThinking)
			expectAssistantText(t, ctx, conn, "Hello ")
			expectAssistantText(t, ctx, conn, "world")
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateIdle)
			if got := conv.userCalls(); got != 1 {
				t.Errorf("user calls = %d, want 1", got)
			}
		})

		t.Run("runs a tool round trip", func(t *testing.T) {
			t.Parallel()
			conv := &fakeConversation{
				userStep: fakeLLMStep{reply: llmReply{toolCalls: []llmToolCall{{
					id:   "call-1",
					name: "tasks_list",
					args: jsontext.Value(`{}`),
				}}}},
				toolResultStep: fakeLLMStep{deltas: []string{"Done"}, reply: llmReply{text: "Done"}},
			}
			conn := dialTextSession(t, newTestTextBridge(t, fixedConversationLLM{conv: conv}))
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)

			writeMessage(t, ctx, conn, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "be terse"},
			})
			expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)

			writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "list tasks"})
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateThinking)
			call := expectToolCall(t, ctx, conn)
			if call.ID != "call-1" || call.Name != "tasks_list" {
				t.Fatalf("tool call = %+v, want id call-1 name tasks_list", call)
			}
			writeMessage(t, ctx, conn, voicev3.ToolResult{
				Kind:   voicev3.MessageKindToolResult,
				ID:     call.ID,
				Name:   call.Name,
				Result: jsontext.Value(`{"tasks":[]}`),
			})
			expectAssistantText(t, ctx, conn, "Done")
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateIdle)
			if got := conv.toolResultCalls(); got != 1 {
				t.Errorf("tool result calls = %d, want 1", got)
			}
		})

		t.Run("ignores a tool result for an unknown call", func(t *testing.T) {
			t.Parallel()
			conv := &fakeConversation{
				userStep: fakeLLMStep{reply: llmReply{toolCalls: []llmToolCall{{
					id:   "call-2",
					name: "tasks_list",
					args: jsontext.Value(`{}`),
				}}}},
				toolResultStep: fakeLLMStep{deltas: []string{"Done"}, reply: llmReply{text: "Done"}},
			}
			conn := dialTextSession(t, newTestTextBridge(t, fixedConversationLLM{conv: conv}))
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)

			writeMessage(t, ctx, conn, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "be terse"},
			})
			expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)

			writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "list tasks"})
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateThinking)
			call := expectToolCall(t, ctx, conn)

			// A result for a call this session never made must not advance the turn.
			writeMessage(t, ctx, conn, voicev3.ToolResult{
				Kind:   voicev3.MessageKindToolResult,
				ID:     "call-1",
				Name:   "tasks_list",
				Result: jsontext.Value(`{"stale":true}`),
			})
			writeMessage(t, ctx, conn, voicev3.ToolResult{
				Kind:   voicev3.MessageKindToolResult,
				ID:     call.ID,
				Name:   call.Name,
				Result: jsontext.Value(`{"tasks":[]}`),
			})
			expectKind(t, ctx, conn, voicev3.MessageKindError)
			expectAssistantText(t, ctx, conn, "Done")
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateIdle)
			if got := conv.toolResultIDsSnapshot(); !slices.Equal(got, []string{call.ID}) {
				t.Fatalf("tool result ids = %v, want [%s]", got, call.ID)
			}
		})

		t.Run("closes on session.close", func(t *testing.T) {
			t.Parallel()
			conn := dialTextSession(t, newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}}))
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)

			writeMessage(t, ctx, conn, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "be terse"},
			})
			expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
			writeMessage(t, ctx, conn, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
			if _, _, err := conn.Read(ctx); err == nil {
				t.Fatal("read after session.close = nil error, want connection close")
			}
		})

		t.Run("reports an unknown message kind", func(t *testing.T) {
			t.Parallel()
			conn := dialTextSession(t, newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}}))
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)

			writeMessage(t, ctx, conn, map[string]string{"kind": "bogus"})
			kind, data := readMessage(t, ctx, conn)
			if kind != voicev3.MessageKindError {
				t.Fatalf("kind = %q, want %q", kind, voicev3.MessageKindError)
			}
			var msg voicev3.Error
			if err := json.Unmarshal(data, &msg); err != nil {
				t.Fatal(err)
			}
			if !strings.Contains(msg.Message, "session.setup") {
				t.Errorf("error message = %q, want setup requirement", msg.Message)
			}
		})

		t.Run("cancels a turn then accepts the next", func(t *testing.T) {
			t.Parallel()
			conv := &blockingFirstConversation{started: make(chan struct{}), finishedFirst: make(chan struct{})}
			conn := dialTextSession(t, newTestTextBridge(t, fixedConversationLLM{conv: conv}))
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)

			writeMessage(t, ctx, conn, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "be terse"},
			})
			expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)

			writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "one"})
			select {
			case <-conv.started:
			case <-ctx.Done():
				t.Fatal("first turn did not start")
			}
			writeMessage(t, ctx, conn, voicev3.TurnCancel{Kind: voicev3.MessageKindTurnCancel})
			writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "two"})

			// The cancelled turn's interrupted and idle notices race each other; wait
			// for the next turn's assistant text.
			if text := expectAssistantTextSkippingStatus(t, ctx, conn); text != "second" {
				t.Fatalf("assistant text = %q, want second", text)
			}
			select {
			case <-conv.finishedFirst:
			case <-ctx.Done():
				t.Fatal("cancelled turn did not finish")
			}
			if got := conv.finished.Load(); got != 1 {
				t.Fatalf("finished steps = %d, want 1", got)
			}
		})
		t.Run("rejects a backend without text support", func(t *testing.T) {
			t.Parallel()
			choices, choiceErr := defaultBackendChoices(t.Context(), textlessBackend{})
			if choiceErr != nil {
				t.Fatal(choiceErr)
			}
			bridge := &Bridge{log: testlog.New(t), backends: map[string]backendConnector{"default": textlessBackend{}}, choices: choices}
			rec := httptest.NewRecorder()
			err := bridge.ServeTextChoice(t.Context(), rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/", http.NoBody), "")
			if err == nil {
				t.Fatal("ServeTextChoice() error = nil, want error")
			}
			if rec.Code != http.StatusServiceUnavailable {
				t.Fatalf("status = %d, want %d", rec.Code, http.StatusServiceUnavailable)
			}
			var body voiceapi.ErrorResponse
			if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
				t.Fatal(err)
			}
			if body.Error.Code != voiceapi.CodeVoiceBridgeUnavailable {
				t.Fatalf("code = %q, want %q", body.Error.Code, voiceapi.CodeVoiceBridgeUnavailable)
			}
		})

		t.Run("rejects an upgrade-less request without an activity log", func(t *testing.T) {
			t.Parallel()
			bridge := newTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
			rec := httptest.NewRecorder()
			if err := bridge.ServeTextChoice(t.Context(), rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/", http.NoBody), ""); err == nil {
				t.Fatal("ServeTextChoice() error = nil, want upgrade failure")
			}
			matches, err := os.ReadDir(bridge.activityLogDir)
			if err != nil {
				t.Fatal(err)
			}
			if len(matches) != 0 {
				t.Fatalf("activity log files = %v, want none", matches)
			}
		})
		t.Run("records activity", func(t *testing.T) {
			t.Parallel()
			conv := &fakeConversation{userStep: fakeLLMStep{deltas: []string{"hi"}, reply: llmReply{text: "hi"}}}
			bridge := buildTestTextBridge(t, fixedConversationLLM{conv: conv})
			conn := dialTextSession(t, bridge)
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)

			writeMessage(t, ctx, conn, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "be terse"},
			})
			expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
			writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "hi"})
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateThinking)
			expectAssistantText(t, ctx, conn, "hi")
			expectTurnStatus(t, ctx, conn, voicev3.TurnStateIdle)

			bridge.CloseAll(ctx)

			matches, err := filepath.Glob(filepath.Join(bridge.activityLogDir, "*.jsonl.zst"))
			if err != nil {
				t.Fatal(err)
			}
			if len(matches) != 1 {
				t.Fatalf("activity log files = %v, want 1", matches)
			}
			data := readActivityArchive(t, matches[0])
			for _, want := range []string{"session.setup", "user.message", "assistant.text.delta"} {
				if !bytes.Contains(data, []byte(want)) {
					t.Errorf("activity log missing %q:\n%s", want, data)
				}
			}
		})
	})

	t.Run("CloseAll", func(t *testing.T) {
		t.Parallel()
		t.Run("text session", func(t *testing.T) {
			t.Parallel()
			bridge := buildTestTextBridge(t, fixedConversationLLM{conv: &fakeConversation{}})
			conn := dialTextSession(t, bridge)
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			t.Cleanup(cancel)

			writeMessage(t, ctx, conn, voicev3.SessionSetup{
				Kind:    voicev3.MessageKindSessionSetup,
				Context: voicev3.Context{SystemInstruction: "be terse"},
			})
			expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)

			bridge.CloseAll(ctx)

			if _, _, err := conn.Read(ctx); err == nil {
				t.Fatal("read after CloseAll = nil error, want closed connection")
			}
		})
		t.Run("waits for an in-flight turn", func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, func(t *testing.T) {
				rec := &lifecycleRecorder{}
				conv := &blockingTurnConversation{
					rec: rec, entered: make(chan struct{}), canceled: make(chan struct{}), release: make(chan struct{}),
				}
				release := sync.OnceFunc(func() { close(conv.release) })
				backend := newTestLocalStackBackend(t, nil, fixedConversationLLM{conv: conv}, nil)
				as[*localStackRuntime](t, stackVariant(t, backend, clientSpeechConfig()).loaded).runtime = recordingBackendRuntime{rec: rec}
				textCtx, textCancel := context.WithCancel(t.Context())
				t.Cleanup(textCancel)
				choices, choiceErr := defaultBackendChoices(t.Context(), backend)
				if choiceErr != nil {
					t.Fatal(choiceErr)
				}
				bridge := &Bridge{
					log:            testlog.New(t),
					backends:       map[string]backendConnector{"default": backend},
					choices:        choices,
					activityLogDir: t.TempDir(),
					textCtx:        textCtx,
					textCancel:     textCancel,
				}
				client, server := net.Pipe()
				conn := dialTextSessionInMemory(t, bridge, client, server)
				t.Cleanup(release)
				ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
				t.Cleanup(cancel)

				writeMessage(t, ctx, conn, voicev3.SessionSetup{
					Kind:    voicev3.MessageKindSessionSetup,
					Context: voicev3.Context{SystemInstruction: "be terse"},
				})
				expectKind(t, ctx, conn, voicev3.MessageKindSessionReady)
				writeMessage(t, ctx, conn, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "hi"})
				select {
				case <-conv.entered:
				case <-ctx.Done():
					t.Fatal("turn did not start")
				}

				done := make(chan struct{})
				go func() { bridge.CloseAll(ctx); close(done) }()
				<-conv.canceled
				synctest.Wait()
				select {
				case <-done:
					t.Fatal("bridge closed before the canceled turn returned")
				default:
				}
				release()
				<-done

				if events := rec.snapshot(); !slices.Equal(events, []string{"turn-returned", "backend-close"}) {
					t.Fatalf("lifecycle events = %v, want [turn-returned backend-close]", events)
				}
			})
		})
		t.Run("waits for concurrent close", func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, func(t *testing.T) {
				backend := &fakeBackendConnector{}
				textCtx, textCancel := context.WithCancel(t.Context())
				t.Cleanup(textCancel)
				blocked := &blockingCloseSession{entered: make(chan struct{}), release: make(chan struct{})}
				unblock := sync.OnceFunc(func() { close(blocked.release) })
				t.Cleanup(unblock)
				b := &Bridge{
					log:      testlog.New(t),
					backends: map[string]backendConnector{"default": backend},
					textCtx:  textCtx, textCancel: textCancel,
					sessions: make(map[string]*session),
				}
				ctx, cancel := context.WithCancelCause(t.Context())
				t.Cleanup(func() { cancel(nil) })
				b.registerSession(ctx, &session{log: testlog.New(t), id: "first", cancel: cancel, backend: blocked})
				var wg sync.WaitGroup
				t.Cleanup(func() {
					unblock()
					wg.Wait()
				})
				wg.Go(func() { b.Close("first") })
				select {
				case <-blocked.entered:
				case <-time.After(time.Second):
					t.Fatal("session close did not start")
				}
				done := make(chan struct{})
				wg.Go(func() { b.CloseAll(t.Context()); close(done) })
				synctest.Wait()
				select {
				case <-done:
					t.Fatal("bridge shutdown returned before session close completed")
				default:
				}
				unblock()
				select {
				case <-done:
				case <-time.After(time.Second):
					t.Fatal("bridge shutdown did not finish after session close")
				}
				wg.Wait()
				if !backend.closed {
					t.Fatal("bridge did not close backend")
				}
			})
		})

		t.Run("removes every session", func(t *testing.T) {
			t.Parallel()
			b := newSessionsBridge(t, "first", "second")
			b.CloseAll(t.Context())
			b.sessionsMu.Lock()
			remaining := len(b.sessions)
			b.sessionsMu.Unlock()
			if remaining != 0 {
				t.Fatalf("%d sessions remain after CloseAll", remaining)
			}
		})
		t.Run("closes the backend", func(t *testing.T) {
			t.Parallel()
			backend := &fakeBackendConnector{}
			b, err := newBridgeWithBackend(t.Context(), testlog.New(t), backend, configdata.WebRTC{DisableUPnP: true}, t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			b.CloseAll(t.Context())
			if !backend.closed {
				t.Fatal("backend was not closed by CloseAll")
			}
		})
	})
	t.Run("Close", func(t *testing.T) {
		t.Parallel()
		b := newSessionsBridge(t, "first", "second")
		b.Close("first")
		b.Close("first")
		if hasSession(b, "first") || !hasSession(b, "second") {
			t.Fatalf("unexpected active sessions after Close")
		}
	})
}

// newSessionsBridge returns a bridge over a fake backend that owns a session
// of each id.
func newSessionsBridge(t *testing.T, ids ...string) *Bridge {
	backend := &fakeBackendConnector{}
	textCtx, textCancel := context.WithCancel(t.Context())
	t.Cleanup(textCancel)
	choices, err := defaultBackendChoices(t.Context(), backend)
	if err != nil {
		t.Fatal(err)
	}
	b := &Bridge{
		log:        testlog.New(t),
		backends:   map[string]backendConnector{"default": backend},
		choices:    choices,
		textCtx:    textCtx,
		textCancel: textCancel,
		sessions:   make(map[string]*session),
	}
	for _, id := range ids {
		ctx, cancel := context.WithCancelCause(t.Context())
		t.Cleanup(func() { cancel(nil) })
		b.registerSession(ctx, &session{log: testlog.New(t), id: id, cancel: cancel})
	}
	return b
}

// hasSession reports whether b owns the session id and is not stopping it.
func hasSession(b *Bridge, id string) bool {
	b.sessionsMu.Lock()
	defer b.sessionsMu.Unlock()
	sess := b.sessions[id]
	return sess != nil && !sess.stopping
}

func TestSession(t *testing.T) {
	t.Parallel()
	t.Run("close", func(t *testing.T) {
		t.Parallel()
		var logs bytes.Buffer
		backend := &fakeBackendSession{closeErr: errors.New("realtime transport cleanup failed")}
		s := &session{log: slog.New(slog.NewJSONHandler(&logs, nil)), id: "cleanup", backend: backend}
		s.close()
		var record map[string]any
		if err := json.Unmarshal(logs.Bytes(), &record); err != nil {
			t.Fatal(err)
		}
		if record["err"] != "realtime transport cleanup failed" || record["session"] != "cleanup" {
			t.Fatalf("close failure was dropped: %v", record)
		}
	})
	t.Run("audioRxLoop", func(t *testing.T) {
		t.Parallel()
		t.Run("client recognition rejects a microphone track", func(t *testing.T) {
			t.Parallel()
			backend := (&localStackRuntime{log: testlog.New(t), llm: echoLLM{}}).newSession(t.Context(), "client-recognition", nil, true)
			log, err := openActivityLog(t.TempDir(), "client-recognition", voiceapi.ProtocolV3)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				if err := log.close(); err != nil {
					t.Error(err)
				}
			})
			s := &session{log: testlog.New(t), id: "client-recognition", backend: backend, activityLog: log}
			// The loop returns before reading a track when the backend has no rate.
			s.audioRxLoop(t.Context(), nil, nil)
			data, err := os.ReadFile(log.f.Name())
			if err != nil {
				t.Fatal(err)
			}
			var record activitydata.Record
			if err := json.Unmarshal(data, &record); err != nil {
				t.Fatal(err)
			}
			var msg voicev3.Error
			if err := json.Unmarshal(record.Message, &msg); err != nil {
				t.Fatal(err)
			}
			if msg.Kind != voicev3.MessageKindError || msg.Message != "microphone: this session accepts no microphone audio" {
				t.Fatalf("recorded microphone rejection = %+v", msg)
			}
		})
	})
	t.Run("audioSendLoop", func(t *testing.T) {
		t.Parallel()
		enc, err := newEncoder()
		if err != nil {
			if strings.Contains(err.Error(), "disabled in race builds") {
				t.Skip("Opus encoder is deliberately disabled in race builds")
			}
			t.Fatal(err)
		}
		log, err := openActivityLog(t.TempDir(), "paced-playback", voiceapi.ProtocolV3)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			if err := log.close(); err != nil {
				t.Error(err)
			}
		})
		track, err := webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 1}, "audio", "playback")
		if err != nil {
			t.Fatal(err)
		}
		synctest.Test(t, func(t *testing.T) {
			ctx, cancel := context.WithCancelCause(t.Context())
			s := &session{log: testlog.New(t), audioTrack: track, activityLog: log, cancel: cancel}
			var workers sync.WaitGroup
			workers.Go(func() { s.audioSendLoop(ctx, enc) })
			t.Cleanup(func() { cancel(nil); workers.Wait() })
			synctest.Wait()
			s.addAssistantSpeechPCM(make([]byte, 2*backendOutputFrameBytes+2))
			s.finishAssistantSpeech()
			for range 3 {
				time.Sleep(frameDuration)
				synctest.Wait()
			}
			s.audioMu.Lock()
			buffered := len(s.audioBuf)
			boundaries := len(s.audioSpeech.boundaries)
			s.audioMu.Unlock()
			if buffered != 0 || boundaries != 1 || !s.assistantAudioPending() {
				t.Fatalf("last RTP frame still playing: buffer=%d boundaries=%d pending=%v", buffered, boundaries, s.assistantAudioPending())
			}
			time.Sleep(frameDuration)
			synctest.Wait()
			if s.assistantAudioPending() {
				t.Fatal("playback did not complete after final frame")
			}
			s.audioMu.Lock()
			boundaries = len(s.audioSpeech.boundaries)
			s.audioMu.Unlock()
			if boundaries != 0 {
				t.Fatal("playback completion event was not emitted")
			}
		})
	})

	t.Run("clearAssistantAudio", func(t *testing.T) {
		t.Parallel()
		s := &session{log: testlog.New(t)}
		s.addAssistantSpeechPCM(make([]byte, 2*backendOutputFrameBytes))
		s.finishAssistantSpeech()
		if !s.assistantAudioPending() {
			t.Fatal("queued output not pending")
		}
		s.audioMu.Lock()
		s.audioSpeech.tick(true)
		s.audioMu.Unlock()
		s.clearAssistantAudio()
		if s.assistantAudioPending() {
			t.Fatal("cleared output retained")
		}
		s.audioMu.Lock()
		events := s.audioSpeech.tick(false)
		s.audioMu.Unlock()
		if len(events) != 0 {
			t.Fatalf("cleared stream emitted completion: %v", events)
		}
		legacy := &session{log: testlog.New(t)}
		legacy.addAssistantPCM([]byte{1, 0})
		if legacy.audioSpeech != nil {
			t.Fatal("legacy backend opted into new speech policy")
		}
	})

	t.Run("backendReady", func(t *testing.T) {
		t.Parallel()
		t.Run("serves a connected backend session", func(t *testing.T) {
			t.Parallel()
			activityLog, err := openActivityLog(t.TempDir(), "test-session", voiceapi.ProtocolV3)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = activityLog.close() })
			sess := &session{log: testlog.New(t), id: "test-session", activityLog: activityLog, cancel: func(error) {}}
			backend := &fakeBackendConnector{}
			backendSession, err := backend.connect(t.Context(), sess.id, sess)
			if err != nil {
				t.Fatal(err)
			}
			if err := backendSession.acceptClientMessage(t.Context(), []byte(`{"kind":"session.setup"}`)); err != nil {
				t.Fatal(err)
			}
			if err := backendSession.acceptMicPCM(t.Context(), []byte{1, 2}); err != nil {
				t.Fatal(err)
			}
			if err := backendSession.close(); err != nil {
				t.Fatal(err)
			}
			if !backend.connected || !backend.session.closed {
				t.Fatalf("backend connected=%t closed=%t, want both true", backend.connected, backend.session.closed)
			}
		})
	})
}

// opusFmtp returns the fmtp parameters of the SDP's Opus payload.
func opusFmtp(sdp string) (string, bool) {
	payload := ""
	for line := range strings.SplitSeq(sdp, "\r\n") {
		rest, ok := strings.CutPrefix(line, "a=rtpmap:")
		if !ok {
			continue
		}
		fields := strings.Fields(rest)
		if len(fields) == 2 && strings.HasPrefix(fields[1], "opus/48000") {
			payload = fields[0]
		}
	}
	if payload == "" {
		return "", false
	}
	for line := range strings.SplitSeq(sdp, "\r\n") {
		if rest, ok := strings.CutPrefix(line, "a=fmtp:"+payload+" "); ok {
			return rest, true
		}
	}
	return "", false
}

func TestBackendForConfig(t *testing.T) {
	t.Run("chat", func(t *testing.T) {
		t.Setenv("CHAT_TEST_KEY", "test-secret")
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path != "/v1/chat/completions" || r.Header.Get("Authorization") != "Bearer test-secret" {
				t.Errorf("request %s, authorization %q", r.URL.Path, r.Header.Get("Authorization"))
			}
			var body struct {
				Model string `json:"model"`
			}
			if err := json.UnmarshalRead(r.Body, &body); err != nil {
				t.Error(err)
			}
			if body.Model != "custom-model" {
				t.Errorf("model = %q", body.Model)
			}
			w.Header().Set("Content-Type", "text/event-stream")
			_, _ = fmt.Fprint(w, "data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\ndata: [DONE]\n\n")
		}))
		t.Cleanup(server.Close)
		cfg := voicegateway.ResolvedConfig{Runtime: testRuntime, LLM: []voicegateway.LLMConfig{{ID: "chat", Label: "Chat", Provider: "openaicompatible", Server: voicegateway.ModelServer(server.URL + "/v1/chat/completions"), Model: "custom-model", APIKeyName: "CHAT_TEST_KEY"}}} //nolint:gosec // Environment variable name, not a credential.
		if err := cfg.Validate(); err != nil {
			t.Fatal(err)
		}
		backend, err := backendForConfig(testlog.New(t), &cfg.LLM[0], newLocalStackPool(testlog.New(t), cfg.Runtime))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			if err := backend.Close(); err != nil {
				t.Error(err)
			}
		})
		if got := backendTransports(backend); !slices.Equal(got, []voicev3.VoiceTransport{voicev3.VoiceTransportText}) {
			t.Fatalf("transports = %v", got)
		}
		local := as[*localStackBackend](t, backend)
		loaded, err := stackVariant(t, local, clientSpeechConfig()).acquire(t.Context())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(stackVariant(t, local, clientSpeechConfig()).release)
		step, err := as[*localStackRuntime](t, loaded).llm.newConversation("Be brief.", nil, false).user(t.Context(), "Hi")
		if err != nil {
			t.Fatal(err)
		}
		var text strings.Builder
		step.stream(func(f llmFragment) bool { text.WriteString(f.text); return true })
		if _, err := step.finish(); err != nil {
			t.Fatal(err)
		}
		if text.String() != "Hello" {
			t.Fatalf("reply = %q", text.String())
		}
	})
}

func TestNewBridgeWithBackend(t *testing.T) {
	t.Parallel()
	t.Run("binds UDP and defers the API", func(t *testing.T) {
		t.Parallel()
		backend := &fakeBackendConnector{}
		b, err := newBridgeWithBackend(t.Context(), testlog.New(t), backend, configdata.WebRTC{}, t.TempDir())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { b.CloseAll(t.Context()) })
		if b.udpPort == 0 {
			t.Fatal("udpPort = 0, want bound port")
		}
		if b.api != nil {
			t.Fatal("api initialized before first offer")
		}
		var lc net.ListenConfig
		conn, err := lc.ListenPacket(t.Context(), "udp4", net.JoinHostPort("", strconv.Itoa(b.udpPort)))
		if err == nil {
			_ = conn.Close()
			t.Fatal("expected UDP port to be in use")
		}
	})
}
