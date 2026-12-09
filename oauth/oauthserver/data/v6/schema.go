// Storage schema specification for the OAuth store file.

package v6

import (
	"reflect"

	"github.com/maruel/apisdkgen/apispec"
)

// Storage is the schema specification of the OAuth store file.
//
// Immutable.
var Storage = apispec.Storage{
	Format: apispec.JSON,
	Types:  []reflect.Type{reflect.TypeFor[Store]()},
}
