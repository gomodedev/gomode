// Serves a local Go Mode service and voice gateway for Android instrumented tests.

// Copyright 2026 Marc-Antoine Ruel. All Rights Reserved. Use of this
// source code is governed by the GNU Affero General Public License v3 that
// can be found in the LICENSE file.

package main

import (
	"context"
	"encoding/binary"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"maps"
	"net"
	"net/http"
	"os"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/invopop/jsonschema"
	"github.com/maruel/apisdkgen/apidto"
	"github.com/pion/webrtc/v4"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/internal/voicetest"
	"github.com/gomodedev/gomode/mcp"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// fixture serves the root settings document, a minimal MCP endpoint, and the
// voice gateway routes the Android app calls. Its synthetic assistant answers
// text sessions and bidirectional Opus media over WebRTC, both signaled on the
// native control WebSocket. It sends no resume token, so a dropped control
// connection ends its session.
type fixture struct {
	log      *slog.Logger
	rtcIP    string
	mu       sync.Mutex
	stats    fixtureStats
	peers    map[string]*mediaPeer
	settings gate
	frontend gate
	// control is the most recent control WebSocket and rtc whether it carries
	// a WebRTC session.
	control *websocket.Conn
	rtc     bool
	// provider relays the production gateway's provider-media choice.
	provider *providerRelay
	// liveProvider, "gemini", "moss" or "openai", sends that provider's provider-media
	// choice to it instead of the fake; ProviderMediaSessionTest's
	// @ModelAcceptance cases need it.
	liveProvider string
}

// waitLocked returns with f.mu held, reporting false when the client abandons
// the request first.
func (f *fixture) waitLocked(r *http.Request, g *gate) bool {
	for g.closed {
		changed := g.changed
		f.mu.Unlock()
		select {
		case <-changed:
		case <-r.Context().Done():
			f.mu.Lock()
			return false
		}
		f.mu.Lock()
	}
	return true
}

func (f *fixture) routes() http.Handler {
	f.settings = newGate()
	f.frontend = newGate()
	mux := http.NewServeMux()
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write([]byte(`<!doctype html><html lang="en"><title>Voice fixture</title>
<h1>Voice fixture server</h1>
<p id="counter">Tool count: 0</p><script>
document.body.append(document.createTextNode(location.href));
const binding = window.goModeFrontendDocument;
let documentID = '', token = null, dataReady = false, count = 0, request = 0;
const tools = ['fixture_echo','fixture_logout','fixture_reload','fixture_state'].map(name =>
  ({name,description:'Exercise the hosted document',parameters:{type:'object',properties:{}}}));
function publishPreparation() {
  if (token) gomodeFrontendReadiness.postMessage(JSON.stringify({document:documentID,token,scope:String(request),ready:dataReady,tools:dataReady?tools:[]}));
}
function revokeFrontend() {
  dataReady = false; publishPreparation();
  const frontendRequest = String(++request);
  binding.then(document => gomodeAuth.postMessage(JSON.stringify({authChanging:true,frontendDocument:document,frontendRequest})));
}
window.dispatchGoModeVoiceTool = call => {
  if (call.document !== documentID || call.token !== token || call.scope !== String(request)) return;
  Promise.resolve().then(() => executeTool(call.name,call.args)).then(result =>
    gomodeFrontendToolResult.postMessage(JSON.stringify({...call,result})));
};
window.cancelGoModeVoiceTool = () => {};
function executeTool(name, args) {
  if (name === 'fixture_logout') revokeFrontend();
  if (name === 'fixture_reload') location.reload();
  if (name !== 'fixture_state') document.getElementById('counter').textContent = 'Tool count: ' + (++count);
  return {url:location.href, document:documentID, count, visible:goModeHost.isPageVisible(), connected:goModeHost.isVoiceConnected()};
};
binding.then(document => {
  documentID = document;
  const frontendRequest = String(++request);
  gomodeAuth.onmessage = event => {
    const value = JSON.parse(event.data);
    if (value.frontendDocument !== document || value.frontendRequest !== frontendRequest || request !== Number(frontendRequest)) return;
    token = value.frontendToken;
    publishPreparation();
    fetch('/fixture/frontend').then(response => response.json()).then(() => {
      if (request !== Number(frontendRequest)) return;
      dataReady = true; publishPreparation();
      return fetch('/fixture/frontend-published', {method:'POST'});
    }).catch(error => console.error('Fixture preparation failed', error));
  };
  gomodeAuth.postMessage(JSON.stringify({authChanged:true,nativeAccess:true,frontendDocument:document,frontendRequest}));
});
</script></html>`))
	})
	mux.HandleFunc("GET /.well-known/gomode.json", f.handleSettings)
	mux.HandleFunc("POST /api/mcp", f.handleMCP)
	mux.HandleFunc("GET /api/voicegateway/v3/voice/choices", f.handleChoices)
	mux.HandleFunc("GET /api/voicegateway/v3/voice/health", f.handleHealth)
	mux.HandleFunc("GET /api/voicegateway/v3/voice/session", f.handleSession)
	mux.HandleFunc("GET /fixture/stats", f.handleStats)
	mux.HandleFunc("POST /fixture/config", f.handleConfig)
	mux.HandleFunc("POST /fixture/tool", f.handleTool)
	mux.HandleFunc("POST /fixture/cancel", f.handleCancel)
	mux.HandleFunc("POST /fixture/interrupt", f.handleInterrupt)
	mux.HandleFunc("POST /fixture/drop", f.handleDrop)
	mux.HandleFunc("POST /fixture/provider-speak", f.withProvider((*providerRelay).handleSpeak))
	mux.HandleFunc("POST /fixture/provider-cancel", f.withProvider((*providerRelay).handleCancel))
	mux.HandleFunc("POST /fixture/provider-message", f.withProvider((*providerRelay).handleMessage))
	mux.HandleFunc("POST /fixture/provider-event", f.withProvider((*providerRelay).handleEvent))
	mux.HandleFunc("GET /fixture/provider-speech", f.withProvider((*providerRelay).handleSpeech))
	mux.HandleFunc("POST /fixture/provider-drop-events", f.withProvider((*providerRelay).handleDropEvents))
	mux.HandleFunc("GET /fixture/frontend", f.handleFrontend)
	mux.HandleFunc("POST /fixture/frontend-published", func(w http.ResponseWriter, _ *http.Request) {
		f.mu.Lock()
		f.stats.FrontendPublished++
		f.mu.Unlock()
		f.writeJSON(w, map[string]bool{"ok": true})
	})
	// Imitate the gateway, whose errors carry the request ID.
	return apidto.RequestIDHandler(mux)
}

// settingsDocument is the manifest the app fetches. The voice gateway URL is a
// same-origin path, so the app resolves an embedded gateway with no token
// endpoint and sends no service authorization.
func (f *fixture) settingsDocument() gomode.Settings {
	return gomode.Settings{
		Service:        "gomode-fixture",
		ServiceVersion: "1.0.0",
		APIVersion:     1,
		WebShell: gomode.WebShellSettings{
			BridgeVersion: 3,
			ToolGroups: []gomode.ToolGroup{{
				Name:            "fixture",
				Description:     "Fixture task tools.",
				Endpoint:        "/api/mcp",
				ProtocolVersion: mcp.ProtocolVersion,
			}},
			VoiceGateway: gomode.VoiceGatewaySettings{URL: "/"},
		},
	}
}

func (f *fixture) handleSettings(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	f.stats.SettingsRequests++
	served := f.waitLocked(r, &f.settings)
	if served {
		f.stats.SettingsServed++
	} else {
		f.stats.SettingsAbandoned++
	}
	f.mu.Unlock()
	if !served {
		return
	}
	f.log.InfoContext(r.Context(), "settings", "path", r.URL.Path)
	f.writeJSON(w, f.settingsDocument())
}

// mcpRequest is the subset of a JSON-RPC 2.0 request the fixture answers.
type mcpRequest struct {
	JSONRPC string         `json:"jsonrpc"`
	ID      jsontext.Value `json:"id"`
	Method  string         `json:"method"`
	Params  mcpParams      `json:"params"`
}

// mcpParams is the subset of request params the fixture reads: the tools/call tool name.
type mcpParams struct {
	Name string `json:"name"`
}

// The fixture's MCP tools. fixtureLookupTool is read-only, so clients declare
// it readOnly and async. It answers only once its caller abandons the request, which
// MCP's Streamable HTTP transport defines as cancellation, or after
// lookupTimeout. fixtureNoteTool and fixtureSecretWordTool, without
// annotations, answer at once; the latter returns secretWord, which a real
// model repeats.
const (
	fixtureLookupTool     = "fixture_lookup"
	fixtureNoteTool       = "fixture_note"
	fixtureSecretWordTool = "fixture_secret_word"
	lookupTimeout         = time.Minute
	secretWord            = "pineapple"
)

// fixtureTools are the tools/list tools.
var fixtureTools = []mcp.ToolDescriptor{
	{
		Name:        fixtureLookupTool,
		Description: "Look up the fixture service's status.",
		InputSchema: &jsonschema.Schema{Type: "object"},
		Annotations: &mcp.ToolAnnotations{ReadOnlyHint: true},
	},
	{
		Name:        fixtureNoteTool,
		Description: "Record a note on the fixture service.",
		InputSchema: &jsonschema.Schema{Type: "object"},
	},
	{
		Name:        fixtureSecretWordTool,
		Description: "Return today's secret word.",
		InputSchema: &jsonschema.Schema{Type: "object"},
	},
}

// handleMCP answers the MCP calls that voice setup makes. Resource calls return
// an empty list: the app treats service context as advisory.
func (f *fixture) handleMCP(w http.ResponseWriter, r *http.Request) {
	var req mcpRequest
	if err := json.UnmarshalRead(r.Body, &req); err != nil {
		http.Error(w, "invalid JSON-RPC request", http.StatusBadRequest)
		return
	}
	f.log.InfoContext(r.Context(), "mcp", "method", req.Method)
	var result any
	switch req.Method {
	case "server/discover":
		result = mcp.ServerDiscoverResult{
			ResultType:        mcp.ResultTypeComplete,
			SupportedVersions: []string{mcp.ProtocolVersion},
			ServerInfo:        mcp.Implementation{Name: "android-voice-fixture", Version: "1.0.0"},
			Instructions:      "Fixture service. Answer in one word.",
			TTLMS:             mcp.DefaultTTLMS,
			CacheScope:        mcp.CacheScopePrivate,
		}
	case "tools/list":
		f.mu.Lock()
		f.stats.MCPToolLists++
		f.mu.Unlock()
		result = mcp.ToolsListResult{
			ResultType: mcp.ResultTypeComplete,
			Tools:      fixtureTools,
			TTLMS:      mcp.DefaultTTLMS,
			CacheScope: mcp.CacheScopePrivate,
		}
	case "tools/call":
		var ok bool
		if result, ok = f.callTool(r.Context(), req.Params.Name); !ok {
			return
		}
	case "resources/list":
		result = mcp.ResourcesListResult{
			ResultType: mcp.ResultTypeComplete,
			Resources:  []mcp.ResourceDescriptor{},
			TTLMS:      mcp.DefaultTTLMS,
			CacheScope: mcp.CacheScopePrivate,
		}
	default:
		f.writeJSON(w, map[string]any{
			"jsonrpc": "2.0",
			"id":      req.ID,
			"error":   map[string]any{"code": -32601, "message": "method not found: " + req.Method},
		})
		return
	}
	f.writeJSON(w, map[string]any{"jsonrpc": "2.0", "id": req.ID, "result": result})
}

// callTool runs one fixture tool. It reports false when the caller abandoned a
// fixtureLookupTool call, which then has no response.
func (f *fixture) callTool(ctx context.Context, name string) (any, bool) {
	f.mu.Lock()
	f.stats.MCPToolCalls = append(f.stats.MCPToolCalls, name)
	f.mu.Unlock()
	switch name {
	case fixtureLookupTool:
		select {
		case <-ctx.Done():
			f.mu.Lock()
			f.stats.MCPToolCallsCancelled = append(f.stats.MCPToolCallsCancelled, name)
			f.mu.Unlock()
			return nil, false
		case <-time.After(lookupTimeout):
		}
	case fixtureNoteTool:
	case fixtureSecretWordTool:
		return mcp.ToolCallResult{
			ResultType:        mcp.ResultTypeComplete,
			Content:           []mcp.ContentBlock{},
			StructuredContent: map[string]string{"word": secretWord},
		}, true
	default:
		return mcp.ToolCallResult{
			ResultType: mcp.ResultTypeComplete,
			Content:    []mcp.ContentBlock{{Type: mcp.ContentTypeText, Text: "unknown tool " + name}},
			IsError:    true,
		}, true
	}
	return mcp.ToolCallResult{
		ResultType:        mcp.ResultTypeComplete,
		Content:           []mcp.ContentBlock{},
		StructuredContent: map[string]string{"tool": name},
	}, true
}

func (f *fixture) handleHealth(w http.ResponseWriter, _ *http.Request) {
	f.writeJSON(w, map[string]any{"status": "ok"})
}

// handleChoices advertises one composable choice with every stage ownership.
func (f *fixture) handleChoices(w http.ResponseWriter, _ *http.Request) {
	client, gateway := voicev3.SpeechLocationClient, voicev3.SpeechLocationGateway
	f.writeJSON(w, voicev3.VoiceChoicesResp{
		Choices: []voicev3.VoiceChoice{{
			ID:         "fixture",
			Label:      "Fixture text",
			Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText, voicev3.VoiceTransportWebRTC},
			SpeechModes: []voicev3.SpeechConfig{
				{Input: client, Output: client},
				{Input: client, Output: gateway},
				{Input: gateway, Output: client},
				{Input: gateway, Output: gateway},
			},
			Composable: true,
		}},
		RecognitionModels: []voicev3.RecognitionModel{{ID: "fixture-asr", Label: "Fixture recognition"}},
		SynthesisModels:   []voicev3.SynthesisModel{{ID: "fixture-tts", Label: "Fixture speech"}},
		Defaults: []voicev3.VoiceChoiceDefault{
			{Transport: voicev3.VoiceTransportText, ID: "fixture"},
			{Transport: voicev3.VoiceTransportWebRTC, ID: "fixture"},
		},
	})
}

// handleSession serves the native control WebSocket for the transport query
// parameter.
func (f *fixture) handleSession(w http.ResponseWriter, r *http.Request) {
	transport := voicev3.VoiceTransport(r.URL.Query().Get("transport"))
	if transport != voicev3.VoiceTransportText && transport != voicev3.VoiceTransportWebRTC {
		voiceapi.WriteError(f.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "unsupported transport"})
		return
	}
	subprotocol := voiceapi.ProtocolV3.SessionSubprotocol()
	if !slices.ContainsFunc(r.Header.Values("Sec-WebSocket-Protocol"), func(header string) bool {
		return slices.Contains(strings.Split(strings.ReplaceAll(header, " ", ""), ","), subprotocol)
	}) {
		voiceapi.WriteError(f.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "the " + subprotocol + " subprotocol is required"})
		return
	}
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{Subprotocols: []string{subprotocol}})
	if err != nil {
		f.log.WarnContext(r.Context(), "accept control session", "err", err)
		return
	}
	defer func() { _ = conn.CloseNow() }()
	conn.SetReadLimit(1 << 20)
	rtc := transport == voicev3.VoiceTransportWebRTC
	f.mu.Lock()
	f.control, f.rtc = conn, rtc
	f.mu.Unlock()
	defer func() {
		f.mu.Lock()
		if f.control == conn {
			f.control = nil
		}
		f.mu.Unlock()
	}()
	if rtc {
		f.serveRTC(r.Context(), conn)
	} else {
		f.serveText(r.Context(), conn)
	}
}

// readMessage reads the next client message, reporting false once the
// connection ends.
func (f *fixture) readMessage(ctx context.Context, conn *websocket.Conn) (voicev3.MessageKind, []byte, bool) {
	for {
		_, data, err := conn.Read(ctx)
		if err != nil {
			f.log.InfoContext(ctx, "control session closed", "err", err)
			return "", nil, false
		}
		var env voicev3.MessageEnvelope
		if err := json.Unmarshal(data, &env); err != nil {
			f.log.WarnContext(ctx, "decode client message", "err", err)
			continue
		}
		f.log.InfoContext(ctx, "client message", "kind", env.Kind)
		return env.Kind, data, true
	}
}

// serveText answers one text session: setup, then a canned assistant turn for
// every user message.
func (f *fixture) serveText(ctx context.Context, conn *websocket.Conn) {
	f.mu.Lock()
	f.stats.TextActive++
	f.mu.Unlock()
	defer func() {
		f.mu.Lock()
		f.stats.TextActive--
		f.mu.Unlock()
	}()
	for {
		kind, data, ok := f.readMessage(ctx, conn)
		if !ok {
			return
		}
		switch kind {
		case voicev3.MessageKindSessionSetup:
			f.mu.Lock()
			f.stats.TextSetups++
			f.mu.Unlock()
			for _, reply := range voicetest.GatewayReplies(kind) {
				if !writeMessage(ctx, f.log, conn, reply) {
					return
				}
			}
		case voicev3.MessageKindUserMessage:
			for _, reply := range voicetest.GatewayReplies(kind) {
				if !writeMessage(ctx, f.log, conn, reply) {
					return
				}
			}
			f.mu.Lock()
			f.stats.TextTurns++
			f.mu.Unlock()
		case voicev3.MessageKindSessionClose:
			_ = conn.Close(websocket.StatusNormalClosure, "closed")
			return
		case voicev3.MessageKindToolResult:
			f.recordToolResult(data)
		case voicev3.MessageKindContextUpdate, voicev3.MessageKindTurnCancel:
			// Valid client messages the fixture does not act on: it never calls
			// tools or runs a cancellable turn. The "client message" log above
			// records each one.
		default:
			// Gateway-to-client kinds are invalid from a client.
			f.log.WarnContext(ctx, "unexpected client message kind", "kind", kind)
		}
	}
}

// serveRTC signals one WebRTC session: session.setup gets a peer.plan, its
// peer.offer gets a peer.answer, and the media peer answers later messages.
// The session ends with its control connection, and a lost peer closes that
// connection abnormally, as a lost gateway does.
func (f *fixture) serveRTC(ctx context.Context, conn *websocket.Conn) {
	var setup *voicev3.SessionSetup
	var plan string
	var peer *mediaPeer
	defer func() {
		if peer != nil {
			peer.close()
		}
	}()
	for {
		kind, data, ok := f.readMessage(ctx, conn)
		if !ok {
			return
		}
		switch {
		case kind == voicev3.MessageKindSessionSetup && setup == nil:
			setup = &voicev3.SessionSetup{}
			if err := json.Unmarshal(data, setup); err != nil {
				_ = conn.Close(websocket.StatusPolicyViolation, "invalid session.setup")
				return
			}
			f.mu.Lock()
			f.stats.RTCSetups++
			f.stats.RTCSetup = append(jsontext.Value(nil), data...)
			plan = fmt.Sprintf("plan-%d", f.stats.RTCSetups)
			f.mu.Unlock()
			if !writeMessage(ctx, f.log, conn, voicev3.PeerPlan{Kind: voicev3.MessageKindPeerPlan, ID: plan, Remote: voicev3.PeerRemoteGateway}) {
				return
			}
		case kind == voicev3.MessageKindPeerOffer && peer == nil && setup != nil:
			var offer voicev3.PeerOffer
			if err := json.Unmarshal(data, &offer); err != nil || offer.PlanID != plan {
				_ = conn.Close(websocket.StatusPolicyViolation, "invalid peer.offer")
				return
			}
			var sdp string
			var err error
			if peer, sdp, err = f.answer(ctx, conn, offer.SDP); err != nil {
				// The gateway reports a failed answer and ends the session.
				f.log.WarnContext(ctx, "answer fixture offer", "err", err)
				writeMessage(ctx, f.log, conn, voicev3.Error{Kind: voicev3.MessageKindError, Message: "media: " + err.Error()})
				return
			}
			// The control session ends with its media.
			go func() {
				<-peer.done
				_ = conn.CloseNow()
			}()
			if !writeMessage(ctx, f.log, conn, voicev3.PeerAnswer{Kind: voicev3.MessageKindPeerAnswer, PlanID: plan, SDP: sdp}) {
				return
			}
			peer.spawn(func() { peer.start(setup) })
		case peer != nil:
			peer.handleMessage(kind, data)
		default:
			f.log.WarnContext(ctx, "unexpected client message before peer.answer", "kind", kind)
		}
	}
}

func writeMessage(ctx context.Context, log *slog.Logger, conn *websocket.Conn, msg any) bool {
	data, err := json.Marshal(msg)
	if err != nil {
		log.ErrorContext(ctx, "encode gateway message", "err", err)
		return false
	}
	if err := conn.Write(ctx, websocket.MessageText, data); err != nil {
		log.WarnContext(ctx, "write gateway message", "err", err)
		return false
	}
	return true
}

func (f *fixture) writeJSON(w http.ResponseWriter, body any) {
	w.Header().Set("Content-Type", "application/json")
	if err := json.MarshalWrite(w, body); err != nil {
		f.log.Error("write JSON response", "err", err)
	}
}

// fakeModelRoutes answers the requests the local stack makes: the llama.cpp
// health ping and vocabulary probe at load, one streamed synthesis per reply
// sentence, and an OpenAI-compatible chat completion per turn.
func (f *fixture) fakeModelRoutes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) {
		f.writeJSON(w, map[string]string{"status": "ok"})
	})
	mux.HandleFunc("POST /tokenize", func(w http.ResponseWriter, _ *http.Request) {
		// A vocabulary without Qwen3-TTS language tokens accepts every language.
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, `{"tokens":[{"id":1,"piece":"<|"}]}`)
	})
	mux.HandleFunc("POST /v1/audio/speech", func(w http.ResponseWriter, _ *http.Request) {
		f.mu.Lock()
		f.stats.ProductionSpeech++
		f.mu.Unlock()
		w.Header().Set("Content-Type", "audio/pcm;rate=24000;encoding=signed-int;bits=16")
		_ = binary.Write(w, binary.LittleEndian, productionTone())
	})
	mux.HandleFunc("POST /v1/chat/completions", func(w http.ResponseWriter, _ *http.Request) {
		f.mu.Lock()
		f.stats.ProductionTurns++
		f.mu.Unlock()
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = io.WriteString(w, `data: {"choices":[{"index":0,"delta":{"content":"`+productionReply+`"},"finish_reason":null}]}

data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}

data: [DONE]

`)
	})
	return mux
}

func (f *fixture) handleStats(w http.ResponseWriter, _ *http.Request) {
	f.mu.Lock()
	stats := f.stats
	stats.ToolResults = append([]jsontext.Value(nil), f.stats.ToolResults...)
	stats.MicFrameSamples = maps.Clone(f.stats.MicFrameSamples)
	stats.MicTones = maps.Clone(f.stats.MicTones)
	stats.RTCUserMessages = append([]string{}, f.stats.RTCUserMessages...)
	stats.ProductionCleanups = append([]string{}, f.stats.ProductionCleanups...)
	stats.ProductionMicrophoneRates = append([]int{}, f.stats.ProductionMicrophoneRates...)
	stats.MCPToolCalls = append([]string{}, f.stats.MCPToolCalls...)
	stats.MCPToolCallsCancelled = append([]string{}, f.stats.MCPToolCallsCancelled...)
	stats.ProviderSpeech = append([]string{}, f.stats.ProviderSpeech...)
	stats.ProviderOutputPlayback = append([]jsontext.Value{}, f.stats.ProviderOutputPlayback...)
	provider := f.provider
	f.mu.Unlock()
	stats.ProviderDataChannels = []string{}
	stats.ProviderEvents = []string{}
	if provider != nil {
		provider.record(&stats)
	}
	f.writeJSON(w, stats)
}

// withProvider serves handler with the production gateway's fake provider, or
// rejects the request without a production gateway.
func (f *fixture) withProvider(handler func(*providerRelay, http.ResponseWriter, *http.Request)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		provider := f.provider
		f.mu.Unlock()
		if provider == nil {
			http.Error(w, "no production gateway", http.StatusConflict)
			return
		}
		handler(provider, w, r)
	}
}

func (f *fixture) handleConfig(w http.ResponseWriter, r *http.Request) {
	// Each request changes only the gates it names.
	var cfg fixtureConfig
	if err := json.UnmarshalRead(http.MaxBytesReader(w, r.Body, 1024), &cfg); err != nil {
		http.Error(w, "invalid fixture config", http.StatusBadRequest)
		return
	}
	f.mu.Lock()
	if cfg.SettingsBlocked != nil {
		f.settings.setLocked(*cfg.SettingsBlocked)
	}
	if cfg.FrontendBlocked != nil {
		f.frontend.setLocked(*cfg.FrontendBlocked)
	}
	f.mu.Unlock()
	f.writeJSON(w, map[string]bool{"ok": true})
}

func (f *fixture) handleFrontend(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	f.stats.FrontendPreparations++
	released := f.waitLocked(r, &f.frontend)
	f.mu.Unlock()
	if released {
		f.writeJSON(w, []any{})
	}
}

// answer creates the media peer of the control session conn for offer.
func (f *fixture) answer(ctx context.Context, conn *websocket.Conn, offer string) (_ *mediaPeer, sdp string, err error) {
	var settings webrtc.SettingEngine
	settings.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	settings.SetIncludeLoopbackCandidate(true)
	if f.rtcIP != "" {
		// The stock emulator reaches host loopback through its documented 10.0.2.2 alias.
		// Unlike HTTP, adb reverse cannot forward ICE's bidirectional UDP traffic.
		if err := settings.SetICEAddressRewriteRules(webrtc.ICEAddressRewriteRule{
			External: []string{f.rtcIP}, AsCandidateType: webrtc.ICECandidateTypeHost,
			Mode: webrtc.ICEAddressRewriteReplace,
		}); err != nil {
			return nil, "", err
		}
	}
	pc, err := webrtc.NewAPI(webrtc.WithSettingEngine(settings)).NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		return nil, "", err
	}
	mediaCtx, cancel := context.WithCancel(ctx) //nolint:gosec // The peer owns cancellation: mediaPeer.requestClose calls it.
	f.mu.Lock()
	f.stats.RTCOffers++
	id := fmt.Sprintf("fixture-%d", f.stats.RTCOffers)
	peer := &mediaPeer{
		fixture: f, id: id, pc: pc, control: conn, ctx: mediaCtx, cancel: cancel,
		done: make(chan struct{}), connected: make(chan struct{}),
	}
	peer.lifecycle.Go(func() {
		<-mediaCtx.Done()
		peer.mu.Lock()
		peer.closing = true
		peer.mu.Unlock()
		if err := pc.Close(); err != nil {
			f.log.Warn("close fixture peer", "err", err)
		}
		peer.workers.Wait()
		f.mu.Lock()
		delete(f.peers, id)
		f.stats.RTCActive--
		f.mu.Unlock()
		close(peer.done)
	})
	if f.peers == nil {
		f.peers = make(map[string]*mediaPeer)
	}
	f.peers[id] = peer
	f.stats.RTCActive++
	f.mu.Unlock()
	failed := true
	defer func() {
		if failed {
			peer.close()
		}
	}()
	var connected sync.Once
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateConnected {
			connected.Do(func() { close(peer.connected) })
		}
		if state == webrtc.PeerConnectionStateFailed || state == webrtc.PeerConnectionStateClosed {
			// PeerConnection.Close can wait for its callbacks. Finish closure outside that callback.
			peer.requestClose()
		}
	})
	pc.OnTrack(peer.receiveMic)
	pc.OnICEConnectionStateChange(func(state webrtc.ICEConnectionState) {
		if state == webrtc.ICEConnectionStateDisconnected {
			peer.requestClose()
		}
	})
	track, err := webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{
		MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 2,
	}, "fixture-assistant", "fixture")
	if err != nil {
		return nil, "", err
	}
	sender, err := pc.AddTrack(track)
	if err != nil {
		return nil, "", err
	}
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer}); err != nil {
		return nil, "", err
	}
	answer, err := pc.CreateAnswer(nil)
	if err != nil {
		return nil, "", err
	}
	gathered := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(answer); err != nil {
		return nil, "", err
	}
	select {
	case <-gathered:
	case <-ctx.Done():
		return nil, "", ctx.Err()
	}
	peer.spawn(func() { peer.receiveReports(sender) })
	peer.spawn(func() { peer.sendTone(track) })
	failed = false
	return peer, pc.LocalDescription().SDP, nil
}

func (f *fixture) recordToolResult(data []byte) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.stats.ToolResults) == 20 {
		f.stats.ToolResults = f.stats.ToolResults[1:]
	}
	f.stats.ToolResults = append(f.stats.ToolResults, append(jsontext.Value(nil), data...))
}

// handleTool sends the tool.call in the request body to the connected client.
func (f *fixture) handleTool(w http.ResponseWriter, r *http.Request) {
	var call voicev3.ToolCall
	if err := json.UnmarshalRead(http.MaxBytesReader(w, r.Body, 8192), &call); err != nil {
		http.Error(w, "invalid tool call", http.StatusBadRequest)
		return
	}
	call.Kind = voicev3.MessageKindToolCall
	f.sendToClient(w, r, call)
}

// handleCancel sends tool.cancel for the call ID in the request body, as the
// gateway does when the model cancels a pending call.
func (f *fixture) handleCancel(w http.ResponseWriter, r *http.Request) {
	var cancel voicev3.ToolCancel
	if err := json.UnmarshalRead(http.MaxBytesReader(w, r.Body, 1024), &cancel); err != nil || cancel.ID == "" {
		http.Error(w, "invalid tool cancel", http.StatusBadRequest)
		return
	}
	cancel.Kind = voicev3.MessageKindToolCancel
	f.sendToClient(w, r, cancel)
}

// sendToClient sends msg on the current control session and answers the
// fixture request.
func (f *fixture) sendToClient(w http.ResponseWriter, r *http.Request, msg any) {
	f.mu.Lock()
	conn := f.control
	f.mu.Unlock()
	if conn == nil {
		http.Error(w, "no connected session", http.StatusConflict)
		return
	}
	data, err := json.Marshal(msg)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	if err := conn.Write(r.Context(), websocket.MessageText, data); err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}
	f.writeJSON(w, map[string]bool{"ok": true})
}

// handleInterrupt reports user speech interrupting the current WebRTC turn,
// as gateway recognition does on barge-in.
func (f *fixture) handleInterrupt(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	rtc := f.control != nil && f.rtc
	f.mu.Unlock()
	if !rtc {
		http.Error(w, "no connected WebRTC session", http.StatusConflict)
		return
	}
	f.sendToClient(w, r, voicev3.Interrupted{Kind: voicev3.MessageKindInterrupted})
}

// handleDrop closes every WebRTC peer and its control connection without a
// close handshake, as a lost gateway does. The client sees its control
// connection fail and recovers with a new session.
func (f *fixture) handleDrop(w http.ResponseWriter, _ *http.Request) {
	f.mu.Lock()
	peers := slices.Collect(maps.Values(f.peers))
	f.mu.Unlock()
	if len(peers) == 0 {
		http.Error(w, "no WebRTC session", http.StatusConflict)
		return
	}
	for _, peer := range peers {
		peer.close()
	}
	f.writeJSON(w, map[string]bool{"ok": true})
}

// gate holds requests until a test opens it through /fixture/config, so a test
// observes an exact startup stage instead of racing a fixed delay. The fixture
// mutex guards it.
type gate struct {
	closed  bool
	changed chan struct{}
}

func newGate() gate {
	return gate{changed: make(chan struct{})}
}

func (g *gate) setLocked(closed bool) {
	if g.closed != closed {
		g.closed = closed
		close(g.changed)
		g.changed = make(chan struct{})
	}
}

// run serves the synthetic gateway on addr and the production gateway on
// productionAddr until ctx ends or a server fails.
func run(ctx context.Context, f *fixture, addr, productionAddr string) (err error) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	var lc net.ListenConfig
	listener, err := lc.Listen(ctx, "tcp", addr)
	if err != nil {
		return err
	}
	productionListener, err := lc.Listen(ctx, "tcp", productionAddr)
	if err != nil {
		return errors.Join(err, listener.Close())
	}
	production, err := newProductionGateway(ctx, f)
	if err != nil {
		return errors.Join(err, listener.Close(), productionListener.Close())
	}
	defer func() { err = errors.Join(err, production.close(context.WithoutCancel(ctx))) }()
	service := f.routes()
	servers := []*http.Server{
		{Handler: service, ReadHeaderTimeout: 5 * time.Second, BaseContext: func(net.Listener) context.Context { return ctx }},
		{Handler: production.routes(service), ReadHeaderTimeout: 5 * time.Second, BaseContext: func(net.Listener) context.Context { return ctx }},
	}
	// The runner reads these lines to learn the ports when the addresses use port 0.
	f.log.InfoContext(ctx, "listening", "addr", listener.Addr().String())
	f.log.InfoContext(ctx, "production listening", "addr", productionListener.Addr().String())
	errs := make(chan error, 2)
	for i, l := range []net.Listener{listener, productionListener} {
		go func() { errs <- servers[i].Serve(l) }()
	}
	select {
	case err = <-errs:
	case <-ctx.Done():
	}
	for _, srv := range servers {
		err = errors.Join(err, srv.Close())
	}
	return err
}

func main() {
	addr := flag.String("addr", "127.0.0.1:0", "listen address")
	productionAddr := flag.String("production-addr", "127.0.0.1:0", "production gateway listen address")
	rtcIP := flag.String("rtc-ip", "", "host candidate address visible from the emulator (10.0.2.2)")
	liveProvider := flag.String("live-provider", "", "send this provider's provider-media choice to it, billing it: gemini with GEMINI_API_KEY, moss with MOSS_API_KEY or openai with OPENAI_API_KEY")
	flag.Parse()
	f := &fixture{rtcIP: *rtcIP, liveProvider: *liveProvider}
	// The recorder exposes the bridge's session cleanup causes to tests. genai and
	// genaipy log through the default logger.
	log := slog.New(productionRecorder{Handler: slog.NewTextHandler(os.Stderr, nil), fixture: f})
	slog.SetDefault(log)
	f.log = log
	if err := run(context.Background(), f, *addr, *productionAddr); err != nil {
		log.Error("android-voice-fixture", "err", err)
		os.Exit(1)
	}
}
