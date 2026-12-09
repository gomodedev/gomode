// Tests the server context that names the active server and lists the others, as Android's does.

package voiceeval

import (
	"fmt"
	"strings"
	"testing"
)

func TestConversation(t *testing.T) {
	t.Parallel()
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
