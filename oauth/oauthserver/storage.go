// OAuth durable authorization state, disk conversions, and atomic persistence.

package oauthserver

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/gomodedev/gomode/internal/pairing"
	"github.com/gomodedev/gomode/oauth"
	v5 "github.com/gomodedev/gomode/oauth/oauthserver/data/v5"
	v6 "github.com/gomodedev/gomode/oauth/oauthserver/data/v6"
	"github.com/maruel/apisdkgen/apidto"
)

// storeVersion is the on-disk schema version. Codes and Consents are keyed by
// RefreshTokenKey(secret) so the live code/consent token never lands on disk.
const storeVersion = 6

// maxAccessTokenSigningKeys allows normal overlap during key rotation while
// bounding persisted private-key material, startup parsing, and JWKS output.
// Rotation fails at capacity instead of evicting an unexpired verification key
// and invalidating otherwise-valid access tokens.
const maxAccessTokenSigningKeys = 20

// ClientProvenance records how the authorization server established a client identity.
type ClientProvenance string

const (
	// ClientProvenanceDynamic identifies a locally persisted RFC 7591 registration.
	ClientProvenanceDynamic ClientProvenance = "dynamic_registration"
	// ClientProvenanceMetadata identifies a remotely verified Client ID Metadata Document.
	ClientProvenanceMetadata ClientProvenance = "client_id_metadata_document"
)

var storeOwners = struct {
	sync.Mutex

	paths map[string]struct{}
}{paths: map[string]struct{}{}}

func claimStore(path string) (func(), error) {
	if path == "" {
		return func() {}, nil
	}
	canonical, err := filepath.Abs(path)
	if err != nil {
		return nil, fmt.Errorf("resolve oauth state path: %w", err)
	}
	storeOwners.Lock()
	defer storeOwners.Unlock()
	if _, exists := storeOwners.paths[canonical]; exists {
		return nil, fmt.Errorf("oauth state path %q already has an owner", canonical)
	}
	storeOwners.paths[canonical] = struct{}{}
	return func() {
		storeOwners.Lock()
		delete(storeOwners.paths, canonical)
		storeOwners.Unlock()
	}, nil
}

// Client is an OAuth client established by dynamic registration or verified metadata.
type Client struct {
	ID                      string
	Name                    string
	RedirectURIs            []string
	TokenEndpointAuthMethod string
	GrantTypes              []string
	CreatedAt               time.Time
	Provenance              ClientProvenance
	JWKS                    []oauth.JWK
	JWKSURI                 string
}

// DeviceCode holds an in-progress device authorization flow (RFC 8628).
type DeviceCode struct {
	Authority   string
	UserCodeKey string
	ClientID    string
	Scope       string

	flow pairing.Flow
}

// Grant describes a user authorization returned by ListUserGrants.
type Grant struct {
	ID         string    `json:"id"`
	UserID     string    `json:"userID"`
	ClientID   string    `json:"clientID"`
	ClientName string    `json:"clientName"`
	Resource   string    `json:"resource"`
	Scope      string    `json:"scope"`
	CreatedAt  time.Time `json:"createdAt"`
	LastUsedAt time.Time `json:"lastUsedAt,omitzero"`
	ExpiresAt  time.Time `json:"expiresAt"`
	RevokedAt  time.Time `json:"revokedAt,omitzero"`
}

// Store holds durable OAuth clients, refresh tokens, grants, authorization codes, and consents.
type Store struct {
	Clients             map[string]Client
	RefreshTokens       map[string]v6.RefreshToken
	Grants              map[string]v6.Grant
	Codes               map[string]v6.Code
	Consents            map[string]v6.ConsentParams
	DeviceCodes         map[string]*DeviceCode
	DPoPProofs          map[string]apidto.Time
	DPoPNonces          map[string]apidto.Time
	ClientAssertionJTIs map[string]apidto.Time

	accessTokenSigningKeys []v6.SigningKey
	currentSigningKID      string

	path string
	// stale reports that path holds a version older than [storeVersion]. A
	// committed save clears it.
	stale bool
}

func newEmptyStore(path string) *Store {
	store := &Store{path: path}
	store.ensureMaps()
	return store
}

// LoadStore loads durable OAuth state from path. Existing files must use version 6
// or version 5, which converts to version 6 in memory; missing files start an empty store.
// LoadStore never writes: [NewServer], which owns path, saves a converted store as version 6.
func LoadStore(path string) (store *Store, err error) {
	store = newEmptyStore(path)
	if path == "" {
		return store, nil
	}
	f, err := os.Open(path) //nolint:gosec // App-controlled persistent state.
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return store, nil
		}
		return nil, fmt.Errorf("open oauth state: %w", err)
	}
	defer func() { err = errors.Join(err, f.Close()) }()
	data, err := io.ReadAll(f)
	if err != nil {
		return nil, fmt.Errorf("read oauth state: %w", err)
	}
	var probe storeVersionProbe
	if err := json.Unmarshal(data, &probe); err != nil {
		return nil, fmt.Errorf("parse oauth state: %w", err)
	}
	var file v6.Store
	switch probe.Version {
	case 5:
		var old v5.Store
		if err := json.Unmarshal(data, &old); err != nil {
			return nil, fmt.Errorf("parse oauth state: %w", err)
		}
		file = migrateV5(&old)
		store.stale = true
	case storeVersion:
		if err := json.Unmarshal(data, &file); err != nil {
			return nil, fmt.Errorf("parse oauth state: %w", err)
		}
	default:
		return nil, fmt.Errorf("parse oauth state: unsupported version %d", probe.Version)
	}
	if len(file.AccessTokenSigningKeys) > 0 {
		if err := checkStorePrivacy(f); err != nil {
			return nil, fmt.Errorf("private oauth signing state: %w", err)
		}
	}
	store.Clients = loadClients(file.Clients)
	store.RefreshTokens = file.RefreshTokens
	store.Grants = file.Grants
	store.Codes = file.Codes
	store.Consents = file.Consents
	store.DeviceCodes = loadDeviceCodes(file.DeviceCodes)
	store.DPoPProofs = file.DPoPProofs
	store.DPoPNonces = file.DPoPNonces
	store.ClientAssertionJTIs = file.ClientAssertionJTIs
	store.accessTokenSigningKeys = slices.Clone(file.AccessTokenSigningKeys)
	store.currentSigningKID = file.CurrentSigningKID
	store.ensureMaps()
	store.pruneExpired(time.Now())
	return store, nil
}

// Save writes the durable OAuth state to its configured path.
func (s *Store) Save() error {
	s.ensureMaps()
	file := s.snapshot()
	_, err := s.persist(&file)
	return err
}

// Path returns the durable OAuth state path.
func (s *Store) Path() string {
	return s.path
}

// ListUserGrants returns a user's grants, newest first.
func (s *Store) ListUserGrants(userID string) []Grant {
	grants := make([]Grant, 0, len(s.Grants))
	for id := range s.Grants {
		grant := s.Grants[id]
		if grant.UserID == userID {
			grants = append(grants, Grant{ID: grant.ID, UserID: grant.UserID, ClientID: grant.ClientID, ClientName: grant.ClientName, Resource: grant.Resource, Scope: grant.Scope, CreatedAt: grant.CreatedAt.AsTime(), LastUsedAt: grant.LastUsedAt.AsTime(), ExpiresAt: grant.ExpiresAt.AsTime(), RevokedAt: grant.RevokedAt.AsTime()})
		}
	}
	slices.SortFunc(grants, func(a, b Grant) int {
		if cmp := b.CreatedAt.Compare(a.CreatedAt); cmp != 0 {
			return cmp
		}
		return strings.Compare(a.ID, b.ID)
	})
	return grants
}

// RevokeUserGrant revokes one user's grant and all refresh tokens for it.
func (s *Store) RevokeUserGrant(userID, grantID string, now time.Time) bool {
	file := storeState{Grants: s.Grants, RefreshTokens: s.RefreshTokens, Codes: s.Codes, Consents: s.Consents, DeviceCodes: s.DeviceCodes}
	return revokeUserGrant(&file, userID, grantID, now)
}

func containResourceState(file *storeState, resourceURL string, now time.Time) bool {
	changed := false
	for key, code := range file.Codes {
		if code.Resource != resourceURL {
			delete(file.Codes, key)
			changed = true
		}
	}
	for key, consent := range file.Consents {
		if consent.Params["resource"] != resourceURL {
			delete(file.Consents, key)
			changed = true
		}
	}
	for grantID := range file.Grants {
		grant := file.Grants[grantID]
		if grant.Resource != resourceURL && revokeGrant(file, grantID, now) {
			changed = true
		}
	}
	for tokenHash := range file.RefreshTokens {
		entry := file.RefreshTokens[tokenHash]
		grant, found := file.Grants[entry.GrantID]
		if entry.Resource == resourceURL && (!found || grant.Resource == resourceURL) {
			continue
		}
		if found {
			if revokeGrant(file, entry.GrantID, now) {
				changed = true
			}
			continue
		}
		if entry.RevokedAt.IsZero() {
			entry.RevokedAt = apidto.FromTime(now)
			file.RefreshTokens[tokenHash] = entry
			changed = true
		}
	}
	return changed
}

func revokeUserGrant(file *storeState, userID, grantID string, now time.Time) bool {
	grant, ok := file.Grants[grantID]
	if !ok || grant.UserID != userID {
		return false
	}
	revokeGrant(file, grantID, now)
	return true
}

func revokeGrant(file *storeState, grantID string, now time.Time) bool {
	changed := false
	grant, ok := file.Grants[grantID]
	if ok && grant.RevokedAt.IsZero() {
		grant.RevokedAt = apidto.FromTime(now)
		file.Grants[grantID] = grant
		changed = true
	}
	for tokenHash := range file.RefreshTokens {
		entry := file.RefreshTokens[tokenHash]
		if entry.GrantID == grantID && entry.RevokedAt.IsZero() {
			entry.RevokedAt = apidto.FromTime(now)
			file.RefreshTokens[tokenHash] = entry
			changed = true
		}
	}
	return changed
}

// RevokeAllUserGrants invalidates a user's pending authorizations, grants, and refresh tokens.
// Returns true if any authority was invalidated.
func (s *Store) RevokeAllUserGrants(userID string, now time.Time) bool {
	file := storeState{Grants: s.Grants, RefreshTokens: s.RefreshTokens, Codes: s.Codes, Consents: s.Consents, DeviceCodes: s.DeviceCodes}
	return revokeAllUserGrants(&file, userID, now)
}

func revokeAllUserGrants(file *storeState, userID string, now time.Time) bool {
	changed := false
	for key, entry := range file.Codes {
		if entry.UserID == userID {
			delete(file.Codes, key)
			changed = true
		}
	}
	for key, entry := range file.Consents {
		if entry.UserID == userID {
			delete(file.Consents, key)
			changed = true
		}
	}
	for key, entry := range file.DeviceCodes {
		if entry != nil && entry.flow.Subject == userID {
			delete(file.DeviceCodes, key)
			changed = true
		}
	}
	for id := range file.Grants {
		if grant := file.Grants[id]; grant.UserID == userID && grant.RevokedAt.IsZero() {
			grant.RevokedAt = apidto.FromTime(now)
			file.Grants[id] = grant
			changed = true
		}
	}
	for key, token := range file.RefreshTokens {
		if token.UserID == userID && token.RevokedAt.IsZero() {
			token.RevokedAt = apidto.FromTime(now)
			file.RefreshTokens[key] = token
			changed = true
		}
	}
	return changed
}

// PruneExpiredRefreshTokens removes expired refresh tokens.
func (s *Store) PruneExpiredRefreshTokens(now time.Time) bool {
	return s.pruneExpired(now)
}

func (s *Store) transact(update func(*storeState) bool) error {
	next := s.snapshot()
	if !update(&next) {
		return nil
	}
	committed, err := s.persist(&next)
	if committed {
		s.install(&next)
	}
	return err
}

// persist reports namespace publication separately from durability errors so a
// consumed credential cannot be restored in memory after its new state is visible.
func (s *Store) persist(file *storeState) (committed bool, err error) {
	if s.path == "" {
		return true, nil
	}
	disk := file.disk()
	data, err := json.Marshal(&disk, jsontext.WithIndent("  "))
	if err != nil {
		return false, fmt.Errorf("marshal oauth state: %w", err)
	}
	data = append(data, '\n')
	dir := filepath.Dir(s.path)
	tmp, err := createStoreTemp(dir)
	if err != nil {
		return false, fmt.Errorf("create oauth state temporary file: %w", err)
	}
	tmpPath := tmp.Name()
	defer func() {
		if !committed {
			if removeErr := os.Remove(tmpPath); removeErr != nil && !errors.Is(removeErr, os.ErrNotExist) {
				err = errors.Join(err, removeErr)
			}
		}
	}()

	if _, err := tmp.Write(data); err != nil {
		return false, errors.Join(fmt.Errorf("write oauth state: %w", err), tmp.Close())
	}
	if err := tmp.Sync(); err != nil {
		return false, errors.Join(fmt.Errorf("sync oauth state: %w", err), tmp.Close())
	}
	if err := tmp.Close(); err != nil {
		return false, fmt.Errorf("close oauth state: %w", err)
	}
	committed, err = commitStore(tmpPath, s.path)
	if committed {
		s.stale = false
	}
	if err != nil {
		return committed, fmt.Errorf("commit oauth state: %w", err)
	}
	return committed, nil
}

func (s *Store) snapshot() storeState {
	return storeState{
		Clients:                cloneMap(s.Clients),
		RefreshTokens:          cloneMap(s.RefreshTokens),
		Grants:                 cloneMap(s.Grants),
		Codes:                  cloneMap(s.Codes),
		Consents:               cloneConsents(s.Consents),
		DeviceCodes:            cloneDeviceCodes(s.DeviceCodes),
		DPoPProofs:             cloneMap(s.DPoPProofs),
		DPoPNonces:             cloneMap(s.DPoPNonces),
		ClientAssertionJTIs:    cloneMap(s.ClientAssertionJTIs),
		AccessTokenSigningKeys: slices.Clone(s.accessTokenSigningKeys),
		CurrentSigningKID:      s.currentSigningKID,
	}
}

func (s *Store) install(file *storeState) {
	s.Clients = file.Clients
	s.RefreshTokens = file.RefreshTokens
	s.Grants = file.Grants
	s.Codes = file.Codes
	s.Consents = file.Consents
	s.DeviceCodes = file.DeviceCodes
	s.DPoPProofs = file.DPoPProofs
	s.DPoPNonces = file.DPoPNonces
	s.ClientAssertionJTIs = file.ClientAssertionJTIs
	s.accessTokenSigningKeys = slices.Clone(file.AccessTokenSigningKeys)
	s.currentSigningKID = file.CurrentSigningKID
}

func cloneMap[K comparable, V any](src map[K]V) map[K]V {
	dst := make(map[K]V, len(src))
	maps.Copy(dst, src)
	return dst
}

func cloneConsents(src map[string]v6.ConsentParams) map[string]v6.ConsentParams {
	dst := make(map[string]v6.ConsentParams, len(src))
	for key, value := range src {
		value.Params = cloneMap(value.Params)
		dst[key] = value
	}
	return dst
}

func cloneDeviceCodes(src map[string]*DeviceCode) map[string]*DeviceCode {
	dst := make(map[string]*DeviceCode, len(src))
	for key, value := range src {
		if value == nil {
			dst[key] = nil
			continue
		}
		entry := *value
		dst[key] = &entry
	}
	return dst
}

func (s *Store) ensureMaps() {
	if s.Clients == nil {
		s.Clients = map[string]Client{}
	}
	if s.RefreshTokens == nil {
		s.RefreshTokens = map[string]v6.RefreshToken{}
	}
	if s.Grants == nil {
		s.Grants = map[string]v6.Grant{}
	}
	if s.Codes == nil {
		s.Codes = map[string]v6.Code{}
	}
	if s.Consents == nil {
		s.Consents = map[string]v6.ConsentParams{}
	}
	if s.DeviceCodes == nil {
		s.DeviceCodes = map[string]*DeviceCode{}
	}
	if s.DPoPProofs == nil {
		s.DPoPProofs = map[string]apidto.Time{}
	}
	if s.DPoPNonces == nil {
		s.DPoPNonces = map[string]apidto.Time{}
	}
	if s.ClientAssertionJTIs == nil {
		s.ClientAssertionJTIs = map[string]apidto.Time{}
	}
}

func (s *Store) pruneExpired(now time.Time) bool {
	file := storeState{RefreshTokens: s.RefreshTokens, Grants: s.Grants, Codes: s.Codes, Consents: s.Consents, DeviceCodes: s.DeviceCodes, DPoPProofs: s.DPoPProofs, DPoPNonces: s.DPoPNonces, ClientAssertionJTIs: s.ClientAssertionJTIs}
	return pruneExpiredStore(&file, now)
}

// storeVersionProbe reads the version of a store file before its format.
type storeVersionProbe struct {
	Version int `json:"version"`
}

// migrateV5 converts version 5, which holds RFC 3339 times, to version 6,
// truncating each time to the millisecond.
//
// TODO: delete v5 once the first release tag that writes v6 is more than 90 days old.
func migrateV5(old *v5.Store) v6.Store {
	file := v6.Store{
		Version:                storeVersion,
		Clients:                make(map[string]v6.Client, len(old.Clients)),
		RefreshTokens:          make(map[string]v6.RefreshToken, len(old.RefreshTokens)),
		Grants:                 make(map[string]v6.Grant, len(old.Grants)),
		Codes:                  make(map[string]v6.Code, len(old.Codes)),
		Consents:               make(map[string]v6.ConsentParams, len(old.Consents)),
		DeviceCodes:            make(map[string]*v6.DeviceCode, len(old.DeviceCodes)),
		DPoPProofs:             migrateV5Times(old.DPoPProofs),
		DPoPNonces:             migrateV5Times(old.DPoPNonces),
		ClientAssertionJTIs:    migrateV5Times(old.ClientAssertionJTIs),
		AccessTokenSigningKeys: make([]v6.SigningKey, 0, len(old.AccessTokenSigningKeys)),
		CurrentSigningKID:      old.CurrentSigningKID,
	}
	for k, c := range old.Clients { //nolint:gocritic // map values are not addressable
		file.Clients[k] = v6.Client{ID: c.ID, Name: c.Name, RedirectURIs: c.RedirectURIs, TokenEndpointAuthMethod: c.TokenEndpointAuthMethod, GrantTypes: c.GrantTypes, CreatedAt: apidto.FromTime(c.CreatedAt), Provenance: v6.ClientProvenance(c.Provenance)}
	}
	for k, r := range old.RefreshTokens { //nolint:gocritic // map values are not addressable
		file.RefreshTokens[k] = v6.RefreshToken{GrantID: r.GrantID, UserID: r.UserID, ClientID: r.ClientID, Resource: r.Resource, Scope: r.Scope, DPoPJKT: r.DPoPJKT, ExpiresAt: apidto.FromTime(r.ExpiresAt), UsedAt: apidto.FromTime(r.UsedAt), RevokedAt: apidto.FromTime(r.RevokedAt)}
	}
	for k, g := range old.Grants { //nolint:gocritic // map values are not addressable
		file.Grants[k] = v6.Grant{Authority: g.Authority, ID: g.ID, UserID: g.UserID, ClientID: g.ClientID, ClientName: g.ClientName, Resource: g.Resource, Scope: g.Scope, CreatedAt: apidto.FromTime(g.CreatedAt), LastUsedAt: apidto.FromTime(g.LastUsedAt), ExpiresAt: apidto.FromTime(g.ExpiresAt), RevokedAt: apidto.FromTime(g.RevokedAt)}
	}
	for k, c := range old.Codes { //nolint:gocritic // map values are not addressable
		file.Codes[k] = v6.Code{Authority: c.Authority, UserID: c.UserID, ClientID: c.ClientID, RedirectURI: c.RedirectURI, CodeChallenge: c.CodeChallenge, Resource: c.Resource, Scope: c.Scope, ExpiresAt: apidto.FromTime(c.ExpiresAt)}
	}
	for k, c := range old.Consents {
		file.Consents[k] = v6.ConsentParams{Authority: c.Authority, UserID: c.UserID, Params: c.Params, ExpiresAt: apidto.FromTime(c.ExpiresAt)}
	}
	for k, d := range old.DeviceCodes {
		if d == nil {
			file.DeviceCodes[k] = nil
			continue
		}
		file.DeviceCodes[k] = &v6.DeviceCode{Authority: d.Authority, UserCodeKey: d.UserCodeKey, ClientID: d.ClientID, Scope: d.Scope, UserID: d.UserID, Status: d.Status, ExpiresAt: apidto.FromTime(d.ExpiresAt), IssuedAt: apidto.FromTime(d.IssuedAt)}
	}
	for _, k := range old.AccessTokenSigningKeys {
		file.AccessTokenSigningKeys = append(file.AccessTokenSigningKeys, v6.SigningKey{KID: k.KID, PrivateKeyPEM: k.PrivateKeyPEM, VerifyUntil: apidto.FromTime(k.VerifyUntil)})
	}
	return file
}

// migrateV5Times converts a version 5 map of times to version 6.
//
// TODO: delete v5 once the first release tag that writes v6 is more than 90 days old.
func migrateV5Times(old map[string]time.Time) map[string]apidto.Time {
	m := make(map[string]apidto.Time, len(old))
	for k, t := range old {
		m[k] = apidto.FromTime(t)
	}
	return m
}

type storeState struct {
	Clients                map[string]Client
	RefreshTokens          map[string]v6.RefreshToken
	Grants                 map[string]v6.Grant
	Codes                  map[string]v6.Code
	Consents               map[string]v6.ConsentParams
	DeviceCodes            map[string]*DeviceCode
	DPoPProofs             map[string]apidto.Time
	DPoPNonces             map[string]apidto.Time
	ClientAssertionJTIs    map[string]apidto.Time
	AccessTokenSigningKeys []v6.SigningKey
	CurrentSigningKID      string
}

func (s *storeState) disk() v6.Store {
	clients := make(map[string]v6.Client, len(s.Clients))
	for id, c := range s.Clients { //nolint:gocritic // map values are not addressable
		clients[id] = v6.Client{ID: c.ID, Name: c.Name, RedirectURIs: c.RedirectURIs, TokenEndpointAuthMethod: c.TokenEndpointAuthMethod, GrantTypes: c.GrantTypes, CreatedAt: apidto.FromTime(c.CreatedAt), Provenance: v6.ClientProvenance(c.Provenance)}
	}
	devices := make(map[string]*v6.DeviceCode, len(s.DeviceCodes))
	for key, d := range s.DeviceCodes {
		if d == nil {
			devices[key] = nil
			continue
		}
		devices[key] = &v6.DeviceCode{Authority: d.Authority, UserCodeKey: d.UserCodeKey, ClientID: d.ClientID, Scope: d.Scope, UserID: d.flow.Subject, Status: string(d.flow.State), ExpiresAt: apidto.FromTime(d.flow.ExpiresAt), IssuedAt: apidto.FromTime(d.flow.CreatedAt)}
	}
	return v6.Store{Version: storeVersion, Clients: clients, RefreshTokens: s.RefreshTokens, Grants: s.Grants, Codes: s.Codes, Consents: s.Consents, DeviceCodes: devices, DPoPProofs: s.DPoPProofs, DPoPNonces: s.DPoPNonces, ClientAssertionJTIs: s.ClientAssertionJTIs, AccessTokenSigningKeys: s.AccessTokenSigningKeys, CurrentSigningKID: s.CurrentSigningKID}
}

func pruneExpiredStore(file *storeState, now time.Time) bool {
	changed := false
	for token := range file.RefreshTokens {
		entry := file.RefreshTokens[token]
		if now.After(entry.ExpiresAt.AsTime()) {
			delete(file.RefreshTokens, token)
			changed = true
		}
	}
	for id := range file.Grants {
		grant := file.Grants[id]
		if now.After(grant.ExpiresAt.AsTime()) {
			delete(file.Grants, id)
			changed = true
		}
	}
	for code, entry := range file.Codes {
		if now.After(entry.ExpiresAt.AsTime()) {
			delete(file.Codes, code)
			changed = true
		}
	}
	for consent, entry := range file.Consents {
		if now.After(entry.ExpiresAt.AsTime()) {
			delete(file.Consents, consent)
			changed = true
		}
	}
	for code, entry := range file.DeviceCodes {
		if entry != nil && entry.flow.Expired(now) {
			delete(file.DeviceCodes, code)
			changed = true
		}
	}
	for key, expiresAt := range file.DPoPProofs {
		if !now.Before(expiresAt.AsTime()) {
			delete(file.DPoPProofs, key)
			changed = true
		}
	}
	for key, expiresAt := range file.DPoPNonces {
		if !now.Before(expiresAt.AsTime()) {
			delete(file.DPoPNonces, key)
			changed = true
		}
	}
	for key, expiresAt := range file.ClientAssertionJTIs {
		if !now.Before(expiresAt.AsTime()) {
			delete(file.ClientAssertionJTIs, key)
			changed = true
		}
	}
	return changed
}

func loadClients(src map[string]v6.Client) map[string]Client {
	dst := make(map[string]Client, len(src))
	for id, c := range src {
		dst[id] = Client{ID: c.ID, Name: c.Name, RedirectURIs: c.RedirectURIs, TokenEndpointAuthMethod: c.TokenEndpointAuthMethod, GrantTypes: c.GrantTypes, CreatedAt: c.CreatedAt.AsTime(), Provenance: ClientProvenance(c.Provenance)}
	}
	return dst
}

func loadDeviceCodes(src map[string]*v6.DeviceCode) map[string]*DeviceCode {
	dst := make(map[string]*DeviceCode, len(src))
	for key, d := range src {
		if d == nil {
			dst[key] = nil
			continue
		}
		dst[key] = &DeviceCode{Authority: d.Authority, UserCodeKey: d.UserCodeKey, ClientID: d.ClientID, Scope: d.Scope, flow: pairing.Flow{Subject: d.UserID, State: pairing.State(d.Status), ExpiresAt: d.ExpiresAt.AsTime(), CreatedAt: d.IssuedAt.AsTime()}}
	}
	return dst
}
