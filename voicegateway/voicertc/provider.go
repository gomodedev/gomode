// Provider-agnostic realtime gateway adapter using genai sessions.

package voicertc

import (
	"context"
	"encoding/base64"
	"encoding/json/v2"
	"errors"
	"fmt"
	"log/slog"
	"maps"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	"github.com/maruel/genai"
	"github.com/maruel/genai/providers/alibaba"
	"github.com/maruel/genai/providers/gemini"
	"github.com/maruel/genai/providers/moss"
	"github.com/maruel/genai/providers/openaibase"
	"github.com/maruel/genai/providers/openairesponses"
	"github.com/maruel/genai/scoreboard"
)

// providerEndTimeout bounds the request that ends a provider session.
const providerEndTimeout = 5 * time.Second

// realtimeBridgeBackend retains gateway policy; genai owns provider transport.
type realtimeBridgeBackend struct {
	log      *slog.Logger
	provider string
	server   voicegateway.ModelServer
	model    string
	effort   genai.EffortLevel
	// peerMedia streams the client's audio to the provider over WebRTC; see
	// [voicegateway.RealtimeMediaProvider].
	peerMedia bool
}

func (b *realtimeBridgeBackend) Close() error { return nil }

// mediaRemote implements mediaConnector.
func (b *realtimeBridgeBackend) mediaRemote() voicev3.PeerRemote {
	if b.peerMedia {
		return voicev3.PeerRemoteProvider
	}
	return voicev3.PeerRemoteGateway
}

// checkPeer reports whether the provider accepts WebRTC peers for the model.
// It prepares a peer and closes it unanswered, which genai's
// [genai.Provider.PrepareRealtimePeer] guarantees leaves no provider session
// behind.
func (b *realtimeBridgeBackend) checkPeer(ctx context.Context) error {
	p, err := b.newProvider(ctx)
	if err != nil {
		return err
	}
	if !p.Capabilities().RealtimePeer {
		return errors.Join(fmt.Errorf("%s does not accept WebRTC peers", b.policy().name), p.Close())
	}
	peer, err := p.PrepareRealtimePeer(ctx)
	if err != nil {
		return errors.Join(fmt.Errorf("%s does not accept WebRTC peers for %s: %w", b.policy().name, b.model, err), p.Close())
	}
	return errors.Join(peer.Close(), p.Close())
}

// realtimeProvider is the gateway's policy for one genai realtime provider.
type realtimeProvider struct {
	// name labels the provider in owner-facing errors.
	name string
	// scope prefixes client-facing error messages.
	scope string
	// options returns the provider's session option. A nonempty Gemini handle
	// resumes that session on a new connection, which accepts the results of
	// the resumed calls.
	options func(handle string, resumed []genai.ToolCall) genai.RealtimeOption
}

// openAIRealtime drops the oldest items once the conversation outgrows the
// model's window. Trimming 20% at once, as OpenAI suggests for long sessions,
// keeps the cached prompt prefix valid across more turns.
// https://developers.openai.com/blog/realtime-api
var openAIRealtime = realtimeProvider{
	name:  "OpenAI Realtime",
	scope: "openai",
	options: func(string, []genai.ToolCall) genai.RealtimeOption {
		return &openairesponses.RealtimeOption{Truncation: &openaibase.Truncation{Strategy: openaibase.TruncationRetentionRatio, Ratio: 0.8}}
	},
}

// realtimeProviders maps genai provider names to their policy. Other
// providers use their genai name and no provider option.
var realtimeProviders = map[string]realtimeProvider{
	"alibaba": {name: "Alibaba Qwen", scope: "alibaba"},
	// Gemini resets each connection after about 10 minutes; resumption carries
	// the conversation to the next one.
	// https://ai.google.dev/gemini-api/docs/live-api/session-management
	"gemini": {
		name:  "Gemini Live",
		scope: "gemini",
		options: func(handle string, resumed []genai.ToolCall) genai.RealtimeOption {
			return &gemini.RealtimeOption{SessionResumption: true, ResumeHandle: handle, ResumeToolCalls: resumed}
		},
	},
	"moss":            {name: "MOSS-Live", scope: "moss"},
	"openai":          openAIRealtime,
	"openairesponses": openAIRealtime,
}

func (b *realtimeBridgeBackend) policy() realtimeProvider {
	if p, ok := realtimeProviders[b.provider]; ok {
		return p
	}
	return realtimeProvider{name: b.provider, scope: b.provider}
}

// voices lists the model's voices from genai's scoreboard. Each speaks every
// language the model does, so none carries a language: Gemini Live native
// audio "automatically choose[s] the appropriate language"
// (https://aistudio.google.com/docs/live-api/capabilities, "Change voice and
// language"), and OpenAI voices speak the language of the input text
// (https://developers.openai.com/api/docs/guides/text-to-speech, "Supported
// languages").
//
// The list marks no default: a session that names no voice sends none, so the
// provider's default speaks.
//
// TODO: when genai's scoreboard sets RealtimeFunctionality.CatalogVoices for
// the model, also offer the provider's catalog voices for each voice language,
// each carrying that language: for Gemini, (*gemini.Client).ListVoices with
// ListVoicesRequest{Type: prebuilt, LanguageCode: [the language]}, cached per
// language. Pass the chosen voice ID as RealtimeOptionAudio.Voice.
func (b *realtimeBridgeBackend) voices(ctx context.Context) ([]voicev3.Voice, error) {
	p, err := b.newProvider(ctx)
	if err != nil {
		return nil, err
	}
	f := realtimeScore(p, b.model)
	if err := p.Close(); err != nil {
		return nil, err
	}
	if f == nil {
		return nil, nil
	}
	voices := make([]voicev3.Voice, len(f.Voices))
	for i, name := range f.Voices {
		voices[i] = voicev3.Voice{Name: name}
	}
	return voices, nil
}

// realtimeScore returns the scoreboard's realtime functionality of model, or
// nil when the scoreboard does not measure it.
func realtimeScore(p genai.Provider, model string) *scoreboard.RealtimeFunctionality {
	score := p.Scoreboard()
	for i := range score.Realtime {
		if r := &score.Realtime[i]; r.Realtime != nil && slices.Contains(r.Models, model) {
			return r.Realtime
		}
	}
	return nil
}

func (b *realtimeBridgeBackend) newProvider(ctx context.Context) (genai.Provider, error) {
	cfg := voicegateway.ModelConfig{Provider: b.provider, Server: b.server, Model: b.model}
	return cfg.NewProvider(ctx)
}

// setupOptions returns the configured session options other than the
// provider policy's option.
func (b *realtimeBridgeBackend) setupOptions(msg *voicev3.SessionSetup) []genai.RealtimeOption {
	var opts []genai.RealtimeOption
	if msg.IncludeReasoning {
		opts = append(opts, genai.IncludeReasoning)
	}
	if b.effort != "" {
		opts = append(opts, b.effort)
	}
	return opts
}

func (b *realtimeBridgeBackend) connect(ctx context.Context, sessionID string, sink backendSink) (backendSession, error) {
	provider, err := b.newProvider(ctx)
	if err != nil {
		return nil, fmt.Errorf("create %s provider: %w", b.policy().name, err)
	}
	// close ends the provider session after ctx is done.
	life, cancel := context.WithCancel(context.WithoutCancel(ctx))
	return &realtimeBridgeSession{id: sessionID, backend: b, provider: provider, sink: sink, ctx: ctx, providerCtx: life, cancel: cancel, swapped: make(chan struct{}), policyOptions: b.policy().options}, nil
}

// realtimeBridgeSession defers connection until session.setup supplies policy.
// Each caller owns its Send.
//
// Gemini Live ends each connection after about 10 minutes and warns with
// GoAway first. The receive worker moves the conversation to a new connection
// with the latest resumption handle, without involving the client. It waits for
// a resumable point after GoAway, so idle sessions move without loss. A
// connection that ends before that point resumes from its latest handle; work
// after that handle is lost, so outstanding tool calls are cancelled and
// assistant speech ends. A connection that issued no handle ends the session,
// so a resume that fails immediately cannot loop. Sends wait while a
// replacement connects.
//
// A duplex session, such as OpenAI's GPT-Live, takes every microphone frame,
// silence included: its model paces itself on continuous input. A session
// without turn events streams output audio continuously, silence included, and
// never ends a turn; speech marks the assistant's speech boundaries in it.
type realtimeBridgeSession struct {
	usage    usageTracker
	id       string
	backend  *realtimeBridgeBackend
	provider genai.Provider
	sink     backendSink
	// ctx is the gateway session's: it bounds delivery to the client.
	ctx context.Context
	// providerCtx bounds the provider's connections, which outlive ctx so that
	// close can end the provider session over them; cancel ends it.
	providerCtx context.Context
	cancel      context.CancelFunc
	// setupOpts and setupMsg are immutable once setup publishes realtime.
	setupOpts []genai.RealtimeOption
	setupMsg  *voicev3.SessionSetup
	// policyOptions is the provider policy's option, nil once the provider
	// rejected it. Immutable once setup publishes realtime.
	policyOptions func(handle string, resumed []genai.ToolCall) genai.RealtimeOption
	// duplex and speech are immutable once setup publishes realtime; speech is
	// nil for a session that reports turn events or whose media a provider
	// peer carries.
	duplex    bool
	speech    *assistantSpeechGate
	workers   sync.WaitGroup
	closeOnce sync.Once
	closeErr  error
	mu        sync.Mutex
	realtime  genai.RealtimeSession
	// peer is the provider peer of a provider-media session once setup
	// prepared it; close releases it. peerSink is sink then. relay carries its
	// relayed data channels, nil until a plan has one; all three are immutable
	// once set. attaching reports that the first answer started attaching the
	// peer's control session; later answers renegotiate its media.
	peer        genai.RealtimePeer
	peerSink    providerPeerSink
	relay       *peerRelay
	attaching   bool
	configuring bool
	closed      bool
	// swapping holds sends until the receive worker publishes a replacement
	// connection or gives up; swapped is closed and renewed when it finishes.
	swapping bool
	swapped  chan struct{}
	// The receive worker owns playback state, transcript reconciliation and
	// connection resumption. resumeHandle is the latest handle the current
	// connection issued; resumable reports that no activity followed it.
	resumeHandle string
	resumable    bool
	goAway       bool
	// ended is the reason of the provider's session.closed, once received.
	ended             string
	assistantSpeaking bool
	// interrupted reports that a provider-media session sent interrupted and
	// the assistant produced no output since.
	interrupted      bool
	inputTranscript  realtimeTranscript
	outputTranscript realtimeTranscript
	tools            gatewayRealtimeTools
	sendMu           sync.Mutex
	audioMu          sync.Mutex
	audioGate        realtimeAudioGate
}

// send serializes every provider write so microphone chunks, user turns and
// tool results keep their gateway order.
func (s *realtimeBridgeSession) send(ctx context.Context, input genai.RealtimeInput) error {
	s.sendMu.Lock()
	defer s.sendMu.Unlock()
	return s.sendLocked(ctx, input)
}

func (s *realtimeBridgeSession) inputSampleRate() int {
	s.mu.Lock()
	rt := s.realtime
	s.mu.Unlock()
	if rt == nil {
		return 0
	}
	return rt.Info().InputFormat.SampleRate
}

func (*realtimeBridgeSession) microphoneAudioMode() realtimeAudioMode { return realtimeAudioServer }

// TODO: A send can still reach a connection the provider has closed before the
// receive worker observes the closure and starts resume; the send fails and the
// bridge ends the session. Fixing it needs a way to tell connection termination
// from input validation errors: genai's RealtimeSession exposes neither a Done
// channel nor a typed terminal error (github.com/maruel/genai realtime.go,
// internal/realtime/conn.go). With one, wait on swapped and retry once.
//
// Tool results that waited out a swap answer calls the replacement connection
// never issued; the resumed handle predates them. They are reported cancelled,
// unless the resume kept every one of them: abandonTurn passes those async calls
// to the replacement and cancels the others.
func (s *realtimeBridgeSession) sendLocked(ctx context.Context, input genai.RealtimeInput) error {
	for waited := false; ; waited = true {
		s.mu.Lock()
		rt := s.realtime
		closed := s.closed
		swapping := s.swapping
		swapped := s.swapped
		s.mu.Unlock()
		if closed || rt == nil {
			return errSessionClosed
		}
		if !swapping {
			if c, ok := input.(genai.RealtimeInputContent); ok && waited && len(c.ToolResults) != 0 {
				ids := make([]string, len(c.ToolResults))
				for i := range c.ToolResults {
					ids[i] = c.ToolResults[i].ID
				}
				if s.tools.anyCancelled(ids) {
					return &genai.RealtimeToolCallCancelledError{ToolCallIDs: ids}
				}
			}
			return rt.Send(ctx, input)
		}
		select {
		case <-swapped:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
}

func (s *realtimeBridgeSession) acceptClientMessage(ctx context.Context, data []byte) error {
	var env voicev3.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return fmt.Errorf("decode gateway message: %w", err)
	}
	if env.Kind == voicev3.MessageKindTurnCancel {
		return s.cancelTurn(ctx)
	}
	if env.Kind == voicev3.MessageKindSessionClose {
		s.end() //nolint:contextcheck // The session context owns work that outlives this call.
		return errSessionClosed
	}
	if env.Kind == voicev3.MessageKindSessionSetup {
		var setup voicev3.SessionSetup
		if err := decodeGatewayMessage(data, env.Kind, &setup); err != nil {
			return err
		}
		return s.setup(&setup) //nolint:contextcheck // The provider session outlives the gateway session's context.
	}
	if env.Kind == voicev3.MessageKindPeerData {
		// Relayed messages flow from the time the provider opens its channel,
		// before the control session attaches.
		return s.acceptPeerData(ctx, data)
	}
	s.mu.Lock()
	rt := s.realtime
	closed := s.closed
	s.mu.Unlock()
	if closed {
		return errSessionClosed
	}
	if rt == nil {
		return errors.New("session.setup is required before client messages")
	}
	var input genai.RealtimeInputContent
	switch env.Kind {
	case voicev3.MessageKindContextUpdate:
		var msg voicev3.ContextUpdate
		if err := decodeGatewayMessage(data, env.Kind, &msg); err != nil {
			return err
		}
		input = genai.RealtimeInputContent{Text: msg.Context.Text, Generate: msg.Generate}
	case voicev3.MessageKindUserMessage:
		var msg voicev3.UserMessage
		if err := decodeGatewayMessage(data, env.Kind, &msg); err != nil {
			return err
		}
		input = genai.RealtimeInputContent{Text: msg.Text, Generate: true}
	case voicev3.MessageKindToolResult:
		var msg voicev3.ToolResult
		if err := decodeGatewayMessage(data, env.Kind, &msg); err != nil {
			return err
		}
		result := string(msg.Result)
		if len(msg.Result) == 0 {
			result = "{}"
		}
		return s.tools.sendResult(ctx, s.send, genai.ToolCallResult{ID: msg.ID, Name: msg.Name, Result: result})
	default:
		return fmt.Errorf("unsupported gateway message kind %q", env.Kind)
	}
	return s.send(ctx, input)
}

// cancelTurn stops the reply of a provider-media session. The provider cancels
// it when it can, and its RealtimeEventInterrupted then reports the
// interruption. Otherwise the client is muted until the reply ends.
func (s *realtimeBridgeSession) cancelTurn(ctx context.Context) error {
	s.mu.Lock()
	rt, sink := s.realtime, s.peerSink
	s.mu.Unlock()
	if rt == nil || sink == nil {
		return nil
	}
	if rt.Info().Capabilities.CancelResponse {
		return s.send(ctx, genai.RealtimeCancel{})
	}
	return sink.mutePlayback(ctx)
}

// acceptPeerData hands a client's peer.data to the provider session through
// the relay. The control WebSocket's read limit bounds its size.
func (s *realtimeBridgeSession) acceptPeerData(ctx context.Context, data []byte) error {
	var msg voicev3.PeerData
	if err := decodeGatewayMessage(data, voicev3.MessageKindPeerData, &msg); err != nil {
		return err
	}
	s.mu.Lock()
	relay := s.relay
	s.mu.Unlock()
	if relay == nil {
		return errors.New("peer.data without a relayed data channel")
	}
	payload := []byte(msg.Data)
	if msg.Binary {
		var err error
		if payload, err = base64.StdEncoding.DecodeString(msg.Data); err != nil {
			return fmt.Errorf("peer.data binary payload: %w", err)
		}
	}
	return relay.deliver(ctx, genai.RealtimeRelayMessage{Label: msg.Label, Data: payload})
}

// TODO: No test runs current clients against an older gateway. Gateways built before
// 7b9a6c8 reject an empty context.systemInstruction here ("session.setup
// context.systemInstruction is required"); clients stopped sending one when the shared
// policy moved into the gateway, and the Android app failed against a not-yet-redeployed
// host. The field is optional in the schema, so nothing flagged the break. Add a check
// that replays the setup and client messages produced by web/src/VoiceSession.ts and
// Android VoiceSession.kt against the gateway from the last published tag, or reject
// unknown or newly required semantics with an explicit version error.
func (s *realtimeBridgeSession) setup(msg *voicev3.SessionSetup) error {
	if err := validateNativeSpeech(msg); err != nil {
		return err
	}
	if err := applySessionPolicy(msg); err != nil {
		return err
	}
	tools, err := genaiTools(msg.Tools)
	if err != nil {
		return err
	}
	instruction := msg.Context.SystemInstruction
	if msg.Context.Text != "" {
		instruction += "\n" + msg.Context.Text
	}
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return errSessionClosed
	}
	if s.configuring || s.realtime != nil || s.peer != nil {
		s.mu.Unlock()
		return errors.New("session.setup already received")
	}
	s.configuring = true
	// Add while holding the state lock so close cannot start Wait before setup.
	s.workers.Add(1)
	s.mu.Unlock()
	defer s.workers.Done()
	// The session language goes to the provider's reply language setting as
	// well as to the policy's language line, which applySessionPolicy added to
	// the instruction and which is the only lever on providers without one.
	audio := &genai.RealtimeOptionAudio{Voice: msg.Voice.Name, OutputLanguage: msg.Voice.Language, OutputTranscription: true}
	// Input transcription is requested wherever genai's scoreboard measured
	// transcripts without their own usage; a separately billed transcription
	// model stays off. InputLanguage hints input transcription only, so it goes
	// with it.
	if f := realtimeScore(s.provider, s.backend.model); f != nil && f.InputTranscript != scoreboard.InputTranscriptNone && !f.InputTranscriptUsage {
		audio.InputTranscription, audio.InputLanguage = true, msg.Voice.Language
	}
	s.setupOpts = []genai.RealtimeOption{
		genai.RealtimeOptionInstructions(instruction),
		&genai.RealtimeOptionTools{Tools: tools},
		genai.Modalities{genai.ModalityAudio},
		genai.RealtimeTurnServer,
		audio,
	}
	s.setupMsg = msg
	// genai rejects a setting before connecting to a provider without it; each
	// retry drops one preference. A duplex model, where the model decides when
	// to speak, rejects a turn mode, and GPT-Live rejects OpenAI Realtime's
	// truncation.
	var rt genai.RealtimeSession
	var peer genai.RealtimePeer
	peerSink, ok := s.sink.(providerPeerSink)
	if s.backend.peerMedia && !ok {
		return errors.New("provider media requires a WebRTC control session")
	}
	open := func() (err error) {
		if s.backend.peerMedia {
			peer, err = s.prepare()
		} else {
			rt, err = s.dial("", nil)
		}
		return err
	}
	err = open()
retry:
	for err != nil {
		switch {
		case audio.OutputLanguage != "" && rejectsOption(err, "RealtimeOptionAudio.OutputLanguage"):
			audio.OutputLanguage = ""
		case audio.InputLanguage != "" && rejectsOption(err, "RealtimeOptionAudio.InputLanguage"):
			audio.InputLanguage = ""
		case slices.Contains(s.setupOpts, genai.RealtimeOption(genai.RealtimeTurnServer)) && rejectsOption(err, "RealtimeTurnDetection"):
			s.setupOpts = slices.DeleteFunc(s.setupOpts, func(o genai.RealtimeOption) bool { return o == genai.RealtimeTurnServer })
		case s.policyOptions != nil && (rejectsOption(err, "RealtimeOption.Truncation") || rejectsOption(err, "RealtimeOption.SessionResumption")):
			// GPT-Live rejects OpenAI Realtime's truncation, and a Gemini peer
			// renegotiates its media instead of resuming.
			s.policyOptions = nil
		default:
			break retry
		}
		err = open()
	}
	s.mu.Lock()
	s.configuring = false
	if err != nil {
		s.mu.Unlock()
		return fmt.Errorf("connect to %s: %w", s.backend.policy().name, err)
	}
	if peer != nil {
		if s.closed {
			s.mu.Unlock()
			return errors.Join(errSessionClosed, peer.Close())
		}
		s.peer, s.peerSink = peer, peerSink
		s.mu.Unlock()
		return s.planPeer(peer)
	}
	if s.closed {
		s.mu.Unlock()
		return errors.Join(errSessionClosed, s.endRealtime(rt))
	}
	info := rt.Info()
	s.duplex = info.TurnDetection == genai.RealtimeTurnDuplex
	if !info.Capabilities.TurnEvents {
		playback, ok := s.sink.(backendSpeechSink)
		if !ok {
			s.mu.Unlock()
			return errors.Join(errors.New("a session without turn events requires paced speech playback"), s.endRealtime(rt))
		}
		s.speech = &assistantSpeechGate{sink: playback}
	}
	s.realtime = rt
	s.audioGate = newRealtimeAudioGate(info.InputFormat.SampleRate, s.microphoneAudioMode())
	// Ready precedes receive delivery and cannot be emitted after close wins.
	s.sink.backendReady(s.ctx)
	s.workers.Go(func() { s.rxLoop(s.providerCtx, rt) })
	s.mu.Unlock()
	return nil
}

// options assembles the setup policy's options, resuming handle when
// nonempty.
func (s *realtimeBridgeSession) options(handle string, resumed []genai.ToolCall) []genai.RealtimeOption {
	opts := append(slices.Clip(s.setupOpts), s.backend.setupOptions(s.setupMsg)...)
	if s.policyOptions != nil {
		opts = append(opts, s.policyOptions(handle, resumed))
	}
	return opts
}

// prepare prepares the provider peer of a provider-media session with the
// setup policy.
func (s *realtimeBridgeSession) prepare() (genai.RealtimePeer, error) {
	return s.provider.PrepareRealtimePeer(s.providerCtx, s.options("", nil)...)
}

// planPeer asks the client to open a media peer to the provider: once setup
// prepared the peer, and again each time the provider moves the media to a
// new connection.
func (s *realtimeBridgeSession) planPeer(peer genai.RealtimePeer) error {
	p, err := peer.Plan(s.ctx)
	if err != nil {
		return fmt.Errorf("%s: %w", s.backend.policy().name, err)
	}
	plan := voicev3.PeerPlan{RelayOnly: p.RelayOnly}
	for _, srv := range p.ICEServers {
		plan.ICEServers = append(plan.ICEServers, voicev3.ICEServer{URLs: srv.URLs, Username: srv.Username, Credential: srv.Credential})
	}
	relayed := false
	for _, ch := range p.DataChannels {
		c := voicev3.PeerDataChannel{Label: ch.Label, Unordered: ch.Unordered, Relay: ch.Relay}
		if ch.NegotiatedID != nil {
			c.NegotiatedID = new(int(*ch.NegotiatedID))
		}
		if ch.MaxRetransmits != nil {
			c.MaxRetransmits = new(int(*ch.MaxRetransmits))
		}
		plan.DataChannels = append(plan.DataChannels, c)
		relayed = relayed || ch.Relay
	}
	s.mu.Lock()
	if relayed && s.relay == nil {
		s.relay = &peerRelay{sink: s.sink, in: make(chan genai.RealtimeRelayMessage, peerRelayBuffer)}
	}
	s.mu.Unlock()
	return s.peerSink.planProviderPeer(s.ctx, &plan)
}

// acceptPlayback implements providerPeerSession. It bypasses sendMu, which a
// send in progress holds. The receive worker reports a failed connection.
func (s *realtimeBridgeSession) acceptPlayback(ctx context.Context, r *voicev3.PeerPlayback) {
	s.mu.Lock()
	rt := s.realtime
	s.mu.Unlock()
	if rt == nil || !rt.Info().Capabilities.PlaybackReports {
		return
	}
	if err := rt.Send(ctx, genai.RealtimePlayback{
		JitterBufferEmittedCount:       r.JitterBufferEmittedCount,
		RemovedSamplesForAcceleration:  r.RemovedSamplesForAcceleration,
		InsertedSamplesForDeceleration: r.InsertedSamplesForDeceleration,
		ConcealedSamples:               r.ConcealedSamples,
		TotalSamplesReceived:           r.TotalSamplesReceived,
	}); err != nil {
		s.backend.log.DebugContext(ctx, "voicertc: provider playback report failed", "session", s.id, "provider", s.backend.policy().scope, "err", err)
	}
}

// answerPeer implements providerPeerSession. It exchanges the client's offer
// for the provider's answer. The first answer attaches the control session
// in a worker so the answer reaches the client meanwhile: GPT-Live replays
// only the 3 s before the attach. session.ready follows the answer. A later
// answer renegotiates the media of the attached session.
func (s *realtimeBridgeSession) answerPeer(ctx context.Context, planID, offer string) error {
	s.mu.Lock()
	peer, sink := s.peer, s.peerSink
	s.mu.Unlock()
	if peer == nil {
		return errors.New("peer.offer before the provider peer is prepared")
	}
	answer, err := peer.Answer(ctx, offer)
	if err != nil {
		return fmt.Errorf("%s: %w", s.backend.policy().name, err)
	}
	sent := make(chan struct{})
	defer close(sent)
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return errSessionClosed
	}
	if !s.attaching {
		s.attaching = true
		// Add while holding the state lock so close cannot start Wait before it.
		s.workers.Go(func() { s.attach(peer, sent) }) //nolint:contextcheck // The provider session outlives the gateway session's context.
	}
	s.mu.Unlock()
	return sink.answerProviderPeer(ctx, planID, answer)
}

// attach opens the provider's control session of an answered peer, then, once
// sent closes, reports the backend ready and delivers its events.
func (s *realtimeBridgeSession) attach(peer genai.RealtimePeer, sent <-chan struct{}) {
	scope := s.backend.policy().scope
	// A nil *peerRelay must reach genai as a nil interface.
	var relay genai.RealtimeRelay
	ctx := s.providerCtx
	if s.relay != nil {
		relay = s.relay
		// The client carries this session's connection, which ends with it.
		ctx = s.ctx
	}
	rt, err := peer.Session(ctx, relay)
	if err != nil {
		if s.ctx.Err() == nil {
			s.backend.log.WarnContext(s.ctx, "voicertc: provider peer session failed", "session", s.id, "provider", scope, "err", err)
			s.sink.sendGatewayError(s.ctx, scope+": "+err.Error())
			s.sink.cancelSession()
		}
		return
	}
	select {
	case <-sent:
	case <-s.ctx.Done():
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		if err := rt.Close(); err != nil {
			s.backend.log.InfoContext(s.ctx, "voicertc: provider peer session close failed", "session", s.id, "provider", scope, "err", err)
		}
		return
	}
	s.duplex = rt.Info().TurnDetection == genai.RealtimeTurnDuplex
	s.realtime = rt
	s.sink.backendReady(s.ctx)
	s.workers.Go(func() { s.rxLoop(ctx, rt) })
}

// dial connects to the provider with the setup policy, resuming handle when
// nonempty.
func (s *realtimeBridgeSession) dial(handle string, resumed []genai.ToolCall) (genai.RealtimeSession, error) {
	rt, err := s.provider.ConnectRealtime(s.providerCtx, s.options(handle, resumed)...)
	if err != nil {
		return nil, err
	}
	if err := acceptGatewayRealtimeSession(rt); err != nil {
		return nil, err
	}
	return rt, nil
}

func (s *realtimeBridgeSession) acceptMicPCM(ctx context.Context, pcm []byte) error {
	s.audioMu.Lock()
	defer s.audioMu.Unlock()
	s.mu.Lock()
	rt := s.realtime
	s.mu.Unlock()
	if rt == nil {
		return nil
	}
	s.sendMu.Lock()
	defer s.sendMu.Unlock()
	if s.duplex {
		return s.sendLocked(ctx, genai.RealtimeInputContent{Audio: pcm})
	}
	commit := rt.Info().Capabilities.AudioCommit
	for chunk := range s.audioGate.push(pcm) {
		if err := s.sendLocked(ctx, genai.RealtimeInputContent{Audio: chunk.audio}); err != nil {
			return err
		}
		if chunk.end && commit {
			// Gemini maps Commit under server VAD to audioStreamEnd, allowing
			// a pause without disabling automatic activity detection. OpenAI
			// server VAD detects the quiet tail and requires no explicit commit.
			if err := s.sendLocked(ctx, genai.RealtimeInputContent{Commit: true}); err != nil {
				return err
			}
		}
	}
	return nil
}

// end ends the provider session while the gateway session still delivers, so
// the usage the provider reports last reaches the client.
func (s *realtimeBridgeSession) end() {
	if err := s.finish(); err != nil {
		s.backend.log.InfoContext(s.ctx, "voicertc: provider close failed", "session", s.id, "provider", s.backend.policy().scope, "err", err)
	}
}

// finish ends the published provider session.
func (s *realtimeBridgeSession) finish() error {
	s.mu.Lock()
	s.closed = true
	rt := s.realtime
	s.realtime = nil
	swapping := s.swapping
	s.mu.Unlock()
	if rt == nil {
		return nil
	}
	if swapping {
		// resume ends the replacement it is opening, the only way to end an
		// interaction whose connection was lost.
		stopped := make(chan struct{})
		go func() {
			s.workers.Wait()
			close(stopped)
		}()
		select {
		case <-stopped:
		case <-time.After(providerEndTimeout):
		}
	}
	return s.endRealtime(rt)
}

// endRealtime ends the provider session rt for good. While the receive worker
// runs, genai waits for it to deliver the final usage.
func (s *realtimeBridgeSession) endRealtime(rt genai.RealtimeSession) error {
	if g, ok := rt.(*gemini.LiveInteractionSession); ok {
		// Close only detaches from a resumable interaction.
		ctx, cancel := context.WithTimeout(s.providerCtx, providerEndTimeout)
		defer cancel()
		// Best effort: the connection may have failed, and an interaction
		// detached that way ends once Google times it out.
		_ = g.Complete(ctx)
	}
	return rt.Close()
}

// close ends the provider session, then its connections and workers.
func (s *realtimeBridgeSession) close() error {
	s.closeOnce.Do(func() {
		s.closeErr = s.finish()
		s.mu.Lock()
		peer := s.peer
		s.mu.Unlock()
		s.cancel()
		s.workers.Wait()
		if peer != nil {
			s.closeErr = errors.Join(s.closeErr, peer.Close())
		}
		s.closeErr = errors.Join(s.closeErr, s.provider.Close())
	})
	return s.closeErr
}

// isClosed reports whether the session closed its provider session.
func (s *realtimeBridgeSession) isClosed() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.closed
}

// rxLoop receives from rt and its replacements. ctx bounds rt's connection.
func (s *realtimeBridgeSession) rxLoop(ctx context.Context, rt genai.RealtimeSession) {
	for rt != nil {
		rt = s.receive(ctx, rt)
	}
}

// receive delivers one connection's events and returns its replacement, or
// nil when the session ends.
func (s *realtimeBridgeSession) receive(ctx context.Context, rt genai.RealtimeSession) genai.RealtimeSession {
	scope := s.backend.policy().scope
	for event, err := range rt.Receive(ctx) { //nolint:contextcheck // The provider session outlives the gateway session's context.
		if err != nil {
			if s.ctx.Err() != nil || s.isClosed() {
				return nil
			}
			if s.ended != "" {
				s.backend.log.InfoContext(s.ctx, "voicertc: provider closed the session", "session", s.id, "provider", scope, "reason", s.ended)
				s.sink.sendGatewayError(s.ctx, scope+": session closed: "+s.ended)
				s.sink.cancelSession()
				return nil
			}
			if s.resumeHandle == "" {
				s.backend.log.WarnContext(s.ctx, "voicertc: provider receive failed", "session", s.id, "provider", scope, "err", err)
				s.sink.sendGatewayError(s.ctx, scope+": "+err.Error())
				s.mu.Lock()
				peer := s.peer
				s.mu.Unlock()
				if peer != nil {
					// The client's audio lost its only control connection.
					s.sink.cancelSession()
				}
				return nil
			}
			s.backend.log.WarnContext(s.ctx, "voicertc: provider connection lost; resuming", "session", s.id, "provider", scope, "go_away", s.goAway, "lossless", s.resumable, "err", err)
			return s.resume(rt)
		}
		if err := s.handleEvent(&event); err != nil {
			if s.ctx.Err() != nil || s.isClosed() {
				return nil
			}
			s.backend.log.WarnContext(s.ctx, "voicertc: gateway delivery failed", "session", s.id, "provider", scope, "err", err)
			s.sink.sendGatewayError(s.ctx, "session: "+err.Error())
			s.sink.cancelSession()
			return nil
		}
		if s.goAway && s.resumable {
			s.backend.log.InfoContext(s.ctx, "voicertc: provider connection ending; resuming", "session", s.id, "provider", scope)
			return s.resume(rt)
		}
	}
	return nil
}

// resume replaces old with a connection resuming the latest handle. Work the
// handle does not cover is abandoned: tool calls are cancelled and assistant
// speech ends; see abandonTurn for the async calls a lossless resume keeps.
func (s *realtimeBridgeSession) resume(old genai.RealtimeSession) genai.RealtimeSession {
	scope := s.backend.policy().scope
	s.mu.Lock()
	s.swapping = true
	s.mu.Unlock()
	handle := s.resumeHandle
	lossless := s.resumable
	s.resumeHandle, s.resumable, s.goAway = "", false, false
	s.inputTranscript.text.Reset()
	s.outputTranscript.text.Reset()
	resumed, err := s.abandonTurn(lossless)
	if err != nil {
		s.publish(nil)
		s.backend.log.WarnContext(s.ctx, "voicertc: gateway delivery failed", "session", s.id, "provider", scope, "err", err)
		s.sink.sendGatewayError(s.ctx, "session: "+err.Error())
		s.sink.cancelSession()
		return nil
	}
	rt, err := s.dial(handle, resumed)
	if err != nil {
		s.publish(nil)
		if s.ctx.Err() == nil {
			s.backend.log.WarnContext(s.ctx, "voicertc: provider resume failed", "session", s.id, "provider", scope, "err", err)
			s.sink.sendGatewayError(s.ctx, scope+": resume: "+err.Error())
		}
		return nil
	}
	if !s.publish(rt) {
		// finish owns only the published connection.
		_ = s.endRealtime(rt)
		return nil
	}
	// TODO: Report the usage since the old connection's last update. Google
	// sends it after the interaction.disconnect that Close writes, but genai
	// drops the connection without reading it: up to 15 s of
	// gemini-live-duplex-1 per resume. Make genai's Close wait for it too, once
	// a probe shows how the server ends a disconnected WebSocket.
	if err := old.Close(); err != nil {
		s.backend.log.InfoContext(s.ctx, "voicertc: replaced provider connection close failed", "session", s.id, "provider", scope, "err", err)
	}
	return rt
}

// publish ends a swap and releases waiting sends. A nil rt keeps the current
// connection. It reports false when close won, leaving rt unpublished.
func (s *realtimeBridgeSession) publish(rt genai.RealtimeSession) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if rt != nil && !s.closed {
		s.realtime = rt
	}
	s.swapping = false
	close(s.swapped)
	s.swapped = make(chan struct{})
	return !s.closed
}

// abandonTurn ends assistant speech and cancels the tool calls the previous
// connection issued. It sends speech.ended, a tool.cancel for each call the
// client still runs, then interrupted when it discarded speech or a call.
//
// A [lossless] resume keeps the batches whose every call the client declared
// async, and returns those calls for [gemini.RealtimeOption.ResumeToolCalls]:
// the resumed connection accepts their late results as its own, so they keep
// running and send no tool.cancel. Gemini declares async tools NON_BLOCKING; a
// live probe in genai showed a resumed connection accepting the result of such a
// call issued before the resume. A sync call holds the previous connection's
// turn, which the resumed one cannot continue, and a lossy resume loses the turn
// that issued the calls, so both cancel as before.
func (s *realtimeBridgeSession) abandonTurn(lossless bool) ([]genai.ToolCall, error) {
	var out [][]byte
	spoke := s.assistantSpeaking
	if spoke {
		s.sink.clearAssistantAudio()
		s.assistantSpeaking = false
		out = append(out, mustGatewayServerMessage(&voicev3.SpeechEnded{Kind: voicev3.MessageKindSpeechEnded, Speaker: voicev3.SpeakerAssistant}))
	}
	var async []string
	if lossless {
		for i := range s.setupMsg.Tools {
			if s.setupMsg.Tools[i].Async {
				async = append(async, s.setupMsg.Tools[i].Name)
			}
		}
	}
	resumed, running, discarded, err := s.tools.abandon(async)
	if err != nil {
		return nil, err
	}
	out = appendToolCancels(out, running)
	if spoke || discarded {
		out = append(out, mustGatewayServerMessage(&voicev3.Interrupted{Kind: voicev3.MessageKindInterrupted, Message: "model connection replaced"}))
	}
	for _, msg := range out {
		if err := s.sink.sendGatewayMessage(s.ctx, msg); err != nil {
			return nil, err
		}
	}
	return resumed, nil
}

func (s *realtimeBridgeSession) handleEvent(event *genai.RealtimeEvent) error {
	var out [][]byte
	if event.Kind != genai.RealtimeEventProvider && event.Kind != genai.RealtimeEventUsage {
		s.resumable = false
	}
	switch event.Kind {
	case genai.RealtimeEventContentReasoning, genai.RealtimeEventContentText, genai.RealtimeEventContentToolCalls, genai.RealtimeEventTranscriptOutput:
		if s.interrupted {
			s.interrupted = false
			s.mu.Lock()
			sink := s.peerSink
			s.mu.Unlock()
			sink.expectPlayback()
		}
	default:
	}
	switch event.Kind {
	case genai.RealtimeEventUsage:
		// Unidentified reports retain session totals without guessing which
		// transcript entry owns them.
		return s.usage.report(s.ctx, s.sink, s.id, s.provider.Name(), s.provider.ModelID(), gatewayResponseID(s.id, event.ResponseID), event.Usage)
	case genai.RealtimeEventContentAudio:
		if s.speech != nil {
			s.speech.push(event.Content.Audio)
			break
		}
		s.sink.addAssistantPCM(event.Content.Audio)
		if !s.assistantSpeaking {
			s.assistantSpeaking = true
			out = append(out, mustGatewayServerMessage(&voicev3.SpeechStarted{Kind: voicev3.MessageKindSpeechStarted, Speaker: voicev3.SpeakerAssistant}))
		}
	case genai.RealtimeEventContentReasoning:
		if event.Content.Reasoning != "" {
			out = append(out, mustGatewayServerMessage(&voicev3.ReasoningDelta{Kind: voicev3.MessageKindReasoningDelta, Text: event.Content.Reasoning, ResponseID: gatewayResponseID(s.id, event.ResponseID)}))
		}
	case genai.RealtimeEventTranscriptInput, genai.RealtimeEventTranscriptOutput:
		speaker := voicev3.SpeakerUser
		responseID := ""
		transcript := &s.inputTranscript
		if event.Kind == genai.RealtimeEventTranscriptOutput {
			speaker = voicev3.SpeakerAssistant
			responseID = gatewayResponseID(s.id, event.ResponseID)
			transcript = &s.outputTranscript
		}
		// TODO: Each assistant output-transcript chunk is sent twice, as transcript.delta and as
		// assistant.text.delta with identical text, doubling assistant text on the data channel.
		// Check which clients consume each kind (web/src/VoiceSession.ts, Android VoiceSession.kt
		// and DeviceVoiceSession.kt). If one kind suffices for transcript display and
		// client-owned speech, retire the other in the next protocol version.
		text := transcript.consume(event)
		if text != "" {
			out = append(out, mustGatewayServerMessage(&voicev3.TranscriptDelta{Kind: voicev3.MessageKindTranscriptDelta, Speaker: speaker, Text: text, ResponseID: responseID}))
			if speaker == voicev3.SpeakerAssistant {
				out = append(out, mustGatewayServerMessage(&voicev3.AssistantTextDelta{Kind: voicev3.MessageKindAssistantTextDelta, Text: text, ResponseID: gatewayResponseID(s.id, event.ResponseID)}))
			}
		}
	case genai.RealtimeEventInputSpeechStart:
		// The provider's voice activity detection orders this before its reply,
		// unlike the input transcript; see voicev3.UserSpeechStarted. OpenAI sends
		// input_audio_buffer.speech_started under server VAD. Gemini Live sends
		// voiceActivity under its default automatic activity detection: genai
		// v0.11.5's recording providers/gemini/testdata/TestClient/Scoreboard/
		// gemini-3.8-live/Realtime-5.ndjson, whose setup leaves detection at its
		// default, receives ACTIVITY_START, inputTranscription, ACTIVITY_END,
		// then toolCall.
		out = append(out, mustGatewayServerMessage(&voicev3.UserSpeechStarted{Kind: voicev3.MessageKindUserSpeechStarted}))
	case genai.RealtimeEventInterrupted:
		s.mu.Lock()
		sink := s.peerSink
		s.mu.Unlock()
		if sink != nil {
			if err := sink.endPlayback(s.ctx); err != nil {
				return err
			}
			// The provider reports each reply whose audio it dropped: the client
			// needs one interruption for all of them.
			if s.interrupted {
				break
			}
			s.interrupted = true
		}
		s.sink.clearAssistantAudio()
		s.assistantSpeaking = false
		out = append(out, mustGatewayServerMessage(&voicev3.Interrupted{Kind: voicev3.MessageKindInterrupted}))
	case genai.RealtimeEventToolCallsCancelled:
		running, err := s.tools.cancel(event.Content.ToolCallIDs)
		if err != nil {
			return err
		}
		out = appendToolCancels(out, running)
	case genai.RealtimeEventProvider:
		switch e := event.ProviderEvent.(type) {
		case *gemini.GoAway:
			s.backend.log.InfoContext(s.ctx, "voicertc: provider connection ending", "session", s.id, "provider", s.backend.policy().scope, "time_left", e.TimeLeft)
			s.goAway = true
		case *alibaba.LiveDelegationCreated:
			// genai declines the task. The summary may repeat the user's words.
			s.backend.log.InfoContext(s.ctx, "voicertc: provider delegated a task", "session", s.id, "provider", s.backend.policy().scope, "delegation", e.ID)
			s.backend.log.DebugContext(s.ctx, "voicertc: delegated task", "session", s.id, "delegation", e.ID, "summary", e.Summary)
		case *alibaba.LiveSessionClosed:
			s.ended = e.Reason
		case *openairesponses.LiveSessionClosedMessage:
			s.ended = string(e.Reason)
		case *moss.SessionClosing:
			// MOSS offers to resume after its limit of 60 minutes, which genai
			// does not implement; sessionLifetime ends a session before that.
			s.ended = e.Reason
		case *gemini.Resumption:
			// An empty handle marks a point that cannot be resumed without loss;
			// the previous handle remains the fallback.
			s.resumable = e.Handle != ""
			if s.resumable {
				s.resumeHandle = e.Handle
			}
		}
	case genai.RealtimeEventContentToolCalls:
		calls := make([][]byte, 0, len(event.Content.ToolCalls))
		for i := range event.Content.ToolCalls {
			call := &event.Content.ToolCalls[i]
			args, err := toolArguments(call.Name, call.Arguments)
			if err != nil {
				return err
			}
			calls = append(calls, mustGatewayServerMessage(&voicev3.ToolCall{Kind: voicev3.MessageKindToolCall, ID: call.ID, Name: call.Name, Args: args}))
		}
		if err := s.tools.register(event.Content.ToolCalls); err != nil {
			return err
		}
		out = append(out, calls...)
	case genai.RealtimeEventPeerRenegotiate:
		s.mu.Lock()
		peer := s.peer
		s.mu.Unlock()
		s.backend.log.InfoContext(s.ctx, "voicertc: provider moves the media; sending a new plan", "session", s.id, "provider", s.backend.policy().scope)
		if err := s.planPeer(peer); err != nil {
			return err
		}
	case genai.RealtimeEventTurnDone:
		s.mu.Lock()
		peer := s.peer
		s.mu.Unlock()
		if peer != nil {
			// The client's playback reports frame the speech it hears.
			break
		}
		// TODO: For Gemini, schedule speech.ended after queued PCM drains through
		// RTP. TurnComplete only marks provider completion. Cover queued audio,
		// interruption races, and audible playback with mute-once.
		s.assistantSpeaking = false
		out = append(out, mustGatewayServerMessage(&voicev3.SpeechEnded{Kind: voicev3.MessageKindSpeechEnded, Speaker: voicev3.SpeakerAssistant}))
	case genai.RealtimeEventError:
		// genai reserves Error events for recoverable provider errors; terminal
		// failures arrive through Receive.
		if event.Error != nil {
			detail := event.Error.Message
			if detail == "" {
				detail = event.Error.Error()
			}
			s.sink.sendTurnError(s.ctx, s.backend.policy().scope+": "+detail)
		}
	default:
		// Generation completion has no gateway DTO and does not end playback.
	}
	for _, msg := range out {
		if err := s.sink.sendGatewayMessage(s.ctx, msg); err != nil {
			return err
		}
	}
	return nil
}

// peerRelayBuffer bounds the relayed client messages that wait for the
// provider session to read them, as while it attaches.
const peerRelayBuffer = 64

// peerRelay implements [genai.RealtimeRelay] over the session's control
// WebSocket with peer.data: Send writes to the client, and Read returns what
// the client's peer.data delivered. Delivery waits while the buffer is full,
// which holds back readControl and, through it, every later client message.
type peerRelay struct {
	sink backendSink
	in   chan genai.RealtimeRelayMessage
}

// Send implements [genai.RealtimeRelay]. The client writes msg as text, so
// it must be UTF-8.
func (r *peerRelay) Send(ctx context.Context, msg genai.RealtimeRelayMessage) error {
	if !utf8.Valid(msg.Data) {
		return fmt.Errorf("relayed message on %q is not UTF-8 text", msg.Label)
	}
	return r.sink.sendGatewayMessage(ctx, mustGatewayServerMessage(&voicev3.PeerData{Kind: voicev3.MessageKindPeerData, Label: msg.Label, Data: string(msg.Data)}))
}

// Read implements [genai.RealtimeRelay].
func (r *peerRelay) Read(ctx context.Context) (genai.RealtimeRelayMessage, error) {
	select {
	case msg := <-r.in:
		return msg, nil
	case <-ctx.Done():
		return genai.RealtimeRelayMessage{}, ctx.Err()
	}
}

// deliver queues msg, a message the client relayed, for Read.
func (r *peerRelay) deliver(ctx context.Context, msg genai.RealtimeRelayMessage) error {
	select {
	case r.in <- msg:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// appendToolCancels appends a tool.cancel for each call in ids.
func appendToolCancels(out [][]byte, ids []string) [][]byte {
	for _, id := range ids {
		out = append(out, mustGatewayServerMessage(&voicev3.ToolCancel{Kind: voicev3.MessageKindToolCancel, ID: id}))
	}
	return out
}

// gatewayRealtimeTools keeps host tool completions correlated after provider
// cancellation. Tombstones never evict: reusing a cancelled ID is ambiguous, so
// exceeding bounded history or reusing one ends the session instead.
type gatewayRealtimeTools struct {
	mu             sync.Mutex
	active         map[string]string
	sending        map[string]string
	cancelled      map[string]string
	cancelledBytes int
	batchByCall    map[string]string
	batches        map[string]*gatewayRealtimeBatch
	pending        map[string]genai.ToolCallResult
}

func (t *gatewayRealtimeTools) register(calls []genai.ToolCall) error {
	if len(calls) == 0 {
		return nil
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.active == nil {
		t.active = make(map[string]string)
	}
	if t.batchByCall == nil {
		t.batchByCall = make(map[string]string)
	}
	if t.batches == nil {
		t.batches = make(map[string]*gatewayRealtimeBatch)
	}
	seen := make(map[string]struct{}, len(calls))
	for i := range calls {
		call := &calls[i]
		if _, ok := seen[call.ID]; ok {
			return errors.New("realtime provider reused an active tool call ID")
		}
		seen[call.ID] = struct{}{}
		if _, ok := t.cancelled[call.ID]; ok {
			return errors.New("realtime provider reused a cancelled tool call ID")
		}
		if _, ok := t.active[call.ID]; ok {
			return errors.New("realtime provider reused an active tool call ID")
		}
		if _, ok := t.batchByCall[call.ID]; ok {
			return errors.New("realtime provider reused an active tool call ID")
		}
		if _, ok := t.sending[call.ID]; ok {
			return errors.New("realtime provider reused an active tool call ID")
		}
	}
	batchID := calls[0].ID
	batch := &gatewayRealtimeBatch{order: make([]string, len(calls)), remaining: len(calls)}
	for i := range calls {
		call := &calls[i]
		t.active[call.ID] = call.Name
		t.batchByCall[call.ID] = batchID
		batch.order[i] = call.ID
	}
	t.batches[batchID] = batch
	return nil
}

// cancel tombstones ids and returns the calls whose results the client still
// owes, in batch order.
func (t *gatewayRealtimeTools) cancel(ids []string) ([]string, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.cancelLocked(ids)
}

// abandon keeps each outstanding batch whose every call names a tool in async,
// returning its calls in batch order, and cancels every other outstanding call.
// It returns the cancelled calls whose results the client still owes, and
// reports whether it cancelled any call.
func (t *gatewayRealtimeTools) abandon(async []string) (resumed []genai.ToolCall, running []string, discarded bool, err error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	kept := map[string]struct{}{}
	for _, batchID := range slices.Sorted(maps.Keys(t.batches)) {
		order := t.batches[batchID].order
		calls := make([]genai.ToolCall, 0, len(order))
		for _, id := range order {
			if name := t.nameLocked(id); slices.Contains(async, name) {
				calls = append(calls, genai.ToolCall{ID: id, Name: name})
			}
		}
		if len(calls) != len(order) {
			continue
		}
		resumed = append(resumed, calls...)
		for _, id := range order {
			kept[id] = struct{}{}
		}
	}
	var ids []string
	for _, m := range []map[string]string{t.active, t.sending} {
		for _, id := range slices.Sorted(maps.Keys(m)) {
			if _, ok := kept[id]; !ok {
				ids = append(ids, id)
			}
		}
	}
	for _, id := range slices.Sorted(maps.Keys(t.pending)) {
		if _, ok := kept[id]; !ok {
			ids = append(ids, id)
		}
	}
	if len(ids) == 0 {
		return resumed, nil, false, nil
	}
	running, err = t.cancelLocked(ids)
	return resumed, running, true, err
}

// anyCancelled reports whether a call in ids was cancelled.
func (t *gatewayRealtimeTools) anyCancelled(ids []string) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return slices.ContainsFunc(ids, func(id string) bool {
		_, ok := t.cancelled[id]
		return ok
	})
}

// nameLocked is the tool name of outstanding call id, or "" when none is.
func (t *gatewayRealtimeTools) nameLocked(id string) string {
	if name, ok := t.active[id]; ok {
		return name
	}
	if name, ok := t.sending[id]; ok {
		return name
	}
	return t.pending[id].Name
}

// cancelLocked tombstones ids and their batch siblings, and returns the active
// ones: calls whose results the client has not sent.
func (t *gatewayRealtimeTools) cancelLocked(ids []string) ([]string, error) {
	// A cancelled call invalidates its whole provider response batch. Late
	// results must not be sent for any sibling call.
	cancelIDs := make([]string, 0, len(ids))
	seen := make(map[string]struct{}, len(ids))
	add := func(id string) {
		if _, ok := seen[id]; !ok {
			seen[id] = struct{}{}
			cancelIDs = append(cancelIDs, id)
		}
	}
	var affected []string
	for _, id := range ids {
		batchID, ok := t.batchByCall[id]
		if !ok {
			add(id)
			continue
		}
		batch, ok := t.batches[batchID]
		if !ok {
			add(id)
			continue
		}
		affected = append(affected, batchID)
		for _, callID := range batch.order {
			add(callID)
		}
	}
	names := make(map[string]string, len(cancelIDs))
	var running []string
	size := t.cancelledBytes
	for _, id := range cancelIDs {
		if name, ok := t.active[id]; ok {
			names[id] = name
			running = append(running, id)
			size += len(id) + len(name)
			continue
		}
		if name, ok := t.sending[id]; ok {
			names[id] = name
			size += len(id) + len(name)
			continue
		}
		if result, ok := t.pending[id]; ok {
			names[id] = result.Name
			size += len(id) + len(result.Name)
		}
	}
	if len(t.cancelled)+len(names) > 1024 || size > 64*1024 {
		return nil, errors.New("realtime cancelled tool history is full; start a new voice session")
	}
	if t.cancelled == nil {
		t.cancelled = make(map[string]string)
	}
	for _, batchID := range affected {
		delete(t.batches, batchID)
	}
	for id, name := range names {
		t.cancelled[id] = name
		delete(t.active, id)
		delete(t.sending, id)
		delete(t.pending, id)
		delete(t.batchByCall, id)
	}
	t.cancelledBytes = size
	return running, nil
}

func (t *gatewayRealtimeTools) sendResult(ctx context.Context, send func(context.Context, genai.RealtimeInput) error, result genai.ToolCallResult) error {
	t.mu.Lock()
	if name, ok := t.cancelled[result.ID]; ok {
		t.mu.Unlock()
		if name != result.Name {
			return errors.New("tool result does not match cancelled call name")
		}
		return nil
	}
	name, ok := t.active[result.ID]
	if !ok || name != result.Name {
		t.mu.Unlock()
		return errors.New("tool result does not match a pending call")
	}
	delete(t.active, result.ID)
	// register files every active call under its batch.
	batchID := t.batchByCall[result.ID]
	batch := t.batches[batchID]
	if t.pending == nil {
		t.pending = make(map[string]genai.ToolCallResult)
	}
	t.pending[result.ID] = result
	batch.remaining--
	if batch.remaining > 0 {
		t.mu.Unlock()
		return nil
	}
	results := make([]genai.ToolCallResult, 0, len(batch.order))
	names := make(map[string]string, len(batch.order))
	for _, callID := range batch.order {
		r, ok := t.pending[callID]
		if !ok {
			t.mu.Unlock()
			return errors.New("tool result batch became incomplete")
		}
		results = append(results, r)
		names[callID] = r.Name
	}
	if t.sending == nil {
		t.sending = make(map[string]string)
	}
	maps.Copy(t.sending, names)
	t.mu.Unlock()
	err := send(ctx, genai.RealtimeInputContent{ToolResults: results})
	return t.finishSend(batch.order, names, batchID, err)
}

func (t *gatewayRealtimeTools) finishSend(ids []string, names map[string]string, batchID string, err error) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	if cancelled, ok := errors.AsType[*genai.RealtimeToolCallCancelledError](err); ok {
		// A rejected batch is not retried. Tombstone every call it contained,
		// including calls the provider did not list explicitly.
		// The client sent all of them, so none needs a tool.cancel.
		cancelledIDs := append(append([]string(nil), cancelled.ToolCallIDs...), ids...)
		_, err = t.cancelLocked(cancelledIDs)
		for _, id := range ids {
			delete(t.sending, id)
		}
		return err
	}
	for _, id := range ids {
		delete(t.sending, id)
	}
	if err != nil {
		// Restore the batch so a retry sends every result again. Providers reject
		// individual results from a parallel batch.
		for _, id := range ids {
			if _, cancelled := t.cancelled[id]; !cancelled {
				t.active[id] = names[id]
			}
		}
		if batch, ok := t.batches[batchID]; ok {
			batch.remaining = len(batch.order)
			for _, id := range batch.order {
				delete(t.pending, id)
			}
		}
		return err
	}
	for _, id := range ids {
		delete(t.pending, id)
		delete(t.batchByCall, id)
	}
	delete(t.batches, batchID)
	return nil
}

// gatewayRealtimeBatch reports the calls from one provider response.
type gatewayRealtimeBatch struct {
	order     []string
	remaining int
}

// realtimeTranscript reconciles final snapshots with the gateway's delta-only
// protocol. Non-prefix corrections cannot retract previously displayed text;
// consume them without appending duplicates or ending the voice session.
type realtimeTranscript struct{ text strings.Builder }

func (t *realtimeTranscript) consume(event *genai.RealtimeEvent) string {
	if event.Content.Final {
		previous := t.text.String()
		t.text.Reset()
		if strings.HasPrefix(event.Content.Text, previous) {
			return event.Content.Text[len(previous):]
		}
		return ""
	}
	t.text.WriteString(event.Content.Text)
	return event.Content.Text
}

// assistantSpeechGate marks the assistant's speech in an output stream that
// carries silence and no turn events. It forwards speech and the pauses within
// it, and ends speech after [assistantSpeechTail] of quiet output; the RTP
// playback owner sends speech.started and speech.ended as that audio plays.
// The receive worker owns it.
//
// TODO: Calibrate quietRMS and assistantSpeechTail against GPT-Live output
// audio. genai's recordings mask audio, so record a gpt-live-1.2 gateway
// session's output PCM and compare the RMS of its silent frames with its
// quietest speech, and its pause lengths within a reply.
type assistantSpeechGate struct {
	sink backendSpeechSink
	// quiet holds the quiet output since the last speech, at most
	// assistantSpeechTail plus one chunk.
	quiet []byte
	open  bool
}

func (g *assistantSpeechGate) push(pcm []byte) {
	if frameRMS(pcm) > quietRMS {
		if len(g.quiet) != 0 {
			g.sink.addAssistantSpeechPCM(g.quiet)
			g.quiet = g.quiet[:0]
		}
		g.sink.addAssistantSpeechPCM(pcm)
		g.open = true
		return
	}
	if !g.open {
		return
	}
	g.quiet = append(g.quiet, pcm...)
	if len(g.quiet) >= assistantSpeechTail {
		g.quiet = g.quiet[:0]
		g.open = false
		g.sink.finishAssistantSpeech()
	}
}

// assistantSpeechTail is the quiet output that ends assistant speech, as
// mono PCM16LE bytes at the gateway's output rate: one second.
const assistantSpeechTail = backendOutputSampleRate * 2
