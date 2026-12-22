// Tests for embedded voice session admission, rate limits, replacement, and lifetime enforcement.

package voicegateway

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

type admissionFakeBridge struct {
	mu      sync.Mutex
	next    int
	closed  []string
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

func (b *admissionFakeBridge) HandleChoiceOffer(_ context.Context, _, _ string) (answer, sessionID string, err error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.next++
	return "answer", fmt.Sprintf("sess-%d", b.next), nil
}

func (b *admissionFakeBridge) Close(id string) {
	b.mu.Lock()
	b.closed = append(b.closed, id)
	b.mu.Unlock()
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
			bridge := &admissionFakeBridge{}
			cfg := AdmissionConfig{MaxPerUser: 1, MaxGlobal: 2, OffersPerUserPerMinute: 2, OffersGlobalPerMinute: 10, SessionTTL: time.Hour}
			srv := NewAdmissionServer(testlog.New(t), bridge, testEmbeddedAuth{}, cfg, UnboundLifetime{})

			aliceCtx := context.WithValue(t.Context(), embeddedAuthKey{}, "alice")
			bobCtx := context.WithValue(t.Context(), embeddedAuthKey{}, "bob")
			carolCtx := context.WithValue(t.Context(), embeddedAuthKey{}, "carol")

			_, id1, err := srv.HandleChoiceOffer(aliceCtx, "sdp", "live")
			if err != nil {
				t.Fatal(err)
			}
			// Second offer from alice replaces id1.
			_, id2, err := srv.HandleChoiceOffer(aliceCtx, "sdp", "live")
			if err != nil {
				t.Fatal(err)
			}
			bridge.mu.Lock()
			replaced := slices.Contains(bridge.closed, id1)
			bridge.mu.Unlock()
			if !replaced || srv.HasOwner(id1, "owner-alice") || !srv.HasOwner(id2, "owner-alice") {
				t.Fatalf("expected id1 replaced by id2; closed=%v", bridge.closed)
			}

			// Third offer from alice within the minute hits per-user rate limit.
			_, _, err = srv.HandleChoiceOffer(aliceCtx, "sdp", "live")
			limitErr, ok := errors.AsType[*AdmissionLimitError](err)
			if !ok || limitErr.RetryAfter != 30*time.Second {
				t.Fatalf("expected 30s AdmissionLimitError, got %v", err)
			}

			// Bob takes the second global slot; carol is rejected by MaxGlobal.
			if _, _, err := srv.HandleChoiceOffer(bobCtx, "sdp", "live"); err != nil {
				t.Fatal(err)
			}
			if _, _, err := srv.HandleChoiceOffer(carolCtx, "sdp", "live"); err == nil {
				t.Fatal("expected MaxGlobal rejection for carol")
			}

			// After SessionTTL, id2 expires and closes.
			time.Sleep(cfg.SessionTTL)
			synctest.Wait()
			if srv.HasOwner(id2, "owner-alice") {
				t.Fatal("expected id2 to expire after SessionTTL")
			}
		})
	})

	t.Run("revocation ends active WebSocket session and inactive login rejects offer", func(t *testing.T) {
		t.Parallel()
		bridge := &admissionFakeBridge{started: make(chan string, 1)}
		life := &revocableLifetime{}
		srv := NewAdmissionServer(testlog.New(t), bridge, testEmbeddedAuth{}, DefaultAdmissionConfig(), life)
		h := NewEmbeddedHandler(testlog.New(t), srv, testEmbeddedAuth{})

		ctx := context.WithValue(t.Context(), embeddedAuthKey{}, "alice")
		req := httptest.NewRequestWithContext(ctx, http.MethodGet, "/api/voicegateway/v3/voice/session?transport=text&choiceID=text", http.NoBody)
		req.Header.Set("Connection", "Upgrade")
		req.Header.Set("Upgrade", "websocket")
		req.Header.Set("Sec-WebSocket-Version", "13")
		req.Header.Set("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
		req.Header.Set("Sec-WebSocket-Protocol", voiceapi.ProtocolV3.SessionSubprotocol())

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
		offerReq := httptest.NewRequestWithContext(ctx, http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(`{"sdp":"m=audio 9"}`))
		offerW := httptest.NewRecorder()
		h.ServeHTTP(offerW, offerReq)
		if offerW.Code != http.StatusUnauthorized {
			t.Fatalf("inactive login offer status = %d, want 401", offerW.Code)
		}
	})
}
