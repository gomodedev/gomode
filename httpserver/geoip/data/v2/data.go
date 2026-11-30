// Package v2 defines version 2 of the on-disk named IP-origin cache.
package v2

import "github.com/maruel/apisdkgen/apitime"

// Version is the cache format this package defines.
const Version = 2

// Cache is the cache file.
type Cache struct {
	// Version identifies the format; a reader discards a cache whose Version
	// differs and rebuilds it, with no migration.
	Version int `json:"version"`
	// Origins holds the entry of each named IP origin.
	Origins map[string]Entry `json:"origins"`
}

// Entry contains the origin CIDRs and their refresh timestamp.
type Entry struct {
	Updated  apitime.Time `json:"updated"`
	Prefixes []string     `json:"prefixes"`
}
