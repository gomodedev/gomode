// Serves the v2 offer, diagnostics, close, text and choices routes through the v2 method sets of a Server.

// TODO(2026-12-22): delete this file with voiceapi.ProtocolV2; see its removal condition.

package voicegateway

import (
	"context"
	"encoding/json/v2"
	"errors"
	"net/http"
	"slices"
	"sync"
	"time"

	"github.com/gomodedev/gomode/httpserver/ratelimit"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// MediaBridge is the WebRTC media transport of the v2 offer and close routes,
// whose sessions carry the session protocol on a data channel. Without it,
// those routes reply 503.
type MediaBridge interface {
	// HandleChoiceOffer opens a session of the choice choiceID from a WebRTC
	// SDP offer and returns the SDP answer.
	HandleChoiceOffer(ctx context.Context, sdp, choiceID string) (sdpAnswer, sessionID string, err error)
	// Close ends the session sessionID; an unknown ID is a no-op.
	Close(sessionID string)
}

// DiagnosticMediaBridge returns structured WebRTC connectivity diagnostics of
// a v2 data channel session. Without it, the diagnostics route reports the
// voice bridge as unavailable.
type DiagnosticMediaBridge interface {
	DiagnoseVoiceRTC(ctx context.Context, sessionID string, client *voicev2.VoiceRTCClientDiagnostics) voicev2.VoiceRTCDiagnosticsResp
}

// STUNServerProvider lists the stun: or stuns: URLs that the v2 choices
// advertise and a v2 WebRTC client configures as its ICE servers. Without it,
// the v2 choices list none.
type STUNServerProvider interface {
	STUNServers() []string
}

// TextSessionServer serves the v2 text routes, bidirectional text voice
// sessions where the client performs speech recognition and synthesis. The
// handler binds the route's wire version to the request context;
// [voiceapi.ProtocolVersionFromContext] returns it. Without it, those routes
// reply 503.
type TextSessionServer interface {
	// ServeTextChoice runs one text session of the choice choiceID on the HTTP
	// response. It owns the response like [Server.ServeSession].
	ServeTextChoice(ctx context.Context, w http.ResponseWriter, r *http.Request, choiceID string) error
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

// v2Handler serves the v2 routes of h through the v2 method sets that h's
// [Server] implements; each is nil when it does not.
type v2Handler struct {
	h           *handler
	media       MediaBridge
	diagnostics DiagnosticMediaBridge
	stun        STUNServerProvider
	text        TextSessionServer
	// sessions maps a standalone offer's session ID to the
	// serviceSessionIdentity that opened it.
	sessions sync.Map
}

func newV2Handler(h *handler, server Server) *v2Handler {
	v := &v2Handler{h: h}
	v.media, _ = server.(MediaBridge)
	v.diagnostics, _ = server.(DiagnosticMediaBridge)
	v.stun, _ = server.(STUNServerProvider)
	v.text, _ = server.(TextSessionServer)
	return v
}

// handleChoices serves the v3 catalog as v2, whose clients also configure
// the STUN servers as their ICE servers. v2 has no provider media, so its
// catalog omits those choices.
func (v *v2Handler) handleChoices(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if !v.h.negotiateJSON(w, r, nil) {
		return
	}
	v3 := v.h.server.VoiceChoices()
	v3.Choices = slices.DeleteFunc(v3.Choices, func(ch voicev3.VoiceChoice) bool { return ch.Media == voicev3.PeerRemoteProvider })
	v3.Defaults = voicev3.DefaultChoices(v3.Choices, v3.Defaults)
	data, err := json.Marshal(v3)
	var choices voicev2.VoiceChoicesResp
	if err == nil {
		err = json.Unmarshal(data, &choices)
	}
	if err != nil {
		voiceapi.WriteError(v.h.log, w, r, &voiceapi.Error{Status: http.StatusInternalServerError, Code: voiceapi.CodeInternalError, Message: "voice choices unavailable", Cause: err})
		return
	}
	if v.stun != nil {
		choices.STUNServers = v.stun.STUNServers()
	}
	voiceapi.WriteJSON(v.h.log, w, http.StatusOK, choices)
}

func (v *v2Handler) handleOffer(w http.ResponseWriter, r *http.Request) {
	h := v.h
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
	if v.media == nil {
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice bridge unavailable"})
		return
	}
	choiceID, ok := h.selectChoice(w, r, req.ChoiceID, voicev3.VoiceTransportWebRTC)
	if !ok {
		return
	}
	sdpAnswer, sessionID, err := v.media.HandleChoiceOffer(r.Context(), req.SDP, choiceID)
	if err != nil {
		if limitErr, ok := errors.AsType[*AdmissionLimitError](err); ok {
			if limitErr.RetryAfter > 0 {
				ratelimit.SetRetryAfter(w.Header(), limitErr.RetryAfter)
			}
			voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusTooManyRequests, Code: voiceapi.CodeRateLimited, Message: limitErr.Error()})
			return
		}
		if errors.Is(err, ErrLoginInactive) {
			voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: "login is no longer active"})
			return
		}
		voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusInternalServerError, Code: voiceapi.CodeVoiceOfferFailed, Message: "offer failed", Cause: err})
		return
	}
	if h.requireServiceAuth {
		v.sessions.Store(sessionID, identity)
		// WebRTC transport closure does not invoke this HTTP handler. Bound
		// identities expire even when a client never calls the close route.
		time.AfterFunc(6*time.Hour, func() { v.sessions.Delete(sessionID) })
	}
	voiceapi.WriteJSON(h.log, w, http.StatusOK, OfferResp{SDP: sdpAnswer, SessionID: sessionID})
}

func (v *v2Handler) handleDiagnostics(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("sessionID")
	if sessionID == "" {
		voiceapi.WriteError(v.h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "sessionID is required"})
		return
	}
	if !v.authorizeSession(w, r, sessionID) {
		return
	}
	var req voicev2.VoiceRTCDiagnosticsReq
	if err := json.UnmarshalRead(r.Body, &req); err != nil {
		voiceapi.WriteError(v.h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "invalid request body"})
		return
	}
	if v.diagnostics == nil {
		voiceapi.WriteJSON(v.h.log, w, http.StatusOK, unavailableVoiceRTCDiagnostics(sessionID, &req.Client))
		return
	}
	voiceapi.WriteJSON(v.h.log, w, http.StatusOK, v.diagnostics.DiagnoseVoiceRTC(r.Context(), sessionID, &req.Client))
}

func (v *v2Handler) handleClose(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("sessionID")
	if sessionID == "" {
		voiceapi.WriteError(v.h.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "sessionID is required"})
		return
	}
	if !v.authorizeSession(w, r, sessionID) {
		return
	}
	if v.media == nil {
		voiceapi.WriteError(v.h.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice bridge unavailable"})
		return
	}
	v.media.Close(sessionID)
	v.sessions.Delete(sessionID)
	voiceapi.WriteJSON(v.h.log, w, http.StatusOK, CloseSessionResp{Status: "closed"})
}

// handleTextTicket issues v2 browser text session tickets.
func (v *v2Handler) handleTextTicket(w http.ResponseWriter, r *http.Request) {
	v.h.issueTicket(w, r, voicev3.VoiceTransportText)
}

// handleBrowserTextSession serves a v2 browser text session for a ticket.
func (v *v2Handler) handleBrowserTextSession(w http.ResponseWriter, r *http.Request) {
	entry, r, ok := v.h.redeemTicket(w, r, voiceapi.ProtocolVersionFromContext(r.Context()).TextSubprotocol(), voicev3.VoiceTransportText)
	if ok {
		v.serveTextSession(w, r, entry.start.ChoiceID)
	}
}

// handleTextSession serves a v2 native text session.
func (v *v2Handler) handleTextSession(w http.ResponseWriter, r *http.Request) {
	h := v.h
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
	v.serveTextSession(w, r, choiceID)
}

// serveTextSession runs a v2 text session that the text server owns, like
// [handler.serveSession].
func (v *v2Handler) serveTextSession(w http.ResponseWriter, r *http.Request, choiceID string) {
	if v.text == nil {
		voiceapi.WriteError(v.h.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "text voice sessions unavailable"})
		return
	}
	err := v.text.ServeTextChoice(r.Context(), w, r, choiceID)
	if e, ok := errors.AsType[*voiceapi.Error](err); ok && e.Status >= http.StatusInternalServerError {
		return
	}
	if err != nil {
		v.h.log.ErrorContext(r.Context(), "text voice session failed", "rid", r.Header.Get("X-Request-ID"), "err", err)
	}
}

// authorizeSession checks that a standalone request presents a token of the
// service identity that opened the offer sessionID.
func (v *v2Handler) authorizeSession(w http.ResponseWriter, r *http.Request, sessionID string) bool {
	h := v.h
	if !h.requireServiceAuth {
		if admission, ok := h.server.(*AdmissionServer); ok {
			owner, _ := h.embeddedAuth.Identify(r.Context())
			if !admission.HasOwner(sessionID, owner) {
				voiceapi.WriteError(h.log, w, r, &voiceapi.Error{Status: http.StatusNotFound, Code: voiceapi.CodeNotFound, Message: "voice session not found"})
				return false
			}
		}
		return true
	}
	bound, ok := v.sessions.Load(sessionID)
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

// v2Route adapts a v2Handler method to a [gatewayRoute] handle.
func v2Route(serve func(*v2Handler, http.ResponseWriter, *http.Request)) func(*handler, http.ResponseWriter, *http.Request) {
	return func(h *handler, w http.ResponseWriter, r *http.Request) { serve(h.v2, w, r) }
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
