// Real live transcription of English and French speech in English and French sessions, per model.

//go:build smoke

package voicertc

import (
	"encoding/json/v2"
	"strings"
	"testing"
	"time"

	"github.com/maruel/genai"
	"github.com/maruel/genai/providers/gemini"
	"github.com/maruel/genaipy/providers/crispasr"
	"github.com/maruel/genaipy/providers/nemospeech"
	"github.com/maruel/genaipy/providers/vosk"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
)

// TestSmokeLiveASR logs, per model, whether the session language is sent, the
// drafts and the final transcript of English and French speech in matching
// and mismatched sessions. Gemini TTS synthesizes the speech, so
// GEMINI_API_KEY is required, OPENAI_API_KEY for OpenAI and COHERE_API_KEY for
// Cohere; managed llama.cpp, NeMo-Speech.cpp and CrispASR models download on
// first use. Each model hears the speech at its recognizer's rate.
//
//nolint:paralleltest // Smoke tests isolate host directories with t.Setenv and share real model runtimes.
func TestSmokeLiveASR(t *testing.T) {
	isolateSmokeHost(t)
	tts, err := gemini.New(t.Context(), genai.ProviderOptionModel("gemini-3.8-flash-lite-tts"), genai.ProviderOptionModalities{genai.ModalityAudio})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := tts.Close(); err != nil {
			t.Error(err)
		}
	})
	// Both sentences contain "table", which a transcript in either language
	// keeps. speech is 24 kHz.
	speech := map[string][]byte{}
	for lang, text := range map[string]string{
		"en": "I would like to book a table for two tonight.",
		"fr": "Je voudrais réserver une table pour deux ce soir.",
	} {
		var pcm []byte
		for chunk, err := range (&geminiTTSAdapter{log: testlog.New(t), client: tts, voice: "Kore"}).synthesize(t.Context(), lang, "", text) {
			if err != nil {
				t.Fatal(err)
			}
			pcm = append(pcm, chunk...)
		}
		speech[lang] = pcm
	}
	genAI := func(provider, model string) voicegateway.ASRConfig {
		c := voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: provider, Model: model}
		if provider == "llamacpp" {
			c.Server = voicegateway.ModelServerManaged
			c.ContextSize = 32768
			c.Slots = 1
		}
		return c
	}
	engine := func(engine voicegateway.ASREngine, model string) voicegateway.ASRConfig {
		return voicegateway.ASRConfig{Engine: engine, Server: voicegateway.ModelServerManaged, Model: model}
	}
	for _, row := range []struct {
		cfg voicegateway.ASRConfig
		// finalOnly models yield no drafts.
		finalOnly bool
		// Speech in a language other than the session's is only logged for
		// mismatched models: the session language is forced on them, which
		// degrades other speech, or they transcribe English only.
		mismatched bool
	}{
		{cfg: genAI("gemini", "gemini-3.5-transcribe-live")},
		{cfg: genAI("openai", "gpt-live-transcribe")},
		{cfg: genAI("llamacpp", "ggml-org/Voxtral-Mini-4B-Realtime-2602-GGUF:Q4_K_M")},
		{cfg: genAI("llamacpp", "LiquidAI/LFM3-Audio-2B-GGUF:Q4_K_M")},
		{cfg: genAI("cohere", "cohere-transcribe-2.0"), finalOnly: true},
		{cfg: genAI("cohere", "cohere-transcribe-2.0-nano"), finalOnly: true},
		{cfg: engine(voicegateway.ASREngineCrispASR, string(crispasr.Nano)), finalOnly: true},
		{cfg: engine(voicegateway.ASREngineCrispASR, string(crispasr.Transcribe2)), finalOnly: true},
		{cfg: engine(voicegateway.ASREngineNemoSpeech, string(nemospeech.NemotronASR)), mismatched: true},
		{cfg: engine(voicegateway.ASREngineNemoSpeech, string(nemospeech.NemotronASREnglish)), mismatched: true},
		{cfg: engine(voicegateway.ASREngineNemoSpeech, string(nemospeech.ParakeetCTC)), mismatched: true},
		{cfg: engine(voicegateway.ASREngineNemoSpeech, string(nemospeech.ParakeetTDT)), finalOnly: true},
		{cfg: engine(voicegateway.ASREngineVosk, string(vosk.English))},
	} {
		t.Run(row.cfg.Model, func(t *testing.T) {
			a, runtime, err := newLocalStackASR(t.Context(), &row.cfg, startTestServer(t))
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				if err := runtime.Close(); err != nil {
					t.Error(err)
				}
			})
			heard := func(pcm []byte) []byte {
				switch a.rate {
				case backendOutputSampleRate:
					return pcm
				case defaultInputSampleRate:
					return downsample24to16(pcm)
				default:
					t.Fatalf("no conversion to %d Hz", a.rate)
					return nil
				}
			}
			for _, tc := range []struct{ speech, session string }{{"en", "en"}, {"fr", "fr"}, {"fr", "en"}, {"en", "fr"}} {
				if err := a.checkLanguage(tc.session); err != nil {
					t.Logf("%s speech, %s session: rejected at setup: %v", tc.speech, tc.session, err)
					continue
				}
				t.Run(tc.speech+" speech in "+tc.session, func(t *testing.T) {
					start := time.Now()
					drafts, final, failed := smokeLiveUtterance(t, a, tc.session, heard(speech[tc.speech]))
					if failed != "" {
						t.Fatalf("utterance failed: %s", failed)
					}
					t.Logf("%s speech, %s session: language sent %t, %d drafts, first %q, last %q, final %q after %s", tc.speech, tc.session, a.inputLanguage || a.batch != nil, len(drafts), firstOr(drafts), lastOr(drafts), final, time.Since(start).Round(time.Millisecond))
					if row.mismatched && tc.speech != tc.session {
						return
					}
					if !strings.Contains(strings.ToLower(final), "table") {
						t.Errorf("final %q lacks %q", final, "table")
					}
					if row.finalOnly != (len(drafts) == 0) {
						t.Errorf("%d drafts; final only: %t", len(drafts), row.finalOnly)
					}
				})
			}
		})
	}
}

// smokeLiveUtterance speaks pcm at a.rate in real time through a live session in lang
// and returns its drafts and final transcript, or the client error that
// rejected the utterance. The session closes when t ends.
func smokeLiveUtterance(t *testing.T, a *liveASR, lang string, pcm []byte) (drafts []string, final, failed string) {
	sink := &captureSink{changed: make(chan struct{}, 1)}
	s := (&localStackRuntime{log: testlog.New(t), liveASR: a}).newSession(t.Context(), "smoke", sink, true)
	s.conv = &fakeConversation{}
	s.language = lang
	t.Cleanup(func() {
		if err := s.close(); err != nil {
			t.Error(err)
		}
	})
	frame := a.rate * 2 * 20 / 1000
	speak := func(pcm []byte) {
		for len(pcm) != 0 {
			n := min(frame, len(pcm))
			if err := s.acceptMicPCM(t.Context(), pcm[:n]); err != nil {
				t.Fatal(err)
			}
			pcm = pcm[n:]
			time.Sleep(20 * time.Millisecond) //nolint:idiomcheck // Paces microphone frames in real time to a live provider.
		}
	}
	speak(pcm)
	speak(make([]byte, a.rate*2*(vadSilenceHangoverMS+10*vadFrameMS)/1000))
	deadline := time.After(2 * time.Minute)
	for {
		drafts, final, failed = nil, "", ""
		done := false
		sink.mu.Lock()
		for _, raw := range sink.msgs {
			var msg struct {
				Kind    voicev2.MessageKind `json:"kind"`
				Text    string              `json:"text"`
				Message string              `json:"message"`
			}
			if err := json.Unmarshal(raw, &msg); err != nil {
				t.Fatal(err)
			}
			switch msg.Kind {
			case voicev2.MessageKindTranscriptDraft:
				if msg.Text != "" {
					drafts = append(drafts, msg.Text)
				}
			case voicev2.MessageKindTranscriptDelta:
				final, done = msg.Text, true
			case voicev2.MessageKindError:
				failed = msg.Message
			default:
			}
		}
		sink.mu.Unlock()
		if failed != "" || done {
			return drafts, final, failed
		}
		select {
		case <-sink.changed:
		case <-deadline:
			t.Fatalf("no final transcript; drafts %q", drafts)
		}
	}
}

func firstOr(v []string) string {
	if len(v) == 0 {
		return ""
	}
	return v[0]
}

func lastOr(v []string) string {
	if len(v) == 0 {
		return ""
	}
	return v[len(v)-1]
}
