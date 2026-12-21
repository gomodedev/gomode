// Fakes or reaches GPT-Live, Gemini and MOSS-Live for the production gateway's provider-media choices; records what clients send.

// Copyright 2026 Marc-Antoine Ruel. All Rights Reserved. Use of this
// source code is governed by the GNU Affero General Public License v3 that
// can be found in the LICENSE file.

package main

import (
	"cmp"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/maruel/genai/base"
	"github.com/maruel/genai/scoreboard"
	"github.com/maruel/genai/smoke"

	"github.com/gomodedev/gomode/internal/geminilivetest"
	"github.com/gomodedev/gomode/internal/gptlivetest"
	"github.com/gomodedev/gomode/internal/mosslivetest"
	"github.com/gomodedev/gomode/voicegateway"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// The production gateway's realtime choices whose media peer connects the app
// straight to the provider: GPT-Live, Gemini Live Duplex, whose events channel
// the app relays, and MOSS-Live, which it reaches through TURN only and whose
// negotiated channels it relays.
const (
	providerChoiceID = "production-live"
	duplexChoiceID   = "production-duplex"
	turnChoiceID     = "production-turn"
)

// providerChoices are the realtime choices that stream media to the provider
// instead of through the gateway.
func providerChoices() []voicegateway.RealtimeConfig {
	return []voicegateway.RealtimeConfig{
		{
			ID: providerChoiceID, Label: "Fixture live",
			Provider: "openai", Model: "gpt-live-1.2",
			Media: voicegateway.RealtimeMediaProvider,
		},
		{
			ID: duplexChoiceID, Label: "Fixture duplex",
			Provider: "gemini", Model: "gemini-live-duplex-1",
			Media: voicegateway.RealtimeMediaProvider,
		},
		{
			ID: turnChoiceID, Label: "Fixture TURN",
			Provider: "moss", Model: "moss-live-1.1",
			Media: voicegateway.RealtimeMediaProvider,
		},
	}
}

// providerMedia is the fake provider's end of the app's latest provider peer
// connection.
type providerMedia interface {
	DataChannels() []string
	MicrophonePackets() int64
}

// providerSpeaker is the latest fake provider session or interaction, which
// plays its tone on request.
type providerSpeaker interface {
	Speak(d time.Duration)
}

// providerRelay relays the control WebSocket of provider-media sessions, so
// tests read the peer.playback reports the app sends and the speech events the
// gateway derives from them, and inject client messages. It runs the fake
// GPT-Live, Gemini Live Interactions and MOSS-Live endpoints, except for the
// provider the fixture reaches.
type providerRelay struct {
	fixture *fixture
	// live is the fake GPT-Live endpoint, nil when genai reaches OpenAI.
	live *gptlivetest.Server
	// gemini is the fake Live Interactions endpoint, nil when genai reaches
	// Gemini.
	gemini *geminilivetest.Server
	// moss is the fake MOSS-Live endpoint, nil when genai reaches MOSS.
	moss *mosslivetest.Server
	// inner serves the production gateway API for the relay to dial.
	inner *http.Server
	url   string

	// cancel stops the collectors, which wg owns with the inner server's
	// goroutine.
	cancel context.CancelFunc
	wg     sync.WaitGroup

	mu      sync.Mutex
	media   providerMedia
	speaker providerSpeaker
	// interaction is the latest fake Gemini interaction; connections counts
	// the offers it answered and events lists the event_type of each event
	// the app wrote to it, in order.
	interaction *geminilivetest.Interaction
	connections int
	events      []string
	// gateway is the relay's connection to the production gateway for the
	// latest provider-media session.
	gateway *websocket.Conn
}

// newProviderRelay starts the fake providers and sends genai's requests for
// api.openai.com, generativelanguage.googleapis.com and api.mosi.cn to them,
// with fixture keys. With f.liveProvider set, genai reaches that provider with
// the environment's OPENAI_API_KEY, GEMINI_API_KEY or MOSS_API_KEY instead,
// billing it.
func newProviderRelay(ctx context.Context, f *fixture) (*providerRelay, error) {
	if !slices.Contains([]string{"", "gemini", "moss", "openai"}, f.liveProvider) {
		return nil, fmt.Errorf("-live-provider %q: want gemini, moss or openai", f.liveProvider)
	}
	ctx, cancel := context.WithCancel(ctx)
	p := &providerRelay{fixture: f, cancel: cancel}
	redirect := &hostRedirect{hosts: map[string]http.RoundTripper{}, other: base.DefaultTransport}
	for _, provider := range []struct {
		name, env, host string
		start           func() (http.RoundTripper, error)
	}{
		{"openai", "OPENAI_API_KEY", "api.openai.com", func() (http.RoundTripper, error) { return p.startLive(f) }},
		{"gemini", "GEMINI_API_KEY", "generativelanguage.googleapis.com", func() (http.RoundTripper, error) { return p.startGemini(ctx, f) }},
		{"moss", "MOSS_API_KEY", "api.mosi.cn", func() (http.RoundTripper, error) { return p.startMOSS(ctx, f) }},
	} {
		if f.liveProvider == provider.name {
			if os.Getenv(provider.env) == "" {
				return nil, errors.Join(fmt.Errorf("-live-provider %s requires %s", provider.name, provider.env), p.close())
			}
			continue
		}
		t, err := provider.start()
		if err == nil {
			err = os.Setenv(provider.env, "fixture-key")
		}
		if err != nil {
			return nil, errors.Join(err, p.close())
		}
		redirect.hosts[provider.host] = t
	}
	base.DefaultTransport = redirect
	return p, nil
}

// startLive starts the fake GPT-Live endpoint and collects its sessions.
func (p *providerRelay) startLive(f *fixture) (http.RoundTripper, error) {
	live, err := gptlivetest.New(f.log)
	if err != nil {
		return nil, err
	}
	p.live = live
	// live.Close closes Sessions, which ends the collector.
	p.wg.Go(func() {
		for s := range live.Sessions() {
			p.mu.Lock()
			p.media, p.speaker = s, s
			p.mu.Unlock()
		}
	})
	return live.Transport(), nil
}

// startGemini starts the fake Live Interactions endpoint and collects its
// interactions, their peer connections and the events the app writes.
func (p *providerRelay) startGemini(ctx context.Context, f *fixture) (http.RoundTripper, error) {
	g, err := geminilivetest.New(f.log)
	if err != nil {
		return nil, err
	}
	p.gemini = g
	// g.Close closes Interactions, which ends the collector; ctx ends the
	// collectors of each interaction.
	p.wg.Go(func() {
		for in := range g.Interactions() {
			p.mu.Lock()
			p.interaction, p.speaker, p.connections, p.events = in, in, 0, nil
			p.mu.Unlock()
			p.wg.Go(func() { p.collectLegs(ctx, in) })
			p.wg.Go(func() { p.collectEvents(ctx, in) })
		}
	})
	return g.Transport(), nil
}

// startMOSS starts the fake MOSS-Live endpoint and collects its sessions. The
// emulator reaches the endpoint's TURN server at f.rtcIP.
func (p *providerRelay) startMOSS(ctx context.Context, f *fixture) (http.RoundTripper, error) {
	m, err := mosslivetest.New(ctx, f.log, cmp.Or(f.rtcIP, "127.0.0.1"))
	if err != nil {
		return nil, err
	}
	p.moss = m
	// m.Close closes Sessions, which ends the collector.
	p.wg.Go(func() {
		for s := range m.Sessions() {
			p.mu.Lock()
			p.media, p.speaker = s, s
			p.mu.Unlock()
		}
	})
	return m.Transport(), nil
}

func (p *providerRelay) collectLegs(ctx context.Context, in *geminilivetest.Interaction) {
	for {
		select {
		case leg := <-in.Legs():
			p.mu.Lock()
			if p.interaction == in {
				p.media = leg
				p.connections++
			}
			p.mu.Unlock()
		case <-ctx.Done():
			return
		}
	}
}

func (p *providerRelay) collectEvents(ctx context.Context, in *geminilivetest.Interaction) {
	for {
		b, err := in.Read(ctx)
		if err != nil {
			return
		}
		var ev struct {
			EventType string `json:"event_type"`
		}
		if json.Unmarshal(b, &ev) != nil {
			continue
		}
		p.mu.Lock()
		if p.interaction == in {
			p.events = append(p.events, ev.EventType)
		}
		p.mu.Unlock()
	}
}

// serveInner serves gateway, the production gateway API, on a loopback port
// that the relay dials.
func (p *providerRelay) serveInner(ctx context.Context, gateway http.Handler) error {
	var lc net.ListenConfig
	listener, err := lc.Listen(ctx, "tcp", "127.0.0.1:0")
	if err != nil {
		return err
	}
	p.inner = &http.Server{Handler: gateway, ReadHeaderTimeout: 5 * time.Second, BaseContext: func(net.Listener) context.Context { return ctx }}
	p.url = "ws://" + listener.Addr().String()
	inner := p.inner
	p.wg.Go(func() { _ = inner.Serve(listener) })
	return nil
}

// close stops the fake provider and the inner server and waits for their
// goroutines.
func (p *providerRelay) close() error {
	if p.live != nil {
		p.live.Close()
	}
	if p.gemini != nil {
		p.gemini.Close()
	}
	if p.moss != nil {
		p.moss.Close()
	}
	p.cancel()
	var err error
	if p.inner != nil {
		err = p.inner.Close()
	}
	p.wg.Wait()
	return err
}

// record adds the fake providers' view of the latest provider peer connection
// to stats.
func (p *providerRelay) record(stats *fixtureStats) {
	p.mu.Lock()
	defer p.mu.Unlock()
	stats.ProviderDataChannels = []string{}
	if p.media != nil {
		stats.ProviderDataChannels = p.media.DataChannels()
		stats.ProviderMicrophonePackets = p.media.MicrophonePackets()
	}
	stats.ProviderConnections = p.connections
	stats.ProviderEvents = append([]string{}, p.events...)
}

// handleSpeak makes the latest fake provider session or interaction play its
// tone for the request's milliseconds.
func (p *providerRelay) handleSpeak(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Milliseconds int `json:"milliseconds"`
	}
	if err := json.UnmarshalRead(http.MaxBytesReader(w, r.Body, 1024), &req); err != nil || req.Milliseconds <= 0 {
		http.Error(w, "milliseconds required", http.StatusBadRequest)
		return
	}
	p.mu.Lock()
	speaker := p.speaker
	p.mu.Unlock()
	if speaker == nil {
		http.Error(w, "no provider session", http.StatusConflict)
		return
	}
	speaker.Speak(time.Duration(req.Milliseconds) * time.Millisecond)
	p.fixture.writeJSON(w, map[string]bool{"ok": true})
}

// handleDropEvents closes the app's events channel on the latest fake Gemini
// interaction's connection, as Gemini does when it moves the media, and
// returns once it closed.
func (p *providerRelay) handleDropEvents(w http.ResponseWriter, r *http.Request) {
	p.mu.Lock()
	in := p.interaction
	p.mu.Unlock()
	if in == nil {
		http.Error(w, "no Gemini interaction", http.StatusConflict)
		return
	}
	if err := in.DropClientEvents(r.Context()); err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}
	p.fixture.writeJSON(w, map[string]bool{"ok": true})
}

// handleSpeech serves a spoken request for an access code as 16 kHz mono
// 16-bit little-endian PCM, the app's stream format, for live providers that
// take speech only.
func (p *providerRelay) handleSpeech(w http.ResponseWriter, _ *http.Request) {
	raw, err := scoreboard.TestdataFiles.ReadFile("testdata/speech/code-24000.flac")
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	pcm, rate, err := smoke.DecodePCM16FLAC(raw)
	if err == nil {
		pcm, err = smoke.ResamplePCM16(pcm, rate, 16000)
	}
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	_, _ = w.Write(pcm)
}

// handleEvent sends the request body, one Live Interactions server event, to
// the app on the latest fake Gemini interaction's events channel.
func (p *providerRelay) handleEvent(w http.ResponseWriter, r *http.Request) {
	var event jsontext.Value
	if err := json.UnmarshalRead(http.MaxBytesReader(w, r.Body, 4096), &event); err != nil || event.Kind() != '{' {
		http.Error(w, "a JSON event object is required", http.StatusBadRequest)
		return
	}
	p.mu.Lock()
	in := p.interaction
	p.mu.Unlock()
	if in == nil {
		http.Error(w, "no Gemini interaction", http.StatusConflict)
		return
	}
	if err := in.Send(r.Context(), string(event)); err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}
	p.fixture.writeJSON(w, map[string]bool{"ok": true})
}

// handleCancel sends turn.cancel to the production gateway on the latest
// provider-media session, as a client cancelling the provider's speech does.
// No Android path sends it with gateway speech input, which provider media
// requires.
func (p *providerRelay) handleCancel(w http.ResponseWriter, r *http.Request) {
	p.inject(w, r, voicev3.TurnCancel{Kind: voicev3.MessageKindTurnCancel, Reason: "fixture"})
}

// handleMessage sends the request's text as user.message to the production
// gateway on the latest provider-media session, as a typed message does. The
// app sends none with gateway speech input, which provider media requires.
func (p *providerRelay) handleMessage(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Text string `json:"text"`
	}
	if err := json.UnmarshalRead(http.MaxBytesReader(w, r.Body, 4096), &req); err != nil || req.Text == "" {
		http.Error(w, "text required", http.StatusBadRequest)
		return
	}
	p.inject(w, r, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: req.Text})
}

// inject writes msg to the production gateway on the latest provider-media
// session. The injected message is not in the app's count, so the session
// cannot resume after it.
func (p *providerRelay) inject(w http.ResponseWriter, r *http.Request, msg any) {
	p.mu.Lock()
	gateway := p.gateway
	p.mu.Unlock()
	if gateway == nil {
		http.Error(w, "no provider-media session", http.StatusConflict)
		return
	}
	b, err := json.Marshal(msg)
	if err == nil {
		err = gateway.Write(r.Context(), websocket.MessageText, b)
	}
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}
	p.fixture.writeJSON(w, map[string]bool{"ok": true})
}

// relay accepts the app's control WebSocket of a provider-media session and
// relays it to the production gateway, recording peer.playback reports and the
// speech events. Close statuses pass through, so the session ends as without
// the relay.
func (p *providerRelay) relay(w http.ResponseWriter, r *http.Request) {
	subprotocol := voiceapi.ProtocolV3.SessionSubprotocol()
	header := http.Header{}
	for name, values := range r.Header {
		if name == "Authorization" || strings.HasPrefix(name, "X-Service-") {
			header[name] = values
		}
	}
	gateway, resp, err := websocket.Dial(r.Context(), p.url+r.URL.RequestURI(), &websocket.DialOptions{HTTPHeader: header, Subprotocols: []string{subprotocol}})
	if resp != nil && resp.Body != nil {
		_ = resp.Body.Close()
	}
	if err != nil {
		status := http.StatusBadGateway
		if resp != nil {
			status = resp.StatusCode
		}
		http.Error(w, err.Error(), status)
		return
	}
	defer func() { _ = gateway.CloseNow() }()
	client, err := websocket.Accept(w, r, &websocket.AcceptOptions{Subprotocols: []string{subprotocol}})
	if err != nil {
		return
	}
	defer func() { _ = client.CloseNow() }()
	p.mu.Lock()
	p.gateway = gateway
	p.mu.Unlock()
	const limit = 4 << 20
	client.SetReadLimit(limit)
	gateway.SetReadLimit(limit)
	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()
	var wg sync.WaitGroup
	wg.Go(func() {
		defer cancel()
		p.pump(ctx, client, gateway, p.recordClient)
	})
	wg.Go(func() {
		defer cancel()
		p.pump(ctx, gateway, client, p.recordGateway)
	})
	wg.Wait()
}

// pump copies messages from src to dst until either ends, then closes dst with
// the status src closed with.
func (p *providerRelay) pump(ctx context.Context, src, dst *websocket.Conn, record func(kind voicev3.MessageKind, b []byte)) {
	for {
		typ, b, err := src.Read(ctx)
		if err != nil {
			if code := websocket.CloseStatus(err); code != -1 {
				_ = dst.Close(code, "")
			}
			return
		}
		var env voicev3.MessageEnvelope
		if json.Unmarshal(b, &env) == nil {
			record(env.Kind, b)
		}
		if err := dst.Write(ctx, typ, b); err != nil {
			return
		}
	}
}

func (p *providerRelay) recordClient(kind voicev3.MessageKind, b []byte) {
	if kind != voicev3.MessageKindPeerPlayback {
		return
	}
	f := p.fixture
	f.mu.Lock()
	f.stats.ProviderPlaybackReports++
	f.stats.ProviderPlayback = jsontext.Value(append([]byte(nil), b...))
	f.mu.Unlock()
}

func (p *providerRelay) recordGateway(kind voicev3.MessageKind, b []byte) {
	f := p.fixture
	if kind == voicev3.MessageKindPeerData {
		f.mu.Lock()
		f.stats.ProviderGatewayData++
		f.mu.Unlock()
		return
	}
	if kind == voicev3.MessageKindInterrupted {
		f.mu.Lock()
		f.stats.ProviderInterruptions++
		f.mu.Unlock()
		return
	}
	event := string(kind)
	switch kind {
	case voicev3.MessageKindSpeechStarted, voicev3.MessageKindSpeechEnded:
	case voicev3.MessageKindPeerOutput:
		var out voicev3.PeerOutput
		if json.Unmarshal(b, &out) != nil {
			return
		}
		event += map[bool]string{true: " muted", false: " unmuted"}[out.Muted]
	default:
		return
	}
	f.mu.Lock()
	f.stats.ProviderSpeech = append(f.stats.ProviderSpeech, event)
	if kind == voicev3.MessageKindPeerOutput {
		f.stats.ProviderOutputPlayback = append(f.stats.ProviderOutputPlayback, f.stats.ProviderPlayback)
	}
	f.mu.Unlock()
}

// hostRedirect sends the requests for each host in hosts to its fake provider
// and the rest, such as the fixture's fake local models, to other.
type hostRedirect struct {
	hosts map[string]http.RoundTripper
	other http.RoundTripper
}

func (t *hostRedirect) RoundTrip(req *http.Request) (*http.Response, error) {
	if fake := t.hosts[req.URL.Hostname()]; fake != nil {
		return fake.RoundTrip(req)
	}
	return t.other.RoundTrip(req)
}
