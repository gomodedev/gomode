// Storage schema specification for the activity log.

package v2

import (
	"reflect"

	"github.com/maruel/apisdkgen/apispec"
)

// Storage is the schema specification of the activity log; each JSON Lines row is a Record.
//
// Immutable.
var Storage = apispec.Storage{
	Format: apispec.JSON,
	Types:  []reflect.Type{reflect.TypeFor[Record]()},
}
