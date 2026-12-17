// Measures one conversation from the gateway activity logs of its sessions against its scenario's checks.

package voiceeval

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"fmt"
	"math"
	"slices"
	"strings"
	"time"

	"github.com/gomodedev/gomode/internal/voicetest"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
)

// Run is what one conversation did, measured from the records of its gateway sessions.
type Run struct {
	// Failed describes each failed Calls and Replies check of [voicetest.Checks];
	// empty means the run succeeded.
	Failed []string
	// ToolCalls counts the model's tool calls, hang_up included.
	ToolCalls int
	// InvalidCalls counts the tool calls the client answered with an error, including errors the
	// active server returned through dispatch_service_tool or query_service_tool.
	InvalidCalls int
	// RetriedCalls counts the calls that repeat the tool of an earlier invalid call: the same name,
	// or through either dispatcher the same target tool. Each invalid call is retried once.
	RetriedCalls int
	// SchemaBytes sums the bytes of the tools member of each session.setup as sent.
	SchemaBytes int
	// InputTokens, CachedTokens, and OutputTokens sum the totals of each session's last
	// session.usage. A session without one, or a count the provider did not report, adds zero.
	// OutputTokens includes reasoning tokens, which the gateway reports as its breakdown.
	InputTokens  int64
	CachedTokens int64
	OutputTokens int64
	// UnreportedUsage counts the sessions whose last session.usage lacks the input or output
	// total, or that sent none, so that the token sums undercount the run.
	UnreportedUsage int
	// WallTime is the time from the first record of the conversation's sessions to the last. The
	// activity log keeps milliseconds.
	WallTime time.Duration
	// FirstAnswer is the mean time from each user.message to the first assistant text after it,
	// over the turns that had one. The activity log keeps milliseconds.
	FirstAnswer time.Duration
	// Answered counts the turns FirstAnswer averages.
	Answered int
	// Switches are the switch_server calls the client accepted, in order.
	Switches []Switch
}

// Switch is one accepted switch_server call.
type Switch struct {
	// ServerID is the server switched to.
	ServerID string
	// Handoff is the trimmed handoff text, empty when the model sent none.
	Handoff string
	// Missing are the Handoff facts of [voicetest.Checks] that Handoff lacks, in Declare all only.
	Missing []string
}

// Measure measures r, a conversation played against s, whose first service was active at its start.
func Measure(s *voicetest.Scenario, r *voicetest.Recording) (*Run, error) {
	m := &measurement{s: s, mode: r.ServerTools, active: s.Services[0].ID, run: &Run{}, first: math.MaxInt64}
	for i, session := range r.Sessions {
		if err := m.session(session); err != nil {
			return nil, fmt.Errorf("session %d: %w", i+1, err)
		}
	}
	run := m.run
	if m.first <= m.last {
		run.WallTime = time.Duration(m.last-m.first) * time.Millisecond
	}
	if run.Answered != 0 {
		run.FirstAnswer = m.answerTime / time.Duration(run.Answered)
	}
	for _, c := range s.Checks.Calls {
		if !slices.Contains(m.called, c) {
			run.Failed = append(run.Failed, fmt.Sprintf("no successful %s/%s call", c.Service, c.Tool))
		}
	}
	text := strings.ToLower(m.text.String())
	for _, p := range s.Checks.Replies {
		if !strings.Contains(text, strings.ToLower(p)) {
			run.Failed = append(run.Failed, fmt.Sprintf("replies lack %q", p))
		}
	}
	return run, nil
}

// measurement is the state of [Measure] across the sessions of one conversation.
type measurement struct {
	s    *voicetest.Scenario
	mode voicetest.ServerTools
	run  *Run
	// active is the active server, which switch_server changes.
	active string
	// called are the service tools called with a result that is not an error.
	called []voicetest.CallCheck
	// invalid are the retry keys of invalid calls not retried yet.
	invalid []string
	// text is the assistant's text, a line per response.
	text       strings.Builder
	response   string
	answerTime time.Duration
	// first and last are the Unix milliseconds of the earliest and latest records; first is
	// math.MaxInt64 before any record.
	first, last int64
}

// session measures the records of one gateway session in wire order.
func (m *measurement) session(records []activitydata.Record) error {
	var usage voicev3.SessionUsage
	pending := map[string]*voicev3.ToolCall{}
	asked := int64(-1)
	for _, rec := range records {
		ms := rec.Timestamp.UnixMilli()
		m.first = min(m.first, ms)
		m.last = max(m.last, ms)
		var err error
		switch rec.Kind {
		case string(voicev3.MessageKindSessionSetup):
			var setup setupTools
			err = json.Unmarshal(rec.Message, &setup)
			m.run.SchemaBytes += len(setup.Tools)
		case string(voicev3.MessageKindUserMessage):
			asked = rec.Timestamp.UnixMilli()
		case string(voicev3.MessageKindAssistantTextDelta):
			var delta voicev3.AssistantTextDelta
			err = json.Unmarshal(rec.Message, &delta)
			// Deltas split words; a phrase spans only one response.
			if delta.ResponseID != m.response {
				m.response = delta.ResponseID
				m.text.WriteByte('\n')
			}
			m.text.WriteString(delta.Text)
			if asked >= 0 {
				m.answerTime += time.Duration(rec.Timestamp.UnixMilli()-asked) * time.Millisecond
				m.run.Answered++
				asked = -1
			}
		case string(voicev3.MessageKindToolCall):
			var call voicev3.ToolCall
			if err = json.Unmarshal(rec.Message, &call); err == nil {
				m.call(&call)
				pending[call.ID] = &call
			}
		case string(voicev3.MessageKindToolResult):
			var res voicev3.ToolResult
			if err = json.Unmarshal(rec.Message, &res); err == nil {
				call := pending[res.ID]
				if call == nil {
					return fmt.Errorf("tool.result %s answers no tool.call", res.ID)
				}
				delete(pending, res.ID)
				err = m.result(call, res.Result)
			}
		case string(voicev3.MessageKindSessionUsage):
			err = json.Unmarshal(rec.Message, &usage)
		default:
		}
		if err != nil {
			return fmt.Errorf("%s: %w", rec.Kind, err)
		}
	}
	if usage.Totals.InputTokens == nil || usage.Totals.OutputTokens == nil {
		m.run.UnreportedUsage++
	}
	m.run.InputTokens += count(usage.Totals.InputTokens)
	m.run.CachedTokens += count(usage.Totals.CachedTokens)
	m.run.OutputTokens += count(usage.Totals.OutputTokens)
	return nil
}

// call counts a tool call and whether it retries an invalid one.
func (m *measurement) call(call *voicev3.ToolCall) {
	m.run.ToolCalls++
	if i := slices.Index(m.invalid, retryKey(call)); i >= 0 {
		m.invalid = slices.Delete(m.invalid, i, i+1)
		m.run.RetriedCalls++
	}
}

// result records what the client answered to call.
func (m *measurement) result(call *voicev3.ToolCall, result jsontext.Value) error {
	var out answer
	if err := json.Unmarshal(result, &out); err != nil {
		return err
	}
	if out.Error == nil && (call.Name == dispatchTool || call.Name == queryTool) {
		var inner answer
		if err := json.Unmarshal(out.Result, &inner); err != nil {
			return err
		}
		out.Error = inner.Error
	}
	if out.Error != nil {
		m.run.InvalidCalls++
		m.invalid = append(m.invalid, retryKey(call))
		return nil
	}
	// The client accepted the call, so switch_server and dispatcher arguments match their schemas.
	switch call.Name {
	case switchServerTool:
		var args switchArgs
		if err := json.Unmarshal(call.Args, &args); err != nil {
			return err
		}
		m.active = out.ServerID
		sw := Switch{ServerID: out.ServerID, Handoff: strings.TrimSpace(args.Handoff)}
		if m.mode == voicetest.ServerToolsDeclare {
			handoff := strings.ToLower(sw.Handoff)
			for _, fact := range m.s.Checks.Handoff {
				if !strings.Contains(handoff, strings.ToLower(fact)) {
					sw.Missing = append(sw.Missing, fact)
				}
			}
		}
		m.run.Switches = append(m.run.Switches, sw)
	case dispatchTool, queryTool:
		var args catalogArgs
		if err := json.Unmarshal(call.Args, &args); err != nil {
			return err
		}
		// query_service_tool calls only MCP tools.
		if call.Name == queryTool || args.Kind == "mcp" {
			m.called = append(m.called, voicetest.CallCheck{Service: out.ServerID, Tool: args.Tool})
		}
	case hangUpTool, muteTool, discoverTool, readResourceTool:
	default:
		// The client answers a server tool only while its server is active.
		m.called = append(m.called, voicetest.CallCheck{Service: m.active, Tool: call.Name})
	}
	return nil
}

// retryKey identifies the tool a call targets: its name, or a dispatcher's target tool. Either
// dispatcher retries the other's call, since an invalid query is retried through dispatch_service_tool.
func retryKey(call *voicev3.ToolCall) string {
	if call.Name == dispatchTool || call.Name == queryTool {
		var args targetTool
		if json.Unmarshal(call.Args, &args) == nil && args.Tool != "" {
			return dispatchTool + ":" + args.Tool
		}
	}
	return call.Name
}

func count(n *int64) int64 {
	if n == nil {
		return 0
	}
	return *n
}

// setupTools is the tools member of a session.setup, kept as sent.
type setupTools struct {
	Tools jsontext.Value `json:"tools"`
}

// answer is what the measure reads of a tool result: a catalog tool wraps the server's result in
// Result and names the active server; any result can be an error.
type answer struct {
	Error    *string        `json:"error"`
	ServerID string         `json:"server_id"`
	Result   jsontext.Value `json:"result"`
}

// targetTool is the tool member alone of a dispatcher's arguments, so that the other
// members of an invalid call do not hide it.
type targetTool struct {
	Tool string `json:"tool"`
}
