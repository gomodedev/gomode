// Package geminilivetest fakes Gemini Live Interactions' interaction creation and WebRTC signaling with real WebRTC peers, for tests without credentials.
//
// [Server] answers POST /v1beta/interactions with a new [Interaction], and
// each POST /v1beta/interactions/{id}:webrtc with a Pion peer connection, a
// leg, that replaces the interaction's previous one. Each leg receives the
// client's microphone, carries the interaction's Opus audio, silence until
// [Interaction.Speak] plays a tone, and opens its own ordered channel labelled
// events, on which it sends events as binary JSON and first
// interaction.connected. It reads the events the client writes, as text, on
// the client's events channel, and answers interaction.complete with
// interaction.completed before it closes the leg. Tests script the rest
// through [Interaction]. Protocol shapes follow genai's providers/gemini DTOs
// and its docs/WEBRTC.md.
package geminilivetest

import (
	"compress/gzip"
	"context"
	"encoding/json/v2"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gomodedev/gomode/internal/rtctest"
	"github.com/maruel/genai/providers/gemini"
	"github.com/pion/webrtc/v4"
)

// eventsLabel is the label of the Live Interactions event channel.
const eventsLabel = "events"

// Server is a fake Gemini Live Interactions endpoint.
type Server struct {
	// URL is the server's http origin.
	URL string

	log          *slog.Logger
	srv          *httptest.Server
	api          *webrtc.API
	next         atomic.Int64
	interactions chan *Interaction

	mu   sync.Mutex
	byID map[string]*Interaction
}

// New starts a fake Live Interactions endpoint on a loopback port. Its WebRTC
// peers gather IPv4 host candidates on every interface. Close it after use.
func New(log *slog.Logger) (*Server, error) {
	if log == nil {
		return nil, errors.New("geminilivetest: logger is required")
	}
	api, err := rtctest.NewAPI()
	if err != nil {
		return nil, err
	}
	s := &Server{
		log:          log,
		api:          api,
		interactions: make(chan *Interaction, 16),
		byID:         make(map[string]*Interaction),
	}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1beta/interactions", s.create)
	mux.HandleFunc("POST /v1beta/interactions/{call}", s.offer)
	s.srv = httptest.NewServer(mux)
	s.URL = s.srv.URL
	return s, nil
}

// Close stops the server and every interaction's media, and closes
// Interactions.
func (s *Server) Close() {
	// srv.Close waits for handlers, so create sends no interaction after it.
	s.srv.Close()
	close(s.interactions)
	s.mu.Lock()
	all := make([]*Interaction, 0, len(s.byID))
	for _, in := range s.byID {
		all = append(all, in)
	}
	s.mu.Unlock()
	for _, in := range all {
		in.stop()
		in.wg.Wait()
	}
}

// Interactions delivers each interaction the server creates, in order, until
// Close.
func (s *Server) Interactions() <-chan *Interaction {
	return s.interactions
}

// Transport returns a round tripper that sends every request to the server,
// whatever its URL's host.
func (s *Server) Transport() http.RoundTripper {
	t, err := rtctest.Redirect(s.URL)
	if err != nil {
		panic(err)
	}
	return t
}

// create creates an interaction from its configuration.
func (s *Server) create(w http.ResponseWriter, r *http.Request) {
	var cfg gemini.LiveInteractionConfig
	if err := readJSON(r, &cfg); err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	voice, err := rtctest.NewVoice(s.log, "gemini-live")
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	in := &Interaction{
		ID:     "v1_" + strconv.FormatInt(s.next.Add(1), 10),
		Config: cfg,
		log:    s.log,
		voice:  voice,
		legs:   make(chan *Leg, 16),
		events: make(chan []byte, 64),
	}
	s.mu.Lock()
	s.byID[in.ID] = in
	s.mu.Unlock()
	writeJSON(r.Context(), s.log, w, &gemini.LiveInteraction{ID: in.ID, Model: cfg.Model, Object: "interaction", Status: "idle"})
	s.interactions <- in
}

// offer answers {id}:webrtc with a new leg of the interaction.
func (s *Server) offer(w http.ResponseWriter, r *http.Request) {
	id, ok := strings.CutSuffix(r.PathValue("call"), ":webrtc")
	s.mu.Lock()
	in := s.byID[id]
	s.mu.Unlock()
	if !ok || in == nil {
		http.Error(w, "unknown interaction", http.StatusNotFound)
		return
	}
	var req gemini.LiveInteractionWebRTCRequest
	if err := readJSON(r, &req); err != nil || req.OfferSDP == "" {
		http.Error(w, "offer_sdp required", http.StatusBadRequest)
		return
	}
	answer, err := in.attach(s.api, req.OfferSDP)
	if err != nil {
		s.log.WarnContext(r.Context(), "geminilivetest: answer failed", "err", err)
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	writeJSON(r.Context(), s.log, w, &gemini.LiveInteractionWebRTCResponse{AnswerSDP: answer})
}

// Interaction is one fake live interaction.
type Interaction struct {
	// ID is the interaction ID.
	ID string
	// Config is the interaction's creation request.
	Config gemini.LiveInteractionConfig

	log    *slog.Logger
	voice  *rtctest.Voice
	legs   chan *Leg
	events chan []byte
	wg     sync.WaitGroup

	mu      sync.Mutex
	current *Leg
	stopped bool
}

// Legs delivers each leg the interaction answers, in order.
func (in *Interaction) Legs() <-chan *Leg { return in.legs }

// Speak plays the tone for d on the current leg, then silence again.
func (in *Interaction) Speak(d time.Duration) { in.voice.Speak(d) }

// DropClientEvents closes the client's events channel on the current leg,
// leaving the leg's own channel open, and returns once it closed. Gemini
// closes the channels as it moves the media, so the client holds what it
// would write until the next leg.
func (in *Interaction) DropClientEvents(ctx context.Context) error {
	in.mu.Lock()
	leg := in.current
	in.mu.Unlock()
	if leg == nil {
		return errors.New("geminilivetest: no leg")
	}
	leg.mu.Lock()
	d := leg.clientEvents
	leg.mu.Unlock()
	if d == nil {
		return errors.New("geminilivetest: the client opened no events channel")
	}
	closed := make(chan struct{})
	d.OnClose(func() { close(closed) })
	if err := d.Close(); err != nil {
		return err
	}
	select {
	case <-closed:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// Send writes one server event on the current leg's events channel once it
// opens.
func (in *Interaction) Send(ctx context.Context, event string) error {
	in.mu.Lock()
	leg := in.current
	in.mu.Unlock()
	if leg == nil {
		return errors.New("geminilivetest: no leg")
	}
	return leg.send(ctx, []byte(event))
}

// Read returns the next event the client wrote on any leg.
func (in *Interaction) Read(ctx context.Context) ([]byte, error) {
	select {
	case b := <-in.events:
		return b, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

// attach answers offer with a new leg, which replaces the current one: an
// interaction allows one transport at a time.
func (in *Interaction) attach(api *webrtc.API, offer string) (string, error) {
	pc, err := api.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		return "", err
	}
	if _, err := pc.AddTrack(in.voice.Track); err != nil {
		return "", errors.Join(err, pc.Close())
	}
	ordered := true
	dc, err := pc.CreateDataChannel(eventsLabel, &webrtc.DataChannelInit{Ordered: &ordered})
	if err != nil {
		return "", errors.Join(err, pc.Close())
	}
	in.mu.Lock()
	if in.stopped {
		in.mu.Unlock()
		return "", errors.Join(errors.New("interaction completed"), pc.Close())
	}
	leg := &Leg{pc: pc, dc: dc, connected: make(chan struct{}), opened: make(chan struct{})}
	previous := in.current
	in.current = leg
	in.mu.Unlock()
	if previous != nil {
		previous.close()
	}
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateConnected {
			leg.connectOnce.Do(func() { close(leg.connected) })
		}
	})
	pc.OnTrack(func(t *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		in.wg.Go(func() {
			for {
				if _, _, err := t.ReadRTP(); err != nil {
					return
				}
				leg.mic.Add(1)
			}
		})
	})
	pc.OnDataChannel(func(d *webrtc.DataChannel) {
		leg.mu.Lock()
		leg.channels = append(leg.channels, d.Label())
		if d.Label() == eventsLabel {
			leg.clientEvents = d
		}
		leg.mu.Unlock()
		if d.Label() == eventsLabel {
			d.OnMessage(func(m webrtc.DataChannelMessage) { in.receive(leg, m) })
		}
	})
	dc.OnOpen(func() {
		leg.openOnce.Do(func() { close(leg.opened) })
		if err := dc.Send([]byte(`{"event_type":"interaction.connected"}`)); err != nil {
			in.log.Warn("geminilivetest: send", "err", err)
		}
	})
	answer, err := rtctest.Answer(pc, offer)
	if err != nil {
		leg.close()
		return "", err
	}
	in.legs <- leg
	return answer, nil
}

// receive handles one client event: it queues it for Read, and completes the
// interaction on interaction.complete.
func (in *Interaction) receive(leg *Leg, m webrtc.DataChannelMessage) {
	if !m.IsString {
		in.log.Warn("geminilivetest: binary client event")
		return
	}
	var ev struct {
		EventType string `json:"event_type"`
	}
	if err := json.Unmarshal(m.Data, &ev); err != nil {
		in.log.Warn("geminilivetest: invalid client event", "err", err)
		return
	}
	select {
	case in.events <- append([]byte(nil), m.Data...):
	default:
		in.log.Warn("geminilivetest: client event dropped", "type", ev.EventType)
	}
	if ev.EventType == string(gemini.LiveInteractionComplete) {
		if err := leg.dc.Send([]byte(`{"usage":{"total_audio_seconds":1},"event_type":"interaction.completed"}`)); err != nil {
			in.log.Warn("geminilivetest: send", "err", err)
		}
		in.wg.Go(in.stop)
	}
}

// stop ends the interaction's media.
func (in *Interaction) stop() {
	in.mu.Lock()
	leg := in.current
	in.current = nil
	already := in.stopped
	in.stopped = true
	in.mu.Unlock()
	if already {
		return
	}
	if leg != nil {
		leg.close()
	}
	in.voice.Close()
}

// Leg is one client peer connection of an interaction.
type Leg struct {
	pc          *webrtc.PeerConnection
	dc          *webrtc.DataChannel
	connected   chan struct{}
	connectOnce sync.Once
	opened      chan struct{}
	openOnce    sync.Once
	closeOnce   sync.Once
	mic         atomic.Int64

	mu       sync.Mutex
	channels []string
	// clientEvents is the client's events channel.
	clientEvents *webrtc.DataChannel
}

// Connected is closed once the client's peer connection connects.
func (l *Leg) Connected() <-chan struct{} { return l.connected }

// MicrophonePackets counts the RTP packets of the client's microphone.
func (l *Leg) MicrophonePackets() int64 { return l.mic.Load() }

// DataChannels lists the labels of the data channels the client opened.
func (l *Leg) DataChannels() []string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return append([]string(nil), l.channels...)
}

// send writes event as a binary message once the leg's channel opens.
func (l *Leg) send(ctx context.Context, event []byte) error {
	select {
	case <-l.opened:
	case <-ctx.Done():
		return ctx.Err()
	}
	return l.dc.Send(event)
}

// close closes the leg's peer connection.
func (l *Leg) close() {
	l.closeOnce.Do(func() { _ = l.pc.Close() })
}

// readJSON decodes r's body, which genai gzips.
func readJSON(r *http.Request, v any) error {
	var body = io.LimitReader(r.Body, 1<<20)
	if r.Header.Get("Content-Encoding") == "gzip" {
		z, err := gzip.NewReader(body)
		if err != nil {
			return err
		}
		body = io.LimitReader(z, 1<<20)
	}
	return json.UnmarshalRead(body, v)
}

func writeJSON(ctx context.Context, log *slog.Logger, w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	if err := json.MarshalWrite(w, v); err != nil {
		log.WarnContext(ctx, "geminilivetest: write response", "err", err)
	}
}
