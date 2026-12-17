// Decodes voice eval scenarios and their recordings, and serves a scenario's services over discovery and MCP.

package voicetest

import (
	"context"
	"embed"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io/fs"
	"iter"
	"log/slog"
	"net/http"
	"path"
	"reflect"
	"slices"
	"strings"

	"github.com/invopop/jsonschema"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/mcp"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
)

// ScenarioVersion is the only [Scenario] Version this package reads.
const ScenarioVersion = 1

// ServerTools names how a recorded client declared the active server's tools to the gateway.
type ServerTools string

// Values of [ServerTools] match the Android server tools setting, in lower case.
const (
	// ServerToolsDeclare declares the active server's MCP tools by name; a switch starts a new gateway
	// session that hears only switch_server's handoff.
	ServerToolsDeclare ServerTools = "declare"
	// ServerToolsDiscover declares the stable catalog tools; a switch keeps the gateway session.
	ServerToolsDiscover ServerTools = "discover"
)

// Validate reports whether s is a known mode.
func (s *ServerTools) Validate() error {
	if *s != ServerToolsDeclare && *s != ServerToolsDiscover {
		return fmt.Errorf("server tools %q, want %q or %q", *s, ServerToolsDeclare, ServerToolsDiscover)
	}
	return nil
}

// Scenario describes the fixture services that a recorded conversation runs against.
//
// The scenario owns everything a service answers: its discovery manifest, MCP instructions, tools,
// and tool results. Recordings own the gateway frames.
type Scenario struct {
	// Version is [ScenarioVersion].
	Version int `json:"version"`
	// Turns are the user's utterances in order: each is the text of one user.message. A client
	// plays the next one whenever the conversation waits for the user. A recording holds a prefix
	// of them, since a model can finish the task before the last turn.
	Turns []string `json:"turns"`
	// Services are the saved servers in the order a client adds them. The first is active when
	// the conversation starts.
	Services []Service `json:"services"`
	// Checks are what a live run must achieve; absent, every run succeeds.
	Checks Checks `json:"checks,omitzero"`
}

// Checks are the outcomes a live run of a scenario is measured against. Text
// matches ignore case.
type Checks struct {
	// Calls are the service tools the model must call with a result that is not an error, in any
	// order and either mode: directly in Declare all, through dispatch_service_tool or
	// query_service_tool in Discover on demand.
	Calls []CallCheck `json:"calls,omitempty"`
	// Replies are phrases the assistant's text over the whole conversation must contain.
	Replies []string `json:"replies,omitempty"`
	// Handoff are the facts each switch_server handoff must carry in Declare all, where the next
	// server's session hears nothing else. Discover on demand keeps one session, so it has none to
	// check. They are reported apart from success: a run can still succeed without them.
	Handoff []string `json:"handoff,omitempty"`
}

// CallCheck names one tool of one scenario service.
type CallCheck struct {
	// Service is the ID of a [Service].
	Service string `json:"service"`
	// Tool is the Name of a [Tool] of that service.
	Tool string `json:"tool"`
}

// Service is one fixture Go Mode service.
type Service struct {
	// ID is the server ID that recordings use in the context and in server_id arguments.
	// A client that generates its own IDs maps them to these.
	ID string `json:"id"`
	// Label is the name the user saved the service under, unique regardless of case.
	Label string `json:"label"`
	// Instructions are the MCP server instructions.
	Instructions string `json:"instructions"`
	// Tools are the MCP tools, in tools/list order.
	Tools []Tool `json:"tools"`
}

// Handler serves s at the root of its own origin: the discovery manifest at
// /.well-known/gomode.json and MCP at /mcp, without authorization. Clients
// fetch discovery from a service URL's origin, so each service of a scenario
// needs its own origin. Resource lists are empty.
func (s *Service) Handler(log *slog.Logger) (http.Handler, error) {
	if log == nil {
		return nil, errors.New("voicetest: a logger is required")
	}
	settings, err := gomode.NewHandler(&gomode.Settings{
		Service:    "voicetest",
		APIVersion: 1,
		WebShell: gomode.WebShellSettings{
			BridgeVersion: 3,
			ToolGroups: []gomode.ToolGroup{{
				Name:            s.ID,
				Endpoint:        "/mcp",
				ProtocolVersion: mcp.ProtocolVersion,
			}},
		},
	})
	if err != nil {
		return nil, err
	}
	h := &mcp.Handler{Registry: &serviceRegistry{svc: s}, ServerInfo: mcp.Implementation{Name: s.ID, Version: "1"}, Log: log}
	mux := http.NewServeMux()
	mux.Handle("GET /.well-known/gomode.json", settings)
	mux.HandleFunc("/mcp", h.HandleMCP)
	return mux, nil
}

// Tool is one MCP tool and the result every call of it returns.
type Tool struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	// InputSchema is a JSON Schema object with "type": "object". It holds only keywords that
	// [jsonschema.Schema] models, so Go and Kotlin fixtures serve the same schema.
	InputSchema jsontext.Value `json:"inputSchema"`
	// Result is the structuredContent of every tools/call, whatever its arguments.
	Result jsontext.Value `json:"result"`

	schema *jsonschema.Schema
}

// parse parses t's schema and checks t against the tools declared before it.
func (t *Tool) parse(prev []Tool) error {
	if t.Name == "" {
		return errors.New("name is required")
	}
	if slices.ContainsFunc(prev, func(p Tool) bool { return p.Name == t.Name }) {
		return fmt.Errorf("tool %q is repeated", t.Name)
	}
	var result map[string]jsontext.Value
	if err := json.Unmarshal(t.Result, &result); err != nil || result == nil {
		return fmt.Errorf("%s: result must be a JSON object", t.Name)
	}
	var schema jsonschema.Schema
	if err := json.Unmarshal(t.InputSchema, &schema); err != nil {
		return fmt.Errorf("%s: inputSchema: %w", t.Name, err)
	}
	if schema.Type != "object" {
		return fmt.Errorf("%s: inputSchema must declare type object", t.Name)
	}
	// Schema drops keywords it does not model; served schemas must not differ from the file.
	served, err := json.Marshal(&schema)
	if err != nil {
		return err
	}
	var want, got any
	if err := json.Unmarshal(t.InputSchema, &want); err != nil {
		return err
	}
	if err := json.Unmarshal(served, &got); err != nil {
		return err
	}
	if !reflect.DeepEqual(want, got) {
		return fmt.Errorf("%s: inputSchema uses keywords jsonschema.Schema drops: served %s", t.Name, served)
	}
	t.schema = &schema
	return nil
}

// Recording is the gateway sessions of one conversation recorded against a checked-in scenario.
type Recording struct {
	// Scenario is the name of the scenario's directory.
	Scenario string
	// ServerTools is the client's mode, the name of the recording's directory.
	ServerTools ServerTools
	// Sessions holds each gateway session's records in wire order, in the order the client
	// started them.
	Sessions [][]activitydata.Record
}

// Scenarios returns the checked-in scenarios by name.
func Scenarios() map[string]*Scenario {
	names, err := fs.Glob(scenarioFiles, "testdata/scenarios/*/scenario.json")
	if err != nil {
		panic(err)
	}
	out := make(map[string]*Scenario, len(names))
	for _, name := range names {
		data, err := scenarioFiles.ReadFile(name)
		if err != nil {
			panic(err)
		}
		s, err := decodeScenario(data)
		if err != nil {
			panic(fmt.Sprintf("voicetest: %s: %v", name, err))
		}
		out[path.Base(path.Dir(name))] = s
	}
	return out
}

// Recordings returns the checked-in recordings, ordered by scenario and mode.
func Recordings() []Recording {
	dirs, err := fs.Glob(scenarioFiles, "testdata/scenarios/*/*")
	if err != nil {
		panic(err)
	}
	var out []Recording
	for _, dir := range dirs {
		if path.Base(dir) == "scenario.json" {
			continue
		}
		mode := ServerTools(path.Base(dir))
		if err := mode.Validate(); err != nil {
			panic(fmt.Sprintf("voicetest: %s: %v", dir, err))
		}
		r := Recording{Scenario: path.Base(path.Dir(dir)), ServerTools: mode}
		for i := 1; ; i++ {
			name := fmt.Sprintf("%s/session-%d.jsonl", dir, i)
			data, err := scenarioFiles.ReadFile(name)
			if errors.Is(err, fs.ErrNotExist) {
				break
			}
			if err != nil {
				panic(err)
			}
			r.Sessions = append(r.Sessions, decodeRecording(name, data))
		}
		if len(r.Sessions) == 0 {
			panic(fmt.Sprintf("voicetest: %s holds no session-1.jsonl", dir))
		}
		out = append(out, r)
	}
	return out
}

// decodeScenario decodes data, rejecting unknown members and invalid scenarios.
func decodeScenario(data []byte) (*Scenario, error) {
	var s Scenario
	if err := json.Unmarshal(data, &s, json.RejectUnknownMembers(true)); err != nil {
		return nil, err
	}
	if s.Version != ScenarioVersion {
		return nil, fmt.Errorf("version %d, want %d", s.Version, ScenarioVersion)
	}
	if len(s.Services) == 0 {
		return nil, errors.New("services are required")
	}
	if len(s.Turns) == 0 {
		return nil, errors.New("turns are required")
	}
	var errs []error
	for i, turn := range s.Turns {
		if strings.TrimSpace(turn) == "" {
			errs = append(errs, fmt.Errorf("turns[%d] is blank", i))
		}
	}
	for i := range s.Services {
		svc := &s.Services[i]
		if strings.TrimSpace(svc.ID) == "" || strings.TrimSpace(svc.Label) == "" {
			errs = append(errs, fmt.Errorf("services[%d]: id and label are required", i))
		}
		for _, prev := range s.Services[:i] {
			if prev.ID == svc.ID || strings.EqualFold(prev.Label, svc.Label) {
				errs = append(errs, fmt.Errorf("services[%d]: id %q or label %q is taken", i, svc.ID, svc.Label))
			}
		}
		for j := range svc.Tools {
			if err := svc.Tools[j].parse(svc.Tools[:j]); err != nil {
				errs = append(errs, fmt.Errorf("services[%d].tools[%d]: %w", i, j, err))
			}
		}
	}
	for i, c := range s.Checks.Calls {
		if !slices.ContainsFunc(s.Services, func(svc Service) bool {
			return svc.ID == c.Service && slices.ContainsFunc(svc.Tools, func(t Tool) bool { return t.Name == c.Tool })
		}) {
			errs = append(errs, fmt.Errorf("checks.calls[%d]: service %q has no tool %q", i, c.Service, c.Tool))
		}
	}
	for i, p := range s.Checks.Replies {
		if strings.TrimSpace(p) == "" {
			errs = append(errs, fmt.Errorf("checks.replies[%d] is blank", i))
		}
	}
	for i, p := range s.Checks.Handoff {
		if strings.TrimSpace(p) == "" {
			errs = append(errs, fmt.Errorf("checks.handoff[%d] is blank", i))
		}
	}
	return &s, errors.Join(errs...)
}

// decodeRecording decodes the activity-log records in data, from the file name.
func decodeRecording(name string, data []byte) []activitydata.Record {
	lines := strings.Split(strings.TrimSuffix(string(data), "\n"), "\n")
	records := make([]activitydata.Record, 0, len(lines))
	for i, line := range lines {
		var record activitydata.Record
		if err := json.Unmarshal([]byte(line), &record, json.RejectUnknownMembers(true)); err != nil {
			panic(fmt.Sprintf("voicetest: decode %s line %d: %v", name, i+1, err))
		}
		if record.Kind == "" || (record.Source != activitydata.SourceClient && record.Source != activitydata.SourceGateway) {
			panic(fmt.Sprintf("voicetest: %s line %d: want a message kind from client or gateway", name, i+1))
		}
		records = append(records, record)
	}
	return records
}

// serviceRegistry serves one scenario service's tools as an [mcp.Registry].
type serviceRegistry struct {
	svc *Service
}

// Instructions implements [mcp.Registry].
func (r *serviceRegistry) Instructions(context.Context, *mcp.RequestMeta) (string, error) {
	return r.svc.Instructions, nil
}

// Tools implements [mcp.Registry].
func (r *serviceRegistry) Tools(context.Context, *mcp.RequestMeta) ([]mcp.ToolDescriptor, error) {
	out := make([]mcp.ToolDescriptor, 0, len(r.svc.Tools))
	for i := range r.svc.Tools {
		t := &r.svc.Tools[i]
		out = append(out, mcp.ToolDescriptor{Name: t.Name, Description: t.Description, InputSchema: t.schema})
	}
	return out, nil
}

// CallTool implements [mcp.Registry].
func (r *serviceRegistry) CallTool(_ context.Context, p *mcp.ToolsCallParams) (mcp.RawToolResult, error) {
	for i := range r.svc.Tools {
		if r.svc.Tools[i].Name == p.Name {
			return mcp.RawToolResult{Structured: r.svc.Tools[i].Result}, nil
		}
	}
	return mcp.RawToolResult{}, mcp.ErrInvalidParams("unknown tool: %s", p.Name)
}

// ListResources implements [mcp.Registry].
func (r *serviceRegistry) ListResources(context.Context, string) (mcp.ResourcesListResult, error) {
	return mcp.ResourcesListResult{ResultType: mcp.ResultTypeComplete, Resources: []mcp.ResourceDescriptor{}}, nil
}

// Resources implements [mcp.Registry].
func (r *serviceRegistry) Resources(context.Context) iter.Seq2[mcp.ResourceDescriptor, error] {
	return func(func(mcp.ResourceDescriptor, error) bool) {}
}

// ReadResource implements [mcp.Registry].
func (r *serviceRegistry) ReadResource(_ context.Context, p *mcp.ResourcesReadParams) (mcp.ResourcesReadResult, error) {
	return mcp.ResourcesReadResult{}, mcp.ErrInvalidParams("unknown resource: %s", p.URI)
}

//go:embed testdata/scenarios
var scenarioFiles embed.FS
