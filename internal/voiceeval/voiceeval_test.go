// Tests the server context and the tool declarations of a conversation, as Android's are.

package voiceeval

import (
	"encoding/json/jsontext"
	"fmt"
	"maps"
	"strings"
	"testing"

	"github.com/gomodedev/gomode/internal/voicetest"
	"github.com/gomodedev/gomode/mcp"
)

func TestConversation(t *testing.T) {
	t.Parallel()
	t.Run("declarations", func(t *testing.T) {
		t.Parallel()
		// Mirrors VoiceSessionTest.voiceToolDeclarationsMarkOnlyReadOnlyToolsReadOnlyAndAsync.
		tools := []mcp.ToolDescriptor{
			{Name: "lookup", Annotations: &mcp.ToolAnnotations{ReadOnlyHint: true}},
			{Name: "write", Annotations: &mcp.ToolAnnotations{IdempotentHint: true}},
			{Name: "plain"},
		}
		hints := func(mode voicetest.ServerTools) map[string][2]bool {
			v := &conversation{
				c:        &Client{ServerTools: mode},
				services: []*service{{ID: "a", Label: "A", tools: tools}},
				activeID: "a",
			}
			got := map[string][2]bool{}
			for _, d := range v.declarations() {
				got[d.Name] = [2]bool{d.ReadOnly, d.Async}
			}
			return got
		}
		want := map[string][2]bool{"hang_up": {}, "mute": {}, "lookup": {true, true}, "write": {}, "plain": {}}
		if got := hints(voicetest.ServerToolsDeclare); !maps.Equal(got, want) {
			t.Fatalf("Declare all: ReadOnly, Async = %v, want %v", got, want)
		}
		want = map[string][2]bool{
			"hang_up": {}, "mute": {}, discoverTool: {}, dispatchTool: {}, queryTool: {true, true}, readResourceTool: {},
		}
		if got := hints(voicetest.ServerToolsDiscover); !maps.Equal(got, want) {
			t.Fatalf("Discover on demand: ReadOnly, Async = %v, want %v", got, want)
		}
	})
	t.Run("catalog", func(t *testing.T) {
		t.Parallel()
		// Mirrors ServiceCatalogTest's query of a tool that is not read-only: it is refused before any call.
		schemas := map[string]jsontext.Value{}
		for _, d := range catalogTools {
			schemas[d.Name] = d.Parameters
		}
		catalog, err := newValidator(schemas)
		if err != nil {
			t.Fatal(err)
		}
		v := &conversation{
			c:                &Client{ServerTools: voicetest.ServerToolsDiscover},
			services:         []*service{{ID: "a", URL: "https://a.invalid", tools: []mcp.ToolDescriptor{{Name: "write"}}}},
			activeID:         "a",
			catalogValidator: catalog,
		}
		got := v.catalog(t.Context(), queryTool, jsontext.Value(`{"tool":"write","arguments":{}}`))
		want := `{"server_id":"a","url":"https://a.invalid","result":` +
			`{"error":"write is not a read-only MCP tool. Call it with dispatch_service_tool."}}`
		if string(got) != want {
			t.Fatalf("got %s\nwant %s", got, want)
		}
	})
	t.Run("serverContext", func(t *testing.T) {
		t.Parallel()
		t.Run("one server", func(t *testing.T) {
			t.Parallel()
			v := &conversation{services: []*service{{ID: "a", Label: "A"}}, activeID: "a"}
			if got, want := v.serverContext(), "Active server: A [a]"; got != want {
				t.Fatalf("got %q, want %q", got, want)
			}
		})
		t.Run("bounded", func(t *testing.T) {
			t.Parallel()
			// Mirrors VoiceConversationTest.otherServersAreBoundedAndTheCutIsMarked.
			v := &conversation{activeID: "active"}
			for i := range 11 {
				label := fmt.Sprintf("S%d", i)
				if i == 0 {
					label = strings.Repeat("x", 63) + "😀tail"
				}
				v.services = append(v.services, &service{ID: fmt.Sprintf("id%d", i), Label: label})
			}
			v.services = append(v.services, &service{ID: "active", Label: "Active"})
			listed := []string{strings.Repeat("x", 63) + " [id0]"}
			for i := 1; i < 10; i++ {
				listed = append(listed, fmt.Sprintf("S%d [id%d]", i, i))
			}
			want := "Active server: Active [active]\nOther servers: " + strings.Join(listed, ", ") + ", …"
			if got := v.serverContext(); got != want {
				t.Fatalf("got %q\nwant %q", got, want)
			}
		})
	})
}
