// Tests scenario decoding, the checked-in recordings' references to their scenarios, and the service fixture server.

package voicetest

import (
	"bytes"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"net/http"
	"net/http/httptest"
	"reflect"
	"slices"
	"strings"
	"testing"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/mcp"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
)

func TestScenario(t *testing.T) {
	t.Parallel()
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		t.Run("scenarios", func(t *testing.T) {
			t.Parallel()
			scenarios := Scenarios()
			if len(scenarios) == 0 {
				t.Fatal("no scenarios")
			}
			for name, s := range scenarios {
				if len(s.Services) < 2 {
					t.Errorf("%s: got %d services, want a switch between at least 2", name, len(s.Services))
				}
			}
		})
		t.Run("minimal", func(t *testing.T) {
			t.Parallel()
			if _, err := decodeScenario([]byte(`{"version":1,"turns":["Hi"],"services":[{"id":"a","label":"A","instructions":"","tools":[]}]}`)); err != nil {
				t.Fatal(err)
			}
		})
		t.Run("checks", func(t *testing.T) {
			t.Parallel()
			s, err := decodeScenario([]byte(`{"version":1,"turns":["Hi"],"services":[{"id":"a","label":"A","instructions":"","tools":[` +
				`{"name":"search","description":"d","inputSchema":{"type":"object"},"result":{}}]}],` +
				`"checks":{"calls":[{"service":"a","tool":"search"}],"replies":["hello"],"handoff":["tomato"]}}`))
			if err != nil {
				t.Fatal(err)
			}
			want := Checks{Calls: []CallCheck{{Service: "a", Tool: "search"}}, Replies: []string{"hello"}, Handoff: []string{"tomato"}}
			if !reflect.DeepEqual(s.Checks, want) {
				t.Fatalf("checks %+v, want %+v", s.Checks, want)
			}
		})
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		const tool = `{"name":"search","description":"d","inputSchema":{"type":"object"},"result":{}}`
		// Each case is valid but for the error it names.
		const head = `{"version":1,"turns":["Hi"],`
		for name, data := range map[string]string{
			"unknown scenario member": head + `"services":[{"id":"a","label":"A","instructions":"","tools":[]}],"user":[]}`,
			"unknown service member":  head + `"services":[{"id":"a","label":"A","instructions":"","tools":[],"url":"x"}]}`,
			"unknown tool member":     head + `"services":[{"id":"a","label":"A","instructions":"","tools":[{"name":"t","description":"","inputSchema":{"type":"object"},"result":{},"error":true}]}]}`,
			"version":                 `{"version":2,"turns":["Hi"],"services":[{"id":"a","label":"A","instructions":"","tools":[]}]}`,
			"no services":             head + `"services":[]}`,
			"no turns":                `{"version":1,"turns":[],"services":[{"id":"a","label":"A","instructions":"","tools":[]}]}`,
			"blank turn":              `{"version":1,"turns":["Hi"," "],"services":[{"id":"a","label":"A","instructions":"","tools":[]}]}`,
			"label taken":             head + `"services":[{"id":"a","label":"A","instructions":"","tools":[]},{"id":"b","label":"a","instructions":"","tools":[]}]}`,
			"tool repeated":           head + `"services":[{"id":"a","label":"A","instructions":"","tools":[` + tool + `,` + tool + `]}]}`,
			"schema not object":       head + `"services":[{"id":"a","label":"A","instructions":"","tools":[{"name":"t","description":"","inputSchema":{"type":"string"},"result":{}}]}]}`,
			"schema keyword dropped":  head + `"services":[{"id":"a","label":"A","instructions":"","tools":[{"name":"t","description":"","inputSchema":{"type":"object","x-hint":1},"result":{}}]}]}`,
			"result not object":       head + `"services":[{"id":"a","label":"A","instructions":"","tools":[{"name":"t","description":"","inputSchema":{"type":"object"},"result":[]}]}]}`,
			"unknown checks member":   head + `"services":[{"id":"a","label":"A","instructions":"","tools":[]}],"checks":{"answer":["x"]}}`,
			"check unknown service":   head + `"services":[{"id":"a","label":"A","instructions":"","tools":[` + tool + `]}],"checks":{"calls":[{"service":"b","tool":"search"}]}}`,
			"check unknown tool":      head + `"services":[{"id":"a","label":"A","instructions":"","tools":[` + tool + `]}],"checks":{"calls":[{"service":"a","tool":"water"}]}}`,
			"blank reply check":       head + `"services":[{"id":"a","label":"A","instructions":"","tools":[]}],"checks":{"replies":[" "]}}`,
			"blank handoff check":     head + `"services":[{"id":"a","label":"A","instructions":"","tools":[]}],"checks":{"handoff":[""]}}`,
		} {
			t.Run(name, func(t *testing.T) {
				t.Parallel()
				if _, err := decodeScenario([]byte(data)); err == nil {
					t.Fatal("decoded")
				}
			})
		}
	})
}

func TestRecordings(t *testing.T) {
	t.Parallel()
	scenarios := Scenarios()
	recordings := Recordings()
	// The modes are compared on the same scenarios.
	modes := map[string][]ServerTools{}
	for _, r := range recordings {
		modes[r.Scenario] = append(modes[r.Scenario], r.ServerTools)
	}
	for name := range scenarios {
		if got := modes[name]; !slices.Equal(got, []ServerTools{ServerToolsDeclare, ServerToolsDiscover}) {
			t.Errorf("%s: recorded modes %v, want declare and discover", name, got)
		}
	}
	for _, r := range recordings {
		t.Run(r.Scenario+"/"+string(r.ServerTools), func(t *testing.T) {
			t.Parallel()
			s := scenarios[r.Scenario]
			if s == nil {
				t.Fatal("no scenario")
			}
			conversation := ""
			var spoken []string
			for i, records := range r.Sessions {
				var setup voicev2.SessionSetup
				decodeMessage(t, &records[0], voicev2.MessageKindSessionSetup, &setup)
				if i == 0 {
					conversation = setup.ConversationID
				}
				if setup.ConversationID == "" || setup.ConversationID != conversation {
					t.Errorf("session %d: conversationID %q, want the first session's non-empty %q", i+1, setup.ConversationID, conversation)
				}
				for j := range records {
					rec := &records[j]
					if rec.Source == activitydata.SourceClient && rec.Kind == string(voicev2.MessageKindUserMessage) {
						var msg voicev2.UserMessage
						decodeMessage(t, rec, voicev2.MessageKindUserMessage, &msg)
						spoken = append(spoken, msg.Text)
					}
					if rec.Source != activitydata.SourceGateway || rec.Kind != string(voicev2.MessageKindToolCall) {
						continue
					}
					var call voicev2.ToolCall
					decodeMessage(t, rec, voicev2.MessageKindToolCall, &call)
					if !slices.ContainsFunc(setup.Tools, func(d voicev2.ToolDeclaration) bool { return d.Name == call.Name }) {
						t.Errorf("session %d line %d: %s is not declared", i+1, j+1, call.Name)
					}
					answered := slices.ContainsFunc(records[j+1:], func(rec activitydata.Record) bool {
						var res voicev2.ToolResult
						return rec.Source == activitydata.SourceClient && rec.Kind == string(voicev2.MessageKindToolResult) &&
							json.Unmarshal(rec.Message, &res) == nil && res.ID == call.ID
					})
					if !answered {
						t.Errorf("session %d line %d: no tool.result for %s", i+1, j+1, call.ID)
					}
					var args struct {
						ServerID string `json:"server_id"`
						Tool     string `json:"tool"`
					}
					if err := json.Unmarshal(call.Args, &args); err != nil {
						t.Fatal(err)
					}
					if args.ServerID != "" && !slices.ContainsFunc(s.Services, func(svc Service) bool { return svc.ID == args.ServerID }) {
						t.Errorf("session %d line %d: server_id %q is not a scenario service", i+1, j+1, args.ServerID)
					}
					if args.Tool != "" && !slices.ContainsFunc(s.Services, func(svc Service) bool {
						return slices.ContainsFunc(svc.Tools, func(tool Tool) bool { return tool.Name == args.Tool })
					}) {
						t.Errorf("session %d line %d: tool %q is not a scenario tool", i+1, j+1, args.Tool)
					}
				}
			}
			// A replay plays the scenario's turns as a live run does.
			if len(spoken) == 0 || len(spoken) > len(s.Turns) || !slices.Equal(spoken, s.Turns[:len(spoken)]) {
				t.Errorf("user messages %q, want a prefix of the scenario's turns %q", spoken, s.Turns)
			}
			if want := r.ServerTools == ServerToolsDeclare; want != (len(r.Sessions) > 1) {
				t.Errorf("%d sessions: a declare recording switches servers in a new session, a discover one in the same", len(r.Sessions))
			}
		})
	}
}

func TestService(t *testing.T) {
	t.Parallel()
	t.Run("Handler", func(t *testing.T) {
		t.Parallel()
		svc := &Scenarios()["garden_to_library"].Services[0]
		h, err := svc.Handler(testlog.New(t))
		if err != nil {
			t.Fatal(err)
		}
		srv := httptest.NewServer(h)
		t.Cleanup(srv.Close)

		req, err := http.NewRequestWithContext(t.Context(), http.MethodGet, srv.URL+"/.well-known/gomode.json", http.NoBody)
		if err != nil {
			t.Fatal(err)
		}
		resp, err := srv.Client().Do(req)
		if err != nil {
			t.Fatal(err)
		}
		var settings gomode.Settings
		err = json.UnmarshalRead(resp.Body, &settings, json.RejectUnknownMembers(true))
		_ = resp.Body.Close()
		if err != nil {
			t.Fatal(err)
		}
		if err := settings.Validate(); err != nil {
			t.Fatal(err)
		}
		groups := settings.WebShell.ToolGroups
		if len(groups) != 1 || groups[0].Endpoint != "/mcp" || groups[0].ProtocolVersion != mcp.ProtocolVersion {
			t.Fatalf("tool groups %+v", groups)
		}

		var discover mcp.ServerDiscoverResult
		postMCP(t, srv, mcp.MethodServerDiscover, "", map[string]any{}, &discover)
		if discover.Instructions != svc.Instructions {
			t.Errorf("instructions %q, want %q", discover.Instructions, svc.Instructions)
		}

		var list struct {
			Tools []struct {
				Name        string         `json:"name"`
				Description string         `json:"description"`
				InputSchema jsontext.Value `json:"inputSchema"`
			} `json:"tools"`
		}
		postMCP(t, srv, mcp.MethodToolsList, "", map[string]any{}, &list)
		if len(list.Tools) != len(svc.Tools) {
			t.Fatalf("got %d tools, want %d", len(list.Tools), len(svc.Tools))
		}
		for i, got := range list.Tools {
			want := svc.Tools[i]
			if got.Name != want.Name || got.Description != want.Description || !equalJSON(t, got.InputSchema, want.InputSchema) {
				t.Errorf("tool %d: got %s %q %s, want %s %q %s", i, got.Name, got.Description, got.InputSchema, want.Name, want.Description, want.InputSchema)
			}
		}

		var call struct {
			StructuredContent jsontext.Value `json:"structuredContent"`
			IsError           bool           `json:"isError"`
		}
		postMCP(t, srv, mcp.MethodToolsCall, "water", map[string]any{"name": "water", "arguments": map[string]string{"bed": "2"}}, &call)
		if call.IsError || !equalJSON(t, call.StructuredContent, svc.Tools[1].Result) {
			t.Errorf("tools/call: %s, want %s", call.StructuredContent, svc.Tools[1].Result)
		}
	})
}

// decodeMessage decodes rec's message of kind into msg.
func decodeMessage(t *testing.T, rec *activitydata.Record, kind voicev2.MessageKind, msg any) {
	if rec.Kind != string(kind) {
		t.Fatalf("got %s, want %s", rec.Kind, kind)
	}
	if err := json.Unmarshal(rec.Message, msg, json.RejectUnknownMembers(true)); err != nil {
		t.Fatalf("%s: %v", kind, err)
	}
}

// postMCP sends a native MCP request with params, named by name when the method requires it, and decodes its result.
func postMCP(t *testing.T, srv *httptest.Server, method mcp.Method, name string, params map[string]any, result any) {
	params["_meta"] = map[string]any{
		"io.modelcontextprotocol/protocolVersion":    mcp.ProtocolVersion,
		"io.modelcontextprotocol/clientInfo":         map[string]string{"name": "voicetest", "version": "1"},
		"io.modelcontextprotocol/clientCapabilities": map[string]any{},
	}
	body, err := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
	if err != nil {
		t.Fatal(err)
	}
	req, err := http.NewRequestWithContext(t.Context(), http.MethodPost, srv.URL+"/mcp", bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Mcp-Protocol-Version", mcp.ProtocolVersion)
	req.Header.Set("Mcp-Method", string(method))
	if name != "" {
		req.Header.Set("Mcp-Name", name)
	}
	resp, err := srv.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = resp.Body.Close() })
	var rpc struct {
		Result jsontext.Value    `json:"result"`
		Error  *mcp.JSONRPCError `json:"error"`
	}
	if err := json.UnmarshalRead(resp.Body, &rpc); err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusOK || rpc.Error != nil {
		t.Fatalf("%s: status %d, error %+v", method, resp.StatusCode, rpc.Error)
	}
	if err := json.Unmarshal(rpc.Result, result); err != nil {
		t.Fatalf("%s: %v", method, err)
	}
}

// equalJSON reports whether a and b hold the same JSON value regardless of member order and spacing.
func equalJSON(t *testing.T, a, b jsontext.Value) bool {
	canonical := func(v jsontext.Value) string {
		v = bytes.Clone(v)
		if err := v.Canonicalize(); err != nil {
			t.Fatal(err)
		}
		return strings.TrimSpace(string(v))
	}
	return canonical(a) == canonical(b)
}
