// Tests for external voice gateway token minting and origin validation.

package voicegateway

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/x509"
	"encoding/json/v2"
	"encoding/pem"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/oauth"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

type stubNarrowIssuer struct {
	token string
	err   error
	got   struct {
		user     oauth.User
		audience string
		scope    string
		ttl      time.Duration
	}
}

func (s *stubNarrowIssuer) IssueNarrowToken(user oauth.User, audience, scope string, ttl time.Duration) (string, error) {
	s.got.user = user
	s.got.audience = audience
	s.got.scope = scope
	s.got.ttl = ttl
	return s.token, s.err
}

func TestTokenMode(t *testing.T) {
	t.Parallel()
	for _, m := range []TokenMode{TokenModeOAuth, TokenModeScoped} {
		if err := m.Validate(); err != nil {
			t.Errorf("Validate(%q) = %v", m, err)
		}
	}
	if err := TokenMode("bogus").Validate(); err == nil {
		t.Error("expected error for unknown token mode")
	}
}

func TestValidateExternalOrigins(t *testing.T) {
	t.Parallel()
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		for _, tc := range []struct{ gw, issuer, id string }{
			{"https://voice.example.com", "https://app.example.com", "inst-1"},
			{"http://localhost:8080", "http://127.0.0.1:3000/", "inst-2"},
		} {
			if err := ValidateExternalOrigins(tc.gw, tc.issuer, tc.id); err != nil {
				t.Errorf("ValidateExternalOrigins(%q, %q, %q) = %v", tc.gw, tc.issuer, tc.id, err)
			}
		}
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		for _, tc := range []struct{ gw, issuer, id string }{
			{"https://voice.example.com", "https://app.example.com", ""},
			{"http://voice.example.com", "https://app.example.com", "inst"},
			{"https://voice.example.com/path", "https://app.example.com", "inst"},
			{"https://user@voice.example.com", "https://app.example.com", "inst"},
			{"https://voice.example.com?q=1", "https://app.example.com", "inst"},
		} {
			if err := ValidateExternalOrigins(tc.gw, tc.issuer, tc.id); err == nil {
				t.Errorf("expected error for (%q, %q, %q)", tc.gw, tc.issuer, tc.id)
			}
		}
	})
}

func TestParseScopedSigningKey(t *testing.T) {
	t.Parallel()
	_, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKCS8PrivateKey(priv)
	if err != nil {
		t.Fatal(err)
	}
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})

	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		got, err := ParseScopedSigningKey(pemBytes)
		if err != nil {
			t.Fatal(err)
		}
		if !got.Equal(priv) {
			t.Fatal("parsed key does not match original")
		}
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		if _, err := ParseScopedSigningKey([]byte("not a pem")); err == nil {
			t.Fatal("expected error for invalid PEM")
		}
		trailing := append(append([]byte(nil), pemBytes...), []byte("extra")...)
		if _, err := ParseScopedSigningKey(trailing); err == nil {
			t.Fatal("expected error for trailing PEM data")
		}
	})
}

func TestTokenIssuer(t *testing.T) {
	t.Parallel()

	t.Run("scoped", func(t *testing.T) {
		t.Parallel()
		pub, priv, err := ed25519.GenerateKey(rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		issuer, err := NewScopedTokenIssuer("caic", "inst-1", "https://caic.example.com/", priv)
		if err != nil {
			t.Fatal(err)
		}
		pubStr, err := issuer.SigningPublicKey()
		if err != nil || pubStr == "" {
			t.Fatalf("SigningPublicKey = %q, %v", pubStr, err)
		}
		parsedPub, err := gomode.ParseServiceSigningPublicKey(pubStr)
		if err != nil || !parsedPub.Equal(pub) {
			t.Fatalf("parsed public key mismatch: %v", err)
		}

		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/token", http.NoBody)
		w := httptest.NewRecorder()
		issuer.ServeToken(testlog.New(t), w, req, oauth.User{ID: "u-1"})
		if w.Code != http.StatusOK || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("status=%d cc=%q body=%s", w.Code, w.Header().Get("Cache-Control"), w.Body.String())
		}
		var out voicev3.ServiceAuthorization
		if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
			t.Fatal(err)
		}
		if out.Kind != "caic" || out.InstanceID != "inst-1" || out.BaseURL != "https://caic.example.com" || out.Token == "" {
			t.Fatalf("unexpected authorization: %+v", out)
		}
		claims, err := gomode.VerifyServiceScopedToken(out.Token, pub, gomode.ScopedTokenAudience)
		if err != nil {
			t.Fatalf("verify scoped token: %v", err)
		}
		if claims.Subject != "u-1" || claims.ServiceKind != "caic" || claims.ServiceInstanceID != "inst-1" {
			t.Fatalf("unexpected claims: %+v", claims)
		}
	})

	t.Run("oauth", func(t *testing.T) {
		t.Parallel()
		stub := &stubNarrowIssuer{token: "issued-value"}
		issuer, err := NewOAuthTokenIssuer("mddb", "inst-2", "https://mddb.example.com", stub)
		if err != nil {
			t.Fatal(err)
		}
		if pub, err := issuer.SigningPublicKey(); err != nil || pub != "" {
			t.Fatalf("oauth SigningPublicKey = %q, %v; want empty", pub, err)
		}
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/token", http.NoBody)
		w := httptest.NewRecorder()
		issuer.ServeToken(testlog.New(t), w, req, oauth.User{ID: "u-2"})
		if w.Code != http.StatusOK {
			t.Fatalf("status=%d body=%s", w.Code, w.Body.String())
		}
		var out voicev3.ServiceAuthorization
		if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
			t.Fatal(err)
		}
		if out.Token != "issued-value" || stub.got.user.ID != "u-2" || stub.got.audience != gomode.ScopedTokenAudience || stub.got.scope != DefaultVoiceScope {
			t.Fatalf("got out=%+v stub=%+v", out, stub.got)
		}
	})

	t.Run("error", func(t *testing.T) {
		t.Parallel()
		stub := &stubNarrowIssuer{err: errors.New("signer down")}
		issuer, err := NewOAuthTokenIssuer("mddb", "inst-2", "https://mddb.example.com", stub)
		if err != nil {
			t.Fatal(err)
		}
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/token", http.NoBody)
		w := httptest.NewRecorder()
		issuer.ServeToken(testlog.New(t), w, req, oauth.User{ID: "u-3"})
		if w.Code != http.StatusInternalServerError {
			t.Fatalf("status=%d, want 500", w.Code)
		}
	})
}
