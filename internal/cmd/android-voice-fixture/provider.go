// Fakes or reaches GPT-Live for the production gateway's provider-media choice and records what its Android clients send.

// Copyright 2026 Marc-Antoine Ruel. All Rights Reserved. Use of this
// source code is governed by the GNU Affero General Public License v3 that
// can be found in the LICENSE file.

package main

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/maruel/genai/base"

	"github.com/gomodedev/gomode/internal/gptlivetest"
	"github.com/gomodedev/gomode/voicegateway"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// providerChoiceID is the production gateway's realtime choice whose media
// peer connects the app straight to the provider.
const providerChoiceID = "production-live"

// providerChoice is the realtime choice that streams media to GPT-Live
// instead of through the gateway.
func providerChoice() voicegateway.RealtimeConfig {
	return voicegateway.RealtimeConfig{
		ID: providerChoiceID, Label: "Fixture live",
		Provider: "openai", Model: "gpt-live-1.2",
		Media: voicegateway.RealtimeMediaProvider,
	}
}

// providerRelay relays the control WebSocket of provider-media sessions, so
// tests read the peer.playback reports the app sends and the speech events the
// gateway derives from them, and inject client messages. It runs the fake
// GPT-Live endpoint unless the fixture reaches OpenAI.
type providerRelay struct {
	fixture *fixture
	// live is the fake GPT-Live endpoint, nil when genai reaches OpenAI.
	live *gptlivetest.Server
	// inner serves the production gateway API for the relay to dial.
	inner *http.Server
	url   string

	// wg owns the session collector and the inner server's goroutine.
	wg sync.WaitGroup

	mu      sync.Mutex
	session *gptlivetest.Session
	// gateway is the relay's connection to the production gateway for the
	// latest provider-media session.
	gateway *websocket.Conn
}

// newProviderRelay starts the fake provider and sends genai's requests for
// api.openai.com to it, with a fixture key. With f.liveProvider, genai reaches
// OpenAI with the environment's OPENAI_API_KEY instead, billing it.
func newProviderRelay(f *fixture) (*providerRelay, error) {
	if f.liveProvider {
		if os.Getenv("OPENAI_API_KEY") == "" {
			return nil, errors.New("-live-provider requires OPENAI_API_KEY")
		}
		return &providerRelay{fixture: f}, nil
	}
	live, err := gptlivetest.New(f.log)
	if err != nil {
		return nil, err
	}
	base.DefaultTransport = &openAIRedirect{openai: live.Transport(), other: base.DefaultTransport}
	if err := os.Setenv("OPENAI_API_KEY", "fixture-key"); err != nil {
		live.Close()
		return nil, err
	}
	p := &providerRelay{fixture: f, live: live}
	// live.Close closes Sessions, which ends the collector.
	p.wg.Go(func() {
		for s := range live.Sessions() {
			p.mu.Lock()
			p.session = s
			p.mu.Unlock()
		}
	})
	return p, nil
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
	var err error
	if p.inner != nil {
		err = p.inner.Close()
	}
	p.wg.Wait()
	return err
}

// latest returns the most recent fake provider session, or nil.
func (p *providerRelay) latest() *gptlivetest.Session {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.session
}

// handleSpeak makes the latest provider session play its tone for the
// request's milliseconds.
func (p *providerRelay) handleSpeak(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Milliseconds int `json:"milliseconds"`
	}
	if err := json.UnmarshalRead(http.MaxBytesReader(w, r.Body, 1024), &req); err != nil || req.Milliseconds <= 0 {
		http.Error(w, "milliseconds required", http.StatusBadRequest)
		return
	}
	s := p.latest()
	if s == nil {
		http.Error(w, "no provider session", http.StatusConflict)
		return
	}
	s.Speak(time.Duration(req.Milliseconds) * time.Millisecond)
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
	f := p.fixture
	f.mu.Lock()
	f.stats.ProviderSpeech = append(f.stats.ProviderSpeech, event)
	if kind == voicev3.MessageKindPeerOutput {
		f.stats.ProviderOutputPlayback = append(f.stats.ProviderOutputPlayback, f.stats.ProviderPlayback)
	}
	f.mu.Unlock()
}

// openAIRedirect sends OpenAI's requests to the fake provider and the rest,
// such as the fixture's fake local models, to other.
type openAIRedirect struct {
	openai, other http.RoundTripper
}

func (t *openAIRedirect) RoundTrip(req *http.Request) (*http.Response, error) {
	if req.URL.Hostname() == "api.openai.com" {
		return t.openai.RoundTrip(req)
	}
	return t.other.RoundTrip(req)
}
