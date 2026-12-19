// Tests for the voice gateway API HTTP handlers.

package voicegateway

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json/v2"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"reflect"
	"runtime/debug"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/maruel/apisdkgen/apidto"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/internal/testlog"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// fakeMediaBridge is a MediaBridge stub for handler tests.
type fakeMediaBridge struct{}

func (f *fakeMediaBridge) HandleOffer(context.Context, string) (sdpAnswer, sessionID string, err error) {
	return "answer-sdp", "session-1", nil
}

func (f *fakeMediaBridge) Close(string) {}

func (f *fakeMediaBridge) DiagnoseVoiceRTC(_ context.Context, sessionID string, client *voicev2.VoiceRTCClientDiagnostics) voicev2.VoiceRTCDiagnosticsResp {
	return voicev2.VoiceRTCDiagnosticsResp{
		SessionID: sessionID,
		Issue:     voicev2.VoiceRTCConnectivityIssueUDPUnreachable,
		Side:      voicev2.VoiceRTCConnectivitySideNetwork,
		Message:   "server is waiting for a WebRTC data channel on UDP 192.0.2.10:3478",
		Server: voicev2.VoiceRTCServerDiagnostics{
			SessionFound: true,
			UDPEndpoints: []voicev2.VoiceRTCUDPEndpoint{{Host: "192.0.2.10", Port: 3478}},
		},
		Client: *client,
	}
}

type failingMediaBridge struct{ fakeMediaBridge }

func (f *failingMediaBridge) HandleOffer(context.Context, string) (sdpAnswer, sessionID string, err error) {
	return "", "", errors.New("ice gathering timed out")
}

func TestNewHandler(t *testing.T) {
	t.Parallel()
	t.Run("invalid issuer policy", func(t *testing.T) {
		t.Parallel()
		_, err := NewHandler(testlog.New(t), []TrustedIssuerConfig{{Service: "example", Issuer: "https://service.example.com", PublicKey: "invalid"}}, nil, nil, nil)
		if err == nil || !strings.Contains(err.Error(), "trusted_issuers[0].public_key") {
			t.Fatalf("invalid handler issuer = %v", err)
		}
	})
	t.Run("standalone session operations require bound authorization", func(t *testing.T) {
		t.Parallel()
		cfg, serviceJSON := testServiceAuth(t)
		var logs bytes.Buffer
		handler, err := NewHandler(slog.New(slog.NewJSONHandler(&logs, nil)), cfg.TrustedIssuers, &fakeMediaBridge{}, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		var service voicev2.ServiceAuthorization
		if err := json.Unmarshal([]byte(serviceJSON), &service); err != nil {
			t.Fatal(err)
		}
		body, err := json.Marshal(voicev2.VoiceRTCOfferReq{SDP: "offer", Service: &service})
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(string(body)))
		handler.ServeHTTP(w, req)
		if w.Code != http.StatusOK {
			t.Fatalf("offer status = %d, want 200: %s", w.Code, w.Body.String())
		}
		// A token that fails verification is logged under the rid, not sent.
		logs.Reset()
		w = httptest.NewRecorder()
		req = httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/session-1/diagnostics", strings.NewReader(`{"client":{}}`))
		req.Header.Set("Authorization", "Bearer not-a-token")
		req.Header.Set("X-Request-ID", "client-id-4")
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusUnauthorized, voiceapi.CodeUnauthorized, "token does not authorize voice session")
		var entry struct{ Level, Msg, RID, Err string }
		if err := json.Unmarshal(logs.Bytes(), &entry, json.MatchCaseInsensitiveNames(true)); err != nil {
			t.Fatalf("log %q: %v", logs.String(), err)
		}
		if cause, ok := strings.CutPrefix(entry.Err, "token does not authorize voice session: "); entry.Level != "WARN" || entry.RID != "client-id-4" || !ok || cause == "" {
			t.Fatalf("log entry = %+v", entry)
		}
		for _, path := range []string{
			"/api/voicegateway/v2/voice/rtc/session-1/diagnostics",
			"/api/voicegateway/v2/voice/rtc/session-1",
		} {
			for _, token := range []string{"", service.Token} {
				w := httptest.NewRecorder()
				req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, path, strings.NewReader(`{"client":{}}`))
				if token != "" {
					req.Header.Set("Authorization", "Bearer "+token)
				}
				handler.ServeHTTP(w, req)
				want := http.StatusUnauthorized
				if token != "" {
					want = http.StatusOK
				}
				if w.Code != want {
					t.Fatalf("path %q authorized %v status = %d, want %d: %s", path, token != "", w.Code, want, w.Body.String())
				}
			}
		}
		w = httptest.NewRecorder()
		req = httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/session-1", http.NoBody)
		req.Header.Set("Authorization", "Bearer "+service.Token)
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusNotFound, voiceapi.CodeNotFound, "voice session not found")
	})
	t.Run("browser preflight from trusted issuer", func(t *testing.T) {
		t.Parallel()
		cfg := configFile{}
		cfg.TrustedIssuers = []TrustedIssuerConfig{{Service: "example", Issuer: "https://service.example.com", OAuth: true}}
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		for _, tc := range []struct {
			origin string
			status int
		}{
			{"https://service.example.com", http.StatusNoContent},
			{"https://attacker.example.com", http.StatusMethodNotAllowed},
		} {
			w := httptest.NewRecorder()
			req := httptest.NewRequestWithContext(t.Context(), http.MethodOptions, "/api/voicegateway/v2/voice/rtc/offer", http.NoBody)
			req.Header.Set("Origin", tc.origin)
			req.Header.Set("Access-Control-Request-Method", "POST")
			req.Header.Set("Access-Control-Request-Headers", "content-type")
			handler.ServeHTTP(w, req)
			if w.Code != tc.status {
				t.Fatalf("origin %q status = %d, want %d", tc.origin, w.Code, tc.status)
			}
			wantOrigin := ""
			if tc.status == http.StatusNoContent {
				wantOrigin = tc.origin
			}
			if got := w.Header().Get("Access-Control-Allow-Origin"); got != wantOrigin {
				t.Fatalf("origin %q allow-origin = %q, want %q", tc.origin, got, wantOrigin)
			}
			// Generated clients with request IDs send both headers.
			if allowed := w.Header().Get("Access-Control-Allow-Headers"); wantOrigin != "" && (!strings.Contains(allowed, "Idempotency-Key") || !strings.Contains(allowed, "X-Request-ID")) {
				t.Fatalf("allow-headers = %q, want the request ID headers", allowed)
			}
		}
		// A browser client reads the server's request ID only when exposed.
		for _, tc := range []struct{ origin, want string }{
			{"https://service.example.com", "Retry-After, X-Request-ID"},
			{"https://attacker.example.com", ""},
		} {
			w := httptest.NewRecorder()
			req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(`{}`))
			req.Header.Set("Origin", tc.origin)
			handler.ServeHTTP(w, req)
			if got := w.Header().Get("Access-Control-Expose-Headers"); got != tc.want {
				t.Fatalf("origin %q expose-headers = %q, want %q", tc.origin, got, tc.want)
			}
			if tc.want != "" {
				assertErrorResponse(t, w, http.StatusBadRequest, voiceapi.CodeBadRequest, "sdp is required")
			}
		}
	})
	t.Run("health", func(t *testing.T) {
		t.Parallel()
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/health", http.NoBody)
		cfg := configFile{}
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		handler.ServeHTTP(w, req)
		if w.Code != http.StatusOK {
			t.Fatalf("status = %d, want %d", w.Code, http.StatusOK)
		}
		var resp map[string]string
		if err := json.UnmarshalRead(w.Body, &resp); err != nil {
			t.Fatal(err)
		}
		if resp["status"] != "ok" {
			t.Fatalf("status field = %q, want ok", resp["status"])
		}
	})

	t.Run("offer requires sdp", func(t *testing.T) {
		t.Parallel()
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(`{}`))
		cfg := configFile{}
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusBadRequest, voiceapi.CodeBadRequest, "sdp is required")
	})

	t.Run("offer requires service identity", func(t *testing.T) {
		t.Parallel()
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(`{"sdp":"offer"}`))
		cfg := configFile{}
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusBadRequest, voiceapi.CodeBadRequest, "service.kind is required")
	})

	t.Run("offer reports unavailable bridge after valid request", func(t *testing.T) {
		t.Parallel()
		publicKey, privateKey, err := ed25519.GenerateKey(rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		token, err := gomode.IssueServiceScopedToken(&gomode.ScopedTokenClaims{
			ServiceKind:       "example",
			ServiceInstanceID: "home",
			BackendOrigin:     "https://service.example.com",
			Subject:           "user-1",
			Capabilities:      []string{"voice.session"},
			Audience:          gomode.ScopedTokenAudience,
			Expiry:            apidto.FromTime(time.Now().Add(time.Hour)),
		}, privateKey)
		if err != nil {
			t.Fatal(err)
		}
		encodedPublicKey, err := gomode.EncodeServiceSigningPublicKey(publicKey)
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		body := `{"sdp":"offer","service":{"kind":"example","instanceID":"home","baseURL":"https://service.example.com","token":"` + token + `"}}`
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(body))
		cfg := configFile{}
		cfg.TrustedIssuers = []TrustedIssuerConfig{{
			Service:   "example",
			Issuer:    "https://service.example.com",
			PublicKey: encodedPublicKey,
		}}
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusServiceUnavailable, voiceapi.CodeVoiceBridgeUnavailable, "voice bridge unavailable")
	})

	t.Run("offer reports unavailable typed nil bridge", func(t *testing.T) {
		t.Parallel()
		cfg, service := testServiceAuth(t)
		var bridge *fakeMediaBridge
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, bridge, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		var auth voicev2.ServiceAuthorization
		if err := json.Unmarshal([]byte(service), &auth); err != nil {
			t.Fatal(err)
		}
		body, err := json.Marshal(voicev2.VoiceRTCOfferReq{SDP: "offer", Service: &auth})
		if err != nil {
			t.Fatal(err)
		}
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(string(body)))
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusServiceUnavailable, voiceapi.CodeVoiceBridgeUnavailable, "voice bridge unavailable")
	})

	t.Run("offer succeeds with trusted service", func(t *testing.T) {
		t.Parallel()
		cfg, service := testServiceAuth(t)
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeMediaBridge{}, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		var auth voicev2.ServiceAuthorization
		if err := json.Unmarshal([]byte(service), &auth); err != nil {
			t.Fatal(err)
		}
		body, err := json.Marshal(voicev2.VoiceRTCOfferReq{SDP: "offer", Service: &auth})
		if err != nil {
			t.Fatal(err)
		}
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(string(body)))
		handler.ServeHTTP(w, req)
		if w.Code != http.StatusOK {
			t.Fatalf("status = %d, want 200", w.Code)
		}
		var resp OfferResp
		if err := json.UnmarshalRead(w.Body, &resp); err != nil {
			t.Fatal(err)
		}
		if resp.SDP != "answer-sdp" || resp.SessionID != "session-1" {
			t.Fatalf("resp = %+v, want answer-sdp/session-1", resp)
		}
	})

	t.Run("offer reports a semantic backend failure", func(t *testing.T) {
		t.Parallel()
		cfg, service := testServiceAuth(t)
		var logs bytes.Buffer
		handler, err := NewHandler(slog.New(slog.NewJSONHandler(&logs, nil)), cfg.TrustedIssuers, &failingMediaBridge{}, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(`{"sdp":"offer","service":`+service+`}`))
		req.Header.Set("X-Request-ID", "client-id-1")
		handler.ServeHTTP(w, req)
		// The body keeps the cause out; the log has it under the client's ID.
		assertErrorResponse(t, w, http.StatusInternalServerError, voiceapi.CodeVoiceOfferFailed, "offer failed")
		if got := w.Header().Get("X-Request-ID"); got != "client-id-1" {
			t.Fatalf("%s = %q, want client-id-1", "X-Request-ID", got)
		}
		var entry struct{ Level, Msg, RID, Err string }
		if err := json.Unmarshal(logs.Bytes(), &entry, json.MatchCaseInsensitiveNames(true)); err != nil {
			t.Fatalf("log %q: %v", logs.String(), err)
		}
		if entry.Level != "ERROR" || entry.RID != "client-id-1" || entry.Err != "offer failed: ice gathering timed out" {
			t.Fatalf("log entry = %+v", entry)
		}
	})

	t.Run("offer rejects untrusted service", func(t *testing.T) {
		t.Parallel()
		cfg := configFile{}
		var logs bytes.Buffer
		handler, err := NewHandler(slog.New(slog.NewJSONHandler(&logs, nil)), cfg.TrustedIssuers, &fakeMediaBridge{}, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		body := `{"sdp":"offer","service":{"kind":"example","instanceID":"home","baseURL":"https://service.example.com","token":"dummy"}}`
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(body))
		req.Header.Set("X-Request-ID", "client-id-3")
		handler.ServeHTTP(w, req)
		// The verification error stays in the log, under the client's ID.
		assertErrorResponse(t, w, http.StatusUnauthorized, voiceapi.CodeUnauthorized, "service token not accepted")
		var entry struct{ Level, Msg, RID, Err string }
		if err := json.Unmarshal(logs.Bytes(), &entry, json.MatchCaseInsensitiveNames(true)); err != nil {
			t.Fatalf("log %q: %v", logs.String(), err)
		}
		if entry.Level != "WARN" || entry.RID != "client-id-3" || entry.Err != "service token not accepted: no trusted issuer configured for service" {
			t.Fatalf("log entry = %+v", entry)
		}
	})
	t.Run("offer rejects token without voice capability", func(t *testing.T) {
		t.Parallel()
		cfg, service := testServiceAuth(t, "other")
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeMediaBridge{}, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(`{"sdp":"offer","service":`+service+`}`))
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusUnauthorized, voiceapi.CodeUnauthorized, "service token not accepted")
	})
}

func TestNewEmbeddedHandler(t *testing.T) {
	t.Parallel()
	t.Run("offer accepts sdp without service authorization", func(t *testing.T) {
		t.Parallel()
		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return &fakeMediaBridge{} }, nil, nil)
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(`{"sdp":"offer"}`))
		handler.ServeHTTP(w, req)
		if w.Code != http.StatusOK {
			t.Fatalf("status = %d, want 200", w.Code)
		}
		var resp OfferResp
		if err := json.UnmarshalRead(w.Body, &resp); err != nil {
			t.Fatal(err)
		}
		if resp.SDP != "answer-sdp" || resp.SessionID != "session-1" {
			t.Fatalf("resp = %+v, want answer-sdp/session-1", resp)
		}
	})

	t.Run("diagnostics returns structured issue", func(t *testing.T) {
		t.Parallel()
		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return &fakeMediaBridge{} }, nil, nil)
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/session-1/diagnostics", strings.NewReader(`{"client":{"iceConnectionState":"failed"}}`))
		handler.ServeHTTP(w, req)
		if w.Code != http.StatusOK {
			t.Fatalf("status = %d, want 200", w.Code)
		}
		var resp voicev2.VoiceRTCDiagnosticsResp
		if err := json.UnmarshalRead(w.Body, &resp); err != nil {
			t.Fatal(err)
		}
		if resp.SessionID != "session-1" || resp.Issue != voicev2.VoiceRTCConnectivityIssueUDPUnreachable {
			t.Fatalf("resp = %+v, want session-1 UDP issue", resp)
		}
		if resp.Client.ICEConnectionState != "failed" {
			t.Fatalf("client diagnostics = %+v, want ICE failed", resp.Client)
		}
	})

	t.Run("diagnostics reports unavailable bridge", func(t *testing.T) {
		t.Parallel()
		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return nil }, nil, nil)
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/session-1/diagnostics", strings.NewReader(`{}`))
		handler.ServeHTTP(w, req)
		if w.Code != http.StatusOK {
			t.Fatalf("status = %d, want 200", w.Code)
		}
		var resp voicev2.VoiceRTCDiagnosticsResp
		if err := json.UnmarshalRead(w.Body, &resp); err != nil {
			t.Fatal(err)
		}
		if resp.Issue != voicev2.VoiceRTCConnectivityIssueVoiceBridgeUnavailable || resp.Side != voicev2.VoiceRTCConnectivitySideServer {
			t.Fatalf("resp = %+v, want unavailable bridge", resp)
		}
	})

	t.Run("close reports unavailable bridge", func(t *testing.T) {
		t.Parallel()

		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return nil }, nil, nil)
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/session-1", http.NoBody)
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusServiceUnavailable, voiceapi.CodeVoiceBridgeUnavailable, "voice bridge unavailable")
	})

	t.Run("health is standalone only", func(t *testing.T) {
		t.Parallel()
		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return &fakeMediaBridge{} }, nil, nil)
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/health", http.NoBody)
		handler.ServeHTTP(w, req)
		if w.Code != http.StatusNotFound {
			t.Fatalf("status = %d, want 404", w.Code)
		}
	})
}

// testServiceAuth returns a config with a trusted issuer and a matching service
// authorization JSON fragment for offer requests.
func testServiceAuth(t *testing.T, capabilities ...string) (cfg configFile, service string) {
	if len(capabilities) == 0 {
		capabilities = []string{"voice.session"}
	}
	publicKey, privateKey, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	token, err := gomode.IssueServiceScopedToken(&gomode.ScopedTokenClaims{
		ServiceKind:       "example",
		ServiceInstanceID: "home",
		BackendOrigin:     "https://service.example.com",
		Subject:           "user-1",
		Capabilities:      capabilities,
		Audience:          gomode.ScopedTokenAudience,
		Expiry:            apidto.FromTime(time.Now().Add(time.Hour)),
	}, privateKey)
	if err != nil {
		t.Fatal(err)
	}
	encodedPublicKey, err := gomode.EncodeServiceSigningPublicKey(publicKey)
	if err != nil {
		t.Fatal(err)
	}
	cfg = configFile{}
	cfg.TrustedIssuers = []TrustedIssuerConfig{{
		Service:   "example",
		Issuer:    "https://service.example.com",
		PublicKey: encodedPublicKey,
	}}
	service = `{"kind":"example","instanceID":"home","baseURL":"https://service.example.com","token":"` + token + `"}`
	return cfg, service
}

func assertErrorResponse(t *testing.T, w *httptest.ResponseRecorder, status int, code voiceapi.ErrorCode, message string) {
	if w.Code != status {
		t.Fatalf("status = %d, want %d", w.Code, status)
	}
	if got := w.Header().Get("Content-Type"); got != "application/json" {
		t.Fatalf("Content-Type = %q, want application/json", got)
	}
	var resp voiceapi.ErrorResponse
	if err := json.UnmarshalRead(w.Body, &resp); err != nil {
		t.Fatal(err)
	}
	if resp.Error.Code != code {
		t.Fatalf("error.code = %q, want %q", resp.Error.Code, code)
	}
	if resp.Error.Message != message {
		t.Fatalf("error.message = %q, want %q", resp.Error.Message, message)
	}
	if rid := w.Header().Get("X-Request-ID"); rid == "" || resp.Error.RequestID != rid {
		t.Fatalf("error.request_id = %q, want the %s response header %q", resp.Error.RequestID, "X-Request-ID", rid)
	}
}

func newTestPublicKey(t *testing.T) string {
	publicKey, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	encoded, err := gomode.EncodeServiceSigningPublicKey(publicKey)
	if err != nil {
		t.Fatal(err)
	}
	return encoded
}

// choiceBridge exercises HTTP selection independently of model providers.
type choiceBridge struct {
	fakeMediaBridge

	rtcChoice  string
	textChoice string
	session    SessionStart
	choices    *voicev3.VoiceChoicesResp
	stun       []string
}

func (b *choiceBridge) STUNServers() []string {
	return b.stun
}

func (b *choiceBridge) VoiceChoices() voicev3.VoiceChoicesResp {
	if b.choices != nil {
		return *b.choices
	}
	return voicev3.VoiceChoicesResp{Choices: []voicev3.VoiceChoice{
		{ID: "live", Label: "Live", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}, Voices: []voicev3.Voice{{Name: "Kore"}, {Name: "Orus"}}},
		{ID: "remote", Label: "Remote", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText, voicev3.VoiceTransportWebRTC}},
	}, Defaults: []voicev3.VoiceChoiceDefault{
		{Transport: voicev3.VoiceTransportText, ID: "remote"},
		{Transport: voicev3.VoiceTransportWebRTC, ID: "live"},
	}}
}
func (b *choiceBridge) HandleChoiceOffer(ctx context.Context, sdp, id string) (sdpAnswer, sessionID string, err error) {
	b.rtcChoice = id
	return b.HandleOffer(ctx, sdp)
}
func (b *choiceBridge) ServeTextSession(ctx context.Context, w http.ResponseWriter, r *http.Request) error {
	return b.ServeTextChoice(ctx, w, r, "")
}
func (b *choiceBridge) ServeTextChoice(_ context.Context, w http.ResponseWriter, _ *http.Request, id string) error {
	b.textChoice = id
	w.WriteHeader(http.StatusNoContent)
	return nil
}
func (b *choiceBridge) ServeSession(_ context.Context, w http.ResponseWriter, _ *http.Request, start SessionStart) error {
	b.session = start
	w.WriteHeader(http.StatusNoContent)
	return nil
}

func TestEmbeddedRoutes(t *testing.T) {
	t.Parallel()
	handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return &fakeMediaBridge{} }, nil, nil)
	// ServeMux answers an unregistered pattern with this body; every gateway
	// handler writes its own error.
	const unmatched = "404 page not found\n"
	ticketAuth := map[voiceapi.ProtocolVersion][]string{}
	for rt := range EmbeddedRoutes() {
		method, path, ok := strings.Cut(rt.Pattern, " ")
		if !ok || !strings.HasPrefix(path, "/api/voicegateway/"+rt.Version.String()+"/voice/") {
			t.Fatalf("pattern %q does not belong to %s", rt.Pattern, rt.Version)
		}
		if rt.TicketAuth {
			ticketAuth[rt.Version] = append(ticketAuth[rt.Version], rt.Pattern)
		}
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), method, strings.ReplaceAll(path, "{sessionID}", "s"), http.NoBody))
		if w.Body.String() == unmatched {
			t.Errorf("%s is not served", rt.Pattern)
		}
	}
	for _, v := range voiceapi.ProtocolVersions() {
		want := []string{"GET /api/voicegateway/" + v.String() + "/voice/session/browser"}
		if v == voiceapi.ProtocolV2 {
			want = []string{"GET /api/voicegateway/v2/voice/text/browser"}
		}
		if !slices.Equal(ticketAuth[v], want) {
			t.Errorf("%s ticket routes = %q, want %q", v, ticketAuth[v], want)
		}
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/"+v.String()+"/voice/health", http.NoBody))
		if w.Body.String() != unmatched {
			t.Errorf("embedded %s health is served", v)
		}
	}
}

func TestVoiceChoices(t *testing.T) {
	t.Parallel()
	t.Run("projects speech modes onto exposed transports", func(t *testing.T) {
		t.Parallel()
		all := []voicev3.SpeechConfig{
			{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway},
			{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
			{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway},
			{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient},
		}
		for _, tc := range []struct {
			name        string
			media, text bool
			transports  []voicev3.VoiceTransport
			modes       []voicev3.SpeechConfig
		}{
			{name: "RTC only", media: true,
				transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC},
				modes: []voicev3.SpeechConfig{
					{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway},
					{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
					{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway},
				}},
			{name: "text only", text: true,
				transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText},
				modes:      []voicev3.SpeechConfig{{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient}}},
			{name: "RTC and text", media: true, text: true,
				transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText, voicev3.VoiceTransportWebRTC},
				modes: []voicev3.SpeechConfig{
					{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway},
					{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
					{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway},
					{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient},
				}},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				catalog := voicev3.VoiceChoicesResp{Choices: []voicev3.VoiceChoice{{ID: "stack", Label: "Stack", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText, voicev3.VoiceTransportWebRTC}, SpeechModes: slices.Clone(all), Composable: true}}, RecognitionModels: []voicev3.RecognitionModel{{ID: "asr", Label: "Recognition"}}, SynthesisModels: []voicev3.SynthesisModel{{ID: "tts", Label: "Speech"}}}
				stun := []string{"stun:stun.example:3478"}
				b := &choiceBridge{choices: &catalog, stun: stun}
				var media MediaBridge
				if tc.media {
					media = b
				}
				var text TextSessionServer
				if tc.text {
					text = b
				}
				h := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return media }, nil, text)
				w := httptest.NewRecorder()
				h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v3/voice/choices", http.NoBody))
				var got voicev3.VoiceChoicesResp
				if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil {
					t.Fatal(err)
				}
				if w.Code != http.StatusOK || len(got.Choices) != 1 || !slices.Equal(got.Choices[0].Transports, tc.transports) || !slices.Equal(got.Choices[0].SpeechModes, tc.modes) {
					t.Fatalf("projected choices: %d %+v, want transports %v and modes %+v", w.Code, got.Choices, tc.transports, tc.modes)
				}
				if !got.Choices[0].Composable {
					t.Fatal("HTTP projection lost composition support")
				}
				if tc.media {
					if !reflect.DeepEqual(got.RecognitionModels, catalog.RecognitionModels) || !reflect.DeepEqual(got.SynthesisModels, catalog.SynthesisModels) {
						t.Fatal("HTTP projection lost speech catalogs")
					}
				} else if len(got.RecognitionModels) != 0 || len(got.SynthesisModels) != 0 {
					t.Fatal("text-only handler advertised gateway speech models")
				}
				// v2 clients configure the media bridge's STUN servers.
				w = httptest.NewRecorder()
				h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/choices", http.NoBody))
				var v2 voicev2.VoiceChoicesResp
				if err := json.Unmarshal(w.Body.Bytes(), &v2); err != nil {
					t.Fatal(err)
				}
				wantSTUN := stun
				if !tc.media {
					wantSTUN = nil
				}
				if w.Code != http.StatusOK || len(v2.Choices) != 1 || !slices.Equal(v2.STUNServers, wantSTUN) {
					t.Fatalf("v2 choices: %d %s, want STUN servers %q", w.Code, w.Body.Bytes(), wantSTUN)
				}
				if !slices.Equal(catalog.Choices[0].SpeechModes, all) {
					t.Fatal("HTTP projection mutated the shared source catalog")
				}
			})
		}
	})
	t.Run("v2 omits provider media", func(t *testing.T) {
		t.Parallel()
		catalog := voicev3.VoiceChoicesResp{
			Choices: []voicev3.VoiceChoice{
				{ID: "direct", Label: "Direct", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}, Media: voicev3.PeerRemoteProvider},
				{ID: "relayed", Label: "Relayed", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}, Media: voicev3.PeerRemoteGateway},
			},
			Defaults: []voicev3.VoiceChoiceDefault{{Transport: voicev3.VoiceTransportWebRTC, ID: "direct"}},
		}
		b := &choiceBridge{choices: &catalog}
		h := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return b }, nil, nil)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v3/voice/choices", http.NoBody))
		var v3 voicev3.VoiceChoicesResp
		if err := json.Unmarshal(w.Body.Bytes(), &v3); err != nil {
			t.Fatal(err)
		}
		if len(v3.Choices) != 2 || v3.Choices[0].Media != voicev3.PeerRemoteProvider || v3.DefaultChoiceID(voicev3.VoiceTransportWebRTC) != "direct" {
			t.Fatalf("v3 choices = %s", w.Body.Bytes())
		}
		w = httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/choices", http.NoBody))
		var v2 voicev2.VoiceChoicesResp
		if err := json.Unmarshal(w.Body.Bytes(), &v2); err != nil {
			t.Fatal(err)
		}
		if len(v2.Choices) != 1 || v2.Choices[0].ID != "relayed" || v2.DefaultChoiceID(voicev2.VoiceTransportWebRTC) != "relayed" {
			t.Fatalf("v2 choices = %s, want the gateway media choice alone", w.Body.Bytes())
		}
	})
	t.Run("preserves pipeline order", func(t *testing.T) {
		t.Parallel()
		catalog := voicev3.VoiceChoicesResp{
			Choices: []voicev3.VoiceChoice{
				{ID: "live", Label: "Realtime", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}, Voices: []voicev3.Voice{{Name: "Kore"}}, SpeechModes: []voicev3.SpeechConfig{{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway}}},
				{ID: "chat", Label: "Chat", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText}, SpeechModes: []voicev3.SpeechConfig{{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient}}},
				{ID: "stack", Label: "Local stack", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText, voicev3.VoiceTransportWebRTC}, SpeechModes: []voicev3.SpeechConfig{
					{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway},
					{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
					{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway},
					{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient},
				}},
			},
			Defaults: []voicev3.VoiceChoiceDefault{
				{Transport: voicev3.VoiceTransportText, ID: "chat"},
				{Transport: voicev3.VoiceTransportWebRTC, ID: "live"},
			},
		}
		b := &choiceBridge{choices: &catalog}
		h := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return b }, b, b)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v3/voice/choices", http.NoBody))
		var got voicev3.VoiceChoicesResp
		if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil {
			t.Fatal(err)
		}
		if w.Code != http.StatusOK || !reflect.DeepEqual(got, catalog) {
			t.Fatalf("catalog: %d %+v, want %+v", w.Code, got, catalog)
		}
	})
	b := &choiceBridge{}
	cfg, service := testServiceAuth(t)
	h, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, b, b, b)
	if err != nil {
		t.Fatal(err)
	}
	request := func(method, path, body string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), method, path, strings.NewReader(body)))
		return w
	}
	w := request("GET", "/api/voicegateway/v3/voice/choices", "")
	var choices voicev3.VoiceChoicesResp
	if err := json.Unmarshal(w.Body.Bytes(), &choices); err != nil {
		t.Fatal(err)
	}
	if w.Code != 200 || len(choices.Choices) != 2 || choices.DefaultChoiceID(voicev3.VoiceTransportWebRTC) != "live" || choices.DefaultChoiceID(voicev3.VoiceTransportText) != "remote" {
		t.Fatalf("choices: %d %s", w.Code, w.Body)
	}
	if ch := choices.Choices[0]; len(ch.Voices) != 2 || ch.Voices[0] != (voicev3.Voice{Name: "Kore"}) {
		t.Fatalf("audio metadata lost in HTTP composition: %+v", ch)
	}
	if ch := choices.Choices[1]; len(ch.Voices) != 0 {
		t.Fatalf("unexpected local voice metadata: %+v", ch)
	}
	for _, tc := range []struct {
		id     string
		status int
	}{{"", 200}, {"remote", 200}, {"missing", 400}} {
		w := request("POST", "/api/voicegateway/v2/voice/rtc/offer", `{"sdp":"offer","choiceID":"`+tc.id+`","service":`+service+`}`)
		if w.Code != tc.status {
			t.Fatalf("offer %q: %d %s", tc.id, w.Code, w.Body)
		}
		if tc.status == 200 {
			want := tc.id
			if want == "" {
				want = "live"
			}
			if b.rtcChoice != want {
				t.Fatalf("routed %q to %q", tc.id, b.rtcChoice)
			}
		}
	}
	// Each transport defaults to its own choice.
	for _, tc := range []struct {
		transport voicev3.VoiceTransport
		id        string
		status    int
	}{
		{voicev3.VoiceTransportText, "", 200}, {voicev3.VoiceTransportText, "remote", 200}, {voicev3.VoiceTransportText, "live", 400}, {voicev3.VoiceTransportText, "missing", 400},
		{voicev3.VoiceTransportWebRTC, "", 200}, {voicev3.VoiceTransportWebRTC, "live", 200}, {voicev3.VoiceTransportWebRTC, "missing", 400},
	} {
		w := request("POST", "/api/voicegateway/v3/voice/session/ticket", `{"transport":"`+string(tc.transport)+`","choiceID":"`+tc.id+`","service":`+service+`}`)
		if w.Code != tc.status {
			t.Fatalf("%s ticket %q: %d %s", tc.transport, tc.id, w.Code, w.Body)
		}
	}
	w = request("POST", "/api/voicegateway/v3/voice/session/ticket", `{"transport":"webrtc","service":`+service+`}`)
	if w.Code != 200 {
		t.Fatalf("ticket: %d %s", w.Code, w.Body)
	}
	var ticket voicev3.VoiceSessionTicketResp
	if err := json.Unmarshal(w.Body.Bytes(), &ticket); err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v3/voice/session/browser?choiceID=remote&transport=text", http.NoBody)
	r.Header.Set("Sec-WebSocket-Protocol", "gomode.session.v3, gomode.ticket."+ticket.Ticket)
	w = httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != 204 || b.session.ChoiceID != "live" || b.session.Transport != voicev3.VoiceTransportWebRTC {
		t.Fatalf("bound ticket: %d session %+v", w.Code, b.session)
	}
	// Native selection retains the authenticated handshake and rejects unsupported transports.
	var auth voicev3.ServiceAuthorization
	if err := json.Unmarshal([]byte(service), &auth); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		id     string
		status int
	}{{"remote", 204}, {"live", 400}, {"missing", 400}} {
		r := httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/text?choiceID="+tc.id, http.NoBody)
		r.Header.Set("Authorization", "Bearer "+auth.Token)
		r.Header.Set("X-Service-Kind", auth.Kind)
		r.Header.Set("X-Service-Origin", auth.BaseURL)
		r.Header.Set("X-Service-Instance", auth.InstanceID)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != tc.status {
			t.Fatalf("native %q: %d %s", tc.id, w.Code, w.Body)
		}
	}
}

func TestNativeSession(t *testing.T) {
	t.Parallel()
	const path = "/api/voicegateway/v3/voice/session"
	publicKey, privateKey, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	encodedPublicKey, err := gomode.EncodeServiceSigningPublicKey(publicKey)
	if err != nil {
		t.Fatal(err)
	}
	issuers := []TrustedIssuerConfig{{Service: "example", Issuer: "https://service.example.com", PublicKey: encodedPublicKey}}
	authorization := func(subject string, capabilities ...string) *voicev3.ServiceAuthorization {
		token, err := gomode.IssueServiceScopedToken(&gomode.ScopedTokenClaims{
			ServiceKind:       "example",
			ServiceInstanceID: "home",
			BackendOrigin:     "https://service.example.com",
			Subject:           subject,
			Capabilities:      capabilities,
			Audience:          gomode.ScopedTokenAudience,
			Expiry:            apidto.FromTime(time.Now().Add(time.Hour)),
		}, privateKey)
		if err != nil {
			t.Fatal(err)
		}
		return &voicev3.ServiceAuthorization{Kind: "example", InstanceID: "home", BaseURL: "https://service.example.com", Token: token}
	}
	auth := authorization("user-1", "voice.session")
	otherAuth := authorization("user-2", "voice.session")
	noCapabilityAuth := authorization("user-1", "voice.read")
	// request upgrades to path with query, the session subprotocol, and the
	// service headers of a.
	request := func(t *testing.T, h http.Handler, query string, a *voicev3.ServiceAuthorization) *httptest.ResponseRecorder {
		r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, path+query, http.NoBody)
		r.Header.Set("Sec-WebSocket-Protocol", "gomode.session.v3")
		if a != nil {
			r.Header.Set("Authorization", "Bearer "+a.Token)
			r.Header.Set("X-Service-Kind", a.Kind)
			r.Header.Set("X-Service-Instance", a.InstanceID)
			r.Header.Set("X-Service-Origin", a.BaseURL)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w
	}
	standalone := func(t *testing.T) (http.Handler, *choiceBridge) {
		b := &choiceBridge{}
		h, err := NewHandler(testlog.New(t), issuers, b, b, b)
		if err != nil {
			t.Fatal(err)
		}
		return h, b
	}
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		t.Run("binds the transport, its choice and the service owner", func(t *testing.T) {
			t.Parallel()
			h, b := standalone(t)
			for _, tc := range []struct {
				query     string
				choice    string
				transport voicev3.VoiceTransport
			}{
				{"?transport=webrtc", "live", voicev3.VoiceTransportWebRTC},
				{"?transport=text", "remote", voicev3.VoiceTransportText},
				{"?transport=webrtc&choiceID=remote", "remote", voicev3.VoiceTransportWebRTC},
			} {
				if w := request(t, h, tc.query, auth); w.Code != http.StatusNoContent {
					t.Fatalf("%s: %d %s", tc.query, w.Code, w.Body)
				}
				if b.session.ChoiceID != tc.choice || b.session.Transport != tc.transport || b.session.Owner == "" {
					t.Fatalf("%s: session %+v, want choice %q on %s with an owner", tc.query, b.session, tc.choice, tc.transport)
				}
			}
			owner := b.session.Owner
			if w := request(t, h, "?transport=webrtc", otherAuth); w.Code != http.StatusNoContent {
				t.Fatalf("other subject: %d %s", w.Code, w.Body)
			}
			if b.session.Owner == owner {
				t.Fatal("two subjects share a session owner")
			}
		})
		t.Run("embedded hosts authenticate the upgrade", func(t *testing.T) {
			t.Parallel()
			b := &choiceBridge{}
			h := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return b }, b, b)
			if w := request(t, h, "?transport=webrtc", nil); w.Code != http.StatusNoContent {
				t.Fatalf("%d %s", w.Code, w.Body)
			}
			if b.session != (SessionStart{ChoiceID: "live", Transport: voicev3.VoiceTransportWebRTC}) {
				t.Fatalf("session %+v", b.session)
			}
		})
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		h, _ := standalone(t)
		forged := *auth
		forged.InstanceID = "work"
		for _, tc := range []struct {
			name    string
			query   string
			auth    *voicev3.ServiceAuthorization
			status  int
			code    voiceapi.ErrorCode
			message string
		}{
			{"no service headers", "?transport=webrtc", nil, http.StatusUnauthorized, voiceapi.CodeUnauthorized, "bearer token required"},
			{"another service instance", "?transport=webrtc", &forged, http.StatusUnauthorized, voiceapi.CodeUnauthorized, "service token not accepted"},
			{"a token without voice.session", "?transport=webrtc", noCapabilityAuth, http.StatusUnauthorized, voiceapi.CodeUnauthorized, "service token not accepted"},
			{"no transport", "", auth, http.StatusBadRequest, voiceapi.CodeBadRequest, "transport is required"},
			{"a choice without the transport", "?transport=text&choiceID=live", auth, http.StatusBadRequest, voiceapi.CodeBadRequest, "voice choice does not support the requested transport"},
			{"an unknown choice", "?transport=webrtc&choiceID=missing", auth, http.StatusBadRequest, voiceapi.CodeBadRequest, "unknown voice choice"},
		} {
			assertErrorResponse(t, request(t, h, tc.query, tc.auth), tc.status, tc.code, tc.message)
		}
		t.Run("requires the session subprotocol", func(t *testing.T) {
			t.Parallel()
			r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, path+"?transport=webrtc", http.NoBody)
			r.Header.Set("Sec-WebSocket-Protocol", "gomode.session.v2")
			r.Header.Set("Authorization", "Bearer "+auth.Token)
			w := httptest.NewRecorder()
			h.ServeHTTP(w, r)
			assertErrorResponse(t, w, http.StatusBadRequest, voiceapi.CodeBadRequest, "the gomode.session.v3 subprotocol is required")
		})
		t.Run("unavailable without a session server", func(t *testing.T) {
			t.Parallel()
			b := &choiceBridge{}
			h, err := NewHandler(testlog.New(t), issuers, b, nil, b)
			if err != nil {
				t.Fatal(err)
			}
			assertErrorResponse(t, request(t, h, "?transport=webrtc", auth), http.StatusServiceUnavailable, voiceapi.CodeVoiceBridgeUnavailable, "voice sessions unavailable")
		})
		t.Run("is v3 only", func(t *testing.T) {
			t.Parallel()
			w := httptest.NewRecorder()
			h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v2/voice/session", http.NoBody))
			if w.Code != http.StatusNotFound {
				t.Fatalf("v2 native session: %d", w.Code)
			}
		})
	})
}

func TestEmbeddedChoiceCapabilities(t *testing.T) {
	t.Parallel()
	t.Run("named text server without media", func(t *testing.T) {
		t.Parallel()
		text := &choiceBridge{}
		h := NewEmbeddedHandler(testlog.New(t), nil, nil, text)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v3/voice/choices", http.NoBody))
		var choices voicev3.VoiceChoicesResp
		if err := json.Unmarshal(w.Body.Bytes(), &choices); err != nil {
			t.Fatal(err)
		}
		if choices.DefaultChoiceID(voicev3.VoiceTransportText) != "remote" || len(choices.Choices) != 1 || len(choices.Choices[0].Transports) != 1 || choices.Choices[0].Transports[0] != voicev3.VoiceTransportText {
			t.Fatalf("text-only choices: %+v", choices)
		}
		if ch := choices.Choices[0]; len(ch.Voices) != 0 {
			t.Fatalf("unexpected text-only voice metadata: %+v", ch)
		}
		w = httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/text", http.NoBody))
		if w.Code != http.StatusNoContent || text.textChoice != "remote" {
			t.Fatalf("text-only default: %d %q", w.Code, text.textChoice)
		}
	})
	for _, tc := range []struct {
		name         string
		media        bool
		singleMedia  bool
		text         bool
		mediaDefault string
		textDefault  string
	}{
		{name: "media choices without text server", media: true, mediaDefault: "live"},
		{name: "media choices with default-only text server", media: true, text: true, mediaDefault: "live", textDefault: "live"},
		{name: "default-only text server", text: true, textDefault: "default"},
		{name: "single media with default-only text server", media: true, singleMedia: true, text: true, mediaDefault: "default", textDefault: "default"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			var media MediaBridgeProvider
			if tc.media {
				media = func() MediaBridge {
					if tc.singleMedia {
						return &fakeMediaBridge{}
					}
					return &choiceBridge{}
				}
			}
			calls := 0
			var sessions SessionServer
			var text TextSessionServer
			if tc.text {
				server := sessionServerFunc(func(_ context.Context, w http.ResponseWriter, _ *http.Request, _ SessionStart) error {
					calls++
					w.WriteHeader(http.StatusNoContent)
					return nil
				})
				sessions, text = server, server
			}
			h := NewEmbeddedHandler(testlog.New(t), media, sessions, text)
			w := httptest.NewRecorder()
			h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v3/voice/choices", http.NoBody))
			var choices voicev3.VoiceChoicesResp
			if err := json.Unmarshal(w.Body.Bytes(), &choices); err != nil {
				t.Fatal(err)
			}
			if choices.DefaultChoiceID(voicev3.VoiceTransportText) != tc.textDefault || choices.DefaultChoiceID(voicev3.VoiceTransportWebRTC) != tc.mediaDefault {
				t.Fatalf("defaults %+v", choices.Defaults)
			}
			for _, ch := range choices.Choices {
				supportsText := false
				for _, transport := range ch.Transports {
					if transport == voicev3.VoiceTransportText {
						supportsText = true
					}
				}
				want := tc.text && ch.ID == tc.textDefault
				if supportsText != want {
					t.Errorf("choice %s text = %v, want %v", ch.ID, supportsText, want)
				}
			}
			for _, id := range []string{"", "remote"} {
				w := httptest.NewRecorder()
				h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/text?choiceID="+id, http.NoBody))
				if tc.text && id == "" {
					if w.Code != http.StatusNoContent {
						t.Fatalf("default text: %d %s", w.Code, w.Body)
					}
				} else if w.Code < 400 {
					t.Fatalf("unsupported text choice %q accepted", id)
				}
			}
			wantCalls := 0
			if tc.text {
				wantCalls = 1
			}
			if calls != wantCalls {
				t.Fatalf("legacy text called %d times, want %d", calls, wantCalls)
			}
			if tc.text && tc.media {
				w := httptest.NewRecorder()
				h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "POST", "/api/voicegateway/v3/voice/session/ticket", strings.NewReader(`{"transport":"text","choiceID":"remote"}`)))
				if w.Code != http.StatusBadRequest {
					t.Fatalf("unroutable text ticket: %d %s", w.Code, w.Body)
				}
			}
		})
	}
}

func TestVoiceGatewayInfo(t *testing.T) {
	t.Parallel()
	// Embedded and standalone gateways both serve it, even without a voice transport.
	cfg, _ := testServiceAuth(t)
	standalone, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	for name, h := range map[string]http.Handler{
		"embedded":   NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return nil }, nil, nil),
		"standalone": standalone,
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			w := httptest.NewRecorder()
			h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v3/voice/info", http.NoBody))
			var got voicev3.VoiceGatewayInfoResp
			if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil {
				t.Fatal(err)
			}
			if w.Code != http.StatusOK || got.Version == "" || got.Version != buildVersion() {
				t.Fatalf("info: %d %+v, want version %q", w.Code, got, buildVersion())
			}
			if cc := w.Header().Get("Cache-Control"); cc != "no-store" {
				t.Fatalf("Cache-Control = %q, want no-store", cc)
			}
		})
	}
}

func TestVoiceMetadataNegotiation(t *testing.T) {
	t.Parallel()
	h := NewEmbeddedHandler(testlog.New(t), nil, nil, nil)
	for _, version := range voiceapi.ProtocolVersions() {
		for _, route := range []string{"choices", "info"} {
			path := "/api/voicegateway/" + version.String() + "/voice/" + route
			r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, path, http.NoBody)
			r.Header.Set("Accept", "text/plain")
			w := httptest.NewRecorder()
			h.ServeHTTP(w, r)
			assertErrorResponse(t, w, http.StatusNotAcceptable, voiceapi.CodeBadRequest, "no acceptable response media type; this route serves application/json")
			if got := w.Header().Get("Vary"); got != "Accept" {
				t.Errorf("%s Vary = %q, want Accept", path, got)
			}
			r.Header.Set("Accept", "application/*")
			w = httptest.NewRecorder()
			h.ServeHTTP(w, r)
			if w.Code != http.StatusOK || w.Header().Get("Vary") != "Accept" {
				t.Errorf("%s status = %d and Vary = %q, want 200 and Accept", path, w.Code, w.Header().Get("Vary"))
			}
		}
	}
}

func TestModuleVersion(t *testing.T) {
	t.Parallel()
	const path = "github.com/gomodedev/gomode"
	for _, tc := range []struct {
		name string
		info debug.BuildInfo
		want string
	}{
		{"standalone", debug.BuildInfo{Main: debug.Module{Path: path, Version: "v0.7.1"}}, "v0.7.1"},
		{"embedded", debug.BuildInfo{Main: debug.Module{Path: "example.com/host", Version: "v1.2.3"}, Deps: []*debug.Module{{Path: path, Version: "v0.7.0"}}}, "v0.7.0"},
		{"replaced", debug.BuildInfo{Main: debug.Module{Path: "example.com/host"}, Deps: []*debug.Module{{Path: path, Version: "v0.7.0", Replace: &debug.Module{Path: "../gomode"}}}}, ""},
		{"absent", debug.BuildInfo{Main: debug.Module{Path: "example.com/host", Version: "v1.2.3"}}, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			if got := moduleVersion(&tc.info); got != tc.want {
				t.Fatalf("moduleVersion = %q, want %q", got, tc.want)
			}
		})
	}
}
