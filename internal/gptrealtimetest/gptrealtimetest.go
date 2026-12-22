// Fake OpenAI Realtime: /v1/realtime/calls, Pion peer, sideband, hangup, test server

// Package gptrealtimetest fakes OpenAI Realtime's WebRTC calls and their sideband with a real WebRTC peer, for tests without credentials.
//
// [Server] answers POST /v1/realtime/calls with a Pion peer connection that
// receives the client's microphone and streams Opus audio, silence until
// [Call.Speak] plays a tone. It serves the sideband at GET
// /v1/realtime?call_id={id}, which sends nothing on attach, and ends the call at
// POST /v1/realtime/calls/{id}/hangup. Tests script the rest through [Call].
// Protocol shapes follow genai's providers/openaibase DTOs and its
// docs/WEBRTC.md.
package gptrealtimetest

import (
	"context"
	"encoding/json/v2"
	"errors"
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
	"github.com/maruel/genai/providers/openaibase"
	"github.com/pion/webrtc/v4"
)

// maxFormBytes bounds a call creation request.
const maxFormBytes = 1 << 20

// callNotFound is OpenAI's answer for a call that ended or never existed.
const callNotFound = `{"error":{"message":"No session found for the provided call_id","type":"invalid_request_error"}}`

// Server is a fake OpenAI Realtime endpoint.
type Server struct {
	// URL is the server's http origin.
	URL string

	log   *slog.Logger
	srv   *httptest.Server
	api   *webrtc.API
	next  atomic.Int64
	calls chan *Call

	mu   sync.Mutex
	byID map[string]*Call
}

// New starts a fake OpenAI Realtime endpoint on a loopback port. Its WebRTC
// peers gather IPv4 host candidates on every interface. Close it after use.
func New(log *slog.Logger) (*Server, error) {
	if log == nil {
		return nil, errors.New("gptrealtimetest: logger is required")
	}
	api, err := rtctest.NewAPI()
	if err != nil {
		return nil, err
	}
	s := &Server{log: log, api: api, calls: make(chan *Call, 16), byID: make(map[string]*Call)}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/realtime/calls", s.create)
	mux.HandleFunc("POST /v1/realtime/calls/{id}/hangup", s.hangup)
	mux.HandleFunc("GET /v1/realtime", s.attach)
	s.srv = httptest.NewServer(mux)
	s.URL = s.srv.URL
	return s, nil
}

// Close stops the server and every call's media, and closes Calls.
func (s *Server) Close() {
	// srv.Close waits for handlers, so create sends no call after it.
	s.srv.Close()
	close(s.calls)
	s.mu.Lock()
	calls := make([]*Call, 0, len(s.byID))
	for id, c := range s.byID {
		calls = append(calls, c)
		delete(s.byID, id)
	}
	s.mu.Unlock()
	for _, c := range calls {
		c.stop()
	}
}

// Calls delivers each call the server answers, in order, until Close.
func (s *Server) Calls() <-chan *Call { return s.calls }

// create answers a call creation request with a new peer connection.
func (s *Server) create(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, maxFormBytes)
	if err := r.ParseMultipartForm(maxFormBytes); err != nil { //nolint:gosec // G120: MaxBytesReader bounds the body.
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	c := &Call{
		log:      s.log,
		attached: make(chan struct{}),
		closed:   make(chan struct{}),
		frames:   make(chan []byte, 64),
	}
	if err := json.Unmarshal([]byte(r.PostFormValue("session")), &c.Session); err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	answer, err := c.answer(s.api, r.PostFormValue("sdp"))
	if err != nil {
		s.log.WarnContext(r.Context(), "gptrealtimetest: answer failed", "err", err)
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	c.ID = "rtc_" + strconv.FormatInt(s.next.Add(1), 10)
	s.mu.Lock()
	s.byID[c.ID] = c
	s.mu.Unlock()
	w.Header().Set("Content-Type", "application/sdp")
	w.Header().Set("Location", "/v1/realtime/calls/"+c.ID)
	w.WriteHeader(http.StatusCreated)
	if _, err := io.WriteString(w, answer); err != nil { //nolint:gosec // G705: the SDP answer is not served as HTML.
		s.log.WarnContext(r.Context(), "gptrealtimetest: write answer", "err", err)
	}
	s.calls <- c
}

// hangup ends a call.
func (s *Server) hangup(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	s.mu.Lock()
	c := s.byID[id]
	delete(s.byID, id)
	s.mu.Unlock()
	if c == nil {
		http.Error(w, callNotFound, http.StatusNotFound)
		return
	}
	c.stop()
}

// attach serves a call's sideband.
func (s *Server) attach(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	c := s.byID[r.URL.Query().Get("call_id")]
	s.mu.Unlock()
	if c == nil {
		http.Error(w, callNotFound, http.StatusNotFound)
		return
	}
	ws, err := websocket.Accept(w, r, nil)
	if err != nil {
		return
	}
	ws.SetReadLimit(maxFormBytes)
	c.serve(r.Context(), ws)
}

// Call is one fake OpenAI Realtime call.
type Call struct {
	// ID is the call ID.
	ID string
	// Session is the configuration the call was created with.
	Session openaibase.SessionConfig

	log      *slog.Logger
	peer     *rtctest.Peer
	voice    *rtctest.Voice
	attached chan struct{}
	closed   chan struct{}
	frames   chan []byte

	mu sync.Mutex
	ws *websocket.Conn
}

// Connected is closed once the client's peer connection connects.
func (c *Call) Connected() <-chan struct{} { return c.peer.Connected() }

// Attached is closed once the sideband attaches. A call takes one.
func (c *Call) Attached() <-chan struct{} { return c.attached }

// Closed is closed once the call hung up.
func (c *Call) Closed() <-chan struct{} { return c.closed }

// MicrophonePackets counts the RTP packets of the client's microphone.
func (c *Call) MicrophonePackets() int64 { return c.peer.MicrophonePackets() }

// Speak plays the tone for d, then silence again.
func (c *Call) Speak(d time.Duration) { c.voice.Speak(d) }

// Send writes one sideband event once the sideband attached.
func (c *Call) Send(ctx context.Context, event string) error {
	select {
	case <-c.attached:
	case <-ctx.Done():
		return ctx.Err()
	}
	c.mu.Lock()
	ws := c.ws
	c.mu.Unlock()
	return ws.Write(ctx, websocket.MessageText, []byte(event))
}

// Read returns the next event the sideband client sent.
func (c *Call) Read(ctx context.Context) ([]byte, error) {
	select {
	case b := <-c.frames:
		return b, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

// answer connects the call to the client's offer and returns the SDP answer.
func (c *Call) answer(api *webrtc.API, offer string) (string, error) {
	voice, err := rtctest.NewVoice(c.log, "gpt-realtime")
	if err != nil {
		return "", err
	}
	peer, err := rtctest.NewPeer(api, voice)
	if err != nil {
		voice.Close()
		return "", err
	}
	c.peer, c.voice = peer, voice
	sdp, err := peer.Answer(offer)
	if err != nil {
		voice.Close()
		return "", errors.Join(err, peer.Close())
	}
	return sdp, nil
}

// serve runs the sideband until it closes. Closing it leaves the call running.
func (c *Call) serve(ctx context.Context, ws *websocket.Conn) {
	c.mu.Lock()
	c.ws = ws
	c.mu.Unlock()
	close(c.attached)
	for {
		_, b, err := ws.Read(ctx)
		if err != nil {
			return
		}
		select {
		case c.frames <- b:
		default:
			c.log.WarnContext(ctx, "gptrealtimetest: sideband event dropped", "event", string(b))
		}
	}
}

// stop ends the call's media and sideband, once: who removes the call from the
// server stops it.
func (c *Call) stop() {
	c.voice.Close()
	_ = c.peer.Close()
	c.mu.Lock()
	ws := c.ws
	c.mu.Unlock()
	if ws != nil {
		_ = ws.CloseNow()
	}
	close(c.closed)
}
