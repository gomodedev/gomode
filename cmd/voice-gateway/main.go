// Standalone voice gateway: bridges WebRTC voice sessions to the configured backend.

package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"runtime/trace"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/fsnotify/fsnotify"
	"github.com/joho/godotenv"
	"github.com/lmittmann/tint"
	"github.com/mattn/go-colorable"
	"github.com/mattn/go-isatty"

	"github.com/gomodedev/gomode/autoupdate"
	"github.com/gomodedev/gomode/httpserver"
	"github.com/gomodedev/gomode/internal/gatewayfrontend"
	"github.com/gomodedev/gomode/voicegateway"
	"github.com/gomodedev/gomode/voicegateway/voicertc"
)

var errRestartRequested = errors.New("restart requested")

func mainImpl(args []string) (err error) {
	signalCtx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	ctx, cancel := context.WithCancelCause(signalCtx)
	defer cancel(nil)
	var updater *autoupdate.Updater
	var updaterTaskName string
	var updateWorkers sync.WaitGroup
	var updated bool // Read only after updateWorkers joins.
	var intentionalStop atomic.Bool
	defer func() {
		cancel(nil)
		updateWorkers.Wait()
		if updater == nil || !errors.Is(context.Cause(ctx), errRestartRequested) || !isNormalShutdown(err) || intentionalStop.Load() || signalCtx.Err() != nil {
			return
		}
		if updated || runtime.GOOS == "windows" && updaterTaskName != "" {
			err = errors.Join(err, updater.Restart()) //nolint:contextcheck,nolintlint // Only the Windows restart builds a context; the relaunch runs after shutdown, outside the canceled run context.
		}
	}()

	flags := flag.NewFlagSet("voice-gateway", flag.ContinueOnError)
	configPath := flags.String("config", voicegateway.DefaultConfigPath(), "voice gateway config.toml path")
	logFile := flags.String("log-file", "", "append stdout and stderr to this file instead of the console")
	envFile := flags.String("env-file", "", "dotenv file loaded after "+envFileName+" beside -config; its values override both")
	flags.StringVar(&updaterTaskName, "task-name", "", "Windows task launch context; task must use queued instances")
	version := flags.Bool("version", false, "print the running build version and exit")
	if err := flags.Parse(args); err != nil {
		return err
	}
	if *version {
		fmt.Println(autoupdate.Version())
		return nil
	}
	var logLevel slog.LevelVar
	log, err := initLogging(*logFile, &logLevel)
	if err != nil {
		return err
	}
	if err := loadEnvFiles(ctx, log, *configPath, *envFile); err != nil {
		return err
	}
	binary := "voice-gateway"
	ext := ".tar.gz"
	if runtime.GOOS == "windows" {
		binary += ".exe"
		ext = ".zip"
	}
	updater, err = autoupdate.New(autoupdate.Config{
		Repository: "gomodedev/gomode", CurrentVersion: autoupdate.Version(), Binary: binary,
		ArchiveName: func(string) string { return "voice-gateway_" + runtime.GOOS + "_" + runtime.GOARCH + ext },
		Log:         log, TaskName: updaterTaskName,
	})
	if err != nil {
		return err
	}
	closeShutdown, err := startPlatformShutdown(log, func(cause error) {
		if cause == nil {
			intentionalStop.Store(true)
		}
		cancel(cause)
	})
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, closeShutdown()) }()

	cfg, err := voicegateway.LoadConfig(*configPath)
	if err != nil {
		return err
	}
	logLevel.Set(cfg.Server.LogLevel)
	resolved, err := cfg.Resolve()
	if err != nil {
		return fmt.Errorf("resolve configuration in %s: %w", filepath.Dir(*configPath), err)
	}
	cacheDir, err := os.UserCacheDir()
	if err != nil {
		return fmt.Errorf("get user cache dir: %w", err)
	}
	cacheDir = filepath.Join(cacheDir, "voice-gateway")
	geoChecker, err := cfg.Server.Open(ctx, log.With("cmp", "geoip"), cacheDir)
	if err != nil {
		return fmt.Errorf("server.%w", err)
	}
	if geoChecker != nil {
		defer func() { err = errors.Join(err, geoChecker.Close()) }()
	}
	if cfg.Debug.Trace != "" {
		f, openErr := os.Create(cfg.Debug.Trace)
		if openErr != nil {
			return fmt.Errorf("create trace: %w", openErr)
		}
		defer func() { err = errors.Join(err, f.Close()) }()
		if err := trace.Start(f); err != nil {
			return fmt.Errorf("start trace: %w", err)
		}
		defer trace.Stop()
		log.InfoContext(ctx, "execution trace enabled", "file", cfg.Debug.Trace)
	}
	var lc net.ListenConfig
	apiListener, err := lc.Listen(ctx, "tcp", cfg.Server.HTTP)
	if err != nil {
		return err
	}
	defer func() {
		if apiListener != nil {
			err = errors.Join(err, apiListener.Close())
		}
	}()
	resolved = resolved.Available(ctx, log)
	if ctx.Err() != nil {
		return context.Cause(ctx)
	}
	if err := resolved.Validate(); err != nil {
		return fmt.Errorf("available voice choices: %w", err)
	}
	watcher, err := startRestartWatch(ctx, log, *configPath, *envFile, cancel)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, watcher.Close()) }()

	bridge, err := voicertc.NewBridge(ctx, log, &resolved, cfg.Server.WebRTC, filepath.Join(cacheDir, "audit"))
	if err != nil {
		if ctx.Err() != nil {
			return context.Cause(ctx)
		}
		return err
	}
	defer bridge.CloseAll(context.WithoutCancel(ctx))

	// Text sessions are additive: a text client drives the same backend while
	// WebRTC clients keep their audio session. A bridge whose backend has no
	// language model answers the route with 503.
	handler, err := voicegateway.NewHandler(log, cfg.TrustedIssuers, bridge, bridge, bridge)
	if err != nil {
		return err
	}
	if cfg.Server.DebugFrontend {
		frontendHandler, err := gatewayfrontend.NewHandler(log, apiListener.Addr(), cfg.Server.ExternalURL, bridge, bridge, bridge)
		if err != nil {
			return err
		}
		mux := http.NewServeMux()
		mux.Handle("/api/voicegateway/", handler)
		mux.Handle("/", frontendHandler)
		handler = mux
	}
	prefixes, err := httpserver.ParseTrustedProxies(cfg.Server.TrustedProxies)
	if err != nil {
		return fmt.Errorf("server.trusted_proxies: %w", err)
	}
	opts := httpserver.Options{
		TrustedProxies: prefixes,
		Logger:         log, SuccessLevel: slog.LevelDebug,
	}
	if cfg.Server.ExternalURL != "" {
		opts.Hosts, err = httpserver.NewHostPolicy(httpserver.HostPolicyOptions{ExternalURL: cfg.Server.ExternalURL})
		if err != nil {
			return fmt.Errorf("server.external_url: %w", err)
		}
	}
	if geoChecker != nil {
		opts.GeoIP = geoChecker
	}
	handler, err = httpserver.NewHandler(handler, opts)
	if err != nil {
		return err
	}
	server := &http.Server{
		Addr:              cfg.Server.HTTP,
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
	}

	if cfg.AutoUpdate != "" {
		schedule, parseErr := autoupdate.ParseSchedule(cfg.AutoUpdate)
		if parseErr != nil {
			return parseErr
		}
		updateWorkers.Go(func() {
			installed, updateErr := updater.Run(ctx, schedule)
			if installed != "" {
				updated = true
				if updateErr != nil {
					log.ErrorContext(ctx, "update committed with cleanup error", "err", updateErr)
				}
				cancel(errRestartRequested)
			}
		})
	}
	log.InfoContext(ctx, "voice-gateway", "http", cfg.Server.HTTP, "udp", cfg.Server.UDPPort, "config", *configPath)
	// Serve takes ownership of the listener, including error paths.
	listener := apiListener
	apiListener = nil
	return serveHTTP(ctx, cancel, server, listener)
}

// serveHTTP owns the listener and shuts down the server on failure or cancellation.
func serveHTTP(ctx context.Context, cancel context.CancelCauseFunc, server *http.Server, listener net.Listener) error {
	var wg sync.WaitGroup
	var serveErr error
	wg.Go(func() {
		if err := server.Serve(listener); err != nil && !errors.Is(err, http.ErrServerClosed) {
			serveErr = err
			cancel(err)
		}
	})
	<-ctx.Done()
	shutdownCtx, stop := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer stop()
	shutdownErr := server.Shutdown(shutdownCtx)
	if shutdownErr != nil {
		shutdownErr = errors.Join(shutdownErr, server.Close())
	}
	wg.Wait()
	return errors.Join(serveErr, shutdownErr, context.Cause(ctx))
}

func initLogging(path string, level *slog.LevelVar) (*slog.Logger, error) {
	if path != "" {
		if err := redirectOutput(path); err != nil {
			return nil, fmt.Errorf("redirect output to %s: %w", path, err)
		}
	}
	l := slog.New(tint.NewTextHandler(colorable.NewColorable(os.Stderr), &tint.Options{
		Level: level,
		ReplaceAttr: func(groups []string, attr slog.Attr) slog.Attr {
			if path == "" && len(groups) == 0 && attr.Key == slog.TimeKey {
				return slog.Attr{}
			}
			return attr
		},
		NoColor:    !isatty.IsTerminal(os.Stderr.Fd()),
		TimeFormat: time.RFC3339,
	}))
	// genai and genaipy log through the default logger; main reports failures
	// that precede or outlive this logger through it too.
	slog.SetDefault(l)
	return l, nil
}

// envFileName is the credentials file loaded from beside config.toml on every
// platform, so installers and manual runs share one location.
const envFileName = "voice-gateway.env"

// loadEnvFiles loads envFileName beside configPath when it exists, then the
// dotenv file at explicit when set. Later files override earlier ones and both
// override inherited variables. The default always loads because Windows tasks
// registered by installers before v0.5.0 pass -env-file with the former
// %LOCALAPPDATA% file, and auto-update replaces only the binary. Values change
// only this process and its children, so service managers never export
// credentials to the whole user session.
func loadEnvFiles(ctx context.Context, log *slog.Logger, configPath, explicit string) error {
	if err := loadEnvFile(ctx, log, filepath.Join(filepath.Dir(configPath), envFileName), false); err != nil {
		return err
	}
	if explicit == "" {
		return nil
	}
	return loadEnvFile(ctx, log, explicit, true)
}

// loadEnvFile sets the variables in the dotenv file at path. Only a file that
// is not required may be absent.
func loadEnvFile(ctx context.Context, log *slog.Logger, path string, required bool) error {
	f, err := os.Open(path) // #nosec G304 -- The operator selects the CLI env path.
	if err != nil {
		if !required && errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return fmt.Errorf("open env file: %w", err)
	}
	const maxEnvFileSize = 1 << 20
	data, readErr := io.ReadAll(io.LimitReader(f, maxEnvFileSize+1))
	if err := errors.Join(readErr, f.Close()); err != nil {
		return fmt.Errorf("read env file %s: %w", path, err)
	}
	if len(data) > maxEnvFileSize {
		return fmt.Errorf("env file %s exceeds 1 MiB", path)
	}
	values, err := godotenv.Unmarshal(strings.TrimPrefix(string(data), "\uFEFF"))
	if err != nil {
		// Parser errors can quote credentials from the offending line.
		return fmt.Errorf("parse env file %s: invalid dotenv syntax; save it as UTF-8", path)
	}
	names := make([]string, 0, len(values))
	for name, value := range values {
		if err := os.Setenv(name, value); err != nil {
			return fmt.Errorf("set env variable %s from %s: %w", name, path, err)
		}
		names = append(names, name)
	}
	slices.Sort(names)
	log.InfoContext(ctx, "env file loaded", "path", path, "names", names)
	return nil
}

// startRestartWatch triggers graceful shutdown after a rebuild, config or
// credentials change.
// Unix service managers own watcher relaunch; Windows queues its named task.
type restartWatcher struct {
	watcher *fsnotify.Watcher
	wg      sync.WaitGroup
}

// explicitEnv is the -env-file path or empty.
func startRestartWatch(ctx context.Context, log *slog.Logger, path, explicitEnv string, cancel context.CancelCauseFunc) (*restartWatcher, error) {
	absPath, err := filepath.Abs(path)
	if err != nil {
		return nil, fmt.Errorf("resolve config path: %w", err)
	}
	var explicitTarget string
	if explicitEnv != "" {
		if explicitTarget, err = filepath.Abs(explicitEnv); err != nil {
			return nil, fmt.Errorf("resolve env file path: %w", err)
		}
	}
	exe, err := os.Executable()
	if err != nil {
		return nil, fmt.Errorf("get executable path: %w", err)
	}
	exe, err = filepath.EvalSymlinks(exe)
	if err != nil {
		return nil, fmt.Errorf("resolve executable path: %w", err)
	}
	w, err := fsnotify.NewWatcher()
	if err != nil {
		return nil, fmt.Errorf("create restart watcher: %w", err)
	}
	if err := w.Add(exe); err != nil {
		return nil, errors.Join(fmt.Errorf("watch executable: %w", err), w.Close())
	}
	configTarget := absPath
	// The voice declarations are optional, so watch their name whether or not
	// the file exists.
	voiceTarget := filepath.Join(filepath.Dir(absPath), voicegateway.ConfigFileName)
	envTarget := filepath.Join(filepath.Dir(absPath), envFileName)
	for dir := filepath.Dir(absPath); ; dir = filepath.Dir(dir) {
		if err := w.Add(dir); err != nil {
			if !errors.Is(err, os.ErrNotExist) || dir == filepath.Dir(dir) {
				return nil, errors.Join(fmt.Errorf("watch config directory: %w", err), w.Close())
			}
			// Restart when the next missing ancestor appears. The new process
			// watches the config directory once it exists.
			configTarget = dir
			continue
		}
		break
	}
	// An explicit env file exists after loading, so its directory does too. The
	// default sits beside the config and shares that watch.
	if dir := filepath.Dir(explicitTarget); explicitTarget != "" && dir != filepath.Dir(absPath) {
		if err := w.Add(dir); err != nil {
			return nil, errors.Join(fmt.Errorf("watch env file directory: %w", err), w.Close())
		}
	}
	watcher := &restartWatcher{watcher: w}
	watcher.wg.Go(func() {
		for {
			select {
			case <-ctx.Done():
				return
			case event, ok := <-w.Events:
				if !ok {
					if ctx.Err() == nil {
						cancel(errors.New("restart watcher closed"))
					}
					return
				}
				var reason string
				switch filepath.Clean(event.Name) {
				case exe:
					switch runtime.GOOS {
					case "darwin":
						// macOS reports rename-into-place binary replacement as Create.
						if !event.Has(fsnotify.Create) {
							continue
						}
					case "windows":
						if !event.Has(fsnotify.Write | fsnotify.Chmod | fsnotify.Rename | fsnotify.Remove) {
							continue
						}
					default:
						if !event.Has(fsnotify.Write) && !event.Has(fsnotify.Chmod) {
							continue
						}
					}
					reason = "executable modified"
				// explicitTarget is empty without -env-file and matches no event.
				case configTarget, voiceTarget, envTarget, explicitTarget:
					if event.Op&(fsnotify.Create|fsnotify.Write|fsnotify.Remove|fsnotify.Rename) == 0 {
						continue
					}
					reason = "config path modified"
				default:
					continue
				}
				log.InfoContext(ctx, "shutdown", "reason", reason, "ev", event)
				// File changes request a restart after cleanup; watcher failures do not.
				cancel(errRestartRequested)
				return
			case err, ok := <-w.Errors:
				if !ok {
					if ctx.Err() == nil {
						cancel(errors.New("restart watcher stopped"))
					}
					return
				}
				cancel(fmt.Errorf("watch restart: %w", err))
				return
			}
		}
	})
	return watcher, nil
}

func (w *restartWatcher) Close() error {
	err := w.watcher.Close()
	w.wg.Wait()
	return err
}

// isNormalShutdown accepts intentional cancellation and restart requests only
// when no independent watcher, relaunch or cleanup failure is joined.
func isNormalShutdown(err error) bool {
	if joined, ok := err.(interface{ Unwrap() []error }); ok {
		for _, e := range joined.Unwrap() {
			if !isNormalShutdown(e) {
				return false
			}
		}
		return true
	}
	if wrapped, ok := err.(interface{ Unwrap() error }); ok {
		return isNormalShutdown(wrapped.Unwrap())
	}
	return errors.Is(err, context.Canceled) || errors.Is(err, errRestartRequested)
}

func main() {
	if err := mainImpl(os.Args[1:]); err != nil && !isNormalShutdown(err) {
		slog.Error("voice-gateway", "err", err)
		os.Exit(1)
	}
}
