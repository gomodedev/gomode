// Tests measuring conversations against their scenario's checks from gateway records.

package voiceeval

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"reflect"
	"testing"
	"time"

	"github.com/maruel/apisdkgen/apidto"

	"github.com/gomodedev/gomode/internal/voicetest"
	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"
)

func TestMeasure(t *testing.T) {
	t.Parallel()
	scenario := voicetest.Scenarios()["garden_to_library"]
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		t.Run("recordings", func(t *testing.T) {
			t.Parallel()
			// The recordings answer each turn after 4, 4, and 4 ms in declare, 6 and 8 ms in discover.
			// They span 13 and 20 ms, and their sessions report no usage.
			want := map[voicetest.ServerTools]*Run{
				voicetest.ServerToolsDeclare: {
					ToolCalls: 3, UnreportedUsage: 2, WallTime: 13 * time.Millisecond, FirstAnswer: 4 * time.Millisecond, Answered: 3,
					Switches: []Switch{{ServerID: "library", Handoff: "The user wants a library book about growing tomatoes. Their tomato in bed 2 needs water today."}},
				},
				voicetest.ServerToolsDiscover: {
					ToolCalls: 5, UnreportedUsage: 1, WallTime: 20 * time.Millisecond, FirstAnswer: 7 * time.Millisecond, Answered: 2,
					Switches: []Switch{{ServerID: "library"}},
				},
			}
			for _, rec := range voicetest.Recordings() {
				if rec.Scenario != "garden_to_library" {
					continue
				}
				t.Run(string(rec.ServerTools), func(t *testing.T) {
					t.Parallel()
					got, err := Measure(scenario, &rec)
					if err != nil {
						t.Fatal(err)
					}
					if got.SchemaBytes == 0 {
						t.Error("no schema bytes")
					}
					got.SchemaBytes = 0
					if !reflect.DeepEqual(got, want[rec.ServerTools]) {
						t.Errorf("got %+v\nwant %+v", got, want[rec.ServerTools])
					}
				})
			}
		})
		t.Run("failures", func(t *testing.T) {
			t.Parallel()
			// A declare conversation: an invalid call and its retry, a switch whose handoff lacks the
			// fact, then a session that never searches the library or names the book, and whose usage
			// lacks the output total.
			rec := voicetest.Recording{Scenario: "garden_to_library", ServerTools: voicetest.ServerToolsDeclare, Sessions: [][]activitydata.Record{
				{
					record(t, 1, activitydata.SourceClient, `{"kind":"session.setup","tools":[{"name":"search"}]}`),
					record(t, 2, activitydata.SourceClient, `{"kind":"user.message","text":"Which plants need water today?"}`),
					record(t, 3, activitydata.SourceGateway, `{"kind":"tool.call","id":"1","name":"search","args":{}}`),
					record(t, 4, activitydata.SourceClient, `{"kind":"tool.result","id":"1","name":"search","result":{"error":"Invalid arguments"}}`),
					record(t, 5, activitydata.SourceGateway, `{"kind":"tool.call","id":"2","name":"search","args":{"query":"water"}}`),
					record(t, 6, activitydata.SourceClient, `{"kind":"tool.result","id":"2","name":"search","result":{"plants":[]}}`),
					record(t, 12, activitydata.SourceGateway, `{"kind":"assistant.text.delta","text":"Toma","responseID":"r1"}`),
					record(t, 12, activitydata.SourceGateway, `{"kind":"assistant.text.delta","text":"to in bed 2. The Gro","responseID":"r1"}`),
					record(t, 13, activitydata.SourceGateway, `{"kind":"assistant.text.delta","text":"wer","responseID":"r2"}`),
					record(t, 13, activitydata.SourceGateway, `{"kind":"tool.call","id":"3","name":"switch_server","args":{"server_id":"library","handoff":" A book. "}}`),
					record(t, 14, activitydata.SourceClient, `{"kind":"tool.result","id":"3","name":"switch_server","result":{"server_id":"library"}}`),
					record(t, 15, activitydata.SourceGateway, `{"kind":"session.usage","sessionID":"a","provider":"p","model":"m","totals":{"inputTokens":10}}`),
					record(t, 16, activitydata.SourceGateway, `{"kind":"session.usage","sessionID":"a","provider":"p","model":"m","totals":{"inputTokens":30,"cachedTokens":20,"outputTokens":5}}`),
				},
				{
					record(t, 20, activitydata.SourceClient, `{"kind":"session.setup","tools":[]}`),
					record(t, 21, activitydata.SourceClient, `{"kind":"user.message","text":"Is one on the shelf?"}`),
					record(t, 22, activitydata.SourceGateway, `{"kind":"tool.call","id":"1","name":"hold","args":{"title":"x"}}`),
					record(t, 23, activitydata.SourceClient, `{"kind":"tool.result","id":"1","name":"hold","result":{"result":"Hold placed."}}`),
					record(t, 30, activitydata.SourceGateway, `{"kind":"session.usage","sessionID":"b","provider":"p","model":"m","totals":{"inputTokens":7}}`),
				},
			}}
			got, err := Measure(scenario, &rec)
			if err != nil {
				t.Fatal(err)
			}
			want := &Run{
				Failed:    []string{"no successful library/search call", `replies lack "grower"`},
				ToolCalls: 4, InvalidCalls: 1, RetriedCalls: 1,
				SchemaBytes: len(`[{"name":"search"}]`) + len(`[]`),
				InputTokens: 37, CachedTokens: 20, OutputTokens: 5, UnreportedUsage: 1,
				WallTime: 29 * time.Millisecond, FirstAnswer: 10 * time.Millisecond, Answered: 1,
				Switches: []Switch{{ServerID: "library", Handoff: "A book.", Missing: []string{"tomato"}}},
			}
			if !reflect.DeepEqual(got, want) {
				t.Errorf("got %+v\nwant %+v", got, want)
			}
		})
		t.Run("dispatchers", func(t *testing.T) {
			t.Parallel()
			// A discover conversation: query_service_tool refuses garden's search, which is not
			// read-only, and the model retries it through dispatch_service_tool; after the switch, a
			// query of library's search succeeds. Both searches satisfy the call checks.
			rec := voicetest.Recording{Scenario: "garden_to_library", ServerTools: voicetest.ServerToolsDiscover, Sessions: [][]activitydata.Record{{
				record(t, 1, activitydata.SourceClient, `{"kind":"session.setup","tools":[]}`),
				record(t, 2, activitydata.SourceClient, `{"kind":"user.message","text":"Which plants need water today?"}`),
				record(t, 3, activitydata.SourceGateway, `{"kind":"tool.call","id":"1","name":"query_service_tool","args":{"tool":"search","arguments":{"query":"water"}}}`),
				record(t, 4, activitydata.SourceClient, `{"kind":"tool.result","id":"1","name":"query_service_tool","result":{"server_id":"garden","url":"u","result":{"error":"search is not a read-only MCP tool. Call it with dispatch_service_tool."}}}`),
				record(t, 5, activitydata.SourceGateway, `{"kind":"tool.call","id":"2","name":"dispatch_service_tool","args":{"kind":"mcp","tool":"search","arguments":{"query":"water"}}}`),
				record(t, 6, activitydata.SourceClient, `{"kind":"tool.result","id":"2","name":"dispatch_service_tool","result":{"server_id":"garden","url":"u","result":{"plants":[]}}}`),
				record(t, 7, activitydata.SourceGateway, `{"kind":"assistant.text.delta","text":"Your tomato needs water.","responseID":"r1"}`),
				record(t, 8, activitydata.SourceGateway, `{"kind":"tool.call","id":"3","name":"switch_server","args":{"server_id":"library"}}`),
				record(t, 9, activitydata.SourceClient, `{"kind":"tool.result","id":"3","name":"switch_server","result":{"server_id":"library"}}`),
				record(t, 10, activitydata.SourceGateway, `{"kind":"tool.call","id":"4","name":"query_service_tool","args":{"tool":"search","arguments":{"query":"tomatoes"}}}`),
				record(t, 11, activitydata.SourceClient, `{"kind":"tool.result","id":"4","name":"query_service_tool","result":{"server_id":"library","url":"u","result":{"books":[]}}}`),
				record(t, 12, activitydata.SourceGateway, `{"kind":"assistant.text.delta","text":"The Grower's Handbook.","responseID":"r2"}`),
			}}}
			got, err := Measure(scenario, &rec)
			if err != nil {
				t.Fatal(err)
			}
			if len(got.Failed) != 0 || got.ToolCalls != 4 || got.InvalidCalls != 1 || got.RetriedCalls != 1 {
				t.Errorf("Failed %q, ToolCalls %d, InvalidCalls %d, RetriedCalls %d; want none, 4, 1, 1",
					got.Failed, got.ToolCalls, got.InvalidCalls, got.RetriedCalls)
			}
		})
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		rec := voicetest.Recording{Scenario: "garden_to_library", ServerTools: voicetest.ServerToolsDiscover, Sessions: [][]activitydata.Record{{
			record(t, 1, activitydata.SourceClient, `{"kind":"tool.result","id":"1","name":"search","result":{}}`),
		}}}
		if _, err := Measure(scenario, &rec); err == nil {
			t.Fatal("measured a result without a call")
		}
	})
}

// record is an activity record of msg, whose kind it reads, at ms milliseconds.
func record(t *testing.T, ms int64, src activitydata.Source, msg string) activitydata.Record {
	var env struct {
		Kind string `json:"kind"`
	}
	if err := json.Unmarshal([]byte(msg), &env); err != nil {
		t.Fatal(err)
	}
	return activitydata.Record{Timestamp: apidto.UnixMilli(ms), Source: src, Protocol: "v2", Kind: env.Kind, Message: jsontext.Value(msg)}
}
