// Voice gateway version and text subprotocol shared by HTTP and media transports.

package api

import "strings"

// ProtocolVersion identifies a published voice gateway wire contract.
type ProtocolVersion uint8

// String returns the route version name.
func (v ProtocolVersion) String() string {
	if v == ProtocolV2 {
		return "v2"
	}
	return "unsupported"
}

// TextSubprotocol returns the WebSocket subprotocol for this wire version.
func (v ProtocolVersion) TextSubprotocol() string { return "gomode.text." + v.String() }

// AcceptsTextSubprotocol permits native clients to omit negotiation. Otherwise
// the route-selected protocol must appear among the offered alternatives.
func (v ProtocolVersion) AcceptsTextSubprotocol(headers []string) bool {
	offered := false
	for _, header := range headers {
		for p := range strings.SplitSeq(header, ",") {
			p = strings.TrimSpace(p)
			if p == "" {
				continue
			}
			offered = true
			if p == v.TextSubprotocol() {
				return true
			}
		}
	}
	return !offered
}

// ProtocolV2 is the current gateway contract.
const ProtocolV2 ProtocolVersion = 0

// ProtocolVersions returns the published gateway contracts, oldest first. Hosts
// mount one route prefix per entry, so retiring a version needs no host edit.
func ProtocolVersions() []ProtocolVersion {
	return []ProtocolVersion{ProtocolV2}
}
