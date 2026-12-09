// Tests standalone gateway request policy, restart watching and shutdown exit behavior.

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"
	"unicode/utf16"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/voicegateway"
)

func TestStartRestartWatch(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name    string
		file    string
		replace bool
	}{
		{"config write", "config.toml", false},
		{"config replacement", "config.toml", true},
		{"voice config creation", voicegateway.ConfigFileName, false},
		{"voice config replacement", voicegateway.ConfigFileName, true},
		{"env file creation", envFileName, false},
		{"env file replacement", envFileName, true},
	} {
		replace := tc.replace
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			dir := t.TempDir()
			path := filepath.Join(dir, "config.toml")
			if err := os.WriteFile(path, []byte("old config"), 0o600); err != nil {
				t.Fatal(err)
			}
			cfg := filepath.Join(dir, tc.file)
			ctx, cancel := context.WithCancelCause(t.Context())
			w, err := startRestartWatch(ctx, testlog.New(t), path, "", cancel)
			if err != nil {
				cancel(nil)
				t.Fatal(err)
			}
			t.Cleanup(func() {
				cancel(nil)
				if err := w.Close(); err != nil {
					t.Error(err)
				}
			})
			if err := os.WriteFile(filepath.Join(dir, "unrelated"), []byte("ignore"), 0o600); err != nil {
				t.Fatal(err)
			}
			p := cfg
			if replace {
				p += ".new"
			}
			if err := os.WriteFile(p, []byte("replacement"), 0o600); err != nil {
				t.Fatal(err)
			}
			if replace {
				if err := os.Rename(p, cfg); err != nil {
					t.Fatal(err)
				}
			}
			select {
			case <-ctx.Done():
				if !errors.Is(context.Cause(ctx), errRestartRequested) {
					t.Fatalf("shutdown cause = %v, want a restart request", context.Cause(ctx))
				}
			case <-time.After(5 * time.Second):
				t.Fatal("config change did not trigger shutdown")
			}
		})
	}
	t.Run("missing config directory", func(t *testing.T) {
		t.Parallel()
		dir := filepath.Join(t.TempDir(), "missing", "nested")
		ctx, cancel := context.WithCancelCause(t.Context())
		w, err := startRestartWatch(ctx, testlog.New(t), filepath.Join(dir, "config.toml"), "", cancel)
		if err != nil {
			cancel(nil)
			t.Fatal(err)
		}
		t.Cleanup(func() {
			cancel(nil)
			if err := w.Close(); err != nil {
				t.Error(err)
			}
		})
		if err := os.MkdirAll(dir, 0o700); err != nil {
			t.Fatal(err)
		}
		select {
		case <-ctx.Done():
			if !isNormalShutdown(context.Cause(ctx)) {
				t.Fatalf("shutdown cause = %v, want a restart request", context.Cause(ctx))
			}
		case <-time.After(5 * time.Second):
			t.Fatal("config directory creation did not trigger shutdown")
		}
	})
	t.Run("watcher failure", func(t *testing.T) {
		t.Parallel()
		ctx, cancel := context.WithCancelCause(t.Context())
		t.Cleanup(func() { cancel(nil) })
		dir := t.TempDir()
		w, err := startRestartWatch(ctx, testlog.New(t), filepath.Join(dir, "config.toml"), "", cancel)
		if err != nil {
			t.Fatal(err)
		}
		if err := w.Close(); err != nil {
			t.Fatal(err)
		}
		select {
		case <-ctx.Done():
			if err := context.Cause(ctx); err == nil || isNormalShutdown(errors.Join(context.Canceled, err)) {
				t.Fatalf("shutdown cause = %v, want watcher failure", err)
			}
		case <-time.After(5 * time.Second):
			t.Fatal("watcher failure did not trigger shutdown")
		}
	})
	t.Run("explicit env file elsewhere", func(t *testing.T) {
		t.Parallel()
		cfgDir := t.TempDir()
		envPath := filepath.Join(t.TempDir(), "credentials.env")
		if err := os.WriteFile(envPath, nil, 0o600); err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithCancelCause(t.Context())
		w, err := startRestartWatch(ctx, testlog.New(t), filepath.Join(cfgDir, "config.toml"), envPath, cancel)
		if err != nil {
			cancel(nil)
			t.Fatal(err)
		}
		t.Cleanup(func() {
			cancel(nil)
			if err := w.Close(); err != nil {
				t.Error(err)
			}
		})
		if err := os.WriteFile(envPath, []byte("KEY=value\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		select {
		case <-ctx.Done():
			if !errors.Is(context.Cause(ctx), errRestartRequested) {
				t.Fatalf("shutdown cause = %v, want a restart request", context.Cause(ctx))
			}
		case <-time.After(5 * time.Second):
			t.Fatal("env file change did not trigger shutdown")
		}
	})
	t.Run("executable replacement", func(t *testing.T) {
		t.Parallel()
		dir := t.TempDir()
		ext := ""
		if runtime.GOOS == "windows" {
			ext = ".exe"
		}
		exe, err := os.Executable()
		if err != nil {
			t.Fatal(err)
		}
		// Run a private copy so replacement cannot affect the parent test process.
		for _, name := range []string{"gateway" + ext, "gateway.new" + ext} {
			src, err := os.Open(exe) // #nosec G304 -- exe comes from os.Executable, not user input.
			if err != nil {
				t.Fatal(err)
			}
			st, err := src.Stat()
			if err != nil {
				t.Fatal(errors.Join(err, src.Close()))
			}
			dst, err := os.OpenFile(filepath.Join(dir, name), os.O_CREATE|os.O_WRONLY|os.O_EXCL, st.Mode().Perm()) // #nosec G304 -- Fixed fixture names inside t.TempDir.
			if err != nil {
				t.Fatal(errors.Join(err, src.Close()))
			}
			_, err = io.Copy(dst, src)
			if err := errors.Join(err, dst.Close(), src.Close()); err != nil {
				t.Fatal(err)
			}
		}
		ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
		cmd := exec.CommandContext(ctx, filepath.Join(dir, "gateway"+ext), "-test.run=^TestRestartWatchProcess$") // #nosec G204 -- Runs a private copy of this test executable.
		cmd.Env = append(os.Environ(), "GOMODE_RESTART_WATCH_DIR="+dir)
		var out bytes.Buffer
		cmd.Stdout = &out
		cmd.Stderr = &out
		done := make(chan struct{})
		var runErr error
		var wg sync.WaitGroup
		wg.Go(func() {
			runErr = cmd.Run()
			close(done)
		})
		t.Cleanup(func() {
			cancel()
			wg.Wait()
		})
		tick := time.NewTicker(10 * time.Millisecond)
		t.Cleanup(tick.Stop)
		for {
			if _, err := os.Stat(filepath.Join(dir, "ready")); err == nil {
				break
			} else if !errors.Is(err, os.ErrNotExist) {
				t.Fatal(err)
			}
			select {
			case <-done:
				t.Fatalf("watcher exited before ready: %v\n%s", runErr, out.String())
			case <-ctx.Done():
				t.Fatal("watcher did not become ready")
			case <-tick.C:
			}
		}
		if runtime.GOOS == "windows" {
			if err := os.Rename(filepath.Join(dir, "gateway"+ext), filepath.Join(dir, "gateway.old"+ext)); err != nil {
				t.Fatal(err)
			}
		}
		if err := os.Rename(filepath.Join(dir, "gateway.new"+ext), filepath.Join(dir, "gateway"+ext)); err != nil {
			t.Fatal(err)
		}
		<-done
		if runErr != nil {
			t.Fatalf("executable replacement: %v\n%s", runErr, out.String())
		}
	})
}

func TestRestartWatchProcess(t *testing.T) { //nolint:paralleltest // Subprocess helper driven by the parent test.
	dir := os.Getenv("GOMODE_RESTART_WATCH_DIR")
	if dir == "" {
		t.Skip("subprocess helper")
	}
	ctx, cancel := context.WithCancelCause(t.Context())
	// A missing config directory must not disable executable watching.
	w, err := startRestartWatch(ctx, testlog.New(t), filepath.Join(dir, "missing", "config.toml"), "", cancel)
	if err != nil {
		cancel(nil)
		t.Fatal(err)
	}
	t.Cleanup(func() {
		cancel(nil)
		if err := w.Close(); err != nil {
			t.Error(err)
		}
	})
	if err := os.WriteFile(filepath.Join(dir, "ready"), nil, 0o600); err != nil { // #nosec G703 -- dir is the parent test's private t.TempDir, passed to this subprocess.
		t.Fatal(err)
	}
	select {
	case <-ctx.Done():
		if !errors.Is(context.Cause(ctx), errRestartRequested) {
			t.Fatalf("shutdown cause = %v, want a restart request", context.Cause(ctx))
		}
	case <-time.After(10 * time.Second):
		t.Fatal("executable replacement did not trigger shutdown")
	}
}

//nolint:tparallel // Subtests set process environment variables with t.Setenv, which forbids a parallel ancestor.
func TestLoadEnvFiles(t *testing.T) {
	const name = "GOMODE_TEST_LOAD_ENV_FILE"
	t.Run("valid", func(t *testing.T) {
		t.Run("missing default", func(t *testing.T) {
			t.Setenv(name, "inherited")
			if err := loadEnvFiles(t.Context(), testlog.New(t), filepath.Join(t.TempDir(), "config.toml"), ""); err != nil {
				t.Fatal(err)
			}
			if v := os.Getenv(name); v != "inherited" {
				t.Errorf("%s = %q, want inherited value", name, v)
			}
		})
		t.Run("default beside config", func(t *testing.T) {
			dir := t.TempDir()
			// Windows editors may add a byte order mark and CRLF line endings.
			if err := os.WriteFile(filepath.Join(dir, envFileName), []byte("\uFEFF"+name+"=\"from file\"\r\n"), 0o600); err != nil {
				t.Fatal(err)
			}
			t.Setenv(name, "inherited")
			if err := loadEnvFiles(t.Context(), testlog.New(t), filepath.Join(dir, "config.toml"), ""); err != nil {
				t.Fatal(err)
			}
			if v := os.Getenv(name); v != "from file" {
				t.Errorf("%s = %q, want file value", name, v)
			}
		})
		t.Run("explicit over default", func(t *testing.T) {
			// Windows tasks registered before v0.5.0 pass -env-file with the
			// former, usually untouched, %LOCALAPPDATA% template.
			const other = name + "_OTHER"
			dir := t.TempDir()
			if err := os.WriteFile(filepath.Join(dir, envFileName), []byte(name+"=default\n"+other+"=default\n"), 0o600); err != nil {
				t.Fatal(err)
			}
			explicit := filepath.Join(t.TempDir(), envFileName)
			if err := os.WriteFile(explicit, []byte("# "+name+"=commented\n"+other+"=explicit\n"), 0o600); err != nil {
				t.Fatal(err)
			}
			t.Setenv(name, "inherited")
			t.Setenv(other, "inherited")
			if err := loadEnvFiles(t.Context(), testlog.New(t), filepath.Join(dir, "config.toml"), explicit); err != nil {
				t.Fatal(err)
			}
			if v := os.Getenv(name); v != "default" {
				t.Errorf("%s = %q, want default file value", name, v)
			}
			if v := os.Getenv(other); v != "explicit" {
				t.Errorf("%s = %q, want explicit file value", other, v)
			}
		})
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		t.Run("missing explicit", func(t *testing.T) {
			t.Parallel()
			dir := t.TempDir()
			if err := loadEnvFiles(t.Context(), testlog.New(t), filepath.Join(dir, "config.toml"), filepath.Join(dir, "other.env")); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("err = %v, want not exist", err)
			}
		})
		t.Run("UTF-16 default", func(t *testing.T) {
			t.Parallel()
			// Windows PowerShell 5.1 redirection writes UTF-16LE with a BOM.
			dir := t.TempDir()
			units := utf16.Encode([]rune("\uFEFF" + name + "=secret\r\n"))
			data := make([]byte, 0, 2*len(units))
			for _, u := range units {
				data = binary.LittleEndian.AppendUint16(data, u)
			}
			if err := os.WriteFile(filepath.Join(dir, envFileName), data, 0o600); err != nil {
				t.Fatal(err)
			}
			err := loadEnvFiles(t.Context(), testlog.New(t), filepath.Join(dir, "config.toml"), "")
			if err == nil || strings.Contains(err.Error(), "secret") {
				t.Fatalf("err = %v, want a parse error that omits values", err)
			}
		})
	})
}

func TestIsNormalShutdown(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name string
		err  error
		want bool
	}{
		{"cancellation", errors.Join(context.Canceled, context.Canceled), true},
		{"restart", errRestartRequested, true},
		{"restart cleanup failure", errors.Join(errRestartRequested, errors.New("cleanup failed")), false},
		{"cleanup failure", errors.Join(context.Canceled, errors.New("watcher close failed")), false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			if got := isNormalShutdown(tc.err); got != tc.want {
				t.Fatalf("isNormalShutdown(%v) = %v, want %v", tc.err, got, tc.want)
			}
		})
	}
}

func TestMainImpl(t *testing.T) {
	t.Parallel()
	if path := os.Getenv("GOMODE_GATEWAY_HTTP_TEST_CONFIG"); path != "" {
		if err := mainImpl([]string{"-config", path}); !isNormalShutdown(err) {
			t.Fatal(err)
		}
		return
	}
	t.Run("version without configuration", func(t *testing.T) {
		t.Parallel()
		if err := mainImpl([]string{"-version", "-config", filepath.Join(t.TempDir(), "missing.toml")}); err != nil {
			t.Fatal(err)
		}
	})
	t.Run("database failure precedes provider startup", func(t *testing.T) { //nolint:paralleltest // Each invocation owns the process-wide named Windows shutdown event.
		dir := t.TempDir()
		path := filepath.Join(dir, "config.toml")
		raw := `[server]
http = "invalid-listen-address"
geo_db = "missing.mmdb"
`
		if err := os.WriteFile(path, []byte(raw), 0o600); err != nil {
			t.Fatal(err)
		}
		writeTestVoiceConfig(t, dir)
		if err := mainImpl([]string{"-config", path}); err == nil || !strings.HasPrefix(err.Error(), "server.geo_db:") || !errors.Is(err, os.ErrNotExist) {
			t.Errorf("startup failure=%v", err)
		}
	})
	t.Run("configured proxy origin policy", func(t *testing.T) { //nolint:paralleltest // Each invocation owns the process-wide named Windows shutdown event.
		dir := t.TempDir()
		path := filepath.Join(dir, "config.toml")
		ln, err := (&net.ListenConfig{}).Listen(t.Context(), "tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		addr := ln.Addr().String()
		if err := ln.Close(); err != nil {
			t.Fatal(err)
		}
		raw := fmt.Sprintf(`[server]
http = %q
external_url = "https://voice.example"
trusted_proxies = ["127.0.0.1/32"]
allow_origins = ["192.0.2.0/24"]
debug_frontend = true
webrtc_udp_port = 0
disable_upnp = true
log_level = "debug"
`, addr)
		if err := os.WriteFile(path, []byte(raw), 0o600); err != nil {
			t.Fatal(err)
		}
		writeTestVoiceConfig(t, dir)
		exe, err := os.Executable()
		if err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithCancel(t.Context())
		cmd := exec.CommandContext(ctx, exe, "-test.run=^TestMainImpl$") //nolint:gosec // Runs the currently executing test binary.
		cmd.Env = append(os.Environ(), "GOMODE_GATEWAY_HTTP_TEST_CONFIG="+path, "XDG_CACHE_HOME="+dir, "LOCALAPPDATA="+dir)
		var output bytes.Buffer
		cmd.Stdout = &output
		cmd.Stderr = &output
		if err := cmd.Start(); err != nil {
			cancel()
			t.Fatal(err)
		}
		done := make(chan struct{})
		var waitErr error
		var wg sync.WaitGroup
		wg.Go(func() { waitErr = cmd.Wait(); close(done) })
		t.Cleanup(func() { cancel(); wg.Wait() })
		transport := &http.Transport{}
		t.Cleanup(transport.CloseIdleConnections)
		client := &http.Client{Timeout: time.Second, Transport: transport}
		// Readiness waits on the actual listener; the model is never invoked.
		deadline := time.Now().Add(10 * time.Second)
		for {
			req, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://"+addr+"/", http.NoBody)
			if err != nil {
				t.Fatal(err)
			}
			req.Host = "voice.example"
			resp, err := client.Do(req)
			if err == nil {
				_, readErr := io.Copy(io.Discard, resp.Body)
				if err := errors.Join(readErr, resp.Body.Close()); err != nil {
					t.Fatal(err)
				}
				break
			}
			select {
			case <-done:
				t.Fatalf("gateway startup: %v\n%s", waitErr, output.String())
			default:
			}
			if time.Now().After(deadline) {
				t.Fatal("gateway listener did not become ready")
			}
			select {
			case <-ctx.Done():
				t.Fatal(ctx.Err())
			case <-time.After(10 * time.Millisecond):
			}
		}
		for _, tc := range []struct {
			host, forwarded string
			status          int
		}{
			{"voice.example", "192.0.2.8", 200},
			{"voice.example", "203.0.113.8", 403},
			{"voice.example", "", 403},
			{"evil.example", "192.0.2.8", 403},
		} {
			req, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://"+addr+"/", http.NoBody)
			if err != nil {
				t.Fatal(err)
			}
			req.Host = tc.host
			if tc.forwarded != "" {
				req.Header.Set("X-Forwarded-For", tc.forwarded)
			}
			resp, err := client.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			_, readErr := io.Copy(io.Discard, resp.Body)
			if err := errors.Join(readErr, resp.Body.Close()); err != nil {
				t.Fatal(err)
			}
			if resp.StatusCode != tc.status {
				t.Errorf("host=%s forwarded=%s: status=%d, want %d", tc.host, tc.forwarded, resp.StatusCode, tc.status)
			}
		}
		// Release pooled and in-flight unused dials before asking the server to
		// shut down: a connection awaiting its first request delays Shutdown.
		transport.CloseIdleConnections()
		if err := os.WriteFile(path, []byte(raw+"\n# stop gateway after policy assertions\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		select {
		case <-done:
		case <-time.After(5 * time.Second):
			cancel()
			<-done
			t.Fatalf("gateway did not stop after config change:\n%s", output.String())
		}
		if waitErr != nil {
			t.Fatalf("gateway shutdown: %v\n%s", waitErr, output.String())
		}
		found := false
		for line := range strings.SplitSeq(output.String(), "\n") {
			attrs := map[string]string{}
			for field := range strings.FieldsSeq(line) {
				if key, value, ok := strings.Cut(field, "="); ok {
					attrs[key] = value
				}
			}
			if attrs["m"] == "GET" && attrs["p"] == "/" && attrs["s"] == "403" && attrs["ip"] == "127.0.0.1" && attrs["origin"] == "local" {
				found = true
			}
		}
		if !found {
			t.Errorf("enriched rejected request missing from gateway access logs:\n%s", output.String())
		}
	})
}

func TestServeHTTP(t *testing.T) {
	t.Parallel()
	for _, failListener := range []bool{false, true} {
		name := "cancellation closes listener"
		if failListener {
			name = "listener failure cancels server"
		}
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithCancelCause(t.Context())
			var lc net.ListenConfig
			ln, err := lc.Listen(ctx, "tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			server := &http.Server{ReadHeaderTimeout: time.Second, Handler: http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) })}
			done := make(chan error, 1)
			var wg sync.WaitGroup
			wg.Go(func() { done <- serveHTTP(ctx, cancel, server, ln) })
			t.Cleanup(func() { cancel(nil); wg.Wait() })
			{
				req, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://"+ln.Addr().String(), http.NoBody)
				if err != nil {
					t.Fatal(err)
				}
				resp, err := http.DefaultClient.Do(req)
				if err != nil {
					t.Fatal(err)
				}
				if err := resp.Body.Close(); err != nil {
					t.Fatal(err)
				}
				if resp.StatusCode != http.StatusNoContent {
					t.Fatalf("status=%d", resp.StatusCode)
				}
			}
			// Bound Accept below so a shutdown regression cannot hang the test.
			tcp, ok := ln.(*net.TCPListener)
			if !ok {
				t.Fatalf("listener is %T", ln)
			}
			if err := tcp.SetDeadline(time.Now().Add(5 * time.Second)); err != nil {
				t.Fatal(err)
			}
			if failListener {
				if err := ln.Close(); err != nil {
					t.Fatal(err)
				}
			} else {
				cancel(nil)
			}
			select {
			case err := <-done:
				if failListener {
					if err == nil || isNormalShutdown(err) {
						t.Fatalf("lost listener failure: %v", err)
					}
				} else if !isNormalShutdown(err) {
					t.Fatalf("shutdown=%v", err)
				}
			case <-time.After(5 * time.Second):
				t.Fatal("servers did not stop")
			}
			{
				// Check this listener directly: its port may already be reused.
				conn, err := ln.Accept()
				if conn != nil {
					_ = conn.Close()
				}
				if !errors.Is(err, net.ErrClosed) {
					t.Fatalf("Accept after shutdown = %v, want net.ErrClosed", err)
				}
			}
		})
	}
}

// writeTestVoiceConfig declares one unreachable language model in dir, so
// startup never probes the embedded default providers.
func writeTestVoiceConfig(t *testing.T, dir string) {
	data := `[[llm]]
id = "test"
label = "Test"
provider = "openaicompatible"
remote = "http://127.0.0.1:1/v1/chat/completions"
model = "test"
`
	if err := os.WriteFile(filepath.Join(dir, voicegateway.ConfigFileName), []byte(data), 0o600); err != nil {
		t.Fatal(err)
	}
}
