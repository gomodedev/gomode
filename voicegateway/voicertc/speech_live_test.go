// Tests the genai live recognizer: drafts, final transcripts, language selection and rejected utterances.

package voicertc

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"iter"
	"net"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"

	"github.com/coder/websocket"
	"github.com/maruel/genai"
	"github.com/maruel/genai/base"
	"github.com/maruel/genai/providers/cohere"
	"github.com/maruel/genai/providers/gemini"
	"github.com/maruel/genai/providers/llamacpp"
	"github.com/maruel/genai/providers/mistral"
	"github.com/maruel/genai/providers/openairesponses"
	"github.com/maruel/genai/scoreboard"
	"github.com/maruel/genaipy/providers/crispasr"
	"github.com/maruel/genaipy/providers/nemospeech"
	"github.com/maruel/genaipy/providers/vosk"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// fakeTranscriber is a genai provider whose transcription sessions are handed
// out in connect order. ConnectRealtime waits for the next session.
type fakeTranscriber struct {
	base.NotImplemented

	score    scoreboard.Score
	sessions chan *fakeTranscription
}

func (p *fakeTranscriber) ConnectRealtime(ctx context.Context, opts ...genai.RealtimeOption) (genai.RealtimeSession, error) {
	select {
	case s := <-p.sessions:
		s.opts = opts
		close(s.connected)
		return s, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (p *fakeTranscriber) Close() error { return nil }

func (p *fakeTranscriber) Name() string { return "fake" }

func (p *fakeTranscriber) ModelID() string { return "fake-model" }

func (p *fakeTranscriber) OutputModalities() genai.Modalities {
	return genai.Modalities{genai.ModalityText}
}

func (p *fakeTranscriber) Capabilities() genai.ProviderCapabilities {
	return genai.ProviderCapabilities{Realtime: true}
}

func (p *fakeTranscriber) Scoreboard() scoreboard.Score { return p.score }

func (p *fakeTranscriber) HTTPClient() *http.Client { return nil }

func newFakeLiveASR(sessions chan *fakeTranscription) *liveASR {
	return newLiveASR(&fakeTranscriber{sessions: sessions}, "fake-model")
}

// fixedTranscriber is a genai provider whose transcription sessions each
// return text as the final transcript of the committed utterance.
type fixedTranscriber struct {
	fakeTranscriber

	text string
}

func (p *fixedTranscriber) ConnectRealtime(context.Context, ...genai.RealtimeOption) (genai.RealtimeSession, error) {
	s := newFakeTranscription()
	close(s.connected)
	return fixedTranscription{fakeTranscription: s, text: p.text}, nil
}

func newFixedLiveASR(text string) *liveASR {
	return newLiveASR(&fixedTranscriber{text: text}, "fake-model")
}

// fixedTranscription answers Commit with its final transcript and TurnDone.
type fixedTranscription struct {
	*fakeTranscription

	text string
}

func (s fixedTranscription) Receive(ctx context.Context) iter.Seq2[genai.RealtimeEvent, error] {
	return func(yield func(genai.RealtimeEvent, error) bool) {
		select {
		case <-s.committed:
		case <-ctx.Done():
			yield(genai.RealtimeEvent{}, ctx.Err())
			return
		case <-s.closed:
			yield(genai.RealtimeEvent{}, net.ErrClosed)
			return
		}
		if s.text != "" && !yield(genai.RealtimeEvent{Kind: genai.RealtimeEventTranscriptInput, Content: genai.RealtimeContent{Text: s.text, Final: true}}, nil) {
			return
		}
		yield(genai.RealtimeEvent{Kind: genai.RealtimeEventTurnDone}, nil)
	}
}

// fakeTranscription is a transcription session whose events the test supplies.
// connected, committed and closed close at ConnectRealtime, Commit and Close.
type fakeTranscription struct {
	opts      []genai.RealtimeOption
	connected chan struct{}
	events    chan genai.RealtimeEvent
	failure   chan error
	committed chan struct{}
	closed    chan struct{}

	mu    sync.Mutex
	audio []byte
}

func newFakeTranscription() *fakeTranscription {
	return &fakeTranscription{connected: make(chan struct{}), events: make(chan genai.RealtimeEvent, 8), failure: make(chan error, 1), committed: make(chan struct{}), closed: make(chan struct{})}
}

func (s *fakeTranscription) Info() genai.RealtimeSessionInfo {
	return genai.RealtimeSessionInfo{InputFormat: genai.AudioFormat{SampleRate: defaultInputSampleRate}, InputModalities: []genai.Modality{genai.ModalityAudio}, TurnDetection: genai.RealtimeTurnManual, Capabilities: genai.RealtimeCapabilities{AudioCommit: true}}
}

func (s *fakeTranscription) Send(_ context.Context, in genai.RealtimeInput) error {
	v, ok := in.(genai.RealtimeInputContent)
	if !ok || v.Validate() != nil || v.Audio == nil && !v.Commit {
		return fmt.Errorf("transcription input %+v", in)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.audio = append(s.audio, v.Audio...)
	if v.Commit {
		close(s.committed)
	}
	return nil
}

func (s *fakeTranscription) Receive(ctx context.Context) iter.Seq2[genai.RealtimeEvent, error] {
	return func(yield func(genai.RealtimeEvent, error) bool) {
		for {
			select {
			case err := <-s.failure:
				yield(genai.RealtimeEvent{}, err)
				return
			case e := <-s.events:
				if !yield(e, nil) {
					return
				}
			case <-ctx.Done():
				yield(genai.RealtimeEvent{}, ctx.Err())
				return
			case <-s.closed:
				yield(genai.RealtimeEvent{}, net.ErrClosed)
				return
			}
		}
	}
}

func (s *fakeTranscription) Close() error {
	close(s.closed)
	return nil
}

// interim replaces the provider's revisable hypothesis.
func (s *fakeTranscription) interim(text string) {
	s.events <- genai.RealtimeEvent{Kind: genai.RealtimeEventTranscriptInputInterim, Content: genai.RealtimeContent{Text: text}}
}

// delta appends to the transcript of the current segment.
func (s *fakeTranscription) delta(text string) {
	s.events <- genai.RealtimeEvent{Kind: genai.RealtimeEventTranscriptInput, Content: genai.RealtimeContent{Text: text}}
}

// final completes the segment and, when done, the turn. Empty text sends no
// transcript, as genai does for silence.
func (s *fakeTranscription) final(text string, done bool) {
	if text != "" {
		s.events <- genai.RealtimeEvent{Kind: genai.RealtimeEventTranscriptInput, Content: genai.RealtimeContent{Text: text, Final: true}}
	}
	if done {
		s.events <- genai.RealtimeEvent{Kind: genai.RealtimeEventTurnDone}
	}
}

// audioOption returns the session's RealtimeOptionAudio after connect.
func (s *fakeTranscription) audioOption(t *testing.T) *genai.RealtimeOptionAudio {
	<-s.connected
	if !slices.Contains(s.opts, genai.RealtimeOption(genai.RealtimeOptionTranscription{})) {
		t.Fatalf("options %v open no transcription session", s.opts)
	}
	for _, o := range s.opts {
		if v, ok := o.(*genai.RealtimeOptionAudio); ok {
			return v
		}
	}
	t.Fatalf("options %v carry no audio settings", s.opts)
	return nil
}

func newLiveTestSession(t *testing.T, a *liveASR, lang string) (*localStackSession, *captureSink, *fakeConversation) {
	sink := &captureSink{changed: make(chan struct{}, 1)}
	conv := &fakeConversation{}
	s := (&localStackRuntime{log: testlog.New(t), liveASR: a}).newSession(t.Context(), "live", sink, true)
	s.conv = conv
	s.language = lang
	t.Cleanup(func() {
		if err := s.close(); err != nil {
			t.Error(err)
		}
	})
	return s, sink, conv
}

// startSpeech and endSpeech feed PCM at the session's microphone rate.
func startSpeech(t *testing.T, s *localStackSession) {
	if err := s.acceptMicPCM(t.Context(), loudPCMAt(s.inputSampleRate(), 200)); err != nil {
		t.Fatal(err)
	}
}

func endSpeech(t *testing.T, s *localStackSession) {
	if err := s.acceptMicPCM(t.Context(), make([]byte, s.inputSampleRate()*2*(vadSilenceHangoverMS+vadFrameMS)/1000)); err != nil {
		t.Fatal(err)
	}
}

// newTestLocalStackASR builds cfg's recognizer, whose Server must be a URL;
// the recognizer's runtime closes when t ends.
func newTestLocalStackASR(t *testing.T, cfg *voicegateway.ASRConfig) *liveASR {
	a, runtime, err := newLocalStackASR(t.Context(), cfg, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := runtime.Close(); err != nil {
			t.Error(err)
		}
	})
	return a
}

// fakeBatch is a transcriber that records each call and answers with text or
// err.
type fakeBatch struct {
	text string
	err  error

	mu    sync.Mutex
	calls []batchCall
}

func (b *fakeBatch) Transcribe(_ context.Context, audio genai.Doc, language string) (string, error) {
	wav, err := io.ReadAll(audio.Src)
	if err != nil {
		return "", err
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.calls = append(b.calls, batchCall{filename: audio.Filename, language: language, wav: wav})
	return b.text, b.err
}

func (b *fakeBatch) received() []batchCall {
	b.mu.Lock()
	defer b.mu.Unlock()
	return slices.Clone(b.calls)
}

type batchCall struct {
	filename, language string
	wav                []byte
}

// uploadServer answers each multipart transcription upload at path with the
// transcript " Bonjour. ".
// It reports each upload's text fields, plus "rate", the sample rate of its WAV
// file.
func uploadServer(t *testing.T, path string) (srv *httptest.Server, received <-chan map[string]string) {
	uploads := make(chan map[string]string, 1)
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != path {
			t.Errorf("unexpected request %s", r.URL.Path)
		}
		form, err := r.MultipartReader()
		if err != nil {
			t.Error(err)
			return
		}
		fields := map[string]string{}
		for part, err := form.NextPart(); err == nil; part, err = form.NextPart() {
			data, err := io.ReadAll(part)
			if err != nil {
				t.Error(err)
				return
			}
			if part.FormName() != "file" {
				fields[part.FormName()] = string(data)
			} else if len(data) >= 28 {
				fields["rate"] = strconv.Itoa(int(binary.LittleEndian.Uint32(data[24:28])))
			}
		}
		uploads <- fields
		_, _ = io.WriteString(w, `{"text":" Bonjour. "}`)
	}))
	t.Cleanup(srv.Close)
	return srv, uploads
}

// liveTexts returns the nonempty texts of the captured messages of kind.
func liveTexts(t *testing.T, sink *captureSink, kind voicev3.MessageKind) []string {
	sink.mu.Lock()
	defer sink.mu.Unlock()
	var out []string
	for _, raw := range sink.msgs {
		var msg struct {
			Kind voicev3.MessageKind `json:"kind"`
			Text string              `json:"text"`
		}
		if err := json.Unmarshal(raw, &msg); err != nil {
			t.Fatal(err)
		}
		if msg.Kind == kind && msg.Text != "" {
			out = append(out, msg.Text)
		}
	}
	return out
}

func TestLiveASR(t *testing.T) {
	t.Parallel()
	t.Run("checkLanguage", func(t *testing.T) {
		t.Parallel()
		p := &fakeTranscriber{}
		t.Run("valid", func(t *testing.T) {
			t.Parallel()
			for _, tc := range []struct{ model, lang string }{
				{"ggml-org/Voxtral-Mini-4B-Realtime-2602-GGUF:Q4_K_M", "fr"},
				{"LiquidAI/LFM3-Audio-2B-GGUF:Q4_K_M", "en"},
				// Without a declaration, the provider rejects at connect.
				{"gpt-live-transcribe", "ja"},
			} {
				if err := newLiveASR(p, tc.model).checkLanguage(tc.lang); err != nil {
					t.Errorf("%s %s: %v", tc.model, tc.lang, err)
				}
			}
		})
		t.Run("error", func(t *testing.T) {
			t.Parallel()
			for _, tc := range []struct{ model, lang, want string }{
				{"ggml-org/Voxtral-Mini-4B-Realtime-2602-GGUF:Q4_K_M", "th", "ggml-org/Voxtral-Mini-4B-Realtime-2602-GGUF does not support Thai"},
				{"LiquidAI/LFM3-Audio-2B-GGUF:Q4_K_M", "fr", "LiquidAI/LFM3-Audio-2B-GGUF does not support French"},
				{"LiquidAI/LFM3-Audio-2B-GGUF/LFM3-Audio-2B-Q4_K_M.gguf", "fr", "LiquidAI/LFM3-Audio-2B-GGUF does not support French"},
			} {
				err := newLiveASR(p, tc.model).checkLanguage(tc.lang)
				if _, ok := errors.AsType[*unsupportedLanguageError](err); !ok || err.Error() != tc.want {
					t.Errorf("%s %s: %v, want %q", tc.model, tc.lang, err, tc.want)
				}
			}
		})
	})
	t.Run("transcribe", func(t *testing.T) {
		t.Parallel()
		t.Run("valid", func(t *testing.T) {
			t.Parallel()
			for _, tc := range []struct {
				name string
				// speak runs while the user speaks; finish after Commit.
				speak, finish func(*fakeTranscription)
				drafts        []string
				want          string
			}{
				{
					name: "drafts precede the final transcript",
					speak: func(s *fakeTranscription) {
						s.interim("Hel")
						s.delta("Hello ")
						s.interim("wor")
					},
					finish: func(s *fakeTranscription) { s.final("Hello world.", true) },
					drafts: []string{"Hel", "Hello", "Hello wor"},
					want:   "Hello world.",
				},
				{
					name:   "a session without drafts yields only the final transcript",
					speak:  func(*fakeTranscription) {},
					finish: func(s *fakeTranscription) { s.final("Only final.", true) },
					want:   "Only final.",
				},
				{
					name: "a revising final segment refreshes the draft and accumulates",
					speak: func(s *fakeTranscription) {
						s.delta(" One")
						s.final(" One. ", false)
						s.delta("Two")
					},
					finish: func(s *fakeTranscription) { s.final("Two. ", true) },
					drafts: []string{"One", "One.", "One. Two"},
					want:   "One. Two.",
				},
			} {
				t.Run(tc.name, func(t *testing.T) {
					t.Parallel()
					session := newFakeTranscription()
					sessions := make(chan *fakeTranscription, 1)
					sessions <- session
					s, sink, conv := newLiveTestSession(t, newFakeLiveASR(sessions), "en")
					startSpeech(t, s)
					<-session.connected
					tc.speak(session)
					if n := len(tc.drafts); n != 0 {
						waitLiveDraft(t, sink, tc.drafts[n-1])
					}
					if conv.userCalls() != 0 {
						t.Fatal("a draft reached the LLM")
					}
					endSpeech(t, s)
					<-session.committed
					tc.finish(session)
					waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, tc.want, 1)
					if err := s.turns.Wait(); err != nil {
						t.Fatal(err)
					}
					<-session.closed
					if got := liveTexts(t, sink, voicev3.MessageKindTranscriptDraft); !slices.Equal(got, tc.drafts) {
						t.Errorf("drafts %q, want %q", got, tc.drafts)
					}
					if got := liveTexts(t, sink, voicev3.MessageKindTranscriptDelta); !slices.Equal(got, []string{tc.want}) {
						t.Errorf("transcripts %q, want %q", got, tc.want)
					}
					if conv.userCalls() != 1 {
						t.Errorf("committed turns: %d", conv.userCalls())
					}
				})
			}
		})
		t.Run("error", func(t *testing.T) {
			t.Parallel()
			for name, fail := range map[string]func(*fakeTranscription){
				"turn done before input ended": func(s *fakeTranscription) { s.final("early", true) },
				"provider error": func(s *fakeTranscription) {
					s.events <- genai.RealtimeEvent{Kind: genai.RealtimeEventError, Error: &genai.RealtimeError{Message: "failed"}}
				},
				"transport":  func(s *fakeTranscription) { s.failure <- errors.New("connection reset") },
				"peer close": func(s *fakeTranscription) { s.failure <- io.EOF },
				"oversize":   func(s *fakeTranscription) { s.interim(strings.Repeat("x", 65537)) },
			} {
				t.Run(name, func(t *testing.T) {
					t.Parallel()
					session := newFakeTranscription()
					sessions := make(chan *fakeTranscription, 1)
					sessions <- session
					s, sink, conv := newLiveTestSession(t, newFakeLiveASR(sessions), "en")
					startSpeech(t, s)
					<-session.connected
					fail(session)
					waitLiveMessage(t, sink, voicev3.MessageKindError, "", 1)
					<-session.closed
					if err := s.turns.Wait(); err != nil {
						t.Fatal(err)
					}
					if conv.userCalls() != 0 || len(liveTexts(t, sink, voicev3.MessageKindTranscriptDelta)) != 0 {
						t.Fatal("failed input reached the conversation")
					}
				})
			}
		})

		t.Run("input language", func(t *testing.T) {
			t.Parallel()
			for _, tc := range []struct {
				name  string
				score scoreboard.Score
				want  string
			}{
				{"llama.cpp declines", llamacpp.Scoreboard(), ""},
				{"gemini accepts", gemini.Scoreboard(), "fr"},
				{"unqualified provider receives it", scoreboard.Score{}, "fr"},
			} {
				t.Run(tc.name, func(t *testing.T) {
					t.Parallel()
					session := newFakeTranscription()
					sessions := make(chan *fakeTranscription, 1)
					sessions <- session
					s, _, _ := newLiveTestSession(t, newLiveASR(&fakeTranscriber{score: tc.score, sessions: sessions}, "model"), "fr")
					startSpeech(t, s)
					audio := session.audioOption(t)
					if audio.InputLanguage != tc.want || audio.InputFormat.SampleRate != defaultInputSampleRate {
						t.Fatalf("audio option %+v, want language %q at %d Hz", audio, tc.want, defaultInputSampleRate)
					}
				})
			}
		})

		t.Run("providers", func(t *testing.T) {
			t.Parallel()
			// The native peers prove that each concrete client accepts the
			// adapter's options and delivers its transcript.
			peer := func(t *testing.T, run func(context.Context, *websocket.Conn)) string {
				srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					ws, err := websocket.Accept(w, r, nil)
					if err != nil {
						t.Error(err)
						return
					}
					t.Cleanup(func() {
						if err := ws.CloseNow(); err != nil && !errors.Is(err, net.ErrClosed) {
							t.Error(err)
						}
					})
					run(r.Context(), ws)
				}))
				t.Cleanup(srv.Close)
				return srv.URL
			}
			t.Run("llama.cpp", func(t *testing.T) {
				t.Parallel()
				remote := peer(t, func(ctx context.Context, ws *websocket.Conn) {
					writeRealtimeFixture(t, ctx, ws, `{"type":"session.created","session":{"type":"transcription","audio":{"input":{"format":{"type":"audio/pcm","rate":16000}}}}}`)
					for msg := readRealtimeFixture(t, ctx, ws); msg != nil; msg = readRealtimeFixture(t, ctx, ws) {
						if msg["type"] == "input_audio_buffer.append" {
							break
						}
						t.Errorf("unexpected %v before audio", msg["type"])
					}
					writeRealtimeFixture(t, ctx, ws, `{"type":"conversation.item.input_audio_transcription.delta","item_id":"u","delta":"Revised draft"}`)
					for msg := readRealtimeFixture(t, ctx, ws); msg != nil; msg = readRealtimeFixture(t, ctx, ws) {
						if msg["type"] == "input_audio_buffer.commit" {
							break
						}
					}
					writeRealtimeFixture(t, ctx, ws, `{"type":"conversation.item.input_audio_transcription.completed","item_id":"u","transcript":"Final words."}`)
					_, _, _ = ws.Read(ctx)
				})
				p, err := llamacpp.New(t.Context(), genai.ProviderOptionRemote(remote))
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() {
					if err := p.Close(); err != nil {
						t.Error(err)
					}
				})
				s, sink, _ := newLiveTestSession(t, newLiveASR(p, "ggml-org/Voxtral-Mini-4B-Realtime-2602-GGUF:Q4_K_M"), "fr")
				startSpeech(t, s)
				waitLiveDraft(t, sink, "Revised draft")
				endSpeech(t, s)
				waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Final words.", 1)
				if err := s.turns.Wait(); err != nil {
					t.Fatal(err)
				}
			})
			t.Run("cohere", func(t *testing.T) {
				t.Parallel()
				srv, uploads := uploadServer(t, "/v2/audio/transcriptions")
				target, err := url.Parse(srv.URL)
				if err != nil {
					t.Fatal(err)
				}
				for _, model := range []string{"cohere-transcribe-2.0", "cohere-transcribe-2.0-nano"} {
					p, err := cohere.New(t.Context(), genai.ProviderOptionAPIKey("test-key"), genai.ProviderOptionModel(model), genai.ProviderOptionTransportWrapper(func(next http.RoundTripper) http.RoundTripper {
						return &realtimeTestTransport{base: next, endpoint: target}
					}))
					if err != nil {
						t.Fatal(err)
					}
					t.Cleanup(func() {
						if err := p.Close(); err != nil {
							t.Error(err)
						}
					})
					s, sink, _ := newLiveTestSession(t, newBatchASR(p, p.ModelID(), nil), "fr")
					startSpeech(t, s)
					endSpeech(t, s)
					waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Bonjour.", 1)
					if err := s.turns.Wait(); err != nil {
						t.Fatal(err)
					}
					if got, want := <-uploads, map[string]string{"language": "fr", "model": model, "rate": "16000"}; !reflect.DeepEqual(got, want) {
						t.Errorf("%s upload %v, want %v", model, got, want)
					}
					if drafts := liveTexts(t, sink, voicev3.MessageKindTranscriptDraft); len(drafts) != 0 {
						t.Errorf("%s published drafts %q", model, drafts)
					}
				}
			})
			t.Run("genai provider without a live session", func(t *testing.T) {
				t.Parallel()
				// Ollama's scoreboard qualifies no transcription session, and its
				// client transcribes complete files, so the genai engine batches.
				upload, uploads := uploadServer(t, "/v1/audio/transcriptions")
				target, err := url.Parse(upload.URL)
				if err != nil {
					t.Fatal(err)
				}
				mux := http.NewServeMux()
				mux.HandleFunc("GET /api/version", func(w http.ResponseWriter, _ *http.Request) {
					_, _ = io.WriteString(w, `{"version":"0.40.14"}`)
				})
				mux.Handle("POST /v1/audio/transcriptions", httputil.NewSingleHostReverseProxy(target))
				srv := httptest.NewServer(mux)
				t.Cleanup(srv.Close)
				a := newTestLocalStackASR(t, &voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "ollama", Server: voicegateway.ModelServer(srv.URL), Model: "lfm3-audio"})
				if a.batch == nil {
					t.Fatal("ollama did not route to batch transcription")
				}
				s, sink, _ := newLiveTestSession(t, a, "fr")
				startSpeech(t, s)
				endSpeech(t, s)
				waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Bonjour.", 1)
				if err := s.turns.Wait(); err != nil {
					t.Fatal(err)
				}
				// genai owns Ollama's other form fields.
				if got := <-uploads; got["language"] != "fr" || got["model"] != "lfm3-audio" || got["rate"] != strconv.Itoa(defaultInputSampleRate) {
					t.Errorf("upload %v, want French lfm3-audio at %d Hz", got, defaultInputSampleRate)
				}
			})
			t.Run("crispasr", func(t *testing.T) {
				t.Parallel()
				srv, uploads := uploadServer(t, "/v1/audio/transcriptions")
				a := newTestLocalStackASR(t, &voicegateway.ASRConfig{Engine: voicegateway.ASREngineCrispASR, Model: string(crispasr.Nano), Server: voicegateway.ModelServer(srv.URL)})
				t.Run("valid", func(t *testing.T) {
					t.Parallel()
					s, sink, _ := newLiveTestSession(t, a, "fr")
					startSpeech(t, s)
					endSpeech(t, s)
					waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Bonjour.", 1)
					if err := s.turns.Wait(); err != nil {
						t.Fatal(err)
					}
					if got, want := <-uploads, map[string]string{"language": "fr", "rate": strconv.Itoa(defaultInputSampleRate), "response_format": "json"}; !reflect.DeepEqual(got, want) {
						t.Errorf("upload %v, want %v", got, want)
					}
					if drafts := liveTexts(t, sink, voicev3.MessageKindTranscriptDraft); len(drafts) != 0 {
						t.Errorf("final-only session published drafts %q", drafts)
					}
				})
				t.Run("error", func(t *testing.T) {
					t.Parallel()
					err := a.checkLanguage("th")
					if _, ok := errors.AsType[*unsupportedLanguageError](err); !ok {
						t.Errorf("Thai session: %v, want an unsupported language", err)
					}
				})
			})
			t.Run("nemospeech", func(t *testing.T) {
				t.Parallel()
				t.Run("streaming", func(t *testing.T) {
					t.Parallel()
					// The peer follows NeMo-Speech.cpp's realtime protocol: JSON
					// control messages and binary PCM frames.
					remote := peer(t, func(ctx context.Context, ws *websocket.Conn) {
						writeRealtimeFixture(t, ctx, ws, `{"type":"session.created"}`)
						update := readRealtimeFixture(t, ctx, ws)
						if session, _ := update["session"].(map[string]any); session["language"] != "fr-FR" || session["sample_rate"] != float64(defaultInputSampleRate) {
							t.Errorf("session.update %v, want fr-FR at %d Hz", update, defaultInputSampleRate)
						}
						writeRealtimeFixture(t, ctx, ws, `{"type":"session.updated"}`)
						if typ, _, err := ws.Read(ctx); err != nil || typ != websocket.MessageBinary {
							t.Errorf("first input %v, %v; want binary audio", typ, err)
							return
						}
						writeRealtimeFixture(t, ctx, ws, `{"type":"conversation.item.input_audio_transcription.delta","delta":"Bonjour"}`)
						for {
							typ, data, err := ws.Read(ctx)
							if err != nil {
								t.Error(err)
								return
							}
							if typ == websocket.MessageText && strings.Contains(string(data), "input_audio_buffer.commit") {
								break
							}
						}
						writeRealtimeFixture(t, ctx, ws, `{"type":"conversation.item.input_audio_transcription.completed","transcript":"Bonjour tout le monde."}`)
						writeRealtimeFixture(t, ctx, ws, `{"type":"input_audio_buffer.committed"}`)
						_, _, _ = ws.Read(ctx)
					})
					a := newTestLocalStackASR(t, &voicegateway.ASRConfig{Engine: voicegateway.ASREngineNemoSpeech, Model: string(nemospeech.NemotronASR), Server: voicegateway.ModelServer(remote)})
					if a.provider == nil {
						t.Fatal("Nemotron does not stream")
					}
					s, sink, _ := newLiveTestSession(t, a, "fr")
					startSpeech(t, s)
					waitLiveDraft(t, sink, "Bonjour")
					endSpeech(t, s)
					waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Bonjour tout le monde.", 1)
					if err := s.turns.Wait(); err != nil {
						t.Fatal(err)
					}
				})
				t.Run("final only", func(t *testing.T) {
					t.Parallel()
					srv, uploads := uploadServer(t, "/v1/audio/transcriptions")
					a := newTestLocalStackASR(t, &voicegateway.ASRConfig{Engine: voicegateway.ASREngineNemoSpeech, Model: string(nemospeech.ParakeetTDT), Server: voicegateway.ModelServer(srv.URL)})
					if a.batch == nil {
						t.Fatal("Parakeet TDT does not transcribe in batch")
					}
					s, sink, _ := newLiveTestSession(t, a, "fr")
					startSpeech(t, s)
					endSpeech(t, s)
					waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Bonjour.", 1)
					if err := s.turns.Wait(); err != nil {
						t.Fatal(err)
					}
					// Parakeet TDT detects the language; none is sent.
					if got, want := <-uploads, map[string]string{"rate": strconv.Itoa(defaultInputSampleRate), "response_format": "json"}; !reflect.DeepEqual(got, want) {
						t.Errorf("upload %v, want %v", got, want)
					}
					if drafts := liveTexts(t, sink, voicev3.MessageKindTranscriptDraft); len(drafts) != 0 {
						t.Errorf("final-only session published drafts %q", drafts)
					}
				})
			})
			t.Run("vosk", func(t *testing.T) {
				t.Parallel()
				// The peer follows vosk-server's protocol: a configuration, then
				// one result per binary PCM message and per end of input.
				remote := peer(t, func(ctx context.Context, ws *websocket.Conn) {
					if config := readRealtimeFixture(t, ctx, ws); !reflect.DeepEqual(config, map[string]any{"config": map[string]any{"sample_rate": float64(defaultInputSampleRate)}}) {
						t.Errorf("config %v, want %d Hz", config, defaultInputSampleRate)
					}
					for {
						typ, data, err := ws.Read(ctx)
						if err != nil {
							t.Error(err)
							return
						}
						if typ == websocket.MessageText {
							if string(data) != `{"eof" : 1}` {
								t.Errorf("text message %q", data)
							}
							break
						}
						writeRealtimeFixture(t, ctx, ws, `{"partial" : "turn on"}`)
					}
					writeRealtimeFixture(t, ctx, ws, `{"text" : "turn on the light"}`)
					_, _, _ = ws.Read(ctx)
				})
				c, err := vosk.New(http.DefaultClient, remote, vosk.English)
				if err != nil {
					t.Fatal(err)
				}
				s, sink, _ := newLiveTestSession(t, newLiveASR(c, string(vosk.English)), "en")
				startSpeech(t, s)
				waitLiveDraft(t, sink, "turn on")
				endSpeech(t, s)
				waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "turn on the light", 1)
				if err := s.turns.Wait(); err != nil {
					t.Fatal(err)
				}
			})
			t.Run("connect rejects the language", func(t *testing.T) {
				t.Parallel()
				// genai's Mistral client rejects a language without an ISO-639-1 code
				// before it dials.
				p, err := mistral.New(t.Context(), genai.ProviderOptionAPIKey("test-key"), genai.ProviderOptionModel("voxtral-mini-transcribe-realtime-3"))
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() {
					if err := p.Close(); err != nil {
						t.Error(err)
					}
				})
				s, sink, _ := newLiveTestSession(t, newLiveASR(p, p.ModelID()), "fil")
				startSpeech(t, s)
				endSpeech(t, s)
				waitLiveMessage(t, sink, voicev3.MessageKindError, "", 1)
				if err := s.turns.Wait(); err != nil {
					t.Fatal(err)
				}
				sink.mu.Lock()
				defer sink.mu.Unlock()
				var got []string
				for _, raw := range sink.msgs {
					var msg voicev3.Error
					if err := json.Unmarshal(raw, &msg); err != nil {
						t.Fatal(err)
					}
					if msg.Kind == voicev3.MessageKindError {
						got = append(got, msg.Message)
					}
				}
				if want := []string{"asr: voxtral-mini-transcribe-realtime-3 does not support Filipino"}; !slices.Equal(got, want) {
					t.Errorf("errors %q, want %q", got, want)
				}
			})
			t.Run("mistral", func(t *testing.T) {
				t.Parallel()
				const session = `{"request_id":"r","model":"voxtral-mini-transcribe-realtime-3","audio_format":{"encoding":"pcm_s16le","sample_rate":16000}}`
				remote := peer(t, func(ctx context.Context, ws *websocket.Conn) {
					writeRealtimeFixture(t, ctx, ws, `{"type":"session.created","session":`+session+`}`)
					update := readRealtimeFixture(t, ctx, ws)
					if cfg, _ := update["session"].(map[string]any); cfg["language"] != "fr" || as[map[string]any](t, cfg["audio_format"])["sample_rate"] != float64(defaultInputSampleRate) {
						t.Errorf("session.update %v, want French at %d Hz", update, defaultInputSampleRate)
					}
					writeRealtimeFixture(t, ctx, ws, `{"type":"session.updated","session":`+session+`}`)
					for msg := readRealtimeFixture(t, ctx, ws); msg != nil && msg["type"] != "input_audio.append"; msg = readRealtimeFixture(t, ctx, ws) {
					}
					writeRealtimeFixture(t, ctx, ws, `{"type":"transcription.text.delta","text":"Initial draft"}`)
					for msg := readRealtimeFixture(t, ctx, ws); msg != nil && msg["type"] != "input_audio.end"; msg = readRealtimeFixture(t, ctx, ws) {
					}
					writeRealtimeFixture(t, ctx, ws, `{"type":"transcription.done","text":"Final words."}`)
					_, _, _ = ws.Read(ctx)
				})
				target, err := url.Parse(remote)
				if err != nil {
					t.Fatal(err)
				}
				p, err := mistral.New(t.Context(), genai.ProviderOptionAPIKey("test-key"), genai.ProviderOptionModel("voxtral-mini-transcribe-realtime-3"), genai.ProviderOptionTransportWrapper(func(next http.RoundTripper) http.RoundTripper {
					return &realtimeTestTransport{base: next, endpoint: target}
				}))
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() {
					if err := p.Close(); err != nil {
						t.Error(err)
					}
				})
				s, sink, _ := newLiveTestSession(t, newLiveASR(p, p.ModelID()), "fr")
				startSpeech(t, s)
				waitLiveDraft(t, sink, "Initial draft")
				endSpeech(t, s)
				waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Final words.", 1)
				if err := s.turns.Wait(); err != nil {
					t.Fatal(err)
				}
			})
			t.Run("openai", func(t *testing.T) {
				t.Parallel()
				// OpenAI's transcription session accepts only 24 kHz input.
				const session = `{"id":"sess","type":"transcription","audio":{"input":{"format":{"type":"audio/pcm","rate":24000},"turn_detection":null}}}`
				appended := make(chan []byte, 1)
				remote := peer(t, func(ctx context.Context, ws *websocket.Conn) {
					writeRealtimeFixture(t, ctx, ws, `{"type":"session.created","session":`+session+`}`)
					readRealtimeFixture(t, ctx, ws)
					writeRealtimeFixture(t, ctx, ws, `{"type":"session.updated","session":`+session+`}`)
					var pcm []byte
					for {
						_, data, err := ws.Read(ctx)
						if err != nil {
							t.Error(err)
							return
						}
						var msg struct {
							Type  string `json:"type"`
							Audio []byte `json:"audio"`
						}
						if err := json.Unmarshal(data, &msg); err != nil {
							t.Error(err)
							return
						}
						if msg.Type == "input_audio_buffer.commit" {
							break
						}
						if len(pcm) == 0 {
							writeRealtimeFixture(t, ctx, ws, `{"type":"conversation.item.input_audio_transcription.delta","item_id":"u","delta":"Initial draft"}`)
						}
						pcm = append(pcm, msg.Audio...)
					}
					appended <- pcm
					writeRealtimeFixture(t, ctx, ws, `{"type":"conversation.item.input_audio_transcription.completed","item_id":"u","transcript":"Final words."}`)
					_, _, _ = ws.Read(ctx)
				})
				target, err := url.Parse(remote)
				if err != nil {
					t.Fatal(err)
				}
				p, err := openairesponses.New(t.Context(), genai.ProviderOptionAPIKey("test-key"), genai.ProviderOptionModel("gpt-live-transcribe"), genai.ProviderOptionTransportWrapper(func(next http.RoundTripper) http.RoundTripper {
					return &realtimeTestTransport{base: next, endpoint: target}
				}))
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() {
					if err := p.Close(); err != nil {
						t.Error(err)
					}
				})
				s, sink, _ := newLiveTestSession(t, newLiveASR(p, p.ModelID()), "fr")
				if got := s.inputSampleRate(); got != 24000 {
					t.Fatalf("microphone rate %d Hz, want 24000", got)
				}
				startSpeech(t, s)
				waitLiveDraft(t, sink, "Initial draft")
				endSpeech(t, s)
				waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Final words.", 1)
				if err := s.turns.Wait(); err != nil {
					t.Fatal(err)
				}
				// The microphone PCM reaches the session unresampled.
				if pcm := <-appended; !bytes.HasPrefix(pcm, loudPCMAt(24000, 200)) {
					t.Errorf("session received %d bytes that do not start with the 24 kHz speech", len(pcm))
				}
			})
			t.Run("gemini", func(t *testing.T) {
				t.Parallel()
				remote := peer(t, func(ctx context.Context, ws *websocket.Conn) {
					setup := readRealtimeFixture(t, ctx, ws)
					transcription, _ := setup["setup"].(map[string]any)["inputAudioTranscription"].(map[string]any)
					if codes, _ := transcription["languageCodes"].([]any); !slices.Equal(codes, []any{"fr"}) {
						t.Errorf("input transcription %v, want languageCodes [fr]", transcription)
					}
					writeRealtimeFixture(t, ctx, ws, `{"setupComplete":{}}`)
					for msg := readRealtimeFixture(t, ctx, ws); msg != nil; msg = readRealtimeFixture(t, ctx, ws) {
						if as[map[string]any](t, msg["realtimeInput"])["audio"] != nil {
							break
						}
					}
					writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"interimInputTranscription":{"text":"Initial draft"}}}`)
					for msg := readRealtimeFixture(t, ctx, ws); msg != nil; msg = readRealtimeFixture(t, ctx, ws) {
						if as[map[string]any](t, msg["realtimeInput"])["activityEnd"] != nil {
							break
						}
					}
					writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"inputTranscription":{"text":"Final words."}}}`)
					writeRealtimeFixture(t, ctx, ws, `{"serverContent":{"generationComplete":true}}`)
					_, _, _ = ws.Read(ctx)
				})
				target, err := url.Parse(remote)
				if err != nil {
					t.Fatal(err)
				}
				p, err := gemini.New(t.Context(), genai.ProviderOptionAPIKey("test-key"), genai.ProviderOptionModel("gemini-3.5-transcribe-live"), genai.ProviderOptionTransportWrapper(func(next http.RoundTripper) http.RoundTripper {
					return &realtimeTestTransport{base: next, endpoint: target}
				}))
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() {
					if err := p.Close(); err != nil {
						t.Error(err)
					}
				})
				s, sink, _ := newLiveTestSession(t, newLiveASR(p, p.ModelID()), "fr")
				startSpeech(t, s)
				waitLiveDraft(t, sink, "Initial draft")
				endSpeech(t, s)
				waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Final words.", 1)
				if err := s.turns.Wait(); err != nil {
					t.Fatal(err)
				}
			})
		})
	})
	t.Run("transcribeBatch", func(t *testing.T) {
		t.Parallel()
		t.Run("valid", func(t *testing.T) {
			t.Parallel()
			b := &fakeBatch{text: "Bonjour."}
			s, sink, conv := newLiveTestSession(t, newBatchASR(b, "batch-model", nil), "fr")
			startSpeech(t, s)
			endSpeech(t, s)
			waitLiveMessage(t, sink, voicev3.MessageKindTranscriptDelta, "Bonjour.", 1)
			if err := s.turns.Wait(); err != nil {
				t.Fatal(err)
			}
			calls := b.received()
			if len(calls) != 1 {
				t.Fatalf("%d Transcribe calls, want 1", len(calls))
			}
			c := calls[0]
			// The utterance is speech then the silence that ended it.
			if c.filename != "utterance.wav" || c.language != "fr" || len(c.wav) <= 44 || string(c.wav[:4]) != "RIFF" || string(c.wav[8:16]) != "WAVEfmt " || string(c.wav[36:40]) != "data" ||
				binary.LittleEndian.Uint32(c.wav[24:28]) != defaultInputSampleRate || int(binary.LittleEndian.Uint32(c.wav[40:44])) != len(c.wav)-44 {
				t.Errorf("Transcribe(%q, %d bytes, %q), want one %d Hz WAV utterance in French", c.filename, len(c.wav), c.language, defaultInputSampleRate)
			}
			if drafts := liveTexts(t, sink, voicev3.MessageKindTranscriptDraft); len(drafts) != 0 {
				t.Errorf("batch session published drafts %q", drafts)
			}
			if conv.userCalls() != 1 {
				t.Errorf("committed turns: %d", conv.userCalls())
			}
		})
		t.Run("error", func(t *testing.T) {
			t.Parallel()
			t.Run("oversize", func(t *testing.T) {
				t.Parallel()
				b := &fakeBatch{}
				a := newBatchASR(b, "batch-model", nil)
				s, _, _ := newLiveTestSession(t, a, "fr")
				// A client can send audio faster than real time, so the
				// buffered bytes, not the utterance deadline, bound memory.
				u := &liveUtterance{id: "oversize", ctx: t.Context(), audio: make(chan liveASRAudio, 1)}
				var wg sync.WaitGroup
				wg.Go(func() {
					second := make([]byte, a.rate*2)
					for i := range maxBatchSeconds + 1 {
						select {
						case u.audio <- liveASRAudio{pcm: second, end: i == maxBatchSeconds}:
						case <-t.Context().Done():
							return
						}
					}
				})
				t.Cleanup(wg.Wait)
				want := fmt.Sprintf("utterance exceeds %d seconds", maxBatchSeconds)
				if _, err := a.transcribe(s, u, "fr"); err == nil || err.Error() != want {
					t.Errorf("transcribe = %v, want %q", err, want)
				}
				if n := len(b.received()); n != 0 {
					t.Errorf("%d Transcribe calls, want 0", n)
				}
			})
			for _, tc := range []struct {
				err  error
				want string
			}{
				{errors.New("engine failed"), "asr: engine failed"},
				{fmt.Errorf("transcription language: %w", &base.ErrNotSupported{Options: []string{"Transcribe.language"}}), "asr: batch-model does not support French"},
			} {
				t.Run(tc.want, func(t *testing.T) {
					t.Parallel()
					b := &fakeBatch{err: tc.err}
					s, sink, conv := newLiveTestSession(t, newBatchASR(b, "batch-model", nil), "fr")
					startSpeech(t, s)
					endSpeech(t, s)
					waitLiveMessage(t, sink, voicev3.MessageKindError, "", 1)
					if err := s.turns.Wait(); err != nil {
						t.Fatal(err)
					}
					sink.mu.Lock()
					var got []string
					for _, raw := range sink.msgs {
						var msg voicev3.Error
						if err := json.Unmarshal(raw, &msg); err != nil {
							t.Fatal(err)
						}
						if msg.Kind == voicev3.MessageKindError {
							got = append(got, msg.Message)
						}
					}
					sink.mu.Unlock()
					if !slices.Equal(got, []string{tc.want}) {
						t.Errorf("errors %q, want %q", got, tc.want)
					}
					if n := len(b.received()); n != 1 {
						t.Errorf("%d Transcribe calls, want 1", n)
					}
					if conv.userCalls() != 0 {
						t.Fatal("failed recognition reached the LLM")
					}
				})
			}
		})
	})
}
