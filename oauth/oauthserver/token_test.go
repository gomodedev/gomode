// Tests and benchmarks OAuth access-token signing, verification, signing-key lifecycle, and external JWT interoperability.

package oauthserver

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/asn1"
	"encoding/base64"
	"encoding/json/v2"
	"encoding/pem"
	"math/big"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/rsatest"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/oauth"
	v6 "github.com/gomodedev/gomode/oauth/oauthserver/data/v6"
	"github.com/maruel/apisdkgen/apidto"
)

func TestAccessTokenService(t *testing.T) {
	t.Parallel()

	const (
		issuer   = "https://example.test"
		audience = "https://example.test/api/example/v1/mcp"
		scope    = "example:mcp.read example:tasks.read"
	)
	user := oauth.User{ID: "usr_1", Username: "alice", Provider: "github"}

	t.Run("valid issue and verify", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-valid")
		token, err := svc.IssueAccessToken(issuer, user, audience, scope, "grant-1", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken: %v", err)
		}

		// Verify the header alg is ES256 (default key type).
		parts := strings.Split(token, ".")
		headerJSON, err := base64.RawURLEncoding.DecodeString(parts[0])
		if err != nil {
			t.Fatalf("decode header: %v", err)
		}
		if !strings.Contains(string(headerJSON), "\"ES256\"") {
			t.Fatalf("header alg is not ES256: %s", string(headerJSON))
		}

		touched := ""
		claims, err := svc.VerifyAccessToken(token, issuer, audience, time.Now(), func(grantID string, _ time.Time) (bool, string, error) {
			touched = grantID
			return true, "test-client-1", nil
		}, &tokenTestSession{user: user})
		if err != nil {
			t.Fatalf("VerifyAccessToken: %v", err)
		}
		if touched != "grant-1" || claims.Subject != user.ID || claims.User.Username != user.Username || strings.Join(claims.Scopes, " ") != scope || claims.ClientID != "test-client-1" {
			t.Fatalf("claims = %+v, touched = %q", claims, touched)
		}
	})

	t.Run("rejects client that differs from durable grant", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-client-binding")
		token, err := svc.IssueAccessToken(issuer, user, audience, scope, "grant-1", "token-client")
		if err != nil {
			t.Fatalf("IssueAccessToken: %v", err)
		}
		_, err = svc.VerifyAccessToken(token, issuer, audience, time.Now(), activeGrant("grant-client"), &tokenTestSession{user: user})
		if err == nil || !strings.Contains(err.Error(), "token client does not match") {
			t.Fatalf("VerifyAccessToken error = %v", err)
		}
	})

	t.Run("rejects access token without required RFC 9068 claims", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-required-claims")
		now := time.Now()
		token, err := svc.issueAccessTokenAt(&oauth.AccessTokenClaims{
			Issuer: issuer, Subject: user.ID, Audience: audience, Type: accessTokenType,
		}, now, now.Add(time.Hour))
		if err != nil {
			t.Fatalf("issueAccessTokenAt: %v", err)
		}
		_, err = svc.VerifyAccessToken(token, issuer, audience, now, nil, &tokenTestSession{user: user})
		if err == nil || !strings.Contains(err.Error(), "missing required claims") {
			t.Fatalf("VerifyAccessToken error = %v", err)
		}
	})

	t.Run("rejects generic JWT header type for access token", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-header-type")
		now := time.Now()
		token, err := svc.issueTokenAt(&oauth.AccessTokenClaims{
			Issuer: issuer, Subject: user.ID, Audience: audience, ClientID: "test-client-1", JWTID: "test-jti", Type: accessTokenType,
		}, now, now.Add(time.Hour), "JWT")
		if err != nil {
			t.Fatalf("issueTokenAt: %v", err)
		}
		_, err = svc.VerifyAccessToken(token, issuer, audience, now, nil, &tokenTestSession{user: user})
		if err == nil || !strings.Contains(err.Error(), "invalid token header type") {
			t.Fatalf("VerifyAccessToken error = %v", err)
		}
	})

	t.Run("error invalid signature", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-signature")
		token, err := svc.IssueAccessToken(issuer, user, audience, scope, "", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken: %v", err)
		}
		parts := strings.Split(token, ".")
		if parts[2][0] == 'A' {
			parts[2] = "B" + parts[2][1:]
		} else {
			parts[2] = "A" + parts[2][1:]
		}
		token = strings.Join(parts, ".")
		if _, err := svc.VerifyAccessToken(token, issuer, audience, time.Now(), nil, &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "invalid token signature") {
			t.Fatalf("VerifyAccessToken error = %v, want invalid token signature", err)
		}
	})

	t.Run("error wrong key id", func(t *testing.T) {
		t.Parallel()
		issuerSvc := newTestAccessTokenService(t, "kid-issuer")
		verifierSvc := newTestAccessTokenService(t, "kid-verifier")
		token, err := issuerSvc.IssueAccessToken(issuer, user, audience, scope, "", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken: %v", err)
		}
		if _, err := verifierSvc.VerifyAccessToken(token, issuer, audience, time.Now(), nil, &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "unsupported token header") {
			t.Fatalf("VerifyAccessToken error = %v, want unsupported token header", err)
		}
	})

	t.Run("error wrong alg in header", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-wrong-alg")
		token, err := svc.IssueAccessToken(issuer, user, audience, scope, "", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken: %v", err)
		}
		// Replace the alg in the header from ES256 to RS256.
		parts := strings.Split(token, ".")
		headerJSON, err := base64.RawURLEncoding.DecodeString(parts[0])
		if err != nil {
			t.Fatalf("decode header: %v", err)
		}
		tamperedHeader := strings.Replace(string(headerJSON), "\"ES256\"", "\"RS256\"", 1)
		parts[0] = base64.RawURLEncoding.EncodeToString([]byte(tamperedHeader))
		token = strings.Join(parts, ".")
		if _, err := svc.VerifyAccessToken(token, issuer, audience, time.Now(), nil, &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "unsupported token header") {
			t.Fatalf("VerifyAccessToken error = %v, want unsupported token header", err)
		}
	})

	t.Run("error wrong issuer", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-issuer-check")
		token, err := svc.IssueAccessToken(issuer, user, audience, scope, "", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken: %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, "https://wrong.example.com", audience, time.Now(), nil, &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "invalid token issuer") {
			t.Fatalf("VerifyAccessToken error = %v, want invalid token issuer", err)
		}
	})

	t.Run("error wrong audience", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-audience-check")
		token, err := svc.IssueAccessToken(issuer, user, audience, scope, "", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken: %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, issuer, "https://example.test/api/wrong", time.Now(), nil, &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "invalid token audience") {
			t.Fatalf("VerifyAccessToken error = %v, want invalid token audience", err)
		}
	})

	t.Run("error expired", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-expired")
		now := time.Now()
		token, err := svc.issueAccessTokenAt(&oauth.AccessTokenClaims{
			Issuer:   issuer,
			Subject:  user.ID,
			Audience: audience,
			ClientID: "test-client-1",
			JWTID:    "test-jti",
			Username: user.Username,
			Scope:    scope,
			Type:     accessTokenType,
		}, now.Add(-2*time.Hour), now.Add(-time.Hour))
		if err != nil {
			t.Fatalf("issueAccessTokenAt: %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, issuer, audience, now, nil, &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "token is not valid now") {
			t.Fatalf("VerifyAccessToken error = %v, want token is not valid now", err)
		}
	})

	t.Run("token 30s in the future is accepted", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-future-skew")
		now := time.Now()
		token, err := svc.issueAccessTokenAt(&oauth.AccessTokenClaims{
			Issuer:   issuer,
			Subject:  user.ID,
			Audience: audience,
			ClientID: "test-client-1",
			JWTID:    "test-jti",
			Username: user.Username,
			Scope:    scope,
			Type:     accessTokenType,
		}, now.Add(30*time.Second), now.Add(30*time.Second).Add(time.Hour))
		if err != nil {
			t.Fatalf("issueAccessTokenAt: %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, issuer, audience, now, nil, &tokenTestSession{user: user}); err != nil {
			t.Fatalf("VerifyAccessToken: %v", err)
		}
	})

	t.Run("token 2 min in the future is rejected", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-future-reject")
		now := time.Now()
		token, err := svc.issueAccessTokenAt(&oauth.AccessTokenClaims{
			Issuer:   issuer,
			Subject:  user.ID,
			Audience: audience,
			ClientID: "test-client-1",
			JWTID:    "test-jti",
			Username: user.Username,
			Scope:    scope,
			Type:     accessTokenType,
		}, now.Add(2*time.Minute), now.Add(2*time.Minute).Add(time.Hour))
		if err != nil {
			t.Fatalf("issueAccessTokenAt: %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, issuer, audience, now, nil, &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "token is not valid now") {
			t.Fatalf("VerifyAccessToken error = %v, want token is not valid now", err)
		}
	})

	t.Run("token expired 30s ago with skew is accepted", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-expired-skew")
		now := time.Now()
		token, err := svc.issueAccessTokenAt(&oauth.AccessTokenClaims{
			Issuer:   issuer,
			Subject:  user.ID,
			Audience: audience,
			ClientID: "test-client-1",
			JWTID:    "test-jti",
			Username: user.Username,
			Scope:    scope,
			Type:     accessTokenType,
		}, now.Add(-time.Hour), now.Add(-30*time.Second))
		if err != nil {
			t.Fatalf("issueAccessTokenAt: %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, issuer, audience, now, nil, &tokenTestSession{user: user}); err != nil {
			t.Fatalf("VerifyAccessToken: %v", err)
		}
	})

	t.Run("token expired 2 min ago is rejected", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-expired-reject")
		now := time.Now()
		token, err := svc.issueAccessTokenAt(&oauth.AccessTokenClaims{
			Issuer:   issuer,
			Subject:  user.ID,
			Audience: audience,
			ClientID: "test-client-1",
			JWTID:    "test-jti",
			Username: user.Username,
			Scope:    scope,
			Type:     accessTokenType,
		}, now.Add(-time.Hour), now.Add(-2*time.Minute))
		if err != nil {
			t.Fatalf("issueAccessTokenAt: %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, issuer, audience, now, nil, &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "token is not valid now") {
			t.Fatalf("VerifyAccessToken error = %v, want token is not valid now", err)
		}
	})

	t.Run("error inactive grant", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-inactive-grant")
		token, err := svc.IssueAccessToken(issuer, user, audience, scope, "grant-1", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken: %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, issuer, audience, time.Now(), func(string, time.Time) (bool, string, error) { return false, "", nil }, &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "token grant is not active") {
			t.Fatalf("VerifyAccessToken error = %v, want token grant is not active", err)
		}
	})

	t.Run("key rotation", func(t *testing.T) {
		t.Parallel()

		svc := newTestAccessTokenService(t, "")
		oldKID := svc.currentKID

		// Issue token with the initial key.
		tokenOld, err := svc.IssueAccessToken(issuer, user, audience, scope, "grant-1", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken (old): %v", err)
		}
		if _, err := svc.VerifyAccessToken(tokenOld, issuer, audience, time.Now(),
			func(grantID string, _ time.Time) (bool, string, error) {
				return true, "test-client-1", nil
			},
			&tokenTestSession{user: user}); err != nil {
			t.Fatalf("VerifyAccessToken (old key): %v", err)
		}

		// Rotate the key.
		newKID, err := svc.RotateKey()
		if err != nil {
			t.Fatalf("RotateKey: %v", err)
		}
		if newKID == oldKID {
			t.Fatal("RotateKey returned same KID")
		}
		if svc.currentKID != newKID {
			t.Fatalf("currentKID = %q, want %q", svc.currentKID, newKID)
		}
		if _, ok := svc.keys[oldKID]; !ok {
			t.Fatal("old key was removed from active set")
		}
		if _, ok := svc.keys[newKID]; !ok {
			t.Fatal("new key was not added to active set")
		}
		if len(svc.keys) != 2 {
			t.Fatalf("keys count = %d, want 2", len(svc.keys))
		}
		// Verify the new key is ES256.
		if svc.keys[newKID].alg != "ES256" {
			t.Fatalf("new key alg = %q, want ES256", svc.keys[newKID].alg)
		}
		if _, ok := svc.keys[newKID].key.(*ecdsa.PrivateKey); !ok {
			t.Fatal("new key is not ECDSA")
		}

		// Verify oauth.JWK for the new key is EC.
		jwks := svc.JWK()
		for _, jwk := range jwks {
			if jwk.Kid == newKID {
				if jwk.Kty != "EC" {
					t.Fatalf("new key oauth.JWK kty = %q, want EC", jwk.Kty)
				}
				if jwk.Crv != "P-256" {
					t.Fatalf("new key oauth.JWK crv = %q, want P-256", jwk.Crv)
				}
			}
		}

		// Old token should still verify (old key still in map).
		if _, err := svc.VerifyAccessToken(tokenOld, issuer, audience, time.Now(),
			func(grantID string, _ time.Time) (bool, string, error) {
				return true, "test-client-1", nil
			},
			&tokenTestSession{user: user}); err != nil {
			t.Fatalf("VerifyAccessToken (old token after rotate): %v", err)
		}

		// New token should use the rotated key (ES256).
		tokenNew, err := svc.IssueAccessToken(issuer, user, audience, scope, "grant-2", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken (new): %v", err)
		}
		if _, err := svc.VerifyAccessToken(tokenNew, issuer, audience, time.Now(),
			func(grantID string, _ time.Time) (bool, string, error) {
				return true, "test-client-1", nil
			},
			&tokenTestSession{user: user}); err != nil {
			t.Fatalf("VerifyAccessToken (new key): %v", err)
		}

		// Rotate again. Oldest key should still be valid.
		_, err = svc.RotateKey()
		if err != nil {
			t.Fatalf("RotateKey (second): %v", err)
		}
		if len(svc.keys) != 3 {
			t.Fatalf("keys count after second rotate = %d, want 3", len(svc.keys))
		}
		if _, err := svc.VerifyAccessToken(tokenOld, issuer, audience, time.Now(),
			func(grantID string, _ time.Time) (bool, string, error) {
				return true, "test-client-1", nil
			},
			&tokenTestSession{user: user}); err != nil {
			t.Fatalf("VerifyAccessToken (old token after second rotate): %v", err)
		}
	})

	t.Run("mixed RSA and EC JWKS", func(t *testing.T) {
		t.Parallel()

		svc, err := NewAccessTokenService(rsatest.PEM(), "rsa", time.Hour)
		if err != nil {
			t.Fatal(err)
		}
		for range 2 {
			if _, err := svc.RotateKey(); err != nil {
				t.Fatal(err)
			}
		}

		jwks := svc.JWK()
		if len(jwks) != 3 {
			t.Fatalf("jwks count = %d, want 3", len(jwks))
		}
		var rsaCount, ecCount int
		for _, jwk := range jwks {
			switch jwk.Kty {
			case "RSA":
				rsaCount++
				if jwk.N == "" || jwk.E == "" {
					t.Fatalf("RSA oauth.JWK missing n or e: %+v", jwk)
				}
				if jwk.Crv != "" || jwk.X != "" || jwk.Y != "" {
					t.Fatalf("RSA oauth.JWK has EC fields: %+v", jwk)
				}
			case "EC":
				ecCount++
				if jwk.Crv != "P-256" || jwk.X == "" || jwk.Y == "" {
					t.Fatalf("EC oauth.JWK missing crv/x/y: %+v", jwk)
				}
				if jwk.N != "" || jwk.E != "" {
					t.Fatalf("EC oauth.JWK has RSA fields: %+v", jwk)
				}
			default:
				t.Fatalf("unexpected kty: %s", jwk.Kty)
			}
		}
		if rsaCount != 1 {
			t.Fatalf("RSA jwk count = %d, want 1", rsaCount)
		}
		if ecCount != 2 {
			t.Fatalf("EC jwk count = %d, want 2", ecCount)
		}
	})

	t.Run("EC key from PEM", func(t *testing.T) {
		t.Parallel()

		// Generate an EC P-256 key and marshal to PKCS8 PEM.
		ecKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatalf("generate ec key: %v", err)
		}
		pkcs8DER, err := x509.MarshalPKCS8PrivateKey(ecKey)
		if err != nil {
			t.Fatalf("marshal pkcs8: %v", err)
		}
		keyPEM := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: pkcs8DER})

		svc, err := NewAccessTokenService(keyPEM, "pem-ec-kid", time.Hour)
		if err != nil {
			t.Fatalf("NewAccessTokenService (EC PEM): %v", err)
		}
		if svc.keys["pem-ec-kid"].alg != "ES256" {
			t.Fatalf("EC PEM key alg = %q, want ES256", svc.keys["pem-ec-kid"].alg)
		}

		token, err := svc.IssueAccessToken(issuer, user, audience, scope, "grant-ec-pem", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken (EC PEM): %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, issuer, audience, time.Now(),
			func(grantID string, _ time.Time) (bool, string, error) {
				return true, "test-client-1", nil
			},
			&tokenTestSession{user: user}); err != nil {
			t.Fatalf("VerifyAccessToken (EC PEM key): %v", err)
		}
	})

	t.Run("RSA key from PEM", func(t *testing.T) {
		t.Parallel()

		svc, err := NewAccessTokenService(rsatest.PEM(), "pem-rsa-kid", time.Hour)
		if err != nil {
			t.Fatalf("NewAccessTokenService (RSA PEM): %v", err)
		}
		if svc.keys["pem-rsa-kid"].alg != "RS256" {
			t.Fatalf("RSA PEM key alg = %q, want RS256", svc.keys["pem-rsa-kid"].alg)
		}

		token, err := svc.IssueAccessToken(issuer, user, audience, scope, "grant-rsa-pem", "test-client-1")
		if err != nil {
			t.Fatalf("IssueAccessToken (RSA PEM): %v", err)
		}
		if _, err := svc.VerifyAccessToken(token, issuer, audience, time.Now(),
			func(grantID string, _ time.Time) (bool, string, error) {
				return true, "test-client-1", nil
			},
			&tokenTestSession{user: user}); err != nil {
			t.Fatalf("VerifyAccessToken (RSA PEM key): %v", err)
		}
	})

	t.Run("error empty PEM", func(t *testing.T) {
		t.Parallel()

		if _, err := NewAccessTokenService(nil, "kid-empty", time.Hour); err == nil {
			t.Fatal("NewAccessTokenService(nil) = nil error, want error")
		}
	})

	t.Run("ES token signature is raw R||S", func(t *testing.T) {
		t.Parallel()

		// RFC 7518 §3.4: the ES* signature is a fixed-size R||S concatenation, not
		// ASN.1/DER. These tokens are verified by third parties through the
		// published JWKS, so the wire format is part of the contract.
		for _, tc := range []struct {
			alg     string
			sigSize int
			crv     string
		}{
			{"ES256", 64, "P-256"},
			{"ES384", 96, "P-384"},
			{"ES512", 132, "P-521"},
		} {
			svc := newTestAccessTokenService(t, "")
			kid, err := svc.RotateKeyWithAlg(tc.alg)
			if err != nil {
				t.Fatalf("RotateKeyWithAlg(%s): %v", tc.alg, err)
			}
			token, err := svc.IssueAccessToken(issuer, user, audience, scope, "grant-"+tc.alg, "test-client-1")
			if err != nil {
				t.Fatalf("IssueAccessToken(%s): %v", tc.alg, err)
			}
			parts := strings.Split(token, ".")
			sig, err := base64.RawURLEncoding.DecodeString(parts[2])
			if err != nil {
				t.Fatalf("decode %s signature: %v", tc.alg, err)
			}
			if len(sig) != tc.sigSize {
				t.Errorf("%s signature = %d bytes, want %d (raw R||S, not DER)", tc.alg, len(sig), tc.sigSize)
			}
			// A DER signature starts with the SEQUENCE tag 0x30; raw R||S must not
			// be parseable as one.
			if _, err := asn1.Unmarshal(sig, &struct{ R, S *big.Int }{}); err == nil {
				t.Errorf("%s signature parsed as ASN.1 DER, want raw R||S", tc.alg)
			}
			// The published JWK must name the curve the key actually uses.
			var found bool
			for _, jwk := range svc.JWK() {
				if jwk.Kid != kid {
					continue
				}
				found = true
				if jwk.Crv != tc.crv || jwk.Alg != tc.alg {
					t.Errorf("%s jwk = crv %q alg %q, want %q/%q", tc.alg, jwk.Crv, jwk.Alg, tc.crv, tc.alg)
				}
			}
			if !found {
				t.Errorf("%s: kid %q missing from JWKS", tc.alg, kid)
			}
			if _, err := svc.VerifyAccessToken(token, issuer, audience, time.Now(),
				func(string, time.Time) (bool, string, error) { return true, "test-client-1", nil },
				&tokenTestSession{user: user}); err != nil {
				t.Errorf("VerifyAccessToken(%s): %v", tc.alg, err)
			}
		}
	})

	t.Run("EC PEM key takes its curve's alg", func(t *testing.T) {
		t.Parallel()

		// A curve-blind mapping reported ES256 for every EC key, mislabelling the
		// token header and JWKS for P-384/P-521 (RFC 7518 §3.4).
		for _, tc := range []struct {
			curve elliptic.Curve
			alg   string
		}{
			{elliptic.P256(), "ES256"},
			{elliptic.P384(), "ES384"},
			{elliptic.P521(), "ES512"},
		} {
			ecKey, err := ecdsa.GenerateKey(tc.curve, rand.Reader)
			if err != nil {
				t.Fatalf("generate %s key: %v", tc.alg, err)
			}
			pkcs8DER, err := x509.MarshalPKCS8PrivateKey(ecKey)
			if err != nil {
				t.Fatalf("marshal pkcs8: %v", err)
			}
			keyPEM := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: pkcs8DER})
			svc, err := NewAccessTokenService(keyPEM, "pem-kid", time.Hour)
			if err != nil {
				t.Fatalf("NewAccessTokenService(%s): %v", tc.alg, err)
			}
			if got := svc.keys["pem-kid"].alg; got != tc.alg {
				t.Errorf("%s PEM key alg = %q, want %q", tc.curve.Params().Name, got, tc.alg)
			}
		}
	})
	t.Run("IssueClientCredentialsAccessToken", testIssueClientCredentialsAccessToken)

	t.Run("ServeJWKS and ServeDiscoveryMetadata", func(t *testing.T) {
		t.Parallel()
		svc, err := NewAccessTokenService(rsatest.PEM(), "kid-serve", time.Hour)
		if err != nil {
			t.Fatalf("NewAccessTokenService: %v", err)
		}
		log := testlog.New(t)

		jwksRec := httptest.NewRecorder()
		svc.ServeJWKS(log, jwksRec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/oauth/jwks", http.NoBody))
		if jwksRec.Code != http.StatusOK {
			t.Fatalf("ServeJWKS status = %d, want 200", jwksRec.Code)
		}
		if ct := jwksRec.Header().Get("Content-Type"); ct != "application/json" {
			t.Fatalf("ServeJWKS Content-Type = %q, want application/json", ct)
		}
		var set oauth.JWKSet
		if err := json.Unmarshal(jwksRec.Body.Bytes(), &set); err != nil {
			t.Fatalf("decode JWKS: %v", err)
		}
		if len(set.Keys) != 1 || set.Keys[0].Kid != "kid-serve" {
			t.Fatalf("JWKS keys = %+v, want single kid-serve", set.Keys)
		}

		metaRec := httptest.NewRecorder()
		ServeDiscoveryMetadata(log, metaRec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/.well-known/oauth-authorization-server", http.NoBody), issuer+"/", []string{"voice"})
		if metaRec.Code != http.StatusOK {
			t.Fatalf("ServeDiscoveryMetadata status = %d, want 200", metaRec.Code)
		}
		var meta oauth.AuthorizationServerMetadata
		if err := json.Unmarshal(metaRec.Body.Bytes(), &meta); err != nil {
			t.Fatalf("decode metadata: %v", err)
		}
		if meta.Issuer != issuer || meta.JWKSURI != issuer+"/oauth/jwks" || !slices.Equal(meta.ScopesSupported, []string{"voice"}) {
			t.Fatalf("metadata = %+v", meta)
		}
	})
}

// tokenTestSession is a minimal SessionManager for token tests.
// The fixture account is immutable; authority checks reject other identities.
type tokenTestSession struct {
	user oauth.User
}

func (s *tokenTestSession) WithUserAuthority(u oauth.User, publish func() error) error {
	if u.ID != s.user.ID || u.Authority != s.user.Authority {
		return ErrUserAuthority
	}
	return publish()
}

func (s *tokenTestSession) CurrentUser(ctx context.Context) (oauth.User, bool) {
	return s.user, true
}

func (s *tokenTestSession) AttachUser(ctx context.Context, u oauth.User) context.Context {
	return ctx
}

func (s *tokenTestSession) FindUser(id string) (oauth.User, bool) {
	if id == s.user.ID {
		return s.user, true
	}
	return oauth.User{}, false
}

func (s *tokenTestSession) EndSession(ctx context.Context, r *http.Request, u oauth.User) (redirectURL string) {
	return ""
}

// testSigningKeyPEM is one ephemeral EC P-256 signing key, PEM-encoded, shared
// across tests. Tests only read it, so a single key is safe under parallelism.
var testSigningKeyPEM = func() []byte {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		panic("generate test signing key: " + err.Error())
	}
	der, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		panic("marshal test signing key: " + err.Error())
	}
	return pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})
}()

func newTestAccessTokenService(t *testing.T, kid string) *AccessTokenService {
	svc, err := NewAccessTokenService(testSigningKeyPEM, kid, time.Hour)
	if err != nil {
		t.Fatalf("NewAccessTokenService: %v", err)
	}
	return svc
}

func testIssueClientCredentialsAccessToken(t *testing.T) {
	t.Parallel()

	const (
		issuer   = "https://example.test"
		audience = "https://example.test/resource"
		scope    = "read write"
	)
	_, jwk := testDPoPRSAKeyPair(t)

	t.Run("bearer token verifies without a session", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-m2m")
		token, err := svc.IssueClientCredentialsAccessToken(issuer, "test-client-1", audience, scope, "grant-1", "")
		if err != nil {
			t.Fatalf("IssueClientCredentialsAccessToken: %v", err)
		}
		touched := ""
		claims, err := svc.VerifyAccessToken(token, issuer, audience, time.Now(), func(grantID string, _ time.Time) (bool, string, error) {
			touched = grantID
			return true, "test-client-1", nil
		}, nil)
		if err != nil {
			t.Fatalf("VerifyAccessToken: %v", err)
		}
		if touched != "grant-1" || claims.Subject != "test-client-1" || claims.ClientID != "test-client-1" || claims.User != (oauth.User{}) || strings.Join(claims.Scopes, " ") != scope {
			t.Fatalf("claims = %+v", claims)
		}
	})

	t.Run("dpop token binds the confirmation claim", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-m2m-dpop")
		jkt, err := JWKThumbprint(jwk)
		if err != nil {
			t.Fatalf("JWKThumbprint: %v", err)
		}
		token, err := svc.IssueClientCredentialsAccessToken(issuer, "test-client-1", audience, scope, "grant-2", jkt)
		if err != nil {
			t.Fatalf("IssueClientCredentialsAccessToken: %v", err)
		}
		claims, err := svc.VerifyAccessToken(token, issuer, audience, time.Now(), func(string, time.Time) (bool, string, error) {
			return true, "test-client-1", nil
		}, nil)
		if err != nil {
			t.Fatalf("VerifyAccessToken: %v", err)
		}
		if claims.Confirmation == nil || claims.Confirmation.JKT != jkt {
			t.Fatalf("confirmation = %+v", claims.Confirmation)
		}
	})

	t.Run("empty client ID is rejected", func(t *testing.T) {
		t.Parallel()
		svc := newTestAccessTokenService(t, "kid-m2m-empty")
		if _, err := svc.IssueClientCredentialsAccessToken(issuer, "", audience, scope, "", ""); err == nil {
			t.Fatal("empty client ID unexpectedly accepted")
		}
	})
}

func BenchmarkAccessTokenIssue(b *testing.B) {
	service, err := NewAccessTokenService(testSigningKeyPEM, "benchmark-key", time.Hour)
	if err != nil {
		b.Fatal(err)
	}
	user := oauth.User{ID: "benchmark-user", Username: "alice"}
	b.ReportAllocs()
	for b.Loop() {
		if _, err := service.IssueAccessToken(testBaseURL, user, testResourceURL, "read", "benchmark-grant", "benchmark-client"); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkAccessTokenVerify(b *testing.B) {
	service, err := NewAccessTokenService(testSigningKeyPEM, "benchmark-key", time.Hour)
	if err != nil {
		b.Fatal(err)
	}
	user := oauth.User{ID: "benchmark-user", Username: "alice"}
	token, err := service.IssueAccessToken(testBaseURL, user, testResourceURL, "read", "benchmark-grant", "benchmark-client")
	if err != nil {
		b.Fatal(err)
	}
	session := &tokenTestSession{user: user}
	now := time.Now()
	b.ReportAllocs()
	for b.Loop() {
		if _, err := service.VerifyAccessToken(token, testBaseURL, testResourceURL, now, activeGrant("benchmark-client"), session); err != nil {
			b.Fatal(err)
		}
	}
}

func TestAccessTokenSigningKeyLifecycle(t *testing.T) {
	t.Parallel()

	t.Run("lifecycle", func(t *testing.T) {
		t.Parallel()

		const (
			issuer   = "https://example.test"
			audience = issuer + "/api/example/v1/mcp"
			clientID = "client-1"
			grantID  = "grant-1"
		)
		now := time.Now().Truncate(time.Second)
		ttl := time.Hour
		path := t.TempDir() + "/oauth.json"
		key1 := generateTestSigningKeyPEM(t)
		key2 := generateTestSigningKeyPEM(t)
		user := oauth.User{ID: "user-1", Username: "alice"}

		state1, err := LoadStore(path)
		if err != nil {
			t.Fatalf("LoadStore first start: %v", err)
		}
		service1, err := configureAccessTokenService(state1, key1, "key-1", ttl, now)
		if err != nil {
			t.Fatalf("configure first signing key: %v", err)
		}
		token1, err := service1.IssueAccessToken(issuer, user, audience, "read", grantID, clientID)
		if err != nil {
			t.Fatalf("issue token with first key: %v", err)
		}

		state2, err := LoadStore(path)
		if err != nil {
			t.Fatalf("LoadStore rotation restart: %v", err)
		}
		service2, err := configureAccessTokenService(state2, key2, "key-2", ttl, now.Add(time.Minute))
		if err != nil {
			t.Fatalf("configure rotated signing key: %v", err)
		}
		if got := jwkIDs(service2.JWK()); !slices.Equal(got, []string{"key-1", "key-2"}) {
			t.Fatalf("rotated JWKS key IDs = %v", got)
		}
		claims, err := service2.VerifyAccessToken(token1, issuer, audience, now.Add(time.Minute), activeGrant(clientID), &tokenTestSession{user: user})
		if err != nil {
			t.Fatalf("verify pre-rotation token after restart: %v", err)
		}
		if claims.ClientID != clientID {
			t.Fatalf("verified client ID = %q, want %q", claims.ClientID, clientID)
		}
		if _, err := configureAccessTokenService(state2, key1, "key-1", ttl, now.Add(2*time.Minute)); err == nil {
			t.Fatal("reactivating a retired signing key succeeded")
		}

		retiredAt := now.Add(ttl + tokenClockSkew + 2*time.Minute)
		state3, err := LoadStore(path)
		if err != nil {
			t.Fatalf("LoadStore retirement restart: %v", err)
		}
		service3, err := configureAccessTokenService(state3, key2, "key-2", ttl, retiredAt)
		if err != nil {
			t.Fatalf("configure after retirement: %v", err)
		}
		if got := jwkIDs(service3.JWK()); !slices.Equal(got, []string{"key-2"}) {
			t.Fatalf("retired JWKS key IDs = %v", got)
		}
		if _, err := service3.VerifyAccessToken(token1, issuer, audience, retiredAt, activeGrant(clientID), &tokenTestSession{user: user}); err == nil || !strings.Contains(err.Error(), "unsupported token header") {
			t.Fatalf("verify retired-key token error = %v", err)
		}
	})

	t.Run("RejectsUnsafeState", testAccessTokenSigningKeyLifecycleRejectsUnsafeState)
	t.Run("RFC9068AccessTokenExternalVerification", testRFC9068AccessTokenExternalVerification)
}

func testAccessTokenSigningKeyLifecycleRejectsUnsafeState(t *testing.T) {
	t.Parallel()

	now := time.Now()
	key1 := generateTestSigningKeyPEM(t)
	key2 := generateTestSigningKeyPEM(t)
	state := newEmptyStore("")
	if _, err := configureAccessTokenService(state, key1, "same-kid", time.Hour, now); err != nil {
		t.Fatalf("configure initial key: %v", err)
	}
	if _, err := configureAccessTokenService(state, key2, "same-kid", time.Hour, now); err == nil {
		t.Fatal("same KID with different key material succeeded")
	}

	state = newEmptyStore("")
	state.currentSigningKID = "key-0"
	state.accessTokenSigningKeys = make([]v6.SigningKey, maxAccessTokenSigningKeys)
	for i := range maxAccessTokenSigningKeys {
		state.accessTokenSigningKeys[i] = v6.SigningKey{
			KID:           "key-" + big.NewInt(int64(i)).String(),
			PrivateKeyPEM: string(key1),
			VerifyUntil:   apidto.FromTime(now.Add(time.Hour)),
		}
	}
	state.accessTokenSigningKeys[0].VerifyUntil = apidto.FromTime(time.Time{})
	if _, err := configureAccessTokenService(state, key2, "overflow", time.Hour, now); err == nil || !strings.Contains(err.Error(), "20-key limit") {
		t.Fatalf("capacity error = %v", err)
	}
}

func testRFC9068AccessTokenExternalVerification(t *testing.T) {
	t.Parallel()

	const (
		issuer   = "https://example.test"
		audience = issuer + "/api/example/v1/mcp"
		clientID = "client-1"
	)
	service := newTestAccessTokenService(t, "external-key")
	token, err := service.IssueDPoPAccessToken(issuer, oauth.User{ID: "user-1", Username: "alice"}, audience, "read create", "grant-1", "dpop-thumbprint", clientID)
	if err != nil {
		t.Fatalf("IssueDPoPAccessToken: %v", err)
	}
	claims := externallyVerifyES256AccessToken(t, token, service.JWK())
	if claims.Issuer != issuer || claims.Audience != audience || claims.Subject != "user-1" || claims.ClientID != clientID || claims.JWTID == "" || claims.IssuedAt == 0 || claims.Expiry <= claims.IssuedAt {
		t.Fatalf("RFC 9068 claims = %+v", claims)
	}
	if claims.Scope != "read create" || claims.Confirmation == nil || claims.Confirmation.JKT != "dpop-thumbprint" {
		t.Fatalf("authorization claims = %+v", claims)
	}
}

func externallyVerifyES256AccessToken(t *testing.T, raw string, jwks []oauth.JWK) oauth.AccessTokenClaims {
	parts := strings.Split(raw, ".")
	if len(parts) != 3 {
		t.Fatalf("JWT parts = %d", len(parts))
	}
	decode := func(part string) []byte {
		value, err := base64.RawURLEncoding.DecodeString(part)
		if err != nil {
			t.Fatalf("decode JWT part: %v", err)
		}
		return value
	}
	var header oauth.JWTHeader
	if err := json.Unmarshal(decode(parts[0]), &header); err != nil {
		t.Fatalf("decode JWT header: %v", err)
	}
	if header.Alg != "ES256" || header.Typ != accessTokenHeaderTyp || header.KID == "" {
		t.Fatalf("JWT header = %+v", header)
	}
	var jwk oauth.JWK
	for i := range jwks {
		if jwks[i].Kid == header.KID {
			jwk = jwks[i]
			break
		}
	}
	x := decode(jwk.X)
	y := decode(jwk.Y)
	encodedKey := make([]byte, 1+len(x)+len(y))
	encodedKey[0] = 4
	copy(encodedKey[1:], x)
	copy(encodedKey[1+len(x):], y)
	publicKey, err := ecdsa.ParseUncompressedPublicKey(elliptic.P256(), encodedKey)
	if err != nil {
		t.Fatalf("parse external JWK: %v", err)
	}
	signature := decode(parts[2])
	if len(signature) != 64 {
		t.Fatalf("ES256 signature length = %d", len(signature))
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if !ecdsa.Verify(publicKey, digest[:], new(big.Int).SetBytes(signature[:32]), new(big.Int).SetBytes(signature[32:])) {
		t.Fatal("external ES256 verification failed")
	}
	var claims oauth.AccessTokenClaims
	if err := json.Unmarshal(decode(parts[1]), &claims); err != nil {
		t.Fatalf("decode JWT claims: %v", err)
	}
	return claims
}

func generateTestSigningKeyPEM(t *testing.T) []byte {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate signing key: %v", err)
	}
	der, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatalf("marshal signing key: %v", err)
	}
	return pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})
}

func jwkIDs(jwks []oauth.JWK) []string {
	ids := make([]string, len(jwks))
	for i := range jwks {
		ids[i] = jwks[i].Kid
	}
	return ids
}

func activeGrant(clientID string) GrantTouchFunc {
	return func(string, time.Time) (bool, string, error) { return true, clientID, nil }
}
