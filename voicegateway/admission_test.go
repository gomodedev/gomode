// Tests for embedded voice session admission, rate limits, replacement, and lifetime enforcement.

package voicegateway

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// admissionFakeBridge serves each control WebSocket until its context ends.
type admissionFakeBridge struct {
	started chan string
}

func (b *admissionFakeBridge) VoiceChoices() voicev3.VoiceChoicesResp {
	return voicev3.VoiceChoicesResp{
		Defaults: []voicev3.VoiceChoiceDefault{
			{Transport: voicev3.VoiceTransportWebRTC, ID: "live"},
			{Transport: voicev3.VoiceTransportText, ID: "text"},
		},
		Choices: []voicev3.VoiceChoice{
			{ID: "live", Label: "Live", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}},
			{ID: "text", Label: "Text", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText}},
		},
	}
}

func (b *admissionFakeBridge) ServeSession(ctx context.Context, _ http.ResponseWriter, _ *http.Request, start SessionStart) error {
	if b.started != nil {
		b.started <- start.Owner
	}
	<-ctx.Done()
	return nil
}

// sessionUpgrade returns a valid control WebSocket upgrade request.
func sessionUpgrade(ctx context.Context) *http.Request {
	req := httptest.NewRequestWithContext(ctx, http.MethodGet, "/api/voicegateway/v3/voice/session?transport=text&choiceID=text", http.NoBody)
	req.Header.Set("Connection", "Upgrade")
	req.Header.Set("Upgrade", "websocket")
	req.Header.Set("Sec-WebSocket-Version", "13")
	req.Header.Set("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
	req.Header.Set("Sec-WebSocket-Protocol", voiceapi.ProtocolV3.SessionSubprotocol())
	return req
}

type revocableLifetime struct {
	mu     sync.Mutex
	cancel context.CancelFunc
	err    error
}

func (l *revocableLifetime) Bind(ctx context.Context) (lifetime context.Context, release func(), err error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.err != nil {
		return nil, nil, l.err
	}
	c, cancel := context.WithCancel(context.WithoutCancel(ctx))
	l.cancel = cancel
	return c, cancel, nil
}

func (l *revocableLifetime) revoke() {
	l.mu.Lock()
	cancel := l.cancel
	l.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func TestAdmissionServer(t *testing.T) {
	t.Parallel()

	t.Run("per-user replacement, global cap, and rate limits", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			cfg := AdmissionConfig{MaxPerUser: 1, MaxGlobal: 2, StartsPerUserPerMinute: 2, StartsGlobalPerMinute: 10, SessionTTL: time.Hour}
			srv := NewAdmissionServer(testlog.New(t), &admissionFakeBridge{}, cfg, UnboundLifetime{})
			var wg sync.WaitGroup
			// start serves one session of owner; done closes once it ends.
			start := func(owner string) (w *httptest.ResponseRecorder, done chan struct{}) {
				w, done = httptest.NewRecorder(), make(chan struct{})
				wg.Go(func() {
					defer close(done)
					if err := srv.ServeSession(t.Context(), w, sessionUpgrade(t.Context()), SessionStart{Owner: owner}); err != nil {
						t.Error(err)
					}
				})
				synctest.Wait()
				return w, done
			}
			ended := func(done chan struct{}) bool {
				select {
				case <-done:
					return true
				default:
					return false
				}
			}

			_, alice1 := start("alice")
			// A second session of alice replaces the first.
			_, alice2 := start("alice")
			if !ended(alice1) || ended(alice2) {
				t.Fatal("alice's second session did not replace the first")
			}

			// A third start of alice within the minute hits the per-user rate limit.
			w, done := start("alice")
			if !ended(done) || w.Code != http.StatusTooManyRequests || w.Header().Get("Retry-After") != "30" {
				t.Fatalf("rate-limited start = %d, Retry-After %q; want 429 after 30 s", w.Code, w.Header().Get("Retry-After"))
			}

			// Bob takes the second global slot; carol is rejected by MaxGlobal.
			_, bob := start("bob")
			if ended(bob) {
				t.Fatal("bob's session ended")
			}
			if w, done := start("carol"); !ended(done) || w.Code != http.StatusTooManyRequests {
				t.Fatalf("carol's start = %d, want the MaxGlobal rejection", w.Code)
			}

			// SessionTTL ends the admitted sessions.
			time.Sleep(cfg.SessionTTL)
			synctest.Wait()
			if !ended(alice2) || !ended(bob) {
				t.Fatal("sessions outlived SessionTTL")
			}
			wg.Wait()
		})
	})

	t.Run("revocation ends active WebSocket session and inactive login rejects a start", func(t *testing.T) {
		t.Parallel()
		bridge := &admissionFakeBridge{started: make(chan string, 1)}
		life := &revocableLifetime{}
		srv := NewAdmissionServer(testlog.New(t), bridge, DefaultAdmissionConfig(), life)
		h := NewEmbeddedHandler(testlog.New(t), srv, testEmbeddedAuth{})

		ctx := context.WithValue(t.Context(), embeddedAuthKey{}, "alice")
		req := sessionUpgrade(ctx)

		done := make(chan struct{})
		var wg sync.WaitGroup
		wg.Go(func() {
			h.ServeHTTP(httptest.NewRecorder(), req)
			close(done)
		})
		select {
		case owner := <-bridge.started:
			if owner != "owner-alice" {
				t.Fatalf("owner = %q, want owner-alice", owner)
			}
		case <-time.After(5 * time.Second):
			t.Fatal("session did not start")
		}

		// Malformed upgrade must not evict alice's live session.
		bad := httptest.NewRequestWithContext(ctx, http.MethodGet, "/api/voicegateway/v3/voice/session?transport=text&choiceID=text", http.NoBody)
		bad.Header.Set("Sec-WebSocket-Protocol", voiceapi.ProtocolV3.SessionSubprotocol())
		badW := httptest.NewRecorder()
		h.ServeHTTP(badW, bad)
		if badW.Code != http.StatusBadRequest {
			t.Fatalf("malformed upgrade status = %d, want 400", badW.Code)
		}
		select {
		case <-done:
			t.Fatal("malformed upgrade evicted live session")
		default:
		}

		life.revoke()
		select {
		case <-done:
			wg.Wait()
		case <-time.After(5 * time.Second):
			t.Fatal("revocation did not end WebSocket session")
		}

		life.mu.Lock()
		life.err = errors.New("revoked")
		life.mu.Unlock()
		w := httptest.NewRecorder()
		h.ServeHTTP(w, sessionUpgrade(ctx))
		assertErrorResponse(t, w, http.StatusUnauthorized, voiceapi.CodeUnauthorized, "login is no longer active")
	})
}
