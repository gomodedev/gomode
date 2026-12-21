// Control WebSocket delivery: ordered gateway messages that survive a dropped connection until the session resumes.

package voicertc

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"time"

	"github.com/coder/websocket"

	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

const (
	// controlResumeWindow is how long a resumable session waits for a new
	// control WebSocket after its connection drops; [voicev3.SessionResume]
	// documents it.
	controlResumeWindow = 30 * time.Second
	// controlReplayBytes bounds the gateway messages a session keeps to send
	// again on resume.
	controlReplayBytes = 1 << 20
	// controlFirstMessageTimeout bounds the wait for a new control WebSocket's
	// session.setup or session.resume.
	controlFirstMessageTimeout = 30 * time.Second
)

var (
	// errResumeWindow ends a session whose dropped control WebSocket was not
	// replaced within controlResumeWindow.
	errResumeWindow = errors.New("control WebSocket not resumed")
	// errCannotResume rejects a session.resume.
	errCannotResume = errors.New("session cannot resume")
)

// controlLink delivers one session's gateway messages over its current control
// WebSocket and admits its client messages, counting both for resume.
//
// The session becomes resumable once it sends session.ready. Before that, a
// dropped connection ends the session. A resumable session that loses its connection keeps sending into the replay
// buffer for controlResumeWindow; resume attaches a new connection, which
// replaces any attached one, and sends again what the client has not received.
type controlLink struct {
	log     *slog.Logger
	session string
	// cancel ends the session with a cause.
	cancel context.CancelCauseFunc

	// admitMu orders admission of client messages against resume: an admitted
	// message is queued or handled before a resume reads the count.
	admitMu sync.Mutex

	mu     sync.Mutex
	conn   *websocket.Conn // nil while detached
	ready  bool
	closed bool
	token  string
	// sent counts the gateway messages; replay holds the latest of them, the
	// last one being message sent.
	sent        int64
	replay      [][]byte
	replayBytes int
	// received counts the admitted client messages, peer.playback excluded.
	received int64
	expiry   *time.Timer
}

func newControlLink(log *slog.Logger, session string, conn *websocket.Conn, cancel context.CancelCauseFunc) *controlLink {
	return &controlLink{log: log, session: session, conn: conn, cancel: cancel}
}

// sendReady sends session.ready, data, and makes the session resumable. The
// client receives it with the first resume token; the replay buffer keeps data,
// so a replayed session.ready never carries a stale token.
func (l *controlLink) sendReady(ctx context.Context, data []byte) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.ready = true
	l.token = rand.Text()
	wire := mustGatewayServerMessage(&voicev3.SessionReady{Kind: voicev3.MessageKindSessionReady, ResumeToken: l.token})
	return l.sendLocked(ctx, data, wire)
}

// isReady reports whether the session sent session.ready.
func (l *controlLink) isReady() bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.ready
}

// matches reports in constant time whether token resumes the session.
func (l *controlLink) matches(token string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return !l.closed && l.token != "" && subtle.ConstantTimeCompare([]byte(l.token), []byte(token)) == 1
}

// send delivers one gateway message and keeps it for replay. A ready session
// detaches the connection on a failed write and returns nil. Otherwise a failed
// write ends the session and returns the error.
func (l *controlLink) send(ctx context.Context, data []byte) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.sendLocked(ctx, data, data)
}

// sendLocked keeps kept for replay and writes wire.
func (l *controlLink) sendLocked(ctx context.Context, kept, wire []byte) error {
	l.sent++
	l.replay = append(l.replay, kept)
	l.replayBytes += len(kept)
	for l.replayBytes > controlReplayBytes {
		l.replayBytes -= len(l.replay[0])
		l.replay[0] = nil
		l.replay = l.replay[1:]
	}
	if l.conn == nil {
		return nil
	}
	if err := l.writeLocked(ctx, wire); err != nil {
		buffered := l.ready
		l.detachLocked(l.conn, fmt.Errorf("write control message: %w", err))
		if !buffered {
			return err
		}
	}
	return nil
}

// writeLocked writes one message to the attached connection.
func (l *controlLink) writeLocked(ctx context.Context, data []byte) error {
	writeCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), textWriteTimeout)
	defer cancel()
	return l.conn.Write(writeCtx, websocket.MessageText, data)
}

// admit counts a client message that conn read. It returns false when conn no
// longer carries the session; the client sends that message again on resume.
// The caller holds admitMu until it queued or handled the message.
func (l *controlLink) admit(conn *websocket.Conn) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.conn != conn {
		return false
	}
	l.received++
	return true
}

// carries reports whether conn carries the session, for a client message
// outside the resume sequence.
func (l *controlLink) carries(conn *websocket.Conn) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.conn == conn
}

// detach releases conn after its read failed with err.
func (l *controlLink) detach(conn *websocket.Conn, err error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.detachLocked(conn, err)
}

// detachLocked releases conn if it is attached. A close frame with status 1000
// or 1001 ends the session, as does any drop before session.ready.
// Otherwise the session waits controlResumeWindow for resume.
func (l *controlLink) detachLocked(conn *websocket.Conn, err error) {
	if l.conn != conn || conn == nil {
		return
	}
	l.conn = nil
	_ = conn.CloseNow()
	status := websocket.CloseStatus(err)
	if status == websocket.StatusNormalClosure || status == websocket.StatusGoingAway {
		l.cancel(errClientClosed)
		return
	}
	if !l.ready || l.closed {
		l.cancel(fmt.Errorf("control WebSocket lost: %w", err))
		return
	}
	l.log.Info("voicertc: control WebSocket lost; waiting for resume", "session", l.session, "err", err)
	l.expiry = time.AfterFunc(controlResumeWindow, func() { l.cancel(errResumeWindow) })
}

// resume attaches conn for a client that got the first received gateway messages,
// replacing any attached connection. It sends session.resumed with a new token
// and the messages the client missed. It fails before session.ready, after
// close, or when the session has dropped a message the client did not receive.
func (l *controlLink) resume(ctx context.Context, conn *websocket.Conn, received int64) error {
	l.admitMu.Lock()
	defer l.admitMu.Unlock()
	l.mu.Lock()
	defer l.mu.Unlock()
	first := l.sent - int64(len(l.replay)) + 1
	if l.closed || !l.ready || received < first-1 || received > l.sent {
		return errCannotResume
	}
	if l.expiry != nil {
		l.expiry.Stop()
		l.expiry = nil
	}
	if l.conn != nil {
		_ = l.conn.CloseNow()
	}
	l.conn = conn
	l.token = rand.Text()
	data := mustGatewayServerMessage(&voicev3.SessionResumed{Kind: voicev3.MessageKindSessionResumed, ResumeToken: l.token, Received: l.received})
	err := l.writeLocked(ctx, data)
	for _, msg := range l.replay[received-first+1:] {
		if err != nil {
			break
		}
		err = l.writeLocked(ctx, msg)
	}
	if err != nil {
		l.detachLocked(conn, fmt.Errorf("write control message: %w", err))
		return nil
	}
	l.log.Info("voicertc: control WebSocket resumed", "session", l.session, "replayed", l.sent-received)
	return nil
}

// close stops resume and closes the attached connection with status.
func (l *controlLink) close(status websocket.StatusCode) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.closed = true
	if l.expiry != nil {
		l.expiry.Stop()
		l.expiry = nil
	}
	if l.conn != nil {
		_ = l.conn.Close(status, "")
		l.conn = nil
	}
}
