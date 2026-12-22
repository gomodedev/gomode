// voice-eval CLI: live LLM voice tool-mode comparison, scenarios, repeats, token prices, Markdown report

// Command voice-eval compares the voice tool modes with live language models over the voice eval scenarios.
//
// Each run plays one scenario with one language model in one mode, as the
// Android client does, through internal/voiceeval. The run starts the
// production voice gateway in-process with that model alone and keeps its
// activity logs under -logs/<repeat>/<scenario>/<model>/<mode>, from which
// [voiceeval.Measure] measures the run. Repeats are the outer loop, so caches
// warmed by one run serve both modes alike. The command prints a Markdown report
// to stdout, built by writeReport; progress and the conversations go to stderr.
//
// Models are [[llm]] choice IDs of voice-choices.toml in -config-dir, the
// standalone gateway's configuration directory by default, or of the gateway's
// embedded choices when that file is absent. Providers read their credentials
// from genai's environment variables, such as OPENAI_API_KEY and
// DEEPSEEK_API_KEY. Runs call live models, so they cost money and no test runs
// them.
//
// The report's cost is computed, not billed: session.usage carries no
// provider cost, and genai's OpenAI and DeepSeek providers report none. -prices
// gives each model's USD per million tokens as input/cached/output, from the
// provider's price page; voice-choices.toml keeps prices only in comments. A
// run costs its uncached input (input minus cached) at the input price, its
// cached input at the cached price, and its output at the output price; output
// includes reasoning, which these providers bill as output. A model without a
// price, or a run with a session that reported no input or output total, has
// no cost.
//
//	go run ./internal/cmd/voice-eval -models gpt-luna,deepseek-flash -repeats 3 \
//		-prices gpt-luna=0.10/0.01/0.50,deepseek-flash=0.15/0.003/0.60 > report.md
package main

import (
	"cmp"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"maps"
	"math"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/klauspost/compress/zstd"

	"github.com/gomodedev/gomode/internal/voiceeval"
	"github.com/gomodedev/gomode/internal/voicetest"
	"github.com/gomodedev/gomode/voicegateway"
	configdata "github.com/gomodedev/gomode/voicegateway/data/v2"
	"github.com/gomodedev/gomode/voicegateway/voicertc"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	err := mainImpl(ctx, os.Args[1:], os.Stdout, os.Stderr)
	stop()
	if err != nil {
		fmt.Fprintf(os.Stderr, "voice-eval: %v\n", err)
		os.Exit(1)
	}
}

func mainImpl(ctx context.Context, args []string, stdout, stderr io.Writer) error {
	e, err := parse(args, stderr)
	if err != nil {
		return err
	}
	results, err := e.run(ctx)
	if err != nil {
		return err
	}
	if err := writeReport(stdout, results); err != nil {
		return err
	}
	_, err = fmt.Fprintf(stderr, "voice-eval: activity logs in %s\n", e.logs)
	return err
}

// eval is the matrix of runs the flags select.
type eval struct {
	scenarios []scenario
	models    []voicegateway.LLMConfig
	// prices are the -prices of the models that have one, by choice ID.
	prices   map[string]*price
	modes    []voicetest.ServerTools
	repeats  int
	language string
	timeout  time.Duration
	logs     string
	// log receives the conversations; gatewayLog the gateway's warnings.
	log        *slog.Logger
	gatewayLog *slog.Logger
	// servers tracks the scenario services' servers until they stop.
	servers sync.WaitGroup
}

// run plays every run of the matrix and returns them in order. A failed run is
// a result; only a failure to serve the scenario stops it.
func (e *eval) run(ctx context.Context) ([]result, error) {
	defer e.servers.Wait()
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	for i := range e.scenarios {
		if err := e.serve(ctx, &e.scenarios[i]); err != nil {
			return nil, err
		}
	}
	var out []result
	for repeat := 1; repeat <= e.repeats; repeat++ {
		for j := range e.scenarios {
			sc := &e.scenarios[j]
			name := sc.name
			for i := range e.models {
				for _, mode := range e.modes {
					c := cell{scenario: name, model: e.models[i].ID, mode: mode}
					dir := filepath.Join(e.logs, strconv.Itoa(repeat), name, c.model, string(mode))
					e.log.InfoContext(ctx, "voice-eval: run", "repeat", repeat, "scenario", name, "model", c.model, "mode", mode)
					run, err := e.play(ctx, sc, &e.models[i], mode, dir)
					if ctx.Err() != nil {
						return nil, ctx.Err()
					}
					if err != nil {
						e.log.WarnContext(ctx, "voice-eval: run failed", "err", err)
					}
					out = append(out, result{cell: c, repeat: repeat, run: run, err: err, price: e.prices[c.model]})
				}
			}
		}
	}
	return out, nil
}

// play plays sc once with llm in mode through a gateway that logs to dir, and measures it.
func (e *eval) play(ctx context.Context, sc *scenario, llm *voicegateway.LLMConfig, mode voicetest.ServerTools, dir string) (*voiceeval.Run, error) {
	cfg := voicegateway.Config{LLM: []voicegateway.LLMConfig{*llm}}
	resolved, err := cfg.Resolve()
	if err != nil {
		return nil, err
	}
	bridge, err := voicertc.NewBridge(ctx, e.gatewayLog, &resolved, configdata.WebRTC{DisableUPnP: true}, dir)
	if err != nil {
		return nil, err
	}
	var lc net.ListenConfig
	ln, err := lc.Listen(ctx, "tcp", "127.0.0.1:0")
	if err != nil {
		bridge.CloseAll(ctx)
		return nil, err
	}
	srv := &http.Server{
		Handler:           voicegateway.NewEmbeddedHandler(e.gatewayLog, bridge, voicegateway.SingleUser{}),
		ReadHeaderTimeout: 10 * time.Second,
	}
	var wg sync.WaitGroup
	wg.Go(func() { _ = srv.Serve(ln) })
	c := &voiceeval.Client{
		ServerTools: mode,
		Servers:     sc.servers,
		Language:    e.language,
		HTTP:        &http.Client{Timeout: time.Minute},
		Gateway:     &voiceeval.TextDialer{URL: "ws://" + ln.Addr().String() + "/api/voicegateway/v3/voice/session?transport=text&choiceID=" + url.QueryEscape(llm.ID)},
		Log:         e.log,
	}
	runCtx, cancel := context.WithTimeout(ctx, e.timeout)
	playErr := c.Run(runCtx, slices.Values(sc.scenario.Turns))
	cancel()
	// Closing the sessions archives their logs.
	bridge.CloseAll(ctx)
	_ = srv.Close()
	wg.Wait()
	sessions, err := readSessions(dir)
	if err != nil {
		return nil, errors.Join(playErr, err)
	}
	run, err := voiceeval.Measure(sc.scenario, &voicetest.Recording{ServerTools: mode, Sessions: sessions})
	return run, errors.Join(playErr, err)
}

// serve serves each service of sc on its own loopback origin until ctx ends, and records the origins in sc.
func (e *eval) serve(ctx context.Context, sc *scenario) error {
	for i := range sc.scenario.Services {
		svc := &sc.scenario.Services[i]
		h, err := svc.Handler(e.gatewayLog.With("service", svc.ID))
		if err != nil {
			return err
		}
		var lc net.ListenConfig
		ln, err := lc.Listen(ctx, "tcp", "127.0.0.1:0")
		if err != nil {
			return err
		}
		srv := &http.Server{Handler: h, ReadHeaderTimeout: 10 * time.Second}
		e.servers.Go(func() { _ = srv.Serve(ln) })
		context.AfterFunc(ctx, func() { _ = srv.Close() })
		sc.servers = append(sc.servers, voiceeval.Server{ID: svc.ID, Label: svc.Label, URL: "http://" + ln.Addr().String()})
	}
	return nil
}

// scenario is one selected scenario and its services' origins once served.
type scenario struct {
	name     string
	scenario *voicetest.Scenario
	servers  []voiceeval.Server
}

// parse reads the flags in args; stderr receives usage and logs.
func parse(args []string, stderr io.Writer) (*eval, error) {
	fs := flag.NewFlagSet("voice-eval", flag.ContinueOnError)
	fs.SetOutput(stderr)
	scenarios := fs.String("scenarios", "", "comma-separated scenario names under internal/voicetest/testdata/scenarios; empty selects all")
	modes := fs.String("server-tools", "declare,discover", "comma-separated modes: declare, discover")
	models := fs.String("models", "", "comma-separated [[llm]] choice IDs of voice-choices.toml (required)")
	configDir := fs.String("config-dir", filepath.Dir(voicegateway.DefaultConfigPath()), "directory of voice-choices.toml; without one, the gateway's embedded choices")
	repeats := fs.Int("repeats", 1, "runs of each scenario, model, and mode")
	language := fs.String("language", "en-US", "BCP 47 language of the sessions")
	timeout := fs.Duration("timeout", 5*time.Minute, "limit of each run")
	logs := fs.String("logs", "", "directory that keeps the runs' activity logs; empty creates a temporary one")
	prices := fs.String("prices", "", "comma-separated model=input/cached/output prices in USD per million tokens; a model without one has no cost")
	if err := fs.Parse(args); err != nil {
		return nil, err
	}
	if fs.NArg() != 0 || *models == "" || *repeats < 1 {
		fs.Usage()
		return nil, errors.New("-models is required, -repeats must be positive, and no argument is accepted")
	}
	log := slog.New(slog.NewTextHandler(stderr, nil))
	e := &eval{
		repeats: *repeats, language: *language, timeout: *timeout, logs: *logs,
		log: log, gatewayLog: slog.New(slog.NewTextHandler(stderr, &slog.HandlerOptions{Level: slog.LevelWarn})),
	}
	all := voicetest.Scenarios()
	names := slices.Sorted(maps.Keys(all))
	if *scenarios != "" {
		names = strings.Split(*scenarios, ",")
	}
	for _, name := range names {
		if all[name] == nil {
			return nil, fmt.Errorf("unknown scenario %q; have %s", name, strings.Join(slices.Sorted(maps.Keys(all)), ", "))
		}
		e.scenarios = append(e.scenarios, scenario{name: name, scenario: all[name]})
	}
	for m := range strings.SplitSeq(*modes, ",") {
		mode := voicetest.ServerTools(m)
		if err := mode.Validate(); err != nil {
			return nil, err
		}
		e.modes = append(e.modes, mode)
	}
	cfg, err := voicegateway.ReadConfig(*configDir)
	if err != nil {
		return nil, err
	}
	for id := range strings.SplitSeq(*models, ",") {
		i := slices.IndexFunc(cfg.LLM, func(l voicegateway.LLMConfig) bool { return l.ID == id })
		if i < 0 {
			ids := make([]string, 0, len(cfg.LLM))
			for i := range cfg.LLM {
				ids = append(ids, cfg.LLM[i].ID)
			}
			return nil, fmt.Errorf("unknown model %q; have %s", id, strings.Join(ids, ", "))
		}
		e.models = append(e.models, cfg.LLM[i])
	}
	if e.prices, err = parsePrices(*prices); err != nil {
		return nil, err
	}
	for id := range e.prices {
		if !slices.ContainsFunc(e.models, func(l voicegateway.LLMConfig) bool { return l.ID == id }) {
			return nil, fmt.Errorf("-prices names %q, which -models does not select", id)
		}
	}
	if e.logs == "" {
		if e.logs, err = os.MkdirTemp("", "voice-eval-"); err != nil {
			return nil, err
		}
	}
	return e, nil
}

// parsePrices parses the -prices value v.
func parsePrices(v string) (map[string]*price, error) {
	out := map[string]*price{}
	if v == "" {
		return out, nil
	}
	for item := range strings.SplitSeq(v, ",") {
		id, rest, ok := strings.Cut(item, "=")
		parts := strings.Split(rest, "/")
		if !ok || id == "" || len(parts) != 3 {
			return nil, fmt.Errorf("price %q is not model=input/cached/output", item)
		}
		var p [3]float64
		for i, part := range parts {
			f, err := strconv.ParseFloat(part, 64)
			if err != nil || !(f >= 0) || math.IsInf(f, 0) {
				return nil, fmt.Errorf("price %q: %q is not a non-negative number", item, part)
			}
			p[i] = f
		}
		out[id] = &price{Input: p[0], Cached: p[1], Output: p[2]}
	}
	return out, nil
}

// readSessions reads the archived activity logs in dir, ordered by their first record.
func readSessions(dir string) ([][]activitydata.Record, error) {
	paths, err := filepath.Glob(filepath.Join(dir, "*.jsonl.zst"))
	if err != nil {
		return nil, err
	}
	if len(paths) == 0 {
		return nil, fmt.Errorf("no activity log in %s", dir)
	}
	zr, err := zstd.NewReader(nil)
	if err != nil {
		return nil, err
	}
	defer zr.Close()
	lr := &logReader{zr: zr}
	sessions := make([][]activitydata.Record, 0, len(paths))
	for _, path := range paths {
		records, err := lr.read(path)
		if err != nil {
			return nil, fmt.Errorf("%s: %w", path, err)
		}
		if len(records) != 0 {
			sessions = append(sessions, records)
		}
	}
	slices.SortStableFunc(sessions, func(a, b []activitydata.Record) int {
		return cmp.Compare(a[0].Timestamp.UnixMilli(), b[0].Timestamp.UnixMilli())
	})
	return sessions, nil
}

// logReader decodes archived activity logs with one reused zstd decoder.
type logReader struct {
	zr *zstd.Decoder
}

// read streams the records of the archived activity log at path.
func (l *logReader) read(path string) ([]activitydata.Record, error) {
	f, err := os.Open(path) //nolint:gosec // path is a log the command's gateway wrote.
	if err != nil {
		return nil, err
	}
	defer func() { _ = f.Close() }()
	if err := l.zr.Reset(f); err != nil {
		return nil, err
	}
	dec := jsontext.NewDecoder(l.zr)
	var records []activitydata.Record
	for {
		var r activitydata.Record
		err := json.UnmarshalDecode(dec, &r, json.RejectUnknownMembers(true))
		if errors.Is(err, io.EOF) {
			return records, nil
		}
		if err != nil {
			return nil, err
		}
		records = append(records, r)
	}
}
