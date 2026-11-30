// Tests for OAuth durable authorization state storage.

package oauthserver

import (
	jsonv1 "encoding/json"
	"encoding/json/v2"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gomodedev/gomode/oauth"
	v5 "github.com/gomodedev/gomode/oauth/oauthserver/data/v5"
	v6 "github.com/gomodedev/gomode/oauth/oauthserver/data/v6"
	"github.com/maruel/apisdkgen/apitime"
)

func TestStore(t *testing.T) {
	t.Parallel()
	t.Run("private signing state", testStorePrivacy)
	t.Run("native publication failure", testStorePublicationFailure)
	t.Run("RevokeAllUserGrants persistence failures preserve one coherent state", func(t *testing.T) {
		t.Parallel()
		path := t.TempDir() + "/oauth.json"
		store, err := LoadStore(path)
		if err != nil {
			t.Fatal(err)
		}
		expires := time.Now().Add(time.Hour)
		store.Codes["code"] = v6.Code{UserID: "user", Authority: "generation", ExpiresAt: apitime.FromTime(expires)}
		store.Consents["consent"] = v6.ConsentParams{UserID: "user", Authority: "generation", ExpiresAt: apitime.FromTime(expires)}
		store.Grants["grant"] = v6.Grant{ID: "grant", UserID: "user", Authority: "generation", ExpiresAt: apitime.FromTime(expires)}
		store.RefreshTokens["refresh"] = v6.RefreshToken{GrantID: "grant", UserID: "user", ExpiresAt: apitime.FromTime(expires)}
		if err := store.Save(); err != nil {
			t.Fatal(err)
		}
		restore := blockStorePublication(t, path)
		server := &Server{state: store, session: &testSessionManager{users: map[string]oauth.User{"user": {ID: "user"}}}}
		if err := server.RevokeAllUserGrants("user"); err == nil {
			t.Fatal("expected persistence failure")
		}
		restore()
		disk, err := LoadStore(path)
		if err != nil {
			t.Fatal(err)
		}
		for _, state := range []*Store{store, disk} {
			if len(state.Codes) != 1 || len(state.Consents) != 1 || !state.Grants["grant"].RevokedAt.IsZero() || !state.RefreshTokens["refresh"].RevokedAt.IsZero() {
				t.Fatal("failed replacement partially revoked authority")
			}
		}
	})

	t.Run("version five fixture migrates and preserves restart and disk shape", func(t *testing.T) {
		t.Parallel()
		// These literal fixtures define the version 5 and version 6 storage
		// formats; version 6 is version 5 after migration.
		fixture, err := os.ReadFile("testdata/store_v5.json")
		if err != nil {
			t.Fatal(err)
		}
		migrated, err := os.ReadFile("testdata/store_v6.json")
		if err != nil {
			t.Fatal(err)
		}
		path := filepath.Join(t.TempDir(), "oauth.json")
		if err := os.WriteFile(path, fixture, 0o600); err != nil { //nolint:gosec // fixture and destination are test-controlled.
			t.Fatal(err)
		}
		store, err := LoadStore(path)
		if err != nil {
			t.Fatal(err)
		}
		if store.Codes["code-digest"].CodeChallenge != "pkce-challenge" || store.Consents["consent-digest"].Params["client_id"] != "client" {
			t.Fatal("pending authorizations lost")
		}
		if store.DeviceCodes["device-digest"].UserCodeKey != "user-code-digest" || store.DeviceCodes["null"] != nil {
			t.Fatal("device records changed")
		}
		if store.currentSigningKID != "current" || len(store.accessTokenSigningKeys) != 2 || store.accessTokenSigningKeys[1].VerifyUntil.IsZero() {
			t.Fatal("signing key overlap lost")
		}
		if store.RefreshTokens["refresh-digest"].UsedAt.IsZero() || store.Grants["grant"].RevokedAt.IsZero() || len(store.DPoPProofs) != 1 || len(store.DPoPNonces) != 1 || len(store.ClientAssertionJTIs) != 1 {
			t.Fatal("token lifecycle or replay state lost")
		}
		// Runtime-only client metadata never enters the disk contract.
		client := store.Clients["client"]
		client.JWKS = []oauth.JWK{{Kty: "RSA"}}
		client.JWKSURI = "https://client.example/jwks"
		store.Clients["client"] = client
		for range 2 {
			if err := store.Save(); err != nil {
				t.Fatal(err)
			}
			encoded, err := os.ReadFile(path) //nolint:gosec // path is test-controlled.
			if err != nil {
				t.Fatal(err)
			}
			var want, got any
			if err := json.Unmarshal(migrated, &want); err != nil {
				t.Fatal(err)
			}
			if err := json.Unmarshal(encoded, &got); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(got, want) {
				t.Fatalf("disk shape changed: %s", encoded)
			}
			store, err = LoadStore(path)
			if err != nil {
				t.Fatal(err)
			}
		}
	})

	t.Run("released encoder output", func(t *testing.T) {
		t.Parallel()
		at := time.Date(2026, 1, 1, 0, 0, 0, 123456789, time.UTC)
		future := time.Date(2100, 1, 1, 0, 0, 0, 0, time.UTC)
		old := v5.Store{
			Version: 5,
			Clients: map[string]v5.Client{
				"client": {ID: "client", Name: "<Fixture> & client", RedirectURIs: []string{"https://client.example/callback"}, TokenEndpointAuthMethod: "none", GrantTypes: []string{"authorization_code"}, CreatedAt: at, Provenance: v5.ClientProvenanceDynamic},
				"empty":  {ID: "empty", RedirectURIs: []string{}, TokenEndpointAuthMethod: "none", CreatedAt: at},
				"nil":    {ID: "nil", TokenEndpointAuthMethod: "none", CreatedAt: at},
			},
			RefreshTokens: map[string]v5.RefreshToken{
				"used": {GrantID: "grant", UserID: "user", ClientID: "client", Resource: "https://host.example/mcp", Scope: "read", DPoPJKT: "thumbprint", ExpiresAt: future, UsedAt: at, RevokedAt: at},
				"live": {GrantID: "grant", UserID: "user", ClientID: "client", ExpiresAt: future},
			},
			Grants: map[string]v5.Grant{
				"grant": {Authority: "generation", ID: "grant", UserID: "user", ClientID: "client", ClientName: "Fixture", Resource: "https://host.example/mcp", Scope: "read", CreatedAt: at, LastUsedAt: at, ExpiresAt: future},
			},
			Codes: map[string]v5.Code{
				"code": {Authority: "generation", UserID: "user", ClientID: "client", RedirectURI: "https://client.example/callback", CodeChallenge: "challenge", Scope: "read", ExpiresAt: future},
			},
			Consents: map[string]v5.ConsentParams{
				"params": {UserID: "user", Params: map[string]string{"client_id": "client", "state": "é"}, ExpiresAt: future},
				"empty":  {UserID: "user", Params: map[string]string{}, ExpiresAt: future},
				"nil":    {UserID: "user", ExpiresAt: future},
			},
			DeviceCodes: map[string]*v5.DeviceCode{
				"device": {UserCodeKey: "user-code", ClientID: "client", Scope: "read", UserID: "user", Status: "approved", ExpiresAt: future, IssuedAt: at},
				"null":   nil,
			},
			DPoPProofs:             map[string]time.Time{"proof": future},
			DPoPNonces:             map[string]time.Time{},
			ClientAssertionJTIs:    map[string]time.Time{"assertion": future},
			AccessTokenSigningKeys: []v5.SigningKey{{KID: "current", PrivateKeyPEM: "test-only key"}, {KID: "retired", PrivateKeyPEM: "test-only key", VerifyUntil: future}},
			CurrentSigningKID:      "current",
		}
		// v0.6.0 wrote version 5 with this encoding/json v1 call.
		raw, err := jsonv1.MarshalIndent(&old, "", "  ")
		if err != nil {
			t.Fatal(err)
		}
		// Migration truncates each time to the millisecond.
		atMS := apitime.UnixMilli(1767225600123)
		futureMS := apitime.UnixMilli(4102444800000)
		want := v6.Store{
			Version: storeVersion,
			Clients: map[string]v6.Client{
				"client": {ID: "client", Name: "<Fixture> & client", RedirectURIs: []string{"https://client.example/callback"}, TokenEndpointAuthMethod: "none", GrantTypes: []string{"authorization_code"}, CreatedAt: atMS, Provenance: v6.ClientProvenanceDynamic},
				"empty":  {ID: "empty", RedirectURIs: []string{}, TokenEndpointAuthMethod: "none", CreatedAt: atMS},
				"nil":    {ID: "nil", TokenEndpointAuthMethod: "none", CreatedAt: atMS},
			},
			RefreshTokens: map[string]v6.RefreshToken{
				"used": {GrantID: "grant", UserID: "user", ClientID: "client", Resource: "https://host.example/mcp", Scope: "read", DPoPJKT: "thumbprint", ExpiresAt: futureMS, UsedAt: atMS, RevokedAt: atMS},
				"live": {GrantID: "grant", UserID: "user", ClientID: "client", ExpiresAt: futureMS},
			},
			Grants: map[string]v6.Grant{
				"grant": {Authority: "generation", ID: "grant", UserID: "user", ClientID: "client", ClientName: "Fixture", Resource: "https://host.example/mcp", Scope: "read", CreatedAt: atMS, LastUsedAt: atMS, ExpiresAt: futureMS},
			},
			Codes: map[string]v6.Code{
				"code": {Authority: "generation", UserID: "user", ClientID: "client", RedirectURI: "https://client.example/callback", CodeChallenge: "challenge", Scope: "read", ExpiresAt: futureMS},
			},
			Consents: map[string]v6.ConsentParams{
				"params": {UserID: "user", Params: map[string]string{"client_id": "client", "state": "é"}, ExpiresAt: futureMS},
				"empty":  {UserID: "user", Params: map[string]string{}, ExpiresAt: futureMS},
				"nil":    {UserID: "user", ExpiresAt: futureMS},
			},
			DeviceCodes: map[string]*v6.DeviceCode{
				"device": {UserCodeKey: "user-code", ClientID: "client", Scope: "read", UserID: "user", Status: "approved", ExpiresAt: futureMS, IssuedAt: atMS},
				"null":   nil,
			},
			DPoPProofs:             map[string]apitime.Time{"proof": futureMS},
			DPoPNonces:             map[string]apitime.Time{},
			ClientAssertionJTIs:    map[string]apitime.Time{"assertion": futureMS},
			AccessTokenSigningKeys: []v6.SigningKey{{KID: "current", PrivateKeyPEM: "test-only key"}, {KID: "retired", PrivateKeyPEM: "test-only key", VerifyUntil: futureMS}},
			CurrentSigningKID:      "current",
		}
		path := filepath.Join(t.TempDir(), "oauth.json")
		if err := os.WriteFile(path, raw, 0o600); err != nil {
			t.Fatal(err)
		}
		store, err := LoadStore(path)
		if err != nil {
			t.Fatal(err)
		}
		state := store.snapshot()
		// snapshot clones each nil Params as an empty map.
		nilConsent := want.Consents["nil"]
		nilConsent.Params = map[string]string{}
		want.Consents["nil"] = nilConsent
		if got := state.disk(); !reflect.DeepEqual(got, want) {
			t.Fatalf("LoadStore(v5 written by v1) = %+v\nwant %+v", got, want)
		}
	})

	t.Run("unsupported disk versions", func(t *testing.T) {
		t.Parallel()
		for _, fixture := range []string{`{}`, `null`, `{"version":-1}`, `{"version":0}`, `{"version":1}`, `{"version":2}`, `{"version":3}`, `{"version":4}`, `{"version":7}`} {
			path := filepath.Join(t.TempDir(), "oauth.json")
			if err := os.WriteFile(path, []byte(fixture), 0o600); err != nil {
				t.Fatal(err)
			}
			if _, err := LoadStore(path); err == nil || !strings.Contains(err.Error(), "unsupported version") {
				t.Fatalf("LoadStore(%s) error = %v", fixture, err)
			}
		}
	})

	t.Run("valid save and load", func(t *testing.T) {
		t.Parallel()
		path := filepath.Join(t.TempDir(), "oauth.json")
		now := time.Now().UTC().Truncate(time.Second)
		store, err := LoadStore(path)
		if err != nil {
			t.Fatalf("LoadStore: %v", err)
		}
		store.Clients["client-1"] = Client{ID: "client-1", Name: "Claude", RedirectURIs: []string{"https://example.com/callback"}, TokenEndpointAuthMethod: oauth.TokenEndpointAuthNone, CreatedAt: now}
		store.RefreshTokens["refresh-hash"] = v6.RefreshToken{GrantID: "grant-1", UserID: "usr_1", ClientID: "client-1", Resource: "https://example.test/mcp", Scope: "example:mcp.read", ExpiresAt: apitime.FromTime(now.Add(time.Hour))}
		store.Grants["grant-1"] = v6.Grant{ID: "grant-1", UserID: "usr_1", ClientID: "client-1", ClientName: "Claude", Resource: "https://example.test/mcp", Scope: "example:mcp.read", CreatedAt: apitime.FromTime(now), ExpiresAt: apitime.FromTime(now.Add(time.Hour))}
		if err := store.Save(); err != nil {
			t.Fatalf("Save: %v", err)
		}

		reloaded, err := LoadStore(path)
		if err != nil {
			t.Fatalf("reload: %v", err)
		}
		if reloaded.Path() != path {
			t.Fatalf("Path = %q, want %q", reloaded.Path(), path)
		}
		if got := reloaded.Clients["client-1"].Name; got != "Claude" {
			t.Fatalf("client name = %q", got)
		}
		if got := reloaded.RefreshTokens["refresh-hash"].GrantID; got != "grant-1" {
			t.Fatalf("refresh grant = %q", got)
		}
		if got := reloaded.Grants["grant-1"].ClientName; got != "Claude" {
			t.Fatalf("grant client = %q", got)
		}
	})

	t.Run("valid list grants sorted newest first", func(t *testing.T) {
		t.Parallel()
		store, err := LoadStore("")
		if err != nil {
			t.Fatalf("LoadStore: %v", err)
		}
		now := time.Now().UTC()
		store.Grants["b"] = v6.Grant{ID: "b", UserID: "usr_1", CreatedAt: apitime.FromTime(now.Add(-time.Minute))}
		store.Grants["a"] = v6.Grant{ID: "a", UserID: "usr_1", CreatedAt: apitime.FromTime(now)}
		store.Grants["other"] = v6.Grant{ID: "other", UserID: "usr_2", CreatedAt: apitime.FromTime(now.Add(time.Minute))}
		grants := store.ListUserGrants("usr_1")
		if len(grants) != 2 || grants[0].ID != "a" || grants[1].ID != "b" {
			t.Fatalf("grants = %+v", grants)
		}
	})

	t.Run("valid revoke user grant revokes matching refresh tokens", func(t *testing.T) {
		t.Parallel()
		store, err := LoadStore("")
		if err != nil {
			t.Fatalf("LoadStore: %v", err)
		}
		now := time.Now().UTC()
		store.Grants["grant-1"] = v6.Grant{ID: "grant-1", UserID: "usr_1"}
		store.RefreshTokens["token-1"] = v6.RefreshToken{GrantID: "grant-1", UserID: "usr_1"}
		store.RefreshTokens["token-2"] = v6.RefreshToken{GrantID: "grant-2", UserID: "usr_1"}
		if !store.RevokeUserGrant("usr_1", "grant-1", now) {
			t.Fatal("RevokeUserGrant returned false")
		}
		if store.Grants["grant-1"].RevokedAt.IsZero() {
			t.Fatal("grant was not revoked")
		}
		if store.RefreshTokens["token-1"].RevokedAt.IsZero() {
			t.Fatal("matching refresh token was not revoked")
		}
		if !store.RefreshTokens["token-2"].RevokedAt.IsZero() {
			t.Fatal("unrelated refresh token was revoked")
		}
		if store.RevokeUserGrant("usr_2", "grant-1", now) {
			t.Fatal("RevokeUserGrant for wrong user returned true")
		}
	})

	t.Run("valid load prunes expired state", func(t *testing.T) {
		t.Parallel()
		path := filepath.Join(t.TempDir(), "oauth.json")
		now := time.Now().UTC()
		file := storeState{
			Clients: map[string]Client{"client-1": {ID: "client-1"}},
			RefreshTokens: map[string]v6.RefreshToken{
				"expired": {GrantID: "expired-grant", ExpiresAt: apitime.FromTime(now.Add(-time.Hour))},
				"active":  {GrantID: "active-grant", ExpiresAt: apitime.FromTime(now.Add(time.Hour))},
			},
			Grants: map[string]v6.Grant{
				"expired-grant": {ID: "expired-grant", ExpiresAt: apitime.FromTime(now.Add(-time.Hour))},
				"active-grant":  {ID: "active-grant", ExpiresAt: apitime.FromTime(now.Add(time.Hour))},
			},
			Codes: map[string]v6.Code{
				"expired-code": {ExpiresAt: apitime.FromTime(now.Add(-time.Hour))},
				"active-code":  {ExpiresAt: apitime.FromTime(now.Add(time.Hour))},
			},
			Consents: map[string]v6.ConsentParams{
				"expired-consent": {ExpiresAt: apitime.FromTime(now.Add(-time.Hour))},
				"active-consent":  {ExpiresAt: apitime.FromTime(now.Add(time.Hour))},
			},
		}
		data, err := json.Marshal(file.disk())
		if err != nil {
			t.Fatalf("Marshal: %v", err)
		}
		if err := os.WriteFile(path, data, 0o600); err != nil {
			t.Fatalf("WriteFile: %v", err)
		}
		store, err := LoadStore(path)
		if err != nil {
			t.Fatalf("LoadStore: %v", err)
		}
		if _, ok := store.RefreshTokens["expired"]; ok {
			t.Fatal("expired refresh token was loaded")
		}
		if _, ok := store.Grants["expired-grant"]; ok {
			t.Fatal("expired grant was loaded")
		}
		if _, ok := store.Codes["expired-code"]; ok {
			t.Fatal("expired code was loaded")
		}
		if _, ok := store.Consents["expired-consent"]; ok {
			t.Fatal("expired consent was loaded")
		}
		if _, ok := store.RefreshTokens["active"]; !ok {
			t.Fatal("active refresh token was pruned")
		}
		if _, ok := store.Codes["active-code"]; !ok {
			t.Fatal("active code was pruned")
		}
		if _, ok := store.Consents["active-consent"]; !ok {
			t.Fatal("active consent was pruned")
		}
	})

	t.Run("transact", func(t *testing.T) {
		t.Parallel()

		t.Run("failed atomic replacement rolls back every credential mutation", func(t *testing.T) {
			t.Parallel()
			path := filepath.Join(t.TempDir(), "oauth.json")
			now := time.Now().UTC()
			store, err := LoadStore(path)
			if err != nil {
				t.Fatalf("LoadStore: %v", err)
			}
			store.Clients["client"] = Client{ID: "client"}
			store.Codes["code-digest"] = v6.Code{ClientID: "client", ExpiresAt: apitime.FromTime(now.Add(time.Hour))}
			store.Grants["grant"] = v6.Grant{ID: "grant", UserID: "user", ClientID: "client", ExpiresAt: apitime.FromTime(now.Add(time.Hour))}
			store.RefreshTokens["refresh-digest"] = v6.RefreshToken{GrantID: "grant", UserID: "user", ClientID: "client", ExpiresAt: apitime.FromTime(now.Add(time.Hour))}
			if err := store.Save(); err != nil {
				t.Fatalf("Save: %v", err)
			}
			restore := blockStorePublication(t, path)
			err = store.transact(func(next *storeState) bool {
				delete(next.Codes, "code-digest")
				delete(next.Clients, "client")
				delete(next.Grants, "grant")
				refresh := next.RefreshTokens["refresh-digest"]
				refresh.UsedAt = apitime.FromTime(now)
				next.RefreshTokens["refresh-digest"] = refresh
				return true
			})
			if err == nil {
				t.Fatal("transact succeeded, want replacement failure")
			}
			if _, ok := store.Codes["code-digest"]; !ok {
				t.Fatal("authorization code was consumed in memory after failed transaction")
			}
			if !store.RefreshTokens["refresh-digest"].UsedAt.IsZero() {
				t.Fatal("refresh token was rotated in memory after failed transaction")
			}
			if _, ok := store.Clients["client"]; !ok {
				t.Fatal("client was deleted in memory after failed transaction")
			}
			restore()
			reloaded, err := LoadStore(path)
			if err != nil {
				t.Fatalf("reload: %v", err)
			}
			if _, ok := reloaded.Codes["code-digest"]; !ok || !reloaded.RefreshTokens["refresh-digest"].UsedAt.IsZero() {
				t.Fatalf("failed transaction changed restart state: %+v", reloaded)
			}
			if _, ok := reloaded.Clients["client"]; !ok {
				t.Fatal("failed transaction deleted client after restart")
			}
		})

		t.Run("concurrent refresh redemption has one durable winner", func(t *testing.T) {
			t.Parallel()
			path := filepath.Join(t.TempDir(), "oauth.json")
			store, err := LoadStore(path)
			if err != nil {
				t.Fatalf("LoadStore: %v", err)
			}
			now := time.Now().UTC()
			store.Clients["client"] = Client{ID: "client", RedirectURIs: []string{"https://client.example/callback"}}
			store.Grants["grant"] = v6.Grant{ID: "grant", UserID: "user", ClientID: "client", ExpiresAt: apitime.FromTime(now.Add(time.Hour))}
			store.RefreshTokens[oauth.RefreshTokenKey("refresh-secret")] = v6.RefreshToken{GrantID: "grant", UserID: "user", ClientID: "client", ExpiresAt: apitime.FromTime(now.Add(time.Hour))}
			if err := store.Save(); err != nil {
				t.Fatalf("Save: %v", err)
			}
			server := &Server{state: store, refreshTokenTTL: time.Hour, session: &testSessionManager{users: map[string]oauth.User{"user": {ID: "user"}}}}
			const attempts = 32
			var wg sync.WaitGroup
			winners := make(chan string, attempts)
			for range attempts {
				wg.Go(func() {
					next, err := randomToken()
					if err != nil {
						winners <- "error: " + err.Error()
						return
					}
					result, _, err := server.exchangeRefreshToken("refresh-secret", Client{ID: "client"}, "user", next, dpopBinding{})
					if err != nil {
						winners <- "error: " + err.Error()
						return
					}
					if result == refreshExchangeRotated {
						winners <- next
					}
				})
			}
			wg.Wait()
			close(winners)
			got := make([]string, 0, attempts)
			for winner := range winners {
				got = append(got, winner)
			}
			if len(got) != 1 || strings.HasPrefix(got[0], "error: ") {
				t.Fatalf("winners = %v, want one successful rotation", got)
			}
			reloaded, err := LoadStore(path)
			if err != nil {
				t.Fatalf("reload: %v", err)
			}
			if reloaded.RefreshTokens[oauth.RefreshTokenKey("refresh-secret")].UsedAt.IsZero() {
				t.Fatal("original refresh replay record was not durable")
			}
			if _, ok := reloaded.RefreshTokens[oauth.RefreshTokenKey(got[0])]; !ok {
				t.Fatal("winning refresh token was not durable")
			}
		})
	})
}

// blockStorePublication occupies the destination with a directory, so the native
// atomic replacement fails. Restore puts the original disk state back for reload.
func blockStorePublication(t *testing.T, path string) func() {
	backup := path + ".blocked"
	if err := os.Rename(path, backup); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	restore := sync.OnceFunc(func() {
		if err := os.Remove(path); err != nil {
			t.Fatal(err)
		}
		if err := os.Rename(backup, path); err != nil {
			t.Fatal(err)
		}
	})
	t.Cleanup(restore)
	return restore
}

func BenchmarkBearerGrantCheck(b *testing.B) {
	path := filepath.Join(b.TempDir(), "oauth.json")
	store, err := LoadStore(path)
	if err != nil {
		b.Fatalf("LoadStore: %v", err)
	}
	now := time.Now()
	for i := range 1_000 {
		id := fmt.Sprintf("grant-%04d", i)
		store.Grants[id] = v6.Grant{ID: id, ClientID: "client", ExpiresAt: apitime.FromTime(now.Add(time.Hour))}
	}
	if err := store.Save(); err != nil {
		b.Fatalf("Save: %v", err)
	}
	server := &Server{state: store, session: &testSessionManager{users: map[string]oauth.User{"user": {ID: "user"}}}}

	b.Run("read_only", func(b *testing.B) {
		for b.Loop() {
			active, clientID, err := server.touchGrant("grant-0500", now)
			if err != nil || !active || clientID != "client" {
				b.Fatalf("touchGrant = %t, %q, %v", active, clientID, err)
			}
		}
	})

	b.Run("legacy_full_snapshot", func(b *testing.B) {
		for b.Loop() {
			server.mu.Lock()
			grant := server.state.Grants["grant-0500"]
			grant.LastUsedAt = apitime.FromTime(now)
			server.state.Grants[grant.ID] = grant
			err := server.state.Save()
			server.mu.Unlock()
			if err != nil {
				b.Fatalf("Save: %v", err)
			}
		}
	})
}

func newTestPrivateStore(t *testing.T) *Store {
	store := newEmptyStore(filepath.Join(t.TempDir(), "oauth.json"))
	if _, err := configureAccessTokenService(store, generateTestSigningKeyPEM(t), "private-key", time.Hour, time.Now()); err != nil {
		t.Fatal(err)
	}
	return store
}
