// Storage schema specification for the IP-origin cache file.

package v2

import (
	"reflect"

	"github.com/maruel/apisdkgen/apispec"
)

// Storage is the schema specification of the IP-origin cache file.
//
// Immutable.
var Storage = apispec.Storage{
	Format: apispec.JSON,
	Types:  []reflect.Type{reflect.TypeFor[Cache]()},
}
