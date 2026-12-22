// External voice gateway token minting and origin validation for Go Mode hosts.

package voicegateway

import (
	"crypto/ed25519"
	"crypto/x509"
	"encoding/json/v2"
	"encoding/pem"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"time"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/oauth"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	"github.com/maruel/apisdkgen/apidto"
)

const voiceTokenTTL = 5 * time.Minute

// TokenMode selects the external voice gateway authorization format.
type TokenMode string

const (
	// TokenModeOAuth issues narrow OAuth 2.0 access tokens.
	TokenModeOAuth TokenMode = "oauth"
	// TokenModeScoped issues scoped Ed25519 service tokens.
	TokenModeScoped TokenMode = "scoped"
)

// Validate rejects unknown token modes.
func (m TokenMode) Validate() error {
	switch m {
	case TokenModeOAuth, TokenModeScoped:
		return nil
	default:
		return errors.New("voice token mode must be scoped or oauth")
	}
}

// NarrowTokenIssuer mints narrow OAuth 2.0 access tokens for an external voice
// gateway.
type NarrowTokenIssuer interface {
	IssueNarrowToken(user oauth.User, audience, scope string, ttl time.Duration) (string, error)
}

// ParseScopedSigningKey parses a PKCS#8 PEM-encoded Ed25519 private key used
// for scoped voice gateway tokens.
func ParseScopedSigningKey(keyPEM []byte) (ed25519.PrivateKey, error) {
	block, rest := pem.Decode(keyPEM)
	if block == nil || block.Type != "PRIVATE KEY" || strings.TrimSpace(string(rest)) != "" {
		return nil, errors.New("voice signing key must be one PKCS#8 PEM private key")
	}
	k, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return nil, fmt.Errorf("parse voice signing key: %w", err)
	}
	key, ok := k.(ed25519.PrivateKey)
	if !ok {
		return nil, errors.New("voice scoped signing key must be Ed25519")
	}
	return key, nil
}

// ValidateExternalOrigins requires secure, fixed origins for an external
// gateway and its issuing host, plus a non-empty instance ID.
func ValidateExternalOrigins(gatewayURL, issuerURL, instanceID string) error {
	if strings.TrimSpace(instanceID) == "" {
		return errors.New("voice gateway instance ID is required")
	}
	for name, raw := range map[string]string{"gateway URL": gatewayURL, "issuer URL": issuerURL} {
		if err := validateSecureOrigin(name, raw); err != nil {
			return err
		}
	}
	return nil
}

func validateSecureOrigin(name, raw string) error {
	u, err := url.Parse(raw)
	if err != nil || u.Hostname() == "" || u.Opaque != "" || u.User != nil || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || (u.Path != "" && u.Path != "/") || u.RawPath != "" {
		return fmt.Errorf("%s must be an absolute origin without credentials, path, query or fragment", name)
	}
	loopback := u.Hostname() == "localhost"
	if ip, err := netip.ParseAddr(u.Hostname()); err == nil {
		loopback = ip.IsLoopback()
	}
	if u.Scheme != "https" && (u.Scheme != "http" || !loopback) {
		return fmt.Errorf("%s requires HTTPS except on loopback", name)
	}
	return nil
}

// TokenIssuer mints short-lived [voicev3.ServiceAuthorization] envelopes for
// an external voice gateway using either narrow OAuth 2.0 tokens or scoped
// Ed25519 tokens.
type TokenIssuer struct {
	serviceKind string
	instanceID  string
	issuerURL   string
	key         ed25519.PrivateKey
	oauth       NarrowTokenIssuer
}

// NewScopedTokenIssuer creates a [TokenIssuer] that signs scoped Ed25519
// service tokens with key.
func NewScopedTokenIssuer(serviceKind, instanceID, issuerURL string, key ed25519.PrivateKey) (*TokenIssuer, error) {
	if strings.TrimSpace(serviceKind) == "" {
		return nil, errors.New("service kind is required")
	}
	if strings.TrimSpace(instanceID) == "" {
		return nil, errors.New("instance ID is required")
	}
	if err := validateSecureOrigin("issuer URL", issuerURL); err != nil {
		return nil, err
	}
	if len(key) != ed25519.PrivateKeySize {
		return nil, errors.New("voice scoped signing key must be an Ed25519 private key")
	}
	return &TokenIssuer{
		serviceKind: serviceKind,
		instanceID:  instanceID,
		issuerURL:   strings.TrimSuffix(issuerURL, "/"),
		key:         key,
	}, nil
}

// NewOAuthTokenIssuer creates a [TokenIssuer] that mints narrow OAuth 2.0
// access tokens through tokens.
func NewOAuthTokenIssuer(serviceKind, instanceID, issuerURL string, tokens NarrowTokenIssuer) (*TokenIssuer, error) {
	if strings.TrimSpace(serviceKind) == "" {
		return nil, errors.New("service kind is required")
	}
	if strings.TrimSpace(instanceID) == "" {
		return nil, errors.New("instance ID is required")
	}
	if err := validateSecureOrigin("issuer URL", issuerURL); err != nil {
		return nil, err
	}
	if tokens == nil {
		return nil, errors.New("OAuth token issuer is required")
	}
	return &TokenIssuer{
		serviceKind: serviceKind,
		instanceID:  instanceID,
		issuerURL:   strings.TrimSuffix(issuerURL, "/"),
		oauth:       tokens,
	}, nil
}

// SigningPublicKey returns the encoded Ed25519 public key for the gateway's
// trusted_issuers configuration, or empty in OAuth mode.
func (t *TokenIssuer) SigningPublicKey() (string, error) {
	if t.oauth != nil {
		return "", nil
	}
	pub, ok := t.key.Public().(ed25519.PublicKey)
	if !ok {
		return "", errors.New("voice scoped signing key has no Ed25519 public key")
	}
	return gomode.EncodeServiceSigningPublicKey(pub)
}

// Issue mints a five-minute [voicev3.ServiceAuthorization] for user.
func (t *TokenIssuer) Issue(user oauth.User) (voicev3.ServiceAuthorization, error) {
	var token string
	var err error
	if t.oauth != nil {
		token, err = t.oauth.IssueNarrowToken(user, gomode.ScopedTokenAudience, DefaultVoiceScope, voiceTokenTTL)
	} else {
		token, err = gomode.IssueServiceScopedToken(&gomode.ScopedTokenClaims{
			ServiceKind:       t.serviceKind,
			ServiceInstanceID: t.instanceID,
			BackendOrigin:     t.issuerURL,
			Subject:           user.ID,
			Capabilities:      []string{DefaultVoiceScope},
			Audience:          gomode.ScopedTokenAudience,
			Expiry:            apidto.FromTime(time.Now().Add(voiceTokenTTL).Truncate(time.Millisecond)), // Truncate so rounding never extends the TTL.
		}, t.key)
	}
	if err != nil {
		return voicev3.ServiceAuthorization{}, err
	}
	return voicev3.ServiceAuthorization{
		Kind:       t.serviceKind,
		InstanceID: t.instanceID,
		BaseURL:    t.issuerURL,
		Token:      token,
	}, nil
}

// ServeToken writes a no-store JSON [voicev3.ServiceAuthorization] for user.
// Callers authenticate the HTTP request before calling ServeToken.
func (t *TokenIssuer) ServeToken(log *slog.Logger, w http.ResponseWriter, r *http.Request, user oauth.User) {
	w.Header().Set("Cache-Control", "no-store")
	auth, err := t.Issue(user)
	if err != nil {
		voiceapi.WriteError(log, w, r, &voiceapi.Error{
			Status:  http.StatusInternalServerError,
			Code:    voiceapi.CodeInternalError,
			Message: "voice token unavailable",
			Cause:   err,
		})
		return
	}
	w.Header().Set("Content-Type", "application/json")
	if err := json.MarshalWrite(w, auth); err != nil {
		log.WarnContext(r.Context(), "write voice gateway token", "err", err)
	}
}
