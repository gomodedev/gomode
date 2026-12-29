// WebRTC voice session bridge for the voice gateway protocol.

// Package voicertc implements WebRTC voice sessions through the voice gateway protocol.
package voicertc

import (
	"cmp"
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"encoding/json/v2"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"

	"github.com/maruel/genaipy/providers/kittentts"

	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"

	"github.com/coder/websocket"
	"github.com/pion/ice/v4"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"

	"github.com/gomodedev/gomode/voicegateway"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

const (
	// sessionLifetime caps a session at 30 minutes. Activity does not extend it.
	// TODO: Warn the user shortly before the cap, and send an error that names
	// it. The control connection closes with status 1000 alone, which clients
	// show as a normal end.
	sessionLifetime = 30 * time.Minute

	// backendOutputSampleRate is the assistant PCM rate consumed by the RTP encoder.
	backendOutputSampleRate = 24000

	// encoderSampleRate is the Opus encoder input rate. We encode at 48kHz —
	// the native Opus rate that every WebRTC implementation handles.
	encoderSampleRate = 48000

	// frameDuration is the Opus frame duration.
	frameDuration = 20 * time.Millisecond

	// encoderFrameSamples is the number of samples per 20ms frame at the encoder rate.
	encoderFrameSamples = encoderSampleRate * int(frameDuration/time.Millisecond) / 1000 // 960

	// backendOutputFrameBytes is one 20ms frame of backend PCM output.
	backendOutputFrameBytes = backendOutputSampleRate * 2 * int(frameDuration/time.Millisecond) / 1000 // 960 bytes
)

var errSessionLifetime = errors.New("session lifetime reached")

// errGatewayShutdown ends every session when the bridge closes.
var errGatewayShutdown = errors.New("voice gateway shutting down")

// opusReceiveCodec asks the client's encoder for inband FEC and discontinuous
// transmission on the mobile uplink. Both are RFC 7587 fmtp parameters:
// https://datatracker.ietf.org/doc/html/rfc7587#section-7.1
//
// libwebrtc advertises minptime=10 in its own offers, but RFC 7587 defines no
// such parameter, and libwebrtc only reads it to filter Audio Network Adaptor
// frame lengths, a list that starts at 20ms. Packet duration reaches the
// encoder through ptime and defaults to 20ms, which is the frame size the
// microphone clock and the downlink budget assume.
var opusReceiveCodec = webrtc.RTPCodecCapability{
	MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 2,
	SDPFmtpLine: "useinbandfec=1;usedtx=1",
}

// setOpusReceivePreferences makes the next offer or answer request
// opusReceiveCodec. A positive maxPlaybackRate adds RFC 7587 maxplaybackrate:
// libwebrtc then limits its encoder's audio bandwidth and lowers its default
// bitrate from 32 to 20 kbit/s at 16 kHz or below.
func setOpusReceivePreferences(pc *webrtc.PeerConnection, maxPlaybackRate int) error {
	codec := opusReceiveCodec
	if maxPlaybackRate > 0 {
		codec.SDPFmtpLine += ";maxplaybackrate=" + strconv.Itoa(maxPlaybackRate)
	}
	for _, tr := range pc.GetTransceivers() {
		if tr.Kind() == webrtc.RTPCodecTypeAudio {
			if err := tr.SetCodecPreferences([]webrtc.RTPCodecParameters{{RTPCodecCapability: codec}}); err != nil {
				return fmt.Errorf("set Opus receive preferences: %w", err)
			}
		}
	}
	return nil
}

// answerPeerOffer answers the remote offer of pc after ICE gathering completes,
// with opusReceiveCodec and, when maxPlaybackRate is positive, its RFC 7587
// maxplaybackrate.
func answerPeerOffer(ctx context.Context, pc *webrtc.PeerConnection, maxPlaybackRate int) (string, error) {
	// Pion copies the offer's fmtp into transceiver preferences during
	// SetRemoteDescription. Restore our receive preferences before answering;
	// registering them in the MediaEngine alone does not request uplink DTX.
	if err := setOpusReceivePreferences(pc, maxPlaybackRate); err != nil {
		return "", err
	}
	answer, err := pc.CreateAnswer(nil)
	if err != nil {
		return "", fmt.Errorf("create answer: %w", err)
	}
	gatherDone := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(answer); err != nil {
		return "", fmt.Errorf("set local description: %w", err)
	}
	select {
	case <-gatherDone:
	case <-ctx.Done():
		return "", ctx.Err()
	}
	desc := pc.LocalDescription()
	if desc == nil {
		return "", errors.New("no local description after ICE gathering")
	}
	return desc.SDP, nil
}

// Bridge manages voice choices and sessions on one shared WebRTC transport.
type Bridge struct {
	log      *slog.Logger
	backends map[string]backendConnector
	choices  voicev3.VoiceChoicesResp
	// stunServers are the ICE servers each peer.plan offers WebRTC clients.
	stunServers    []string
	activityLogDir string
	udpMux         ice.UDPMux
	voiceNet       *ipv4Net
	hostIP         net.IP
	udpPort        int // UDP port of the listener on hostIP.
	disableUPnP    bool

	setupMu             sync.Mutex
	api                 *webrtc.API
	upnpMapping         *upnpMapping
	advertisedEndpoints []udpCandidate
	udpMappingError     string

	sessionsMu sync.Mutex
	sessions   map[string]*session
	closing    bool

	auditMaintenance sync.WaitGroup

	// The shutdown context owns text sessions and the audit maintenance worker.
	textCtx    context.Context
	textCancel context.CancelFunc
	textMu     sync.Mutex
	textActive int
	textDone   chan struct{}
}

// NewBridge creates a Bridge that multiplexes WebRTC traffic through the UDP
// port of rtc on each IPv4 address that it advertises. It fails if it cannot
// listen on one of them. Port 0 selects an ephemeral port for each address.
// Unless rtc disables UPnP, it eagerly verifies its UPnP publication.
//
// Credentials use each provider's native environment variables or, for OpenAI
// Codex authentication, the file-backed Codex login. Configured choices share
// the UDP listeners and advertise the STUN servers of rtc to clients; the
// caller validates rtc with its configuration.
//
// Choice discovery and transport setup happen during construction. Managed local
// model runtimes load on first use through the shared capacity and idle-eviction
// pool. A construction failure closes all backends already initialized.
//
// log receives the diagnostics of the bridge, its sessions and its backends.
// activityLogDir holds session audit logs. Closing a session archives its log
// as Zstandard-compressed JSON Lines. The bridge prunes logs older than 90 days
// at startup and daily.
func NewBridge(ctx context.Context, log *slog.Logger, cfg *voicegateway.ResolvedConfig, rtc configdata.WebRTC, activityLogDir string) (*Bridge, error) {
	if activityLogDir == "" {
		return nil, errors.New("voice activity log directory is required")
	}
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	count := len(cfg.Realtime) + len(cfg.LLM) + len(cfg.Pipelines)
	pool := newLocalStackPool(log, cfg.Runtime)
	pool.recognition, pool.synthesis = slices.Clone(cfg.Recognition), slices.Clone(cfg.Synthesis)
	backends := make(map[string]backendConnector, count)
	advertised := voicev3.VoiceChoicesResp{Choices: make([]voicev3.VoiceChoice, 0, count)}
	for _, a := range cfg.Recognition {
		advertised.RecognitionModels = append(advertised.RecognitionModels, voicev3.RecognitionModel{ID: a.ID, Label: cmp.Or(a.Label, a.Model, string(a.Engine))})
	}
	for i := range cfg.Synthesis {
		t := &cfg.Synthesis[i]
		model := voicev3.SynthesisModel{ID: t.ID, Label: cmp.Or(t.Label, t.Model, string(t.Engine))}
		// KittenTTS voices each speak one language; the other engines' voices
		// are not advertised.
		if t.Engine == voicegateway.TTSEngineKittenTTS {
			voices, err := kittentts.Voices(t.Model)
			if err != nil {
				return nil, err
			}
			for _, v := range voices {
				model.Voices = append(model.Voices, voicev3.Voice{Name: v.Name, Language: v.Language, Default: kittenDefaultVoice(voices, t.Voice, v.Language) == v.Name})
			}
		}
		advertised.SynthesisModels = append(advertised.SynthesisModels, model)
	}
	var defaultID string
	cleanup := func() error {
		errs := make([]error, 0, len(backends))
		for _, backend := range backends {
			errs = append(errs, backend.Close())
		}
		return errors.Join(errs...)
	}
	for name, ch := range cfg.Choices() {
		id := name.ID
		backend, err := backendForConfig(log, ch, pool)
		if err != nil {
			return nil, errors.Join(fmt.Errorf("initialize choice %q: %w", id, err), cleanup())
		}
		backends[id] = backend
		choice, err := backendChoice(ctx, backend, id, name.Label)
		if err != nil {
			return nil, errors.Join(fmt.Errorf("discover choice %q: %w", id, err), cleanup())
		}
		advertised.Choices = append(advertised.Choices, choice)
		if defaultID == "" {
			defaultID = id
		}
	}
	// Existing audio choices keep their transport default when independently
	// composable LLMs add WebRTC support. A composed LLM is the fallback when
	// there is no eligible native model or fixed preset.
	var preferred []voicev3.VoiceChoiceDefault
	for i := range advertised.Choices {
		if ch := &advertised.Choices[i]; !ch.Composable && slices.Contains(ch.Transports, voicev3.VoiceTransportWebRTC) {
			preferred = []voicev3.VoiceChoiceDefault{{Transport: voicev3.VoiceTransportWebRTC, ID: ch.ID}}
			break
		}
	}
	advertised.Defaults = voicev3.DefaultChoices(advertised.Choices, preferred)
	b, err := newBridgeWithBackend(ctx, log, backends[defaultID], rtc, activityLogDir)
	if err != nil {
		return nil, errors.Join(err, cleanup())
	}
	b.backends = backends
	b.choices = advertised
	if _, err := b.ensureWebRTCAPI(ctx); err != nil {
		b.CloseAll(ctx)
		return nil, fmt.Errorf("initialize WebRTC API: %w", err)
	}
	b.pruneActivityLogs(ctx)
	b.auditMaintenance.Go(b.maintainActivityLogs)
	return b, nil
}

func newBridgeWithBackend(ctx context.Context, log *slog.Logger, backend backendConnector, rtc configdata.WebRTC, activityLogDir string) (*Bridge, error) {
	if backend == nil {
		return nil, errors.New("voice backend is required")
	}
	choices, err := defaultBackendChoices(ctx, backend)
	if err != nil {
		return nil, fmt.Errorf("discover default voice choice: %w", err)
	}
	// Discover the host's default IPv4 address without netlink (which fails
	// on hosts without IPv6 due to pion/anet's netlinkrib call).
	hostIP, err := defaultIPv4(ctx)
	if err != nil {
		return nil, fmt.Errorf("detect host IP: %w", err)
	}
	candidateIPs := iceCandidateIPv4s(hostIP)
	voiceNet := newIPv4Net(ctx, candidateIPs)
	// Each address needs its own socket. On a socket bound to 0.0.0.0, pion/ice v4 gives every address a candidate
	// that reads from the same connection, and whichever reads a packet first handles it as its own. The client's
	// nomination can then reach one candidate while the responses to that candidate's checks keep reaching another,
	// and the session never leaves the ICE state "checking".
	mux, err := ice.NewMultiUDPMuxFromPort(rtc.UDPPort,
		ice.UDPMuxFromPortWithNet(voiceNet),
		ice.UDPMuxFromPortWithNetworks(ice.NetworkTypeUDP4),
		// An offline host has only its loopback address.
		ice.UDPMuxFromPortWithLoopback())
	if err != nil {
		return nil, fmt.Errorf("listen UDP4 port %d on %v: %w", rtc.UDPPort, candidateIPs, err)
	}
	endpoints := udpCandidates(mux.GetListenAddresses())
	log.InfoContext(ctx, "voicertc: listening", "endpoints", udpEndpointStrings(endpoints), "hostIP", hostIP)
	textCtx, textCancel := context.WithCancel(context.WithoutCancel(ctx))
	return &Bridge{
		log:                 log,
		backends:            map[string]backendConnector{"default": backend},
		choices:             choices,
		stunServers:         slices.Clone(rtc.STUNServers),
		activityLogDir:      activityLogDir,
		udpMux:              mux,
		voiceNet:            voiceNet,
		hostIP:              append(net.IP(nil), hostIP...),
		advertisedEndpoints: endpoints,
		udpPort:             endpoints[0].port,
		disableUPnP:         rtc.DisableUPnP,
		sessions:            make(map[string]*session),
		textCtx:             textCtx,
		textCancel:          textCancel,
	}, nil
}

// VoiceChoices returns the choices available on this bridge.
func (b *Bridge) VoiceChoices() voicev3.VoiceChoicesResp {
	out := b.choices
	out.Choices = make([]voicev3.VoiceChoice, len(b.choices.Choices))
	for i := range b.choices.Choices {
		ch := b.choices.Choices[i]
		ch.Transports = append([]voicev3.VoiceTransport(nil), ch.Transports...)
		ch.Voices = slices.Clone(ch.Voices)
		ch.SpeechModes = slices.Clone(ch.SpeechModes)
		out.Choices[i] = ch
	}
	out.RecognitionModels = slices.Clone(b.choices.RecognitionModels)
	out.SynthesisModels = slices.Clone(b.choices.SynthesisModels)
	for i := range out.SynthesisModels {
		out.SynthesisModels[i].Voices = slices.Clone(out.SynthesisModels[i].Voices)
	}
	out.Defaults = slices.Clone(b.choices.Defaults)
	return out
}

// STUNServers returns the STUN URLs that v2 choices advertise; see
// [voicegateway.STUNServerProvider].
func (b *Bridge) STUNServers() []string {
	return slices.Clone(b.stunServers)
}

// ServeSession serves a control WebSocket; see [voicegateway.Server].
// Its first message, session.setup or session.resume, decides whether it
// starts a session or resumes one. It returns once the WebSocket closes or
// another one resumes the session.
func (b *Bridge) ServeSession(ctx context.Context, w http.ResponseWriter, r *http.Request, start voicegateway.SessionStart) error {
	connector, err := b.choiceBackend(start.ChoiceID, start.Transport)
	if err == nil && !slices.Contains(backendTransports(connector), start.Transport) {
		err = fmt.Errorf("voice choice does not offer the %s transport", start.Transport)
	}
	if err != nil {
		voiceapi.WriteError(b.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: err.Error()})
		return err
	}
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{Subprotocols: []string{voiceapi.ProtocolVersionFromContext(ctx).SessionSubprotocol()}})
	if err != nil {
		return fmt.Errorf("accept control WebSocket: %w", err)
	}
	conn.SetReadLimit(textReadLimit)
	readCtx, cancel := context.WithTimeout(ctx, controlFirstMessageTimeout)
	kind, data, err := conn.Read(readCtx)
	cancel()
	if err != nil {
		_ = conn.CloseNow()
		return nil //nolint:nilerr // A client that leaves before its first message started no session.
	}
	var env voicev3.MessageEnvelope
	if kind == websocket.MessageText && json.Unmarshal(data, &env) == nil && env.Kind == voicev3.MessageKindSessionResume {
		b.resumeSession(ctx, conn, data, start.Owner)
		return nil
	}
	connect := connector.connect
	// backendTransports offers text only for a local stack.
	if local, ok := connector.(*localStackBackend); ok && start.Transport == voicev3.VoiceTransportText {
		connect = func(ctx context.Context, sessionID string, sink backendSink) (backendSession, error) {
			return local.newTextSession(ctx, sessionID, sink), nil
		}
	}
	return b.startSession(ctx, conn, data, start, mediaRemote(connector), connect)
}

// CloseAll tears down all sessions and the UDP mux. Called on server shutdown.
func (b *Bridge) CloseAll(ctx context.Context) {
	b.sessionsMu.Lock()
	b.closing = true
	sessions := make([]*session, 0, len(b.sessions))
	for _, s := range b.sessions {
		sessions = append(sessions, s)
		s.stopping = true
		s.cancel(errGatewayShutdown)
	}
	b.sessionsMu.Unlock()
	waitCtx, waitCancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	for _, s := range sessions {
		if !s.waitCleanup(waitCtx) {
			b.log.WarnContext(ctx, "voicertc: session cleanup did not stop before shutdown")
			break
		}
	}
	waitCancel()

	// Stop audit maintenance and cancel text sessions before closing their backend. Holding textMu
	// prevents a new session from registering after cancellation.
	b.textMu.Lock()
	b.textCancel()
	waited := b.textDone
	b.textMu.Unlock()
	b.auditMaintenance.Wait()
	waitCtx, waitCancel = context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	if waited != nil {
		select {
		case <-waited:
		case <-waitCtx.Done():
			b.log.WarnContext(ctx, "voicertc: text sessions did not stop before shutdown")
		}
	}
	waitCancel()

	b.setupMu.Lock()
	upnpMapping := b.upnpMapping
	b.upnpMapping = nil
	b.api = nil
	b.advertisedEndpoints = nil
	b.udpMappingError = ""
	b.setupMu.Unlock()
	if b.udpMux != nil {
		_ = b.udpMux.Close()
	}
	if upnpMapping != nil {
		if err := upnpMapping.close(ctx); err != nil {
			b.log.WarnContext(ctx, "voicertc: delete UPnP mapping", "err", err)
		}
	}
	for _, backend := range b.backends {
		if err := backend.Close(); err != nil {
			b.log.Warn("voicertc: close backend", "err", err)
		}
	}
}

// TODO(2026-12-22): delete the v2 Bridge methods from HandleChoiceOffer through
// udpDiagnostics with voiceapi.ProtocolV2; see its removal condition.

// HandleChoiceOffer opens a v2 data channel session bound to the selected
// backend. The client's "voice-gateway" data channel carries the v2 session
// protocol; the session ends when it closes or ICE disconnects.
func (b *Bridge) HandleChoiceOffer(ctx context.Context, sdpOffer, choiceID string) (sdpAnswer, sessionID string, err error) {
	ctx = voiceapi.WithProtocolVersion(ctx, voiceapi.ProtocolV2)
	connector, err := b.choiceBackend(choiceID, voicev3.VoiceTransportWebRTC)
	if err != nil {
		return "", "", err
	}
	if !slices.Contains(backendTransports(connector), voicev3.VoiceTransportWebRTC) {
		return "", "", errors.New("text-only choice does not support WebRTC audio")
	}
	if mediaRemote(connector) != voicev3.PeerRemoteGateway {
		return "", "", errors.New("v2 does not support provider media")
	}

	if !strings.Contains(sdpOffer, "m=audio ") {
		return "", "", errors.New("SDP offer must include an audio track")
	}
	api, err := b.ensureWebRTCAPI(ctx)
	if err != nil {
		return "", "", err
	}

	// Create PeerConnection using the shared UDP mux. The gateway publishes a
	// host candidate rewritten to the UPnP external address when available;
	// clients use the STUN servers VoiceChoices advertises for their side.
	// Server-side STUN would re-enter Pion's default interface discovery and
	// fail on hosts without IPv6 netlink support.
	pc, err := api.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		return "", "", fmt.Errorf("create peer connection: %w", err)
	}
	sess, sessionCtx, err := b.newSession(ctx)
	if err != nil {
		_ = pc.Close()
		return "", "", err
	}
	cancel := sess.cancel
	sess.pc = pc
	sess.dataChannelState = voicev2.VoiceRTCDataChannelStateNew
	sess.iceConnectionState = voicev2.VoiceRTCICEConnectionState(pc.ICEConnectionState().String())
	sess.iceGatheringState = voicev2.VoiceRTCICEGatheringState(pc.ICEGatheringState().String())
	sess.signalingState = voicev2.VoiceRTCSignalingState(pc.SignalingState().String())
	sess.peerConnectionState = voicev2.VoiceRTCConnectionState(pc.ConnectionState().String())
	registered := false
	defer func() {
		if !registered {
			sess.cancel(errors.New("session setup failed"))
			sess.close()
		}
	}()

	// Set up RTP audio track (server → client).
	audioTrack, trackErr := webrtc.NewTrackLocalStaticSample(
		webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus},
		"audio", "assistant-voice",
	)
	if trackErr != nil {
		return "", "", fmt.Errorf("create audio track: %w", trackErr)
	}
	if _, trackErr = pc.AddTrack(audioTrack); trackErr != nil {
		return "", "", fmt.Errorf("add audio track: %w", trackErr)
	}
	sess.audioTrack = audioTrack

	// Handle incoming audio track (client → server).
	pc.OnTrack(func(track *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		if track.Kind() != webrtc.RTPCodecTypeAudio {
			return
		}
		b.log.InfoContext(sessionCtx, "voicertc: audio track received", "session", sess.id, "codec", track.Codec().MimeType)
		sess.markAudioTrackReceived()
		sess.mu.Lock()
		if sess.backendSetupComplete {
			sess.mu.Unlock()
			sess.startWorker(func() { sess.audioRxLoop(sessionCtx, track, pc) })
		} else {
			// Store the track until the backend accepts setup. Sending realtime
			// audio before setupComplete can make realtime backends reject the session.
			sess.pendingTrack = track
			sess.pendingTrackPeer = pc
			sess.mu.Unlock()
		}
	})

	// Set up data channel handler. The client creates the "voice-gateway" data channel.
	// backendConnected is closed once the backend session is connected, unblocking
	// any client messages that arrived before the dial completed.
	backendConnected := make(chan struct{})
	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		b.log.InfoContext(sessionCtx, "voicertc: data channel opened", "label", dc.Label(), "session", sess.id)
		sess.mu.Lock()
		sess.dc = dc
		sess.dataChannelState = voicev2.VoiceRTCDataChannelState(dc.ReadyState().String())
		sess.mu.Unlock()

		dc.OnOpen(func() {
			sess.setDataChannelState(dc.ReadyState().String())
			if err := sess.startAudioOutput(sessionCtx); err != nil {
				b.log.WarnContext(sessionCtx, "voicertc: encoder init failed", "session", sess.id, "err", err)
				sess.sendGatewayError(sessionCtx, "audio: codec failed to initialise")
			}
			backendSession, err := connector.connect(sessionCtx, sess.id, sess)
			if err != nil {
				b.log.ErrorContext(sessionCtx, "voicertc: backend connect failed", "session", sess.id, "err", err)
				sess.sendGatewayError(sessionCtx, "backend: "+err.Error())
				cancel(fmt.Errorf("backend connect: %w", err))
				return
			}
			sess.mu.Lock()
			if sess.closing {
				sess.mu.Unlock()
				if err := backendSession.close(); err != nil {
					b.log.WarnContext(sessionCtx, "voicertc: close late backend session", "session", sess.id, "err", err)
				}
				return
			}
			sess.backend = backendSession
			sess.backendConnected = true
			sess.mu.Unlock()
			close(backendConnected)
			b.log.InfoContext(sessionCtx, "voicertc: backend connected", "session", sess.id)
		})

		// Data channel → backend adapter. Blocks until the backend is connected
		// so the client's session.setup message is never dropped.
		dc.OnMessage(func(msg webrtc.DataChannelMessage) {
			select {
			case <-backendConnected:
			case <-sessionCtx.Done():
				return
			}
			sess.mu.Lock()
			backendSession := sess.backend
			sess.mu.Unlock()
			if backendSession == nil {
				return
			}
			err := checkClientMessage(msg.Data)
			if err == nil {
				if logErr := sess.activityLog.record(activitydata.SourceClient, msg.Data); logErr != nil {
					b.log.ErrorContext(sessionCtx, "voicertc: activity log write failed", "session", sess.id, "err", logErr)
					sess.sendGatewayError(sessionCtx, "activity log: "+logErr.Error())
					return
				}
				err = sess.acceptDataChannelMessage(sessionCtx, backendSession, msg.Data)
			}
			if err != nil {
				if errors.Is(err, errClientEnded) || errors.Is(err, errSessionClosed) {
					cancel(err)
					return
				}
				if sessionCtx.Err() != nil {
					// The client is gone; cleanup logs the cause.
					b.log.DebugContext(sessionCtx, "voicertc: gateway client message ended with session", "session", sess.id, "err", err)
					return
				}
				b.log.WarnContext(sessionCtx, "voicertc: gateway client message failed", "session", sess.id, "err", err)
				sess.sendGatewayError(sessionCtx, "session: "+err.Error())
				return
			}
		})

		dc.OnClose(func() {
			b.log.InfoContext(sessionCtx, "voicertc: data channel closed", "session", sess.id)
			sess.setDataChannelState(dc.ReadyState().String())
			cancel(errClientClosed)
		})
	})

	// Monitor ICE connection state.
	pc.OnICEConnectionStateChange(func(state webrtc.ICEConnectionState) {
		b.log.DebugContext(sessionCtx, "voicertc: ICE state", "session", sess.id, "state", state.String())
		sess.setICEConnectionState(state.String())
		//exhaustive:ignore
		switch state {
		case webrtc.ICEConnectionStateClosed:
			// Pion closes the PeerConnection when the peer sends DTLS CloseNotify.
			cancel(errClientClosed)
		case webrtc.ICEConnectionStateFailed, webrtc.ICEConnectionStateDisconnected:
			cancel(fmt.Errorf("ICE connection %s", state))
		default:
		}
	})
	pc.OnICEGatheringStateChange(func(state webrtc.ICEGatheringState) {
		sess.setICEGatheringState(state.String())
	})
	pc.OnSignalingStateChange(func(state webrtc.SignalingState) {
		sess.setSignalingState(state.String())
	})
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		sess.setPeerConnectionState(state.String())
	})

	// Set remote description (the offer).
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{
		Type: webrtc.SDPTypeOffer,
		SDP:  sdpOffer,
	}); err != nil {
		return "", "", fmt.Errorf("set remote description: %w", err)
	}
	sdp, err := answerPeerOffer(ctx, pc, 0)
	if err != nil {
		return "", "", err
	}
	if !b.registerSession(sessionCtx, sess) {
		return "", "", errors.New("voice gateway is shutting down")
	}

	registered = true
	return b.rewriteMappedCandidatePort(sdp), sess.id, nil
}

// DiagnoseVoiceRTC returns structured connectivity diagnostics for a session.
func (b *Bridge) DiagnoseVoiceRTC(_ context.Context, sessionID string, client *voicev2.VoiceRTCClientDiagnostics) voicev2.VoiceRTCDiagnosticsResp {
	udpEndpoints, udpMappingError := b.udpDiagnostics()
	b.sessionsMu.Lock()
	sess := b.sessions[sessionID]
	if sess != nil && sess.stopping {
		sess = nil
	}
	b.sessionsMu.Unlock()
	if sess == nil {
		server := voicev2.VoiceRTCServerDiagnostics{
			SessionFound:    false,
			UDPEndpoints:    udpEndpoints,
			UDPMappingError: udpMappingError,
		}
		return buildVoiceRTCDiagnostics(sessionID, &server, client)
	}
	server := sess.diagnostics(udpEndpoints, udpMappingError)
	return buildVoiceRTCDiagnostics(sessionID, &server, client)
}

// Close tears down a session by ID. No-op if not found.
// It waits at most five seconds; cleanup may continue after it returns.
func (b *Bridge) Close(sessionID string) {
	b.sessionsMu.Lock()
	sess := b.sessions[sessionID]
	if sess != nil && !sess.stopping {
		sess.stopping = true
		sess.cancel(errors.New("closed by API request"))
	} else {
		sess = nil
	}
	b.sessionsMu.Unlock()
	if sess != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if !sess.waitCleanup(ctx) {
			b.log.Warn("voicertc: session cleanup did not stop before close", "session", sessionID)
		}
	}
}

// ServeTextChoice runs a v2 text session bound to the selected backend. Serve it
// through the voice gateway handler, which matches the text subprotocol to the
// route version before it calls this method.
func (b *Bridge) ServeTextChoice(ctx context.Context, w http.ResponseWriter, r *http.Request, choiceID string) error {
	connector, err := b.choiceBackend(choiceID, voicev3.VoiceTransportText)
	if err != nil {
		voiceapi.WriteError(b.log, w, r, &voiceapi.Error{Status: http.StatusBadRequest, Code: voiceapi.CodeBadRequest, Message: err.Error()})
		return err
	}
	backend, ok := connector.(*localStackBackend)
	if !ok {
		e := &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "configured voice backend does not serve text sessions"}
		voiceapi.WriteError(b.log, w, r, e)
		return e
	}
	sessionCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := context.AfterFunc(b.textCtx, cancel) //nolint:contextcheck // the bridge shutdown context cancels every text session
	defer stop()
	// Hold textMu so CloseAll cannot cancel between the check and registration.
	b.textMu.Lock()
	if b.textCtx.Err() != nil {
		b.textMu.Unlock()
		e := &voiceapi.Error{Status: http.StatusServiceUnavailable, Code: voiceapi.CodeVoiceBridgeUnavailable, Message: "voice gateway is shutting down"}
		voiceapi.WriteError(b.log, w, r, e)
		return e
	}
	if b.textActive == 0 {
		b.textDone = make(chan struct{})
	}
	b.textActive++
	b.textMu.Unlock()
	defer func() {
		b.textMu.Lock()
		b.textActive--
		if b.textActive == 0 {
			close(b.textDone)
			b.textDone = nil
		}
		b.textMu.Unlock()
	}()
	return serveTextSession(sessionCtx, b.log, w, r, generateSessionID(), b.activityLogDir, backend)
}

func (b *Bridge) udpDiagnostics() (endpoints []voicev2.VoiceRTCUDPEndpoint, mappingError string) {
	b.setupMu.Lock()
	mapping := b.upnpMapping
	endpoints = voiceRTCUDPEndpoints(b.advertisedEndpoints)
	mappingError = b.udpMappingError
	b.setupMu.Unlock()
	if mappingError != "" {
		return endpoints, mappingError
	}
	if mapping == nil {
		return endpoints, ""
	}
	return endpoints, mapping.refreshError()
}

// newSession creates a session and its activity log in the wire version of
// ctx. The session context, which the session's cancel ends, outlives ctx.
func (b *Bridge) newSession(ctx context.Context) (*session, context.Context, error) {
	// Every cancellation names its cause; cleanup logs it so a session's end is
	// attributable without debug logging.
	lifetimeCtx, stopLifetime := context.WithTimeoutCause(context.WithoutCancel(ctx), sessionLifetime, errSessionLifetime)
	sessionCtx, cancel := context.WithCancelCause(lifetimeCtx)
	context.AfterFunc(sessionCtx, stopLifetime)
	sess := &session{
		log:    b.log,
		id:     generateSessionID(),
		bridge: b,
		cancel: cancel,
	}
	activityLog, err := openActivityLog(b.activityLogDir, sess.id, voiceapi.ProtocolVersionFromContext(ctx))
	if err != nil {
		cancel(err)
		return nil, nil, err
	}
	sess.activityLog = activityLog
	return sess, sessionCtx, nil
}

// startSession runs a new control WebSocket session whose first message is
// first, and connect opens its backend; remote is the remote end of a WebRTC
// session's media peer. It returns once conn detaches; the session may wait
// for resume.
func (b *Bridge) startSession(ctx context.Context, conn *websocket.Conn, first []byte, start voicegateway.SessionStart, remote voicev3.PeerRemote, connect func(context.Context, string, backendSink) (backendSession, error)) error {
	sess, sessionCtx, err := b.newSession(ctx)
	if err != nil {
		_ = conn.Close(websocket.StatusInternalError, "open voice activity log")
		return err
	}
	sess.ctx = sessionCtx
	sess.owner = start.Owner
	sess.incoming = make(chan []byte, 1)
	sess.link = newControlLink(b.log, sess.id, conn, sess.cancel)
	if start.Transport == voicev3.VoiceTransportWebRTC {
		for _, u := range b.stunServers {
			sess.iceServers = append(sess.iceServers, voicev3.ICEServer{URLs: []string{u}})
		}
		if remote == voicev3.PeerRemoteProvider {
			sess.providerMedia = true
		} else {
			sess.audioTrack, err = webrtc.NewTrackLocalStaticSample(webrtc.RTPCodecCapability{MimeType: webrtc.MimeTypeOpus}, "audio", "assistant-voice")
		}
	}
	var backend backendSession
	if err == nil {
		backend, err = connect(sessionCtx, sess.id, sess)
	}
	if err == nil && !b.registerSession(sessionCtx, sess) {
		err = errors.New("voice gateway is shutting down")
	}
	if err != nil {
		b.log.ErrorContext(ctx, "voicertc: control session start failed", "session", sess.id, "err", err)
		sess.sendGatewayError(sessionCtx, "backend: "+err.Error())
		if backend != nil {
			_ = backend.close()
		}
		sess.cancel(err)
		sess.close()
		return nil
	}
	sess.mu.Lock()
	sess.backend = backend
	sess.backendConnected = true
	sess.mu.Unlock()
	if sess.link.admit(conn) {
		sess.incoming <- first
	}
	sess.startWorker(func() { sess.serveControl(sessionCtx) })
	sess.readControl(sessionCtx, conn)
	return nil
}

// resumeSession attaches conn to the session that the session.resume in data
// names and owner owns, and reads it until it detaches. A session that cannot
// resume gets a fatal error, and conn closes.
func (b *Bridge) resumeSession(ctx context.Context, conn *websocket.Conn, data []byte, owner string) {
	var msg voicev3.SessionResume
	err := decodeGatewayMessage(data, voicev3.MessageKindSessionResume, &msg)
	var sess *session
	if err == nil {
		b.sessionsMu.Lock()
		for _, s := range b.sessions {
			if s.link != nil && !s.stopping && s.owner == owner && s.link.matches(msg.ResumeToken) {
				sess = s
				break
			}
		}
		b.sessionsMu.Unlock()
		err = errCannotResume
	}
	if sess != nil {
		err = sess.link.resume(ctx, conn, msg.Received)
	}
	if err != nil {
		b.log.InfoContext(ctx, "voicertc: control WebSocket resume rejected", "err", err)
		writeCtx, cancel := context.WithTimeout(ctx, textWriteTimeout)
		_ = conn.Write(writeCtx, websocket.MessageText, mustGatewayServerMessage(&voicev3.Error{Kind: voicev3.MessageKindError, Message: err.Error()}))
		cancel()
		_ = conn.Close(websocket.StatusNormalClosure, "")
		return
	}
	sess.readControl(sess.ctx, conn) //nolint:contextcheck // The session context outlives the connection that resumes it.
}

// newControlPeer creates the media peer connection of a control WebSocket
// session for its current plan. Its callbacks act only while it is the
// session's current peer.
func (b *Bridge) newControlPeer(ctx context.Context, sess *session) (*webrtc.PeerConnection, error) {
	api, err := b.ensureWebRTCAPI(ctx)
	if err != nil {
		return nil, err
	}
	// Create PeerConnection using the shared UDP mux. The gateway publishes a
	// host candidate rewritten to the UPnP external address when available;
	// clients use the ICE servers of peer.plan for their side. Server-side STUN
	// would re-enter Pion's default interface discovery and fail on hosts
	// without IPv6 netlink support.
	pc, err := api.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		return nil, fmt.Errorf("create peer connection: %w", err)
	}
	if _, err := pc.AddTrack(sess.audioTrack); err != nil {
		_ = pc.Close()
		return nil, fmt.Errorf("add audio track: %w", err)
	}
	pc.OnTrack(func(track *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		if track.Kind() != webrtc.RTPCodecTypeAudio {
			return
		}
		b.log.InfoContext(ctx, "voicertc: audio track received", "session", sess.id, "codec", track.Codec().MimeType)
		sess.mu.Lock()
		switch {
		case sess.pc != pc:
			sess.mu.Unlock()
		case sess.backendSetupComplete:
			sess.mu.Unlock()
			sess.startWorker(func() { sess.audioRxLoop(ctx, track, pc) })
		default:
			sess.pendingTrack = track
			sess.pendingTrackPeer = pc
			sess.mu.Unlock()
		}
	})
	pc.OnICEConnectionStateChange(func(state webrtc.ICEConnectionState) {
		b.log.DebugContext(ctx, "voicertc: ICE state", "session", sess.id, "state", state.String())
		if state == webrtc.ICEConnectionStateFailed && sess.isCurrentPeer(pc) {
			sess.startWorker(func() { sess.replacePeer(ctx, pc) })
		}
	})
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateConnected && sess.isCurrentPeer(pc) {
			sess.startWorker(func() { sess.peerConnected(ctx, pc) })
		}
	})
	return pc, nil
}

func (b *Bridge) maintainActivityLogs() {
	ticker := time.NewTicker(24 * time.Hour)
	defer ticker.Stop()
	for {
		select {
		case <-b.textCtx.Done():
			return
		case <-ticker.C:
			b.pruneActivityLogs(b.textCtx)
		}
	}
}

func (b *Bridge) pruneActivityLogs(ctx context.Context) {
	if err := pruneActivityLogs(b.activityLogDir); err != nil {
		b.log.WarnContext(ctx, "voicertc: prune activity logs", "err", err)
	}
}

func (b *Bridge) choiceBackend(id string, transport voicev3.VoiceTransport) (backendConnector, error) {
	if id == "" {
		id = b.choices.DefaultChoiceID(transport)
		if id == "" && len(b.choices.Choices) != 0 {
			// No choice serves this transport. Resolve the first one so the caller
			// rejects the session with its transport-specific reason.
			id = b.choices.Choices[0].ID
		}
	}
	backend, ok := b.backends[id]
	if !ok {
		return nil, fmt.Errorf("unknown voice choice %q", id)
	}
	return backend, nil
}

func (b *Bridge) registerSession(ctx context.Context, sess *session) bool {
	b.sessionsMu.Lock()
	defer b.sessionsMu.Unlock()
	if b.closing {
		return false
	}
	sess.cleanupDone = make(chan struct{})
	b.sessions[sess.id] = sess
	sess.cleanup.Go(func() {
		<-ctx.Done()
		b.sessionsMu.Lock()
		sess.stopping = true
		b.sessionsMu.Unlock()
		sess.close()
		b.log.InfoContext(ctx, "voicertc: session cleaned up", "session", sess.id, "cause", context.Cause(ctx))
		b.sessionsMu.Lock()
		delete(b.sessions, sess.id)
		close(sess.cleanupDone)
		b.sessionsMu.Unlock()
	})
	return true
}

func (b *Bridge) ensureWebRTCAPI(ctx context.Context) (*webrtc.API, error) {
	b.setupMu.Lock()
	defer b.setupMu.Unlock()
	if b.api != nil {
		return b.api, nil
	}
	advertisedEndpoints := append([]udpCandidate(nil), b.advertisedEndpoints...)
	var mapping *upnpMapping
	if !b.disableUPnP {
		var err error
		if mapping, err = mapUPnPUDP(ctx, b.log, b.hostIP, b.udpPort); err != nil {
			b.udpMappingError = fmt.Sprintf("UPnP UDP mapping failed: %v", err)
			b.log.ErrorContext(ctx, "voicertc: UPnP UDP mapping failed; falling back to local ICE address", "udpPort", b.udpPort, "err", err)
		}
	}
	if mapping != nil {
		b.udpMappingError = ""
		updated := appendUniqueUDPCandidate(nil, udpCandidate{host: mapping.ip, port: int(mapping.externalPort)})
		for _, c := range advertisedEndpoints {
			updated = appendUniqueUDPCandidate(updated, c)
		}
		advertisedEndpoints = updated
	}
	se := webrtc.SettingEngine{}
	se.SetICEUDPMux(b.udpMux)
	se.SetNet(b.voiceNet)
	se.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	se.SetICEMulticastDNSMode(ice.MulticastDNSModeDisabled)
	// A control WebSocket session replaces a failed peer connection with a new
	// plan, so it fails 5 seconds after it disconnects rather than Pion's 25.
	// Data channel sessions end on disconnection.
	se.SetICETimeouts(5*time.Second, 5*time.Second, 2*time.Second)
	if mapping != nil {
		if err := se.SetICEAddressRewriteRules(webrtc.ICEAddressRewriteRule{
			External:        []string{mapping.ip.String()},
			Local:           b.hostIP.String(),
			AsCandidateType: webrtc.ICECandidateTypeSrflx,
			Mode:            webrtc.ICEAddressRewriteAppend,
		}); err != nil {
			_ = mapping.close(ctx)
			return nil, fmt.Errorf("set ICE address rewrite: %w", err)
		}
	}
	// The gateway encodes and decodes only Opus.
	m := &webrtc.MediaEngine{}
	if err := m.RegisterCodec(webrtc.RTPCodecParameters{
		RTPCodecCapability: opusReceiveCodec,
		PayloadType:        111,
	}, webrtc.RTPCodecTypeAudio); err != nil {
		return nil, fmt.Errorf("register Opus: %w", err)
	}
	b.api = webrtc.NewAPI(webrtc.WithSettingEngine(se), webrtc.WithMediaEngine(m))
	b.upnpMapping = mapping
	b.advertisedEndpoints = advertisedEndpoints
	b.log.InfoContext(ctx, "voicertc: WebRTC API ready", "udpPort", b.udpPort, "hostIP", b.hostIP, "advertisedEndpoints", udpEndpointStrings(advertisedEndpoints), "upnpMapped", mapping != nil)
	return b.api, nil
}

func (b *Bridge) rewriteMappedCandidatePort(sdp string) string {
	b.setupMu.Lock()
	mapping := b.upnpMapping
	b.setupMu.Unlock()
	if mapping == nil {
		return sdp
	}
	return rewriteSDPMappedCandidates(sdp, mapping.ip.String(), int(mapping.externalPort))
}

func defaultBackendChoices(ctx context.Context, backend backendConnector) (voicev3.VoiceChoicesResp, error) {
	ch, err := backendChoice(ctx, backend, "default", "Default")
	if err != nil {
		return voicev3.VoiceChoicesResp{}, err
	}
	choices := []voicev3.VoiceChoice{ch}
	return voicev3.VoiceChoicesResp{Choices: choices, Defaults: voicev3.DefaultChoices(choices, nil)}, nil
}

func backendChoice(ctx context.Context, backend backendConnector, id, label string) (voicev3.VoiceChoice, error) {
	ch := voicev3.VoiceChoice{ID: id, Label: label, Transports: backendTransports(backend), SpeechModes: []voicev3.SpeechConfig{gatewaySpeechConfig()}}
	if slices.Contains(ch.Transports, voicev3.VoiceTransportWebRTC) {
		ch.Media = mediaRemote(backend)
	}
	if local, ok := backend.(*localStackBackend); ok {
		ch.SpeechModes = local.speechModes()
		ch.Composable = local.composition != nil
	}
	if provider, ok := backend.(*realtimeBridgeBackend); ok {
		voices, err := provider.voices(ctx)
		if err != nil {
			return voicev3.VoiceChoice{}, err
		}
		ch.Voices = voices
		if provider.peerMedia {
			if err := provider.checkPeer(ctx); err != nil {
				return voicev3.VoiceChoice{}, fmt.Errorf("voice choice %q: %w", id, err)
			}
		}
	}
	return ch, nil
}

// mediaRemote returns the remote end of the media peer of backend's WebRTC
// sessions.
func mediaRemote(backend backendConnector) voicev3.PeerRemote {
	if m, ok := backend.(mediaConnector); ok {
		return m.mediaRemote()
	}
	return voicev3.PeerRemoteGateway
}

func backendTransports(backend backendConnector) []voicev3.VoiceTransport {
	if local, ok := backend.(*localStackBackend); ok {
		if len(local.speechModes()) == 1 {
			return []voicev3.VoiceTransport{voicev3.VoiceTransportText}
		}
		return []voicev3.VoiceTransport{voicev3.VoiceTransportText, voicev3.VoiceTransportWebRTC}
	}
	return []voicev3.VoiceTransport{voicev3.VoiceTransportWebRTC}
}

type udpCandidate struct {
	host net.IP
	port int
}

// backendForConfig constructs one typed pipeline backend.
func backendForConfig(log *slog.Logger, cfg voicegateway.Choice, pool *localStackPool) (backendConnector, error) {
	switch c := cfg.(type) {
	case *voicegateway.PipelineConfig:
		return pool.backend(c), nil
	case *voicegateway.LLMConfig:
		return pool.llmBackend(c), nil
	case *voicegateway.RealtimeConfig:
		if c.Provider == "llamacpp" {
			return pool.realtimeBackend(c), nil
		}
		return &realtimeBridgeBackend{log: log, provider: c.Provider, server: c.Server, model: c.Model, effort: c.Effort, peerMedia: c.Media == voicegateway.RealtimeMediaProvider}, nil
	default:
		return nil, fmt.Errorf("unsupported pipeline configuration %T", cfg)
	}
}

// session holds all state for one bridge session.
//
// A control WebSocket session has a link and runs for its first connection's
// transport: a text session has no audio track; a WebRTC session with gateway
// media negotiates a peer connection per peer.plan, all sending the same audio
// track; a WebRTC session with provider media has no audio track: the backend
// answers each plan's offer, and the client reports its playback. A v2 data
// channel session has no link: its control channel is dc and its one peer
// connection comes from HandleChoiceOffer.
type session struct {
	log    *slog.Logger
	id     string
	bridge *Bridge

	// stopping is protected by the bridge's sessionsMu.
	stopping    bool
	cleanup     sync.WaitGroup
	cleanupDone chan struct{}

	activityLog *activityLog

	// Control WebSocket sessions only. ctx is the session context, which
	// outlives the connection that started the session; owner is the
	// [voicegateway.SessionStart] owner that may resume it; incoming queues the
	// client messages that readControl does not handle itself; iceServers go in
	// each peer.plan.
	link       *controlLink
	ctx        context.Context
	owner      string
	incoming   chan []byte
	iceServers []voicev3.ICEServer
	// providerMedia reports that the provider is the media peer's remote.
	// Immutable.
	providerMedia bool
	// playbackMu orders each peer.plan of a provider remote with the messages
	// that playback derives for the plan it replaces. readControl sends what
	// the client's peer.playback reports derive; serveControl and the backend's
	// receive worker send the plans and the rest.
	playbackMu sync.Mutex
	playback   providerPlayback
	// readyMu orders session.ready before the turn messages held for it in
	// held. session.ready of a WebRTC session waits for media, and the
	// backend may start a turn before media connects.
	readyMu sync.Mutex
	held    [][]byte

	mu                   sync.Mutex
	pc                   *webrtc.PeerConnection
	audioTrack           *webrtc.TrackLocalStaticSample
	backend              backendSession
	pendingTrack         *webrtc.TrackRemote // set by OnTrack, consumed after backend setupComplete
	pendingTrackPeer     *webrtc.PeerConnection
	backendSetupComplete bool
	audioOutputStarted   bool
	cancel               context.CancelCauseFunc
	backendConnected     bool
	sessionReadySent     bool
	// TODO(2026-12-22): delete the v2 data channel session fields with
	// voiceapi.ProtocolV2; see its removal condition. The states are
	// diagnostics; renegotiation reports that the client's session.setup
	// accepts rtc.offer.
	dc                  *webrtc.DataChannel
	iceConnectionState  voicev2.VoiceRTCICEConnectionState
	iceGatheringState   voicev2.VoiceRTCICEGatheringState
	peerConnectionState voicev2.VoiceRTCConnectionState
	signalingState      voicev2.VoiceRTCSignalingState
	dataChannelState    voicev2.VoiceRTCDataChannelState
	dataChannelOpened   bool
	audioTrackReceived  bool
	renegotiation       bool
	// planID is the current peer.plan; pc stays nil until its offer arrives.
	// peerAnswered claims its answer. mediaConnected reports that a peer
	// connection connected, which session.ready waits for.
	planID         string
	peerAnswered   bool
	mediaConnected bool
	workers        sync.WaitGroup
	workerActive   int
	workersDone    chan struct{}
	closing        bool

	audioMu             sync.Mutex
	audioBuf            []byte // pending backend PCM bytes, drained by audioSendLoop
	audioBufStartedAt   time.Time
	audioFirstRTPLogged bool
	audioSpeech         *assistantSpeechPlayback

	ignoreNextMicrophoneTurn atomic.Bool
}

func (s *session) waitCleanup(ctx context.Context) bool {
	select {
	case <-s.cleanupDone:
		s.cleanup.Wait()
		return true
	case <-ctx.Done():
		return false
	}
}

func (s *session) cancelSession() {
	s.cancel(errors.New("backend ended the session"))
}

func (s *session) startWorker(f func()) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closing {
		return
	}
	if s.workerActive == 0 {
		s.workersDone = make(chan struct{})
	}
	s.workerActive++
	s.workers.Go(func() {
		defer func() {
			s.mu.Lock()
			s.workerActive--
			if s.workerActive == 0 {
				close(s.workersDone)
				s.workersDone = nil
			}
			s.mu.Unlock()
		}()
		f()
	})
}

func (s *session) backendReady(ctx context.Context) {
	s.mu.Lock()
	if s.backendSetupComplete {
		s.mu.Unlock()
		return
	}
	s.backendSetupComplete = true
	track, trackPeer := s.pendingTrack, s.pendingTrackPeer
	s.pendingTrack, s.pendingTrackPeer = nil, nil
	renegotiation := s.renegotiation
	s.mu.Unlock()

	// The gateway core owns session.ready, a provider-neutral readiness signal.
	// A control WebSocket WebRTC session also waits for its media.
	if s.link == nil || s.audioTrack == nil {
		s.sendSessionReady(ctx)
	} else {
		s.readyIfConnected(ctx)
	}

	if track != nil {
		s.log.InfoContext(ctx, "voicertc: starting mic forwarding after backend setup", "session", s.id)
		s.startWorker(func() { s.audioRxLoop(ctx, track, trackPeer) })
	}
	// A worker reads the rate: the backend may call backendReady while holding
	// the lock inputSampleRate takes.
	if renegotiation {
		s.startWorker(func() { s.offerMicrophoneRate(ctx) })
	}
	if s.link != nil && s.audioTrack != nil {
		s.startWorker(func() { s.maybeAnswerPeer(ctx) })
	}
}

// sendSessionReady sends session.ready once. On a control WebSocket it first
// makes the session resumable and delivers the resume token, which the
// activity log never records, then sends the messages held for it.
func (s *session) sendSessionReady(ctx context.Context) {
	s.readyMu.Lock()
	defer s.readyMu.Unlock()
	s.mu.Lock()
	sent := s.sessionReadySent
	s.sessionReadySent = true
	s.mu.Unlock()
	if sent {
		return
	}
	data := gatewaySessionReady()
	if s.link == nil {
		if err := s.sendGatewayMessage(ctx, data); err != nil {
			s.log.WarnContext(ctx, "voicertc: session.ready send failed", "session", s.id, "err", err)
		}
		return
	}
	if err := s.activityLog.record(activitydata.SourceGateway, data); err != nil {
		s.reportUnrecordedError(ctx, fmt.Sprintf("activity log: %v", err))
		return
	}
	if err := s.link.sendReady(ctx, data); err != nil {
		s.log.WarnContext(ctx, "voicertc: session.ready send failed", "session", s.id, "err", err)
		return
	}
	held := s.held
	s.held = nil
	for _, msg := range held {
		if err := s.recordGatewayMessage(ctx, msg); err != nil {
			s.log.WarnContext(ctx, "voicertc: held message send failed", "session", s.id, "err", err)
			return
		}
	}
}

// readyIfConnected sends session.ready once the backend is ready and a peer
// connection connected.
func (s *session) readyIfConnected(ctx context.Context) {
	s.mu.Lock()
	ready := s.backendSetupComplete && s.mediaConnected
	s.mu.Unlock()
	if ready {
		s.sendSessionReady(ctx)
	}
}

// isCurrentPeer reports whether pc is the session's current peer connection.
func (s *session) isCurrentPeer(pc *webrtc.PeerConnection) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.pc == pc
}

// readControl reads conn, the session's control WebSocket, into the session's
// queue until conn detaches.
//
// It handles playback reports and relayed data channel messages itself: a
// provider ends its speech when they are late, and a queued message such as
// peer.offer or tool.result can wait on the provider for seconds.
//
// Until session.ready, it keeps reading so a disconnected client cancels cold
// startup (model downloads, capacity waits) inside the setup message, and it
// ends the session when a message arrives while another is queued, which
// bounds buffering. sendSessionReady marks the link ready before it writes
// session.ready, so a client may answer readiness immediately: from then on the
// reader applies backpressure.
func (s *session) readControl(ctx context.Context, conn *websocket.Conn) {
	// The session's end closes conn with a close frame through link.close; a
	// read on the session context would drop conn without one when it ends.
	readCtx := context.WithoutCancel(ctx)
	for {
		kind, data, err := conn.Read(readCtx)
		if err != nil {
			if ctx.Err() == nil {
				s.link.detach(conn, err)
			}
			return
		}
		if kind != websocket.MessageText {
			continue
		}
		ready := s.link.isReady()
		var env voicev3.MessageEnvelope
		if json.Unmarshal(data, &env) != nil {
			env.Kind = ""
		}
		if !ready && env.Kind == voicev3.MessageKindSessionClose {
			s.cancel(errClientEnded)
			return
		}
		if env.Kind == voicev3.MessageKindPeerPlayback {
			// Playback reports are outside the resume sequence: the link does
			// not count them. Before session.ready they describe no speech.
			if !s.link.carries(conn) {
				return
			}
			if ready && !s.handleControlMessage(ctx, data) {
				return
			}
			continue
		}
		s.link.admitMu.Lock()
		if !s.link.admit(conn) {
			s.link.admitMu.Unlock()
			return
		}
		switch {
		case env.Kind == voicev3.MessageKindPeerData:
			// Relayed data channel messages arrive at the provider's pace from
			// the time its channel opens, before session.ready too; the
			// backend's relay applies backpressure to them instead of the
			// startup bound.
			_ = s.handleControlMessage(ctx, data)
		case ready:
			select {
			case s.incoming <- data:
			case <-ctx.Done():
			}
		default:
			select {
			case s.incoming <- data:
			default:
				s.sendGatewayError(ctx, "too many messages during session startup")
				s.cancel(errors.New("too many messages during session startup"))
			}
		}
		s.link.admitMu.Unlock()
		if ctx.Err() != nil {
			return
		}
	}
}

// serveControl handles the queued client messages of a control WebSocket
// session in order until the session ends.
func (s *session) serveControl(ctx context.Context) {
	for {
		select {
		case data := <-s.incoming:
			if !s.handleControlMessage(ctx, data) {
				return
			}
		case <-ctx.Done():
			return
		}
	}
}

// handleControlMessage handles one client message of a control WebSocket
// session. A failed message ends the session, and it returns false.
func (s *session) handleControlMessage(ctx context.Context, data []byte) bool {
	err := checkClientMessage(data)
	if err == nil {
		if logErr := s.activityLog.record(activitydata.SourceClient, data); logErr != nil {
			s.log.ErrorContext(ctx, "voicertc: activity log write failed", "session", s.id, "err", logErr)
			s.sendGatewayError(ctx, "activity log: "+logErr.Error())
			s.cancel(logErr)
			return false
		}
		s.mu.Lock()
		backend := s.backend
		s.mu.Unlock()
		if backend == nil {
			return false
		}
		err = s.acceptClientMessage(ctx, backend, data)
	}
	switch {
	case err == nil:
		return true
	case errors.Is(err, errClientEnded) || errors.Is(err, errSessionClosed):
		s.cancel(err)
	case ctx.Err() == nil:
		s.log.WarnContext(ctx, "voicertc: control session message failed", "session", s.id, "err", err)
		s.sendGatewayError(ctx, "session: "+err.Error())
		s.cancel(err)
	}
	return false
}

// sendPeerPlan starts a new peer.plan; the offer that answers it creates the
// next peer connection.
func (s *session) sendPeerPlan(ctx context.Context) error {
	id := generateSessionID()
	s.mu.Lock()
	s.planID = id
	s.peerAnswered = false
	s.mu.Unlock()
	return s.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev3.PeerPlan{
		Kind:       voicev3.MessageKindPeerPlan,
		ID:         id,
		Remote:     voicev3.PeerRemoteGateway,
		ICEServers: s.iceServers,
	}))
}

// acceptPeerOffer creates the peer connection of the current plan from the
// client's offer, ignoring an offer for a replaced plan, and answers it once
// the backend is ready.
func (s *session) acceptPeerOffer(ctx context.Context, data []byte) error {
	var offer voicev3.PeerOffer
	if err := decodeGatewayMessage(data, voicev3.MessageKindPeerOffer, &offer); err != nil {
		return err
	}
	if !strings.Contains(offer.SDP, "m=audio ") {
		return errors.New("peer.offer must include an audio track")
	}
	s.mu.Lock()
	current, offered := s.planID, s.pc != nil
	s.mu.Unlock()
	if offer.PlanID != current {
		s.log.InfoContext(ctx, "voicertc: ignoring peer.offer for a replaced plan", "session", s.id, "plan", offer.PlanID)
		return nil
	}
	if offered {
		return errors.New("peer.offer repeats an offered plan")
	}
	pc, err := s.bridge.newControlPeer(s.ctx, s) //nolint:contextcheck // The peer connection lives as long as the session.
	if err != nil {
		return err
	}
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer.SDP}); err != nil {
		_ = pc.Close()
		return fmt.Errorf("peer.offer: %w", err)
	}
	s.mu.Lock()
	// close may have run, and taken s.pc, since the check above.
	if s.closing || s.planID != offer.PlanID || s.pc != nil {
		s.mu.Unlock()
		_ = pc.Close()
		return nil
	}
	s.pc = pc
	s.mu.Unlock()
	s.maybeAnswerPeer(ctx)
	return nil
}

// maybeAnswerPeer answers the current offer once the backend is ready, and only
// once per plan. The answer requests the backend's microphone rate as RFC 7587
// maxplaybackrate when it is below 48 kHz, which caps the client's Opus
// encoder from the first packet.
func (s *session) maybeAnswerPeer(ctx context.Context) {
	s.mu.Lock()
	if s.pc == nil || s.peerAnswered || !s.backendSetupComplete || s.backend == nil {
		s.mu.Unlock()
		return
	}
	s.peerAnswered = true
	pc, plan, backend := s.pc, s.planID, s.backend
	s.mu.Unlock()
	rate := backend.inputSampleRate()
	if rate >= opusRTPClockRate {
		rate = 0
	}
	sdp, err := answerPeerOffer(ctx, pc, rate)
	if err != nil {
		if ctx.Err() == nil {
			s.log.WarnContext(ctx, "voicertc: peer answer failed", "session", s.id, "err", err)
			s.sendGatewayError(ctx, "media: "+err.Error())
			s.cancel(err)
		}
		return
	}
	s.log.InfoContext(ctx, "voicertc: peer answered", "session", s.id, "plan", plan, "maxPlaybackRate", rate)
	if err := s.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev3.PeerAnswer{
		Kind:   voicev3.MessageKindPeerAnswer,
		PlanID: plan,
		SDP:    s.bridge.rewriteMappedCandidatePort(sdp),
	})); err != nil {
		s.log.WarnContext(ctx, "voicertc: peer.answer send failed", "session", s.id, "err", err)
	}
}

// peerConnected starts audio output once a current peer connection connects
// and sends session.ready when the backend is ready too.
func (s *session) peerConnected(ctx context.Context, pc *webrtc.PeerConnection) {
	s.mu.Lock()
	if s.pc != pc {
		s.mu.Unlock()
		return
	}
	s.mediaConnected = true
	s.mu.Unlock()
	s.log.InfoContext(ctx, "voicertc: media peer connected", "session", s.id)
	if err := s.startAudioOutput(ctx); err != nil {
		s.log.WarnContext(ctx, "voicertc: encoder init failed", "session", s.id, "err", err)
		s.sendGatewayError(ctx, "audio: codec failed to initialise")
		s.cancel(err)
		return
	}
	s.readyIfConnected(ctx)
}

// replacePeer closes failed, the current peer connection, and sends a new
// peer.plan. Audio output keeps running into the shared track; the next peer
// connection's microphone track starts a new receive loop.
func (s *session) replacePeer(ctx context.Context, failed *webrtc.PeerConnection) {
	s.mu.Lock()
	if s.pc != failed {
		s.mu.Unlock()
		return
	}
	s.pc = nil
	s.mu.Unlock()
	_ = failed.Close()
	s.log.InfoContext(ctx, "voicertc: media peer failed; sending a new plan", "session", s.id)
	if err := s.sendPeerPlan(ctx); err != nil {
		s.log.WarnContext(ctx, "voicertc: peer.plan send failed", "session", s.id, "err", err)
	}
}

// acceptClientMessage handles the WebRTC messages the session owns and
// forwards the rest to the backend.
func (s *session) acceptClientMessage(ctx context.Context, backend backendSession, data []byte) error {
	var env voicev3.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return err
	}
	switch env.Kind {
	case voicev3.MessageKindPeerOffer:
		if s.providerMedia {
			return s.acceptProviderOffer(ctx, backend, data)
		}
		if s.link == nil || s.audioTrack == nil {
			return errors.New("peer.offer outside a WebRTC control WebSocket session")
		}
		return s.acceptPeerOffer(ctx, data)
	case voicev3.MessageKindPeerPlayback:
		if !s.providerMedia {
			return errors.New("peer.playback outside a provider media session")
		}
		var msg voicev3.PeerPlayback
		if err := decodeGatewayMessage(data, env.Kind, &msg); err != nil {
			return err
		}
		s.playbackMu.Lock()
		defer s.playbackMu.Unlock()
		if msg.PlanID != s.playback.planID {
			// It was in flight when a replacement plan reached the client.
			return nil
		}
		// The provider waits for the report; the client does not wait for the
		// speech boundaries.
		if peer, ok := backend.(providerPeerSession); ok {
			peer.acceptPlayback(ctx, &msg)
		}
		msgs := s.playback.report(&msg)
		if s.playback.interval > 0 {
			s.log.DebugContext(ctx, "voicertc: provider playback", "session", s.id, "level", s.playback.level, "duration", s.playback.interval, "loud", s.playback.loud, "audible", msg.Audible)
		}
		return s.sendPlaybackMessages(ctx, msgs)
	case voicev3.MessageKindPeerData:
		if !s.providerMedia {
			return errors.New("peer.data outside a provider media session")
		}
	case voicev3.MessageKindSessionSetup:
		s.mu.Lock()
		planned := s.planID != ""
		s.mu.Unlock()
		// The plan goes out before the backend handles setup, which can wait
		// on a cold start, so the client gathers ICE candidates meanwhile.
		if s.link != nil && s.audioTrack != nil && !planned {
			if err := s.sendPeerPlan(ctx); err != nil {
				return err
			}
		}
	case voicev3.MessageKindToolResult:
		var result voicev3.ToolResult
		if err := json.Unmarshal(data, &result); err != nil {
			return err
		}
		if result.IgnoreNextMicrophoneTurn {
			s.ignoreNextMicrophoneTurn.Store(true)
		}
	default:
	}
	return backend.acceptClientMessage(ctx, data)
}

// planProviderPeer implements providerPeerSink. The backend calls it while
// serveControl handles session.setup, and from its receive worker to replace
// the peer connection. A replacement keeps the playback state of the speech
// that continues on the new connection.
func (s *session) planProviderPeer(ctx context.Context, plan *voicev3.PeerPlan) error {
	id := generateSessionID()
	plan.Kind = voicev3.MessageKindPeerPlan
	plan.ID = id
	plan.Remote = voicev3.PeerRemoteProvider
	if len(plan.ICEServers) == 0 {
		plan.ICEServers = s.iceServers
	}
	s.playbackMu.Lock()
	defer s.playbackMu.Unlock()
	s.mu.Lock()
	s.planID = id
	s.peerAnswered = false
	s.mu.Unlock()
	msgs := s.playback.replan(id)
	if err := s.sendGatewayMessage(ctx, mustGatewayServerMessage(plan)); err != nil {
		return err
	}
	return s.sendPlaybackMessages(ctx, msgs)
}

// acceptProviderOffer has the backend exchange the client's offer for the
// provider's answer, once per plan, ignoring an offer for a replaced plan.
func (s *session) acceptProviderOffer(ctx context.Context, backend backendSession, data []byte) error {
	var offer voicev3.PeerOffer
	if err := decodeGatewayMessage(data, voicev3.MessageKindPeerOffer, &offer); err != nil {
		return err
	}
	if !strings.Contains(offer.SDP, "m=audio ") {
		return errors.New("peer.offer must include an audio track")
	}
	s.mu.Lock()
	current, answered := s.planID, s.peerAnswered
	if offer.PlanID == current {
		s.peerAnswered = true
	}
	s.mu.Unlock()
	if offer.PlanID != current {
		s.log.InfoContext(ctx, "voicertc: ignoring peer.offer for a replaced plan", "session", s.id, "plan", offer.PlanID)
		return nil
	}
	if answered {
		return errors.New("peer.offer repeats an offered plan")
	}
	peer, ok := backend.(providerPeerSession)
	if !ok {
		return errors.New("the backend has no provider peer")
	}
	if err := peer.answerPeer(ctx, offer.PlanID, offer.SDP); err != nil {
		return fmt.Errorf("media: %w", err)
	}
	return nil
}

// answerProviderPeer implements providerPeerSink.
func (s *session) answerProviderPeer(ctx context.Context, planID, sdp string) error {
	s.log.InfoContext(ctx, "voicertc: provider peer answered", "session", s.id, "plan", planID)
	return s.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev3.PeerAnswer{Kind: voicev3.MessageKindPeerAnswer, PlanID: planID, SDP: sdp}))
}

// mutePlayback implements providerPeerSink.
func (s *session) mutePlayback(ctx context.Context) error {
	s.playbackMu.Lock()
	defer s.playbackMu.Unlock()
	return s.sendPlaybackMessages(ctx, s.playback.cancel())
}

// endPlayback implements providerPeerSink.
func (s *session) endPlayback(ctx context.Context) error {
	s.playbackMu.Lock()
	defer s.playbackMu.Unlock()
	return s.sendPlaybackMessages(ctx, s.playback.drop())
}

// expectPlayback implements providerPeerSink.
func (s *session) expectPlayback() {
	s.playbackMu.Lock()
	defer s.playbackMu.Unlock()
	s.playback.replying = true
}

// sendPlaybackMessages sends msgs, the messages that playback derived.
func (s *session) sendPlaybackMessages(ctx context.Context, msgs []any) error {
	for _, msg := range msgs {
		if err := s.sendGatewayMessage(ctx, mustGatewayServerMessage(msg)); err != nil {
			return err
		}
	}
	return nil
}

// sendGatewayMessage records and delivers data, a v3 message, in the session's
// wire version. A WebRTC control session holds the messages that may not
// precede session.ready until it sends session.ready.
func (s *session) sendGatewayMessage(ctx context.Context, data []byte) error {
	data, err := serverProtocolMessage(s.activityLog.protocol, data)
	if err != nil {
		return err
	}
	if s.link != nil && s.audioTrack != nil && !precedesReady(data) {
		s.readyMu.Lock()
		s.mu.Lock()
		sent := s.sessionReadySent
		s.mu.Unlock()
		if !sent {
			s.held = append(s.held, data)
			s.readyMu.Unlock()
			return nil
		}
		s.readyMu.Unlock()
	}
	return s.recordGatewayMessage(ctx, data)
}

// precedesReady reports whether data, a gateway message, may reach the client
// before session.ready: the media negotiation and startup reports.
func precedesReady(data []byte) bool {
	var env voicev3.MessageEnvelope
	if json.Unmarshal(data, &env) != nil {
		return true
	}
	switch env.Kind {
	case voicev3.MessageKindError, voicev3.MessageKindPeerAnswer, voicev3.MessageKindPeerPlan, voicev3.MessageKindSessionStatus:
		return true
	default:
		return false
	}
}

// recordGatewayMessage records and delivers data in the session's wire version.
func (s *session) recordGatewayMessage(ctx context.Context, data []byte) error {
	if err := s.activityLog.record(activitydata.SourceGateway, data); err != nil {
		s.reportUnrecordedError(ctx, fmt.Sprintf("activity log: %v", err))
		return err
	}
	return s.deliverGatewayMessage(ctx, data)
}

// deliverGatewayMessage writes one message to the client without recording it.
func (s *session) deliverGatewayMessage(ctx context.Context, data []byte) error {
	if s.link != nil {
		return s.link.send(ctx, data)
	}
	s.mu.Lock()
	dc := s.dc
	s.mu.Unlock()
	if dc == nil {
		return nil
	}
	return dc.SendText(string(data))
}

func (s *session) addAssistantPCM(pcmBytes []byte) {
	if len(pcmBytes) == 0 {
		return
	}
	s.audioMu.Lock()
	if len(s.audioBuf) == 0 {
		s.audioBufStartedAt = time.Now()
		s.audioFirstRTPLogged = false
	}
	s.audioBuf = append(s.audioBuf, pcmBytes...)
	buffered := assistantPCMDuration(len(s.audioBuf))
	s.audioMu.Unlock()
	s.log.Debug("voicertc: assistant pcm buffered", "session", s.id, "buffered", buffered, "bytes", len(pcmBytes))
}

func (s *session) clearAssistantAudio() {
	s.audioMu.Lock()
	s.audioBuf = nil
	s.audioBufStartedAt = time.Time{}
	s.audioFirstRTPLogged = false
	if s.audioSpeech != nil {
		*s.audioSpeech = assistantSpeechPlayback{}
	}
	s.audioMu.Unlock()
}

// addAssistantSpeechPCM opts a stream into paced playback notifications. Legacy
// backends retain their existing addAssistantPCM and speech event policy.
func (s *session) addAssistantSpeechPCM(pcm []byte) {
	if len(pcm) == 0 {
		return
	}
	s.audioMu.Lock()
	if s.audioSpeech == nil {
		s.audioSpeech = &assistantSpeechPlayback{}
	}
	s.audioSpeech.append(len(pcm))
	if len(s.audioBuf) == 0 {
		s.audioBufStartedAt = time.Now()
		s.audioFirstRTPLogged = false
	}
	s.audioBuf = append(s.audioBuf, pcm...)
	s.audioMu.Unlock()
}

func (s *session) finishAssistantSpeech() {
	s.audioMu.Lock()
	if s.audioSpeech != nil {
		s.audioBuf = append(s.audioBuf, make([]byte, s.audioSpeech.finish())...)
	}
	s.audioMu.Unlock()
}

func (s *session) assistantAudioPending() bool {
	s.audioMu.Lock()
	defer s.audioMu.Unlock()
	return s.audioSpeech != nil && s.audioSpeech.pending()
}

func (s *session) startAudioOutput(ctx context.Context) error {
	s.mu.Lock()
	if s.audioOutputStarted {
		s.mu.Unlock()
		return nil
	}
	s.audioOutputStarted = true
	audioTrack := s.audioTrack
	s.mu.Unlock()
	if audioTrack == nil {
		return nil
	}
	enc, err := newEncoder()
	if err != nil {
		return err
	}
	s.startWorker(func() { s.audioSendLoop(ctx, enc) })
	return nil
}

// audioSendLoop drains audioBuf one 20ms frame at a time on a fixed ticker.
//
// Backends send audio as a stream of small PCM chunks. Each chunk is appended
// to audioBuf; we drain it here at exactly realtime rate so the receiver's
// jitter buffer sees a steady arrival schedule. When the buffer is empty
// (between utterances) the tick is a no-op, producing a natural pause.
func (s *session) audioSendLoop(ctx context.Context, enc *opusEncoder) {
	ticker := time.NewTicker(frameDuration)
	defer ticker.Stop()
	// The tick owns these buffers; the samples reach the packetizer, which
	// copies them, before the next tick overwrites them.
	frame := make([]byte, backendOutputFrameBytes)
	pcm48 := make([]int16, backendOutputFrameBytes)
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			s.audioMu.Lock()
			if s.audioSpeech != nil {
				for _, kind := range s.audioSpeech.tick(len(s.audioBuf) >= backendOutputFrameBytes) {
					var msg any
					if kind == voicev3.MessageKindSpeechStarted {
						msg = &voicev3.SpeechStarted{Kind: kind, Speaker: voicev3.SpeakerAssistant}
					} else {
						msg = &voicev3.SpeechEnded{Kind: kind, Speaker: voicev3.SpeakerAssistant}
					}
					if err := s.sendGatewayMessage(ctx, mustGatewayServerMessage(msg)); err != nil {
						// A record failure is already reported and cancelled there;
						// a delivery failure means the client is gone.
						s.audioMu.Unlock()
						s.log.WarnContext(ctx, "voicertc: playback event delivery failed", "session", s.id, "err", err)
						s.cancel(fmt.Errorf("deliver playback event: %w", err))
						return
					}
				}
			}
			if len(s.audioBuf) < backendOutputFrameBytes {
				s.audioMu.Unlock()
				continue
			}
			copy(frame, s.audioBuf[:backendOutputFrameBytes])
			s.audioBuf = s.audioBuf[backendOutputFrameBytes:]
			queuedAt := s.audioBufStartedAt
			logFirstRTP := !s.audioFirstRTPLogged && !queuedAt.IsZero()
			if logFirstRTP {
				s.audioFirstRTPLogged = true
			}
			buffered := assistantPCMDuration(len(s.audioBuf))
			if len(s.audioBuf) == 0 {
				s.audioBufStartedAt = time.Time{}
				s.audioFirstRTPLogged = false
			}
			s.audioMu.Unlock()
			if logFirstRTP {
				s.log.InfoContext(ctx, "voicertc: assistant first rtp", "session", s.id, "latency", time.Since(queuedAt), "buffered", buffered)
			}

			pcm48 = upsample24to48(frame, pcm48)
			opusPkt, err := enc.Encode(pcm48)
			if err != nil {
				s.log.DebugContext(ctx, "voicertc: opus encode failed", "session", s.id, "err", err)
				continue
			}
			if err := s.audioTrack.WriteSample(media.Sample{
				Data:     opusPkt,
				Duration: frameDuration,
			}); err != nil {
				s.log.DebugContext(ctx, "voicertc: rtp write failed", "session", s.id, "err", err)
				s.cancel(fmt.Errorf("write RTP: %w", err))
				return
			}
		}
	}
}

// sendGatewayError delivers a fatal error to the client, which ends the session.
func (s *session) sendGatewayError(ctx context.Context, message string) {
	s.reportError(ctx, message, false)
}

// sendTurnError reports a failed turn and leaves the session usable.
func (s *session) sendTurnError(ctx context.Context, message string) {
	s.reportError(ctx, message, true)
}

// reportError records an error for diagnostics and delivers it to the client.
// Delivery does not depend on the activity log; a log write failure ends the
// session through sendGatewayMessage, because the activity record can no longer
// describe the call.
func (s *session) reportError(ctx context.Context, message string, recoverable bool) {
	data := mustGatewayServerMessage(&voicev3.Error{
		Kind:        voicev3.MessageKindError,
		Message:     message,
		Recoverable: recoverable,
	})
	if err := s.sendGatewayMessage(ctx, data); err != nil {
		s.log.WarnContext(ctx, "voicertc: report gateway error failed", "session", s.id, "err", err)
	}
}

// reportUnrecordedError delivers a fatal error and ends the session.
func (s *session) reportUnrecordedError(ctx context.Context, message string) {
	if err := s.deliverGatewayMessage(ctx, mustGatewayServerMessage(&voicev3.Error{
		Kind:    voicev3.MessageKindError,
		Message: message,
	})); err != nil {
		s.log.WarnContext(ctx, "voicertc: deliver gateway error failed", "session", s.id, "err", err)
	}
	s.cancel(errors.New(message))
}

func rewriteSDPMappedCandidates(sdp, externalHost string, externalPort int) string {
	lines := strings.Split(sdp, "\n")
	externalPortString := strconv.Itoa(externalPort)
	for i, line := range lines {
		body := strings.TrimSuffix(line, "\r")
		suffix := line[len(body):]
		if !strings.HasPrefix(body, "a=candidate:") {
			continue
		}
		fields := strings.Fields(body)
		if !mappedCandidateNeedsRewrite(fields) {
			continue
		}
		fields[4] = externalHost
		fields[5] = externalPortString
		lines[i] = strings.Join(fields, " ") + suffix
	}
	return strings.Join(lines, "\n")
}

func mappedCandidateNeedsRewrite(fields []string) bool {
	// The bridge has no server-side STUN configuration. Every srflx candidate
	// Pion produces therefore represents the local UDP mux and must advertise
	// its UPnP-mapped endpoint, including Pion's 0.0.0.0 placeholders.
	return len(fields) >= 8 && fields[7] == "srflx"
}

// udpCandidates returns the endpoints of the ICE UDP listeners, in their order.
func udpCandidates(addrs []net.Addr) []udpCandidate {
	candidates := make([]udpCandidate, 0, len(addrs))
	for _, a := range addrs {
		if u, ok := a.(*net.UDPAddr); ok {
			candidates = appendUniqueUDPCandidate(candidates, udpCandidate{host: u.IP, port: u.Port})
		}
	}
	return candidates
}

func appendUniqueUDPCandidate(candidates []udpCandidate, c udpCandidate) []udpCandidate {
	v4 := c.host.To4()
	if v4 == nil || c.port <= 0 {
		return candidates
	}
	for _, existing := range candidates {
		if existing.host.Equal(v4) && existing.port == c.port {
			return candidates
		}
	}
	return append(candidates, udpCandidate{host: append(net.IP(nil), v4...), port: c.port})
}

func udpEndpointStrings(candidates []udpCandidate) []string {
	if len(candidates) == 0 {
		return nil
	}
	endpoints := make([]string, 0, len(candidates))
	for _, c := range candidates {
		endpoints = append(endpoints, net.JoinHostPort(c.host.String(), strconv.Itoa(c.port)))
	}
	return endpoints
}

func assistantPCMDuration(bytes int) time.Duration {
	if bytes <= 0 {
		return 0
	}
	return time.Duration(bytes/2) * time.Second / time.Duration(backendOutputSampleRate)
}

// upsample24to48 converts PCM from 24kHz S16LE to 48kHz into dst using linear
// interpolation (factor 2) and returns the written samples. dst must hold
// len(pcmBytes) samples.
func upsample24to48(pcmBytes []byte, dst []int16) []int16 {
	samples24 := len(pcmBytes) / 2
	pcm48 := dst[:samples24*2]
	for i := range samples24 {
		s0 := int16(binary.LittleEndian.Uint16(pcmBytes[i*2:])) //nolint:gosec // PCM uint16→int16 reinterpret
		pcm48[i*2] = s0
		if i+1 < samples24 {
			s1 := int16(binary.LittleEndian.Uint16(pcmBytes[(i+1)*2:])) //nolint:gosec // PCM uint16→int16 reinterpret
			pcm48[i*2+1] = int16((int32(s0) + int32(s1)) / 2)           //nolint:gosec // sum/2 fits in int16
		} else {
			pcm48[i*2+1] = s0
		}
	}
	return pcm48
}

// close tears down the backend session and PeerConnection.
func (s *session) close() {
	s.mu.Lock()
	s.closing = true
	workersDone := s.workersDone
	backendSession := s.backend
	s.backend = nil
	pc := s.pc
	s.pc = nil
	s.mu.Unlock()
	if backendSession != nil {
		if err := backendSession.close(); err != nil {
			s.log.Warn("voicertc: close backend session", "session", s.id, "err", err)
		}
	}
	if s.link != nil {
		// Going away tells the client that a new session may succeed.
		status := websocket.StatusNormalClosure
		if errors.Is(context.Cause(s.ctx), errGatewayShutdown) {
			status = websocket.StatusGoingAway
		}
		s.link.close(status)
	}
	if pc != nil {
		// GracefulClose waits for pion's callback goroutines, so no handler
		// touches the session after close. close never runs inside a callback.
		_ = pc.GracefulClose()
	}
	if workersDone != nil {
		select {
		case <-workersDone:
			s.workers.Wait()
		case <-time.After(5 * time.Second):
			s.log.Warn("voicertc: audio workers did not stop before shutdown", "session", s.id)
		}
	}
	if s.activityLog != nil {
		if err := s.activityLog.close(); err != nil {
			s.log.Warn("voicertc: close activity log", "session", s.id, "err", err)
		}
	}
}

// audioRxLoop decodes Opus RTP and advances backend silence timers during DTX.
// Reconstruction stays inside the gateway; the provider gate drops idle PCM
// once its trailing silence has been flushed. No radio traffic is generated
// here.
//
// pc owns track. The loop ends quietly once pc is no longer the session's peer
// connection.
func (s *session) audioRxLoop(ctx context.Context, track *webrtc.TrackRemote, pc *webrtc.PeerConnection) {
	s.mu.Lock()
	backend := s.backend
	current := s.pc == pc
	s.mu.Unlock()
	if ctx.Err() != nil || backend == nil || !current {
		return
	}
	rate := backend.inputSampleRate()
	if rate == 0 {
		// Clients that recognize speech themselves send no microphone track.
		s.log.WarnContext(ctx, "voicertc: microphone track for a session without microphone input", "session", s.id)
		s.sendGatewayError(ctx, "microphone: this session accepts no microphone audio")
		return
	}
	dec, err := newDecoder(rate)
	if err != nil {
		s.log.ErrorContext(ctx, "voicertc: decoder init failed", "session", s.id, "err", err)
		s.sendGatewayError(ctx, "microphone: codec failed to initialise")
		return
	}
	mute := micMute{pending: &s.ignoreNextMicrophoneTurn, gate: newRealtimeAudioGate(rate, backend.microphoneAudioMode())}
	clock := micAudioClock{rate: rate}
	silence := make([]byte, rate*2/50)
	// pcmBytes holds the S16LE form of one decoded packet.
	pcmBytes := make([]byte, maxFrameSamples*2)
	for ctx.Err() == nil {
		if err := track.SetReadDeadline(clock.readDeadline(time.Now())); err != nil {
			s.sendGatewayError(ctx, "microphone: "+err.Error())
			return
		}
		pkt, _, readErr := track.ReadRTP()
		s.mu.Lock()
		backend := s.backend
		current := s.pc == pc
		s.mu.Unlock()
		if ctx.Err() != nil || backend == nil || !current {
			return
		}
		var pcm []int16
		var gap int
		if readErr != nil {
			if e, ok := errors.AsType[net.Error](readErr); !ok || !e.Timeout() {
				s.log.WarnContext(ctx, "voicertc: audio read failed", "session", s.id, "err", readErr)
				s.sendGatewayError(ctx, "microphone: "+readErr.Error())
				return
			}
			gap = clock.idle(time.Now())
			mute.idle(gap)
		} else {
			if !clock.newer(pkt.SequenceNumber) {
				continue
			}
			pcm, err = dec.Decode(pkt.Payload)
			if err != nil {
				s.log.DebugContext(ctx, "voicertc: opus decode failed", "session", s.id, "err", err)
				continue
			}
			mute.packet(clock.silentBefore(pkt.SequenceNumber, pkt.Timestamp, len(pcm)))
			gap = clock.receive(pkt.SequenceNumber, pkt.Timestamp, len(pcm), time.Now())
		}
		for gap > 0 {
			n := min(gap*2, len(silence))
			if err := backend.acceptMicPCM(ctx, silence[:n]); err != nil {
				s.log.WarnContext(ctx, "voicertc: silence→backend write failed", "session", s.id, "err", err)
				return
			}
			gap -= n / 2
		}
		if len(pcm) == 0 {
			continue
		}
		data := pcmBytes[:len(pcm)*2]
		for i, sample := range pcm {
			binary.LittleEndian.PutUint16(data[i*2:], uint16(sample)) //nolint:gosec // PCM int16→uint16 reinterpret.
		}
		mute.apply(data)
		if err := backend.acceptMicPCM(ctx, data); err != nil {
			s.log.WarnContext(ctx, "voicertc: audio→backend write failed", "session", s.id, "err", err)
			return
		}
	}
}

// TODO(2026-12-22): delete the v2 data channel session methods from
// setICEConnectionState through microphoneRateOffer with voiceapi.ProtocolV2;
// see its removal condition.

func (s *session) setICEConnectionState(state string) {
	s.mu.Lock()
	s.iceConnectionState = voicev2.VoiceRTCICEConnectionState(state)
	s.mu.Unlock()
}

func (s *session) setICEGatheringState(state string) {
	s.mu.Lock()
	s.iceGatheringState = voicev2.VoiceRTCICEGatheringState(state)
	s.mu.Unlock()
}

func (s *session) setPeerConnectionState(state string) {
	s.mu.Lock()
	s.peerConnectionState = voicev2.VoiceRTCConnectionState(state)
	s.mu.Unlock()
}

func (s *session) setSignalingState(state string) {
	s.mu.Lock()
	s.signalingState = voicev2.VoiceRTCSignalingState(state)
	s.mu.Unlock()
}

func (s *session) setDataChannelState(state string) {
	s.mu.Lock()
	s.dataChannelState = voicev2.VoiceRTCDataChannelState(state)
	if strings.EqualFold(state, "open") {
		s.dataChannelOpened = true
	}
	s.mu.Unlock()
}

func (s *session) markAudioTrackReceived() {
	s.mu.Lock()
	s.audioTrackReceived = true
	s.mu.Unlock()
}

func (s *session) diagnostics(endpoints []voicev2.VoiceRTCUDPEndpoint, mappingError string) voicev2.VoiceRTCServerDiagnostics {
	s.mu.Lock()
	defer s.mu.Unlock()
	return voicev2.VoiceRTCServerDiagnostics{
		SessionFound:       true,
		UDPEndpoints:       endpoints,
		UDPMappingError:    mappingError,
		ICEConnectionState: s.iceConnectionState,
		ICEGatheringState:  s.iceGatheringState,
		ConnectionState:    s.peerConnectionState,
		SignalingState:     s.signalingState,
		DataChannelState:   s.dataChannelState,
		DataChannelOpened:  s.dataChannelOpened,
		AudioTrackReceived: s.audioTrackReceived,
		BackendConnected:   s.backendConnected,
		SessionReadySent:   s.sessionReadySent,
	}
}

// acceptDataChannelMessage handles the v2 renegotiation, rtc.answer and
// session.setup's renegotiation, and passes every message as v3 to
// acceptClientMessage.
func (s *session) acceptDataChannelMessage(ctx context.Context, backend backendSession, data []byte) error {
	var env voicev2.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return err
	}
	switch env.Kind {
	case voicev2.MessageKindRTCAnswer:
		var answer voicev2.RTCAnswer
		if err := json.Unmarshal(data, &answer); err != nil {
			return err
		}
		if state := s.pc.SignalingState(); state != webrtc.SignalingStateHaveLocalOffer {
			return fmt.Errorf("rtc.answer in signaling state %s", state)
		}
		if err := s.pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer.SDP}); err != nil {
			return fmt.Errorf("rtc.answer: %w", err)
		}
		s.log.InfoContext(ctx, "voicertc: microphone rate renegotiated", "session", s.id)
		return nil
	case voicev2.MessageKindSessionSetup:
		var setup voicev2.SessionSetup
		if err := json.Unmarshal(data, &setup); err != nil {
			return err
		}
		s.mu.Lock()
		s.renegotiation = setup.Renegotiation
		s.mu.Unlock()
	default:
	}
	v3, err := clientProtocolMessage(voiceapi.ProtocolV2, data)
	if err != nil {
		return err
	}
	return s.acceptClientMessage(ctx, backend, v3)
}

// offerMicrophoneRate renegotiates to cap the client's Opus encoder at the
// backend's microphone rate. A failure leaves the negotiated 48 kHz in place.
func (s *session) offerMicrophoneRate(ctx context.Context) {
	s.mu.Lock()
	backend := s.backend
	s.mu.Unlock()
	rate := backend.inputSampleRate()
	if rate == 0 || rate >= opusRTPClockRate {
		return
	}
	offer, err := s.microphoneRateOffer(rate)
	if err != nil {
		s.log.WarnContext(ctx, "voicertc: microphone rate renegotiation failed", "session", s.id, "rate", rate, "err", err)
		return
	}
	if err := s.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev2.RTCOffer{Kind: voicev2.MessageKindRTCOffer, SDP: offer})); err != nil {
		s.log.WarnContext(ctx, "voicertc: rtc.offer send failed", "session", s.id, "err", err)
	}
}

// microphoneRateOffer sets and returns a local offer whose Opus receive
// preferences carry maxplaybackrate=rate. ICE gathering completed before the
// first answer, so the offer already lists the gateway's candidates.
func (s *session) microphoneRateOffer(rate int) (string, error) {
	if err := setOpusReceivePreferences(s.pc, rate); err != nil {
		return "", err
	}
	offer, err := s.pc.CreateOffer(nil)
	if err != nil {
		return "", fmt.Errorf("create offer: %w", err)
	}
	if err := s.pc.SetLocalDescription(offer); err != nil {
		return "", fmt.Errorf("set local description: %w", err)
	}
	return s.pc.LocalDescription().SDP, nil
}

// generateSessionID creates a short random session identifier.
func generateSessionID() string {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		panic("crypto/rand failed: " + err.Error())
	}
	return hex.EncodeToString(b)
}
