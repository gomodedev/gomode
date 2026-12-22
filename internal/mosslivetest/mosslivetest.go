// Fake MOSS-Live: WebRTC grants, TURN relay candidates, three data channels, test server

// Package mosslivetest fakes MOSS-Live's WebRTC endpoints with real WebRTC peers behind a TURN server, for tests without credentials.
//
// [Server] grants connections, answers the offer that each grant authorizes
// with a Pion peer connection, and closes sessions. As MOSS does, it issues new
// TURN credentials with each grant, takes TURN relay candidates only and creates
// its end of the three data channels itself. It resumes no session. A session
// attaches and confirms its settings by itself, and reports 1.5 s of usage in
// session.closed when its owner ends it. Tests script the conversation
// through [Session]. Protocol shapes follow genai's providers/moss
// DTOs and its docs/WEBRTC.md.
package mosslivetest

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gomodedev/gomode/internal/rtctest"
	"github.com/maruel/genai/providers/moss"
	"github.com/pion/logging"
	"github.com/pion/turn/v5"
	"github.com/pion/webrtc/v4"
)

// SecretPrefix starts every credential that the server issues.
const SecretPrefix = "moss-secret-"

const turnRealm = "mosslivetest"

// Server is a fake MOSS-Live endpoint.
type Server struct {
	// URL is the server's http origin.
	URL string
	// AtLimit makes the server refuse offers as above the account's concurrent
	// connections.
	AtLimit atomic.Bool

	log      *slog.Logger
	srv      *httptest.Server
	turn     *turn.Server
	turnLog  *turnLoggerFactory
	turnURL  string
	api      *webrtc.API
	voice    *rtctest.Voice
	next     atomic.Int64
	sessions chan *Session

	mu sync.Mutex
	// grants holds the unused connect credentials.
	grants map[string]struct{}
	byID   map[string]*Session
}

// New starts a fake MOSS-Live endpoint and its TURN server on loopback ports.
// Its grants name the TURN server at turnIP, the address by which clients reach
// the host's loopback. Close it after use.
func New(ctx context.Context, log *slog.Logger, turnIP string) (*Server, error) {
	if log == nil {
		return nil, errors.New("mosslivetest: logger is required")
	}
	api, err := rtctest.NewAPI()
	if err != nil {
		return nil, err
	}
	voice, err := rtctest.NewVoice(log, "moss-live")
	if err != nil {
		return nil, err
	}
	conn, err := (&net.ListenConfig{}).ListenPacket(ctx, "udp4", "127.0.0.1:0")
	if err != nil {
		voice.Close()
		return nil, err
	}
	_, port, err := net.SplitHostPort(conn.LocalAddr().String())
	if err != nil {
		voice.Close()
		return nil, errors.Join(err, conn.Close())
	}
	s := &Server{
		log:      log,
		turnLog:  &turnLoggerFactory{log: log},
		turnURL:  "turn:" + net.JoinHostPort(turnIP, port) + "?transport=udp",
		api:      api,
		voice:    voice,
		sessions: make(chan *Session, 16),
		grants:   make(map[string]struct{}),
		byID:     make(map[string]*Session),
	}
	s.turn, err = turn.NewServer(turn.ServerConfig{
		Realm:         turnRealm,
		LoggerFactory: s.turnLog,
		AuthHandler: func(ra *turn.RequestAttributes) (string, []byte, bool) {
			// The credential of a user name is the name with a suffix.
			return ra.Username, turn.GenerateAuthKey(ra.Username, turnRealm, turnCredential(ra.Username)), strings.Contains(ra.Username, SecretPrefix)
		},
		PacketConnConfigs: []turn.PacketConnConfig{{
			PacketConn: conn,
			// Relay on loopback; rtctest.NewAPI includes 127.0.0.1 host candidates so
			// the relay reaches the peer on Windows as well as Linux.
			RelayAddressGenerator: &turn.RelayAddressGeneratorStatic{RelayAddress: net.IPv4(127, 0, 0, 1), Address: "127.0.0.1"},
		}},
	})
	if err != nil {
		voice.Close()
		return nil, errors.Join(err, conn.Close())
	}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/realtime/rtc/grants", s.grant)
	mux.HandleFunc("POST /v1/realtime/rtc/offers", s.offer)
	mux.HandleFunc("POST /v1/realtime/rtc/sessions/{id}/close", s.end)
	s.srv = httptest.NewServer(mux)
	s.URL = s.srv.URL
	return s, nil
}

// Close stops the server and every session's media, and closes Sessions.
func (s *Server) Close() {
	// srv.Close waits for handlers, so offer sends no session after it.
	s.srv.Close()
	close(s.sessions)
	for _, session := range s.byID {
		session.stop()
	}
	s.voice.Close()
	s.turnLog.stop()
	if err := s.turn.Close(); err != nil {
		s.log.Warn("mosslivetest: close TURN server", "err", err)
	}
}

// Sessions delivers each session the server creates, in order, until Close.
func (s *Server) Sessions() <-chan *Session { return s.sessions }

// Transport returns a round tripper that sends every request to the server,
// whatever its URL's host.
func (s *Server) Transport() http.RoundTripper {
	t, err := rtctest.Redirect(s.URL)
	if err != nil {
		panic(err)
	}
	return t
}

// grant authorizes one connection for the owner of an API key.
func (s *Server) grant(w http.ResponseWriter, r *http.Request) {
	var req moss.RTCGrantRequest
	if err := json.UnmarshalRead(r.Body, &req); err != nil || req.Model == "" {
		s.refuse(w, http.StatusBadRequest, "invalid_request", "model is required")
		return
	}
	if key := bearer(r); key == "" || strings.HasPrefix(key, SecretPrefix) {
		s.refuse(w, http.StatusUnauthorized, "invalid_api_key", "an API key is required")
		return
	}
	n := strconv.FormatInt(s.next.Add(1), 10)
	g := moss.RTCGrant{ConnectCredential: SecretPrefix + "connect-" + n, ExpiresIn: 120}
	user := "1790000000:" + SecretPrefix + "user-" + n
	g.RTCConfiguration.ICEServers = []moss.RTCICEServer{{URLs: []string{s.turnURL}, Username: user, Credential: turnCredential(user)}}
	g.RTCConfiguration.ICETransportPolicy = moss.ICETransportRelay
	g.Protocol.Version = "moss-live-rtc-v1"
	s.mu.Lock()
	s.grants[g.ConnectCredential] = struct{}{}
	s.mu.Unlock()
	s.write(w, &g)
}

// offer answers the offer that a grant authorizes, and creates its session.
func (s *Server) offer(w http.ResponseWriter, r *http.Request) {
	var req moss.RTCOffer
	if err := json.UnmarshalRead(r.Body, &req); err != nil || r.Header.Get("Idempotency-Key") == "" {
		s.refuse(w, http.StatusBadRequest, "invalid_request", "an offer and Idempotency-Key are required")
		return
	}
	if s.AtLimit.Load() {
		s.refuse(w, http.StatusTooManyRequests, "106111008", "task concurrency limit exceeded")
		return
	}
	if !strings.Contains(req.SDP, " typ relay ") || strings.Contains(req.SDP, " typ host ") {
		s.refuse(w, http.StatusBadRequest, "unsupported_rtc_media", "relay candidates are required")
		return
	}
	credential := bearer(r)
	s.mu.Lock()
	_, ok := s.grants[credential]
	delete(s.grants, credential)
	s.mu.Unlock()
	if !ok {
		s.refuse(w, http.StatusUnauthorized, "invalid_connect_credential", "invalid_connect_credential")
		return
	}
	n := strconv.FormatInt(s.next.Add(1), 10)
	session := &Session{
		id: "rtc-" + n, log: s.log, closed: make(chan struct{}), messages: map[string]chan []byte{},
		control: SecretPrefix + "control-" + n, voice: s.voice, dcs: map[string]*webrtc.DataChannel{},
	}
	for _, c := range channels {
		session.messages[c.label] = make(chan []byte, 256)
	}
	sdp, err := session.connect(s.api, req.SDP)
	if err != nil {
		s.log.WarnContext(r.Context(), "mosslivetest: answer failed", "err", err)
		s.refuse(w, http.StatusBadRequest, "invalid_offer", err.Error())
		return
	}
	s.mu.Lock()
	s.byID[session.id] = session
	s.mu.Unlock()
	s.sessions <- session
	s.write(w, &moss.RTCAnswer{Type: "answer", SDP: sdp, SessionID: session.id, ControlCredential: session.control, MaxConnectionSeconds: 3600, ResumeWindowSeconds: 60})
}

// end closes a session at the request of its owner.
func (s *Server) end(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	session := s.byID[r.PathValue("id")]
	s.mu.Unlock()
	if session == nil || bearer(r) != session.control {
		s.refuse(w, http.StatusUnauthorized, "invalid_control_credential", "invalid_control_credential")
		return
	}
	session.end()
	s.write(w, map[string]string{"state": "closed"})
}

func (s *Server) refuse(w http.ResponseWriter, status int, code, message string) {
	var e moss.RTCErrorResponse
	e.Error.Code, e.Error.Message = code, message
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	s.write(w, &e)
}

func (s *Server) write(w http.ResponseWriter, v any) {
	if err := json.MarshalWrite(w, v); err != nil {
		s.log.Warn("mosslivetest: write response", "err", err)
	}
}

// channels lists the data channels of a session, whose stream IDs are their
// order.
var channels = []struct {
	label string
	init  webrtc.DataChannelInit
}{
	{"control", webrtc.DataChannelInit{ID: new(uint16(0)), Negotiated: new(true)}},
	{"rtc-ctl", webrtc.DataChannelInit{ID: new(uint16(1)), Negotiated: new(true)}},
	{"telemetry", webrtc.DataChannelInit{ID: new(uint16(2)), Negotiated: new(true), Ordered: new(false), MaxRetransmits: new(uint16(0))}},
}

// Session is one fake MOSS-Live session.
type Session struct {
	id string

	log *slog.Logger
	// closed is closed once the owner ended the session.
	closed   chan struct{}
	messages map[string]chan []byte
	endOnce  sync.Once
	wg       sync.WaitGroup

	// control is the control credential. connect sets peer and dcs, which are
	// immutable once the server delivers the session.
	control string
	voice   *rtctest.Voice
	peer    *rtctest.Peer
	dcs     map[string]*webrtc.DataChannel

	mu sync.Mutex
	// written lists the labels of the channels the client wrote on, in order.
	written []string
}

// Connected is closed once the client's peer connection connects.
func (s *Session) Connected() <-chan struct{} { return s.peer.Connected() }

// Closed is closed once the session's owner ended it.
func (s *Session) Closed() <-chan struct{} { return s.closed }

// Send writes one message on a data channel.
func (s *Session) Send(label, message string) error {
	return s.dcs[label].SendText(message)
}

// Speak starts the session's only reply, which plays the tone for d. MOSS then
// takes the client's playback positions on the telemetry channel.
func (s *Session) Speak(d time.Duration) {
	if err := s.Send("rtc-ctl", `{"action":"rtc.scope_start","data":{"run_id":"run-1","turn_id":"1","start_sample":0}}`); err != nil {
		s.log.Warn("mosslivetest: start reply", "err", err)
	}
	s.voice.Speak(d)
}

// MicrophonePackets counts the RTP packets of the client's microphone.
func (s *Session) MicrophonePackets() int64 { return s.peer.MicrophonePackets() }

// DataChannels lists the labels of the channels the client wrote on, in order
// of the first message.
func (s *Session) DataChannels() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]string{}, s.written...)
}

// Read returns the next message that the client wrote on the channel labelled
// label. The control channel omits attach_session.
func (s *Session) Read(ctx context.Context, label string) ([]byte, error) {
	select {
	case b := <-s.messages[label]:
		return b, nil
	case <-ctx.Done():
		return nil, fmt.Errorf("no message on %s: %w", label, ctx.Err())
	}
}

// connect answers the client's offer.
func (s *Session) connect(api *webrtc.API, offer string) (string, error) {
	peer, err := rtctest.NewPeer(api, s.voice)
	if err != nil {
		return "", err
	}
	s.peer = peer
	for i := range channels {
		c := &channels[i]
		dc, err := peer.PC.CreateDataChannel(c.label, &c.init)
		if err != nil {
			return "", errors.Join(err, peer.Close())
		}
		s.dcs[c.label] = dc
		dc.OnMessage(func(m webrtc.DataChannelMessage) { s.receive(dc, m.Data) })
	}
	sdp, err := peer.Answer(offer)
	if err != nil {
		return "", errors.Join(err, peer.Close())
	}
	return sdp, nil
}

// receive queues one client message for Read, and answers the setup ones.
func (s *Session) receive(dc *webrtc.DataChannel, data []byte) {
	var m struct {
		Action    moss.ClientAction `json:"action"`
		SessionID string            `json:"session_id"`
	}
	if err := json.Unmarshal(data, &m); err != nil {
		s.log.Warn("mosslivetest: invalid client message", "channel", dc.Label(), "err", err)
		return
	}
	s.mu.Lock()
	if !slices.Contains(s.written, dc.Label()) {
		s.written = append(s.written, dc.Label())
	}
	s.mu.Unlock()
	reply := ""
	switch {
	case m.Action == moss.ClientAttachSession && m.SessionID == s.id:
		reply = `{"action":"session_attached","data":{"session_id":"` + s.id + `"}}`
	case m.Action == moss.ClientSessionUpdate:
		reply = `{"action":"session.updated","data":{"error":""}}`
	}
	if reply != "" {
		if err := dc.SendText(reply); err != nil {
			s.log.Warn("mosslivetest: send", "err", err)
		}
	}
	if m.Action == moss.ClientAttachSession {
		return
	}
	select {
	case s.messages[dc.Label()] <- data:
	default:
		s.log.Warn("mosslivetest: client message dropped", "channel", dc.Label())
	}
}

// end reports the usage of the session, then stops it.
func (s *Session) end() {
	s.endOnce.Do(func() {
		close(s.closed)
		if err := s.Send("control", `{"action":"session.closed","data":{"usage":{"audio_duration_ms":1500,"video_duration_ms":0,"web_search_count":0}}}`); err != nil {
			s.log.Warn("mosslivetest: report usage", "err", err)
		}
		s.wg.Go(func() {
			rtctest.Flush(s.dcs["control"])
			_ = s.peer.Close()
		})
	})
}

// stop ends the session's media.
func (s *Session) stop() {
	_ = s.peer.Close()
	s.wg.Wait()
}

func turnCredential(user string) string { return user + "-credential" }

func bearer(r *http.Request) string {
	return strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
}

// turnLoggerFactory forwards Pion TURN warnings and errors to slog until stop.
type turnLoggerFactory struct {
	log *slog.Logger

	mu     sync.Mutex
	closed bool
}

func (f *turnLoggerFactory) NewLogger(scope string) logging.LeveledLogger {
	return &turnLogger{factory: f, scope: scope}
}

func (f *turnLoggerFactory) stop() {
	f.mu.Lock()
	f.closed = true
	f.mu.Unlock()
}

func (f *turnLoggerFactory) emit(level slog.Level, scope, detail string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.closed {
		return
	}
	if level >= slog.LevelError {
		f.log.Error("mosslivetest: turn", "scope", scope, "detail", detail)
		return
	}
	f.log.Warn("mosslivetest: turn", "scope", scope, "detail", detail)
}

type turnLogger struct {
	factory *turnLoggerFactory
	scope   string
}

func (*turnLogger) Trace(string)          {}
func (*turnLogger) Tracef(string, ...any) {}
func (*turnLogger) Debug(string)          {}
func (*turnLogger) Debugf(string, ...any) {}
func (*turnLogger) Info(string)           {}
func (*turnLogger) Infof(string, ...any)  {}
func (l *turnLogger) Warn(msg string)     { l.factory.emit(slog.LevelWarn, l.scope, msg) }
func (l *turnLogger) Warnf(format string, args ...any) {
	l.factory.emit(slog.LevelWarn, l.scope, fmt.Sprintf(format, args...))
}
func (l *turnLogger) Error(msg string) { l.factory.emit(slog.LevelError, l.scope, msg) }
func (l *turnLogger) Errorf(format string, args ...any) {
	l.factory.emit(slog.LevelError, l.scope, fmt.Sprintf(format, args...))
}
