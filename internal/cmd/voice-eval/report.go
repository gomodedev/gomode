// Writes the Markdown report of the runs: each cell's mean and spread over its repeats, then each run.

package main

import (
	"cmp"
	"fmt"
	"io"
	"maps"
	"math"
	"slices"
	"strings"

	"github.com/gomodedev/gomode/internal/voiceeval"
	"github.com/gomodedev/gomode/internal/voicetest"
)

// writeReport writes results as two Markdown tables. The first has a row per
// cell, with each measure as "mean ± sample standard deviation" over its runs;
// runs without a measurement are left out of the means, runs without an
// answer out of first answer's, and runs without a cost out of cost's. Handoff columns count switches across the runs
// and apply to Declare all only. The second table has a row per run with its
// failed checks and error. "-" marks a value with no run to measure it.
func writeReport(w io.Writer, results []result) error {
	var b strings.Builder
	b.WriteString("## Cells\n\n")
	b.WriteString("| scenario | model | mode | runs | success | errors | tool calls | invalid | retried | schema bytes | input tokens | cached tokens | output tokens | cost (USD) | first answer (s) | wall time (s) | switches | handoffs sent | handoff chars | facts kept |\n")
	b.WriteString("|---|---|---|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|\n")
	cells := map[cell][]result{}
	for _, r := range results {
		cells[r.cell] = append(cells[r.cell], r)
	}
	keys := slices.SortedFunc(maps.Keys(cells), func(a, b cell) int {
		return cmp.Or(cmp.Compare(a.scenario, b.scenario), cmp.Compare(a.model, b.model), cmp.Compare(a.mode, b.mode))
	})
	for _, c := range keys {
		c.write(&b, cells[c])
	}
	b.WriteString("\n## Runs\n\n")
	b.WriteString("| repeat | scenario | model | mode | success | tool calls | invalid | retried | schema bytes | input tokens | cached tokens | output tokens | cost (USD) | first answer (s) | wall time (s) | handoffs | failures |\n")
	b.WriteString("|--:|---|---|---|---|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|---|---|\n")
	for _, r := range results {
		r.write(&b)
	}
	_, err := io.WriteString(w, b.String())
	return err
}

// result is one run of the matrix.
type result struct {
	cell

	repeat int
	// run is nil when no activity log could be measured.
	run *voiceeval.Run
	// err is why the conversation or its measurement failed.
	err error
	// price is the model's price, nil when -prices has none.
	price *price
}

// cost is the run's computed cost in USD, or false when unknown.
func (r *result) cost() (float64, bool) {
	m := r.run
	if m == nil || r.price == nil || m.UnreportedUsage != 0 {
		return 0, false
	}
	return r.price.cost(m), true
}

func (r *result) write(b *strings.Builder) {
	var failures []string
	if r.err != nil {
		failures = append(failures, "error: "+r.err.Error())
	}
	m := r.run
	if m == nil {
		fmt.Fprintf(b, "| %d | %s | %s | %s | no | | | | | | | | | | | | %s |\n", r.repeat, r.scenario, r.model, r.mode, tableCell(failures))
		return
	}
	failures = append(failures, m.Failed...)
	success := "no"
	if len(failures) == 0 {
		success = "yes"
	}
	var handoffs []string
	if r.mode == voicetest.ServerToolsDeclare {
		for _, sw := range m.Switches {
			h := fmt.Sprintf("%s: %d chars", sw.ServerID, len([]rune(sw.Handoff)))
			if len(sw.Missing) != 0 {
				h += ", lacks " + strings.Join(sw.Missing, ", ")
			}
			handoffs = append(handoffs, h)
		}
	}
	answer := "-"
	if m.Answered > 0 {
		answer = fmt.Sprintf("%.2f", m.FirstAnswer.Seconds())
	}
	cost := "-"
	if c, ok := r.cost(); ok {
		cost = fmt.Sprintf("%.5f", c)
	}
	fmt.Fprintf(b, "| %d | %s | %s | %s | %s | %d | %d | %d | %d | %d | %d | %d | %s | %s | %.2f | %s | %s |\n",
		r.repeat, r.scenario, r.model, r.mode, success, m.ToolCalls, m.InvalidCalls, m.RetriedCalls, m.SchemaBytes,
		m.InputTokens, m.CachedTokens, m.OutputTokens, cost, answer, m.WallTime.Seconds(), tableCell(handoffs), tableCell(failures))
}

// price is what a model charges in USD per million tokens.
type price struct {
	// Input is the price of uncached input.
	Input float64
	// Cached is the price of input read from the provider's cache.
	Cached float64
	// Output is the price of output, reasoning included.
	Output float64
}

// cost is the cost of m's tokens at p.
func (p *price) cost(m *voiceeval.Run) float64 {
	return (float64(m.InputTokens-m.CachedTokens)*p.Input + float64(m.CachedTokens)*p.Cached + float64(m.OutputTokens)*p.Output) / 1e6
}

// cell is one scenario played with one model in one mode.
type cell struct {
	scenario string
	model    string
	mode     voicetest.ServerTools
}

func (c *cell) write(b *strings.Builder, runs []result) {
	var success, errs int
	var calls, invalid, retried, schema, input, cached, output, cost, answer, wall, switches, chars []float64
	var sent, kept, total int
	for _, r := range runs {
		if r.err != nil {
			errs++
		}
		m := r.run
		if m == nil {
			continue
		}
		if r.err == nil && len(m.Failed) == 0 {
			success++
		}
		calls = append(calls, float64(m.ToolCalls))
		invalid = append(invalid, float64(m.InvalidCalls))
		retried = append(retried, float64(m.RetriedCalls))
		schema = append(schema, float64(m.SchemaBytes))
		input = append(input, float64(m.InputTokens))
		cached = append(cached, float64(m.CachedTokens))
		output = append(output, float64(m.OutputTokens))
		if c, ok := r.cost(); ok {
			cost = append(cost, c)
		}
		if m.Answered > 0 {
			answer = append(answer, m.FirstAnswer.Seconds())
		}
		wall = append(wall, m.WallTime.Seconds())
		switches = append(switches, float64(len(m.Switches)))
		for _, sw := range m.Switches {
			total++
			if sw.Handoff != "" {
				sent++
				chars = append(chars, float64(len([]rune(sw.Handoff))))
			}
			if len(sw.Missing) == 0 {
				kept++
			}
		}
	}
	handoffs, handoffChars, facts := "-", "-", "-"
	if c.mode == voicetest.ServerToolsDeclare {
		handoffs = fmt.Sprintf("%d/%d", sent, total)
		handoffChars = spread(chars, "%.0f")
		facts = fmt.Sprintf("%d/%d", kept, total)
	}
	fmt.Fprintf(b, "| %s | %s | %s | %d | %d/%d | %d | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s |\n",
		c.scenario, c.model, c.mode, len(runs), success, len(runs), errs,
		spread(calls, "%.1f"), spread(invalid, "%.1f"), spread(retried, "%.1f"), spread(schema, "%.0f"),
		spread(input, "%.0f"), spread(cached, "%.0f"), spread(output, "%.0f"), spread(cost, "%.5f"),
		spread(answer, "%.2f"), spread(wall, "%.2f"), spread(switches, "%.1f"), handoffs, handoffChars, facts)
}

// spread formats the mean and sample standard deviation of v with format, or "-" without values.
func spread(v []float64, format string) string {
	if len(v) == 0 {
		return "-"
	}
	var sum float64
	for _, x := range v {
		sum += x
	}
	mean := sum / float64(len(v))
	var sq float64
	for _, x := range v {
		sq += (x - mean) * (x - mean)
	}
	sd := 0.0
	if len(v) > 1 {
		sd = math.Sqrt(sq / float64(len(v)-1))
	}
	return fmt.Sprintf(format+" ± "+format, mean, sd)
}

// tableCell joins items for a Markdown table cell.
func tableCell(items []string) string {
	return strings.ReplaceAll(strings.ReplaceAll(strings.Join(items, "; "), "|", `\|`), "\n", " ")
}
