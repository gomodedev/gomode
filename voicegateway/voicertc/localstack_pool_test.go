// Tests lazy startup, session pinning, bounded residency, and idle runtime eviction.

package voicertc

import (
	"bytes"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/coder/websocket"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// testRuntime holds the limits Resolve selects when they are omitted.
var testRuntime = voicegateway.RuntimeConfig{IdleTimeoutSeconds: 3600, MaxInstances: 1}

func poolTestConfig(model string) *voicegateway.PipelineConfig {
	return &voicegateway.PipelineConfig{TextOnly: true, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{
		Provider: "openaicompatible", Server: "http://localhost:1/completions", Model: model,
	}}}
}

// waitObservedContext signals when acquire reaches its cancellation select.
type waitObservedContext struct {
	context.Context

	waiting func()
}

func (c *waitObservedContext) Done() <-chan struct{} {
	c.waiting()
	return c.Context.Done()
}

func TestLocalStackPool(t *testing.T) {
	t.Parallel()
	t.Run("native audio defers initialization", func(t *testing.T) {
		t.Parallel()
		p := newLocalStackPool(testlog.New(t), testRuntime)
		b, err := backendForConfig(testlog.New(t), &voicegateway.RealtimeConfig{
			Provider: "llamacpp", Server: "http://localhost:1", Model: "audio-model"}, p)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = b.Close() })
		if len(p.entries) != 1 {
			t.Fatal("native audio bypassed lazy runtime ownership")
		}
		if p.entries[0].loaded != nil {
			t.Fatal("native audio loaded before first use")
		}
	})
	t.Run("native audio lifecycle", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			p := newLocalStackPool(testlog.New(t), voicegateway.RuntimeConfig{IdleTimeoutSeconds: 10, MaxInstances: 1})
			b := p.realtimeBackend(&voicegateway.RealtimeConfig{
				Provider: "llamacpp", Server: "http://localhost:1", Model: "audio-model", Slots: 1})
			t.Cleanup(func() { _ = b.Close() })
			var logs bytes.Buffer
			b.lazy.log = slog.New(slog.NewJSONHandler(&logs, nil))
			sink := &realtimeEventSink{events: make(chan struct{}, 1)}
			s, err := b.lazy.connect(t.Context(), "native", sink, false)
			if err != nil {
				t.Fatal(err)
			}
			// Admission failures must release their pool lease as well.
			if _, err := b.lazy.connect(t.Context(), "excess", sink, false); err == nil {
				t.Fatal("accepted excess native session")
			}
			time.Sleep(20 * time.Second)
			synctest.Wait()
			if b.lazy.loaded == nil {
				t.Fatal("evicted an active native session")
			}
			if err := s.close(); err != nil {
				t.Fatal(err)
			}
			time.Sleep(11 * time.Second)
			synctest.Wait()
			if b.lazy.loaded != nil {
				t.Fatal("native runtime survived idle expiry")
			}
			var messages []string
			dec := jsontext.NewDecoder(&logs)
			for dec.PeekKind() != 0 {
				var record struct {
					Message string `json:"msg"`
				}
				if err := json.UnmarshalDecode(dec, &record); err != nil {
					t.Fatal(err)
				}
				messages = append(messages, record.Message)
			}
			if !slices.Equal(messages, []string{"voicertc: starting local stack", "voicertc: local stack started", "voicertc: local stack stopped"}) {
				t.Fatalf("native lifecycle logs: %v", messages)
			}
		})
	})
	t.Run("native audio shares capacity with text", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			p := newLocalStackPool(testlog.New(t), testRuntime)
			a := p.realtimeBackend(&voicegateway.RealtimeConfig{
				Provider: "llamacpp", Server: "http://localhost:1", Model: "audio-model", Slots: 1})
			b := p.backend(poolTestConfig("text"))
			t.Cleanup(func() { _ = a.Close(); _ = b.Close() })
			if _, err := a.lazy.acquire(t.Context()); err != nil {
				t.Fatal(err)
			}
			done := make(chan error, 1)
			lb := stackVariant(t, b, clientSpeechConfig())
			go func() { _, err := lb.acquire(t.Context()); done <- err }()
			synctest.Wait()
			select {
			case err := <-done:
				t.Fatalf("text bypassed native capacity reservation: %v", err)
			default:
			}
			a.lazy.release()
			if err := <-done; err != nil {
				t.Fatal(err)
			}
			stackVariant(t, b, clientSpeechConfig()).release()
			if a.lazy.loaded != nil {
				t.Fatal("idle native runtime was not evicted for text")
			}
		})
	})
	t.Run("progress survives eviction before acquisition", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			p := newLocalStackPool(testlog.New(t), testRuntime)
			a, b := p.backend(poolTestConfig("one")), p.backend(poolTestConfig("two"))
			t.Cleanup(func() { _ = a.Close(); _ = b.Close() })
			if _, err := stackVariant(t, a, clientSpeechConfig()).acquire(t.Context()); err != nil {
				t.Fatal(err)
			}
			stackVariant(t, a, clientSpeechConfig()).release()
			sink := &barrierSink{messages: make(chan []byte, 10)}
			acquired := make(chan struct{})
			finished := make(chan error, 1)
			la := stackVariant(t, a, clientSpeechConfig())
			go func() { finished <- la.reportStartupProgress(t.Context(), sink, acquired) }()
			// The monitor has observed a cached backend; acquisition has not
			// pinned it yet. A competing choice can evict it in this interval.
			synctest.Wait()
			select {
			case err := <-finished:
				t.Fatalf("monitor ended before acquisition: %v", err)
			default:
			}
			if _, err := stackVariant(t, b, clientSpeechConfig()).acquire(t.Context()); err != nil {
				t.Fatal(err)
			}
			time.Sleep(5 * time.Second)
			var msg voicev3.SessionStatus
			if err := json.Unmarshal(<-sink.messages, &msg); err != nil {
				t.Fatal(err)
			}
			if msg.Message != "Server is waiting for a free voice model slot…" {
				t.Fatalf("progress = %+v", msg)
			}
			stackVariant(t, b, clientSpeechConfig()).release()
			if _, err := stackVariant(t, a, clientSpeechConfig()).acquire(t.Context()); err != nil {
				t.Fatal(err)
			}
			t.Cleanup(stackVariant(t, a, clientSpeechConfig()).release)
			close(acquired)
			if err := <-finished; err != nil {
				t.Fatal(err)
			}
		})
	})
	t.Run("worker exit replaces the stack", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			p := newLocalStackPool(testlog.New(t), testRuntime)
			b := p.backend(poolTestConfig("crash"))
			t.Cleanup(func() { _ = b.Close() })
			l := stackVariant(t, b, clientSpeechConfig())
			first := &captureSink{}
			worker := &fakeServer{done: make(chan struct{})}
			// The surviving worker stops only after the session learned why.
			var notifiedFirst atomic.Bool
			survivor := &fakeServer{done: make(chan struct{}), stopping: func() { notifiedFirst.Store(first.wasCanceled()) }}
			crashed := &localStackRuntime{log: testlog.New(t), llm: echoLLM{}, runtime: joinClosers(worker, survivor)}
			var logs bytes.Buffer
			l.log = slog.New(slog.NewJSONHandler(&logs, nil))
			p.mu.Lock()
			l.cancel = func(error) {}
			l.watchLocked(crashed, managedServers(crashed.runtime))
			p.mu.Unlock()
			setup := mustGatewayServerMessage(&voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
			s := b.newTextSession(t.Context(), "first", first)
			if err := s.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			worker.exit(errors.New("signal: killed"))
			synctest.Wait()
			if l.loaded != nil {
				t.Fatal("crashed stack stayed loaded")
			}
			select {
			case <-survivor.Done():
			default:
				t.Fatal("surviving worker kept running")
			}
			if !notifiedFirst.Load() {
				t.Fatal("surviving worker stopped before the attached session ended")
			}
			var record struct {
				Message string `json:"msg"`
				Err     string `json:"err"`
			}
			dec := jsontext.NewDecoder(&logs)
			if err := json.UnmarshalDecode(dec, &record); err != nil {
				t.Fatal(err)
			}
			if record.Message != "voicertc: local stack worker exited" || record.Err != "signal: killed" || dec.PeekKind() != 0 {
				t.Fatalf("crash log = %+v, more=%v", record, dec.PeekKind() != 0)
			}
			var report voicev3.Error
			first.mu.Lock()
			err := json.Unmarshal(first.msgs[len(first.msgs)-1], &report)
			first.mu.Unlock()
			if err != nil {
				t.Fatal(err)
			}
			if report.Kind != voicev3.MessageKindError || report.Message != "local stack: model worker exited unexpectedly" || report.Recoverable || !first.wasCanceled() {
				t.Fatalf("attached session got %+v, canceled=%v", report, first.wasCanceled())
			}
			next := b.newTextSession(t.Context(), "next", &captureSink{})
			if err := next.acceptClientMessage(t.Context(), setup); err != nil {
				t.Fatal(err)
			}
			if l.loaded == nil || l.loaded == crashed {
				t.Fatal("next session did not load a fresh stack")
			}
			if err := s.close(); err != nil {
				t.Fatal(err)
			}
			if err := next.close(); err != nil {
				t.Fatal(err)
			}
			if l.users != 0 || l.timer == nil {
				t.Fatal("closing both sessions did not leave the fresh stack idle")
			}
		})
	})
	t.Run("progress names the loading step at once and repeats it", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			p := newLocalStackPool(testlog.New(t), testRuntime)
			a := p.backend(poolTestConfig("one"))
			l := stackVariant(t, a, clientSpeechConfig())
			// Hold the stack in its loading state, as acquire does while starting.
			p.mu.Lock()
			l.loading = &stackLoad{done: make(chan struct{})}
			p.mu.Unlock()
			t.Cleanup(func() {
				p.mu.Lock()
				close(l.loading.done)
				l.loading = nil
				p.mu.Unlock()
				_ = a.Close()
			})
			sink := &barrierSink{messages: make(chan []byte, 10)}
			acquired := make(chan struct{})
			finished := make(chan error, 1)
			go func() { finished <- l.reportStartupProgress(t.Context(), sink, acquired) }()
			next := func() string {
				var msg voicev3.SessionStatus
				if err := json.Unmarshal(<-sink.messages, &msg); err != nil {
					t.Fatal(err)
				}
				return msg.Message
			}
			if got := next(); got != "Server is starting voice models…" {
				t.Fatalf("initial progress = %q", got)
			}
			start := time.Now()
			reportStartupStage(context.WithValue(t.Context(), startupStageKey{}, l.setStage), "Preparing llama.cpp v1…")
			if got := next(); got != "Preparing llama.cpp v1…" || time.Since(start) != 0 {
				t.Fatalf("stage = %q after %s, want it at once", got, time.Since(start))
			}
			if got := next(); got != "Preparing llama.cpp v1…" || time.Since(start) != 5*time.Second {
				t.Fatalf("heartbeat = %q after %s, want the stage after 5s", got, time.Since(start))
			}
			close(acquired)
			if err := <-finished; err != nil {
				t.Fatal(err)
			}
		})
	})
	t.Run("text disconnect ends the session during cold startup", func(t *testing.T) {
		t.Parallel()
		for _, action := range []string{"disconnect", "overflow", "overflow-disconnect", "session.close"} {
			t.Run(action, func(t *testing.T) {
				t.Parallel()
				ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
				t.Cleanup(cancel)
				started := make(chan struct{}, 1)
				model := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
					started <- struct{}{}
					<-r.Context().Done()
				}))
				t.Cleanup(model.Close)
				p := newLocalStackPool(testlog.New(t), testRuntime)
				b := p.backend(&voicegateway.PipelineConfig{TextOnly: true, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServer(model.URL), Model: "chat"}}})
				t.Cleanup(func() { _ = b.Close() })
				done := make(chan error, 1)
				logDir := t.TempDir()
				server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					done <- serveTextSession(r.Context(), testlog.New(t), w, r, "cancel-loading", logDir, b)
				}))
				t.Cleanup(server.Close)
				conn, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(server.URL, "http"), nil)
				if resp != nil && resp.Body != nil {
					_ = resp.Body.Close()
				}
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = conn.CloseNow() })
				writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
				expectKind(t, ctx, conn, voicev3.MessageKindSessionStatus)
				select {
				case <-started:
				case <-ctx.Done():
					t.Fatal("provider did not start")
				}
				if action != "disconnect" {
					writeMessage(t, ctx, conn, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})
					if action == "session.close" {
						writeMessage(t, ctx, conn, voicev3.SessionClose{Kind: voicev3.MessageKindSessionClose})
					} else {
						writeMessage(t, ctx, conn, voicev3.ContextUpdate{Kind: voicev3.MessageKindContextUpdate})
					}
				}
				if action == "disconnect" || action == "overflow-disconnect" {
					if err := conn.CloseNow(); err != nil {
						t.Fatal(err)
					}
				}
				select {
				case err := <-done:
					if !errors.Is(err, context.Canceled) {
						t.Fatalf("startup = %v", err)
					}
				case <-ctx.Done():
					t.Fatal("disconnected text session kept waiting on startup")
				}
			})
		}
	})
	t.Run("startup outlives the session that began it", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		started, ready := make(chan struct{}, 1), make(chan struct{})
		model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			select {
			case started <- struct{}{}:
			default:
			}
			select {
			case <-ready:
			case <-r.Context().Done():
				return
			}
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"status":"ok"}`))
		}))
		t.Cleanup(model.Close)
		p := newLocalStackPool(testlog.New(t), testRuntime)
		b := p.backend(&voicegateway.PipelineConfig{TextOnly: true, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServer(model.URL), Model: "chat"}}})
		t.Cleanup(func() { _ = b.Close() })
		l := stackVariant(t, b, clientSpeechConfig())
		sessionCtx, leave := context.WithCancel(ctx)
		done := make(chan error, 1)
		go func() { _, err := l.acquire(sessionCtx); done <- err }()
		select {
		case <-started:
		case <-ctx.Done():
			t.Fatal("startup did not begin")
		}
		leave()
		if err := <-done; !errors.Is(err, context.Canceled) {
			t.Fatalf("departed session = %v", err)
		}
		close(ready)
		var loaded backendConnector
		for {
			p.mu.Lock()
			users, idle, changed := l.users, l.timer != nil, p.changed
			loaded = l.loaded
			p.mu.Unlock()
			if loaded != nil {
				if users != 0 || !idle {
					t.Fatalf("unattended stack: users=%d idle=%v", users, idle)
				}
				break
			}
			select {
			case <-changed:
			case <-ctx.Done():
				t.Fatal("startup stopped with its session")
			}
		}
		again, err := l.acquire(ctx)
		if err != nil || again != loaded {
			t.Fatalf("reconnect = %p, %v; want the stack started for the departed session", again, err)
		}
		l.release()
	})
	t.Run("another choice preempts only an unattended startup", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		started, aborted := make(chan struct{}, 1), make(chan struct{})
		model := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
			started <- struct{}{}
			<-r.Context().Done()
			close(aborted)
		}))
		t.Cleanup(model.Close)
		p := newLocalStackPool(testlog.New(t), testRuntime)
		slow := p.backend(&voicegateway.PipelineConfig{TextOnly: true, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServer(model.URL), Model: "chat"}}})
		other := p.backend(poolTestConfig("other"))
		t.Cleanup(func() { _ = slow.Close(); _ = other.Close() })
		l, next := stackVariant(t, slow, clientSpeechConfig()), stackVariant(t, other, clientSpeechConfig())
		sessionCtx, leave := context.WithCancel(ctx)
		done := make(chan error, 1)
		go func() { _, err := l.acquire(sessionCtx); done <- err }()
		select {
		case <-started:
		case <-ctx.Done():
			t.Fatal("startup did not begin")
		}
		// A session waits on the startup, so the other choice waits too.
		waitCtx, stopWaiting := context.WithCancel(ctx)
		t.Cleanup(stopWaiting)
		waiting := make(chan struct{})
		observed := &waitObservedContext{Context: waitCtx, waiting: sync.OnceFunc(func() { close(waiting) })}
		competing := make(chan error, 1)
		go func() { _, err := next.acquire(observed); competing <- err }()
		select {
		case <-waiting:
		case err := <-competing:
			t.Fatalf("other choice failed to wait beside an attended startup: %v", err)
		case <-ctx.Done():
			t.Fatal("other choice did not wait for the occupied slot")
		}
		stopWaiting()
		if err := <-competing; !errors.Is(err, context.Canceled) {
			t.Fatalf("cancel waiting choice: %v", err)
		}
		p.mu.Lock()
		preempted := l.loading.preempted
		p.mu.Unlock()
		if preempted {
			t.Fatal("preempted a startup a session waits on")
		}
		leave()
		if err := <-done; !errors.Is(err, context.Canceled) {
			t.Fatalf("departed session = %v", err)
		}
		if _, err := next.acquire(ctx); err != nil {
			t.Fatalf("other choice after the session left = %v", err)
		}
		t.Cleanup(next.release)
		select {
		case <-aborted:
		case <-ctx.Done():
			t.Fatal("unattended startup kept running")
		}
		p.mu.Lock()
		resident := l.loaded != nil || l.loading != nil
		p.mu.Unlock()
		if resident {
			t.Fatal("preempted choice kept its slot")
		}
	})
	t.Run("progress while waiting for capacity", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			p := newLocalStackPool(testlog.New(t), testRuntime)
			a, b := p.backend(poolTestConfig("one")), p.backend(poolTestConfig("two"))
			t.Cleanup(func() { _ = a.Close(); _ = b.Close() })
			if _, err := stackVariant(t, a, clientSpeechConfig()).acquire(t.Context()); err != nil {
				t.Fatal(err)
			}
			sink := &barrierSink{messages: make(chan []byte, 10)}
			done := make(chan error, 1)
			go func() {
				s := b.newTextSession(t.Context(), "waiting", sink)
				err := s.acceptClientMessage(t.Context(), mustGatewayServerMessage(&voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup}))
				done <- errors.Join(err, s.close())
			}()
			for range 3 {
				var msg voicev3.SessionStatus
				if err := json.Unmarshal(<-sink.messages, &msg); err != nil {
					t.Fatal(err)
				}
				if msg.Kind != voicev3.MessageKindSessionStatus || msg.Message != "Server is waiting for a free voice model slot…" {
					t.Fatalf("status = %+v", msg)
				}
				if sink.isReady() {
					t.Fatal("waiting session reported ready")
				}
			}
			stackVariant(t, a, clientSpeechConfig()).release()
			if err := <-done; err != nil {
				t.Fatal(err)
			}
		})
	})
	t.Run("concurrent cold loads and shutdown", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
		t.Cleanup(cancel)
		started := make(chan struct{}, 2)
		server := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
			started <- struct{}{}
			<-r.Context().Done()
		}))
		t.Cleanup(server.Close)
		p := newLocalStackPool(testlog.New(t), voicegateway.RuntimeConfig{IdleTimeoutSeconds: 3600, MaxInstances: 2})
		cfg := voicegateway.PipelineConfig{TextOnly: true, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServer(server.URL), Model: "chat"}}}
		a, b := p.backend(&cfg), p.backend(&cfg)
		t.Cleanup(func() { _ = a.Close(); _ = b.Close() })
		select {
		case <-started:
			t.Fatal("provider contacted before first use")
		default:
		}
		done := make(chan error, 2)
		la := stackVariant(t, a, clientSpeechConfig())
		lb := stackVariant(t, b, clientSpeechConfig())
		go func() { _, err := la.acquire(ctx); done <- err }()
		go func() { _, err := lb.acquire(ctx); done <- err }()
		for range 2 {
			select {
			case <-started:
			case <-ctx.Done():
				t.Fatal("cold loads did not run concurrently")
			}
		}
		if err := a.Close(); err != nil {
			t.Fatal(err)
		}
		if err := b.Close(); err != nil {
			t.Fatal(err)
		}
		for range 2 {
			if err := <-done; err == nil {
				t.Fatal("shutdown accepted a loading stack")
			}
		}
	})
	t.Run("reuse and idle expiry", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			p := newLocalStackPool(testlog.New(t), voicegateway.RuntimeConfig{IdleTimeoutSeconds: 10, MaxInstances: 1})
			b := p.backend(poolTestConfig("one"))
			t.Cleanup(func() { _ = b.Close() })
			if stackVariant(t, b, clientSpeechConfig()).loaded != nil {
				t.Fatal("backend loaded before first use")
			}
			first, err := stackVariant(t, b, clientSpeechConfig()).acquire(t.Context())
			if err != nil {
				t.Fatal(err)
			}
			rec := &lifecycleRecorder{}
			runtime := as[*localStackRuntime](t, first)
			runtime.runtime = joinClosers(runtime.runtime, recordingBackendRuntime{rec: rec})
			stackVariant(t, b, clientSpeechConfig()).release()
			time.Sleep(9 * time.Second)
			again, err := stackVariant(t, b, clientSpeechConfig()).acquire(t.Context())
			if err != nil || again != first {
				t.Fatalf("warm acquire = %p, %v", again, err)
			}
			time.Sleep(20 * time.Second)
			synctest.Wait()
			if len(rec.snapshot()) != 0 {
				t.Fatal("active stack was evicted")
			}
			stackVariant(t, b, clientSpeechConfig()).release()
			time.Sleep(11 * time.Second)
			synctest.Wait()
			if len(rec.snapshot()) != 1 {
				t.Fatal("idle stack was not closed")
			}
			next, err := stackVariant(t, b, clientSpeechConfig()).acquire(t.Context())
			if err != nil || next == first {
				t.Fatalf("cold acquire = %p, %v", next, err)
			}
			stackVariant(t, b, clientSpeechConfig()).release()
		})
	})
	t.Run("capacity pins sessions and evicts idle choices", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			p := newLocalStackPool(testlog.New(t), testRuntime)
			a, b := p.backend(poolTestConfig("one")), p.backend(poolTestConfig("two"))
			t.Cleanup(func() { _ = a.Close(); _ = b.Close() })
			first, err := stackVariant(t, a, clientSpeechConfig()).acquire(t.Context())
			if err != nil {
				t.Fatal(err)
			}
			shared, err := stackVariant(t, a, clientSpeechConfig()).acquire(t.Context())
			if err != nil || shared != first {
				t.Fatalf("shared acquire = %p, %v", shared, err)
			}
			done := make(chan error, 1)
			lb := stackVariant(t, b, clientSpeechConfig())
			go func() { _, err := lb.acquire(t.Context()); done <- err }()
			synctest.Wait()
			stackVariant(t, a, clientSpeechConfig()).release()
			synctest.Wait()
			select {
			case err := <-done:
				t.Fatalf("evicted active stack: %v", err)
			default:
			}
			stackVariant(t, a, clientSpeechConfig()).release()
			if err := <-done; err != nil {
				t.Fatal(err)
			}
			if stackVariant(t, a, clientSpeechConfig()).loaded != nil {
				t.Fatal("idle stack retained over capacity")
			}
			stackVariant(t, b, clientSpeechConfig()).release()
		})
	})
	t.Run("failed stop of an evicted choice keeps the new session", func(t *testing.T) {
		t.Parallel()
		p := newLocalStackPool(testlog.New(t), testRuntime)
		a, b := p.backend(poolTestConfig("one")), p.backend(poolTestConfig("two"))
		t.Cleanup(func() { _ = a.Close(); _ = b.Close() })
		evicted := stackVariant(t, a, clientSpeechConfig())
		loaded, err := evicted.acquire(t.Context())
		if err != nil {
			t.Fatal(err)
		}
		evicted.release()
		p.mu.Lock()
		evicted.loaded = failingStop{loaded}
		p.mu.Unlock()
		next := stackVariant(t, b, clientSpeechConfig())
		if _, err := next.acquire(t.Context()); err != nil {
			t.Fatalf("acquire after a failed eviction = %v", err)
		}
		if evicted.loaded != nil {
			t.Fatal("evicted stack retained its slot")
		}
		next.release()
	})
	t.Run("cancel capacity wait", func(t *testing.T) {
		t.Parallel()
		synctest.Test(t, func(t *testing.T) {
			p := newLocalStackPool(testlog.New(t), testRuntime)
			a, b := p.backend(poolTestConfig("one")), p.backend(poolTestConfig("two"))
			t.Cleanup(func() { _ = a.Close(); _ = b.Close() })
			if _, err := stackVariant(t, a, clientSpeechConfig()).acquire(t.Context()); err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithCancel(t.Context())
			done := make(chan error, 1)
			lb := stackVariant(t, b, clientSpeechConfig())
			go func() { _, err := lb.acquire(ctx); done <- err }()
			synctest.Wait()
			cancel()
			if err := <-done; !errors.Is(err, context.Canceled) {
				t.Fatalf("wait = %v", err)
			}
			stackVariant(t, a, clientSpeechConfig()).release()
			if _, err := stackVariant(t, b, clientSpeechConfig()).acquire(t.Context()); err != nil {
				t.Fatal(err)
			}
			stackVariant(t, b, clientSpeechConfig()).release()
		})
	})
	t.Run("retry failed startup", func(t *testing.T) {
		t.Parallel()
		var requests atomic.Int32
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			if requests.Add(1) == 1 {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"status":"ok"}`))
		}))
		t.Cleanup(server.Close)
		p := newLocalStackPool(testlog.New(t), testRuntime)
		b := p.backend(&voicegateway.PipelineConfig{TextOnly: true, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServer(server.URL), Model: "chat"}}})
		t.Cleanup(func() { _ = b.Close() })
		if _, err := stackVariant(t, b, clientSpeechConfig()).acquire(t.Context()); err == nil {
			t.Fatal("unavailable provider loaded")
		}
		if _, err := stackVariant(t, b, clientSpeechConfig()).acquire(t.Context()); err != nil {
			t.Fatal(err)
		}
		stackVariant(t, b, clientSpeechConfig()).release()
	})
}

func TestLocalStackBackend(t *testing.T) {
	t.Parallel()
	t.Run("independent speech stages", func(t *testing.T) {
		t.Parallel()
		for _, mode := range []voicev3.SpeechConfig{
			{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient},
			{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway},
			{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
			{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway},
		} {
			t.Run(string(mode.Input)+"/"+string(mode.Output), func(t *testing.T) {
				t.Parallel()
				ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
				t.Cleanup(cancel)
				b := newTestLocalStackBackend(t, newFixedLiveASR("Hello"), echoLLM{}, longTTS{ms: 1})
				sink := &captureSink{changed: make(chan struct{}, 1)}
				var session backendSession
				var err error
				if mode == clientSpeechConfig() {
					session = b.newTextSession(ctx, "mixed", sink)
				} else {
					session, err = b.connect(ctx, "mixed", sink)
				}
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { _ = session.close() })
				if err := session.acceptClientMessage(ctx, mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &mode})); err != nil {
					t.Fatal(err)
				}
				if !sink.isReady() {
					t.Fatal("configured session did not become ready")
				}
				if mode.Input == voicev3.SpeechLocationClient {
					if err := session.acceptMicPCM(ctx, loudPCM(200)); err == nil {
						t.Fatal("client recognition accepted microphone audio")
					}
					if err := session.acceptClientMessage(ctx, mustJSON(t, voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Hello"})); err != nil {
						t.Fatal(err)
					}
				} else {
					if err := session.acceptMicPCM(ctx, loudPCM(200)); err != nil {
						t.Fatal(err)
					}
					if err := session.acceptMicPCM(ctx, silencePCM(300)); err != nil {
						t.Fatal(err)
					}
				}
				// A recognized utterance reports idle before its turn starts thinking.
				for states := sink.turnStates(); !slices.Contains(states, voicev3.TurnStateThinking) || states[len(states)-1] != voicev3.TurnStateIdle; states = sink.turnStates() {
					select {
					case <-sink.changed:
					case <-ctx.Done():
						t.Fatal(ctx.Err())
					}
				}
				if sink.assistantText() != "echo: Hello" {
					t.Fatalf("assistant text = %q", sink.assistantText())
				}
				if mode.Output == voicev3.SpeechLocationClient {
					if sink.pcmLen() != 0 || slices.Contains(sink.kinds(), voicev3.MessageKindSpeechStarted) || slices.Contains(sink.kinds(), voicev3.MessageKindSpeechEnded) {
						t.Fatal("client synthesis received gateway audio or speech events")
					}
					if mode.Input == voicev3.SpeechLocationGateway {
						before := kindCount(sink.kinds(), voicev3.MessageKindInterrupted)
						if err := session.acceptMicPCM(ctx, loudPCM(200)); err != nil {
							t.Fatal(err)
						}
						if kindCount(sink.kinds(), voicev3.MessageKindInterrupted) != before+1 {
							t.Fatal("new microphone onset did not interrupt client playback after generation idle")
						}
					}
				} else if sink.pcmLen() == 0 || !slices.Contains(sink.kinds(), voicev3.MessageKindSpeechStarted) {
					t.Fatal("gateway synthesis produced no audio")
				}
			})
		}
	})
	t.Run("unused workers never initialize", func(t *testing.T) {
		t.Parallel()
		cfg := voicegateway.PipelineConfig{
			ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "asr", ContextSize: 32768},
			LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "llm"}, ContextSize: 65536},
			TTS: voicegateway.TTSConfig{Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "tts", ContextSize: 32768},
		}
		p := newLocalStackPool(testlog.New(t), testRuntime)
		b := p.backend(&cfg)
		t.Cleanup(func() { _ = b.Close() })
		// The TTS adapter reads the vocabulary of its server at startup.
		tts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			if _, err := io.WriteString(w, `{"tokens":[]}`); err != nil {
				t.Error(err)
			}
		}))
		t.Cleanup(tts.Close)
		for _, tc := range []struct {
			mode   voicev3.SpeechConfig
			models []string
		}{
			{voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway}, []string{"llm", "asr", "tts"}},
			{voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient}, []string{"llm", "asr"}},
			{voicev3.SpeechConfig{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway}, []string{"llm", "tts"}},
			{voicev3.SpeechConfig{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient}, []string{"llm"}},
		} {
			var variant *voicegateway.PipelineConfig
			for _, v := range b.variants {
				if v.speech == tc.mode {
					variant = as[*voicegateway.PipelineConfig](t, v.lazy.cfg)
				}
			}
			if variant == nil {
				t.Fatalf("missing mode %+v", tc.mode)
			}
			var started []string
			models, err := localStackModelsForConfigWithStarter(t.Context(), testlog.New(t), variant, llamaLauncher(func(_ context.Context, model string, _ int) (managedServer, error) {
				started = append(started, model)
				return &fakeManagedLlamaServer{url: tts.URL}, nil
			}))
			if err != nil {
				t.Fatal(err)
			}
			if err := models.runtime.Close(); err != nil {
				t.Fatal(err)
			}
			if !slices.Equal(started, tc.models) {
				t.Fatalf("mode %+v started %v, want %v", tc.mode, started, tc.models)
			}
		}
	})
	t.Run("unsupported setup does not initialize native or composed models", func(t *testing.T) {
		t.Parallel()
		p := newLocalStackPool(testlog.New(t), testRuntime)
		local := p.backend(poolTestConfig("text"))
		native := p.realtimeBackend(&voicegateway.RealtimeConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "must-not-start"})
		t.Cleanup(func() { _ = local.Close(); _ = native.Close() })
		for _, backend := range []backendConnector{local, native} {
			var s backendSession
			var err error
			if backend == local {
				s = local.newTextSession(t.Context(), "invalid", &captureSink{})
			} else {
				s, err = backend.connect(t.Context(), "invalid", &captureSink{})
			}
			if err != nil {
				t.Fatal(err)
			}
			for _, mode := range []voicev3.SpeechConfig{{Input: "invalid"}, {Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway}} {
				if err := s.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &mode})); err == nil {
					t.Fatalf("accepted unsupported mode %+v", mode)
				}
			}
			if err := s.close(); err != nil {
				t.Fatal(err)
			}
		}
		for _, entry := range p.entries {
			if entry.loaded != nil || entry.loading != nil || entry.users != 0 {
				t.Fatal("rejected setup initialized or pinned a runtime")
			}
		}
	})
	t.Run("mixed sessions share bounded residency", func(t *testing.T) {
		t.Parallel()
		// The remote llama.cpp synthesis stage is pinged and tokenized when it
		// loads. The test runs outside a synctest bubble because it dials.
		health := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/tokenize" {
				_, _ = io.WriteString(w, `{"tokens":[]}`)
				return
			}
			_, _ = io.WriteString(w, `{"status":"ok"}`)
		}))
		t.Cleanup(health.Close)
		cfg := poolTestConfig("mixed")
		cfg.TextOnly = false
		cfg.ASR = voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "asr"}
		cfg.TTS = voicegateway.TTSConfig{Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServer(health.URL), Model: "tts", Voice: "voice"}
		p := newLocalStackPool(testlog.New(t), voicegateway.RuntimeConfig{IdleTimeoutSeconds: 3600, MaxInstances: 1})
		b := p.backend(cfg)
		t.Cleanup(func() { _ = b.Close() })
		a, err := b.connect(t.Context(), "input", &captureSink{})
		if err != nil {
			t.Fatal(err)
		}
		if err := a.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient}})); err != nil {
			t.Fatal(err)
		}
		sink := &barrierSink{messages: make(chan []byte, 16)}
		c, err := b.connect(t.Context(), "output", sink)
		if err != nil {
			t.Fatal(err)
		}
		done := make(chan error, 1)
		go func() {
			done <- c.acceptClientMessage(t.Context(), mustGatewayServerMessage(&voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &voicev3.SpeechConfig{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway}}))
		}()
		var status voicev3.SessionStatus
		if err := json.Unmarshal(<-sink.messages, &status); err != nil {
			t.Fatal(err)
		}
		if status.Message != "Server is waiting for a free voice model slot…" {
			t.Fatalf("second mode bypassed pinned capacity: %+v", status)
		}
		if err := a.close(); err != nil {
			t.Fatal(err)
		}
		if err := <-done; err != nil {
			t.Fatal(err)
		}
		active := as[*localStackSession](t, as[*leasedLocalStackSession](t, as[*negotiatedStackSession](t, c).session).backendSession)
		if !active.clientInput || active.clientOutput || active.liveASR != nil || active.tts == nil {
			t.Fatal("second session inherited the first session's stages")
		}
		if err := c.close(); err != nil {
			t.Fatal(err)
		}
	})
}

func TestMixedSpeechCapabilities(t *testing.T) {
	t.Parallel()
	cfg := voicegateway.PipelineConfig{
		ASR:            voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "asr"},
		LLM:            voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "llm"}},
		TTS:            voicegateway.TTSConfig{Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "tts", Voice: "voice"},
		UnavailableTTS: true,
	}
	p := newLocalStackPool(testlog.New(t), testRuntime)
	b := p.backend(&cfg)
	t.Cleanup(func() { _ = b.Close() })
	choice, err := backendChoice(t.Context(), b, "mixed", "Mixed")
	if err != nil {
		t.Fatal(err)
	}
	want := []voicev3.SpeechConfig{
		{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
		{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationClient},
	}
	if !slices.Equal(choice.SpeechModes, want) {
		t.Fatalf("available combinations = %+v", choice.SpeechModes)
	}
	s, err := b.connect(t.Context(), "default", &captureSink{})
	if err != nil {
		t.Fatal(err)
	}
	if err := s.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})); err == nil {
		t.Fatal("unavailable configured default silently changed speech ownership")
	}
	if err := s.close(); err != nil {
		t.Fatal(err)
	}
	for _, entry := range p.entries {
		if entry.loaded != nil {
			t.Fatal("unavailable default loaded a fallback runtime")
		}
	}
}

func TestNativeSpeechNegotiation(t *testing.T) {
	t.Parallel()
	for _, mode := range []voicev3.SpeechConfig{
		{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway},
		{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient},
		{Input: "invalid"},
	} {
		msg := voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, Speech: &mode, Context: voicev3.Context{SystemInstruction: "Test"}}
		var provider realtimeBridgeSession
		if err := provider.setup(&msg); err == nil {
			t.Fatal("native provider accepted client speech without a provider connection")
		}
		var llama llamaRealtimeSession
		if err := llama.setup(&msg); err == nil {
			t.Fatal("native llama accepted client speech without a provider connection")
		}
	}
}

// blockedAdmission models provider admission that has not returned a turn handle.
type blockedAdmission struct {
	fakeConversation

	entered chan struct{}
}

func (c *blockedAdmission) user(ctx context.Context, _ string) (llmStep, error) {
	close(c.entered)
	<-ctx.Done()
	return llmStep{}, ctx.Err()
}

func TestNegotiatedStackSession(t *testing.T) {
	t.Parallel()
	t.Run("close cancels in-progress admission", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
		t.Cleanup(cancel)
		conv := &blockedAdmission{entered: make(chan struct{})}
		b := newTestLocalStackBackend(t, nil, fixedConversationLLM{conv: conv}, nil)
		s := b.newTextSession(ctx, "closing", &captureSink{})
		if err := s.acceptClientMessage(ctx, mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})); err != nil {
			t.Fatal(err)
		}
		admitted := make(chan error, 1)
		go func() {
			admitted <- s.acceptClientMessage(ctx, mustGatewayServerMessage(&voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: "Hello"}))
		}()
		select {
		case <-conv.entered:
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		closed := make(chan error, 1)
		go func() { closed <- s.close() }()
		select {
		case err := <-closed:
			if err != nil {
				t.Fatal(err)
			}
		case <-ctx.Done():
			t.Fatal("close failed to cancel provider admission")
		}
		if err := <-admitted; err != nil {
			t.Fatal(err)
		}
	})
}

func TestIndependentSpeechStages(t *testing.T) {
	t.Parallel()
	t.Run("compose unbundled recognition and language models", func(t *testing.T) {
		t.Parallel()
		requests := make(chan string, 8)
		// Each recognizer is a remote llama.cpp server; its transcription
		// sessions carry no model, so the server reports its own model.
		recognizer := func(model string) string {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/health":
					_, _ = io.WriteString(w, `{"status":"ok"}`)
				case "/v1/realtime":
					ws, err := websocket.Accept(w, r, nil)
					if err != nil {
						t.Error(err)
						return
					}
					defer func() { _ = ws.CloseNow() }()
					ctx := r.Context()
					writeRealtimeFixture(t, ctx, ws, `{"type":"session.created","session":{"type":"transcription","audio":{"input":{"format":{"type":"audio/pcm","rate":16000}}}}}`)
					for msg := readRealtimeFixture(t, ctx, ws); msg != nil && msg["type"] != "input_audio_buffer.commit"; msg = readRealtimeFixture(t, ctx, ws) {
					}
					requests <- "asr:" + model
					writeRealtimeFixture(t, ctx, ws, `{"type":"conversation.item.input_audio_transcription.completed","item_id":"u","transcript":"Hello"}`)
					_, _, _ = ws.Read(ctx)
				default:
					t.Errorf("unexpected request %s", r.URL.Path)
				}
			}))
			t.Cleanup(srv.Close)
			return srv.URL
		}
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch r.URL.Path {
			case "/chat":
				var body struct {
					Model string `json:"model"`
				}
				if err := json.UnmarshalRead(r.Body, &body); err != nil {
					t.Error(err)
					return
				}
				requests <- "llm:" + body.Model
				w.Header().Set("Content-Type", "text/event-stream")
				_, _ = w.Write([]byte("data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"}}]}\n\ndata: [DONE]\n\n"))
			default:
				t.Errorf("unexpected request %s", r.URL.Path)
			}
		}))
		t.Cleanup(server.Close)
		p := newLocalStackPool(testlog.New(t), voicegateway.RuntimeConfig{IdleTimeoutSeconds: 3600, MaxInstances: 1})
		p.recognition = []voicegateway.ASRConfig{
			{ID: "asr-a", Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServer(recognizer("asr-a")), Model: "asr-a"},
			{ID: "asr-b", Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServer(recognizer("asr-b")), Model: "asr-b"},
		}
		for _, model := range []string{"llm-a", "llm-b"} {
			b := p.llmBackend(&voicegateway.LLMConfig{Provider: "openaicompatible", Server: voicegateway.ModelServer(server.URL + "/chat"), Model: model})
			t.Cleanup(func() {
				if err := b.Close(); err != nil {
					t.Error(err)
				}
			})
			for _, a := range p.recognition {
				sink := &realtimeEventSink{events: make(chan struct{}, 1)}
				s, err := b.connect(t.Context(), "independent", sink)
				if err != nil {
					t.Fatal(err)
				}
				setup := voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, RecognitionModelID: a.ID, Speech: &voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationClient}}
				if err := s.acceptClientMessage(t.Context(), mustJSON(t, setup)); err != nil {
					t.Fatal(err)
				}
				if err := s.acceptMicPCM(t.Context(), loudPCM(200)); err != nil {
					t.Fatal(err)
				}
				if err := s.acceptMicPCM(t.Context(), silencePCM(400)); err != nil {
					t.Fatal(err)
				}
				sink.waitForKind(t, voicev3.MessageKindAssistantTextDelta, 1)
				if got := <-requests; got != "asr:"+a.Model {
					t.Fatalf("recognition request = %s", got)
				}
				if got := <-requests; got != "llm:"+model {
					t.Fatalf("language request = %s", got)
				}
				active := as[*localStackSession](t, as[*leasedLocalStackSession](t, as[*negotiatedStackSession](t, s).session).backendSession)
				if active.tts != nil || !active.clientOutput {
					t.Fatal("browser output initialized synthesis")
				}
				if err := s.close(); err != nil {
					t.Fatal(err)
				}
			}
		}
		resident := 0
		for _, l := range p.entries {
			if l.owner != nil {
				resident++
			}
		}
		if resident != 1 {
			t.Fatalf("retained %d dynamic combinations after eviction", resident)
		}
	})
	t.Run("indivisible choices reject overrides before startup", func(t *testing.T) {
		t.Parallel()
		p := newLocalStackPool(testlog.New(t), testRuntime)
		fixed := p.backend(&voicegateway.PipelineConfig{ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "asr", ContextSize: 32768}, LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "llm"}, ContextSize: 65536}})
		native := p.realtimeBackend(&voicegateway.RealtimeConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "audio"})
		t.Cleanup(func() { _ = fixed.Close(); _ = native.Close() })
		for _, b := range []backendConnector{fixed, native} {
			s, err := b.connect(t.Context(), "invalid", &captureSink{})
			if err != nil {
				t.Fatal(err)
			}
			if err := s.acceptClientMessage(t.Context(), mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup, RecognitionModelID: "asr"})); err == nil {
				t.Fatal("accepted stage override on indivisible choice")
			}
			if err := s.close(); err != nil {
				t.Fatal(err)
			}
		}
		for _, l := range p.entries {
			if l.loaded != nil || l.loading != nil {
				t.Fatal("rejected override loaded models")
			}
		}
	})
	t.Run("canceled startup releases dynamic reservation", func(t *testing.T) {
		t.Parallel()
		p := newLocalStackPool(testlog.New(t), testRuntime)
		p.recognition = []voicegateway.ASRConfig{{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "asr", ContextSize: 32768}}
		b := p.llmBackend(&voicegateway.LLMConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "llm", ContextSize: 65536})
		t.Cleanup(func() { _ = b.Close() })
		ctx, cancel := context.WithCancel(t.Context())
		cancel()
		s, err := b.connect(ctx, "canceled", &captureSink{})
		if err != nil {
			t.Fatal(err)
		}
		if err := s.acceptClientMessage(ctx, mustJSON(t, voicev3.SessionSetup{Kind: voicev3.MessageKindSessionSetup})); !errors.Is(err, context.Canceled) {
			t.Fatalf("canceled setup = %v", err)
		}
		if err := s.close(); err != nil {
			t.Fatal(err)
		}
		if len(p.entries) != 1 {
			t.Fatal("canceled startup leaked dynamic entry")
		}
	})
	t.Run("invalid selection never loads models", func(t *testing.T) {
		t.Parallel()
		p := newLocalStackPool(testlog.New(t), testRuntime)
		p.recognition = []voicegateway.ASRConfig{{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "must-not-start", ContextSize: 32768}}
		p.synthesis = []voicegateway.TTSConfig{{Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "must-not-start", ContextSize: 32768}}
		b := p.llmBackend(&voicegateway.LLMConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "must-not-start", ContextSize: 65536})
		t.Cleanup(func() { _ = b.Close() })
		for _, setup := range []voicev3.SessionSetup{
			{RecognitionModelID: "unknown"},
			{SynthesisModelID: "unknown"},
			{RecognitionModelID: "ignored", Speech: &voicev3.SpeechConfig{Input: voicev3.SpeechLocationClient}},
			{SynthesisModelID: "ignored", Speech: &voicev3.SpeechConfig{Output: voicev3.SpeechLocationClient}},
		} {
			s, err := b.connect(t.Context(), "invalid", &captureSink{})
			if err != nil {
				t.Fatal(err)
			}
			setup.Kind = voicev3.MessageKindSessionSetup
			if err := s.acceptClientMessage(t.Context(), mustJSON(t, setup)); err == nil {
				t.Fatal("accepted invalid stage selection")
			}
			if err := s.close(); err != nil {
				t.Fatal(err)
			}
		}
		if len(p.entries) != 1 || p.entries[0].loaded != nil {
			t.Fatal("invalid selection initialized a runtime")
		}
	})
	t.Run("synthesis selection shares and releases cold dynamic entries", func(t *testing.T) {
		t.Parallel()
		p := newLocalStackPool(testlog.New(t), testRuntime)
		p.synthesis = []voicegateway.TTSConfig{
			{ID: "tts-a", Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "tts-a", Voice: "a"},
			{ID: "tts-b", Engine: voicegateway.TTSEngineGenAI, Provider: "llamacpp", Server: "http://localhost:1", Model: "tts-b", Voice: "b"},
		}
		b := p.llmBackend(&voicegateway.LLMConfig{Provider: "openaicompatible", Server: "http://localhost:1/chat", Model: "llm"})
		t.Cleanup(func() { _ = b.Close() })
		speech := voicev3.SpeechConfig{Input: voicev3.SpeechLocationClient, Output: voicev3.SpeechLocationGateway}
		for _, a := range p.synthesis {
			l, err := b.selectStages(speech, &voicev3.SessionSetup{SynthesisModelID: a.ID})
			if err != nil {
				t.Fatal(err)
			}
			cfg := as[*voicegateway.PipelineConfig](t, l.cfg)
			if cfg.TTS.Model != a.Model || cfg.ASR != (voicegateway.ASRConfig{}) || cfg.LLM.Model != "llm" {
				t.Fatalf("composed stages = %+v", cfg)
			}
			same, err := b.selectStages(speech, &voicev3.SessionSetup{SynthesisModelID: a.ID})
			if err != nil {
				t.Fatal(err)
			}
			if same != l {
				t.Fatal("same combination did not share runtime entry")
			}
			same.releaseReference()
			l.releaseReference()
			if len(p.entries) != 1 {
				t.Fatal("cold dynamic combination leaked")
			}
		}
	})
}

// failingStop reports the exit status Windows gives a killed managed server.
type failingStop struct{ backendConnector }

func (f failingStop) Close() error {
	return errors.Join(f.backendConnector.Close(), errors.New("exit status 1"))
}

// fakeServer is a managed server process that exits when the test crashes it
// or when Close stops it.
type fakeServer struct {
	done     chan struct{}
	err      error // Written before done closes.
	stopping func()
}

func (s *fakeServer) Close() error {
	select {
	case <-s.done:
	default:
		if s.stopping != nil {
			s.stopping()
		}
		s.exit(nil)
	}
	return s.err
}

func (s *fakeServer) URL() string { return "http://127.0.0.1:1" }

func (s *fakeServer) Done() <-chan struct{} { return s.done }

func (s *fakeServer) Err() error {
	select {
	case <-s.done:
		return s.err
	default:
		return nil
	}
}

// exit ends the process with err.
func (s *fakeServer) exit(err error) {
	s.err = err
	close(s.done)
}

// closeSignalServer is a managed server whose Close is observable across goroutines.
type closeSignalServer struct{ closed chan struct{} }

func (s *closeSignalServer) URL() string { return "http://localhost:1" }

func (s *closeSignalServer) Close() error {
	close(s.closed)
	return nil
}

func TestLocalStackPoolSharedServers(t *testing.T) {
	t.Parallel()
	t.Run("choice switch keeps servers both choices need", func(t *testing.T) {
		t.Parallel()
		p := newLocalStackPool(testlog.New(t), testRuntime)
		var mu sync.Mutex
		servers := map[string]*closeSignalServer{}
		starts := map[string]int{}
		p.servers.launch = func(_ context.Context, _ *slog.Logger, spec serverSpec) (managedServer, error) {
			mu.Lock()
			defer mu.Unlock()
			starts[spec.model]++
			s := &closeSignalServer{closed: make(chan struct{})}
			servers[spec.model] = s
			return s, nil
		}
		choice := func(llm string) *lazyLocalStack {
			cfg := voicegateway.PipelineConfig{
				ASR: voicegateway.ASRConfig{Engine: voicegateway.ASREngineGenAI, Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: "voxtral", ContextSize: 32768},
				LLM: voicegateway.LLMConfig{ModelConfig: voicegateway.ModelConfig{Provider: "llamacpp", Server: voicegateway.ModelServerManaged, Model: llm}, ContextSize: 32768},
				TTS: voicegateway.TTSConfig{Engine: voicegateway.TTSEngineKittenTTS, Server: voicegateway.ModelServerManaged, Model: "KittenML/kitten-tts-2-mini", Voice: "Eleanor"},
			}
			b := p.backend(&cfg)
			t.Cleanup(func() { _ = b.Close() })
			return stackVariant(t, b, voicev3.SpeechConfig{Input: voicev3.SpeechLocationGateway, Output: voicev3.SpeechLocationGateway})
		}
		a, b := choice("llm-a"), choice("llm-b")
		if _, err := a.acquire(t.Context()); err != nil {
			t.Fatal(err)
		}
		a.release()
		if _, err := b.acquire(t.Context()); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(b.release)
		// The evicted choice's server stops once the new load took what it needs.
		select {
		case <-servers["llm-a"].closed:
		case <-t.Context().Done():
			t.Fatal("unused server of the evicted choice kept running")
		}
		for _, model := range []string{"voxtral", "KittenML/kitten-tts-2-mini"} {
			select {
			case <-servers[model].closed:
				t.Fatalf("shared %s server stopped on choice switch", model)
			default:
			}
		}
		mu.Lock()
		defer mu.Unlock()
		if starts["voxtral"] != 1 || starts["KittenML/kitten-tts-2-mini"] != 1 || starts["llm-a"] != 1 || starts["llm-b"] != 1 {
			t.Fatalf("starts = %v, want one per model", starts)
		}
	})
}
