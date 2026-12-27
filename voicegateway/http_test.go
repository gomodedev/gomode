// Tests for the voice gateway API HTTP handlers, their OAuth authorization, and the text session route.

package voicegateway

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/base64"
	"encoding/json/v2"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"runtime/debug"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/maruel/apisdkgen/apidto"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/oauth"
	"github.com/gomodedev/gomode/oauth/oauthverify"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// testCatalog offers a WebRTC choice with voices and a choice that offers
// both transports, each the default of one transport.
func testCatalog() voicev3.VoiceChoicesResp {
	return voicev3.VoiceChoicesResp{Choices: []voicev3.VoiceChoice{
		{ID: "live", Label: "Live", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}, Voices: []voicev3.Voice{{Name: "Kore"}, {Name: "Orus"}}},
		{ID: "remote", Label: "Remote", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText, voicev3.VoiceTransportWebRTC}},
	}, Defaults: []voicev3.VoiceChoiceDefault{
		{Transport: voicev3.VoiceTransportText, ID: "remote"},
		{Transport: voicev3.VoiceTransportWebRTC, ID: "live"},
	}}
}

// fakeServer is a Server without the v2 method sets. It serves choices, or
// testCatalog when nil, and records the session it starts.
type fakeServer struct {
	choices *voicev3.VoiceChoicesResp
	session SessionStart
}

func (s *fakeServer) VoiceChoices() voicev3.VoiceChoicesResp {
	if s.choices != nil {
		return *s.choices
	}
	return testCatalog()
}

func (s *fakeServer) ServeSession(_ context.Context, w http.ResponseWriter, _ *http.Request, start SessionStart) error {
	s.session = start
	w.WriteHeader(http.StatusNoContent)
	return nil
}

// fakeV2Server is a fakeServer that implements every v2 method set and
// records the choice of each v2 session it opens.
type fakeV2Server struct {
	fakeServer

	rtcChoice  string
	textChoice string
	stun       []string
}

func (s *fakeV2Server) HandleChoiceOffer(_ context.Context, _, choiceID string) (sdpAnswer, sessionID string, err error) {
	s.rtcChoice = choiceID
	return "answer-sdp", "session-1", nil
}

func (s *fakeV2Server) Close(string) {}

func (s *fakeV2Server) DiagnoseVoiceRTC(_ context.Context, sessionID string, client *voicev2.VoiceRTCClientDiagnostics) voicev2.VoiceRTCDiagnosticsResp {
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

func (s *fakeV2Server) STUNServers() []string {
	return s.stun
}

func (s *fakeV2Server) ServeTextChoice(_ context.Context, w http.ResponseWriter, _ *http.Request, choiceID string) error {
	s.textChoice = choiceID
	w.WriteHeader(http.StatusNoContent)
	return nil
}

type failingV2Server struct{ fakeV2Server }

func (*failingV2Server) HandleChoiceOffer(context.Context, string, string) (sdpAnswer, sessionID string, err error) {
	return "", "", errors.New("ice gathering timed out")
}

func TestNewHandler(t *testing.T) {
	t.Parallel()
	t.Run("invalid issuer policy", func(t *testing.T) {
		t.Parallel()
		_, err := NewHandler(testlog.New(t), []TrustedIssuerConfig{{Service: "example", Issuer: "https://service.example.com", PublicKey: "invalid"}}, &fakeServer{})
		if err == nil || !strings.Contains(err.Error(), "trusted_issuers[0].public_key") {
			t.Fatalf("invalid handler issuer = %v", err)
		}
	})
	t.Run("standalone session operations require bound authorization", func(t *testing.T) {
		t.Parallel()
		cfg, serviceJSON := testServiceAuth(t)
		var logs bytes.Buffer
		handler, err := NewHandler(slog.New(slog.NewJSONHandler(&logs, nil)), cfg.TrustedIssuers, &fakeV2Server{})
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeServer{})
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeServer{})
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeServer{})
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeServer{})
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeServer{})
		if err != nil {
			t.Fatal(err)
		}
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusServiceUnavailable, voiceapi.CodeVoiceBridgeUnavailable, "voice bridge unavailable")
	})

	t.Run("offer succeeds with trusted service", func(t *testing.T) {
		t.Parallel()
		cfg, service := testServiceAuth(t)
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeV2Server{})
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
		handler, err := NewHandler(slog.New(slog.NewJSONHandler(&logs, nil)), cfg.TrustedIssuers, &failingV2Server{})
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
		handler, err := NewHandler(slog.New(slog.NewJSONHandler(&logs, nil)), cfg.TrustedIssuers, &fakeV2Server{})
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeV2Server{})
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(`{"sdp":"offer","service":`+service+`}`))
		handler.ServeHTTP(w, req)
		assertErrorResponse(t, w, http.StatusUnauthorized, voiceapi.CodeUnauthorized, "service token not accepted")
	})
	t.Run("selects the choice of each transport", func(t *testing.T) {
		t.Parallel()
		b := &fakeV2Server{}
		cfg, service := testServiceAuth(t)
		h, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, b)
		if err != nil {
			t.Fatal(err)
		}
		w := serveRequest(t, h, "GET", "/api/voicegateway/v3/voice/choices", "")
		var choices voicev3.VoiceChoicesResp
		if err := json.Unmarshal(w.Body.Bytes(), &choices); err != nil {
			t.Fatal(err)
		}
		if w.Code != 200 || len(choices.Choices) != 2 || choices.DefaultChoiceID(voicev3.VoiceTransportWebRTC) != "live" || choices.DefaultChoiceID(voicev3.VoiceTransportText) != "remote" {
			t.Fatalf("choices: %d %s", w.Code, w.Body)
		}
		for _, tc := range []struct {
			id     string
			status int
		}{{"", 200}, {"remote", 200}, {"missing", 400}} {
			w := serveRequest(t, h, "POST", "/api/voicegateway/v2/voice/rtc/offer", `{"sdp":"offer","choiceID":"`+tc.id+`","service":`+service+`}`)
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
			w := serveRequest(t, h, "POST", "/api/voicegateway/v3/voice/session/ticket", `{"transport":"`+string(tc.transport)+`","choiceID":"`+tc.id+`","service":`+service+`}`)
			if w.Code != tc.status {
				t.Fatalf("%s ticket %q: %d %s", tc.transport, tc.id, w.Code, w.Body)
			}
		}
		w = serveRequest(t, h, "POST", "/api/voicegateway/v3/voice/session/ticket", `{"transport":"webrtc","service":`+service+`}`)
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
	})
}

func TestNewEmbeddedHandler(t *testing.T) {
	t.Parallel()
	t.Run("health is standalone only", func(t *testing.T) {
		t.Parallel()
		handler := NewEmbeddedHandler(testlog.New(t), &fakeV2Server{}, SingleUser{})
		w := httptest.NewRecorder()
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/health", http.NoBody)
		handler.ServeHTTP(w, req)
		if w.Code != http.StatusNotFound {
			t.Fatalf("status = %d, want 404", w.Code)
		}
	})
	t.Run("v2 routes are standalone only", func(t *testing.T) {
		t.Parallel()
		embedded := NewEmbeddedHandler(testlog.New(t), &fakeV2Server{}, SingleUser{})
		standalone, err := NewHandler(testlog.New(t), nil, &fakeV2Server{})
		if err != nil {
			t.Fatal(err)
		}
		for _, rt := range []struct{ method, path string }{
			{http.MethodGet, "/api/voicegateway/v2/voice/choices"},
			{http.MethodGet, "/api/voicegateway/v2/voice/info"},
			{http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer"},
			{http.MethodPost, "/api/voicegateway/v2/voice/rtc/s/diagnostics"},
			{http.MethodPost, "/api/voicegateway/v2/voice/rtc/s"},
			{http.MethodGet, "/api/voicegateway/v2/voice/text"},
			{http.MethodGet, "/api/voicegateway/v2/voice/text/browser"},
			{http.MethodPost, "/api/voicegateway/v2/voice/text/ticket"},
		} {
			if w := serveRequest(t, embedded, rt.method, rt.path, "{}"); w.Code != http.StatusNotFound || w.Body.String() != unmatchedRoute {
				t.Errorf("embedded %s %s: %d %q, want the unmatched 404", rt.method, rt.path, w.Code, w.Body)
			}
			if w := serveRequest(t, standalone, rt.method, rt.path, "{}"); w.Body.String() == unmatchedRoute {
				t.Errorf("standalone %s %s is not served", rt.method, rt.path)
			}
		}
	})
}

// unmatchedRoute is the body ServeMux answers an unregistered pattern with;
// every gateway handler writes its own error.
const unmatchedRoute = "404 page not found\n"

// v2Standalone returns a standalone handler of server and an authorization of
// the service it trusts.
func v2Standalone(t *testing.T, server Server) (http.Handler, *voicev3.ServiceAuthorization) {
	cfg, service := testServiceAuth(t)
	h, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, server)
	if err != nil {
		t.Fatal(err)
	}
	var auth voicev3.ServiceAuthorization
	if err := json.Unmarshal([]byte(service), &auth); err != nil {
		t.Fatal(err)
	}
	return h, &auth
}

// serveAuthorized serves a request with body on h that carries a in the
// headers of a native client and returns the response.
func serveAuthorized(t *testing.T, h http.Handler, a *voicev3.ServiceAuthorization, method, path, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequestWithContext(t.Context(), method, path, strings.NewReader(body))
	r.Header.Set("Authorization", "Bearer "+a.Token)
	r.Header.Set("X-Service-Kind", a.Kind)
	r.Header.Set("X-Service-Instance", a.InstanceID)
	r.Header.Set("X-Service-Origin", a.BaseURL)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

// offerV2 opens a v2 offer session on h for a and returns its ID.
func offerV2(t *testing.T, h http.Handler, a *voicev3.ServiceAuthorization) string {
	service, err := json.Marshal(a)
	if err != nil {
		t.Fatal(err)
	}
	w := serveRequest(t, h, http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", `{"sdp":"offer","service":`+string(service)+`}`)
	var resp OfferResp
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil || w.Code != http.StatusOK {
		t.Fatalf("offer: %d %s", w.Code, w.Body)
	}
	return resp.SessionID
}

// mediaOnlyServer is a fakeServer whose only v2 method set is [MediaBridge].
type mediaOnlyServer struct{ fakeServer }

func (*mediaOnlyServer) HandleChoiceOffer(context.Context, string, string) (sdpAnswer, sessionID string, err error) {
	return "answer-sdp", "session-1", nil
}

func (*mediaOnlyServer) Close(string) {}

func TestV2Routes(t *testing.T) {
	t.Parallel()
	t.Run("diagnostics returns structured issue", func(t *testing.T) {
		t.Parallel()
		h, auth := v2Standalone(t, &fakeV2Server{})
		id := offerV2(t, h, auth)
		w := serveAuthorized(t, h, auth, http.MethodPost, "/api/voicegateway/v2/voice/rtc/"+id+"/diagnostics", `{"client":{"iceConnectionState":"failed"}}`)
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
		h, auth := v2Standalone(t, &mediaOnlyServer{})
		id := offerV2(t, h, auth)
		w := serveAuthorized(t, h, auth, http.MethodPost, "/api/voicegateway/v2/voice/rtc/"+id+"/diagnostics", `{}`)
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
	t.Run("lists the STUN servers of a server that has them", func(t *testing.T) {
		t.Parallel()
		stun := []string{"stun:stun.example:3478"}
		for _, tc := range []struct {
			server Server
			want   []string
		}{{&fakeV2Server{stun: stun}, stun}, {&fakeServer{}, nil}} {
			h, _ := v2Standalone(t, tc.server)
			w := serveRequest(t, h, "GET", "/api/voicegateway/v2/voice/choices", "")
			var v2 voicev2.VoiceChoicesResp
			if err := json.Unmarshal(w.Body.Bytes(), &v2); err != nil {
				t.Fatal(err)
			}
			if w.Code != http.StatusOK || len(v2.Choices) != 2 || !slices.Equal(v2.STUNServers, tc.want) {
				t.Fatalf("v2 choices: %d %s, want STUN servers %q", w.Code, w.Body.Bytes(), tc.want)
			}
		}
	})
	t.Run("omits provider media", func(t *testing.T) {
		t.Parallel()
		catalog := voicev3.VoiceChoicesResp{
			Choices: []voicev3.VoiceChoice{
				{ID: "direct", Label: "Direct", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}, Media: voicev3.PeerRemoteProvider},
				{ID: "relayed", Label: "Relayed", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}, Media: voicev3.PeerRemoteGateway},
			},
			Defaults: []voicev3.VoiceChoiceDefault{{Transport: voicev3.VoiceTransportWebRTC, ID: "direct"}},
		}
		h, _ := v2Standalone(t, &fakeServer{choices: &catalog})
		w := serveRequest(t, h, "GET", "/api/voicegateway/v3/voice/choices", "")
		var v3 voicev3.VoiceChoicesResp
		if err := json.Unmarshal(w.Body.Bytes(), &v3); err != nil {
			t.Fatal(err)
		}
		if len(v3.Choices) != 2 || v3.Choices[0].Media != voicev3.PeerRemoteProvider || v3.DefaultChoiceID(voicev3.VoiceTransportWebRTC) != "direct" {
			t.Fatalf("v3 choices = %s", w.Body.Bytes())
		}
		w = serveRequest(t, h, "GET", "/api/voicegateway/v2/voice/choices", "")
		var v2 voicev2.VoiceChoicesResp
		if err := json.Unmarshal(w.Body.Bytes(), &v2); err != nil {
			t.Fatal(err)
		}
		if len(v2.Choices) != 1 || v2.Choices[0].ID != "relayed" || v2.DefaultChoiceID(voicev2.VoiceTransportWebRTC) != "relayed" {
			t.Fatalf("v2 choices = %s, want the gateway media choice alone", w.Body.Bytes())
		}
	})
	t.Run("use the server's v2 method sets", func(t *testing.T) {
		t.Parallel()
		b := &fakeV2Server{}
		h, auth := v2Standalone(t, b)
		if w := serveAuthorized(t, h, auth, "GET", "/api/voicegateway/v2/voice/text", ""); w.Code != http.StatusNoContent || b.textChoice != "remote" {
			t.Fatalf("default text: %d %q", w.Code, b.textChoice)
		}
		service, err := json.Marshal(auth)
		if err != nil {
			t.Fatal(err)
		}
		if w := serveRequest(t, h, "POST", "/api/voicegateway/v2/voice/text/ticket", `{"service":`+string(service)+`}`); w.Code != http.StatusOK {
			t.Fatalf("text ticket: %d %s", w.Code, w.Body)
		}
	})
	t.Run("without the server's v2 method sets", func(t *testing.T) {
		t.Parallel()
		h, auth := v2Standalone(t, &fakeServer{})
		service, err := json.Marshal(auth)
		if err != nil {
			t.Fatal(err)
		}
		assertErrorResponse(t, serveAuthorized(t, h, auth, "GET", "/api/voicegateway/v2/voice/text", ""), http.StatusServiceUnavailable, voiceapi.CodeVoiceBridgeUnavailable, "text voice sessions unavailable")
		assertErrorResponse(t, serveRequest(t, h, "POST", "/api/voicegateway/v2/voice/text/ticket", `{"service":`+string(service)+`}`), http.StatusServiceUnavailable, voiceapi.CodeVoiceBridgeUnavailable, "voice sessions unavailable")
		if w := serveRequest(t, h, "POST", "/api/voicegateway/v3/voice/session/ticket", `{"transport":"text","service":`+string(service)+`}`); w.Code != http.StatusOK {
			t.Fatalf("v3 ticket: %d %s", w.Code, w.Body)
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

// serveRequest serves a request with body on h and returns the response.
func serveRequest(t *testing.T, h http.Handler, method, path, body string) *httptest.ResponseRecorder {
	w := httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), method, path, strings.NewReader(body)))
	return w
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

func TestEmbeddedRoutes(t *testing.T) {
	t.Parallel()
	handler := NewEmbeddedHandler(testlog.New(t), &fakeV2Server{}, SingleUser{})
	var ticketAuth []string
	for rt := range EmbeddedRoutes() {
		method, path, ok := strings.Cut(rt.Pattern, " ")
		if !ok || !strings.HasPrefix(path, "/api/voicegateway/v3/voice/") {
			t.Fatalf("pattern %q is not a v3 route", rt.Pattern)
		}
		if rt.TicketAuth {
			ticketAuth = append(ticketAuth, rt.Pattern)
		}
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), method, path, http.NoBody))
		if w.Body.String() == unmatchedRoute {
			t.Errorf("%s is not served", rt.Pattern)
		}
	}
	if want := []string{"GET /api/voicegateway/v3/voice/session/browser"}; !slices.Equal(ticketAuth, want) {
		t.Errorf("ticket routes = %q, want %q", ticketAuth, want)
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
	standalone := func(t *testing.T) (http.Handler, *fakeServer) {
		b := &fakeServer{}
		h, err := NewHandler(testlog.New(t), issuers, b)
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
			b := &fakeServer{}
			h := NewEmbeddedHandler(testlog.New(t), b, SingleUser{})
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

func TestVoiceGatewayInfo(t *testing.T) {
	t.Parallel()
	// Embedded and standalone gateways both serve it, even without a voice transport.
	cfg, _ := testServiceAuth(t)
	standalone, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeServer{})
	if err != nil {
		t.Fatal(err)
	}
	for name, h := range map[string]http.Handler{
		"embedded":   NewEmbeddedHandler(testlog.New(t), &fakeServer{}, SingleUser{}),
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
	// The standalone gateway serves every version.
	h, err := NewHandler(testlog.New(t), nil, &fakeServer{})
	if err != nil {
		t.Fatal(err)
	}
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

type embeddedAuthKey struct{}

type testEmbeddedAuth struct{}

func (testEmbeddedAuth) Identify(ctx context.Context) (owner string, state any) {
	v, _ := ctx.Value(embeddedAuthKey{}).(string)
	return "owner-" + v, v
}

func (testEmbeddedAuth) Restore(ctx context.Context, state any) context.Context {
	return context.WithValue(ctx, embeddedAuthKey{}, state)
}

type embeddedAuthServer struct {
	gotOwner string
	gotState any
}

func (s *embeddedAuthServer) VoiceChoices() voicev3.VoiceChoicesResp {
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

func (s *embeddedAuthServer) ServeSession(ctx context.Context, w http.ResponseWriter, _ *http.Request, start SessionStart) error {
	s.gotOwner = start.Owner
	s.gotState = ctx.Value(embeddedAuthKey{})
	w.WriteHeader(http.StatusSwitchingProtocols)
	return nil
}

func TestEmbeddedAuth(t *testing.T) {
	t.Parallel()

	t.Run("v3 session ticket captures and restores host auth", func(t *testing.T) {
		t.Parallel()
		srv := &embeddedAuthServer{}
		h := NewEmbeddedHandler(testlog.New(t), srv, testEmbeddedAuth{})

		issueCtx := context.WithValue(t.Context(), embeddedAuthKey{}, "alice")
		req := httptest.NewRequestWithContext(issueCtx, http.MethodPost, "/api/voicegateway/v3/voice/session/ticket", strings.NewReader(`{"transport":"webrtc","choiceID":"live"}`))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Origin", "https://host.example")
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		if w.Code != http.StatusOK {
			t.Fatalf("ticket status = %d: %s", w.Code, w.Body.String())
		}
		var out voicev3.VoiceSessionTicketResp
		if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
			t.Fatal(err)
		}

		// Redemption runs without the issuing context; EmbeddedAuth restores it.
		wsReq := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/session/browser", http.NoBody)
		wsReq.Header.Set("Origin", "https://host.example")
		wsReq.Header.Set("Sec-WebSocket-Protocol", "gomode.session.v3, gomode.ticket."+out.Ticket)
		wsW := httptest.NewRecorder()
		h.ServeHTTP(wsW, wsReq)
		if wsW.Code != http.StatusSwitchingProtocols {
			t.Fatalf("browser session status = %d: %s", wsW.Code, wsW.Body.String())
		}
		if srv.gotOwner != "owner-alice" || srv.gotState != "alice" {
			t.Fatalf("restored owner/state = %q/%v, want owner-alice/alice", srv.gotOwner, srv.gotState)
		}
	})

	t.Run("v3 native session sets owner from host auth", func(t *testing.T) {
		t.Parallel()
		srv := &embeddedAuthServer{}
		h := NewEmbeddedHandler(testlog.New(t), srv, testEmbeddedAuth{})

		ctx := context.WithValue(t.Context(), embeddedAuthKey{}, "carol")
		wsReq := httptest.NewRequestWithContext(ctx, http.MethodGet, "/api/voicegateway/v3/voice/session?transport=webrtc&choiceID=live", http.NoBody)
		wsReq.Header.Set("Sec-WebSocket-Protocol", "gomode.session.v3")
		wsW := httptest.NewRecorder()
		h.ServeHTTP(wsW, wsReq)
		if wsW.Code != http.StatusSwitchingProtocols {
			t.Fatalf("native session status = %d: %s", wsW.Code, wsW.Body.String())
		}
		if srv.gotOwner != "owner-carol" || srv.gotState != "carol" {
			t.Fatalf("native owner/state = %q/%v, want owner-carol/carol", srv.gotOwner, srv.gotState)
		}
	})
}

type oauthTestKey struct {
	kid  string
	priv *ecdsa.PrivateKey
}

func newOAuthTestKey(t *testing.T, kid string) oauthTestKey {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return oauthTestKey{kid: kid, priv: priv}
}

// jwk reports failures with Errorf because the HTTP handler goroutine calls it.
func (k oauthTestKey) jwk(t *testing.T) oauth.JWK {
	pub := k.priv.PublicKey
	point, err := pub.Bytes() // 0x04 || X || Y
	if err != nil {
		t.Errorf("encode public key: %v", err)
		return oauth.JWK{}
	}
	size := (len(point) - 1) / 2
	return oauth.JWK{
		Kty: "EC", Crv: "P-256", Kid: k.kid, Alg: "ES256", Use: "sig",
		X: base64.RawURLEncoding.EncodeToString(point[1 : 1+size]),
		Y: base64.RawURLEncoding.EncodeToString(point[1+size:]),
	}
}

type oauthTestIssuer struct {
	server   *httptest.Server
	issuer   string
	key      oauthTestKey
	extra    []oauthTestKey
	metaHits atomic.Int64
	jwksHits atomic.Int64
}

func newOAuthTestIssuer(t *testing.T, key oauthTestKey) *oauthTestIssuer {
	ti := &oauthTestIssuer{key: key}
	mux := http.NewServeMux()
	mux.HandleFunc("/.well-known/oauth-authorization-server", func(w http.ResponseWriter, _ *http.Request) {
		ti.metaHits.Add(1)
		if err := json.MarshalWrite(w, map[string]string{"issuer": ti.issuer, "jwks_uri": ti.issuer + "/jwks"}); err != nil {
			t.Error(err)
		}
	})
	mux.HandleFunc("/jwks", func(w http.ResponseWriter, _ *http.Request) {
		ti.jwksHits.Add(1)
		keys := append([]oauthTestKey{ti.key}, ti.extra...)
		set := oauth.JWKSet{Keys: make([]oauth.JWK, 0, len(keys))}
		for _, k := range keys {
			set.Keys = append(set.Keys, k.jwk(t))
		}
		if err := json.MarshalWrite(w, set); err != nil {
			t.Error(err)
		}
	})
	ti.server = httptest.NewServer(mux)
	t.Cleanup(ti.server.Close)
	ti.issuer = ti.server.URL
	return ti
}

func (ti *oauthTestIssuer) token(t *testing.T, key oauthTestKey, audience, scope string, expiry time.Time) string {
	header, err := json.Marshal(oauth.JWTHeader{Alg: "ES256", KID: key.kid, Typ: "at+jwt"})
	if err != nil {
		t.Fatal(err)
	}
	payload, err := json.Marshal(oauth.AccessTokenClaims{
		Issuer: ti.issuer, Subject: "user-1", Username: "alice", Audience: audience,
		ClientID: "client-1", JWTID: "jti-1", Scope: scope,
		IssuedAt: time.Now().Add(-time.Minute).Unix(), Expiry: expiry.Unix(), Type: "access_token",
	})
	if err != nil {
		t.Fatal(err)
	}
	signingInput := base64.RawURLEncoding.EncodeToString(header) + "." + base64.RawURLEncoding.EncodeToString(payload)
	digest := sha256Sum([]byte(signingInput))
	r, s, err := ecdsa.Sign(rand.Reader, key.priv, digest)
	if err != nil {
		t.Fatal(err)
	}
	size := (key.priv.Curve.Params().BitSize + 7) / 8
	sig := make([]byte, 2*size)
	r.FillBytes(sig[:size])
	s.FillBytes(sig[size:])
	return signingInput + "." + base64.RawURLEncoding.EncodeToString(sig)
}

func sha256Sum(data []byte) []byte {
	h := crypto.SHA256.New()
	h.Write(data)
	return h.Sum(nil)
}

func (ti *oauthTestIssuer) authorization(t *testing.T, key oauthTestKey, scope string, expiry time.Time) string {
	token := ti.token(t, key, "voice-gateway", scope, expiry)
	body, err := json.Marshal(voicev3.ServiceAuthorization{
		Kind: "example", InstanceID: "home", BaseURL: ti.issuer, Token: token,
	})
	if err != nil {
		t.Fatal(err)
	}
	return string(body)
}

func oauthConfig(issuers ...*oauthTestIssuer) configFile {
	cfg := configFile{}
	for _, ti := range issuers {
		cfg.TrustedIssuers = append(cfg.TrustedIssuers, TrustedIssuerConfig{
			Service: "example", Issuer: ti.issuer, OAuth: true,
		})
	}
	return cfg
}

func assertUnauthorized(t *testing.T, w *httptest.ResponseRecorder) {
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("status = %d, want 401: %s", w.Code, w.Body.String())
	}
	var resp voiceapi.ErrorResponse
	if err := json.UnmarshalRead(w.Body, &resp); err != nil {
		t.Fatal(err)
	}
	if resp.Error.Code != voiceapi.CodeUnauthorized {
		t.Fatalf("error.code = %q, want %q", resp.Error.Code, voiceapi.CodeUnauthorized)
	}
}

func offerWithService(t *testing.T, handler http.Handler, service string) *httptest.ResponseRecorder {
	body := `{"sdp":"offer","service":` + service + `}`
	req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v2/voice/rtc/offer", strings.NewReader(body))
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, req)
	return w
}

func TestOAuthOffer(t *testing.T) {
	t.Parallel()
	t.Run("valid", testOAuthOfferValid)
	t.Run("RejectsUnknownIssuerBeforeFetch", testOAuthOfferRejectsUnknownIssuerBeforeFetch)
	t.Run("JWKSRotation", testOAuthOfferJWKSRotation)
	t.Run("Rejections", testOAuthOfferRejections)
	t.Run("MixedWithScopedIssuer", testOAuthOfferMixedWithScopedIssuer)
}

func testOAuthOfferValid(t *testing.T) {
	t.Parallel()
	keyA := newOAuthTestKey(t, "key-a")
	keyB := newOAuthTestKey(t, "key-b")
	tiA := newOAuthTestIssuer(t, keyA)
	tiB := newOAuthTestIssuer(t, keyB)
	cfg := oauthConfig(tiA, tiB)
	handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeV2Server{})
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		ti  *oauthTestIssuer
		key oauthTestKey
	}{
		{tiA, keyA},
		{tiB, keyB},
	} {
		w := offerWithService(t, handler, tc.ti.authorization(t, tc.key, "voice.session", time.Now().Add(time.Minute)))
		if w.Code != http.StatusOK {
			t.Fatalf("issuer %s: status = %d, want 200: %s", tc.ti.issuer, w.Code, w.Body.String())
		}
	}
}

func testOAuthOfferRejectsUnknownIssuerBeforeFetch(t *testing.T) {
	t.Parallel()
	key := newOAuthTestKey(t, "key-a")
	ti := newOAuthTestIssuer(t, key)
	cfg := oauthConfig(ti)
	handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeV2Server{})
	if err != nil {
		t.Fatal(err)
	}
	// The envelope names the trusted issuer, but the token claims another one.
	rogue := &oauthTestIssuer{issuer: "https://rogue.example.com", key: key}
	token := rogue.token(t, key, "voice-gateway", "voice.session", time.Now().Add(time.Minute))
	service, err := json.Marshal(voicev3.ServiceAuthorization{Kind: "example", InstanceID: "home", BaseURL: ti.issuer, Token: token})
	if err != nil {
		t.Fatal(err)
	}
	w := offerWithService(t, handler, string(service))
	assertUnauthorized(t, w)
	if ti.metaHits.Load() != 0 || ti.jwksHits.Load() != 0 {
		t.Fatalf("metadata/jwks fetches = %d/%d, want none before issuer check", ti.metaHits.Load(), ti.jwksHits.Load())
	}
}

func testOAuthOfferJWKSRotation(t *testing.T) {
	t.Parallel()
	oldKey := newOAuthTestKey(t, "old")
	ti := newOAuthTestIssuer(t, oldKey)
	now := time.Now()
	verifier := oauthverify.New(&oauthverify.Options{
		Now:             func() time.Time { return now },
		RefreshCooldown: time.Second,
	})
	cfg := oauthConfig(ti)
	handler := newHandler(testlog.New(t), cfg.TrustedIssuers, &fakeV2Server{}, nil, verifier)

	old := ti.authorization(t, oldKey, "voice.session", now.Add(time.Minute))
	if w := offerWithService(t, handler, old); w.Code != http.StatusOK {
		t.Fatalf("old key status = %d: %s", w.Code, w.Body.String())
	}

	// Rotate to a new key, publish both, and advance past the refresh cooldown.
	newKey := newOAuthTestKey(t, "new")
	ti.key = newKey
	ti.extra = []oauthTestKey{oldKey}
	now = now.Add(2 * time.Minute)
	fresh := ti.authorization(t, newKey, "voice.session", now.Add(time.Minute))
	if w := offerWithService(t, handler, fresh); w.Code != http.StatusOK {
		t.Fatalf("rotated key status = %d: %s", w.Code, w.Body.String())
	}
}

func testOAuthOfferRejections(t *testing.T) {
	t.Parallel()
	key := newOAuthTestKey(t, "key-a")
	ti := newOAuthTestIssuer(t, key)
	cfg := oauthConfig(ti)
	handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeV2Server{})
	if err != nil {
		t.Fatal(err)
	}
	t.Run("expired", func(t *testing.T) {
		t.Parallel()
		w := offerWithService(t, handler, ti.authorization(t, key, "voice.session", time.Now().Add(-2*time.Minute)))
		assertUnauthorized(t, w)
	})
	t.Run("wrong audience", func(t *testing.T) {
		t.Parallel()
		token := ti.token(t, key, "other-service", "voice.session", time.Now().Add(time.Minute))
		service, err := json.Marshal(voicev3.ServiceAuthorization{Kind: "example", InstanceID: "home", BaseURL: ti.issuer, Token: token})
		if err != nil {
			t.Fatal(err)
		}
		w := offerWithService(t, handler, string(service))
		assertUnauthorized(t, w)
	})
	t.Run("insufficient scope", func(t *testing.T) {
		t.Parallel()
		w := offerWithService(t, handler, ti.authorization(t, key, "read", time.Now().Add(time.Minute)))
		assertUnauthorized(t, w)
	})
}

func testOAuthOfferMixedWithScopedIssuer(t *testing.T) {
	t.Parallel()
	key := newOAuthTestKey(t, "key-a")
	ti := newOAuthTestIssuer(t, key)
	cfg, scoped := testServiceAuth(t)
	cfg.TrustedIssuers = append(cfg.TrustedIssuers, TrustedIssuerConfig{Service: "example", Issuer: ti.issuer, OAuth: true})
	handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, &fakeV2Server{})
	if err != nil {
		t.Fatal(err)
	}
	if w := offerWithService(t, handler, scoped); w.Code != http.StatusOK {
		t.Fatalf("scoped token status = %d: %s", w.Code, w.Body.String())
	}
	if w := offerWithService(t, handler, ti.authorization(t, key, "voice.session", time.Now().Add(time.Minute))); w.Code != http.StatusOK {
		t.Fatalf("oauth token status = %d: %s", w.Code, w.Body.String())
	}
}

// sessionServerFunc serves the control WebSocket and the v2 text routes with
// f. Its one choice offers both transports.
type sessionServerFunc func(context.Context, http.ResponseWriter, *http.Request, SessionStart) error

func (f sessionServerFunc) ServeSession(ctx context.Context, w http.ResponseWriter, r *http.Request, start SessionStart) error {
	return f(ctx, w, r, start)
}

func (f sessionServerFunc) VoiceChoices() voicev3.VoiceChoicesResp {
	choices := []voicev3.VoiceChoice{{ID: "default", Label: "Default", Transports: []voicev3.VoiceTransport{voicev3.VoiceTransportText, voicev3.VoiceTransportWebRTC}}}
	return voicev3.VoiceChoicesResp{Choices: choices, Defaults: voicev3.DefaultChoices(choices, nil)}
}

func (f sessionServerFunc) ServeTextChoice(ctx context.Context, w http.ResponseWriter, r *http.Request, choiceID string) error {
	return f(ctx, w, r, SessionStart{ChoiceID: choiceID, Transport: voicev3.VoiceTransportText})
}

// standaloneSessions returns a standalone handler served by s.
func standaloneSessions(t *testing.T, issuers []TrustedIssuerConfig, s sessionServerFunc) (http.Handler, error) {
	return NewHandler(testlog.New(t), issuers, s)
}

// embeddedSessions returns an embedded handler served by s.
func embeddedSessions(t *testing.T, s sessionServerFunc) http.Handler {
	return NewEmbeddedHandler(testlog.New(t), s, SingleUser{})
}

func TestSessionTickets(t *testing.T) {
	t.Parallel()
	t.Run("authenticated origin-bound single-use ticket", func(t *testing.T) {
		t.Parallel()
		cfg, serviceJSON := testServiceAuth(t)
		var auth voicev3.ServiceAuthorization
		if err := json.Unmarshal([]byte(serviceJSON), &auth); err != nil {
			t.Fatal(err)
		}
		u, err := url.Parse(auth.BaseURL)
		if err != nil {
			t.Fatal(err)
		}
		origin := u.Scheme + "://" + u.Host
		var calls atomic.Int32
		handler, err := standaloneSessions(t, cfg.TrustedIssuers, sessionServerFunc(func(_ context.Context, w http.ResponseWriter, r *http.Request, start SessionStart) error {
			calls.Add(1)
			if r.Header.Get("Origin") != "" || r.Header.Get("Sec-WebSocket-Protocol") != "gomode.session.v3" {
				t.Error("authorized ticket headers were not normalized for the transport")
			}
			if start.Transport != voicev3.VoiceTransportText || start.Owner == "" {
				t.Errorf("ticket opened %+v, want a text session bound to its owner", start)
			}
			w.WriteHeader(http.StatusNoContent)
			return nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		issue := func(requestOrigin, body, contentType, accept string) *httptest.ResponseRecorder {
			// An unknown-length body still carries credentials and media metadata.
			r := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v3/voice/session/ticket", bytes.NewBufferString(body))
			r.ContentLength = -1
			r.Header.Set("Origin", requestOrigin)
			if contentType != "" {
				r.Header.Set("Content-Type", contentType)
			}
			if accept != "" {
				r.Header.Set("Accept", accept)
			}
			w := httptest.NewRecorder()
			handler.ServeHTTP(w, r)
			return w
		}
		if got := issue(origin, `{"transport":"text"}`, "text/plain", "text/plain").Code; got != http.StatusBadRequest {
			t.Fatalf("missing auth status = %d", got)
		}
		body := `{"transport":"text","service":` + serviceJSON + `}`
		assertErrorResponse(t, issue("https://wrong-origin.example", body, "text/plain", "text/plain"), http.StatusForbidden, voiceapi.CodeForbidden, "voice origin does not match service")
		w := issue(origin, body, "text/plain", "application/json")
		assertErrorResponse(t, w, http.StatusUnsupportedMediaType, voiceapi.CodeBadRequest, "request body must use application/json")
		if got := w.Header().Values("Vary"); !slices.Equal(got, []string{"Origin", "Accept"}) {
			t.Fatalf("Vary = %v, want Origin and Accept", got)
		}
		w = issue(origin, body, "application/json; charset=utf-8", "application/json;q=0, */*;q=1")
		assertErrorResponse(t, w, http.StatusNotAcceptable, voiceapi.CodeBadRequest, "no acceptable response media type; this route serves application/json")
		w = issue(origin, body, "application/json; charset=utf-8", "*/*")
		if w.Code != http.StatusOK || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("ticket response = %d %s", w.Code, w.Body.String())
		}
		var response voicev3.VoiceSessionTicketResp
		if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
			t.Fatal(err)
		}
		if response.Ticket == "" {
			t.Fatal("empty ticket")
		}
		redeem := func(requestOrigin, protocols string) int {
			r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/session/browser", http.NoBody)
			r.Header.Set("Origin", requestOrigin)
			r.Header.Set("Sec-WebSocket-Protocol", protocols)
			w := httptest.NewRecorder()
			handler.ServeHTTP(w, r)
			return w.Code
		}
		protocols := "gomode.session.v3, gomode.ticket." + response.Ticket
		if got := redeem(origin, protocols); got != http.StatusNoContent {
			t.Fatalf("redeem status = %d", got)
		}
		if got := redeem(origin, protocols); got != http.StatusUnauthorized {
			t.Fatalf("replay status = %d", got)
		}
		w = issue(origin, body, "", "")
		if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
			t.Fatal(err)
		}
		if got := redeem("https://attacker.example", "gomode.session.v3, gomode.ticket."+response.Ticket); got != http.StatusUnauthorized {
			t.Fatalf("origin mismatch status = %d", got)
		}
		w = issue(origin, body, "", "")
		if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
			t.Fatal(err)
		}
		if got := redeem(origin, "gomode.session.future, gomode.ticket."+response.Ticket); got != http.StatusUnauthorized {
			t.Fatalf("protocol mismatch status = %d", got)
		}
		if got := redeem(origin, "gomode.ticket."); got != http.StatusUnauthorized {
			t.Fatalf("empty ticket status = %d", got)
		}
		if got := redeem(origin, "gomode.ticket.a, gomode.ticket.b"); got != http.StatusUnauthorized {
			t.Fatalf("duplicate ticket status = %d", got)
		}
		if calls.Load() != 1 {
			t.Fatalf("delegations = %d, want one", calls.Load())
		}
		if got := issue(origin, `{"transport":"carrier-pigeon","service":`+serviceJSON+`}`, "", "").Code; got != http.StatusBadRequest {
			t.Fatalf("unknown transport status = %d", got)
		}
	})
	t.Run("each route binds its version", func(t *testing.T) {
		t.Parallel()
		got := make(chan voiceapi.ProtocolVersion, 2)
		// v2 browsers open text sessions on the text routes; v3 browsers
		// open every session on the control WebSocket.
		route := func(version voiceapi.ProtocolVersion) string {
			if version == voiceapi.ProtocolV2 {
				return "/api/voicegateway/v2/voice/text/"
			}
			return "/api/voicegateway/" + version.String() + "/voice/session/"
		}
		subprotocol := func(version voiceapi.ProtocolVersion) string {
			if version == voiceapi.ProtocolV2 {
				return version.TextSubprotocol()
			}
			return version.SessionSubprotocol()
		}
		// Only the standalone gateway serves v2.
		cfg, service := testServiceAuth(t)
		handler, err := standaloneSessions(t, cfg.TrustedIssuers, sessionServerFunc(func(ctx context.Context, w http.ResponseWriter, r *http.Request, _ SessionStart) error {
			got <- voiceapi.ProtocolVersionFromContext(ctx)
			if r.Header.Get("Sec-WebSocket-Protocol") != subprotocol(voiceapi.ProtocolVersionFromContext(ctx)) {
				t.Errorf("subprotocol %q for %s", r.Header.Get("Sec-WebSocket-Protocol"), voiceapi.ProtocolVersionFromContext(ctx))
			}
			w.WriteHeader(http.StatusNoContent)
			return nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		issue := func(version voiceapi.ProtocolVersion) string {
			w := httptest.NewRecorder()
			handler.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), http.MethodPost, route(version)+"ticket", strings.NewReader(`{"transport":"text","service":`+service+`}`)))
			var response voicev3.VoiceSessionTicketResp
			if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
				t.Fatal(err)
			}
			return response.Ticket
		}
		redeem := func(version voiceapi.ProtocolVersion, ticket string) int {
			r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, route(version)+"browser", http.NoBody)
			r.Header.Set("Sec-WebSocket-Protocol", subprotocol(version)+", gomode.ticket."+ticket)
			w := httptest.NewRecorder()
			handler.ServeHTTP(w, r)
			return w.Code
		}
		for _, v := range voiceapi.ProtocolVersions() {
			if code := redeem(v, issue(v)); code != http.StatusNoContent {
				t.Fatalf("%s redeem status = %d", v, code)
			}
			if s := <-got; s != v {
				t.Fatalf("%s route opened a %s session", v, s)
			}
		}
	})
	t.Run("upgrades a cross-origin browser with the public subprotocol", func(t *testing.T) {
		t.Parallel()
		cfg, serviceJSON := testServiceAuth(t)
		var auth voicev3.ServiceAuthorization
		if err := json.Unmarshal([]byte(serviceJSON), &auth); err != nil {
			t.Fatal(err)
		}
		u, err := url.Parse(auth.BaseURL)
		if err != nil {
			t.Fatal(err)
		}
		origin := u.Scheme + "://" + u.Host
		h, err := standaloneSessions(t, cfg.TrustedIssuers, sessionServerFunc(func(ctx context.Context, w http.ResponseWriter, r *http.Request, _ SessionStart) error {
			conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{Subprotocols: []string{"gomode.session.v3"}})
			if err != nil {
				return err
			}
			defer func() { _ = conn.CloseNow() }()
			if err := conn.Write(ctx, websocket.MessageText, []byte(`{"kind":"session.ready"}`)); err != nil {
				return err
			}
			return conn.Close(websocket.StatusNormalClosure, "")
		}))
		if err != nil {
			t.Fatal(err)
		}
		server := httptest.NewServer(h)
		t.Cleanup(server.Close)
		r := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v3/voice/session/ticket", strings.NewReader(`{"transport":"text","service":`+serviceJSON+`}`))
		r.Header.Set("Origin", origin)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != http.StatusOK {
			t.Fatalf("issue status = %d", w.Code)
		}
		var ticket voicev3.VoiceSessionTicketResp
		if err := json.Unmarshal(w.Body.Bytes(), &ticket); err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
		t.Cleanup(cancel)
		headers := http.Header{"Origin": []string{origin}}
		conn, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(server.URL, "http")+"/api/voicegateway/v3/voice/session/browser", &websocket.DialOptions{
			HTTPHeader:   headers,
			Subprotocols: []string{"gomode.session.v3", "gomode.ticket." + ticket.Ticket},
		})
		if resp != nil && resp.Body != nil {
			_ = resp.Body.Close()
		}
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = conn.CloseNow() })
		if conn.Subprotocol() != "gomode.session.v3" {
			t.Fatalf("subprotocol = %q", conn.Subprotocol())
		}
		if _, _, err := conn.Read(ctx); err != nil {
			t.Fatal(err)
		}
		if err := conn.Close(websocket.StatusNormalClosure, ""); err != nil {
			t.Fatal(err)
		}
	})
	t.Run("browser route requires a ticket even when embedded", func(t *testing.T) {
		t.Parallel()
		h := embeddedSessions(t, sessionServerFunc(func(context.Context, http.ResponseWriter, *http.Request, SessionStart) error {
			t.Error("browser route delegated without a ticket")
			return nil
		}))
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/session/browser", http.NoBody))
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d", w.Code)
		}
	})
	t.Run("rejects expired tickets", func(t *testing.T) {
		t.Parallel()
		h := &handler{textTickets: map[string]textTicket{"expired": {origin: "https://host.example", expires: time.Now().Add(-time.Second)}}}
		r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/session/browser", http.NoBody)
		r.Header.Set("Origin", "https://host.example")
		r.Header.Set("Sec-WebSocket-Protocol", "gomode.session.v3, gomode.ticket.expired")
		w := httptest.NewRecorder()
		h.handleBrowserSession(w, r)
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("expired status = %d", w.Code)
		}
	})
	t.Run("a full ticket table rejects until the earliest ticket expires", func(t *testing.T) {
		t.Parallel()
		h := embeddedSessions(t, sessionServerFunc(func(context.Context, http.ResponseWriter, *http.Request, SessionStart) error { return nil }))
		issue := func(body, contentType, accept string) *httptest.ResponseRecorder {
			w := httptest.NewRecorder()
			r := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v3/voice/session/ticket", strings.NewReader(body))
			if contentType != "" {
				r.Header.Set("Content-Type", contentType)
			}
			if accept != "" {
				r.Header.Set("Accept", accept)
			}
			h.ServeHTTP(w, r)
			return w
		}
		assertErrorResponse(t, issue("not JSON", "text/plain", "application/json"), http.StatusUnsupportedMediaType, voiceapi.CodeBadRequest, "request body must use application/json")
		assertErrorResponse(t, issue(`{"transport":"text"}`, "application/json", "text/plain"), http.StatusNotAcceptable, voiceapi.CodeBadRequest, "no acceptable response media type; this route serves application/json")
		for range 1024 {
			if w := issue(`{"transport":"text"}`, "", ""); w.Code != http.StatusOK {
				t.Fatalf("ticket status = %d %s", w.Code, w.Body)
			}
		}
		w := issue(`{"transport":"text"}`, "", "")
		assertErrorResponse(t, w, http.StatusTooManyRequests, voiceapi.CodeRateLimited, "too many pending voice tickets")
		// Tickets live 30 s, so the earliest one frees its slot within that.
		if s, err := strconv.Atoi(w.Header().Get("Retry-After")); err != nil || s < 1 || s > 30 {
			t.Errorf("Retry-After = %q, want 1 to 30", w.Header().Get("Retry-After"))
		}
	})
	t.Run("v2 text route rejects a webrtc ticket", func(t *testing.T) {
		t.Parallel()
		server := sessionServerFunc(func(_ context.Context, w http.ResponseWriter, _ *http.Request, _ SessionStart) error {
			t.Error("v2 text route served a webrtc ticket")
			w.WriteHeader(http.StatusNoContent)
			return nil
		})
		cfg, service := testServiceAuth(t)
		h, err := standaloneSessions(t, cfg.TrustedIssuers, server)
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v3/voice/session/ticket", strings.NewReader(`{"transport":"webrtc","service":`+service+`}`)))
		var ticket voicev3.VoiceSessionTicketResp
		if err := json.Unmarshal(w.Body.Bytes(), &ticket); err != nil || w.Code != http.StatusOK {
			t.Fatalf("ticket: %d %s", w.Code, w.Body)
		}
		r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v2/voice/text/browser", http.NoBody)
		r.Header.Set("Sec-WebSocket-Protocol", "gomode.text.v2, gomode.ticket."+ticket.Ticket)
		w = httptest.NewRecorder()
		h.ServeHTTP(w, r)
		assertErrorResponse(t, w, http.StatusUnauthorized, voiceapi.CodeUnauthorized, "invalid or expired voice ticket")
	})
	t.Run("unavailable backend does not issue tickets", func(t *testing.T) {
		t.Parallel()
		h := NewEmbeddedHandler(testlog.New(t), &fakeServer{choices: &voicev3.VoiceChoicesResp{}}, SingleUser{})
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v3/voice/session/ticket", strings.NewReader(`{"transport":"text"}`)))
		if w.Code != http.StatusServiceUnavailable {
			t.Fatalf("status = %d", w.Code)
		}
	})
}

func TestTextSessionRoute(t *testing.T) {
	t.Parallel()

	t.Run("requires service authorization", func(t *testing.T) {
		t.Parallel()
		handler, err := NewHandler(testlog.New(t), nil, sessionServerFunc(func(context.Context, http.ResponseWriter, *http.Request, SessionStart) error {
			t.Error("text session server was called without authorization")
			return nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v2/voice/text", http.NoBody))
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
	})

	t.Run("logs each failure once with its request ID", func(t *testing.T) {
		t.Parallel()
		for _, tc := range []struct {
			name, want string
			serve      func(*slog.Logger, http.ResponseWriter, *http.Request) error
		}{
			{"written 5xx", "api error", func(log *slog.Logger, w http.ResponseWriter, r *http.Request) error {
				e := &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice gateway is shutting down"}
				voiceapi.WriteError(log, w, r, e)
				return e
			}},
			{"session failure", "text voice session failed", func(*slog.Logger, http.ResponseWriter, *http.Request) error {
				return errors.New("session ended")
			}},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				var logs bytes.Buffer
				log := slog.New(slog.NewJSONHandler(&logs, nil))
				cfg, service := testServiceAuth(t)
				var auth voicev3.ServiceAuthorization
				if err := json.Unmarshal([]byte(service), &auth); err != nil {
					t.Fatal(err)
				}
				h, err := NewHandler(log, cfg.TrustedIssuers, sessionServerFunc(func(_ context.Context, w http.ResponseWriter, r *http.Request, _ SessionStart) error {
					return tc.serve(log, w, r)
				}))
				if err != nil {
					t.Fatal(err)
				}
				req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v2/voice/text", http.NoBody)
				req.Header.Set("X-Request-ID", "client-id-2")
				req.Header.Set("Authorization", "Bearer "+auth.Token)
				req.Header.Set("X-Service-Kind", auth.Kind)
				req.Header.Set("X-Service-Instance", auth.InstanceID)
				req.Header.Set("X-Service-Origin", auth.BaseURL)
				h.ServeHTTP(httptest.NewRecorder(), req)
				lines := strings.Split(strings.TrimSpace(logs.String()), "\n")
				if len(lines) != 1 {
					t.Fatalf("logs = %q, want one line", logs.String())
				}
				var entry struct{ Msg, RID string }
				if err := json.Unmarshal([]byte(lines[0]), &entry, json.MatchCaseInsensitiveNames(true)); err != nil {
					t.Fatal(err)
				}
				if entry.Msg != tc.want || entry.RID != "client-id-2" {
					t.Fatalf("log entry = %+v, want msg %q with rid client-id-2", entry, tc.want)
				}
			})
		}
	})

	t.Run("accepts a valid service token", func(t *testing.T) {
		t.Parallel()
		cfg, serviceJSON := testServiceAuth(t)
		var auth voicev3.ServiceAuthorization
		if err := json.Unmarshal([]byte(serviceJSON), &auth); err != nil {
			t.Fatal(err)
		}
		called := false
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, sessionServerFunc(func(_ context.Context, w http.ResponseWriter, _ *http.Request, _ SessionStart) error {
			called = true
			w.WriteHeader(http.StatusNoContent)
			return nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v2/voice/text", http.NoBody)
		req.Header.Set("Authorization", "Bearer "+auth.Token)
		req.Header.Set("X-Service-Kind", auth.Kind)
		req.Header.Set("X-Service-Instance", auth.InstanceID)
		req.Header.Set("X-Service-Origin", auth.BaseURL)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if !called {
			t.Fatal("text session server was not called")
		}
		if rec.Code != http.StatusNoContent {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusNoContent)
		}
	})

	t.Run("rejects an invalid service token", func(t *testing.T) {
		t.Parallel()
		cfg, serviceJSON := testServiceAuth(t)
		var auth voicev3.ServiceAuthorization
		if err := json.Unmarshal([]byte(serviceJSON), &auth); err != nil {
			t.Fatal(err)
		}
		called := false
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, sessionServerFunc(func(context.Context, http.ResponseWriter, *http.Request, SessionStart) error {
			called = true
			return nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v2/voice/text", http.NoBody)
		req.Header.Set("Authorization", "Bearer bogus")
		req.Header.Set("X-Service-Kind", auth.Kind)
		req.Header.Set("X-Service-Instance", auth.InstanceID)
		req.Header.Set("X-Service-Origin", auth.BaseURL)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		if called {
			t.Fatal("text session server was called with an invalid token")
		}
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
	})
}
