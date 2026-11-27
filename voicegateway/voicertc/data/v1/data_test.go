// Tests that encoding/json/v2 reads the activity rows released binaries wrote.

package v1

import (
	"encoding/json"
	jsonv2 "encoding/json/v2"
	"reflect"
	"testing"
	"time"
)

func TestRecord(t *testing.T) {
	t.Parallel()
	current := Record{Timestamp: time.Date(2026, 1, 1, 0, 0, 0, 123000000, time.UTC), Source: SourceClient, Protocol: "v2", Kind: "user.message", Message: json.RawMessage(`{"kind":"user.message","text":"<b> & é"}`)}
	// Released binaries wrote each row with this encoding/json v1 call.
	currentRow, err := json.Marshal(current)
	if err != nil {
		t.Fatal(err)
	}
	for name, tc := range map[string]struct {
		row  string
		want Record
	}{
		"protocol": {string(currentRow), current},
		// v0.4.0 wrote rows before Record had Protocol.
		"no protocol": {
			`{"ts":"2026-01-01T00:00:00Z","src":"gateway","kind":"tool.call","msg":{"kind":"tool.call","id":"1","name":"t","args":{}}}`,
			Record{Timestamp: time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC), Source: SourceGateway, Kind: "tool.call", Message: json.RawMessage(`{"kind":"tool.call","id":"1","name":"t","args":{}}`)},
		},
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			var got Record
			if err := jsonv2.Unmarshal([]byte(tc.row), &got); err != nil {
				t.Fatal(err)
			}
			// v1 escapes <, > and & in msg; compare its value, not its bytes.
			var gotMsg, wantMsg any
			if err := json.Unmarshal(got.Message, &gotMsg); err != nil {
				t.Fatal(err)
			}
			if err := json.Unmarshal(tc.want.Message, &wantMsg); err != nil {
				t.Fatal(err)
			}
			want := tc.want
			got.Message, want.Message = nil, nil
			if !reflect.DeepEqual(got, want) || !reflect.DeepEqual(gotMsg, wantMsg) {
				t.Fatalf("row %s decoded as %+v %v", tc.row, got, gotMsg)
			}
		})
	}
}
