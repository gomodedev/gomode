// Reusable per-user and global session admission, rate limiting, and lifetime enforcement for embedded voice gateways.

package voicegateway

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/gomodedev/gomode/httpserver/ratelimit"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// AdmissionConfig bounds concurrent sessions, session-start rates, and session
// duration on an [AdmissionServer]. Every field must be positive.
type AdmissionConfig struct {
	MaxPerUser             int
	MaxGlobal              int
	StartsPerUserPerMinute int
	StartsGlobalPerMinute  int
	SessionTTL             time.Duration
}

// DefaultAdmissionConfig returns conservative embedded gateway bounds: one
// active session per user, eight in total, three starts per minute per user,
// twenty per minute globally, and a two-hour maximum session duration.
func DefaultAdmissionConfig() AdmissionConfig {
	return AdmissionConfig{
		MaxPerUser:             1,
		MaxGlobal:              8,
		StartsPerUserPerMinute: 3,
		StartsGlobalPerMinute:  20,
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

type admittedSession struct {
	owner string
	// cancel ends the control WebSocket; end releases the host lifetime.
	cancel context.CancelFunc
	end    context.CancelFunc
}

// stop releases the host lifetime of a and ends its control WebSocket.
func (a *admittedSession) stop() {
	a.end()
	a.cancel()
}

// AdmissionServer wraps a [Server] with per-user and global session limits,
// per-user and global start rate limits, session replacement when a user opens
// a new session, maximum session duration, and host [SessionLifetime] binding.
// It admits each control WebSocket of [Server.ServeSession] as one session;
// [NewEmbeddedHandler] serves it.
type AdmissionServer struct {
	log      *slog.Logger
	server   Server
	lifetime SessionLifetime
	cfg      AdmissionConfig

	mu           sync.Mutex
	sessions     map[string]admittedSession
	activeByUser map[string]int
	inFlightUser map[string]struct{}
	startsUser   *ratelimit.Limiter
	startsAll    *ratelimit.Limiter
	active       int
	inFlight     int
}

// NewAdmissionServer wraps server with admission and lifetime bounds; each
// session belongs to its [SessionStart.Owner]. Pass [UnboundLifetime] when
// sessions are not bound to a revocable host login.
func NewAdmissionServer(log *slog.Logger, server Server, cfg AdmissionConfig, lifetime SessionLifetime) *AdmissionServer {
	if server == nil {
		panic("voicegateway: NewAdmissionServer requires a non-nil Server")
	}
	if lifetime == nil {
		panic("voicegateway: NewAdmissionServer requires a non-nil SessionLifetime")
	}
	if cfg.MaxPerUser <= 0 || cfg.MaxGlobal <= 0 || cfg.StartsPerUserPerMinute <= 0 || cfg.StartsGlobalPerMinute <= 0 || cfg.SessionTTL <= 0 {
		panic("voicegateway: NewAdmissionServer requires a positive AdmissionConfig; start from DefaultAdmissionConfig")
	}
	return &AdmissionServer{
		log:          log,
		server:       server,
		lifetime:     lifetime,
		cfg:          cfg,
		sessions:     make(map[string]admittedSession),
		activeByUser: make(map[string]int),
		inFlightUser: make(map[string]struct{}),
		startsUser:   ratelimit.New(cfg.StartsPerUserPerMinute, time.Minute, cfg.StartsPerUserPerMinute),
		startsAll:    ratelimit.New(cfg.StartsGlobalPerMinute, time.Minute, cfg.StartsGlobalPerMinute),
	}
}

// VoiceChoices delegates to the wrapped server.
func (s *AdmissionServer) VoiceChoices() voicev3.VoiceChoicesResp {
	return s.server.VoiceChoices()
}

// ServeSession enforces WebSocket upgrade validity, admission limits, and
// lifetime binding before delegating to the wrapped server.
func (s *AdmissionServer) ServeSession(ctx context.Context, w http.ResponseWriter, r *http.Request, start SessionStart) error {
	owner := start.Owner
	// Reject malformed upgrade requests before admission can replace a live call.
	if !validWebSocketUpgrade(r) {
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
	lifetime, end, err := s.bind(ctx)
	if err != nil {
		s.release(owner)
		voiceapi.WriteError(s.log, w, r, &voiceapi.Error{Status: http.StatusUnauthorized, Code: voiceapi.CodeUnauthorized, Message: "login is no longer active", Cause: err})
		return nil
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	id := rand.Text()
	s.accept(id, admittedSession{owner: owner, cancel: cancel, end: end}, lifetime)
	defer s.end(id)
	return s.server.ServeSession(ctx, w, r, start)
}

// validWebSocketUpgrade reports whether r is a well-formed WebSocket upgrade.
func validWebSocketUpgrade(r *http.Request) bool {
	upgrade := false
	for _, header := range r.Header.Values("Connection") {
		for token := range strings.SplitSeq(header, ",") {
			if strings.EqualFold(strings.TrimSpace(token), "upgrade") {
				upgrade = true
			}
		}
	}
	key, err := base64.StdEncoding.DecodeString(strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key")))
	origin, originErr := url.Parse(r.Header.Get("Origin"))
	originAllowed := r.Header.Get("Origin") == "" || (originErr == nil && strings.EqualFold(origin.Host, r.Host))
	return r.ProtoAtLeast(1, 1) && originAllowed && len(r.Header.Values("Sec-WebSocket-Key")) == 1 && r.Method == http.MethodGet && strings.EqualFold(r.Header.Get("Upgrade"), "websocket") && upgrade && r.Header.Get("Sec-WebSocket-Version") == "13" && err == nil && len(key) == 16
}

func (s *AdmissionServer) admit(owner string) (time.Duration, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, busy := s.inFlightUser[owner]; busy || s.active+s.inFlight >= s.cfg.MaxGlobal {
		return 0, false
	}
	// The user's rate goes first, so a global rejection spends only that user's start.
	if r := s.startsUser.Allow(owner); !r.Allowed {
		return r.RetryAfter, false
	}
	if r := s.startsAll.Allow(""); !r.Allowed {
		return r.RetryAfter, false
	}
	s.inFlight++
	s.inFlightUser[owner] = struct{}{}
	return 0, true
}

// bind returns the lifetime of a new session, which the host lifetime and
// [AdmissionConfig.SessionTTL] bound, and the function that releases it.
func (s *AdmissionServer) bind(ctx context.Context) (context.Context, context.CancelFunc, error) {
	bound, unbind, err := s.lifetime.Bind(ctx)
	if err != nil {
		return nil, nil, err
	}
	lifetime, expire := context.WithTimeout(bound, s.cfg.SessionTTL)
	return lifetime, func() { expire(); unbind() }, nil
}

func (s *AdmissionServer) release(owner string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.inFlight--
	delete(s.inFlightUser, owner)
}

// accept moves the in-flight start of session.owner to the admitted session
// id, which ends with lifetime. An owner at its limit loses one of its other
// sessions.
func (s *AdmissionServer) accept(id string, session admittedSession, lifetime context.Context) {
	s.mu.Lock()
	var replaced *admittedSession
	if s.activeByUser[session.owner] >= s.cfg.MaxPerUser {
		for oldID, old := range s.sessions {
			if old.owner != session.owner {
				continue
			}
			delete(s.sessions, oldID)
			s.active--
			s.activeByUser[session.owner]--
			replaced = &old
			break
		}
	}
	s.sessions[id] = session
	s.active++
	s.activeByUser[session.owner]++
	s.mu.Unlock()
	context.AfterFunc(lifetime, func() { s.end(id) })
	if replaced != nil {
		replaced.stop()
	}
	s.release(session.owner)
}

// end ends session id and releases its admission slot.
func (s *AdmissionServer) end(id string) {
	if session, ok := s.forget(id); ok {
		session.stop()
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

var _ Server = (*AdmissionServer)(nil)
