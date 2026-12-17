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
	"os"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"

	"github.com/maruel/genai/providers"
	"github.com/maruel/genaipy/providers/kittentts"

	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"

	"github.com/pion/ice/v4"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"

	"github.com/gomodedev/gomode/voicegateway"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

const (
	// sessionLifetime caps a session at 30 minutes. Activity does not extend it.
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

// Bridge manages voice choices and sessions on one shared WebRTC transport.
type Bridge struct {
	log            *slog.Logger
	backends       map[string]backendConnector
	choices        voicev3.VoiceChoicesResp
	activityLogDir string
	udpMux         ice.UDPMux
	voiceNet       *ipv4Net
	hostIP         net.IP
	udpPort        int
	disableUPnP    bool

	setupMu             sync.Mutex
	api                 *webrtc.API
	upnpMapping         *upnpMapping
	advertisedEndpoints []udpCandidate
	udpMappingError     string

	sessionsMu      sync.Mutex
	sessions        map[string]*session
	onSessionClosed func(string)
	closing         bool

	auditMaintenance sync.WaitGroup

	// The shutdown context owns text sessions and the audit maintenance worker.
	textCtx    context.Context
	textCancel context.CancelFunc
	textMu     sync.Mutex
	textActive int
	textDone   chan struct{}
}

// NewBridge creates a Bridge that multiplexes WebRTC traffic through a single
// UDP port and, unless rtc disables UPnP, eagerly verifies its UPnP
// publication.
//
// Credentials use each provider's native environment variables or, for OpenAI
// Codex authentication, the file-backed Codex login. Configured choices share
// the UDP listener on the UDP port of rtc and advertise its STUN servers to
// clients; the caller validates rtc with its configuration.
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
	advertised := voicev3.VoiceChoicesResp{Choices: make([]voicev3.VoiceChoice, 0, count), STUNServers: slices.Clone(rtc.STUNServers)}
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
	for _, ch := range advertised.Choices {
		if !ch.Composable && slices.Contains(ch.Transports, voicev3.VoiceTransportWebRTC) {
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
	var lc net.ListenConfig
	conn, err := lc.ListenPacket(ctx, "udp4", fmt.Sprintf(":%d", rtc.UDPPort))
	if err != nil {
		return nil, fmt.Errorf("listen UDP4 :%d: %w", rtc.UDPPort, err)
	}
	addr, ok := conn.LocalAddr().(*net.UDPAddr)
	if !ok {
		_ = conn.Close()
		return nil, fmt.Errorf("unexpected local address type: %T", conn.LocalAddr())
	}
	candidateIPs := iceCandidateIPv4s(hostIP)
	voiceNet := newIPv4Net(ctx, candidateIPs)
	mux := ice.NewUDPMuxDefault(ice.UDPMuxParams{UDPConn: conn, Net: voiceNet})
	log.InfoContext(ctx, "voicertc: listening", "udpPort", addr.Port, "hostIP", hostIP)
	textCtx, textCancel := context.WithCancel(context.WithoutCancel(ctx))
	return &Bridge{
		log:                 log,
		backends:            map[string]backendConnector{"default": backend},
		choices:             choices,
		activityLogDir:      activityLogDir,
		udpMux:              mux,
		voiceNet:            voiceNet,
		hostIP:              append(net.IP(nil), hostIP...),
		advertisedEndpoints: udpCandidates(candidateIPs, addr.Port),
		udpPort:             addr.Port,
		disableUPnP:         rtc.DisableUPnP,
		sessions:            make(map[string]*session),
		textCtx:             textCtx,
		textCancel:          textCancel,
	}, nil
}

// HandleOffer processes a WebRTC SDP offer and returns the SDP answer.
func (b *Bridge) HandleOffer(ctx context.Context, sdpOffer string) (sdpAnswer, sessionID string, err error) {
	return b.HandleChoiceOffer(ctx, sdpOffer, "")
}

// VoiceChoices returns the choices available on this bridge.
func (b *Bridge) VoiceChoices() voicev3.VoiceChoicesResp {
	out := b.choices
	out.Choices = make([]voicev3.VoiceChoice, len(b.choices.Choices))
	for i, ch := range b.choices.Choices {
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
	out.STUNServers = slices.Clone(b.choices.STUNServers)
	return out
}

// HandleChoiceOffer opens a session bound to the selected backend.
func (b *Bridge) HandleChoiceOffer(ctx context.Context, sdpOffer, choiceID string) (sdpAnswer, sessionID string, err error) {
	connector, err := b.choiceBackend(choiceID, voicev3.VoiceTransportWebRTC)
	if err != nil {
		return "", "", err
	}
	if !slices.Contains(backendTransports(connector), voicev3.VoiceTransportWebRTC) {
		return "", "", errors.New("text-only choice does not support WebRTC audio")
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

	// Every cancellation names its cause; cleanup logs it so a session's end is
	// attributable without debug logging.
	lifetimeCtx, stopLifetime := context.WithTimeoutCause(context.WithoutCancel(ctx), sessionLifetime, errSessionLifetime)
	sessionCtx, cancel := context.WithCancelCause(lifetimeCtx)
	context.AfterFunc(sessionCtx, stopLifetime)
	sess := &session{
		log:                 b.log,
		id:                  generateSessionID(),
		pc:                  pc,
		backend:             nil,
		iceConnectionState:  voicev3.VoiceRTCICEConnectionState(pc.ICEConnectionState().String()),
		iceGatheringState:   voicev3.VoiceRTCICEGatheringState(pc.ICEGatheringState().String()),
		signalingState:      voicev3.VoiceRTCSignalingState(pc.SignalingState().String()),
		peerConnectionState: voicev3.VoiceRTCConnectionState(pc.ConnectionState().String()),
		dataChannelState:    voicev3.VoiceRTCDataChannelStateNew,
		cancel:              cancel,
	}
	activityLog, err := openActivityLog(b.activityLogDir, sess.id, voiceapi.ProtocolVersionFromContext(ctx))
	if err != nil {
		_ = pc.Close()
		cancel(err)
		return "", "", err
	}
	sess.activityLog = activityLog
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
			sess.startWorker(func() { sess.audioRxLoop(sessionCtx, track) })
		} else {
			// Store the track until the backend accepts setup. Sending realtime
			// audio before setupComplete can make realtime backends reject the session.
			sess.pendingTrack = track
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
		sess.dataChannelState = voicev3.VoiceRTCDataChannelState(dc.ReadyState().String())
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
				var data []byte
				if data, err = clientProtocolMessage(sess.activityLog.protocol, msg.Data); err == nil {
					err = sess.acceptClientMessage(sessionCtx, backendSession, data)
				}
			}
			if err != nil {
				if errors.Is(err, errSessionClosed) {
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
	// Pion copies the offer's fmtp into transceiver preferences during
	// SetRemoteDescription. Restore our receive preferences before answering;
	// registering them in the MediaEngine alone does not request uplink DTX.
	if err := setOpusReceivePreferences(pc, 0); err != nil {
		return "", "", err
	}

	// Create answer.
	answer, err := pc.CreateAnswer(nil)
	if err != nil {
		return "", "", fmt.Errorf("create answer: %w", err)
	}

	// Gather ICE candidates (block until complete for non-trickle ICE).
	gatherDone := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(answer); err != nil {
		return "", "", fmt.Errorf("set local description: %w", err)
	}

	select {
	case <-gatherDone:
	case <-ctx.Done():
		return "", "", ctx.Err()
	}

	localDesc := pc.LocalDescription()
	if localDesc == nil {
		return "", "", errors.New("no local description after ICE gathering")
	}

	if !b.registerSession(sessionCtx, sess) {
		return "", "", errors.New("voice gateway is shutting down")
	}

	registered = true
	return b.rewriteMappedCandidatePort(localDesc.SDP), sess.id, nil
}

// SetOnSessionClosed registers a callback for every session removed from this
// bridge. The callback runs outside the session lock after resources close.
func (b *Bridge) SetOnSessionClosed(callback func(string)) {
	b.sessionsMu.Lock()
	b.onSessionClosed = callback
	b.sessionsMu.Unlock()
}

// HasSession reports whether the bridge still owns the session ID.
func (b *Bridge) HasSession(sessionID string) bool {
	b.sessionsMu.Lock()
	sess := b.sessions[sessionID]
	ok := sess != nil && !sess.stopping
	b.sessionsMu.Unlock()
	return ok
}

// DiagnoseVoiceRTC returns structured connectivity diagnostics for a session.
func (b *Bridge) DiagnoseVoiceRTC(_ context.Context, sessionID string, client *voicev3.VoiceRTCClientDiagnostics) voicev3.VoiceRTCDiagnosticsResp {
	udpEndpoints, udpMappingError := b.udpDiagnostics()
	b.sessionsMu.Lock()
	sess := b.sessions[sessionID]
	if sess != nil && sess.stopping {
		sess = nil
	}
	b.sessionsMu.Unlock()
	if sess == nil {
		server := voicev3.VoiceRTCServerDiagnostics{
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
// It waits at most five seconds; cleanup and the close callback may continue
// after it returns.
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

// CloseAll tears down all sessions and the UDP mux. Called on server shutdown.
func (b *Bridge) CloseAll(ctx context.Context) {
	b.sessionsMu.Lock()
	b.closing = true
	sessions := make([]*session, 0, len(b.sessions))
	for _, s := range b.sessions {
		sessions = append(sessions, s)
		s.stopping = true
		s.cancel(errors.New("voice gateway shutting down"))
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

// ServeTextSession upgrades the HTTP request to a client-speech text session
// that shares the bridge's language model. When the configured backend has no
// language model, it writes a 503 response and returns the error.
func (b *Bridge) ServeTextSession(ctx context.Context, w http.ResponseWriter, r *http.Request) error {
	return b.ServeTextChoice(ctx, w, r, "")
}

// ServeTextChoice runs a text session bound to the selected backend. Serve it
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
		callback := b.onSessionClosed
		b.sessionsMu.Unlock()
		sess.close()
		if callback != nil {
			callback(sess.id)
		}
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

func (b *Bridge) udpDiagnostics() (endpoints []voicev3.VoiceRTCUDPEndpoint, mappingError string) {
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
	}
	return ch, nil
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
		entry, ok := providers.All[c.Provider]
		if !ok || entry.Factory == nil {
			return nil, fmt.Errorf("unsupported provider %q", c.Provider)
		}
		key := os.Getenv(entry.APIKeyEnvVar)
		if entry.APIKeyEnvVar != "" && !entry.APIKeyOptional && key == "" {
			return nil, fmt.Errorf("%s not configured", entry.APIKeyEnvVar)
		}
		return &realtimeBridgeBackend{log: log, provider: c.Provider, server: c.Server, apiKey: key, model: c.Model, effort: c.Effort}, nil
	default:
		return nil, fmt.Errorf("unsupported pipeline configuration %T", cfg)
	}
}

// session holds all state for one bridge session.
type session struct {
	log *slog.Logger
	id  string

	// stopping is protected by the bridge's sessionsMu.
	stopping    bool
	cleanup     sync.WaitGroup
	cleanupDone chan struct{}

	activityLog *activityLog

	mu                   sync.Mutex
	pc                   *webrtc.PeerConnection
	dc                   *webrtc.DataChannel
	audioTrack           *webrtc.TrackLocalStaticSample
	backend              backendSession
	pendingTrack         *webrtc.TrackRemote // set by OnTrack, consumed after backend setupComplete
	backendSetupComplete bool
	audioOutputStarted   bool
	cancel               context.CancelCauseFunc
	iceConnectionState   voicev3.VoiceRTCICEConnectionState
	iceGatheringState    voicev3.VoiceRTCICEGatheringState
	peerConnectionState  voicev3.VoiceRTCConnectionState
	signalingState       voicev3.VoiceRTCSignalingState
	dataChannelState     voicev3.VoiceRTCDataChannelState
	dataChannelOpened    bool
	audioTrackReceived   bool
	backendConnected     bool
	sessionReadySent     bool
	renegotiation        bool // the client's session.setup accepts rtc.offer
	workers              sync.WaitGroup
	workerActive         int
	workersDone          chan struct{}
	closing              bool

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

func (s *session) setICEConnectionState(state string) {
	s.mu.Lock()
	s.iceConnectionState = voicev3.VoiceRTCICEConnectionState(state)
	s.mu.Unlock()
}

func (s *session) setICEGatheringState(state string) {
	s.mu.Lock()
	s.iceGatheringState = voicev3.VoiceRTCICEGatheringState(state)
	s.mu.Unlock()
}

func (s *session) setPeerConnectionState(state string) {
	s.mu.Lock()
	s.peerConnectionState = voicev3.VoiceRTCConnectionState(state)
	s.mu.Unlock()
}

func (s *session) setSignalingState(state string) {
	s.mu.Lock()
	s.signalingState = voicev3.VoiceRTCSignalingState(state)
	s.mu.Unlock()
}

func (s *session) setDataChannelState(state string) {
	s.mu.Lock()
	s.dataChannelState = voicev3.VoiceRTCDataChannelState(state)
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

func (s *session) diagnostics(endpoints []voicev3.VoiceRTCUDPEndpoint, mappingError string) voicev3.VoiceRTCServerDiagnostics {
	s.mu.Lock()
	defer s.mu.Unlock()
	return voicev3.VoiceRTCServerDiagnostics{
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

func (s *session) backendReady(ctx context.Context) {
	s.mu.Lock()
	if s.backendSetupComplete {
		s.mu.Unlock()
		return
	}
	s.backendSetupComplete = true
	track := s.pendingTrack
	s.pendingTrack = nil
	s.mu.Unlock()

	// The gateway core owns session.ready, a provider-neutral readiness signal.
	s.mu.Lock()
	s.sessionReadySent = true
	s.mu.Unlock()
	if err := s.sendGatewayMessage(ctx, gatewaySessionReady()); err != nil {
		s.log.WarnContext(ctx, "voicertc: session.ready send failed", "session", s.id, "err", err)
	}

	if track != nil {
		s.log.InfoContext(ctx, "voicertc: starting mic forwarding after backend setup", "session", s.id)
		s.startWorker(func() { s.audioRxLoop(ctx, track) })
	}
	// A worker reads the rate: the backend may call backendReady while holding
	// the lock inputSampleRate takes.
	s.mu.Lock()
	renegotiation := s.renegotiation
	s.mu.Unlock()
	if renegotiation {
		s.startWorker(func() { s.offerMicrophoneRate(ctx) })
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
	case voicev3.MessageKindRTCAnswer:
		var answer voicev3.RTCAnswer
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
	case voicev3.MessageKindSessionSetup:
		var setup voicev3.SessionSetup
		if err := json.Unmarshal(data, &setup); err != nil {
			return err
		}
		s.mu.Lock()
		s.renegotiation = setup.Renegotiation
		s.mu.Unlock()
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
	if err := s.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev3.RTCOffer{Kind: voicev3.MessageKindRTCOffer, SDP: offer})); err != nil {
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

// sendGatewayMessage records and delivers data, a v3 message, in the session's
// wire version.
func (s *session) sendGatewayMessage(ctx context.Context, data []byte) error {
	data, err := serverProtocolMessage(s.activityLog.protocol, data)
	if err != nil {
		return err
	}
	if err := s.activityLog.record(activitydata.SourceGateway, data); err != nil {
		s.reportUnrecordedError(ctx, fmt.Sprintf("activity log: %v", err))
		return err
	}
	return s.deliverGatewayMessage(data)
}

// deliverGatewayMessage writes one message to the client without recording it.
func (s *session) deliverGatewayMessage(data []byte) error {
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
	if err := s.deliverGatewayMessage(mustGatewayServerMessage(&voicev3.Error{
		Kind:    voicev3.MessageKindError,
		Message: message,
	})); err != nil {
		s.log.WarnContext(ctx, "voicertc: deliver gateway error failed", "session", s.id, "err", err)
	}
	s.cancel(errors.New(message))
}

func buildVoiceRTCDiagnostics(sessionID string, server *voicev3.VoiceRTCServerDiagnostics, client *voicev3.VoiceRTCClientDiagnostics) voicev3.VoiceRTCDiagnosticsResp {
	if client == nil {
		client = &voicev3.VoiceRTCClientDiagnostics{}
	}
	issue, side, message := classifyVoiceRTCConnectivity(server, client)
	return voicev3.VoiceRTCDiagnosticsResp{
		SessionID: sessionID,
		Issue:     issue,
		Side:      side,
		Message:   message,
		Server:    *server,
		Client:    *client,
	}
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

func udpCandidates(ips []net.IP, port int) []udpCandidate {
	candidates := make([]udpCandidate, 0, len(ips))
	for _, ip := range ips {
		candidates = appendUniqueUDPCandidate(candidates, udpCandidate{host: ip, port: port})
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

func voiceRTCUDPEndpoints(candidates []udpCandidate) []voicev3.VoiceRTCUDPEndpoint {
	if len(candidates) == 0 {
		return nil
	}
	endpoints := make([]voicev3.VoiceRTCUDPEndpoint, 0, len(candidates))
	for _, c := range candidates {
		endpoints = append(endpoints, voicev3.VoiceRTCUDPEndpoint{Host: c.host.String(), Port: c.port})
	}
	return endpoints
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

func formatUDPServerCandidates(server *voicev3.VoiceRTCServerDiagnostics) string {
	if len(server.UDPEndpoints) == 0 {
		return "unknown"
	}
	candidates := make([]string, 0, len(server.UDPEndpoints))
	for _, e := range server.UDPEndpoints {
		candidates = append(candidates, net.JoinHostPort(e.Host, strconv.Itoa(e.Port)))
	}
	return strings.Join(candidates, ", ")
}

func classifyVoiceRTCConnectivity(server *voicev3.VoiceRTCServerDiagnostics, client *voicev3.VoiceRTCClientDiagnostics) (voicev3.VoiceRTCConnectivityIssue, voicev3.VoiceRTCConnectivitySide, string) {
	if !server.SessionFound {
		return voicev3.VoiceRTCConnectivityIssueServerSessionMissing,
			voicev3.VoiceRTCConnectivitySideServer,
			"session missing"
	}
	serverICE := strings.ToLower(string(server.ICEConnectionState))
	clientICE := strings.ToLower(string(client.ICEConnectionState))
	clientConn := strings.ToLower(string(client.ConnectionState))
	if serverICE == "failed" || serverICE == "disconnected" || serverICE == "closed" {
		return voicev3.VoiceRTCConnectivityIssueServerICEFailed,
			voicev3.VoiceRTCConnectivitySideNetwork,
			"server ICE failed; UDP is not flowing"
	}
	if !server.DataChannelOpened {
		if clientICE == "failed" || clientICE == "disconnected" || clientICE == "closed" || clientConn == "failed" || clientConn == "closed" {
			return voicev3.VoiceRTCConnectivityIssueUDPUnreachable,
				voicev3.VoiceRTCConnectivitySideNetwork,
				"no ICE with UDP candidates " + formatUDPServerCandidates(server)
		}
		if clientICE == "connected" || clientICE == "completed" || clientConn == "connected" {
			return voicev3.VoiceRTCConnectivityIssueDataChannelNotOpen,
				voicev3.VoiceRTCConnectivitySideClient,
				"ICE connected, data channel closed"
		}
		return voicev3.VoiceRTCConnectivityIssueUDPUnreachable,
			voicev3.VoiceRTCConnectivitySideNetwork,
			"no data channel on UDP candidates " + formatUDPServerCandidates(server)
	}
	if !server.BackendConnected {
		return voicev3.VoiceRTCConnectivityIssueVoiceBackendConnecting,
			voicev3.VoiceRTCConnectivitySideServer,
			"backend not connected"
	}
	if !server.SessionReadySent {
		return voicev3.VoiceRTCConnectivityIssueVoiceBackendConnecting,
			voicev3.VoiceRTCConnectivitySideServer,
			"backend connected, no session.ready"
	}
	return voicev3.VoiceRTCConnectivityIssueSessionReadyNotDelivered,
		voicev3.VoiceRTCConnectivitySideClient,
		"session.ready not received"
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
func (s *session) audioRxLoop(ctx context.Context, track *webrtc.TrackRemote) {
	s.mu.Lock()
	backend := s.backend
	s.mu.Unlock()
	if ctx.Err() != nil || backend == nil {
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
	gate := newRealtimeAudioGate(rate, backend.microphoneAudioMode())
	forward := func(pcm []byte) error {
		if s.ignoreNextMicrophoneTurn.Load() && gate.silenceTurn(pcm) {
			s.ignoreNextMicrophoneTurn.Store(false)
		}
		return backend.acceptMicPCM(ctx, pcm)
	}
	clock := micAudioClock{rate: rate}
	silence := make([]byte, rate*2/50)
	// pcmBytes holds the S16LE form of one decoded packet.
	pcmBytes := make([]byte, maxFrameSamples*2)
	for ctx.Err() == nil {
		if err := track.SetReadDeadline(clock.deadline); err != nil {
			s.sendGatewayError(ctx, "microphone: "+err.Error())
			return
		}
		pkt, _, readErr := track.ReadRTP()
		s.mu.Lock()
		backend := s.backend
		s.mu.Unlock()
		if ctx.Err() != nil || backend == nil {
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
		} else {
			if !clock.newer(pkt.SequenceNumber) {
				continue
			}
			pcm, err = dec.Decode(pkt.Payload)
			if err != nil {
				s.log.DebugContext(ctx, "voicertc: opus decode failed", "session", s.id, "err", err)
				continue
			}
			gap = clock.receive(pkt.SequenceNumber, pkt.Timestamp, len(pcm), time.Now())
		}
		for gap > 0 {
			n := min(gap*2, len(silence))
			if err := forward(silence[:n]); err != nil {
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
		if err := forward(data); err != nil {
			s.log.WarnContext(ctx, "voicertc: audio→backend write failed", "session", s.id, "err", err)
			return
		}
	}
}

// generateSessionID creates a short random session identifier.
func generateSessionID() string {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		panic("crypto/rand failed: " + err.Error())
	}
	return hex.EncodeToString(b)
}
