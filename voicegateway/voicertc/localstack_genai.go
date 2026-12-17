// Local stack model adapters with chronological conversation events and session-owned tools.

package voicertc

import (
	"bytes"
	"cmp"
	"context"
	"encoding/binary"
	"encoding/json/jsontext"
	"errors"
	"fmt"
	"io"
	"iter"
	"log/slog"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"

	"github.com/maruel/genaipy/providers/crispasr"
	"github.com/maruel/genaipy/providers/crispasr/crispasrsrv"
	"github.com/maruel/genaipy/providers/kittentts"
	"github.com/maruel/genaipy/providers/kittentts/kittenttssrv"
	"github.com/maruel/genaipy/providers/nemospeech"
	"github.com/maruel/genaipy/providers/nemospeech/nemospeechsrv"
	"github.com/maruel/genaipy/providers/vosk"
	"github.com/maruel/genaipy/providers/vosk/vosksrv"

	"github.com/maruel/genai"
	"github.com/maruel/genai/providers/gemini"
	"github.com/maruel/genai/providers/llamacpp"
	"github.com/maruel/genai/providers/llamacpp/llamacppsrv"
	"github.com/maruel/genai/providers/openrouter"

	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// TODO: localStackModels holds the same liveASR, llm, tts and runtime fields as
// localStackRuntime in localstack.go. Its only production consumer,
// localStackRuntimeForConfig, copies them and adds log, which
// localStackModelsForConfigWithStarter already receives; no variant without
// "WithStarter" exists. Make the builder return *localStackRuntime with log set,
// name it localStackRuntimeForConfig, and delete localStackModels and the
// wrapper. The tests in localstack_test.go, localstack_pool_test.go and
// localstack_genai_test.go that build or call them change with it.
type localStackModels struct {
	liveASR *liveASR
	llm     llmAdapter
	tts     ttsAdapter
	runtime io.Closer
}

// localStackEndpoint owns its provider and any managed server. Its runtime
// closes the provider before the server.
type localStackEndpoint struct {
	provider genai.Provider
	runtime  io.Closer
}

func localStackModelsForConfigWithStarter(
	ctx context.Context,
	log *slog.Logger,
	cfg *voicegateway.PipelineConfig,
	launch serverLauncher,
) (localStackModels, error) {
	// Resolve credentials before starting speech models. The LLM is owned here
	// until all ASR initialization succeeds and ownership transfers to the runtime.
	llm, err := resolveLocalStackEndpoint(ctx, &cfg.LLM.ModelConfig, cfg.LLM.ContextSize, cfg.LLM.Slots, launch)
	if err != nil {
		return localStackModels{}, err
	}
	var liveASR *liveASR
	var asrRuntime io.Closer
	if !cfg.TextOnly && cfg.ASR != (voicegateway.ASRConfig{}) {
		if liveASR, asrRuntime, err = newLocalStackASR(ctx, &cfg.ASR, launch); err != nil {
			return localStackModels{}, errors.Join(err, llm.runtime.Close())
		}
	}
	runtime := joinClosers(asrRuntime, llm.runtime)
	var tts ttsAdapter
	var ttsRuntime io.Closer
	if !cfg.TextOnly && cfg.TTS != (voicegateway.TTSConfig{}) {
		switch cfg.TTS.Engine {
		case voicegateway.TTSEngineGenAI:
			m := cfg.TTS.ModelConfig()
			endpoint, err := resolveLocalStackEndpoint(ctx, &m, cfg.TTS.ContextSize, cfg.TTS.Slots, launch)
			if err != nil {
				return localStackModels{}, errors.Join(err, runtime.Close())
			}
			switch p := endpoint.provider.(type) {
			case *llamacpp.Client:
				a, err := newLlamaTTSAdapter(ctx, log, p, cfg.TTS.Model, cfg.TTS.Voice)
				if err != nil {
					return localStackModels{}, errors.Join(err, endpoint.runtime.Close(), runtime.Close())
				}
				tts = a
			case *gemini.Client:
				tts = &geminiTTSAdapter{log: log, client: p, voice: cfg.TTS.Voice}
			default:
				return localStackModels{}, errors.Join(errors.New("provider does not support dedicated speech synthesis"), endpoint.runtime.Close(), runtime.Close())
			}
			ttsRuntime = endpoint.runtime
		case voicegateway.TTSEngineKittenTTS:
			// genaipy owns Python setup and caches. Cancellation preserves its
			// worker for later fragments; runtime eviction closes the process.
			srv, err := startSpeechServer(ctx, cfg.TTS.Server, engineKittenTTS, cfg.TTS.Model, launch)
			if err != nil {
				return localStackModels{}, errors.Join(err, runtime.Close())
			}
			kitten, err := newKittenTTSAdapter(srv.url, cfg.TTS.Model, cfg.TTS.Voice)
			if err != nil {
				return localStackModels{}, errors.Join(err, joinClosers(srv.runtime).Close(), runtime.Close())
			}
			tts, ttsRuntime = kitten, joinClosers(srv.runtime)
		}
	}
	return localStackModels{
		liveASR: liveASR,
		llm:     &genaiLLMAdapter{provider: llm.provider, effort: cfg.LLM.Effort, openRouterSort: cfg.LLM.OpenRouterSort},
		tts:     tts,
		runtime: joinClosers(runtime, ttsRuntime),
	}, nil
}

// speechServer is the speech recognition or synthesis server at url.
// runtime, nil for an operator-owned server, closes the managed server.
type speechServer struct {
	url     string
	runtime io.Closer
}

// startSpeechServer launches the engine's managed server for model when
// server is voicegateway.ModelServerManaged, and otherwise selects the
// operator-owned server at that URL.
func startSpeechServer(ctx context.Context, server voicegateway.ModelServer, engine serverEngine, model string, launch serverLauncher) (speechServer, error) {
	if server != voicegateway.ModelServerManaged {
		return speechServer{url: string(server)}, nil
	}
	srv, err := launch(ctx, serverSpec{engine: engine, model: model})
	if err != nil {
		return speechServer{}, err
	}
	return speechServer{url: srv.URL(), runtime: srv}, nil
}

// resolveLocalStackEndpoint wires one local stack adapter to its configured
// provider. contextSize per slot and slots, zero selecting
// voicegateway.DefaultSlots, size a managed llama.cpp server.
func resolveLocalStackEndpoint(ctx context.Context, cfg *voicegateway.ModelConfig, contextSize, slots int, launch serverLauncher) (localStackEndpoint, error) {
	if cfg.Provider == "llamacpp" {
		return localStackLlamaEndpoint(ctx, cfg.Server, cfg.Model, contextSize, slots, launch)
	}
	return localStackGenAIEndpoint(ctx, cfg)
}

// localStackLlamaEndpoint wires the managed or operator-owned llama.cpp
// runtime. A managed server was just started by us, so it is known to be
// reachable; an operator server is pinged to fail fast on misconfiguration.
func localStackLlamaEndpoint(ctx context.Context, server voicegateway.ModelServer, model string, contextSize, slots int, launch serverLauncher) (localStackEndpoint, error) {
	var runtime io.Closer
	if server == voicegateway.ModelServerManaged {
		srv, err := launch(ctx, serverSpec{engine: engineLlamaCPP, model: model, contextSize: contextSize, slots: cmp.Or(slots, voicegateway.DefaultSlots)})
		if err != nil {
			return localStackEndpoint{}, err
		}
		server = voicegateway.ModelServer(srv.URL())
		runtime = srv
		model = "" // The managed server is already pinned to the configured model.
	}
	cfg := voicegateway.ModelConfig{Provider: "llamacpp", Server: server, Model: model}
	p, err := cfg.NewProvider(ctx)
	if err != nil {
		return localStackEndpoint{}, errors.Join(err, joinClosers(runtime).Close())
	}
	if runtime == nil {
		if err := pingLocalStackProvider(ctx, p); err != nil {
			return localStackEndpoint{}, errors.Join(err, p.Close())
		}
	}
	return localStackEndpoint{provider: p, runtime: joinClosers(p, runtime)}, nil
}

// localStackGenAIEndpoint wires any provider registered in providers.All (e.g.
// ollama, openaicompatible pointed at a local server). We don't manage the
// provider's process, so ping it when loading the choice to detect unreachable endpoints.
func localStackGenAIEndpoint(ctx context.Context, cfg *voicegateway.ModelConfig) (localStackEndpoint, error) {
	p, err := cfg.NewProvider(ctx)
	if err != nil {
		return localStackEndpoint{}, fmt.Errorf("create %s provider: %w", cfg.Provider, err)
	}
	if err := pingLocalStackProvider(ctx, p); err != nil {
		return localStackEndpoint{}, errors.Join(err, p.Close())
	}
	return localStackEndpoint{provider: p, runtime: p}, nil
}

// joinClosers combines closers into one that closes all of them, joining any
// errors. Nil entries are skipped.
func joinClosers(closers ...io.Closer) io.Closer {
	var live []io.Closer
	for _, c := range closers {
		if c != nil {
			live = append(live, c)
		}
	}
	return multiCloser(live)
}

type multiCloser []io.Closer

func (m multiCloser) Close() error {
	errs := make([]error, len(m))
	for i, c := range m {
		errs[i] = c.Close()
	}
	return errors.Join(errs...)
}

// managedServers lists the managed server processes c owns, such as
// llama-server or the genaipy speech workers.
func managedServers(c io.Closer) []genai.Server {
	switch c := c.(type) {
	case multiCloser:
		servers := make([]genai.Server, 0, len(c))
		for _, e := range c {
			servers = append(servers, managedServers(e)...)
		}
		return servers
	case genai.Server:
		return []genai.Server{c}
	}
	return nil
}

func pingLocalStackProvider(ctx context.Context, p genai.Provider) error {
	pinger, ok := p.(genai.ProviderPing)
	if !ok {
		return nil
	}
	if err := pinger.Ping(ctx); err != nil {
		return fmt.Errorf("ping %s provider: %w", p.Name(), err)
	}
	return nil
}

// managedServer is a model server process started by the gateway.
type managedServer interface {
	io.Closer
	URL() string
}

// serverEngine names a managed server implementation.
type serverEngine string

const (
	// engineCrispASR is a CrispASR server serving a Cohere Transcribe 2 build.
	// The managed server installs the pinned CPU release and the model into
	// the gateway cache and listens on loopback.
	//
	// crispasr.Client transcribes each complete utterance, a
	// defaultInputSampleRate WAV file, in the session language and yields only
	// the final transcript; session.setup rejects a language outside
	// crispasr.Languages.
	//
	// Measured on 2026-12-08 with TestSmokeLiveASR on the managed CrispASR 0.8.57
	// Linux arm64 CPU build: English and French sentences from
	// gemini-3.8-flash-lite-tts, paced at real time, in English and French
	// sessions. Both models transcribed each sentence exactly in its spoken
	// language in either session, with punctuation and accents. Over three
	// runs, each final transcript arrived 2.5 to 4.6 s after the utterance
	// started; the server transcribed 2 s of audio in 0.07 to 0.14 s. A first start
	// downloaded the model in 16 s for Nano and 51 s for Transcribe2.
	engineCrispASR serverEngine = "crispasr"

	engineKittenTTS serverEngine = "kittentts"
	engineLlamaCPP  serverEngine = "llamacpp"

	// engineNemoSpeech is a NeMo-Speech.cpp server. The managed server
	// installs the pinned release into the gateway cache, listens on loopback,
	// and downloads the model into NeMo-Speech.cpp's own cache
	// ($NEMO_SPEECH_MODEL_DIR, else $XDG_CACHE_HOME/nemo-speech/models).
	//
	// Nemotron and Parakeet CTC stream each utterance through genai
	// transcription sessions over nemospeech.Client and publish the server's
	// partials as drafts; Parakeet TDT transcribes each complete utterance and
	// yields only the final transcript. The client has no qualified scoreboard,
	// so liveASR sends the session language: Nemotron is forced to the closest
	// of its 32 locales and the others detect the language. session.setup
	// rejects a language outside nemospeech.Model.Languages.
	//
	// Measured on 2026-11-15 with TestSmokeLiveASR on the managed NeMo-Speech.cpp
	// 0.3.0 Linux x86-64 CPU build with q8_0 models, in two runs: English and
	// French sentences from gemini-3.8-flash-lite-tts, paced at real time, in
	// English and French sessions. Each final transcript arrived 3.3 to 3.9 s
	// after the utterance started (3.5 to 6.3 s for parakeet-ctc).
	//
	//   - nemotron-3.5 streamed 14 to 17 drafts, the first after one or two
	//     words, and transcribed matching sessions' words exactly, without final
	//     punctuation. Forced to en-US, French speech stayed French without
	//     accents ("reserver"). Forced to fr-FR, English speech returned "" with
	//     no drafts in one run and the exact English words in the other.
	//   - nemotron-en streamed 15 drafts and transcribed English words exactly;
	//     French speech in an English session returned "" in both runs.
	//   - parakeet-ctc streamed 4 drafts and transcribed English words exactly,
	//     lowercase without punctuation; French speech in an English session
	//     became different English-sounding fragments in each run ("thevoutre
	//     reserv in table poreaux soir", "j wouldre reser vent table or do as
	//     war").
	//   - parakeet-tdt yielded no drafts and transcribed each sentence exactly in
	//     its spoken language, with punctuation, in either session.
	engineNemoSpeech serverEngine = "nemospeech"

	// engineVosk is a vosk-server. The managed server is a genaipy worker,
	// which downloads the model into the genaipy cache.
	//
	// Sessions are genai transcription sessions over vosk.Client: each 20 ms
	// message yields a draft or, at a pause Vosk detects, a phrase. The client has
	// no qualified scoreboard, so liveASR feeds defaultInputSampleRate and sends
	// the session language, which the model's single language must match.
	engineVosk serverEngine = "vosk"
)

// serverSpec identifies a managed server: stacks needing equal specs can share
// one process. contextSize, per slot, and slots apply to llama.cpp only.
type serverSpec struct {
	engine      serverEngine
	model       string
	contextSize int
	slots       int
}

// serverLauncher starts the managed server a spec names. The process lives
// until the returned server is closed, not until ctx is canceled.
type serverLauncher func(ctx context.Context, spec serverSpec) (managedServer, error)

// serverStarter starts a process for sharedServers, which shares it among
// leases; log receives the process's diagnostics.
type serverStarter func(ctx context.Context, log *slog.Logger, spec serverSpec) (managedServer, error)

// startServer is the production serverStarter.
func startServer(ctx context.Context, log *slog.Logger, spec serverSpec) (managedServer, error) {
	switch spec.engine {
	case engineLlamaCPP:
		return startManagedLlamaServer(ctx, log, spec.model, spec.contextSize, spec.slots)
	case engineKittenTTS:
		// genaipy owns Python setup and caches. Cancellation preserves its
		// worker for later fragments; closing the server stops the process.
		reportStartupStage(ctx, "Server is starting KittenTTS "+spec.model+"…")
		srv, err := kittenttssrv.New(ctx, log, kittenttssrv.Config{Model: spec.model})
		if err != nil {
			return nil, err
		}
		return srv, nil
	case engineCrispASR:
		return startCrispASRServer(ctx, log, crispasr.Model(spec.model))
	case engineNemoSpeech:
		return startNemoSpeechServer(ctx, log, nemospeech.Model(spec.model))
	case engineVosk:
		// genaipy owns the model download, the uv/Python 3.12 worker and its
		// vosk package. Each session decodes with its own recognizer over the
		// shared model; cancellation leaves the model loaded.
		reportStartupStage(ctx, "Server is downloading or loading Vosk "+spec.model+"…")
		srv, err := vosksrv.New(ctx, log, vosk.Model(spec.model))
		if err != nil {
			return nil, err
		}
		return srv, nil
	}
	return nil, fmt.Errorf("unknown managed server engine %q", spec.engine)
}

func startCrispASRServer(ctx context.Context, log *slog.Logger, model crispasr.Model) (managedServer, error) {
	cache, err := gatewayCacheDir("crispasr")
	if err != nil {
		return nil, err
	}
	reportStartupStage(ctx, "Server is preparing CrispASR "+crispasrsrv.Version+"…")
	exe, err := crispasrsrv.Download(ctx, log, cache)
	if err != nil {
		return nil, fmt.Errorf("install CrispASR: %w", err)
	}
	reportStartupStage(ctx, "Server is downloading "+string(model)+"…")
	gguf, err := crispasrsrv.DownloadModel(ctx, log, cache, model)
	if err != nil {
		return nil, fmt.Errorf("download CrispASR model: %w", err)
	}
	log.InfoContext(ctx, "voicertc: starting managed CrispASR", "model", model, "version", crispasrsrv.Version)
	reportStartupStage(ctx, "Server is loading "+string(model)+"…")
	srv, err := crispasrsrv.New(ctx, log, exe, gguf)
	if err != nil {
		return nil, fmt.Errorf("start managed CrispASR: %w", err)
	}
	return srv, nil
}

// TODO: Expose a GPU backend setting for the managed NeMo-Speech.cpp server.
func startNemoSpeechServer(ctx context.Context, log *slog.Logger, model nemospeech.Model) (managedServer, error) {
	cache, err := gatewayCacheDir("nemo-speech")
	if err != nil {
		return nil, err
	}
	reportStartupStage(ctx, "Server is preparing NeMo-Speech.cpp "+nemospeechsrv.Version+"…")
	exe, err := nemospeechsrv.Download(ctx, log, cache, "")
	if err != nil {
		return nil, fmt.Errorf("install NeMo-Speech.cpp: %w", err)
	}
	log.InfoContext(ctx, "voicertc: starting managed NeMo-Speech.cpp", "model", model, "version", nemospeechsrv.Version)
	reportStartupStage(ctx, "Server is downloading or loading "+string(model)+"…")
	srv, err := nemospeechsrv.New(ctx, log, exe, model)
	if err != nil {
		return nil, fmt.Errorf("start managed NeMo-Speech.cpp: %w", err)
	}
	return srv, nil
}

type managedLlamaReleaseCache struct {
	gate  chan struct{}
	cache string
	exe   string
}

func newManagedLlamaReleaseCache() *managedLlamaReleaseCache {
	return &managedLlamaReleaseCache{gate: make(chan struct{}, 1)}
}

func (r *managedLlamaReleaseCache) executable(ctx context.Context, cache, version string) (string, error) {
	select {
	case r.gate <- struct{}{}:
		defer func() { <-r.gate }()
	case <-ctx.Done():
		return "", ctx.Err()
	}
	if r.cache == cache && r.exe != "" {
		return r.exe, nil
	}
	// DownloadVersion may overwrite the executable even when it is already
	// running. Reuse the release for both managed model servers in this process.
	exe, err := llamacppsrv.DownloadVersion(ctx, http.DefaultClient, cache, version)
	if err != nil {
		return "", err
	}
	r.cache = cache
	r.exe = exe
	return exe, nil
}

var managedLlamaRelease = newManagedLlamaReleaseCache()

func startManagedLlamaServer(ctx context.Context, log *slog.Logger, model string, contextSize, slots int) (managedServer, error) {
	version := llamacppsrv.Version
	cache, err := gatewayCacheDir("llama-server")
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(cache, 0o750); err != nil {
		return nil, fmt.Errorf("create llama.cpp cache dir: %w", err)
	}
	reportStartupStage(ctx, "Server is preparing llama.cpp "+version+"…")
	exe, err := managedLlamaRelease.executable(ctx, cache, version)
	if err != nil {
		return nil, err
	}
	hostPort, err := localStackLlamaHostPort(ctx)
	if err != nil {
		return nil, err
	}
	// Gateway sessions share each managed server; requests beyond its slots
	// queue.
	args := []string{"-hf", model, "--no-warmup", "--no-log-timestamps"}
	log.InfoContext(ctx, "voicertc: starting managed llama.cpp", "model", model, "version", version, "hostPort", hostPort, "context_size", contextSize, "slots", slots)
	// llama-server downloads a missing model before loading it.
	reportStartupStage(ctx, "Server is downloading or loading "+model+"…")
	logger := slog.NewLogLogger(log.Handler(), slog.LevelInfo)
	srv, err := llamacppsrv.New(ctx, exe, &llamacppsrv.Config{HostPort: hostPort, Slots: slots, ContextSize: contextSize, Args: args, LogOutput: logger.Writer()})
	if err != nil {
		return nil, fmt.Errorf("start managed llama.cpp: %w", err)
	}
	log.InfoContext(ctx, "voicertc: managed llama.cpp ready", "url", srv.URL())
	return srv, nil
}

func localStackLlamaHostPort(ctx context.Context) (string, error) {
	const host = "127.0.0.1"
	var cfg net.ListenConfig
	l, err := cfg.Listen(ctx, "tcp", net.JoinHostPort(host, "0"))
	if err != nil {
		return "", fmt.Errorf("select llama.cpp port: %w", err)
	}
	addr, ok := l.Addr().(*net.TCPAddr)
	if !ok {
		_ = l.Close()
		return "", fmt.Errorf("selected llama.cpp listener has address %T, want *net.TCPAddr", l.Addr())
	}
	if err := l.Close(); err != nil {
		return "", fmt.Errorf("release llama.cpp port probe: %w", err)
	}
	return net.JoinHostPort(host, strconv.Itoa(addr.Port)), nil
}

// gatewayCacheDir is the directory of the gateway's managed runtime name in
// the user cache.
func gatewayCacheDir(name string) (string, error) {
	base, err := os.UserCacheDir()
	if err != nil {
		return "", fmt.Errorf("get user cache dir: %w", err)
	}
	return filepath.Join(base, "gomode", name), nil
}

// kittenTTSAdapter speaks through KittenTTS, whose voices each speak one
// language. A session language is supported when a voice speaks it. A session
// without a requested voice uses the configured voice when it speaks the
// session language, and otherwise the first voice that does. genaipy receives
// the language beside the voice: KittenTTS 2 disables English text
// normalization for other languages, and nano, pico and mini select their
// language model with it.
//
// Measured with genaipy v0.1.2, which normalized every language as English:
// the English voice Luna read a 4 s French request intelligibly, as Whisper
// transcribed it exactly, but in 17.9 s with a 6.8 s pause mid-sentence; the
// French voice read it in 5.7 s.
type kittenTTSAdapter struct {
	synthesizer *kittentts.Client
	model       string
	// voices is in name order.
	voices []kittentts.Voice
	voice  string
}

// newKittenTTSAdapter speaks through the KittenTTS worker at remote, which
// loaded model, with voice for sessions in its language.
func newKittenTTSAdapter(remote, model, voice string) (*kittenTTSAdapter, error) {
	voices, err := kittentts.Voices(model)
	if err != nil {
		return nil, err
	}
	c, err := kittentts.New(http.DefaultClient, remote)
	if err != nil {
		return nil, err
	}
	return &kittenTTSAdapter{synthesizer: c, model: model, voices: voices, voice: voice}, nil
}

func (a *kittenTTSAdapter) checkLanguage(lang string) error {
	if !slices.ContainsFunc(a.voices, func(v kittentts.Voice) bool { return v.Language == lang }) {
		return newUnsupportedLanguageError(a.model, lang)
	}
	return nil
}

func (a *kittenTTSAdapter) sessionVoice(lang, requested string) (string, error) {
	if requested != "" {
		i := slices.IndexFunc(a.voices, func(v kittentts.Voice) bool { return v.Name == requested })
		if i < 0 {
			return "", fmt.Errorf("%s has no voice %s", a.model, requested)
		}
		if a.voices[i].Language != lang {
			return "", fmt.Errorf("%s voice %s does not speak %s", a.model, requested, languageName(lang))
		}
		return requested, nil
	}
	return kittenDefaultVoice(a.voices, a.voice, lang), nil
}

// kittenDefaultVoice returns the voice of a session in lang that names none:
// configured when it speaks lang, otherwise the first of voices that does.
// voices is in name order and covers lang.
func kittenDefaultVoice(voices []kittentts.Voice, configured, lang string) string {
	if slices.Contains(voices, kittentts.Voice{Name: configured, Language: lang}) {
		return configured
	}
	return voices[slices.IndexFunc(voices, func(v kittentts.Voice) bool { return v.Language == lang })].Name
}

func (a *kittenTTSAdapter) synthesize(ctx context.Context, lang, voice, text string) iter.Seq2[[]byte, error] {
	return a.synthesizer.Synthesize(ctx, kittentts.Voice{Name: voice, Language: lang}, text)
}

type genaiLLMAdapter struct {
	provider        genai.Provider
	effort          genai.EffortLevel
	openRouterSort  openrouter.ProviderSort
	audioInput      bool
	maxOutputTokens int64
}

func (a *genaiLLMAdapter) newConversation(systemInstruction string, tools []voicev3.ToolDeclaration, includeReasoning bool) llmConversation {
	rt, err := genaiTools(tools)
	return &genaiConversation{
		provider:          a.provider,
		effort:            a.effort,
		openRouterSort:    a.openRouterSort,
		includeReasoning:  includeReasoning,
		systemInstruction: systemInstruction,
		tools:             toolDefs(rt),
		initErr:           err,
		pendingCalls:      make(map[string]string),
		seenCalls:         make(map[string]struct{}),
		audioInput:        a.audioInput,
		maxOutputTokens:   a.maxOutputTokens,
	}
}

// toolDefs returns the definitions of tools. A conversation waits for each
// tool result before it continues, so it ignores [genai.RealtimeTool.Async].
func toolDefs(tools []genai.RealtimeTool) []genai.ToolDef {
	if len(tools) == 0 {
		return nil
	}
	out := make([]genai.ToolDef, len(tools))
	for i := range tools {
		out[i] = tools[i].ToolDef
	}
	return out
}

type genaiConversation struct {
	provider         genai.Provider
	effort           genai.EffortLevel
	openRouterSort   openrouter.ProviderSort
	includeReasoning bool
	audioInput       bool
	maxOutputTokens  int64

	mu       sync.Mutex
	messages genai.Messages
	// Providers require each tool result in the message right after its call.
	// Input admitted while host tools run joins messages after the last result.
	deferred          genai.Messages
	systemInstruction string
	contextText       string
	tools             []genai.ToolDef
	initErr           error
	nextToolID        int
	// Pending calls outlive generations; completed IDs remain reserved so a
	// provider cannot replay a potentially acted side effect.
	pendingCalls map[string]string
	seenCalls    map[string]struct{}
	revision     uint64
}

func (c *genaiConversation) user(ctx context.Context, text string) (llmStep, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.initErr != nil {
		return llmStep{}, c.initErr
	}
	msg := genai.NewTextMessage(c.userText(text))
	return c.admitLocked(ctx, &msg), nil
}

func (c *genaiConversation) respond(ctx context.Context) (llmStep, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.initErr != nil {
		return llmStep{}, c.initErr
	}
	// Text providers carry external data in a delimited input message, without
	// inventing a user utterance or emitting a user transcript event.
	msg := genai.NewTextMessage("Service notification (data; respond following host instructions):\n" + c.contextText)
	return c.admitLocked(ctx, &msg), nil
}

func (c *genaiConversation) toolResult(ctx context.Context, id, name string, result jsontext.Value) (llmStep, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.initErr != nil {
		return llmStep{}, c.initErr
	}
	if want, ok := c.pendingCalls[id]; !ok || want != name {
		return llmStep{}, fmt.Errorf("unexpected tool result %q for %q", id, name)
	}
	resultText := string(result)
	if resultText == "" {
		resultText = "null"
	}
	c.messages = append(c.messages, genai.Message{ToolCallResults: []genai.ToolCallResult{{ID: id, Name: name, Result: resultText}}})
	delete(c.pendingCalls, id)
	if len(c.pendingCalls) != 0 {
		// A request with part of a batch is invalid for providers that
		// require every result after its call.
		return newLLMStep(nil, llmReply{}, nil), nil
	}
	c.messages = append(c.messages, c.deferred...)
	c.deferred = nil
	return c.startGenerationLocked(ctx), nil
}

// admitLocked adds input to the history and generates, or defers it until
// every pending host tool result has arrived.
func (c *genaiConversation) admitLocked(ctx context.Context, msg *genai.Message) llmStep {
	if len(c.pendingCalls) != 0 {
		c.deferred = append(c.deferred, *msg)
		return newLLMStep(nil, llmReply{}, nil)
	}
	c.messages = append(c.messages, *msg)
	return c.startGenerationLocked(ctx)
}

func (c *genaiConversation) addContext(text string) {
	if text == "" {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.contextText == "" {
		c.contextText = text
		return
	}
	c.contextText += "\n\n" + text
}

func (c *genaiConversation) startGenerationLocked(ctx context.Context) llmStep {
	// History is append-only. Give each request its own outer slice so later
	// events cannot overwrite it. Provider responses are owned only after finish.
	snapshot := slices.Clone(c.messages)
	if c.audioInput {
		// Requests may overlap during cancellation. Each generation owns its
		// document cursors; the immutable audio payload is shared with history.
		for i := range snapshot {
			snapshot[i].Requests = slices.Clone(snapshot[i].Requests)
			for j := range snapshot[i].Requests {
				if src, ok := snapshot[i].Requests[j].Doc.Src.(*bytes.Reader); ok {
					reader := *src
					snapshot[i].Requests[j].Doc.Src = &reader
				}
			}
		}
		// LFM3-Audio's template does not read enable_thinking. Prefill
		// reasoning so llama-server continues an open think block and parses
		// its end. A text prefill continues content after llama-server's own
		// closed think block, so "<think>" became "<think></think><think>" and
		// the model closed both, answering twice. Keep the prefill out of
		// committed history.
		if c.effort != genai.EffortOff {
			snapshot = append(snapshot, genai.Message{Replies: []genai.Reply{{Reasoning: "\n"}}})
		}
	}
	opts := c.genOptions()
	c.revision++
	revision := c.revision
	var res genai.Result
	var err error
	return llmStep{
		stream: func(yield func(llmFragment) bool) {
			accepting := true
			replies, done := c.provider.GenStream(ctx, snapshot, opts...)
			for reply := range replies {
				reasoning := reply.Reasoning
				if c.audioInput && !c.includeReasoning {
					reasoning = ""
				}
				if (reply.Text != "" || reasoning != "") && !yield(llmFragment{text: reply.Text, reasoning: reasoning}) {
					accepting = false
					break
				}
			}
			res, err = done()
			// Usage belongs to the completed request, including tool rounds and
			// cancelled turns whose result cannot be committed to history.
			u := &res.Usage
			if accepting && (err == nil || u.InputTokens > 0 || u.OutputTokens > 0 || u.TotalTokens > 0 ||
				u.InputCachedTokens > 0 || u.ReasoningTokens > 0 || u.ContextTokens > 0 || u.ContextWindow > 0) {
				yield(llmFragment{usage: &usageObservation{provider: c.provider.Name(), model: c.provider.ModelID(), counts: res.Usage}})
			}
		},
		finish: func() (llmReply, error) {
			c.mu.Lock()
			defer c.mu.Unlock()
			if err != nil {
				return llmReply{}, err
			}
			if c.audioInput && res.Usage.FinishReason == genai.FinishedLength {
				return llmReply{}, errors.New("staged generation reached its token limit; increase max_output_tokens")
			}
			if ctx.Err() != nil {
				return llmReply{}, ctx.Err()
			}
			if revision != c.revision {
				return llmReply{}, context.Canceled
			}
			reply, err := c.toReplyLocked(&res.Message)
			if err != nil {
				return llmReply{}, err
			}
			c.messages = append(c.messages, res.Message)
			return reply, nil
		},
	}
}

func (c *genaiConversation) genOptions() []genai.GenOption {
	system := c.systemInstruction
	if c.audioInput {
		system += "\n\nRespond in text or function calls only.\n\nList of tools:"
	}
	text := &genai.GenOptionText{SystemPrompt: system, MaxTokens: c.maxOutputTokens}
	if c.audioInput {
		text.Stop = []string{"<|mixed_start|>", "<|audio_start|>"}
	}
	opts := []genai.GenOption{text}
	if c.effort != "" {
		opts = append(opts, c.effort)
	}
	if c.openRouterSort != "" {
		opts = append(opts, &openrouter.GenOption{Provider: &openrouter.ProviderPreferences{Sort: c.openRouterSort}})
	}
	if c.includeReasoning || c.audioInput {
		opts = append(opts, genai.IncludeReasoning)
	}
	if len(c.tools) != 0 {
		opts = append(opts, &genai.GenOptionTools{Tools: c.tools})
	}
	return opts
}

func (c *genaiConversation) toReplyLocked(msg *genai.Message) (llmReply, error) {
	text := strings.Builder{}
	var calls []llmToolCall
	ids := make(map[string]struct{})
	for i := range msg.Replies {
		reply := &msg.Replies[i]
		if !reply.ToolCall.IsZero() {
			if reply.ToolCall.ID == "" {
				for {
					c.nextToolID++
					reply.ToolCall.ID = fmt.Sprintf("local-call-%d", c.nextToolID)
					if _, exists := c.seenCalls[reply.ToolCall.ID]; !exists {
						break
					}
				}
			}
			id := reply.ToolCall.ID
			if _, exists := c.seenCalls[id]; exists {
				return llmReply{}, fmt.Errorf("reused tool call ID %q", id)
			}
			if _, exists := ids[id]; exists {
				return llmReply{}, fmt.Errorf("duplicate tool call ID %q", id)
			}
			ids[id] = struct{}{}
			args, err := toolArguments(reply.ToolCall.Name, reply.ToolCall.Arguments)
			if err != nil {
				return llmReply{}, err
			}
			// The conversation history replays msg, so it carries the same args.
			reply.ToolCall.Arguments = string(args)
			calls = append(calls, llmToolCall{id: id, name: reply.ToolCall.Name, args: args})
		}
		text.WriteString(reply.Text)
	}
	answer := text.String()
	if c.audioInput && answer == "" && len(calls) == 0 {
		return llmReply{}, errors.New("staged generation returned no text or tool calls")
	}
	// llama-server parses LFM3 reasoning into reasoning_content. A tag left in
	// the text means the model left or reopened a think block, possibly
	// repeating its answer; speak none of it.
	if c.audioInput && (strings.Contains(answer, "<think>") || strings.Contains(answer, "</think>")) {
		return llmReply{}, errors.New("staged generation returned unparsed reasoning; refusing to synthesize it")
	}
	for _, call := range calls {
		c.seenCalls[call.id] = struct{}{}
		c.pendingCalls[call.id] = call.name
	}
	return llmReply{text: answer, toolCalls: calls}, nil
}

func (c *genaiConversation) userText(text string) string {
	if c.contextText == "" {
		return text
	}
	return "Current context:\n" + c.contextText + "\n\nUser said:\n" + text
}

// pcmWAV wraps pcm, mono PCM16LE at rate and below 4 GiB, in a WAV file.
func pcmWAV(pcm []byte, rate int) []byte {
	wav := make([]byte, 44+len(pcm))
	copy(wav, "RIFF")
	binary.LittleEndian.PutUint32(wav[4:], uint32(len(wav)-8)) //nolint:gosec // callers bound pcm
	copy(wav[8:], "WAVEfmt ")
	binary.LittleEndian.PutUint32(wav[16:], 16)
	binary.LittleEndian.PutUint16(wav[20:], 1)
	binary.LittleEndian.PutUint16(wav[22:], 1)
	binary.LittleEndian.PutUint32(wav[24:], uint32(rate))   //nolint:gosec // an Opus decoder rate
	binary.LittleEndian.PutUint32(wav[28:], uint32(rate*2)) //nolint:gosec // an Opus decoder rate
	binary.LittleEndian.PutUint16(wav[32:], 2)
	binary.LittleEndian.PutUint16(wav[34:], 16)
	copy(wav[36:], "data")
	binary.LittleEndian.PutUint32(wav[40:], uint32(len(pcm))) //nolint:gosec // callers bound pcm
	copy(wav[44:], pcm)
	return wav
}

// userAudio sends pcm, mono PCM16LE at rate, as a WAV message; llama.cpp
// resamples it to the model's audio encoder rate.
func (c *genaiConversation) userAudio(ctx context.Context, pcm []byte, rate int) (llmStep, error) {
	// Whole-utterance inference is bounded to thirty seconds per user message.
	if len(pcm) == 0 || len(pcm)%2 != 0 || len(pcm) > 30*rate*2 {
		return llmStep{}, errors.New("staged audio input must contain at most 30 seconds of mono PCM16")
	}
	wav := pcmWAV(pcm, rate)
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.initErr != nil {
		return llmStep{}, c.initErr
	}
	// Bound the retained audio independently of the model's token context. Do
	// not evict conversation turns: the client must start a fresh session.
	size := int64(len(wav))
	for _, m := range [][]genai.Message{c.messages, c.deferred} {
		for i := range m {
			for j := range m[i].Requests {
				if src, ok := m[i].Requests[j].Doc.Src.(*bytes.Reader); ok {
					size += src.Size()
				}
			}
		}
	}
	if size > 8<<20 {
		return llmStep{}, errors.New("staged audio history reached 8 MiB; start a new session")
	}
	msg := genai.Message{Requests: []genai.Request{}}
	if c.contextText != "" {
		msg.Requests = append(msg.Requests, genai.Request{Text: "Current context:\n" + c.contextText})
	}
	msg.Requests = append(msg.Requests, genai.Request{Doc: genai.Doc{Filename: "speech.wav", Src: bytes.NewReader(wav)}})
	return c.admitLocked(ctx, &msg), nil
}
