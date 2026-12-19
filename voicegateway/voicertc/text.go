// WebSocket text sessions where the client performs speech and the gateway runs the LLM.

package voicertc

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"sync"
	"time"

	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"

	"github.com/coder/websocket"

	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

const (
	// textReadLimit bounds one client text message.
	textReadLimit = 1 << 20
	// textWriteTimeout bounds one gateway message write.
	textWriteTimeout = 10 * time.Second
)

// serveTextSession upgrades r to a WebSocket and runs one text session. The
// voice gateway handler has matched r's text subprotocol to the route version.
//
// TODO: Delete serveTextSession and textSink once Android opens text sessions
// on the control WebSocket and v2 is deleted. Only Android's /voice/text route
// and the v2 text routes reach it; Bridge.ServeSession serves browser text
// sessions.
//
// The WebSocket carries the same JSON messages as the RTC voice-gateway data
// channel. websocket.Accept writes its own HTTP error response when the upgrade
// fails, so a returned error is for logging only.
func serveTextSession(ctx context.Context, log *slog.Logger, w http.ResponseWriter, r *http.Request, sessionID, activityLogDir string, backend *localStackBackend) error {
	protocol := voiceapi.ProtocolVersionFromContext(ctx)
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{Subprotocols: []string{protocol.TextSubprotocol()}})
	if err != nil {
		return fmt.Errorf("accept text session: %w", err)
	}
	defer func() { _ = conn.CloseNow() }()
	activity, err := openActivityLog(activityLogDir, sessionID, protocol)
	if err != nil {
		_ = conn.Close(websocket.StatusInternalError, "open voice activity log")
		return fmt.Errorf("open voice activity log: %w", err)
	}
	defer func() {
		if err := activity.close(); err != nil {
			log.WarnContext(ctx, "voicertc: close text activity log", "err", err)
		}
	}()
	conn.SetReadLimit(textReadLimit)
	sessionCtx, cancel := context.WithTimeout(ctx, sessionLifetime)
	defer cancel()
	sink := &textSink{conn: conn, cancel: cancel, ready: make(chan struct{}), log: log, activityLog: activity}
	// Until session.ready, the reader keeps reading so a disconnected client
	// cancels cold startup (model downloads, capacity waits) inside the setup
	// message, and it ends the session when a message arrives while another is
	// queued, which bounds buffering. The sink closes ready before it writes
	// session.ready, so a client may answer readiness immediately: from then on
	// the reader applies backpressure.
	incoming := make(chan []byte, 1)
	var reader sync.WaitGroup
	reader.Go(func() {
		defer cancel()
		for {
			kind, data, err := conn.Read(sessionCtx)
			if err != nil {
				status := websocket.CloseStatus(err)
				if sessionCtx.Err() == nil && status != websocket.StatusNormalClosure && status != websocket.StatusGoingAway {
					log.InfoContext(sessionCtx, "voicertc: text session closed", "err", err)
				}
				return
			}
			if kind != websocket.MessageText {
				continue
			}
			select {
			case <-sink.ready:
			default:
				var env voicev3.MessageEnvelope
				if json.Unmarshal(data, &env) == nil && env.Kind == voicev3.MessageKindSessionClose {
					return
				}
				select {
				case incoming <- data:
					continue
				default:
					cancel()
					sink.sendGatewayError(sessionCtx, "too many messages during local stack startup")
					return
				}
			}
			select {
			case incoming <- data:
			case <-sessionCtx.Done():
				return
			}
		}
	})
	defer func() { cancel(); reader.Wait() }()
	sess := backend.newTextSession(sessionCtx, sessionID, sink)
	defer func() {
		if err := sess.close(); err != nil {
			log.WarnContext(sessionCtx, "voicertc: close text session", "err", err)
		}
	}()
	for {
		var data []byte
		select {
		case data = <-incoming:
		case <-sessionCtx.Done():
			return nil
		}
		err := checkClientMessage(data)
		if err == nil {
			if logErr := activity.record(activitydata.SourceClient, data); logErr != nil {
				log.ErrorContext(sessionCtx, "voicertc: activity log write failed", "session", sessionID, "err", logErr)
				sink.sendGatewayError(sessionCtx, "activity log: "+logErr.Error())
				return nil
			}
			if data, err = clientProtocolMessage(protocol, data); err == nil {
				err = sess.acceptClientMessage(sessionCtx, data)
			}
		}
		if err != nil {
			if errors.Is(err, errSessionClosed) {
				return nil
			}
			if sessionCtx.Err() != nil {
				return err
			}
			log.WarnContext(sessionCtx, "voicertc: text session message", "err", err)
			sink.sendGatewayError(sessionCtx, "session: "+err.Error())
			return nil
		}
	}
}

// textSink carries gateway messages from a text session to its WebSocket write.
type textSink struct {
	cancel context.CancelFunc
	// ready closes before session.ready is written and ends startup buffering.
	// Only an accepted session.setup signals readiness, once per session.
	ready chan struct{}
	// log reports transport failures; activityLog records the conversation.
	log         *slog.Logger
	activityLog *activityLog

	mu   sync.Mutex
	conn *websocket.Conn
}

func (s *textSink) backendReady(ctx context.Context) {
	close(s.ready)
	_ = s.sendGatewayMessage(ctx, gatewaySessionReady())
}

// sendGatewayMessage records and delivers data, a v3 message, in the session's
// wire version.
func (s *textSink) sendGatewayMessage(ctx context.Context, data []byte) error {
	data, err := serverProtocolMessage(s.activityLog.protocol, data)
	if err != nil {
		return err
	}
	if err := s.activityLog.record(activitydata.SourceGateway, data); err != nil {
		s.reportUnrecordedError(ctx, fmt.Sprintf("activity log: %v", err))
		return err
	}
	return s.deliverGatewayMessage(ctx, data)
}

// reportUnrecordedError delivers a fatal error and ends the session.
func (s *textSink) reportUnrecordedError(ctx context.Context, message string) {
	if err := s.deliverGatewayMessage(context.WithoutCancel(ctx), mustGatewayServerMessage(&voicev3.Error{
		Kind:    voicev3.MessageKindError,
		Message: message,
	})); err != nil {
		s.log.WarnContext(ctx, "voicertc: deliver text gateway error failed", "err", err)
	}
	s.cancel()
}

// deliverGatewayMessage writes one message to the client without recording it.
func (s *textSink) deliverGatewayMessage(ctx context.Context, data []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	writeCtx, cancel := context.WithTimeout(ctx, textWriteTimeout)
	defer cancel()
	if err := s.conn.Write(writeCtx, websocket.MessageText, data); err != nil {
		return fmt.Errorf("write text session message: %w", err)
	}
	return nil
}

// sendGatewayError delivers a fatal error even when ctx is already canceled.
func (s *textSink) sendGatewayError(ctx context.Context, message string) {
	s.reportError(ctx, message, false)
}

// sendTurnError reports a failed turn and leaves the session usable.
func (s *textSink) sendTurnError(ctx context.Context, message string) {
	s.reportError(ctx, message, true)
}

// reportError delivers an error even when ctx is canceled. Delivery does not
// depend on the activity log; a log write failure ends the session through
// sendGatewayMessage, because the activity record can no longer describe the
// call.
func (s *textSink) reportError(ctx context.Context, message string, recoverable bool) {
	sendCtx := context.WithoutCancel(ctx)
	if err := s.sendGatewayMessage(sendCtx, mustGatewayServerMessage(&voicev3.Error{
		Kind:        voicev3.MessageKindError,
		Message:     message,
		Recoverable: recoverable,
	})); err != nil {
		s.log.WarnContext(sendCtx, "voicertc: report text gateway error failed", "err", err)
	}
}

func (s *textSink) cancelSession() {
	s.cancel()
}

// Text sessions send no audio; the client synthesizes speech from assistant text.
func (s *textSink) addAssistantPCM([]byte) {}

func (s *textSink) clearAssistantAudio() {}
