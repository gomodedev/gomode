// Tests for the text voice session HTTP route.

package voicegateway

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"

	"github.com/gomodedev/gomode/internal/testlog"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

type textSessionServerFunc func(context.Context, http.ResponseWriter, *http.Request) error

func (f textSessionServerFunc) ServeTextSession(ctx context.Context, w http.ResponseWriter, r *http.Request) error {
	return f(ctx, w, r)
}

func TestTextSessionTickets(t *testing.T) {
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, textSessionServerFunc(func(_ context.Context, w http.ResponseWriter, r *http.Request) error {
			calls.Add(1)
			if r.Header.Get("Origin") != "" || r.Header.Get("Sec-WebSocket-Protocol") != "gomode.text.v3" {
				t.Error("authorized ticket headers were not normalized for the transport")
			}
			w.WriteHeader(http.StatusNoContent)
			return nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		issue := func(requestOrigin, body, contentType, accept string) *httptest.ResponseRecorder {
			// An unknown-length body still carries credentials and media metadata.
			r := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v3/voice/text/ticket", bytes.NewBufferString(body))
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
		if got := issue(origin, `{}`, "text/plain", "text/plain").Code; got != http.StatusBadRequest {
			t.Fatalf("missing auth status = %d", got)
		}
		body := `{"service":` + serviceJSON + `}`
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
		var response voicev3.VoiceTextTicketResp
		if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
			t.Fatal(err)
		}
		if response.Ticket == "" {
			t.Fatal("empty ticket")
		}
		redeem := func(requestOrigin, protocols string) int {
			r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/text/browser", http.NoBody)
			r.Header.Set("Origin", requestOrigin)
			r.Header.Set("Sec-WebSocket-Protocol", protocols)
			w := httptest.NewRecorder()
			handler.ServeHTTP(w, r)
			return w.Code
		}
		protocols := "gomode.text.v3, gomode.ticket." + response.Ticket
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
		if got := redeem("https://attacker.example", "gomode.text.v3, gomode.ticket."+response.Ticket); got != http.StatusUnauthorized {
			t.Fatalf("origin mismatch status = %d", got)
		}
		w = issue(origin, body, "", "")
		if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
			t.Fatal(err)
		}
		if got := redeem(origin, "gomode.text.future, gomode.ticket."+response.Ticket); got != http.StatusUnauthorized {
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
	})
	t.Run("each route binds its version", func(t *testing.T) {
		t.Parallel()
		got := make(chan voiceapi.ProtocolVersion, 2)
		handler := NewEmbeddedHandler(testlog.New(t), nil, textSessionServerFunc(func(ctx context.Context, w http.ResponseWriter, r *http.Request) error {
			got <- voiceapi.ProtocolVersionFromContext(ctx)
			if r.Header.Get("Sec-WebSocket-Protocol") != voiceapi.ProtocolVersionFromContext(ctx).TextSubprotocol() {
				t.Errorf("subprotocol %q for %s", r.Header.Get("Sec-WebSocket-Protocol"), voiceapi.ProtocolVersionFromContext(ctx))
			}
			w.WriteHeader(http.StatusNoContent)
			return nil
		}))
		issue := func(version voiceapi.ProtocolVersion) string {
			w := httptest.NewRecorder()
			handler.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/"+version.String()+"/voice/text/ticket", strings.NewReader(`{}`)))
			var response voicev3.VoiceTextTicketResp
			if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
				t.Fatal(err)
			}
			return response.Ticket
		}
		redeem := func(version voiceapi.ProtocolVersion, ticket string) int {
			r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/"+version.String()+"/voice/text/browser", http.NoBody)
			r.Header.Set("Sec-WebSocket-Protocol", version.TextSubprotocol()+", gomode.ticket."+ticket)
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
		h, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, textSessionServerFunc(func(ctx context.Context, w http.ResponseWriter, r *http.Request) error {
			conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{Subprotocols: []string{"gomode.text.v3"}})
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
		r := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v3/voice/text/ticket", strings.NewReader(`{"service":`+serviceJSON+`}`))
		r.Header.Set("Origin", origin)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != http.StatusOK {
			t.Fatalf("issue status = %d", w.Code)
		}
		var ticket voicev3.VoiceTextTicketResp
		if err := json.Unmarshal(w.Body.Bytes(), &ticket); err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
		t.Cleanup(cancel)
		headers := http.Header{"Origin": []string{origin}}
		conn, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(server.URL, "http")+"/api/voicegateway/v3/voice/text/browser", &websocket.DialOptions{
			HTTPHeader:   headers,
			Subprotocols: []string{"gomode.text.v3", "gomode.ticket." + ticket.Ticket},
		})
		if resp != nil && resp.Body != nil {
			_ = resp.Body.Close()
		}
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = conn.CloseNow() })
		if conn.Subprotocol() != "gomode.text.v3" {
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
		h := NewEmbeddedHandler(testlog.New(t), nil, textSessionServerFunc(func(context.Context, http.ResponseWriter, *http.Request) error {
			t.Error("browser route delegated without a ticket")
			return nil
		}))
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/text/browser", http.NoBody))
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d", w.Code)
		}
	})
	t.Run("rejects expired tickets", func(t *testing.T) {
		t.Parallel()
		h := &handler{textTickets: map[string]textTicket{"expired": {origin: "https://host.example", expires: time.Now().Add(-time.Second)}}}
		r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/text/browser", http.NoBody)
		r.Header.Set("Origin", "https://host.example")
		r.Header.Set("Sec-WebSocket-Protocol", "gomode.text.v3, gomode.ticket.expired")
		w := httptest.NewRecorder()
		h.handleBrowserTextSession(w, r)
		if w.Code != http.StatusUnauthorized {
			t.Fatalf("expired status = %d", w.Code)
		}
	})
	t.Run("a full ticket table rejects until the earliest ticket expires", func(t *testing.T) {
		t.Parallel()
		h := NewEmbeddedHandler(testlog.New(t), nil, textSessionServerFunc(func(context.Context, http.ResponseWriter, *http.Request) error { return nil }))
		issue := func(body, contentType, accept string) *httptest.ResponseRecorder {
			w := httptest.NewRecorder()
			r := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v3/voice/text/ticket", strings.NewReader(body))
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
		assertErrorResponse(t, issue(`{}`, "application/json", "text/plain"), http.StatusNotAcceptable, voiceapi.CodeBadRequest, "no acceptable response media type; this route serves application/json")
		for range 1024 {
			if w := issue(`{}`, "", ""); w.Code != http.StatusOK {
				t.Fatalf("ticket status = %d %s", w.Code, w.Body)
			}
		}
		w := issue(`{}`, "", "")
		assertErrorResponse(t, w, http.StatusTooManyRequests, voiceapi.CodeRateLimited, "too many pending voice tickets")
		// Tickets live 30 s, so the earliest one frees its slot within that.
		if s, err := strconv.Atoi(w.Header().Get("Retry-After")); err != nil || s < 1 || s > 30 {
			t.Errorf("Retry-After = %q, want 1 to 30", w.Header().Get("Retry-After"))
		}
	})
	t.Run("unavailable backend does not issue tickets", func(t *testing.T) {
		t.Parallel()
		h := NewEmbeddedHandler(testlog.New(t), nil, nil)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/voicegateway/v3/voice/text/ticket", strings.NewReader(`{}`)))
		if w.Code != http.StatusServiceUnavailable {
			t.Fatalf("status = %d", w.Code)
		}
	})
}

func TestTextSessionRoute(t *testing.T) {
	t.Parallel()

	t.Run("unavailable without a text server", func(t *testing.T) {
		t.Parallel()
		handler := NewEmbeddedHandler(testlog.New(t), nil, nil)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/text", http.NoBody))
		if rec.Code != http.StatusServiceUnavailable {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusServiceUnavailable)
		}
	})

	t.Run("requires service authorization", func(t *testing.T) {
		t.Parallel()
		handler, err := NewHandler(testlog.New(t), nil, nil, textSessionServerFunc(func(context.Context, http.ResponseWriter, *http.Request) error {
			t.Error("text session server was called without authorization")
			return nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/text", http.NoBody))
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusUnauthorized)
		}
	})

	t.Run("embedded delegates", func(t *testing.T) {
		t.Parallel()
		called := false
		server := textSessionServerFunc(func(_ context.Context, w http.ResponseWriter, _ *http.Request) error {
			called = true
			w.WriteHeader(http.StatusNoContent)
			return nil
		})
		handler := NewEmbeddedHandler(testlog.New(t), nil, server)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/text", http.NoBody))
		if !called {
			t.Fatal("text session server was not called")
		}
		if rec.Code != http.StatusNoContent {
			t.Fatalf("status = %d, want %d", rec.Code, http.StatusNoContent)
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
				handler := NewEmbeddedHandler(log, nil, textSessionServerFunc(func(_ context.Context, w http.ResponseWriter, r *http.Request) error {
					return tc.serve(log, w, r)
				}))
				req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/text", http.NoBody)
				req.Header.Set("X-Request-ID", "client-id-2")
				handler.ServeHTTP(httptest.NewRecorder(), req)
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, textSessionServerFunc(func(_ context.Context, w http.ResponseWriter, _ *http.Request) error {
			called = true
			w.WriteHeader(http.StatusNoContent)
			return nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/text", http.NoBody)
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
		handler, err := NewHandler(testlog.New(t), cfg.TrustedIssuers, nil, textSessionServerFunc(func(context.Context, http.ResponseWriter, *http.Request) error {
			called = true
			return nil
		}))
		if err != nil {
			t.Fatal(err)
		}
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/voicegateway/v3/voice/text", http.NoBody)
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
