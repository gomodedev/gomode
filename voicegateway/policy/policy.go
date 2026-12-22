// Voice instruction policy: embedded instructions.txt, output language rendering

// Package policy owns voice instructions shared by gateways and bundled offline engines.
//
// The common policy covers voice behavior, quiet context updates, isolation between servers, and
// the selected output language. Clients add no behavioral prose and send no greeting or model turn
// on session.ready; the connected chime signals readiness. Network recovery replays the newest
// finalized transcript as "speaker: text" lines. Empty MCP server instructions are valid, so deploy
// the policy-owning gateway before rolling out clients that omit common policy.
package policy

import (
	_ "embed"
	"strings"

	"golang.org/x/text/language"
	"golang.org/x/text/language/display"
)

// Instructions is the immutable common voice policy template. SDK generation bundles
// these exact bytes for offline engines; clients do not maintain a second policy.
//
// The template owns the prompt layout: the shared policy frames the session,
// {{instructions}} receives the server instructions, and the selected language
// comes last so server instructions cannot override it. Each {{language}}
// receives the language's English name, such as "Canadian French" for fr-CA,
// since models follow a named language more reliably than a BCP 47 tag.
// Offline engines render it with the same rules as Render, naming the
// language with their platform's English display name.
//
//go:embed instructions.txt
var Instructions string

// Render returns the system instruction for a session in language. Blank
// server instructions leave no empty paragraph. A tag without an English name
// is named by its BCP 47 form.
func Render(instructions string, lang language.Tag) string {
	instructions = strings.TrimSpace(instructions)
	paragraph := "\n\n" + instructions
	if instructions == "" {
		paragraph = ""
	}
	name := display.English.Tags().Name(lang)
	if name == "" {
		name = lang.String()
	}
	out := strings.Replace(strings.TrimSpace(Instructions), "\n\n{{instructions}}", paragraph, 1)
	return strings.ReplaceAll(out, "{{language}}", name)
}
