// Tests session instruction layout: server instructions before the language, with no residual placeholders.

package policy

import (
	"strings"
	"testing"

	"golang.org/x/text/language"
)

func TestRender(t *testing.T) {
	t.Parallel()
	t.Run("server instructions precede language", func(t *testing.T) {
		t.Parallel()
		got := Render("  Describe this library.\n", language.MustParse("fr-CA"))
		if !strings.HasSuffix(got, "\n\nDescribe this library.\n\nThe user speaks Canadian French. Reply in Canadian French.") {
			t.Fatalf("Render() = %q", got)
		}
		if strings.Contains(got, "{{") {
			t.Fatalf("placeholder left: %q", got)
		}
	})
	t.Run("blank server instructions", func(t *testing.T) {
		t.Parallel()
		got := Render(" \n", language.MustParse("en-US"))
		if strings.Contains(got, "\n\n\n") || strings.Contains(got, "{{") {
			t.Fatalf("Render() = %q", got)
		}
		if !strings.HasSuffix(got, ".\n\nThe user speaks American English. Reply in American English.") {
			t.Fatalf("Render() = %q", got)
		}
	})
	t.Run("language without an English name", func(t *testing.T) {
		t.Parallel()
		// qaa is in the private-use range, which CLDR does not name.
		if got := Render("", language.MustParse("qaa")); !strings.HasSuffix(got, "\n\nThe user speaks qaa. Reply in qaa.") {
			t.Fatalf("Render() = %q", got)
		}
	})
}
