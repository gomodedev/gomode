// Local stack backend adapter: VAD, ASR, LLM, and TTS for half-duplex voice.

package voicertc

import (
	"context"
	"encoding/binary"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"iter"
	"log/slog"
	"math"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"

	"golang.org/x/sync/errgroup"
	"golang.org/x/text/language"
	"golang.org/x/text/language/display"

	"github.com/gomodedev/gomode/voicegateway"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
)

// Local stack tuning. These bound the placeholder VAD/segmentation and TTS
// pacing; real model adapters arrive in a later phase.
const (
	vadFrameMS           = 20
	vadRMSThreshold      = 500.0
	vadSilenceHangoverMS = 200
	vadMinSpeechMS       = 100
	// vadMaxUtteranceMS bounds a staged-audio utterance to 30 seconds.
	vadMaxUtteranceMS = 30_000
	// ttsChunkBytes is one 20ms frame of backend PCM output, fed to the sink.
	ttsChunkBytes = backendOutputFrameBytes
)

// languageChecker declares which session languages a speech stage's model
// accepts. session.setup rejects a session language that any selected stage
// rejects, with an *unsupportedLanguageError.
type languageChecker interface {
	checkLanguage(lang string) error
}

// anyLanguage accepts every session language at setup. The embedding
// adapter's comment says why: its model detects the language, or its provider
// rejects one when the stage connects with an *unsupportedLanguageError.
type anyLanguage struct{}

func (anyLanguage) checkLanguage(string) error { return nil }

// unsupportedLanguageError reports a session language a speech model cannot
// use. Its message reaches clients verbatim.
type unsupportedLanguageError struct {
	model    string
	language string
}

// newUnsupportedLanguageError rejects lang for model, named by its
// repository to keep the message short.
func newUnsupportedLanguageError(model, lang string) *unsupportedLanguageError {
	return &unsupportedLanguageError{model: modelRepository(model), language: lang}
}

func (e *unsupportedLanguageError) Error() string {
	return e.model + " does not support " + languageName(e.language)
}

// modelRepository returns the Hugging Face repository of an "Author/Repo/File"
// or "Author/Repo:Quant" model, the file name of an absolute local path, and
// any other model unchanged.
func modelRepository(model string) string {
	if filepath.IsAbs(model) {
		return filepath.Base(model)
	}
	if parts := strings.SplitN(model, "/", 3); len(parts) == 3 {
		return parts[0] + "/" + parts[1]
	}
	if repo, _, ok := strings.Cut(model, ":"); ok && strings.Count(repo, "/") == 1 {
		return repo
	}
	return model
}

// languageName is the English name of an ISO 639 language, such as "French".
func languageName(lang string) string {
	return display.English.Languages().Name(language.Make(lang))
}

// llmToolCall is a normalized tool invocation requested by the local LLM.
type llmToolCall struct {
	id   string
	name string
	args jsontext.Value
}

// llmReply is one completed generation: assistant text and its tool calls.
type llmReply struct {
	text      string
	toolCalls []llmToolCall
}

// llmFragment is one streamed LLM output fragment. Reasoning and text arrive in
// generated order; a fragment sets at most one of them.
type llmFragment struct {
	usage     *usageObservation
	text      string
	reasoning string
}

// llmStep is one streamed LLM generation.
//
// Callers must drain stream (including provider completion), then call finish
// exactly once. finish is a nonblocking history commit, serialized with events.
type llmStep struct {
	stream iter.Seq[llmFragment]
	finish func() (llmReply, error)
}

func newLLMStep(text []string, reply llmReply, err error) llmStep {
	fragments := make([]llmFragment, len(text))
	for i := range text {
		fragments[i] = llmFragment{text: text[i]}
	}
	return llmStep{
		stream: slices.Values(fragments),
		finish: func() (llmReply, error) {
			return reply, err
		},
	}
}

// llmConversation is a stateful conversation with the local LLM.
type llmConversation interface {
	user(ctx context.Context, text string) (llmStep, error)
	toolResult(ctx context.Context, id, name string, result jsontext.Value) (llmStep, error)
	addContext(text string)
	respond(ctx context.Context) (llmStep, error)
}

// llmAdapter builds conversations bound to a session's system instruction and tools.
type llmAdapter interface {
	newConversation(systemInstruction string, tools []voicev2.ToolDeclaration, includeReasoning bool) llmConversation
}

// ttsAdapter streams S16LE mono PCM at backendOutputSampleRate from text
// spoken in lang, the session's ISO 639 base language.
type ttsAdapter interface {
	languageChecker
	// sessionVoice returns the voice of a session in lang that requested a
	// voice name, empty for none. session.setup calls it after checkLanguage
	// accepted lang, and a rejection fails the setup.
	sessionVoice(lang, requested string) (string, error)
	// synthesize speaks text with a voice that sessionVoice returned.
	synthesize(ctx context.Context, lang, voice, text string) iter.Seq2[[]byte, error]
}

// noVoiceSelection is the voice of a synthesis stage that advertises no
// voices: it speaks with its configured voice and ignores a requested one.
type noVoiceSelection struct{}

func (noVoiceSelection) sessionVoice(string, string) (string, error) { return "", nil }

// localStackBackend acquires a session-pinned lazy runtime for every connection.
type localStackBackend struct {
	variants    []speechStackVariant
	defaults    voicev2.SpeechConfig
	composition *speechComposition
	// closed is protected by composition.pool.mu.
	closed bool
}

func (b *localStackBackend) Close() error {
	var dynamic []*lazyLocalStack
	if b.composition != nil {
		b.composition.pool.mu.Lock()
		b.closed = true
		for _, l := range b.composition.pool.entries {
			if l.owner == b {
				dynamic = append(dynamic, l)
			}
		}
		b.composition.pool.mu.Unlock()
	}
	var err error
	for _, l := range dynamic {
		err = errors.Join(err, l.close())
	}
	for _, v := range b.variants {
		err = errors.Join(err, v.lazy.close())
	}
	return err
}

func (b *localStackBackend) connect(ctx context.Context, sessionID string, sink backendSink) (backendSession, error) {
	if len(b.speechModes()) == 1 {
		return nil, errors.New("text-only choice does not support WebRTC audio")
	}
	return newNegotiatedStackSession(ctx, b, nil, sessionID, sink, false), nil
}

func (b *localStackBackend) speechModes() []voicev2.SpeechConfig {
	if b.composition == nil {
		out := make([]voicev2.SpeechConfig, 0, len(b.variants))
		for _, v := range b.variants {
			out = append(out, v.speech)
		}
		return out
	}
	var out []voicev2.SpeechConfig
	for _, input := range []voicev2.SpeechLocation{voicev2.SpeechLocationGateway, voicev2.SpeechLocationClient} {
		for _, output := range []voicev2.SpeechLocation{voicev2.SpeechLocationGateway, voicev2.SpeechLocationClient} {
			if input == voicev2.SpeechLocationGateway && len(b.composition.pool.recognition) == 0 {
				continue
			}
			if output == voicev2.SpeechLocationGateway && len(b.composition.pool.synthesis) == 0 {
				continue
			}
			out = append(out, voicev2.SpeechConfig{Input: input, Output: output})
		}
	}
	return out
}

// newTextSession creates a client-speech session that shares this backend's LLM.
func (b *localStackBackend) newTextSession(ctx context.Context, sessionID string, sink backendSink) backendSession {
	return newNegotiatedStackSession(ctx, b, nil, sessionID, sink, true)
}

func (b *localStackBackend) selectStages(speech voicev2.SpeechConfig, setup *voicev2.SessionSetup) (*lazyLocalStack, error) {
	c := b.composition
	cfg := voicegateway.PipelineConfig{LLM: c.llm, TextOnly: speech == clientSpeechConfig()}
	if setup.RecognitionModelID != "" && speech.Input != voicev2.SpeechLocationGateway {
		return nil, errors.New("recognitionModelID requires gateway recognition")
	}
	if setup.SynthesisModelID != "" && speech.Output != voicev2.SpeechLocationGateway {
		return nil, errors.New("synthesisModelID requires gateway synthesis")
	}
	if speech.Input == voicev2.SpeechLocationGateway {
		found := false
		for _, a := range c.pool.recognition {
			if setup.RecognitionModelID == "" || setup.RecognitionModelID == a.ID {
				cfg.ASR = a
				found = true
				break
			}
		}
		if !found {
			return nil, fmt.Errorf("recognition model %q is unavailable", setup.RecognitionModelID)
		}
	}
	if speech.Output == voicev2.SpeechLocationGateway {
		found := false
		for i := range c.pool.synthesis {
			if a := &c.pool.synthesis[i]; setup.SynthesisModelID == "" || setup.SynthesisModelID == a.ID {
				cfg.TTS = *a
				found = true
				break
			}
		}
		if !found {
			return nil, fmt.Errorf("synthesis model %q is unavailable", setup.SynthesisModelID)
		}
	}
	if cfg.TextOnly {
		return b.variants[0].lazy, nil
	}
	p := c.pool
	p.mu.Lock()
	defer p.mu.Unlock()
	if b.closed {
		return nil, errStackClosed
	}
	for _, l := range p.entries {
		if l.owner == b && *l.cfg.(*voicegateway.PipelineConfig) == cfg { //nolint:forcetypeassert // Entries a backend owns are its pipeline compositions.
			l.references++
			return l, nil
		}
	}
	l := &lazyLocalStack{pool: p, cfg: &cfg, log: p.log.With("provider", cfg.LLM.Provider, "model", cfg.LLM.Model), owner: b, references: 1}
	p.entries = append(p.entries, l)
	return l, nil
}

// localStackRuntime owns the loaded VAD→ASR→LLM→TTS adapters and their clients.
type localStackRuntime struct {
	log *slog.Logger
	// stagedAudio sends each energyVAD utterance to the conversation as audio,
	// with no recognition stage, for a staged llama.cpp realtime choice.
	stagedAudio bool
	liveASR     *liveASR
	llm         llmAdapter
	tts         ttsAdapter
	runtime     io.Closer
}

// localStackRuntimeForConfig builds gateway-side ASR, LLM, and TTS adapters.
// Only selected gateway stages are present in cfg. Client-owned stages are
// omitted before acquisition and never provision a speech model.
// External HTTP speech engines share no health or model readiness endpoint;
// provider-backed stages use their provider's health check. Operators must warm
// external speech models before latency-sensitive use, since the first request
// may otherwise load or download a model.
func localStackRuntimeForConfig(ctx context.Context, log *slog.Logger, cfg *voicegateway.PipelineConfig, launch serverLauncher) (*localStackRuntime, error) {
	models, err := localStackModelsForConfigWithStarter(ctx, log, cfg, launch)
	if err != nil {
		return nil, err
	}
	b := &localStackRuntime{
		log:     log,
		liveASR: models.liveASR,
		llm:     models.llm,
		tts:     models.tts,
		runtime: models.runtime,
	}
	return b, nil
}

func (b *localStackRuntime) Close() error {
	if b.runtime == nil {
		return nil
	}
	return b.runtime.Close()
}

func (b *localStackRuntime) connect(ctx context.Context, sessionID string, sink backendSink) (backendSession, error) {
	return b.newSession(ctx, sessionID, sink, false), nil
}

func (b *localStackRuntime) newSession(ctx context.Context, sessionID string, sink backendSink, clientOutput bool) *localStackSession {
	sessionCtx, cancel := context.WithCancel(ctx)
	turns, sessionCtx := errgroup.WithContext(sessionCtx)
	s := &localStackSession{
		log:           b.log,
		id:            sessionID,
		sink:          sink,
		baseCtx:       sessionCtx,
		sessionCancel: cancel,
		turns:         turns,
		liveASR:       b.liveASR,
		llm:           b.llm,
		tts:           b.tts,
		clientInput:   b.liveASR == nil && !b.stagedAudio,
		clientOutput:  clientOutput || b.tts == nil,
		stagedAudio:   b.stagedAudio,
		outstanding:   make(map[string]sessionToolCall),
		livePending:   make(map[string]*liveUtterance),
	}
	switch {
	case s.liveASR != nil:
		s.liveGate = newRealtimeAudioGate(s.liveASR.rate, s.microphoneAudioMode())
	case s.stagedAudio:
		s.vad = newEnergyVAD()
	}
	return s
}

// toolResultMsg carries a client tool result independently of a generation.
type toolResultMsg struct {
	id     string
	name   string
	result jsontext.Value
}

type sessionToolCall struct {
	name string
	conv llmConversation
}

// localStackSession owns one half-duplex voice session: queues, cancellation,
// and tool-call correlation are all local to the backend.
type localStackSession struct {
	log     *slog.Logger
	usage   usageTracker
	id      string
	sink    backendSink
	baseCtx context.Context //nolint:containedctx // session lifetime context for turn goroutines

	sessionCancel context.CancelFunc

	vad     *energyVAD
	liveASR *liveASR
	llm     llmAdapter
	tts     ttsAdapter
	// Client-owned stages have no gateway adapter and never receive media work.
	clientInput  bool
	clientOutput bool
	// micActive detects onset even after generation is idle while client playback continues.
	micActive   bool
	stagedAudio bool

	turns *errgroup.Group
	// events serializes admission, generation commits and tool dispatch, never streaming.
	events            sync.Mutex
	mu                sync.Mutex
	closed            bool
	conv              llmConversation
	turnCancel        context.CancelFunc
	turnCtx           context.Context //nolint:containedctx // active generation identity for speech state
	turnGeneration    int
	speaking          bool
	outstanding       map[string]sessionToolCall
	transcriptionTail <-chan struct{}
	livePending       map[string]*liveUtterance
	// liveRecognizing counts livePending utterances whose recognizer has not
	// returned; see liveASRMaxRecognizing.
	liveRecognizing int
	liveDraftID     string
	liveSequence    uint64
	// language is the session's ISO 639 base language, set once by session.setup
	// before conv. Every gateway speech stage receives it.
	language string
	// voice is the synthesis voice, set with language.
	voice string

	// Microphone framing and its current capture belong to the RTP owner.
	micMu       sync.Mutex
	liveGate    realtimeAudioGate
	liveCapture *liveUtterance
}

func (s *localStackSession) acceptClientMessage(ctx context.Context, data []byte) error {
	var env voicev2.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return fmt.Errorf("decode gateway message: %w", err)
	}
	switch env.Kind {
	case voicev2.MessageKindSessionSetup:
		var msg voicev2.SessionSetup
		if err := json.Unmarshal(data, &msg); err != nil {
			return fmt.Errorf("decode session.setup: %w", err)
		}
		if err := applySessionPolicy(&msg); err != nil {
			return err
		}
		if s.stagedAudio && msg.Voice.Name != "" {
			return errors.New("staged LFM3 audio does not support voice selection")
		}
		lang := baseLanguage(msg.Voice.Language)
		if err := s.checkLanguage(lang); err != nil {
			return err
		}
		var voice string
		if !s.clientOutput && s.tts != nil {
			var err error
			if voice, err = s.tts.sessionVoice(lang, msg.Voice.Name); err != nil {
				return err
			}
		}
		s.events.Lock()
		s.mu.Lock()
		if s.conv != nil || s.closed {
			s.mu.Unlock()
			s.events.Unlock()
			return errors.New("session is already configured or closed")
		}
		s.language = lang
		s.voice = voice
		s.conv = s.llm.newConversation(msg.Context.SystemInstruction, msg.Tools, msg.IncludeReasoning)
		if msg.Context.Text != "" {
			s.conv.addContext(msg.Context.Text)
		}
		s.mu.Unlock()
		s.events.Unlock()
		s.sink.backendReady(ctx)
		return nil
	case voicev2.MessageKindContextUpdate:
		var msg voicev2.ContextUpdate
		if err := json.Unmarshal(data, &msg); err != nil {
			return fmt.Errorf("decode context.update: %w", err)
		}
		s.events.Lock()
		s.mu.Lock()
		conv := s.conv
		s.mu.Unlock()
		if conv != nil && msg.Context.Text != "" {
			conv.addContext(msg.Context.Text)
			if msg.Generate {
				turnCtx, cancel := context.WithCancel(ctx)
				step, err := conv.respond(turnCtx)
				if err != nil {
					cancel()
					s.events.Unlock()
					return err
				}
				s.startAdmittedStep(turnCtx, conv, step, cancel, true)
			}
		}
		s.events.Unlock()
		return nil
	case voicev2.MessageKindUserMessage:
		var msg voicev2.UserMessage
		if err := json.Unmarshal(data, &msg); err != nil {
			return fmt.Errorf("decode user.message: %w", err)
		}
		s.startUserMessage(ctx, msg.Text)
		return nil
	case voicev2.MessageKindToolResult:
		var msg voicev2.ToolResult
		if err := json.Unmarshal(data, &msg); err != nil {
			return fmt.Errorf("decode tool.result: %w", err)
		}
		s.deliverToolResult(ctx, toolResultMsg{id: msg.ID, name: msg.Name, result: msg.Result})
		return nil
	case voicev2.MessageKindTurnCancel:
		s.cancelLiveTranscriptions()
		s.bargeIn(voicev2.InterruptSourceUser, "turn cancelled")
		return nil
	case voicev2.MessageKindSessionClose:
		return errSessionClosed
	default:
		return fmt.Errorf("unsupported gateway message kind %q", env.Kind)
	}
}

// checkLanguage applies the declarations of the stages this session runs.
func (s *localStackSession) checkLanguage(lang string) error {
	var stages []languageChecker
	if !s.clientInput && s.liveASR != nil {
		stages = append(stages, s.liveASR)
	}
	if !s.clientOutput && s.tts != nil {
		stages = append(stages, s.tts)
	}
	for _, stage := range stages {
		if err := stage.checkLanguage(lang); err != nil {
			return err
		}
	}
	return nil
}

// defaultInputSampleRate is the microphone rate where no model fixes one: the
// energy VAD with staged audio, whose WAV header carries the rate for
// llama.cpp to resample, and a live recognizer without a qualified
// transcription session rate, such as a batch engine, NeMo-Speech or Vosk, which all
// accept it. 16 kHz matches LFM3's audio encoder and keeps buffered utterances
// a third of their size at Opus's native 48 kHz.
const defaultInputSampleRate = 16000

// inputSampleRate is the recognizer's rate with live recognition, and
// defaultInputSampleRate with staged audio, where the LLM hears the energy
// VAD's utterances. Client recognition accepts no microphone audio, so it has
// no rate.
func (s *localStackSession) inputSampleRate() int {
	switch {
	case s.liveASR != nil:
		return s.liveASR.rate
	case s.stagedAudio:
		return defaultInputSampleRate
	default:
		return 0
	}
}

func (*localStackSession) microphoneAudioMode() realtimeAudioMode { return realtimeAudioManual }

func (s *localStackSession) acceptMicPCM(ctx context.Context, pcm []byte) error {
	if s.clientInput {
		return errors.New("microphone audio is not accepted with client recognition")
	}
	if s.liveASR != nil {
		return s.acceptLiveMicPCM(pcm) //nolint:contextcheck // Live utterances run under the session context, beyond this frame.
	}
	utterance, speechActive := s.vad.push(pcm)
	onset := speechActive && !s.micActive
	s.micActive = speechActive
	if onset {
		s.reportUserSpeech()
	}
	if (s.clientOutput && onset) || (speechActive && s.isSpeaking()) {
		// New user speech while the assistant is talking is a barge-in.
		s.bargeIn(voicev2.InterruptSourceUser, "")
	}
	if utterance != nil {
		s.startTurn(ctx, utterance)
	}
	return nil
}

func (s *localStackSession) close() error {
	s.events.Lock()
	s.mu.Lock()
	s.closed = true
	s.sessionCancel()
	if s.turnCancel != nil {
		s.turnCancel()
		s.turnCancel = nil
	}
	s.outstanding = nil
	s.mu.Unlock()
	s.events.Unlock()
	return s.turns.Wait()
}

// reportUserSpeech tells the client that user speech started, before the turn
// that the speech starts reports anything.
func (s *localStackSession) reportUserSpeech() {
	s.events.Lock()
	defer s.events.Unlock()
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed {
		s.emit(&voicev2.UserSpeechStarted{Kind: voicev2.MessageKindUserSpeechStarted})
	}
}

// reportTurnState sends state unless a newer turn superseded generation. It
// sends under the lock so a superseded turn cannot overwrite a newer state.
func (s *localStackSession) reportTurnState(generation int, state voicev2.TurnState) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed && s.turnGeneration == generation {
		s.emit(&voicev2.TurnStatus{Kind: voicev2.MessageKindTurnStatus, State: state})
	}
}

// finishTurn releases the turn and reports idle unless a newer turn started.
func (s *localStackSession) finishTurn(generation int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed && s.turnGeneration == generation {
		if s.turnCancel != nil {
			s.turnCancel()
		}
		s.turnCancel = nil
		if len(s.outstanding) != 0 {
			return
		}
		s.emit(&voicev2.TurnStatus{Kind: voicev2.MessageKindTurnStatus, State: voicev2.TurnStateIdle})
	}
}

func (s *localStackSession) startUserMessage(ctx context.Context, text string) {
	if text == "" {
		return
	}
	s.events.Lock()
	defer s.events.Unlock()
	s.mu.Lock()
	if s.closed || s.conv == nil {
		s.mu.Unlock()
		return
	}
	conv := s.conv
	s.mu.Unlock()
	// Admission is synchronous, before launching a goroutine: rapid utterances
	// cannot race their order or disappear when a later generation supersedes them.
	turnCtx, cancel := context.WithCancel(ctx)
	step, err := conv.user(turnCtx, text)
	if err != nil {
		cancel()
		s.reportTurnError("llm", err)
		return
	}
	s.startAdmittedStep(turnCtx, conv, step, cancel, true)
}

// startTurn sends a staged-audio utterance to the conversation.
func (s *localStackSession) startTurn(ctx context.Context, utterance []byte) {
	s.events.Lock()
	defer s.events.Unlock()
	s.mu.Lock()
	if s.closed || s.conv == nil {
		s.mu.Unlock()
		return
	}
	conv := s.conv.(*genaiConversation) //nolint:forcetypeassert // Staged audio runs only on genaiLLMAdapter, whose conversations are *genaiConversation.
	s.mu.Unlock()
	turnCtx, cancel := context.WithCancel(ctx)
	step, err := conv.userAudio(turnCtx, utterance, s.inputSampleRate())
	if err != nil {
		cancel()
		s.reportTurnError("audio", err)
		return
	}
	s.startAdmittedStep(turnCtx, conv, step, cancel, true)
}

func (s *localStackSession) startAdmittedStep(ctx context.Context, conv llmConversation, step llmStep, cancel context.CancelFunc, reportThinking bool) {
	s.mu.Lock()
	if s.turnCancel != nil {
		s.turnCancel()
	}
	s.turnCancel = cancel
	s.turnCtx = ctx
	s.speaking = false
	s.turnGeneration++
	generation := s.turnGeneration
	responseID := gatewayResponseID(s.id, fmt.Sprintf("local-%d", generation))
	ready := make(chan struct{})
	s.turns.Go(func() error {
		defer s.finishTurn(generation)
		<-ready
		if s.clientOutput {
			s.handleTextStep(ctx, conv, step, responseID)
		} else {
			s.handleLLMStep(ctx, conv, step, responseID)
		}
		return nil
	})
	s.mu.Unlock()
	if reportThinking {
		s.reportTurnState(generation, voicev2.TurnStateThinking)
	}
	close(ready)
}

// handleTextStep streams one LLM step as assistant text for a client-speech
// session. It performs the same tool round trip as handleLLMStep without local
// synthesis.
func (s *localStackSession) handleTextStep(ctx context.Context, conv llmConversation, step llmStep, responseID string) {
	streamed := false
	for fragment := range step.stream {
		if fragment.usage != nil {
			s.reportUsage(fragment.usage, responseID)
		}
		if ctx.Err() != nil {
			continue
		}
		if fragment.reasoning != "" {
			s.emit(&voicev2.ReasoningDelta{Kind: voicev2.MessageKindReasoningDelta, Text: fragment.reasoning, ResponseID: responseID})
		}
		if fragment.text != "" {
			streamed = true
			s.emit(&voicev2.AssistantTextDelta{Kind: voicev2.MessageKindAssistantTextDelta, Text: fragment.text, ResponseID: responseID})
		}
	}
	reply, err := s.finishStep(ctx, conv, step)
	if err != nil {
		s.warnTurn(ctx, "llm", err)
		return
	}
	if ctx.Err() == nil && !streamed && reply.text != "" {
		s.emit(&voicev2.AssistantTextDelta{Kind: voicev2.MessageKindAssistantTextDelta, Text: reply.text, ResponseID: responseID})
	}
}

func (s *localStackSession) handleLLMStep(ctx context.Context, conv llmConversation, step llmStep, responseID string) {
	if s.stagedAudio {
		// The same model slot serves chat and TTS. Drain and release generation
		// before synthesis, and speak only a final answer without tool calls.
		for output := range step.stream {
			if output.usage != nil {
				s.reportUsage(output.usage, responseID)
			}
			if ctx.Err() == nil && output.reasoning != "" {
				s.emit(&voicev2.ReasoningDelta{Kind: voicev2.MessageKindReasoningDelta, Text: output.reasoning, ResponseID: responseID})
			}
		}
		reply, err := s.finishStep(ctx, conv, step)
		if err != nil {
			s.warnTurn(ctx, "llm", err)
			return
		}
		if len(reply.toolCalls) == 0 && ctx.Err() == nil {
			s.speak(ctx, reply.text, responseID)
		}
		return
	}
	speech := s.startSpeechQueue(ctx, responseID)
	defer speech.close()
	if _, err := s.forwardLLMText(ctx, conv, speech, step, responseID); err != nil {
		s.warnTurn(ctx, "llm", err)
	}
}

// finishStep commits and dispatches atomically with respect to newer events.
// Once dispatched, tools belong to the session, not the cancelled turn.
func (s *localStackSession) finishStep(ctx context.Context, conv llmConversation, step llmStep) (llmReply, error) {
	s.events.Lock()
	defer s.events.Unlock()
	reply, err := step.finish()
	if err != nil {
		return llmReply{}, err
	}
	if ctx.Err() != nil {
		return llmReply{}, ctx.Err()
	}
	for _, call := range reply.toolCalls {
		s.mu.Lock()
		s.outstanding[call.id] = sessionToolCall{name: call.name, conv: conv}
		s.mu.Unlock()
		s.emit(&voicev2.ToolCall{Kind: voicev2.MessageKindToolCall, ID: call.id, Name: call.name, Args: call.args})
	}
	return reply, nil
}

func (s *localStackSession) forwardLLMText(ctx context.Context, conv llmConversation, speech *assistantSpeechQueue, step llmStep, responseID string) (llmReply, error) {
	fragmenter := newSentenceFragmenter(defaultSentenceFragmentMaxRunes)
	sending := true
	streamed := false
	sendFragment := func(fragment string) {
		if !sending || fragment == "" {
			return
		}
		if !speech.send(ctx, fragment) {
			sending = false
			return
		}
		streamed = true
	}
	for output := range step.stream {
		if output.usage != nil {
			s.reportUsage(output.usage, responseID)
		}
		if output.reasoning != "" && ctx.Err() == nil {
			s.emit(&voicev2.ReasoningDelta{Kind: voicev2.MessageKindReasoningDelta, Text: output.reasoning, ResponseID: responseID})
		}
		for _, fragment := range fragmenter.push(output.text) {
			sendFragment(fragment)
		}
	}
	for _, fragment := range fragmenter.flush() {
		sendFragment(fragment)
	}
	if ctx.Err() == nil {
		speech.flush(ctx)
	}
	reply, err := s.finishStep(ctx, conv, step)
	if err != nil {
		return llmReply{}, err
	}
	if !streamed && reply.text != "" {
		fallback := newSentenceFragmenter(defaultSentenceFragmentMaxRunes)
		for _, fragment := range append(fallback.push(reply.text), fallback.flush()...) {
			sendFragment(fragment)
		}
	}
	return reply, nil
}

func (s *localStackSession) speak(ctx context.Context, text, responseID string) {
	if text == "" {
		return
	}
	fragmenter := newSentenceFragmenter(defaultSentenceFragmentMaxRunes)
	fragments := append(fragmenter.push(text), fragmenter.flush()...)
	s.speakFragments(ctx, ctx, slices.Values(fragments), responseID)
}

func (s *localStackSession) startSpeechQueue(ctx context.Context, responseID string) *assistantSpeechQueue {
	workers, workerCtx := errgroup.WithContext(ctx)
	q := &assistantSpeechQueue{
		items:   make(chan assistantSpeechQueueItem, 4),
		done:    make(chan struct{}),
		workers: workers,
	}
	q.workers.Go(func() error {
		s.speakFragments(workerCtx, ctx, queuedTextFragments(q.items), responseID)
		close(q.done)
		return nil
	})
	return q
}

func (s *localStackSession) speakFragments(ctx, turnCtx context.Context, fragments iter.Seq[string], responseID string) {
	var started bool
	var audioStartedAt time.Time
	var audioBytes int
	defer func() {
		if started {
			s.setSpeaking(turnCtx, false)
		}
	}()

	s.mu.Lock()
	lang, voice := s.language, s.voice
	s.mu.Unlock()
	fragmentIndex := 0
	for text := range fragments {
		if text == "" {
			continue
		}
		fragmentIndex++
		ttsStart := time.Now()
		textEmitted := false
		for pcm, err := range s.tts.synthesize(ctx, lang, voice, text) {
			if err != nil {
				if ctx.Err() == nil {
					s.warnTurn(ctx, "tts", err)
					if started {
						s.emit(&voicev2.SpeechEnded{Kind: voicev2.MessageKindSpeechEnded, Speaker: voicev2.SpeakerAssistant})
					}
				}
				return
			}
			if len(pcm) == 0 {
				continue
			}
			if ctx.Err() != nil {
				return
			}
			if !textEmitted {
				s.log.InfoContext(ctx, "voicertc: local stack tts first audio", "session", s.id, "fragment", fragmentIndex, "latency", time.Since(ttsStart), "chars", len([]rune(text)))
				if !started {
					started = true
					audioStartedAt = time.Now()
					s.setSpeaking(turnCtx, true)
					s.emit(&voicev2.SpeechStarted{Kind: voicev2.MessageKindSpeechStarted, Speaker: voicev2.SpeakerAssistant})
				}
				s.emit(&voicev2.TranscriptDelta{Kind: voicev2.MessageKindTranscriptDelta, Speaker: voicev2.SpeakerAssistant, Text: text, ResponseID: responseID})
				s.emit(&voicev2.AssistantTextDelta{Kind: voicev2.MessageKindAssistantTextDelta, Text: text, ResponseID: responseID})
				textEmitted = true
			}
			for off := 0; off < len(pcm); off += ttsChunkBytes {
				if ctx.Err() != nil {
					return
				}
				end := min(off+ttsChunkBytes, len(pcm))
				// TODO: Bound how far local TTS can queue PCM ahead of RTP
				// playback and let interruption cancel a blocked enqueue.
				s.sink.addAssistantPCM(pcm[off:end])
				audioBytes += end - off
			}
		}
	}
	if !started {
		return
	}
	// Hold the speaking state until queued audio should have drained, so
	// barge-in remains meaningful while the bridge sends RTP at realtime.
	audioDur := time.Duration(audioBytes/2) * time.Second / time.Duration(backendOutputSampleRate)
	remaining := audioDur - time.Since(audioStartedAt)
	if !sleepCtx(ctx, remaining) {
		return
	}
	s.emit(&voicev2.SpeechEnded{Kind: voicev2.MessageKindSpeechEnded, Speaker: voicev2.SpeakerAssistant})
}

func queuedTextFragments(ch <-chan assistantSpeechQueueItem) iter.Seq[string] {
	return func(yield func(string) bool) {
		for item := range ch {
			if item.text != "" && !yield(item.text) {
				return
			}
			if item.processed != nil {
				close(item.processed)
			}
		}
	}
}

func (s *localStackSession) bargeIn(source voicev2.InterruptSource, message string) {
	s.events.Lock()
	defer s.events.Unlock()
	s.mu.Lock()
	cancel := s.turnCancel
	s.turnCancel = nil
	s.speaking = false
	if cancel != nil {
		cancel()
	}
	s.mu.Unlock()
	s.sink.clearAssistantAudio()
	s.emit(&voicev2.Interrupted{Kind: voicev2.MessageKindInterrupted, Source: source, Message: message})
}

// deliverToolResult validates session identity before admitting a result. Late
// completions survive interruption; duplicates and mismatches do not start work.
func (s *localStackSession) deliverToolResult(ctx context.Context, r toolResultMsg) {
	s.events.Lock()
	defer s.events.Unlock()
	s.mu.Lock()
	call, ok := s.outstanding[r.id]
	if s.closed {
		s.mu.Unlock()
		return
	}
	if !ok || call.name != r.name {
		s.mu.Unlock()
		s.sink.sendTurnError(s.baseCtx, "tool: unknown, duplicate or mismatched result") //nolint:contextcheck // turn goroutines run on the session lifetime context
		return
	}
	s.mu.Unlock()
	turnCtx, cancel := context.WithCancel(ctx)
	step, err := call.conv.toolResult(turnCtx, r.id, r.name, r.result)
	if err != nil {
		cancel()
		s.reportTurnError("llm", err)
		return
	}
	s.mu.Lock()
	delete(s.outstanding, r.id)
	s.mu.Unlock()
	s.startAdmittedStep(turnCtx, call.conv, step, cancel, false)
}

func (s *localStackSession) emit(msg any) {
	if err := s.sink.sendGatewayMessage(s.baseCtx, mustGatewayServerMessage(msg)); err != nil {
		s.sink.cancelSession()
	}
}

func (s *localStackSession) reportUsage(u *usageObservation, responseID string) {
	if err := s.usage.report(s.baseCtx, s.sink, s.id, u.provider, u.model, responseID, &u.counts); err != nil {
		s.sink.cancelSession()
	}
}

func (s *localStackSession) setSpeaking(ctx context.Context, v bool) {
	s.mu.Lock()
	if s.turnCtx == ctx {
		s.speaking = v
	}
	s.mu.Unlock()
}

func (s *localStackSession) isSpeaking() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.speaking
}

// warnTurn reports genuine turn failures to the client and keeps the session
// usable. The server log keeps the unmodified provider error. Serialize the
// cancellation check and delivery with turn replacement, so a superseded turn
// cannot disconnect a newer client turn.
func (s *localStackSession) warnTurn(ctx context.Context, stage string, err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ctx.Err() != nil {
		return
	}
	s.log.WarnContext(s.baseCtx, "voicertc: local stack turn failed", "session", s.id, "stage", stage, "err", err) //nolint:contextcheck // turn goroutines run on the session lifetime context
	s.reportTurnError(stage, err)
}

// reportTurnError sends a normalized, recoverable error for scope.
func (s *localStackSession) reportTurnError(scope string, err error) {
	message := scope
	if detail := turnErrorDetail(err); detail != "" {
		message += ": " + detail
	}
	s.sink.sendTurnError(s.baseCtx, message)
}

func (s *localStackSession) acceptLiveMicPCM(pcm []byte) error {
	s.micMu.Lock()
	defer s.micMu.Unlock()
	if s.liveCapture != nil && s.liveCapture.ctx.Err() != nil {
		s.liveCapture = nil
		s.liveGate.finish()
	}
	for chunk := range s.liveGate.push(pcm) {
		if chunk.start {
			if s.clientOutput || s.isSpeaking() {
				s.bargeIn(voicev2.InterruptSourceUser, "")
			}
			s.liveCapture = s.startLiveUtterance()
		}
		u := s.liveCapture
		if u == nil {
			continue
		}
		select {
		case u.audio <- liveASRAudio{pcm: append([]byte(nil), chunk.audio...), end: chunk.end}:
			if chunk.end {
				s.liveCapture = nil
			}
		default:
			u.cancel()
			s.clearLiveDraft(u.id)
			connected := u.connected.Load()
			s.log.WarnContext(s.baseCtx, "voicertc: live ASR queue full", "session", s.id, "utterance", u.id, "connected", connected, "age", time.Since(u.started))
			err := errors.New("speech recognition fell behind; please repeat")
			if !connected {
				err = errors.New("no speech recognizer became available; please repeat")
			}
			s.reportTurnError("asr", err)
			s.liveCapture = nil
			s.liveGate.finish()
			return nil
		}
	}
	return nil
}

func (s *localStackSession) startLiveUtterance() *liveUtterance {
	s.events.Lock()
	defer s.events.Unlock()
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed || s.conv == nil {
		return nil
	}
	if s.liveRecognizing >= liveASRMaxRecognizing {
		s.log.WarnContext(s.baseCtx, "voicertc: live ASR recognizers exhausted", "session", s.id, "recognizing", s.liveRecognizing, "pending", len(s.livePending))
		s.reportTurnError("asr", errors.New("speech recognition is busy with earlier utterances; please repeat"))
		return nil
	}
	if s.turnCancel != nil {
		s.turnCancel()
		s.turnCancel = nil
	}
	s.turnGeneration++
	generation := s.turnGeneration
	s.liveSequence++
	ctx, cancel := context.WithTimeout(s.baseCtx, time.Minute)
	u := &liveUtterance{id: s.id + "-asr-" + strconv.FormatUint(s.liveSequence, 10), ctx: ctx, cancel: cancel, started: time.Now(), audio: make(chan liveASRAudio, liveASRQueueFrames), previous: s.transcriptionTail, done: make(chan struct{})}
	s.transcriptionTail = u.done
	s.livePending[u.id] = u
	s.liveRecognizing++
	if s.liveDraftID != "" {
		s.emit(&voicev2.TranscriptDraft{Kind: voicev2.MessageKindTranscriptDraft, ID: s.liveDraftID})
	}
	s.liveDraftID = u.id
	s.emit(&voicev2.UserSpeechStarted{Kind: voicev2.MessageKindUserSpeechStarted})
	s.emit(&voicev2.TranscriptDraft{Kind: voicev2.MessageKindTranscriptDraft, ID: u.id})
	s.emit(&voicev2.TurnStatus{Kind: voicev2.MessageKindTurnStatus, State: voicev2.TurnStateIdle})
	lang := s.language
	s.turns.Go(func() error {
		defer s.finishTurn(generation)
		defer s.clearLiveDraft(u.id)
		defer func() {
			if errors.Is(u.ctx.Err(), context.DeadlineExceeded) && s.baseCtx.Err() == nil {
				s.reportTurnError("asr", errors.New("speech recognition timed out; please repeat"))
			}
			cancel()
			// Retirement carries the predecessor barrier even when this input
			// failed or was canceled. A successor cannot overtake an older turn.
			if u.previous != nil {
				select {
				case <-u.previous:
				case <-s.baseCtx.Done():
				}
			}
			close(u.done)
			s.mu.Lock()
			delete(s.livePending, u.id)
			s.mu.Unlock()
		}()
		text, err := s.liveASR.transcribe(s, u, lang)
		s.mu.Lock()
		s.liveRecognizing--
		s.mu.Unlock()
		if err != nil {
			s.clearLiveDraft(u.id)
			s.warnTurn(u.ctx, "asr", err)
			return nil
		}
		if u.previous != nil {
			select {
			case <-u.previous:
			case <-u.ctx.Done():
				return nil
			}
		}
		s.commitLiveUtterance(u, text)
		return nil
	})
	return u
}

func (s *localStackSession) publishLiveDraft(u *liveUtterance, text string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed && u.ctx.Err() == nil && s.liveDraftID == u.id {
		s.emit(&voicev2.TranscriptDraft{Kind: voicev2.MessageKindTranscriptDraft, ID: u.id, Text: text})
	}
}

func (s *localStackSession) sendLiveAudio(ctx context.Context, u *liveUtterance, send func(context.Context, []byte) error, finish func(context.Context) error) error {
	for {
		select {
		case chunk := <-u.audio:
			if len(chunk.pcm) == 0 || len(chunk.pcm)%2 != 0 || len(chunk.pcm) > s.liveASR.rate*2 {
				return errors.New("live speech requires 1..1000ms of aligned PCM16")
			}
			if err := send(ctx, chunk.pcm); err != nil {
				return err
			}
			if chunk.end {
				s.mu.Lock()
				if s.liveDraftID == u.id && u.ctx.Err() == nil {
					s.emit(&voicev2.TurnStatus{Kind: voicev2.MessageKindTurnStatus, State: voicev2.TurnStateTranscribing})
				}
				s.mu.Unlock()
				return finish(ctx)
			}
		case <-ctx.Done():
			return ctx.Err()
		}
	}
}

func (s *localStackSession) clearLiveDraft(id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed && s.liveDraftID == id {
		s.liveDraftID = ""
		s.emit(&voicev2.TranscriptDraft{Kind: voicev2.MessageKindTranscriptDraft, ID: id})
	}
}

func (s *localStackSession) cancelLiveTranscriptions() {
	s.events.Lock()
	defer s.events.Unlock()
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, u := range s.livePending {
		u.cancel()
	}
	if s.liveDraftID != "" {
		id := s.liveDraftID
		s.liveDraftID = ""
		s.emit(&voicev2.TranscriptDraft{Kind: voicev2.MessageKindTranscriptDraft, ID: id})
	}
}

func (s *localStackSession) commitLiveUtterance(u *liveUtterance, text string) {
	s.events.Lock()
	defer s.events.Unlock()
	s.mu.Lock()
	if s.closed || u.ctx.Err() != nil {
		s.mu.Unlock()
		return
	}
	if s.liveDraftID == u.id {
		s.liveDraftID = ""
	}
	newer := s.liveDraftID != ""
	conv := s.conv
	s.emit(&voicev2.TranscriptDelta{Kind: voicev2.MessageKindTranscriptDelta, Speaker: voicev2.SpeakerUser, Text: text, DraftID: u.id})
	s.mu.Unlock()
	if text == "" {
		return
	}
	ctx, cancel := context.WithCancel(s.baseCtx)
	step, err := conv.user(ctx, text)
	if err != nil {
		cancel()
		s.reportTurnError("llm", err)
		return
	}
	if newer {
		cancel()
	}
	s.startAdmittedStep(ctx, conv, step, cancel, !newer)
}

// turnErrorDetailMaxRunes bounds the provider detail sent to the client.
const turnErrorDetailMaxRunes = 200

// turnErrorDetail summarizes a provider error for the client. It normalizes
// whitespace, drops control characters, and truncates the result.
func turnErrorDetail(err error) string {
	text := strings.Map(func(r rune) rune {
		if unicode.IsControl(r) {
			return ' '
		}
		return r
	}, err.Error())
	text = strings.Join(strings.Fields(text), " ")
	if runes := []rune(text); len(runes) > turnErrorDetailMaxRunes {
		text = strings.TrimSpace(string(runes[:turnErrorDetailMaxRunes-1])) + "…"
	}
	return text
}

// sleepCtx sleeps for d, returning false if ctx is cancelled first.
func sleepCtx(ctx context.Context, d time.Duration) bool {
	if d <= 0 {
		return ctx.Err() == nil
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-t.C:
		return true
	case <-ctx.Done():
		return false
	}
}

// energyVAD is a simple RMS-energy voice activity detector with a silence
// hangover. It is a placeholder until a real VAD/segmentation model is wired in.
// It works at any PCM rate; only its frame and utterance sizes depend on it.
// An utterance beyond vadMaxUtteranceMS retains one excess frame so its
// consumer can reject overlong speech explicitly instead of accepting a
// truncated command.
type energyVAD struct {
	frameBytes        int
	maxUtteranceBytes int
	leftover          []byte
	utterance         []byte
	speaking          bool
	speechMS          int
	silenceMS         int
}

// newEnergyVAD returns a detector for S16LE mono PCM at defaultInputSampleRate.
func newEnergyVAD() *energyVAD {
	return &energyVAD{frameBytes: defaultInputSampleRate * 2 * vadFrameMS / 1000, maxUtteranceBytes: defaultInputSampleRate * 2 * vadMaxUtteranceMS / 1000}
}

// push consumes S16LE mono PCM at the detector's rate. It returns a completed
// utterance when end-of-speech is detected, and whether speech is active for
// barge-in detection.
func (v *energyVAD) push(pcm []byte) ([]byte, bool) {
	v.leftover = append(v.leftover, pcm...)
	for len(v.leftover) >= v.frameBytes {
		frame := v.leftover[:v.frameBytes]
		v.leftover = v.leftover[v.frameBytes:]
		if frameRMS(frame) > vadRMSThreshold {
			v.speaking = true
			v.speechMS += vadFrameMS
			v.silenceMS = 0
			if len(v.utterance) <= v.maxUtteranceBytes {
				v.utterance = append(v.utterance, frame...)
			}
			continue
		}
		if !v.speaking {
			continue // drop leading silence
		}
		v.silenceMS += vadFrameMS
		if len(v.utterance) <= v.maxUtteranceBytes {
			v.utterance = append(v.utterance, frame...)
		}
		if v.silenceMS >= vadSilenceHangoverMS {
			done := v.utterance
			hadSpeech := v.speechMS >= vadMinSpeechMS
			v.resetUtterance()
			if hadSpeech {
				return done, false
			}
		}
	}
	return nil, v.speaking
}

func (v *energyVAD) resetUtterance() {
	v.utterance = nil
	v.speaking = false
	v.speechMS = 0
	v.silenceMS = 0
}

func frameRMS(frame []byte) float64 {
	n := len(frame) / 2
	if n == 0 {
		return 0
	}
	var sum float64
	for i := range n {
		sample := int16(binary.LittleEndian.Uint16(frame[i*2:])) //nolint:gosec // PCM uint16→int16 reinterpret
		sum += float64(sample) * float64(sample)
	}
	return math.Sqrt(sum / float64(n))
}

// placeholderLLM calls the first declared tool once, then answers with text.
type placeholderLLM struct{}

func (placeholderLLM) newConversation(_ string, tools []voicev2.ToolDeclaration, _ bool) llmConversation {
	return &placeholderConversation{tools: tools}
}

type placeholderConversation struct {
	tools      []voicev2.ToolDeclaration
	calledTool bool
}

func (c *placeholderConversation) user(_ context.Context, text string) (llmStep, error) {
	if len(c.tools) > 0 && !c.calledTool {
		c.calledTool = true
		return newLLMStep(nil, llmReply{toolCalls: []llmToolCall{{
			id:   "local-call-1",
			name: c.tools[0].Name,
			args: jsontext.Value(`{}`),
		}}}, nil), nil
	}
	return newLLMStep([]string{"You said: " + text}, llmReply{text: "You said: " + text}, nil), nil
}

func (c *placeholderConversation) toolResult(context.Context, string, string, jsontext.Value) (llmStep, error) {
	return newLLMStep([]string{"Done."}, llmReply{text: "Done."}, nil), nil
}

func (c *placeholderConversation) addContext(_ string) {}

func (c *placeholderConversation) respond(context.Context) (llmStep, error) {
	return newLLMStep([]string{"Service update received."}, llmReply{text: "Service update received."}, nil), nil
}

// placeholderTTS emits a quiet tone whose length scales with the text. Real TTS
// is wired in a later phase.
type placeholderTTS struct {
	anyLanguage
	noVoiceSelection
}

func (placeholderTTS) synthesize(_ context.Context, _, _, text string) iter.Seq2[[]byte, error] {
	return func(yield func([]byte, error) bool) {
		if text == "" {
			return
		}
		const (
			msPerChar = 2
			maxMS     = 4000
			toneHz    = 220.0
			amplitude = 3000.0
		)
		durationMS := max(min(len(text)*msPerChar, maxMS), vadFrameMS)
		samples := backendOutputSampleRate * durationMS / 1000
		pcm := make([]byte, samples*2)
		for i := range samples {
			v := int16(amplitude * math.Sin(2*math.Pi*toneHz*float64(i)/float64(backendOutputSampleRate)))
			binary.LittleEndian.PutUint16(pcm[i*2:], uint16(v)) //nolint:gosec // PCM int16→uint16 reinterpret
		}
		yield(pcm, nil)
	}
}

type assistantSpeechQueue struct {
	items   chan assistantSpeechQueueItem
	done    chan struct{}
	workers *errgroup.Group
}

func (q *assistantSpeechQueue) send(ctx context.Context, text string) bool {
	if text == "" {
		return true
	}
	select {
	case q.items <- assistantSpeechQueueItem{text: text}:
		return true
	case <-q.done:
		return false
	case <-ctx.Done():
		return false
	}
}

func (q *assistantSpeechQueue) flush(ctx context.Context) bool {
	processed := make(chan struct{})
	select {
	case q.items <- assistantSpeechQueueItem{processed: processed}:
	case <-q.done:
		return false
	case <-ctx.Done():
		return false
	}
	select {
	case <-processed:
		return true
	case <-q.done:
		return false
	case <-ctx.Done():
		return false
	}
}

func (q *assistantSpeechQueue) close() {
	close(q.items)
	_ = q.workers.Wait() // The worker reports synthesis errors directly.
}

type assistantSpeechQueueItem struct {
	text      string
	processed chan struct{}
}
