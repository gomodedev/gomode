// Fake Qwen-Audio-Live: control WebSocket /api-ws/v1/live, session.update offer, Pion peer

// Package qwenlivetest fakes Alibaba's Qwen-Audio-Live control WebSocket with a real WebRTC peer, for tests without credentials.
//
// [Server] serves GET /api-ws/v1/live. It answers the offer in session.update
// with a Pion peer connection that receives the client's microphone and streams
// Opus audio, silence until [Session.Speak] plays a tone, and answers
// session.close with session.closed. Losing the WebSocket ends the session.
// Tests script the rest through [Session]. Protocol shapes follow genai's
// providers/alibaba DTOs and its docs/WEBRTC.md.
package qwenlivetest

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
	"github.com/gomodedev/gomode/internal/rtctest"
	"github.com/maruel/genai/providers/alibaba"
	"github.com/pion/webrtc/v4"
)

// maxFrameBytes bounds a control event.
const maxFrameBytes = 1 << 20

// Server is a fake Qwen-Audio-Live endpoint.
type Server struct {
	// URL is the server's http origin.
	URL string

	log      *slog.Logger
	srv      *httptest.Server
	api      *webrtc.API
	next     atomic.Int64
	sessions chan *Session
	ctx      context.Context
	cancel   context.CancelFunc
	// wg counts the control handlers, which srv does not track once hijacked.
	wg sync.WaitGroup
}

// New starts a fake Qwen-Audio-Live endpoint on a loopback port. Its WebRTC
// peers gather IPv4 host candidates on every interface. Close it after use.
func New(log *slog.Logger) (*Server, error) {
	if log == nil {
		return nil, errors.New("qwenlivetest: logger is required")
	}
	api, err := rtctest.NewAPI()
	if err != nil {
		return nil, err
	}
	s := &Server{log: log, api: api, sessions: make(chan *Session, 16)}
	s.ctx, s.cancel = context.WithCancel(context.Background())
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api-ws/v1/live", s.control)
	s.srv = httptest.NewServer(mux)
	s.URL = s.srv.URL
	return s, nil
}

// Close ends every session and stops the server, then closes Sessions.
func (s *Server) Close() {
	s.cancel()
	s.srv.Close()
	s.wg.Wait()
	close(s.sessions)
}

// Sessions delivers each session whose offer the server answers, in order,
// until Close.
func (s *Server) Sessions() <-chan *Session { return s.sessions }

// control serves one session over its control WebSocket.
func (s *Server) control(w http.ResponseWriter, r *http.Request) {
	s.wg.Add(1)
	defer s.wg.Done()
	ws, err := websocket.Accept(w, r, nil)
	if err != nil {
		return
	}
	defer func() { _ = ws.CloseNow() }()
	ws.SetReadLimit(maxFrameBytes)
	sess := &Session{
		id:     "sess_" + strconv.FormatInt(s.next.Add(1), 10),
		log:    s.log,
		ws:     ws,
		closed: make(chan struct{}),
		frames: make(chan []byte, 64),
	}
	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()
	defer context.AfterFunc(s.ctx, cancel)() //nolint:contextcheck // Close ends the session too.
	if err := sess.serve(ctx, s, r.URL.Query().Get("model")); err != nil {
		s.log.WarnContext(ctx, "qwenlivetest: session failed", "session", sess.id, "err", err)
	}
}

// Session is one fake Qwen-Audio-Live session.
type Session struct {
	// Config is the configuration that carried the client's offer.
	Config alibaba.LiveSessionConfig

	id     string
	log    *slog.Logger
	ws     *websocket.Conn
	peer   *rtctest.Peer
	voice  *rtctest.Voice
	closed chan struct{}
	frames chan []byte
	// seconds is the usage session.closed reports.
	seconds atomic.Int64
}

// Connected is closed once the client's peer connection connects.
func (s *Session) Connected() <-chan struct{} { return s.peer.Connected() }

// Closed is closed once the session, and its billing, ended.
func (s *Session) Closed() <-chan struct{} { return s.closed }

// MicrophonePackets counts the RTP packets of the client's microphone.
func (s *Session) MicrophonePackets() int64 { return s.peer.MicrophonePackets() }

// Speak plays the tone for d, then silence again.
func (s *Session) Speak(d time.Duration) { s.voice.Speak(d) }

// SetSeconds sets the session total that session.closed reports.
func (s *Session) SetSeconds(n int64) { s.seconds.Store(n) }

// Send writes one control event.
func (s *Session) Send(ctx context.Context, event string) error {
	return s.ws.Write(ctx, websocket.MessageText, []byte(event))
}

// Read returns the next event the control client sent after its offer. It
// returns [io.EOF] once the session ended.
func (s *Session) Read(ctx context.Context) ([]byte, error) {
	select {
	case b, ok := <-s.frames:
		if !ok {
			return nil, io.EOF
		}
		return b, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

// serve sets the session up and runs it until its WebSocket or ctx ends.
func (s *Session) serve(ctx context.Context, srv *Server, model string) error {
	if err := s.Send(ctx, fmt.Sprintf(`{"type":"session.created","event_id":"created","session":{"id":%q,"model":%q}}`, s.id, model)); err != nil {
		return err
	}
	_, b, err := s.ws.Read(ctx)
	if err != nil {
		return err
	}
	var update alibaba.LiveClientMessage
	if err := json.Unmarshal(b, &update); err != nil {
		return err
	}
	if update.Type != alibaba.LiveClientSessionUpdate || update.Session == nil || update.Session.Transport == nil {
		return fmt.Errorf("got %s, want an offer", b)
	}
	s.Config = *update.Session
	answer, err := s.answer(srv.api, s.Config.Transport.SDP)
	if err != nil {
		return err
	}
	defer s.stop()
	if err := s.Send(ctx, `{"type":"session.usage.updated","event_id":"offered","usage":{"seconds":3}}`); err != nil {
		return err
	}
	updated, err := json.Marshal(map[string]any{"type": alibaba.LiveServerSessionUpdated, "event_id": "updated", "session": alibaba.LiveSessionConfig{ID: s.id, Transport: &alibaba.LiveTransport{Type: alibaba.LiveTransportRTC, SDP: answer}}})
	if err != nil {
		return err
	}
	if err := s.Send(ctx, string(updated)); err != nil {
		return err
	}
	select {
	case srv.sessions <- s:
	case <-ctx.Done():
		return ctx.Err()
	}
	for {
		_, b, err := s.ws.Read(ctx)
		if err != nil {
			// The control client left.
			return nil
		}
		var ev alibaba.LiveClientMessage
		if err := json.Unmarshal(b, &ev); err != nil {
			return err
		}
		select {
		case s.frames <- b:
		default:
			s.log.WarnContext(ctx, "qwenlivetest: control event dropped", "type", ev.Type)
		}
		if ev.Type != alibaba.LiveClientSessionClose {
			continue
		}
		if err := s.Send(ctx, fmt.Sprintf(`{"type":"session.closed","event_id":"closed","reason":"close_requested","session":{"id":%q},"usage":{"seconds":%d},"client_event_id":%q}`, s.id, s.seconds.Load(), ev.EventID)); err != nil {
			return err
		}
		return s.ws.Close(websocket.StatusNormalClosure, "")
	}
}

// answer connects the session to the client's offer and returns the SDP
// answer.
func (s *Session) answer(api *webrtc.API, offer string) (string, error) {
	voice, err := rtctest.NewVoice(s.log, "qwen-live")
	if err != nil {
		return "", err
	}
	peer, err := rtctest.NewPeer(api, voice)
	if err != nil {
		voice.Close()
		return "", err
	}
	s.peer, s.voice = peer, voice
	sdp, err := peer.Answer(offer)
	if err != nil {
		voice.Close()
		return "", errors.Join(err, peer.Close())
	}
	return sdp, nil
}

// stop ends the session's media.
func (s *Session) stop() {
	s.voice.Close()
	_ = s.peer.Close()
	close(s.frames)
	close(s.closed)
}
