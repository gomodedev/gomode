// Owns authenticated pre-2026-07-28 MCP sessions and subscription startup.

package mcp

import (
	"context"
	"sync"
	"time"
)

const (
	compatSessionLimit      = 1024
	compatSubscriptionLimit = 128
	compatSessionIdleTTL    = 15 * time.Minute
	compatHeartbeatInterval = 15 * time.Second
)

// SessionStore owns bounded released-protocol notification sessions. Share one
// store across request-local handlers and authenticate every request before
// calling [Handler.HandleMCP]. Registry authorization remains request-local.
type SessionStore struct {
	owner func(context.Context) (string, error)

	mu       sync.Mutex
	sessions map[string]*compatSession
}

// NewSessionStore creates a notification-session owner. owner must return a
// stable, opaque authenticated principal key including its authorization scope,
// never credentials. It must be non-nil.
func NewSessionStore(owner func(context.Context) (string, error)) *SessionStore {
	return &SessionStore{owner: owner, sessions: make(map[string]*compatSession)}
}

// Session fields are protected by SessionStore.mu. A connected stream retains
// the session; disconnected sessions expire after the idle window. State is
// bounded per store, and the host's owner key binds all requests to the same
// authenticated authorization boundary.
type compatSession struct {
	owner        string
	expiresAt    time.Time
	resources    []string
	listChanged  bool
	changed      chan struct{}
	streamCancel context.CancelFunc
	streamID     uint64
}

func (s *compatSession) notifyLocked() {
	close(s.changed)
	s.changed = make(chan struct{})
}

type compatResourceUpdate struct {
	update ResourceUpdate
	err    error
}
