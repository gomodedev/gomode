// Package v1 defines version 1 of the on-disk named IP-origin cache.
package v1

import "time"

// Cache is the cache file: the entry of each named IP origin.
type Cache map[string]Entry

// Entry contains the origin CIDRs and their refresh timestamp.
type Entry struct {
	Updated  time.Time `json:"updated"`
	Prefixes []string  `json:"prefixes"`
}
