// Package gptlivetest fakes OpenAI's GPT-Live session creation and sideband with a real WebRTC peer, for tests without credentials.
//
// [Server] answers POST /v1/live/sessions with a Pion peer connection that
// receives the client's microphone and streams Opus audio, silence until
// [Session.Speak] plays a tone, as GPT-Live streams continuous audio. It serves
// the sideband at GET /v1/live/sessions/{id}/attach, sends session.started,
// and answers session.close with session.closed. Tests script the rest
// through [Session]. Protocol shapes follow genai's providers/openairesponses
// DTOs and its docs/WEBRTC.md.
package gptlivetest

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
	"github.com/maruel/genai/providers/openairesponses"
	"github.com/pion/webrtc/v4"
)

// Server is a fake GPT-Live endpoint.
type Server struct {
	// URL is the server's http origin.
	URL string

	log      *slog.Logger
	srv      *httptest.Server
	api      *webrtc.API
	next     atomic.Int64
	sessions chan *Session

	mu   sync.Mutex
	byID map[string]*Session
}

// New starts a fake GPT-Live endpoint on a loopback port. Its WebRTC peers
// gather IPv4 host candidates on every interface. Close it after use.
func New(log *slog.Logger) (*Server, error) {
	if log == nil {
		return nil, errors.New("gptlivetest: logger is required")
	}
	api, err := rtctest.NewAPI()
	if err != nil {
		return nil, err
	}
	s := &Server{
		log:      log,
		api:      api,
		sessions: make(chan *Session, 16),
		byID:     make(map[string]*Session),
	}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/live/sessions", s.create)
	mux.HandleFunc("GET /v1/live/sessions/{id}/attach", s.attach)
	s.srv = httptest.NewServer(mux)
	s.URL = s.srv.URL
	return s, nil
}

// Close stops the server and every session's media, and closes Sessions.
func (s *Server) Close() {
	// srv.Close waits for handlers, so create sends no session after it.
	s.srv.Close()
	close(s.sessions)
	s.mu.Lock()
	sessions := make([]*Session, 0, len(s.byID))
	for _, sess := range s.byID {
		sessions = append(sessions, sess)
	}
	s.mu.Unlock()
	for _, sess := range sessions {
		sess.stop()
	}
}

// Sessions delivers each session the server creates, in order, until Close.
func (s *Server) Sessions() <-chan *Session {
	return s.sessions
}

// Transport returns a round tripper that sends every request, and every
// WebSocket upgrade, to the server, whatever its URL's host.
func (s *Server) Transport() http.RoundTripper {
	t, err := rtctest.Redirect(s.URL)
	if err != nil {
		panic(err)
	}
	return t
}

// create answers a session creation request with a new peer connection.
func (s *Server) create(w http.ResponseWriter, r *http.Request) {
	var req openairesponses.LiveCreateRequest
	if err := json.UnmarshalRead(io.LimitReader(r.Body, 1<<20), &req); err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	if req.Transport.Type != openairesponses.LiveTransportWebRTC || req.Transport.SDP == "" {
		http.Error(w, "webrtc transport required", http.StatusBadRequest)
		return
	}
	sess, answer, err := s.newSession(&req)
	if err != nil {
		s.log.WarnContext(r.Context(), "gptlivetest: answer failed", "err", err)
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusCreated)
	resp := openairesponses.LiveCreateResponse{Session: openairesponses.LiveCreatedSession{ID: sess.ID}, Transport: openairesponses.LiveTransport{Type: openairesponses.LiveTransportWebRTC, SDP: answer}}
	if err := json.MarshalWrite(w, &resp); err != nil {
		s.log.WarnContext(r.Context(), "gptlivetest: write answer", "err", err)
	}
	s.sessions <- sess
}

func (s *Server) newSession(req *openairesponses.LiveCreateRequest) (*Session, string, error) {
	pc, err := s.api.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		return nil, "", err
	}
	voice, err := rtctest.NewVoice(s.log, "gpt-live")
	if err != nil {
		return nil, "", errors.Join(err, pc.Close())
	}
	if _, err := pc.AddTrack(voice.Track); err != nil {
		voice.Close()
		return nil, "", errors.Join(err, pc.Close())
	}
	sess := &Session{
		ID:        "live_" + strconv.FormatInt(s.next.Add(1), 10),
		Request:   *req,
		log:       s.log,
		pc:        pc,
		voice:     voice,
		connected: make(chan struct{}),
		attached:  make(chan struct{}),
		closed:    make(chan struct{}),
		frames:    make(chan []byte, 64),
	}
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateConnected {
			sess.connectOnce.Do(func() { close(sess.connected) })
		}
	})
	pc.OnTrack(func(t *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		sess.wg.Go(func() {
			for {
				if _, _, err := t.ReadRTP(); err != nil {
					return
				}
				sess.mic.Add(1)
			}
		})
	})
	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		sess.mu.Lock()
		sess.channels = append(sess.channels, dc.Label())
		sess.mu.Unlock()
	})
	answer, err := rtctest.Answer(pc, req.Transport.SDP)
	if err != nil {
		voice.Close()
		return nil, "", errors.Join(err, pc.Close())
	}
	s.mu.Lock()
	s.byID[sess.ID] = sess
	s.mu.Unlock()
	return sess, answer, nil
}

// attach serves a session's sideband.
func (s *Server) attach(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	sess := s.byID[r.PathValue("id")]
	s.mu.Unlock()
	if sess == nil {
		http.Error(w, "unknown session", http.StatusNotFound)
		return
	}
	if r.URL.Query().Get("graceful_close") != "false" {
		http.Error(w, "graceful_close=false required", http.StatusBadRequest)
		return
	}
	ws, err := websocket.Accept(w, r, nil)
	if err != nil {
		return
	}
	ws.SetReadLimit(1 << 20)
	sess.serve(r.Context(), ws)
}

// Session is one fake GPT-Live session.
type Session struct {
	// ID is the session ID.
	ID string
	// Request is the session creation request, with the client's offer.
	Request openairesponses.LiveCreateRequest

	log         *slog.Logger
	pc          *webrtc.PeerConnection
	voice       *rtctest.Voice
	connected   chan struct{}
	connectOnce sync.Once
	attached    chan struct{}
	attachOnce  sync.Once
	closed      chan struct{}
	closeOnce   sync.Once
	frames      chan []byte
	stopOnce    sync.Once
	wg          sync.WaitGroup
	mic         atomic.Int64
	// seconds is the usage session.closed reports.
	seconds atomic.Int64

	mu       sync.Mutex
	ws       *websocket.Conn
	channels []string
}

// Connected is closed once the client's peer connection connects.
func (s *Session) Connected() <-chan struct{} { return s.connected }

// Attached is closed once the sideband attaches.
func (s *Session) Attached() <-chan struct{} { return s.attached }

// Closed is closed once the sideband asked to close the session and got
// session.closed.
func (s *Session) Closed() <-chan struct{} { return s.closed }

// MicrophonePackets counts the RTP packets of the client's microphone.
func (s *Session) MicrophonePackets() int64 { return s.mic.Load() }

// DataChannels lists the labels of the data channels the client opened.
func (s *Session) DataChannels() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]string(nil), s.channels...)
}

// Speak plays the tone for d, then silence again.
func (s *Session) Speak(d time.Duration) {
	s.voice.Speak(d)
}

// SetSeconds sets the session total that session.closed reports.
func (s *Session) SetSeconds(n int64) { s.seconds.Store(n) }

// Send writes one sideband event once the sideband attached.
func (s *Session) Send(ctx context.Context, event string) error {
	select {
	case <-s.attached:
	case <-ctx.Done():
		return ctx.Err()
	}
	s.mu.Lock()
	ws := s.ws
	s.mu.Unlock()
	return ws.Write(ctx, websocket.MessageText, []byte(event))
}

// Read returns the next event the sideband client sent.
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

// serve runs the sideband until it closes.
func (s *Session) serve(ctx context.Context, ws *websocket.Conn) {
	s.mu.Lock()
	s.ws = ws
	s.mu.Unlock()
	started := fmt.Sprintf(`{"type":"session.started","event_id":"started","session":{"id":%q,"model":%q,"status":"active","audio":{}}}`, s.ID, s.Request.Session.Model)
	if err := ws.Write(ctx, websocket.MessageText, []byte(started)); err != nil {
		return
	}
	s.attachOnce.Do(func() { close(s.attached) })
	defer close(s.frames)
	for {
		_, b, err := ws.Read(ctx)
		if err != nil {
			return
		}
		var ev struct {
			Type string `json:"type"`
		}
		if err := json.Unmarshal(b, &ev); err != nil {
			s.log.WarnContext(ctx, "gptlivetest: invalid sideband event", "err", err)
			return
		}
		select {
		case s.frames <- b:
		default:
			s.log.WarnContext(ctx, "gptlivetest: sideband event dropped", "type", ev.Type)
		}
		if ev.Type == string(openairesponses.LiveEventSessionClose) {
			closed := fmt.Sprintf(`{"type":"session.closed","event_id":"closed","reason":"close_requested","session":{"id":%q,"model":%q,"status":"active","audio":{}},"usage":{"seconds":%d}}`, s.ID, s.Request.Session.Model, s.seconds.Load())
			_ = ws.Write(ctx, websocket.MessageText, []byte(closed))
			s.closeOnce.Do(func() { close(s.closed) })
			_ = ws.Close(websocket.StatusNormalClosure, "")
			s.stop()
			return
		}
	}
}

// stop ends the session's media and sideband.
func (s *Session) stop() {
	s.stopOnce.Do(func() {
		s.voice.Close()
		_ = s.pc.Close()
		s.mu.Lock()
		ws := s.ws
		s.mu.Unlock()
		if ws != nil {
			_ = ws.CloseNow()
		}
	})
	s.wg.Wait()
}
