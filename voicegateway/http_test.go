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
		_, err := NewHandler(testlog.New(t), []TrustedIssuerConfig{{Service: "example", Issuer: "https://service.example.com", PublicKey: "invalid"}}, nil, nil)
		if err == nil || !strings.Contains(err.Error(), "trusted_issuers[0].public_key") {
			t.Fatalf("invalid handler issuer = %v", err)
		}
	})
	t.Run("standalone session operations require bound authorization", func(t *testing.T) {
		t.Parallel()
		cfg, serviceJSON := testServiceAuth(t)
		var logs bytes.Buffer
		handler, err := NewHandler(slog.New(slog.NewJSONHandler(&logs, nil)), cfg.TrustedIssuers, &fakeMediaBridge{}, nil)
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil)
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
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v2/voice/health", http.NoBody)
		cfg := configFile{}
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil)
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil)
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil)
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil)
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, bridge, nil)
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeMediaBridge{}, nil)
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
		handler, err := NewHandler(slog.New(slog.NewJSONHandler(&logs, nil)), cfg.TrustedIssuers, &failingMediaBridge{}, nil)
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
		handler, err := NewHandler(slog.New(slog.NewJSONHandler(&logs, nil)), cfg.TrustedIssuers, &fakeMediaBridge{}, nil)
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeMediaBridge{}, nil)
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
		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return &fakeMediaBridge{} }, nil)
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
		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return &fakeMediaBridge{} }, nil)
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
		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return nil }, nil)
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

		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return nil }, nil)
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/session-1", http.NoBody)
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusServiceUnavailable, voiceapi.CodeVoiceBridgeUnavailable, "voice bridge unavailable")
	})

	t.Run("health is standalone only", func(t *testing.T) {
		t.Parallel()
		handler := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return &fakeMediaBridge{} }, nil)
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v2/voice/health", http.NoBody)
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
	choices    *voicev2.VoiceChoicesResp
}

func (b *choiceBridge) VoiceChoices() voicev2.VoiceChoicesResp {
	if b.choices != nil {
		return *b.choices
	}
	return voicev2.VoiceChoicesResp{Choices: []voicev2.VoiceChoice{
		{ID: "live", Label: "Live", Transports: []voicev2.VoiceTransport{voicev2.VoiceTransportWebRTC}, Voices: []voicev2.Voice{{Name: "Kore"}, {Name: "Orus"}}},
		{ID: "remote", Label: "Remote", Transports: []voicev2.VoiceTransport{voicev2.VoiceTransportText, voicev2.VoiceTransportWebRTC}},
	}, Defaults: []voicev2.VoiceChoiceDefault{
		{Transport: voicev2.VoiceTransportText, ID: "remote"},
		{Transport: voicev2.VoiceTransportWebRTC, ID: "live"},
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

func TestVoiceChoices(t *testing.T) {
	t.Parallel()
	t.Run("projects speech modes onto exposed transports", func(t *testing.T) {
		t.Parallel()
		all := []voicev2.SpeechConfig{
			{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationGateway},
			{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationClient},
			{Input: voicev2.SpeechLocationClient, Output: voicev2.SpeechLocationGateway},
			{Input: voicev2.SpeechLocationClient, Output: voicev2.SpeechLocationClient},
		}
		for _, tc := range []struct {
			name        string
			media, text bool
			transports  []voicev2.VoiceTransport
			modes       []voicev2.SpeechConfig
		}{
			{name: "RTC only", media: true,
				transports: []voicev2.VoiceTransport{voicev2.VoiceTransportWebRTC},
				modes: []voicev2.SpeechConfig{
					{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationGateway},
					{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationClient},
					{Input: voicev2.SpeechLocationClient, Output: voicev2.SpeechLocationGateway},
				}},
			{name: "text only", text: true,
				transports: []voicev2.VoiceTransport{voicev2.VoiceTransportText},
				modes:      []voicev2.SpeechConfig{{Input: voicev2.SpeechLocationClient, Output: voicev2.SpeechLocationClient}}},
			{name: "RTC and text", media: true, text: true,
				transports: []voicev2.VoiceTransport{voicev2.VoiceTransportText, voicev2.VoiceTransportWebRTC},
				modes: []voicev2.SpeechConfig{
					{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationGateway},
					{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationClient},
					{Input: voicev2.SpeechLocationClient, Output: voicev2.SpeechLocationGateway},
					{Input: voicev2.SpeechLocationClient, Output: voicev2.SpeechLocationClient},
				}},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				catalog := voicev2.VoiceChoicesResp{Choices: []voicev2.VoiceChoice{{ID: "stack", Label: "Stack", Transports: []voicev2.VoiceTransport{voicev2.VoiceTransportText, voicev2.VoiceTransportWebRTC}, SpeechModes: slices.Clone(all), Composable: true}}, RecognitionModels: []voicev2.RecognitionModel{{ID: "asr", Label: "Recognition"}}, SynthesisModels: []voicev2.SynthesisModel{{ID: "tts", Label: "Speech"}}, STUNServers: []string{"stun:stun.example:3478"}}
				b := &choiceBridge{choices: &catalog}
				var media MediaBridge
				if tc.media {
					media = b
				}
				var text TextSessionServer
				if tc.text {
					text = b
				}
				h := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return media }, text)
				w := httptest.NewRecorder()
				h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/choices", http.NoBody))
				var got voicev2.VoiceChoicesResp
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
					if !slices.Equal(got.STUNServers, catalog.STUNServers) {
						t.Fatalf("STUN servers = %q, want the media bridge's %q", got.STUNServers, catalog.STUNServers)
					}
				} else if len(got.RecognitionModels) != 0 || len(got.SynthesisModels) != 0 || len(got.STUNServers) != 0 {
					t.Fatal("text-only handler advertised gateway speech models or STUN servers")
				}
				if !slices.Equal(catalog.Choices[0].SpeechModes, all) {
					t.Fatal("HTTP projection mutated the shared source catalog")
				}
			})
		}
	})
	t.Run("preserves pipeline order", func(t *testing.T) {
		t.Parallel()
		catalog := voicev2.VoiceChoicesResp{
			Choices: []voicev2.VoiceChoice{
				{ID: "live", Label: "Realtime", Transports: []voicev2.VoiceTransport{voicev2.VoiceTransportWebRTC}, Voices: []voicev2.Voice{{Name: "Kore"}}, SpeechModes: []voicev2.SpeechConfig{{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationGateway}}},
				{ID: "chat", Label: "Chat", Transports: []voicev2.VoiceTransport{voicev2.VoiceTransportText}, SpeechModes: []voicev2.SpeechConfig{{Input: voicev2.SpeechLocationClient, Output: voicev2.SpeechLocationClient}}},
				{ID: "stack", Label: "Local stack", Transports: []voicev2.VoiceTransport{voicev2.VoiceTransportText, voicev2.VoiceTransportWebRTC}, SpeechModes: []voicev2.SpeechConfig{
					{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationGateway},
					{Input: voicev2.SpeechLocationGateway, Output: voicev2.SpeechLocationClient},
					{Input: voicev2.SpeechLocationClient, Output: voicev2.SpeechLocationGateway},
					{Input: voicev2.SpeechLocationClient, Output: voicev2.SpeechLocationClient},
				}},
			},
			Defaults: []voicev2.VoiceChoiceDefault{
				{Transport: voicev2.VoiceTransportText, ID: "chat"},
				{Transport: voicev2.VoiceTransportWebRTC, ID: "live"},
			},
		}
		b := &choiceBridge{choices: &catalog}
		h := NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return b }, b)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/choices", http.NoBody))
		var got voicev2.VoiceChoicesResp
		if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil {
			t.Fatal(err)
		}
		if w.Code != http.StatusOK || !reflect.DeepEqual(got, catalog) {
			t.Fatalf("catalog: %d %+v, want %+v", w.Code, got, catalog)
		}
	})
	b := &choiceBridge{}
	cfg, service := testServiceAuth(t)
	h, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, b, b)
	if err != nil {
		t.Fatal(err)
	}
	request := func(method, path, body string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), method, path, strings.NewReader(body)))
		return w
	}
	w := request("GET", "/api/voicegateway/v2/voice/choices", "")
	var choices voicev2.VoiceChoicesResp
	if err := json.Unmarshal(w.Body.Bytes(), &choices); err != nil {
		t.Fatal(err)
	}
	if w.Code != 200 || len(choices.Choices) != 2 || choices.DefaultChoiceID(voicev2.VoiceTransportWebRTC) != "live" || choices.DefaultChoiceID(voicev2.VoiceTransportText) != "remote" {
		t.Fatalf("choices: %d %s", w.Code, w.Body)
	}
	if ch := choices.Choices[0]; len(ch.Voices) != 2 || ch.Voices[0] != (voicev2.Voice{Name: "Kore"}) {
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
	// Each family defaults to its own choice.
	for _, tc := range []struct {
		id     string
		status int
	}{{"", 200}, {"remote", 200}, {"live", 400}, {"missing", 400}} {
		w := request("POST", "/api/voicegateway/v2/voice/text/ticket", `{"choiceID":"`+tc.id+`","service":`+service+`}`)
		if w.Code != tc.status {
			t.Fatalf("ticket %q: %d %s", tc.id, w.Code, w.Body)
		}
	}
	w = request("POST", "/api/voicegateway/v2/voice/text/ticket", `{"choiceID":"remote","service":`+service+`}`)
	if w.Code != 200 {
		t.Fatalf("ticket: %d %s", w.Code, w.Body)
	}
	var ticket voicev2.VoiceTextTicketResp
	if err := json.Unmarshal(w.Body.Bytes(), &ticket); err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/text/browser?choiceID=live", http.NoBody)
	r.Header.Set("Sec-WebSocket-Protocol", "gomode.text.v2, gomode.ticket."+ticket.Ticket)
	w = httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != 204 || b.textChoice != "remote" {
		t.Fatalf("bound ticket: %d choice %q", w.Code, b.textChoice)
	}
	// Native selection retains the authenticated handshake and rejects unsupported transports.
	var auth voicev2.ServiceAuthorization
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

func TestEmbeddedChoiceCapabilities(t *testing.T) {
	t.Parallel()
	t.Run("named text server without media", func(t *testing.T) {
		t.Parallel()
		text := &choiceBridge{}
		h := NewEmbeddedHandler(testlog.New(t), nil, text)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/choices", http.NoBody))
		var choices voicev2.VoiceChoicesResp
		if err := json.Unmarshal(w.Body.Bytes(), &choices); err != nil {
			t.Fatal(err)
		}
		if choices.DefaultChoiceID(voicev2.VoiceTransportText) != "remote" || len(choices.Choices) != 1 || len(choices.Choices[0].Transports) != 1 || choices.Choices[0].Transports[0] != voicev2.VoiceTransportText {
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
			var text TextSessionServer
			if tc.text {
				text = textSessionServerFunc(func(_ context.Context, w http.ResponseWriter, _ *http.Request) error {
					calls++
					w.WriteHeader(http.StatusNoContent)
					return nil
				})
			}
			h := NewEmbeddedHandler(testlog.New(t), media, text)
			w := httptest.NewRecorder()
			h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/choices", http.NoBody))
			var choices voicev2.VoiceChoicesResp
			if err := json.Unmarshal(w.Body.Bytes(), &choices); err != nil {
				t.Fatal(err)
			}
			if choices.DefaultChoiceID(voicev2.VoiceTransportText) != tc.textDefault || choices.DefaultChoiceID(voicev2.VoiceTransportWebRTC) != tc.mediaDefault {
				t.Fatalf("defaults %+v", choices.Defaults)
			}
			for _, ch := range choices.Choices {
				supportsText := false
				for _, transport := range ch.Transports {
					if transport == voicev2.VoiceTransportText {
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
				h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "POST", "/api/voicegateway/v2/voice/text/ticket", strings.NewReader(`{"choiceID":"remote"}`)))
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
	standalone, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	for name, h := range map[string]http.Handler{
		"embedded":   NewEmbeddedHandler(testlog.New(t), func() MediaBridge { return nil }, nil),
		"standalone": standalone,
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			w := httptest.NewRecorder()
			h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), "GET", "/api/voicegateway/v2/voice/info", http.NoBody))
			var got voicev2.VoiceGatewayInfoResp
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
