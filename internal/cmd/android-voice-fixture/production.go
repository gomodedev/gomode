// Serves the production voice gateway over fake model endpoints for Android emulator tests.

// Copyright 2026 Marc-Antoine Ruel. All Rights Reserved. Use of this
// source code is governed by the GNU Affero General Public License v3 that
// can be found in the LICENSE file.

package main

import (
	"context"
	"errors"
	"log/slog"
	"math"
	"net"
	"net/http"
	"os"
	"slices"
	"time"

	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"

	"github.com/gomodedev/gomode/voicegateway"
	"github.com/gomodedev/gomode/voicegateway/voicertc"
)

// productionReply is the fake language model's answer to every turn.
const productionReply = "Production gateway reply."

// productionGateway runs voicertc's bridge and local stack against a fake
// llama.cpp and OpenAI-compatible model server, so an emulator session crosses
// the production WebRTC bridge, session protocol and synthesis path without
// model weights. Its recognizer resolves against the same server, which serves
// no transcription session: gateway recognition connects and caps the
// microphone rate in its peer.answer, but recognizing speech fails. The synthetic gateway on the
// main listener stays in control of scripted media and failures; this one
// proves production behavior.
type productionGateway struct {
	log      *slog.Logger
	bridge   *voicertc.Bridge
	model    *http.Server
	logDir   string
	provider *providerRelay
}

func newProductionGateway(ctx context.Context, f *fixture) (*productionGateway, error) {
	var lc net.ListenConfig
	listener, err := lc.Listen(ctx, "tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	model := &http.Server{Handler: f.fakeModelRoutes(), ReadHeaderTimeout: 5 * time.Second}
	go func() { _ = model.Serve(listener) }()
	origin := "http://" + listener.Addr().String()
	cfg := voicegateway.Config{
		ASR: []voicegateway.ASRConfig{{ID: "production-asr", Label: "Fixture recognition", Provider: "llamacpp", Server: voicegateway.ModelServer(origin), Model: "fixture/asr"}},
		LLM: []voicegateway.LLMConfig{{ID: "production", Label: "Production gateway",
			Provider: "openaicompatible", Server: voicegateway.ModelServer(origin + "/v1/chat/completions"), Model: "fixture-llm"}},
		TTS: []voicegateway.TTSConfig{{
			ID: "production-tts", Label: "Fixture speech", Engine: voicegateway.TTSEngineGenAI,
			Provider: "llamacpp", Server: voicegateway.ModelServer(origin), Model: "fixture/tts",
		}},
		Realtime: providerChoices(),
	}
	provider, err := newProviderRelay(ctx, f)
	if err != nil {
		return nil, errors.Join(err, model.Close())
	}
	resolved, err := cfg.Resolve()
	if err != nil {
		return nil, errors.Join(err, model.Close(), provider.close())
	}
	logDir, err := os.MkdirTemp("", "android-voice-fixture-activity-")
	if err != nil {
		return nil, errors.Join(err, model.Close(), provider.close())
	}
	// Host candidates only: the emulator's user-mode network reaches the host's
	// interface addresses, and the gateway learns the client's from its checks.
	// The emulator needs no router mapping, so startup skips the SSDP search.
	bridge, err := voicertc.NewBridge(ctx, f.log, &resolved, configdata.WebRTC{DisableUPnP: true}, logDir)
	if err != nil {
		return nil, errors.Join(err, model.Close(), provider.close(), os.RemoveAll(logDir))
	}
	g := &productionGateway{log: f.log, bridge: bridge, model: model, logDir: logDir, provider: provider}
	if err := provider.serveInner(ctx, g.gateway()); err != nil {
		return nil, errors.Join(err, g.close(ctx))
	}
	f.mu.Lock()
	f.provider = provider
	f.mu.Unlock()
	return g, nil
}

// gateway serves the production gateway API.
func (g *productionGateway) gateway() http.Handler {
	return voicegateway.NewEmbeddedHandler(g.log, g.bridge, voicegateway.SingleUser{})
}

// routes serves the production gateway API and the fixture's service routes, so
// the app discovers this listener as a complete service with the same page,
// settings and MCP endpoint. Provider-media sessions cross the relay.
func (g *productionGateway) routes(service http.Handler) http.Handler {
	mux := http.NewServeMux()
	gateway := g.gateway()
	mux.Handle("/api/voicegateway/", gateway)
	mux.HandleFunc("GET /api/voicegateway/v3/voice/session", func(w http.ResponseWriter, r *http.Request) {
		if slices.Contains([]string{providerChoiceID, duplexChoiceID, turnChoiceID}, r.URL.Query().Get("choiceID")) {
			g.provider.relay(w, r)
			return
		}
		gateway.ServeHTTP(w, r)
	})
	mux.Handle("/", service)
	return mux
}

func (g *productionGateway) close(ctx context.Context) error {
	g.bridge.CloseAll(ctx)
	return errors.Join(g.model.Close(), g.provider.close(), os.RemoveAll(g.logDir))
}

// productionTone is 300 ms of a quiet 440 Hz tone at 24 kHz, enough RTP for the
// app to play the reply.
func productionTone() []int16 {
	const rate = 24000
	out := make([]int16, rate*3/10)
	for i := range out {
		out[i] = int16(2000 * math.Sin(2*math.Pi*440*float64(i)/rate))
	}
	return out
}

// productionRecorder forwards records to its handler and keeps the cause of
// each voicertc session cleanup and the microphone rate of each peer answer,
// which tests read from /fixture/stats. Recording does not depend on the handler's level.
type productionRecorder struct {
	slog.Handler

	fixture *fixture
}

func (h productionRecorder) Enabled(ctx context.Context, level slog.Level) bool {
	return level >= slog.LevelInfo || h.Handler.Enabled(ctx, level)
}

func (h productionRecorder) Handle(ctx context.Context, r slog.Record) error { //nolint:gocritic // slog.Handler passes the record by value.
	if r.Message == "voicertc: peer answered" {
		r.Attrs(func(a slog.Attr) bool {
			if a.Key == "maxPlaybackRate" {
				h.fixture.mu.Lock()
				h.fixture.stats.ProductionMicrophoneRates = append(h.fixture.stats.ProductionMicrophoneRates, int(a.Value.Int64()))
				h.fixture.mu.Unlock()
			}
			return true
		})
	}
	if r.Message == "voicertc: session cleaned up" {
		r.Attrs(func(a slog.Attr) bool {
			if a.Key == "cause" {
				h.fixture.mu.Lock()
				h.fixture.stats.ProductionCleanups = append(h.fixture.stats.ProductionCleanups, a.Value.String())
				h.fixture.mu.Unlock()
			}
			return true
		})
	}
	if !h.Handler.Enabled(ctx, r.Level) {
		return nil
	}
	return h.Handler.Handle(ctx, r)
}

func (h productionRecorder) WithAttrs(attrs []slog.Attr) slog.Handler {
	return productionRecorder{Handler: h.Handler.WithAttrs(attrs), fixture: h.fixture}
}

func (h productionRecorder) WithGroup(name string) slog.Handler {
	return productionRecorder{Handler: h.Handler.WithGroup(name), fixture: h.fixture}
}
