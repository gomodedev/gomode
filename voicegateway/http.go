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
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// Server runs voice sessions on the control WebSocket, which carries the
// session protocol of every transport over one WebSocket (see
// [voicev3.MessageKind]), and lists their choices. [NewHandler] serves the v2
// routes through each v2 method set it also implements: [MediaBridge],
// [DiagnosticMediaBridge], [STUNServerProvider] and [TextSessionServer].
type Server interface {
	// ServeSession upgrades r, whose authorization the handler verified, to a
	// control WebSocket with the [voiceapi.ProtocolVersion.SessionSubprotocol]
	// of the context's version. Its first message either starts a session for
	// start or resumes one that start.Owner owns. It owns the response and
	// writes its own error response, so the caller only logs a returned error;
	// a returned 5xx *api.Error was written, and so logged, by api.WriteError.
	// It returns once the WebSocket closes; a resumable session can outlive it.
	ServeSession(ctx context.Context, w http.ResponseWriter, r *http.Request, start SessionStart) error
	// VoiceChoices lists the choices and the transports each offers. The
	// handler serves it as the v3 /voice/choices response and selects session
	// choices from it.
	VoiceChoices() voicev3.VoiceChoicesResp
}

// SessionStart is what the handler authorized for a control WebSocket.
type SessionStart struct {
	// ChoiceID is a choice that offers Transport.
	ChoiceID string
	// Transport is the session's transport.
	Transport voicev3.VoiceTransport
	// Owner identifies the service user a standalone gateway authenticated, or
	// the owner [EmbeddedAuth.Identify] returned on an embedded gateway; only
	// the same owner resumes the session.
	Owner string
}

// EmbeddedAuth binds an embedded gateway's sessions to the host identity that
// authenticated the HTTP request. [NewEmbeddedHandler] requires a non-nil
// implementation; single-user tools and tests pass [SingleUser].
type EmbeddedAuth interface {
	// Identify reads the authenticated host identity from ctx on a ticket
	// request or native WebSocket upgrade. owner becomes [SessionStart.Owner];
	// state is passed back to Restore when a browser ticket is redeemed.
	Identify(ctx context.Context) (owner string, state any)
	// Restore attaches state to the unauthenticated browser WebSocket upgrade
	// context before dispatching to [Server.ServeSession].
	Restore(ctx context.Context, state any) context.Context
}

// SingleUser is an [EmbeddedAuth] for single-user embedded gateways and tests
// that carry no per-user identity.
type SingleUser struct{}

// Identify returns an empty owner and nil state.
func (SingleUser) Identify(context.Context) (owner string, state any) { return "", nil }

// Restore returns ctx unchanged.
func (SingleUser) Restore(ctx context.Context, _ any) context.Context { return ctx }

// NewHandler validates standalone issuer policy and returns authenticated voice
// gateway routes of every [voiceapi.ProtocolVersions] entry served by server.
// log receives request failures.
func NewHandler(log *slog.Logger, issuers []TrustedIssuerConfig, server Server) (http.Handler, error) {
	for i := range issuers {
		if err := validateTrustedIssuer(i, &issuers[i]); err != nil {
			return nil, err
		}
	}
	return newHandler(log, issuers, server, nil, nil), nil
}

// NewEmbeddedHandler returns the [voiceapi.ProtocolV3] voice gateway routes
// served by server for a caller that already enforces request authentication
// before dispatch. log receives request failures, and auth binds browser
// tickets and native sessions to the host's authenticated identity.
//
// Hosts may exempt only the browser ticket redemption GETs, the
// [Route.TicketAuth] routes of [EmbeddedRoutes], from their authentication
// middleware: those handlers authenticate their single-use ticket and restore
// the host identity through auth. Ticket issuance and native WebSocket
// handshakes, such as GET /api/voicegateway/v3/voice/session, require host
// authentication.
func NewEmbeddedHandler(log *slog.Logger, server Server, auth EmbeddedAuth) http.Handler {
	if auth == nil {
		panic("voicegateway: NewEmbeddedHandler requires a non-nil EmbeddedAuth")
	}
	return newHandler(log, nil, server, auth, nil)
}

// newHandler builds the route table: a standalone gateway's when embeddedAuth
// is nil, an embedded one's otherwise. verifier is nil in production and set
// by tests that control the OAuth discovery clock and JWKS cache lifetimes.
func newHandler(log *slog.Logger, issuers []TrustedIssuerConfig, server Server, embeddedAuth EmbeddedAuth, verifier *oauthverify.Verifier) http.Handler {
	h := &handler{
		log:          log,
		issuers:      issuers,
		server:       server,
		embeddedAuth: embeddedAuth,
		verifier:     verifier,
		textTickets:  make(map[string]textTicket),
	}
	if h.standalone() {
		h.v2 = newV2Handler(h, server)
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
	for version, rt := range servedRoutes(h.standalone()) {
		// Each route binds its version to the sessions it opens.
		mux.HandleFunc(rt.pattern(version), func(w http.ResponseWriter, r *http.Request) {
			rt.handle(h, w, r.WithContext(voiceapi.WithProtocolVersion(r.Context(), version)))
		})
	}

	// The routes own their error bodies' request IDs, so they normalize the ID
	// even when the host serves them without httpserver.NewHandler.
	if h.standalone() {
		return apidto.RequestIDHandler(allowTrustedIssuerOrigins(issuers, mux))
	}
	return apidto.RequestIDHandler(mux)
}

// Route is one route that [NewEmbeddedHandler] serves.
//
// Immutable.
type Route struct {
	// Pattern is the [http.ServeMux] pattern, such as
	// "POST /api/voicegateway/v3/voice/session/ticket".
	Pattern string
	// TicketAuth reports that the route authenticates its own single-use
	// ticket. A host may exempt only these routes from its authentication.
	TicketAuth bool
}

// EmbeddedRoutes yields every route [NewEmbeddedHandler] serves. A host that
// registers the routes one by one, such as to apply its own authentication or
// rate limits, follows added and removed routes without an edit.
func EmbeddedRoutes() iter.Seq[Route] {
	return func(yield func(Route) bool) {
		for version, rt := range servedRoutes(false) {
			if !yield(Route{Pattern: rt.pattern(version), TicketAuth: rt.ticketAuth}) {
				return
			}
		}
	}
}

// servedRoutes yields the routes of a standalone or an embedded gateway, each
// with the version it serves. A standalone gateway serves every published
// version; an embedded one serves only [voiceapi.ProtocolV3] and no
// standalone route.
func servedRoutes(standalone bool) iter.Seq2[voiceapi.ProtocolVersion, *gatewayRoute] {
	// TODO(2026-12-22): delete this embedded and standalone version split with
	// voiceapi.ProtocolV2; see its removal condition.
	versions := []voiceapi.ProtocolVersion{voiceapi.ProtocolV3}
	if standalone {
		versions = voiceapi.ProtocolVersions()
	}
	return func(yield func(voiceapi.ProtocolVersion, *gatewayRoute) bool) {
		for _, version := range versions {
			for i := range gatewayRoutes {
				rt := &gatewayRoutes[i]
				if (rt.standalone && !standalone) || !rt.serves(version) {
					continue
				}
				if !yield(version, rt) {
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
	{method: http.MethodGet, path: "/choices", only: &protocolV3, handle: (*handler).handleChoices},
	// TODO(2026-12-22): delete the v2 routes with voiceapi.ProtocolV2; see its
	// removal condition.
	{method: http.MethodGet, path: "/choices", only: &protocolV2, handle: v2Route((*v2Handler).handleChoices)},
	{method: http.MethodPost, path: "/rtc/offer", only: &protocolV2, handle: v2Route((*v2Handler).handleOffer)},
	{method: http.MethodPost, path: "/rtc/{sessionID}/diagnostics", only: &protocolV2, handle: v2Route((*v2Handler).handleDiagnostics)},
	{method: http.MethodPost, path: "/rtc/{sessionID}", only: &protocolV2, handle: v2Route((*v2Handler).handleClose)},
	{method: http.MethodGet, path: "/text", only: &protocolV2, handle: v2Route((*v2Handler).handleTextSession)},
	{method: http.MethodGet, path: "/text/browser", ticketAuth: true, only: &protocolV2, handle: v2Route((*v2Handler).handleBrowserTextSession)},
	{method: http.MethodPost, path: "/text/ticket", only: &protocolV2, handle: v2Route((*v2Handler).handleTextTicket)},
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
	log     *slog.Logger
	issuers []TrustedIssuerConfig
	server  Server
	// embeddedAuth is nil on a standalone gateway; see [handler.standalone].
	embeddedAuth EmbeddedAuth
	verifier     *oauthverify.Verifier
	// v2 serves the v2 routes of a standalone gateway; it is nil on an
	// embedded one.
	//
	// TODO(2026-12-22): delete v2 with voiceapi.ProtocolV2; see its removal
	// condition.
	v2 *v2Handler

	// Tickets are instance-local; issuance and redemption must reach this handler.
	textTicketMu sync.Mutex
	textTickets  map[string]textTicket
}

// standalone reports whether h authenticates service authorizations itself,
// as [NewHandler] does, rather than relying on an embedding host that
// authenticates before dispatch.
func (h *handler) standalone() bool {
	return h.embeddedAuth == nil
}

func (h *handler) handleHealth(w http.ResponseWriter, _ *http.Request) {
	voiceapi.WriteJSON(h.log, w, http.StatusOK, HealthResp{Status: "ok"})
}

func (h *handler) handleChoices(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if !h.negotiateJSON(w, r, nil) {
		return
	}
	voiceapi.WriteJSON(h.log, w, http.StatusOK, h.server.VoiceChoices())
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
	choices := h.server.VoiceChoices()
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

// handleSessionTicket issues browser control WebSocket tickets for the
// requested transport.
func (h *handler) handleSessionTicket(w http.ResponseWriter, r *http.Request) {
	h.issueTicket(w, r, "")
}

// issueTicket keeps browser WebSocket credentials out of URLs. The JSON request
// uses the same standalone service authorization as a WebRTC offer. A
// transport, when set, replaces the request's, which a v2 request omits.
//
// TODO(2026-12-22): delete transport with voiceapi.ProtocolV2; see its removal
// condition.
func (h *handler) issueTicket(w http.ResponseWriter, r *http.Request, transport voicev3.VoiceTransport) {
	w.Header().Set("Cache-Control", "no-store")
	jsonTypes := []string{apidto.MediaTypeJSON}
	// The standalone gateway authenticates credentials carried in this bounded
	// JSON body. Retain it for negotiation after the service and origin checks.
	// Embedded hosts authenticate before dispatch, so they can negotiate first.
	if !h.standalone() && !h.negotiateJSON(w, r, jsonTypes) {
		return
	}
	var payload bytes.Buffer
	var body io.Reader = http.MaxBytesReader(w, r.Body, 64<<10)
	if h.standalone() {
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
	if h.standalone() {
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
	// A set transport is the v2 text ticket's, which the v2 text server redeems.
	// TODO(2026-12-22): delete this check with voiceapi.ProtocolV2; see its
	// removal condition.
	if transport != "" && h.v2.text == nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice sessions unavailable"})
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
	owner := identity.owner()
	var hostState any
	if !h.standalone() {
		owner, hostState = h.embeddedAuth.Identify(r.Context())
	}
	ticket := rand.Text()
	h.textTickets[ticket] = textTicket{
		origin:    origin,
		start:     SessionStart{ChoiceID: choiceID, Transport: req.Transport, Owner: owner},
		hostState: hostState,
		expires:   now.Add(30 * time.Second),
	}
	h.textTicketMu.Unlock()
	voiceapi.WriteJSON(h.log, w, http.StatusOK, voicev3.VoiceSessionTicketResp{Ticket: ticket})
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
	if h.standalone() {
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
	owner := identity.owner()
	if !h.standalone() {
		owner, _ = h.embeddedAuth.Identify(r.Context())
	}
	choiceID, ok := h.selectChoice(w, r, r.URL.Query().Get("choiceID"), transport)
	if ok {
		h.serveSession(w, r, SessionStart{ChoiceID: choiceID, Transport: transport, Owner: owner})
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
//
// TODO(2026-12-22): delete transport with voiceapi.ProtocolV2; see its removal
// condition.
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
	ctx := r.Context()
	if !h.standalone() {
		ctx = h.embeddedAuth.Restore(ctx, entry.hostState)
	}
	r = r.Clone(ctx)
	r.Header.Del("Origin")
	r.Header.Set("Sec-WebSocket-Protocol", subprotocol)
	return entry, r, true
}

// serveSession runs a control WebSocket that the server owns; see
// [Server.ServeSession].
func (h *handler) serveSession(w http.ResponseWriter, r *http.Request, start SessionStart) {
	err := h.server.ServeSession(r.Context(), w, r, start)
	if e, ok := errors.AsType[*voiceapi.Error](err); ok && e.Status >= http.StatusInternalServerError {
		return
	}
	if err != nil {
		h.log.ErrorContext(r.Context(), "voice session failed", "rid", r.Header.Get("X-Request-ID"), "err", err)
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
	if !h.standalone() {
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

// HealthResp is returned by GET /api/voicegateway/v3/voice/health.
type HealthResp struct {
	Status string `json:"status"`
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
	start     SessionStart
	origin    string
	hostState any
	expires   time.Time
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
