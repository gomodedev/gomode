// Reusable per-user and global session admission, rate limiting, and lifetime enforcement for embedded voice gateways.

package voicegateway

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/gomodedev/gomode/httpserver/ratelimit"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// AdmissionConfig bounds concurrent sessions, session-start rates, and session
// duration on an [AdmissionServer].
type AdmissionConfig struct {
	MaxPerUser             int
	MaxGlobal              int
	OffersPerUserPerMinute int
	OffersGlobalPerMinute  int
	SessionTTL             time.Duration
}

// DefaultAdmissionConfig returns conservative embedded gateway bounds: one
// active session per user, eight in total, three starts per minute per user,
// twenty per minute globally, and a two-hour maximum session duration.
func DefaultAdmissionConfig() AdmissionConfig {
	return AdmissionConfig{
		MaxPerUser:             1,
		MaxGlobal:              8,
		OffersPerUserPerMinute: 3,
		OffersGlobalPerMinute:  20,
		SessionTTL:             2 * time.Hour,
	}
}

// SessionLifetime binds an admitted voice session to a host-owned lifetime,
// such as a revocable login session.
type SessionLifetime interface {
	// Bind returns a context that cancels when the host session ends (for
	// example on logout or revocation) and a release function called when the
	// voice session ends. Returning an error rejects the new voice session
	// with HTTP 401.
	Bind(ctx context.Context) (lifetime context.Context, release func(), err error)
}

// UnboundLifetime is a [SessionLifetime] for hosts whose voice sessions are
// bounded only by [AdmissionConfig.SessionTTL].
type UnboundLifetime struct{}

// Bind returns a non-cancelled context and a no-op release function.
func (UnboundLifetime) Bind(ctx context.Context) (lifetime context.Context, release func(), err error) {
	return context.WithoutCancel(ctx), func() {}, nil
}

type admissionLifecycle interface {
	SetOnSessionClosed(callback func(string))
	HasSession(sessionID string) bool
}

type admittedSession struct {
	owner  string
	cancel context.CancelFunc
	end    context.CancelFunc
}

type pendingAdmittedSession struct {
	closed bool
}

type admissionReservation struct {
	srv      *AdmissionServer
	owner    string
	lifetime context.Context
	end      context.CancelFunc
	used     bool
}

func (r *admissionReservation) release() {
	if !r.used {
		r.srv.release(r.owner)
		r.end()
		r.used = true
	}
}

// AdmissionServer wraps a [Server] with per-user and global session limits,
// per-user and global start rate limits, session replacement when a user opens
// a new session, maximum session duration, and host [SessionLifetime] binding.
//
// It implements [Server] as well as the v2 [MediaBridge],
// [DiagnosticMediaBridge], [STUNServerProvider], and [TextSessionServer]
// interfaces by delegating to the wrapped server.
type AdmissionServer struct {
	log      *slog.Logger
	server   Server
	auth     EmbeddedAuth
	lifetime SessionLifetime
	cfg      AdmissionConfig

	mu           sync.Mutex
	sessions     map[string]admittedSession
	pending      map[string]*pendingAdmittedSession
	activeByUser map[string]int
	inFlightUser map[string]struct{}
	offersUser   *ratelimit.Limiter
	offersAll    *ratelimit.Limiter
	active       int
	inFlight     int
}

// NewAdmissionServer wraps server with admission and lifetime bounds.
// auth identifies the user on v2 routes that do not carry [SessionStart.Owner].
// Pass [UnboundLifetime] when sessions are not bound to a revocable host login.
func NewAdmissionServer(log *slog.Logger, server Server, auth EmbeddedAuth, cfg AdmissionConfig, lifetime SessionLifetime) *AdmissionServer {
	if auth == nil {
		panic("voicegateway: NewAdmissionServer requires a non-nil EmbeddedAuth")
	}
	if lifetime == nil {
		panic("voicegateway: NewAdmissionServer requires a non-nil SessionLifetime")
	}
	if cfg.MaxPerUser <= 0 {
		cfg.MaxPerUser = 1
	}
	if cfg.MaxGlobal <= 0 {
		cfg.MaxGlobal = 8
	}
	if cfg.OffersPerUserPerMinute <= 0 {
		cfg.OffersPerUserPerMinute = 3
	}
	if cfg.OffersGlobalPerMinute <= 0 {
		cfg.OffersGlobalPerMinute = 20
	}
	if cfg.SessionTTL <= 0 {
		cfg.SessionTTL = 2 * time.Hour
	}
	s := &AdmissionServer{
		log:          log,
		server:       server,
		auth:         auth,
		lifetime:     lifetime,
		cfg:          cfg,
		sessions:     make(map[string]admittedSession),
		pending:      make(map[string]*pendingAdmittedSession),
		activeByUser: make(map[string]int),
		inFlightUser: make(map[string]struct{}),
		offersUser:   ratelimit.New(cfg.OffersPerUserPerMinute, time.Minute, cfg.OffersPerUserPerMinute),
		offersAll:    ratelimit.New(cfg.OffersGlobalPerMinute, time.Minute, cfg.OffersGlobalPerMinute),
	}
	if lifecycle, ok := server.(admissionLifecycle); ok {
		lifecycle.SetOnSessionClosed(s.onSessionClosed)
	}
	return s
}

// VoiceChoices delegates to the wrapped server.
func (s *AdmissionServer) VoiceChoices() voicev3.VoiceChoicesResp {
	if s.server == nil {
		return voicev3.VoiceChoicesResp{}
	}
	return s.server.VoiceChoices()
}

// STUNServers delegates to the wrapped server when it implements [STUNServerProvider].
func (s *AdmissionServer) STUNServers() []string {
	if p, ok := s.server.(STUNServerProvider); ok {
		return p.STUNServers()
	}
	return nil
}

// ServeSession enforces WebSocket upgrade validity, admission limits, and
// lifetime binding before delegating to the wrapped server.
func (s *AdmissionServer) ServeSession(ctx context.Context, w http.ResponseWriter, r *http.Request, start SessionStart) error {
	subprotocol := voiceapi.ProtocolVersionFromContext(ctx).SessionSubprotocol()
	return s.serveWebSocket(ctx, w, r, start.Owner, subprotocol, func(sessionCtx context.Context) error {
		return s.server.ServeSession(sessionCtx, w, r, start)
	})
}

// ServeTextChoice enforces WebSocket upgrade validity, admission limits, and
// lifetime binding for v2 text sessions.
func (s *AdmissionServer) ServeTextChoice(ctx context.Context, w http.ResponseWriter, r *http.Request, choiceID string) error {
	text, ok := s.server.(TextSessionServer)
	if !ok {
		voiceapi.WriteError(s.log, w, r, &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "text voice sessions unavailable"})
		return nil
	}
	owner, _ := s.auth.Identify(ctx)
	subprotocol := voiceapi.ProtocolVersionFromContext(ctx).TextSubprotocol()
	return s.serveWebSocket(ctx, w, r, owner, subprotocol, func(sessionCtx context.Context) error {
		return text.ServeTextChoice(sessionCtx, w, r, choiceID)
	})
}

// HandleChoiceOffer enforces admission limits and lifetime binding for v2
// WebRTC offers.
func (s *AdmissionServer) HandleChoiceOffer(ctx context.Context, sdp, choiceID string) (answer, sessionID string, err error) {
	media, ok := s.server.(MediaBridge)
	if !ok {
		return "", "", errors.New("voice bridge unavailable")
	}
	owner, _ := s.auth.Identify(ctx)
	if wait, admitted := s.admit(owner); !admitted {
		return "", "", &AdmissionLimitError{RetryAfter: wait}
	}
	reservation, err := s.reserve(ctx, owner)
	if err != nil {
		return "", "", err
	}
	defer reservation.release()
	answer, sessionID, err = media.HandleChoiceOffer(ctx, sdp, choiceID)
	return s.accept(reservation, nil, answer, sessionID, err)
}

// Close ends sessionID and releases its admission slot.
func (s *AdmissionServer) Close(id string) {
	if session, ok := s.forget(id); ok {
		s.stop(id, session)
	}
}

// DiagnoseVoiceRTC delegates to the wrapped server when it implements
// [DiagnosticMediaBridge].
func (s *AdmissionServer) DiagnoseVoiceRTC(ctx context.Context, sessionID string, client *voicev2.VoiceRTCClientDiagnostics) voicev2.VoiceRTCDiagnosticsResp {
	if diag, ok := s.server.(DiagnosticMediaBridge); ok {
		return diag.DiagnoseVoiceRTC(ctx, sessionID, client)
	}
	return voicev2.VoiceRTCDiagnosticsResp{
		SessionID: sessionID,
		Issue:     voicev2.VoiceRTCConnectivityIssueVoiceBridgeUnavailable,
		Side:      voicev2.VoiceRTCConnectivitySideServer,
		Message:   "voice diagnostics are unavailable on this server",
		Client:    *client,
	}
}

// HasOwner reports whether id is an active session owned by owner.
func (s *AdmissionServer) HasOwner(id, owner string) bool {
	s.mu.Lock()
	session, ok := s.sessions[id]
	s.mu.Unlock()
	return ok && session.owner == owner
}

func (s *AdmissionServer) serveWebSocket(ctx context.Context, w http.ResponseWriter, r *http.Request, owner, subprotocol string, run func(context.Context) error) error {
	// Reject malformed upgrade requests before admission can replace a live call.
	if !validWebSocketUpgrade(r, subprotocol) {
		voiceapi.WriteError(s.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: "invalid voice WebSocket upgrade"})
		return nil
	}
	if wait, ok := s.admit(owner); !ok {
		if wait > 0 {
			ratelimit.SetRetryAfter(w.Header(), wait)
		}
		voiceapi.WriteError(s.log, w, r, &voiceapi.Error{Status: http.StatusTooManyRequests, Code: voiceapi.CodeRateLimited, Message: "voice session limit reached"})
		return nil
	}
	reservation, err := s.reserve(ctx, owner)
	if err != nil {
		voiceapi.WriteError(s.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: "login is no longer active"})
		return nil
	}
	defer reservation.release()
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	id := rand.Text()
	if _, _, err := s.accept(reservation, cancel, "", id, nil); err != nil {
		e := &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice session unavailable", Cause: err}
		voiceapi.WriteError(s.log, w, r, e)
		return e
	}
	defer s.Close(id)
	return run(ctx)
}

func validWebSocketUpgrade(r *http.Request, subprotocol string) bool {
	upgrade := false
	for _, header := range r.Header.Values("Connection") {
		for token := range strings.SplitSeq(header, ",") {
			if strings.EqualFold(strings.TrimSpace(token), "upgrade") {
				upgrade = true
			}
		}
	}
	protocol := false
	for _, header := range r.Header.Values("Sec-WebSocket-Protocol") {
		for token := range strings.SplitSeq(header, ",") {
			if strings.TrimSpace(token) == subprotocol {
				protocol = true
			}
		}
	}
	key, err := base64.StdEncoding.DecodeString(strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key")))
	origin, originErr := url.Parse(r.Header.Get("Origin"))
	originAllowed := r.Header.Get("Origin") == "" || (originErr == nil && strings.EqualFold(origin.Host, r.Host))
	return r.ProtoAtLeast(1, 1) && originAllowed && len(r.Header.Values("Sec-WebSocket-Key")) == 1 && r.Method == http.MethodGet && strings.EqualFold(r.Header.Get("Upgrade"), "websocket") && upgrade && r.Header.Get("Sec-WebSocket-Version") == "13" && err == nil && len(key) == 16 && protocol
}

func (s *AdmissionServer) admit(owner string) (time.Duration, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, busy := s.inFlightUser[owner]; busy || s.active+s.inFlight >= s.cfg.MaxGlobal {
		return 0, false
	}
	// The user's rate goes first, so a global rejection spends only that user's offer.
	if r := s.offersUser.Allow(owner); !r.Allowed {
		return r.RetryAfter, false
	}
	if r := s.offersAll.Allow(""); !r.Allowed {
		return r.RetryAfter, false
	}
	s.inFlight++
	s.inFlightUser[owner] = struct{}{}
	return 0, true
}

func (s *AdmissionServer) reserve(ctx context.Context, owner string) (*admissionReservation, error) {
	bound, unbind, err := s.lifetime.Bind(ctx)
	if err != nil {
		s.release(owner)
		return nil, fmt.Errorf("%w: %w", ErrLoginInactive, err)
	}
	lifetime, expire := context.WithTimeout(bound, s.cfg.SessionTTL)
	return &admissionReservation{srv: s, owner: owner, lifetime: lifetime, end: func() { expire(); unbind() }}, nil
}

func (s *AdmissionServer) release(owner string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.inFlight--
	delete(s.inFlightUser, owner)
}

func (s *AdmissionServer) accept(r *admissionReservation, wsCancel context.CancelFunc, answer, sessionID string, err error) (sdpAnswer, id string, offerErr error) {
	if err != nil {
		return "", "", err
	}
	// A peer may close while HandleChoiceOffer is returning. Track this ID before
	// probing bridge state so a concurrent callback cannot be missed.
	s.mu.Lock()
	s.pending[sessionID] = &pendingAdmittedSession{}
	s.mu.Unlock()
	if lifecycle, ok := s.server.(admissionLifecycle); ok && wsCancel == nil && !lifecycle.HasSession(sessionID) {
		s.mu.Lock()
		s.pending[sessionID].closed = true
		s.mu.Unlock()
	}
	s.mu.Lock()
	pending := s.pending[sessionID]
	delete(s.pending, sessionID)
	if pending.closed {
		s.mu.Unlock()
		return "", "", errors.New("voice session closed during offer")
	}
	var oldID string
	var old admittedSession
	if s.activeByUser[r.owner] >= s.cfg.MaxPerUser {
		for id, session := range s.sessions {
			if session.owner != r.owner {
				continue
			}
			oldID = id
			old = session
			delete(s.sessions, id)
			s.active--
			s.activeByUser[r.owner]--
			break
		}
	}
	r.used = true
	s.sessions[sessionID] = admittedSession{owner: r.owner, cancel: wsCancel, end: r.end}
	s.active++
	s.activeByUser[r.owner]++
	s.mu.Unlock()
	context.AfterFunc(r.lifetime, func() { s.Close(sessionID) })
	if oldID != "" {
		s.stop(oldID, old)
	}
	s.release(r.owner)
	return answer, sessionID, nil
}

func (s *AdmissionServer) onSessionClosed(id string) {
	s.mu.Lock()
	if pending, ok := s.pending[id]; ok {
		pending.closed = true
		s.mu.Unlock()
		return
	}
	s.mu.Unlock()
	if session, ok := s.forget(id); ok {
		session.end()
	}
}

func (s *AdmissionServer) forget(id string) (admittedSession, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	session, ok := s.sessions[id]
	if ok {
		delete(s.sessions, id)
		s.active--
		s.activeByUser[session.owner]--
		if s.activeByUser[session.owner] == 0 {
			delete(s.activeByUser, session.owner)
		}
	}
	return session, ok
}

func (s *AdmissionServer) stop(id string, session admittedSession) {
	session.end()
	if session.cancel != nil {
		session.cancel()
	} else if media, ok := s.server.(MediaBridge); ok {
		media.Close(id)
	}
}

// ErrLoginInactive is returned when [SessionLifetime.Bind] rejects an inactive
// or revoked host login session.
var ErrLoginInactive = errors.New("login is no longer active")

// AdmissionLimitError reports that an offer was rejected by [AdmissionServer]
// concurrency or rate limits.
type AdmissionLimitError struct {
	RetryAfter time.Duration
}

func (e *AdmissionLimitError) Error() string { return "voice session limit reached" }

var _ Server = (*AdmissionServer)(nil)
var _ MediaBridge = (*AdmissionServer)(nil)
var _ DiagnosticMediaBridge = (*AdmissionServer)(nil)
var _ STUNServerProvider = (*AdmissionServer)(nil)
var _ TextSessionServer = (*AdmissionServer)(nil)
