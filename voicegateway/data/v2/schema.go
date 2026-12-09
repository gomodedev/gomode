// Storage schema specification for config.toml and voice-choices.toml.

package v2

import (
	"log/slog"
	"reflect"

	"github.com/maruel/apisdkgen/apispec"
)

// Storage is the schema specification of config.toml and voice-choices.toml.
//
// Immutable.
var Storage = apispec.Storage{
	Format: apispec.TOML,
	// Hosts embed WebRTC in their own TOML, so it is a root even though File
	// flattens it into Server.
	Types: []reflect.Type{
		reflect.TypeFor[File](),
		reflect.TypeFor[Choices](),
		reflect.TypeFor[WebRTC](),
	},
	// log_level takes the level names config.toml documents.
	SpecialTypes: []apispec.SpecialType{{
		Type:       reflect.TypeFor[slog.Level](),
		JSONSchema: `{"type":"string","enum":["debug","info","warn","error"]}`,
	}},
}
