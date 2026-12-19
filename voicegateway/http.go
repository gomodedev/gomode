// HTTP handlers for the voice gateway API.

package voicegateway

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json/v2"
	"errors"
	"io"
	"iter"
	"log/slog"
	"net/http"
	"net/url"
	"reflect"
	"runtime/debug"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/maruel/apisdkgen/apidto"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/httpserver/ratelimit"
	"github.com/gomodedev/gomode/oauth/oauthverify"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// TODO(2026-12-22): delete HandleOffer, Close and [DiagnosticMediaBridge] with
// [voiceapi.ProtocolV2]; see its removal condition.

// MediaBridge is the WebRTC media transport of the v2 offer routes, whose
// sessions carry the session protocol on a data channel. Its choices also
// advertise the WebRTC transport that [SessionServer] serves.
type MediaBridge interface {
	HandleOffer(ctx context.Context, sdp string) (sdpAnswer, sessionID string, err error)
	Close(sessionID string)
}

// MediaBridgeProvider returns the current WebRTC media transport.
type MediaBridgeProvider func() MediaBridge

// TODO(2026-12-22): delete ServeTextSession and ServeTextChoice with
// [voiceapi.ProtocolV2]; see its removal condition.

// TextSessionServer serves the v2 text routes, bidirectional text voice
// sessions where the client performs speech recognition and synthesis. Its
// choices also advertise the text transport that [SessionServer] serves. The
// handler binds the route's wire version to the request context;
// [voiceapi.ProtocolVersionFromContext] returns it.
type TextSessionServer interface {
	// ServeTextSession runs one text session on the HTTP response. It owns the
	// response and writes its own error response, so the caller only logs a
	// returned error. A returned 5xx *api.Error was written, and so logged, by
	// api.WriteError; the caller does not log it again.
	ServeTextSession(ctx context.Context, w http.ResponseWriter, r *http.Request) error
}

// DiagnosticMediaBridge returns structured WebRTC connectivity diagnostics of
// a v2 data channel session.
type DiagnosticMediaBridge interface {
	DiagnoseVoiceRTC(ctx context.Context, sessionID string, client *voicev2.VoiceRTCClientDiagnostics) voicev2.VoiceRTCDiagnosticsResp
}

// VoiceChoiceProvider advertises the choices available through a transport.
type VoiceChoiceProvider interface {
	VoiceChoices() voicev3.VoiceChoicesResp
}

// TODO(2026-12-22): delete STUNServerProvider with [voiceapi.ProtocolV2]; see
// its removal condition.

// STUNServerProvider is a [MediaBridge] whose v2 choices advertise the stun:
// or stuns: URLs a v2 WebRTC client configures as its ICE servers.
type STUNServerProvider interface {
	STUNServers() []string
}

// TODO(2026-12-22): delete HandleChoiceOffer with [voiceapi.ProtocolV2]; see its
// removal condition.

// ChoiceMediaBridge advertises and selects named voice backends.
// The [MediaBridge] methods continue to operate on the default choice.
type ChoiceMediaBridge interface {
	VoiceChoiceProvider
	HandleChoiceOffer(ctx context.Context, sdp, choiceID string) (sdpAnswer, sessionID string, err error)
}

// ChoiceTextSessionServer selects a named backend for a v2 text session.
type ChoiceTextSessionServer interface {
	VoiceChoiceProvider
	ServeTextChoice(ctx context.Context, w http.ResponseWriter, r *http.Request, choiceID string) error
}

// SessionServer serves control WebSocket sessions, which carry the session
// protocol of every transport over one WebSocket; see [voicev3.MessageKind].
// The v3 /voice/session routes reply 503 when the handler has none.
type SessionServer interface {
	// ServeSession upgrades r, whose authorization the handler verified, to a
	// control WebSocket with the [voiceapi.ProtocolVersion.SessionSubprotocol]
	// of the context's version. Its first message either starts a session for start
	// or resumes one that start.Owner owns. It owns the response like
	// [TextSessionServer.ServeTextSession] and returns once the WebSocket
	// closes; a resumable session can outlive it.
	ServeSession(ctx context.Context, w http.ResponseWriter, r *http.Request, start SessionStart) error
}

// SessionStart is what the handler authorized for a control WebSocket.
type SessionStart struct {
	// ChoiceID is a choice that offers Transport.
	ChoiceID string
	// Transport is the session's transport.
	Transport voicev3.VoiceTransport
	// Owner identifies the service user a standalone gateway authenticated;
	// only the same owner resumes the session. It is empty on embedded
	// gateways, whose hosts authenticate requests themselves.
	Owner string
}

// NewHandler validates standalone issuer policy and returns authenticated voice
// gateway routes. sessions serves the control WebSocket of every transport;
// bridge serves the v2 offer routes and advertises the WebRTC choices;
// textSessions serves the v2 text routes and advertises the text choices. Any
// may be nil, and its routes then reply 503. log receives request failures.
func NewHandler(
	log *slog.Logger,
	issuers []TrustedIssuerConfig,
	bridge MediaBridge,
	sessions SessionServer,
	textSessions TextSessionServer,
) (http.Handler, error) {
	for i := range issuers {
		if err := validateTrustedIssuer(i, &issuers[i]); err != nil {
			return nil, err
		}
	}
	return newHandler(log, issuers, func() MediaBridge { return bridge }, sessions, textSessions, true, true, nil), nil
}

// NewEmbeddedHandler returns voice gateway routes for a caller that already
// enforces request authentication before dispatch. sessions and textSessions
// are as in [NewHandler]. log receives request failures.
//
// Hosts may exempt only the browser ticket redemption GETs, the
// [Route.TicketAuth] routes of [EmbeddedRoutes], from their authentication
// middleware: those handlers authenticate their single-use ticket.
// Ticket issuance and native WebSocket handshakes, such as GET
// /api/voicegateway/v3/voice/session, require host authentication.
func NewEmbeddedHandler(log *slog.Logger, bridge MediaBridgeProvider, sessions SessionServer, textSessions TextSessionServer) http.Handler {
	return newHandler(log, nil, bridge, sessions, textSessions, false, false, nil)
}

// newHandler builds the route table. verifier is nil in production and set by
// tests that control the OAuth discovery clock and JWKS cache lifetimes.
func newHandler(log *slog.Logger, issuers []TrustedIssuerConfig, bridge MediaBridgeProvider, sessions SessionServer, textSessions TextSessionServer, requireServiceAuth, includeHealth bool, verifier *oauthverify.Verifier) http.Handler {
	h := &handler{
		log:                log,
		issuers:            issuers,
		bridge:             bridge,
		sessionServer:      sessions,
		textSessions:       textSessions,
		requireServiceAuth: requireServiceAuth,
		verifier:           verifier,
		textTickets:        make(map[string]textTicket),
	}
	if h.verifier == nil {
		for _, issuer := range issuers {
			if issuer.OAuth {
				h.verifier = oauthverify.New(nil)
				break
			}
		}
	}
	mux := http.NewServeMux()
	for _, version := range voiceapi.ProtocolVersions() {
		for i := range gatewayRoutes {
			rt := &gatewayRoutes[i]
			if (rt.standalone && !includeHealth) || !rt.serves(version) {
				continue
			}
			// Each route binds its version to the sessions it opens.
			mux.HandleFunc(rt.pattern(version), func(w http.ResponseWriter, r *http.Request) {
				rt.handle(h, w, r.WithContext(voiceapi.WithProtocolVersion(r.Context(), version)))
			})
		}
	}

	// The routes own their error bodies' request IDs, so they normalize the ID
	// even when the host serves them without httpserver.NewHandler.
	if requireServiceAuth {
		return apidto.RequestIDHandler(allowTrustedIssuerOrigins(issuers, mux))
	}
	return apidto.RequestIDHandler(mux)
}

// Route is one route that [NewEmbeddedHandler] serves.
//
// Immutable.
type Route struct {
	// Pattern is the [http.ServeMux] pattern, such as
	// "POST /api/voicegateway/v3/voice/rtc/offer".
	Pattern string
	// Version is the wire contract the route serves.
	Version voiceapi.ProtocolVersion
	// TicketAuth reports that the route authenticates its own single-use
	// ticket. A host may exempt only these routes from its authentication.
	TicketAuth bool
}

// EmbeddedRoutes yields every route [NewEmbeddedHandler] serves, for each
// published version. A host that registers the routes one by one, such as to
// apply its own authentication or rate limits, follows added routes and
// retired versions without an edit.
func EmbeddedRoutes() iter.Seq[Route] {
	return func(yield func(Route) bool) {
		for _, version := range voiceapi.ProtocolVersions() {
			for i := range gatewayRoutes {
				rt := &gatewayRoutes[i]
				if rt.standalone || !rt.serves(version) {
					continue
				}
				if !yield(Route{Pattern: rt.pattern(version), Version: version, TicketAuth: rt.ticketAuth}) {
					return
				}
			}
		}
	}
}

// gatewayRoute is one route below a version's prefix.
type gatewayRoute struct {
	method string
	path   string
	// standalone routes are served only by [NewHandler].
	standalone bool
	ticketAuth bool
	// only, when set, is the one version that serves the route.
	only   *voiceapi.ProtocolVersion
	handle func(*handler, http.ResponseWriter, *http.Request)
}

// serves reports whether version v serves the route.
func (rt *gatewayRoute) serves(v voiceapi.ProtocolVersion) bool {
	return rt.only == nil || *rt.only == v
}

// pattern returns the [http.ServeMux] pattern of the route for version v.
func (rt *gatewayRoute) pattern(v voiceapi.ProtocolVersion) string {
	return rt.method + " /api/voicegateway/" + v.String() + "/voice" + rt.path
}

// gatewayRoutes is the route table of every handler and of [EmbeddedRoutes].
//
// Immutable.
var gatewayRoutes = []gatewayRoute{
	{method: http.MethodGet, path: "/health", standalone: true, handle: (*handler).handleHealth},
	{method: http.MethodGet, path: "/info", handle: (*handler).handleInfo},
	{method: http.MethodGet, path: "/choices", handle: (*handler).handleChoices},
	// TODO(2026-12-22): delete the v2 routes with voiceapi.ProtocolV2; see its
	// removal condition.
	{method: http.MethodPost, path: "/rtc/offer", only: &protocolV2, handle: (*handler).handleOffer},
	{method: http.MethodPost, path: "/rtc/{sessionID}/diagnostics", only: &protocolV2, handle: (*handler).handleDiagnostics},
	{method: http.MethodPost, path: "/rtc/{sessionID}", only: &protocolV2, handle: (*handler).handleClose},
	{method: http.MethodGet, path: "/text", only: &protocolV2, handle: (*handler).handleTextSession},
	{method: http.MethodGet, path: "/text/browser", ticketAuth: true, only: &protocolV2, handle: (*handler).handleBrowserTextSession},
	{method: http.MethodPost, path: "/text/ticket", only: &protocolV2, handle: (*handler).handleTextTicket},
	{method: http.MethodGet, path: "/session", only: &protocolV3, handle: (*handler).handleNativeSession},
	{method: http.MethodGet, path: "/session/browser", ticketAuth: true, only: &protocolV3, handle: (*handler).handleBrowserSession},
	{method: http.MethodPost, path: "/session/ticket", only: &protocolV3, handle: (*handler).handleSessionTicket},
}

// Addressable versions for [gatewayRoute.only].
var (
	protocolV2 = voiceapi.ProtocolV2
	protocolV3 = voiceapi.ProtocolV3
)

// allowTrustedIssuerOrigins permits browser clients hosted by a trusted service
// to call the standalone gateway with a host-issued token in the offer body.
func allowTrustedIssuerOrigins(issuers []TrustedIssuerConfig, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		origin := r.Header.Get("Origin")
		for _, issuer := range issuers {
			if origin != strings.TrimRight(issuer.Issuer, "/") {
				continue
			}
			w.Header().Set("Access-Control-Allow-Origin", origin)
			w.Header().Set("Vary", "Origin")
			if r.Method == http.MethodOptions {
				w.Header().Set("Access-Control-Allow-Methods", "GET, POST")
				w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type, Idempotency-Key, X-Request-ID")
				w.WriteHeader(http.StatusNoContent)
				return
			}
			// Generated clients read both from responses and errors.
			w.Header().Set("Access-Control-Expose-Headers", "Retry-After, X-Request-ID")
			break
		}
		next.ServeHTTP(w, r)
	})
}

type handler struct {
	log                *slog.Logger
	issuers            []TrustedIssuerConfig
	bridge             MediaBridgeProvider
	sessionServer      SessionServer
	textSessions       TextSessionServer
	requireServiceAuth bool
	verifier           *oauthverify.Verifier
	sessions           sync.Map // session ID to serviceSessionIdentity

	// Tickets are instance-local; issuance and redemption must reach this handler.
	textTicketMu sync.Mutex
	textTickets  map[string]textTicket
}

func (h *handler) handleHealth(w http.ResponseWriter, _ *http.Request) {
	voiceapi.WriteJSON(h.log, w, http.StatusOK, HealthResp{Status: "ok"})
}

// voiceChoices advertises only transports supplied to this handler. A text
// server without choice routing serves the default choice alone.
func (h *handler) voiceChoices() voicev3.VoiceChoicesResp {
	bridge := h.mediaBridge()
	media := voicev3.VoiceChoicesResp{Choices: []voicev3.VoiceChoice{}}
	if provider, ok := bridge.(ChoiceMediaBridge); ok {
		media = provider.VoiceChoices()
	} else if bridge != nil {
		media.Choices = []voicev3.VoiceChoice{{ID: "default", Label: "Default", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}, Media: voicev3.PeerRemoteGateway}}
		media.Defaults = []voicev3.VoiceChoiceDefault{{Transport: voicev3.VoiceTransportWebRTC, ID: "default"}}
	}
	text := voicev3.VoiceChoicesResp{Choices: []voicev3.VoiceChoice{}}
	if provider, ok := h.textSessions.(ChoiceTextSessionServer); ok {
		text = provider.VoiceChoices()
	} else if h.textSessions != nil {
		id := media.DefaultChoiceID(voicev3.VoiceTransportWebRTC)
		if id == "" {
			id = "default"
		}
		text.Choices = []voicev3.VoiceChoice{{ID: id, Label: "Default", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText}}}
		text.Defaults = []voicev3.VoiceChoiceDefault{{Transport: voicev3.VoiceTransportText, ID: id}}
	}
	choices := voicev3.VoiceChoicesResp{Choices: []voicev3.VoiceChoice{}, RecognitionModels: slices.Clone(media.RecognitionModels), SynthesisModels: slices.Clone(media.SynthesisModels)}
	for i := range media.Choices {
		// The projection edits its own copy of the shared catalog entry.
		ch := media.Choices[i]
		if slices.Contains(ch.Transports, voicev3.VoiceTransportWebRTC) {
			ch.Transports = []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}
			ch.Voices = slices.Clone(ch.Voices)
			ch.SpeechModes = speechModesForTransport(ch.SpeechModes, voicev3.VoiceTransportWebRTC)
		} else {
			// Retain the catalog position for text-only choices until the text
			// server supplies its capabilities below.
			ch.Transports = nil
			ch.Voices = nil
			ch.SpeechModes = nil
			ch.Media = ""
		}
		choices.Choices = append(choices.Choices, ch)
	}
	for j := range text.Choices {
		ch := &text.Choices[j]
		if !slices.Contains(ch.Transports, voicev3.VoiceTransportText) {
			continue
		}
		modes := speechModesForTransport(ch.SpeechModes, voicev3.VoiceTransportText)
		i := slices.IndexFunc(choices.Choices, func(c voicev3.VoiceChoice) bool { return c.ID == ch.ID })
		if i < 0 {
			choices.Choices = append(choices.Choices, voicev3.VoiceChoice{ID: ch.ID, Label: ch.Label, Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText}, SpeechModes: modes, Composable: ch.Composable})
		} else {
			choices.Choices[i].Transports = append([]voicev3.VoiceTransport{voicev3.VoiceTransportText}, choices.Choices[i].Transports...)
			for _, mode := range modes {
				if !slices.Contains(choices.Choices[i].SpeechModes, mode) {
					choices.Choices[i].SpeechModes = append(choices.Choices[i].SpeechModes, mode)
				}
			}
		}
	}
	choices.Choices = slices.DeleteFunc(choices.Choices, func(ch voicev3.VoiceChoice) bool { return len(ch.Transports) == 0 })
	choices.Defaults = voicev3.DefaultChoices(choices.Choices, slices.Concat(media.Defaults, text.Defaults))
	return choices
}

// speechModesForTransport projects a shared catalog onto one exposed transport.
// Text sessions require client speech; WebRTC sessions require at least one
// gateway speech stage. Clone before filtering so discovery never mutates a
// provider's shared catalog.
func speechModesForTransport(modes []voicev3.SpeechConfig, transport voicev3.VoiceTransport) []voicev3.SpeechConfig {
	return slices.DeleteFunc(slices.Clone(modes), func(mode voicev3.SpeechConfig) bool {
		clientSpeech := mode.Input == voicev3.SpeechLocationClient && mode.Output == voicev3.SpeechLocationClient
		return (transport == voicev3.VoiceTransportText) != clientSpeech
	})
}

func (h *handler) handleChoices(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if !h.negotiateJSON(w, r, nil) {
		return
	}
	if voiceapi.ProtocolVersionFromContext(r.Context()) == voiceapi.ProtocolV2 {
		h.handleChoicesV2(w, r)
		return
	}
	voiceapi.WriteJSON(h.log, w, http.StatusOK, h.voiceChoices())
}

// TODO(2026-12-22): delete handleChoicesV2 with [voiceapi.ProtocolV2]; see its
// removal condition.

// handleChoicesV2 serves the v3 catalog as v2, whose clients also configure
// the media bridge's STUN servers as their ICE servers. v2 has no provider
// media, so its catalog omits those choices.
func (h *handler) handleChoicesV2(w http.ResponseWriter, r *http.Request) {
	v3 := h.voiceChoices()
	v3.Choices = slices.DeleteFunc(v3.Choices, func(ch voicev3.VoiceChoice) bool { return ch.Media == voicev3.PeerRemoteProvider })
	v3.Defaults = voicev3.DefaultChoices(v3.Choices, v3.Defaults)
	data, err := json.Marshal(v3)
	var choices voicev2.VoiceChoicesResp
	if err == nil {
		err = json.Unmarshal(data, &choices)
	}
	if err != nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusInternalServerError, Code: voiceapi.CodeInternalError, Message: "voice choices unavailable", Cause: err})
		return
	}
	if provider, ok := h.mediaBridge().(STUNServerProvider); ok {
		choices.STUNServers = provider.STUNServers()
	}
	voiceapi.WriteJSON(h.log, w, http.StatusOK, choices)
}

func (h *handler) handleInfo(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if !h.negotiateJSON(w, r, nil) {
		return
	}
	voiceapi.WriteJSON(h.log, w, http.StatusOK, voicev3.VoiceGatewayInfoResp{Version: buildVersion()})
}

func (h *handler) negotiateJSON(w http.ResponseWriter, r *http.Request, requestTypes []string) bool {
	_, _, status := apidto.Negotiate(w.Header(), r, requestTypes, []string{apidto.MediaTypeJSON})
	var message string
	switch status {
	case http.StatusUnsupportedMediaType:
		message = "request body must use application/json"
	case http.StatusNotAcceptable:
		message = "no acceptable response media type; this route serves application/json"
	default:
		return true
	}
	voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: status, Code: voiceapi.CodeBadRequest, Message: message})
	return false
}

// buildVersion is the version of the Go Mode module in this binary: the main
// module for the standalone gateway, a dependency for an embedding host.
var buildVersion = sync.OnceValue(func() string {
	info, ok := debug.ReadBuildInfo()
	if !ok {
		return ""
	}
	return moduleVersion(info)
})

func moduleVersion(info *debug.BuildInfo) string {
	const path = "github.com/gomodedev/gomode"
	if info.Main.Path == path {
		return info.Main.Version
	}
	for _, dep := range info.Deps {
		if dep.Path == path {
			if dep.Replace != nil {
				return dep.Replace.Version
			}
			return dep.Version
		}
	}
	return ""
}

func (h *handler) selectChoice(w http.ResponseWriter, r *http.Request, id string, transport voicev3.VoiceTransport) (string, bool) {
	choices := h.voiceChoices()
	if len(choices.Choices) == 0 {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice sessions unavailable"})
		return "", false
	}
	if id == "" {
		id = choices.DefaultChoiceID(transport)
		if id == "" {
			voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "no voice choice supports the requested transport"})
			return "", false
		}
	}
	for i := range choices.Choices {
		if choices.Choices[i].ID != id {
			continue
		}
		if slices.Contains(choices.Choices[i].Transports, transport) {
			return id, true
		}
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "voice choice does not support the requested transport"})
		return "", false
	}
	voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "unknown voice choice"})
	return "", false
}

func (h *handler) handleOffer(w http.ResponseWriter, r *http.Request) {
	var req voicev2.VoiceRTCOfferReq
	if err := json.UnmarshalRead(r.Body, &req); err != nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "invalid request body"})
		return
	}
	if req.SDP == "" {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "sdp is required"})
		return
	}
	identity, ok := h.authorizeService(w, r, (*voicev3.ServiceAuthorization)(req.Service))
	if !ok {
		return
	}
	bridge := h.mediaBridge()
	if bridge == nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice bridge unavailable"})
		return
	}
	choiceID, ok := h.selectChoice(w, r, req.ChoiceID, voicev3.VoiceTransportWebRTC)
	if !ok {
		return
	}
	var sdpAnswer, sessionID string
	var err error
	if choices, ok := bridge.(ChoiceMediaBridge); ok {
		sdpAnswer, sessionID, err = choices.HandleChoiceOffer(r.Context(), req.SDP, choiceID)
	} else {
		sdpAnswer, sessionID, err = bridge.HandleOffer(r.Context(), req.SDP)
	}
	if err != nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusInternalServerError, Code: voiceapi.CodeVoiceOfferFailed, Message: "offer failed", Cause: err})
		return
	}
	if h.requireServiceAuth {
		h.sessions.Store(sessionID, identity)
		// WebRTC transport closure does not invoke this HTTP handler. Bound
		// identities expire even when a client never calls the close route.
		time.AfterFunc(6*time.Hour, func() { h.sessions.Delete(sessionID) })
	}
	voiceapi.WriteJSON(h.log, w, http.StatusOK, OfferResp{SDP: sdpAnswer, SessionID: sessionID})
}

func (h *handler) handleDiagnostics(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("sessionID")
	if sessionID == "" {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "sessionID is required"})
		return
	}
	if !h.authorizeSession(w, r, sessionID) {
		return
	}
	var req voicev2.VoiceRTCDiagnosticsReq
	if err := json.UnmarshalRead(r.Body, &req); err != nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "invalid request body"})
		return
	}
	bridge := h.mediaBridge()
	diagnosticBridge, ok := bridge.(DiagnosticMediaBridge)
	if bridge == nil || !ok {
		voiceapi.WriteJSON(h.log, w, http.StatusOK, unavailableVoiceRTCDiagnostics(sessionID, &req.Client))
		return
	}
	voiceapi.WriteJSON(h.log, w, http.StatusOK, diagnosticBridge.DiagnoseVoiceRTC(r.Context(), sessionID, &req.Client))
}

func (h *handler) handleClose(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("sessionID")
	if sessionID == "" {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "sessionID is required"})
		return
	}
	if !h.authorizeSession(w, r, sessionID) {
		return
	}
	bridge := h.mediaBridge()
	if bridge == nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice bridge unavailable"})
		return
	}
	bridge.Close(sessionID)
	h.sessions.Delete(sessionID)
	voiceapi.WriteJSON(h.log, w, http.StatusOK, CloseSessionResp{Status: "closed"})
}

// handleTextTicket issues v2 browser text session tickets.
func (h *handler) handleTextTicket(w http.ResponseWriter, r *http.Request) {
	h.issueTicket(w, r, voicev3.VoiceTransportText)
}

// handleSessionTicket issues browser control WebSocket tickets for the
// requested transport.
func (h *handler) handleSessionTicket(w http.ResponseWriter, r *http.Request) {
	h.issueTicket(w, r, "")
}

// issueTicket keeps browser WebSocket credentials out of URLs. The JSON request
// uses the same standalone service authorization as a WebRTC offer. A
// transport, when set, replaces the request's, which a v2 request omits.
func (h *handler) issueTicket(w http.ResponseWriter, r *http.Request, transport voicev3.VoiceTransport) {
	w.Header().Set("Cache-Control", "no-store")
	jsonTypes := []string{apidto.MediaTypeJSON}
	// The standalone gateway authenticates credentials carried in this bounded
	// JSON body. Retain it for negotiation after the service and origin checks.
	// Embedded hosts authenticate before dispatch, so they can negotiate first.
	if !h.requireServiceAuth && !h.negotiateJSON(w, r, jsonTypes) {
		return
	}
	var payload bytes.Buffer
	var body io.Reader = http.MaxBytesReader(w, r.Body, 64<<10)
	if h.requireServiceAuth {
		body = io.TeeReader(body, &payload)
	}
	var req voicev3.VoiceSessionTicketReq
	if err := json.UnmarshalRead(body, &req); err != nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "invalid request body"})
		return
	}
	if transport != "" {
		req.Transport = transport
	}
	identity, ok := h.authorizeService(w, r, req.Service)
	if !ok {
		return
	}
	origin := r.Header.Get("Origin")
	if h.requireServiceAuth {
		u, err := url.Parse(req.Service.BaseURL)
		if err != nil || (origin != "" && origin != u.Scheme+"://"+u.Host) {
			voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusForbidden, Code: voiceapi.CodeForbidden, Message: "voice origin does not match service"})
			return
		}
		r.Body = io.NopCloser(&payload)
		if !h.negotiateJSON(w, r, jsonTypes) {
			return
		}
	}
	if !h.servesTransport(w, r, transport == "") {
		return
	}
	choiceID, ok := h.selectChoice(w, r, req.ChoiceID, req.Transport)
	if !ok {
		return
	}
	now := time.Now()
	h.textTicketMu.Lock()
	// The earliest remaining expiry frees the next slot when the table is full.
	var wait time.Duration
	for ticket, entry := range h.textTickets {
		if d := entry.expires.Sub(now); d <= 0 {
			delete(h.textTickets, ticket)
		} else if wait == 0 || d < wait {
			wait = d
		}
	}
	if len(h.textTickets) >= 1024 {
		h.textTicketMu.Unlock()
		ratelimit.SetRetryAfter(w.Header(), wait)
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusTooManyRequests, Code: voiceapi.CodeRateLimited, Message: "too many pending voice tickets"})
		return
	}
	ticket := rand.Text()
	h.textTickets[ticket] = textTicket{origin: origin, start: SessionStart{ChoiceID: choiceID, Transport: req.Transport, Owner: identity.owner()}, expires: now.Add(30 * time.Second)}
	h.textTicketMu.Unlock()
	voiceapi.WriteJSON(h.log, w, http.StatusOK, voicev3.VoiceSessionTicketResp{Ticket: ticket})
}

// servesTransport reports whether the handler serves sessions on the control
// WebSocket when control is set and otherwise on the v2 text routes, and
// writes the error response when it does not. selectChoice validates the
// transport.
func (h *handler) servesTransport(w http.ResponseWriter, r *http.Request, control bool) bool {
	if control && h.sessionServer == nil || !control && h.textSessions == nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice sessions unavailable"})
		return false
	}
	return true
}

// handleBrowserTextSession serves a v2 browser text session for a ticket.
func (h *handler) handleBrowserTextSession(w http.ResponseWriter, r *http.Request) {
	entry, r, ok := h.redeemTicket(w, r, voiceapi.ProtocolVersionFromContext(r.Context()).TextSubprotocol(), voicev3.VoiceTransportText)
	if ok {
		h.serveTextSession(w, r, entry.start.ChoiceID)
	}
}

// handleNativeSession serves a native client's control WebSocket. The upgrade
// carries what a browser binds to its ticket: the transport and choice in the
// query, and on a standalone gateway the service authorization in headers.
// Every connection is authorized, including one that resumes a session.
func (h *handler) handleNativeSession(w http.ResponseWriter, r *http.Request) {
	subprotocol := voiceapi.ProtocolVersionFromContext(r.Context()).SessionSubprotocol()
	if !offersSubprotocol(r, subprotocol) {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "the " + subprotocol + " subprotocol is required"})
		return
	}
	var identity serviceSessionIdentity
	if h.requireServiceAuth {
		auth, err := serviceAuthorizationFromHeaders(r)
		if err != nil {
			voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: err.Error()})
			return
		}
		var ok bool
		if identity, ok = h.authorizeService(w, r, &auth); !ok {
			return
		}
	}
	transport := voicev3.VoiceTransport(r.URL.Query().Get("transport"))
	if transport == "" {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "transport is required"})
		return
	}
	if !h.servesTransport(w, r, true) {
		return
	}
	choiceID, ok := h.selectChoice(w, r, r.URL.Query().Get("choiceID"), transport)
	if ok {
		h.serveSession(w, r, SessionStart{ChoiceID: choiceID, Transport: transport, Owner: identity.owner()})
	}
}

// offersSubprotocol reports whether the WebSocket handshake r offers
// subprotocol.
func offersSubprotocol(r *http.Request, subprotocol string) bool {
	for _, header := range r.Header.Values("Sec-WebSocket-Protocol") {
		for p := range strings.SplitSeq(header, ",") {
			if strings.TrimSpace(p) == subprotocol {
				return true
			}
		}
	}
	return false
}

// handleBrowserSession serves a browser control WebSocket for a ticket.
func (h *handler) handleBrowserSession(w http.ResponseWriter, r *http.Request) {
	entry, r, ok := h.redeemTicket(w, r, voiceapi.ProtocolVersionFromContext(r.Context()).SessionSubprotocol(), "")
	if ok {
		h.serveSession(w, r, entry.start)
	}
}

// redeemTicket always requires a ticket, including on embedded gateways. Hosts
// can expose the redemption routes without exempting the native WebSocket
// routes from their existing authentication middleware. It returns the request
// to upgrade with the route's subprotocol. A transport, when set, is the only
// one the route accepts; the v2 text route sets it.
func (h *handler) redeemTicket(w http.ResponseWriter, r *http.Request, subprotocol string, transport voicev3.VoiceTransport) (textTicket, *http.Request, bool) {
	var ticket string
	textProtocol := false
	for _, header := range r.Header.Values("Sec-WebSocket-Protocol") {
		for protocol := range strings.SplitSeq(header, ",") {
			protocol = strings.TrimSpace(protocol)
			if protocol == subprotocol {
				textProtocol = true
			}
			if value, ok := strings.CutPrefix(protocol, "gomode.ticket."); ok {
				if ticket != "" || value == "" {
					voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: "invalid voice ticket"})
					return textTicket{}, r, false
				}
				ticket = value
			}
		}
	}
	h.textTicketMu.Lock()
	entry, ok := h.textTickets[ticket]
	delete(h.textTickets, ticket)
	h.textTicketMu.Unlock()
	if ticket == "" || !textProtocol || !ok || !time.Now().Before(entry.expires) || entry.origin != r.Header.Get("Origin") || transport != "" && entry.start.Transport != transport {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: "invalid or expired voice ticket"})
		return textTicket{}, r, false
	}
	// The issuing authenticated request binds the exact browser origin. The
	// upgrade has matched it, so the transport's same-origin default check
	// must not reject an authorized standalone cross-origin gateway.
	r = r.Clone(r.Context())
	r.Header.Del("Origin")
	r.Header.Set("Sec-WebSocket-Protocol", subprotocol)
	return entry, r, true
}

// handleTextSession serves a v2 native text session.
func (h *handler) handleTextSession(w http.ResponseWriter, r *http.Request) {
	if !voiceapi.ProtocolVersionFromContext(r.Context()).AcceptsTextSubprotocol(r.Header.Values("Sec-WebSocket-Protocol")) {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "text subprotocol does not match route version"})
		return
	}
	if h.requireServiceAuth {
		auth, err := serviceAuthorizationFromHeaders(r)
		if err != nil {
			voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: err.Error()})
			return
		}
		if _, ok := h.authorizeService(w, r, &auth); !ok {
			return
		}
	}
	choiceID, ok := h.selectChoice(w, r, r.URL.Query().Get("choiceID"), voicev3.VoiceTransportText)
	if !ok {
		return
	}
	h.serveTextSession(w, r, choiceID)
}

// serveSession runs a control WebSocket that the server owns, like
// serveTextSession. The caller checked h.sessionServer.
func (h *handler) serveSession(w http.ResponseWriter, r *http.Request, start SessionStart) {
	err := h.sessionServer.ServeSession(r.Context(), w, r, start)
	if e, ok := errors.AsType[*voiceapi.Error](err); ok && e.Status >= http.StatusInternalServerError {
		return
	}
	if err != nil {
		h.log.ErrorContext(r.Context(), "voice session failed", "rid", r.Header.Get("X-Request-ID"), "err", err)
	}
}

func (h *handler) serveTextSession(w http.ResponseWriter, r *http.Request, choiceID string) {
	if h.textSessions == nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "text voice sessions unavailable"})
		return
	}
	// ServeTextSession owns the response and writes its own errors; a returned
	// error is only for diagnosis.
	var err error
	if choices, ok := h.textSessions.(ChoiceTextSessionServer); ok {
		err = choices.ServeTextChoice(r.Context(), w, r, choiceID)
	} else {
		err = h.textSessions.ServeTextSession(r.Context(), w, r)
	}
	if e, ok := errors.AsType[*voiceapi.Error](err); ok && e.Status >= http.StatusInternalServerError {
		return
	}
	if err != nil {
		h.log.ErrorContext(r.Context(), "text voice session failed", "rid", r.Header.Get("X-Request-ID"), "err", err)
	}
}

// bearerToken returns the bearer token from the Authorization header.
func bearerToken(r *http.Request) (string, bool) {
	header := r.Header.Get("Authorization")
	token := strings.TrimPrefix(header, "Bearer ")
	if token == "" || token == header {
		return "", false
	}
	return token, true
}

// serviceAuthorizationFromHeaders reads the service authorization a native
// client presents on the WebSocket handshake.
func serviceAuthorizationFromHeaders(r *http.Request) (voicev3.ServiceAuthorization, error) {
	token, ok := bearerToken(r)
	if !ok {
		return voicev3.ServiceAuthorization{}, errors.New("bearer token required")
	}
	return voicev3.ServiceAuthorization{
		Kind:       r.Header.Get("X-Service-Kind"),
		InstanceID: r.Header.Get("X-Service-Instance"),
		BaseURL:    r.Header.Get("X-Service-Origin"),
		Token:      token,
	}, nil
}

func (h *handler) authorizeService(w http.ResponseWriter, r *http.Request, service *voicev3.ServiceAuthorization) (serviceSessionIdentity, bool) {
	if !h.requireServiceAuth {
		return serviceSessionIdentity{}, true
	}
	if service == nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "service.kind is required"})
		return serviceSessionIdentity{}, false
	}
	if err := validateServiceAuthorization(*service); err != nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: err.Error()})
		return serviceSessionIdentity{}, false
	}
	identity, err := h.verifyServiceToken(r.Context(), *service)
	if err != nil {
		// The cause can hold issuer fetch failures and key configuration errors.
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: "service token not accepted", Cause: err})
		return serviceSessionIdentity{}, false
	}
	return identity, true
}

func (h *handler) authorizeSession(w http.ResponseWriter, r *http.Request, sessionID string) bool {
	if !h.requireServiceAuth {
		return true
	}
	bound, ok := h.sessions.Load(sessionID)
	if !ok {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusNotFound, Code: voiceapi.CodeNotFound, Message: "voice session not found"})
		return false
	}
	token, ok := bearerToken(r)
	if !ok {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: "bearer token required"})
		return false
	}
	identity, ok := bound.(serviceSessionIdentity)
	if !ok {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: "bearer token required"})
		return false
	}
	verified, err := h.verifyServiceToken(r.Context(), voicev3.ServiceAuthorization{
		Kind:       identity.kind,
		InstanceID: identity.instanceID,
		BaseURL:    identity.origin,
		Token:      token,
	})
	if err == nil && verified != identity {
		err = errors.New("token identity does not match session")
	}
	if err != nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: "token does not authorize voice session", Cause: err})
		return false
	}
	return true
}

func unavailableVoiceRTCDiagnostics(sessionID string, client *voicev2.VoiceRTCClientDiagnostics) voicev2.VoiceRTCDiagnosticsResp {
	return voicev2.VoiceRTCDiagnosticsResp{
		SessionID: sessionID,
		Issue:     voicev2.VoiceRTCConnectivityIssueVoiceBridgeUnavailable,
		Side:      voicev2.VoiceRTCConnectivitySideServer,
		Message:   "voice bridge is unavailable on this server",
		Server: voicev2.VoiceRTCServerDiagnostics{
			SessionFound: false,
		},
		Client: *client,
	}
}

func (h *handler) mediaBridge() MediaBridge {
	if h.bridge == nil {
		return nil
	}
	bridge := h.bridge()
	if isNilMediaBridge(bridge) {
		return nil
	}
	return bridge
}

// HealthResp is returned by GET /api/voicegateway/v3/voice/health.
type HealthResp struct {
	Status string `json:"status"`
}

// OfferResp returns the WebRTC SDP answer and gateway session ID.
type OfferResp struct {
	SDP       string `json:"sdp"`
	SessionID string `json:"sessionID"`
}

// CloseSessionResp is returned after closing a voice gateway session.
type CloseSessionResp struct {
	Status string `json:"status"`
}

func isNilMediaBridge(bridge MediaBridge) bool {
	if bridge == nil {
		return true
	}
	v := reflect.ValueOf(bridge)
	switch v.Kind() {
	case reflect.Chan, reflect.Func, reflect.Interface, reflect.Map, reflect.Pointer, reflect.Slice:
		return v.IsNil()
	default:
		return false
	}
}

// verifyServiceToken validates a service authorization and returns the identity
// it authorizes. It selects the token form from the matching trusted issuer:
// OAuth access token verification through discovery and JWKS, or the
// transitional scoped Ed25519 token.
func (h *handler) verifyServiceToken(ctx context.Context, s voicev3.ServiceAuthorization) (serviceSessionIdentity, error) {
	for _, issuer := range h.issuers {
		if issuer.Service != s.Kind || strings.TrimRight(issuer.Issuer, "/") != strings.TrimRight(s.BaseURL, "/") {
			continue
		}
		if issuer.OAuth {
			return h.verifyOAuthToken(ctx, &issuer, s)
		}
		publicKey, err := gomode.ParseServiceSigningPublicKey(issuer.PublicKey)
		if err != nil {
			return serviceSessionIdentity{}, err
		}
		claims, err := gomode.VerifyServiceScopedToken(s.Token, publicKey, gomode.ScopedTokenAudience)
		if err != nil {
			return serviceSessionIdentity{}, err
		}
		if claims.ServiceKind != s.Kind {
			return serviceSessionIdentity{}, errors.New("scoped token service kind does not match request")
		}
		if claims.ServiceInstanceID != s.InstanceID {
			return serviceSessionIdentity{}, errors.New("scoped token service instance does not match request")
		}
		origin := strings.TrimRight(s.BaseURL, "/")
		if strings.TrimRight(claims.BackendOrigin, "/") != origin {
			return serviceSessionIdentity{}, errors.New("scoped token backend origin does not match request")
		}
		if !hasVoiceSessionCapability(claims) {
			return serviceSessionIdentity{}, errors.New("scoped token lacks voice.session capability")
		}
		return serviceSessionIdentity{kind: claims.ServiceKind, instanceID: claims.ServiceInstanceID, origin: origin, subject: claims.Subject}, nil
	}
	return serviceSessionIdentity{}, errors.New("no trusted issuer configured for service")
}

// verifyOAuthToken verifies a standard OAuth access token for the matching
// issuer. The subject comes from the verified token; the service kind,
// instance, and origin come from the host's authorization envelope because
// standard access tokens do not carry host-instance claims.
func (h *handler) verifyOAuthToken(ctx context.Context, issuer *TrustedIssuerConfig, s voicev3.ServiceAuthorization) (serviceSessionIdentity, error) {
	if h.verifier == nil {
		return serviceSessionIdentity{}, errors.New("oauth token verifier is not configured")
	}
	origin := strings.TrimRight(issuer.Issuer, "/")
	claims, err := h.verifier.Verify(ctx, s.Token, origin, gomode.ScopedTokenAudience, issuer.OAuthScope())
	if err != nil {
		return serviceSessionIdentity{}, err
	}
	if claims.Subject == "" {
		return serviceSessionIdentity{}, errors.New("oauth token has no subject")
	}
	return serviceSessionIdentity{kind: s.Kind, instanceID: s.InstanceID, origin: origin, subject: claims.Subject}, nil
}

type textTicket struct {
	start   SessionStart
	origin  string
	expires time.Time
}

type serviceSessionIdentity struct {
	kind, instanceID, origin, subject string
}

// owner returns the [SessionStart.Owner] of the identity, empty for the zero
// identity of an embedded gateway.
func (i *serviceSessionIdentity) owner() string {
	if *i == (serviceSessionIdentity{}) {
		return ""
	}
	return strings.Join([]string{i.kind, i.instanceID, i.origin, i.subject}, "\n")
}

func hasVoiceSessionCapability(claims *gomode.ScopedTokenClaims) bool {
	return slices.Contains(claims.Capabilities, "voice.session")
}

func validateServiceAuthorization(s voicev3.ServiceAuthorization) error {
	if s.Kind == "" {
		return errors.New("service.kind is required")
	}
	if s.InstanceID == "" {
		return errors.New("service.instanceID is required")
	}
	if s.BaseURL == "" {
		return errors.New("service.baseURL is required")
	}
	u, err := url.Parse(s.BaseURL)
	if err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") {
		return errors.New("service.baseURL must be an http:// or https:// URL")
	}
	if u.Path != "" && u.Path != "/" {
		return errors.New("service.baseURL must not contain a path")
	}
	if s.Token == "" {
		return errors.New("service.token is required")
	}
	return nil
}
