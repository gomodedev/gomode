// Tests the eval matrix over a fake language model and the report's cells and runs.

package main

import (
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/voiceeval"
	"github.com/gomodedev/gomode/internal/voicetest"
)

// TestEval plays the matrix against an OpenAI-compatible model that answers
// every request with one sentence and its token usage: no run errs, and each
// fails the checks that need tool calls.
func TestEval(t *testing.T) {
	t.Parallel()
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.Copy(io.Discard, r.Body)
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = io.WriteString(w, `data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"Hello."},"finish_reason":null}]}`+"\n\n"+
			`data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}`+"\n\n"+
			"data: [DONE]\n\n")
	}))
	t.Cleanup(model.Close)
	dir := t.TempDir()
	choices := fmt.Sprintf("[[llm]]\nid = \"fake\"\nlabel = \"Fake\"\nprovider = \"openaicompatible\"\nremote = %q\nmodel = \"fake\"\n", model.URL+"/v1/chat/completions")
	if err := os.WriteFile(filepath.Join(dir, "voice-choices.toml"), []byte(choices), 0o600); err != nil {
		t.Fatal(err)
	}
	logs := t.TempDir()
	e, err := parse([]string{"-models", "fake", "-repeats", "2", "-config-dir", dir, "-logs", logs, "-scenarios", "garden_to_library", "-prices", "fake=1/0.5/2"}, io.Discard)
	if err != nil {
		t.Fatal(err)
	}
	results, err := e.run(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if len(results) != 4 {
		t.Fatalf("got %d runs, want 2 repeats of 2 modes", len(results))
	}
	turns := len(voicetest.Scenarios()["garden_to_library"].Turns)
	for _, r := range results {
		if r.err != nil {
			t.Fatalf("%+v: %v", r.cell, r.err)
		}
		m := r.run
		want := []string{"no successful garden/search call", "no successful library/search call", `replies lack "tomato"`, `replies lack "grower"`}
		if strings.Join(m.Failed, "\n") != strings.Join(want, "\n") || m.ToolCalls != 0 || m.Answered != turns ||
			m.InputTokens != int64(10*turns) || m.OutputTokens != int64(2*turns) || m.SchemaBytes == 0 ||
			m.UnreportedUsage != 0 {
			t.Errorf("%+v: %+v", r.cell, m)
		}
		// 10 uncached input and 2 output tokens per turn at 1 and 2 USD per million.
		if c, ok := r.cost(); !ok || c != float64(14*turns)/1e6 {
			t.Errorf("%+v: cost %v, %t", r.cell, c, ok)
		}
	}
	if _, err := os.Stat(filepath.Join(logs, "2", "garden_to_library", "fake", "discover")); err != nil {
		t.Error(err)
	}
}

func TestParse(t *testing.T) {
	t.Parallel()
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		dir := t.TempDir()
		for name, args := range map[string][]string{
			"no models":        {"-config-dir", dir},
			"unknown model":    {"-config-dir", dir, "-models", "nope"},
			"unknown scenario": {"-config-dir", dir, "-models", "gpt-luna", "-scenarios", "nope"},
			"unknown mode":     {"-config-dir", dir, "-models", "gpt-luna", "-server-tools", "all"},
			"no repeats":       {"-config-dir", dir, "-models", "gpt-luna", "-repeats", "0"},
			"price format":     {"-config-dir", dir, "-models", "gpt-luna", "-prices", "gpt-luna=0.1/0.5"},
			"negative price":   {"-config-dir", dir, "-models", "gpt-luna", "-prices", "gpt-luna=0.1/-1/0.5"},
			"NaN price":        {"-config-dir", dir, "-models", "gpt-luna", "-prices", "gpt-luna=0.1/NaN/0.5"},
			"unselected price": {"-config-dir", dir, "-models", "gpt-luna", "-prices", "deepseek-flash=0.1/0.01/0.5"},
		} {
			t.Run(name, func(t *testing.T) {
				t.Parallel()
				if _, err := parse(append(args, "-logs", dir), io.Discard); err == nil {
					t.Fatal("parsed")
				}
			})
		}
	})
}

func TestWriteReport(t *testing.T) {
	t.Parallel()
	declare := cell{scenario: "s", model: "m", mode: voicetest.ServerToolsDeclare}
	discover := cell{scenario: "s", model: "m", mode: voicetest.ServerToolsDiscover}
	quiet := cell{scenario: "t", model: "m", mode: voicetest.ServerToolsDiscover}
	// Discover runs have no price, so no cost.
	p := &price{Input: 3, Cached: 1, Output: 10}
	results := []result{
		// (500×3 + 500×1 + 50×10) / 1e6 USD.
		{cell: declare, repeat: 1, price: p, run: &voiceeval.Run{
			ToolCalls: 4, SchemaBytes: 100, InputTokens: 1000, CachedTokens: 500, OutputTokens: 50, FirstAnswer: time.Second, Answered: 3,
			WallTime: 10 * time.Second, Switches: []voiceeval.Switch{{ServerID: "b", Handoff: "tomato"}},
		}},
		{cell: discover, repeat: 1, run: &voiceeval.Run{ToolCalls: 6, SchemaBytes: 200, WallTime: 5 * time.Second, Switches: []voiceeval.Switch{{ServerID: "b"}}}},
		// (2000×3 + 70×10) / 1e6 USD.
		{cell: declare, repeat: 2, price: p, run: &voiceeval.Run{
			Failed: []string{`replies lack "x"`}, ToolCalls: 6, InvalidCalls: 1, RetriedCalls: 1, SchemaBytes: 100,
			InputTokens: 2000, OutputTokens: 70, FirstAnswer: 3 * time.Second, Answered: 3, WallTime: 14 * time.Second,
			Switches: []voiceeval.Switch{{ServerID: "b", Missing: []string{"tomato"}}},
		}},
		{cell: discover, repeat: 2, err: errors.New("dial | gateway")},
		// Only the run that had an answer counts toward first answer, and only the run whose
		// sessions all reported usage toward cost.
		{cell: quiet, repeat: 1, price: p, run: &voiceeval.Run{FirstAnswer: 2 * time.Second, Answered: 1, UnreportedUsage: 1}},
		{cell: quiet, repeat: 2, price: p, run: &voiceeval.Run{}},
	}
	var b strings.Builder
	if err := writeReport(&b, results); err != nil {
		t.Fatal(err)
	}
	want := `## Cells

| scenario | model | mode | runs | success | errors | tool calls | invalid | retried | schema bytes | input tokens | cached tokens | output tokens | cost (USD) | first answer (s) | wall time (s) | switches | handoffs sent | handoff chars | facts kept |
|---|---|---|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|
| s | m | declare | 2 | 1/2 | 0 | 5.0 ± 1.4 | 0.5 ± 0.7 | 0.5 ± 0.7 | 100 ± 0 | 1500 ± 707 | 250 ± 354 | 60 ± 14 | 0.00460 ± 0.00297 | 2.00 ± 1.41 | 12.00 ± 2.83 | 1.0 ± 0.0 | 1/2 | 6 ± 0 | 1/2 |
| s | m | discover | 2 | 1/2 | 1 | 6.0 ± 0.0 | 0.0 ± 0.0 | 0.0 ± 0.0 | 200 ± 0 | 0 ± 0 | 0 ± 0 | 0 ± 0 | - | - | 5.00 ± 0.00 | 1.0 ± 0.0 | - | - | - |
| t | m | discover | 2 | 2/2 | 0 | 0.0 ± 0.0 | 0.0 ± 0.0 | 0.0 ± 0.0 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 0.00000 ± 0.00000 | 2.00 ± 0.00 | 0.00 ± 0.00 | 0.0 ± 0.0 | - | - | - |

## Runs

| repeat | scenario | model | mode | success | tool calls | invalid | retried | schema bytes | input tokens | cached tokens | output tokens | cost (USD) | first answer (s) | wall time (s) | handoffs | failures |
|--:|---|---|---|---|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|---|---|
| 1 | s | m | declare | yes | 4 | 0 | 0 | 100 | 1000 | 500 | 50 | 0.00250 | 1.00 | 10.00 | b: 6 chars |  |
| 1 | s | m | discover | yes | 6 | 0 | 0 | 200 | 0 | 0 | 0 | - | - | 5.00 |  |  |
| 2 | s | m | declare | no | 6 | 1 | 1 | 100 | 2000 | 0 | 70 | 0.00670 | 3.00 | 14.00 | b: 0 chars, lacks tomato | replies lack "x" |
| 2 | s | m | discover | no | | | | | | | | | | | | error: dial \| gateway |
| 1 | t | m | discover | yes | 0 | 0 | 0 | 0 | 0 | 0 | 0 | - | 2.00 | 0.00 |  |  |
| 2 | t | m | discover | yes | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0.00000 | - | 0.00 |  |  |
`
	if got := b.String(); got != want {
		t.Errorf("got:\n%s\nwant:\n%s", got, want)
	}
}
