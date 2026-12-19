// Voice gateway versions and WebSocket subprotocols shared by HTTP and media transports.

package api

import (
	"context"
	"strings"
)

// ProtocolVersion identifies a published voice gateway wire contract.
type ProtocolVersion uint8

const (
	// ProtocolV3 is the current gateway contract and the default for direct
	// bridge calls.
	ProtocolV3 ProtocolVersion = iota

	// TODO(2026-12-22): delete v2 once this date has passed and two release tags contain v3.
	// Count them with `git tag --contains` on the commit that added api/v3. Delete ProtocolV2,
	// api/v2, voicertc/compat.go and voicertc/compat_test.go, every other TODO(2026-12-22)
	// marker under voicegateway, such as in voicertc/activity_log.go, the v2 SDK in sdk/voicegateway
	// with its package.json export, the v2-only routes in voicegateway/http.go, and the v2 tests.
	// Every client in this repository speaks v3.

	// ProtocolV2 is the gateway contract published with Go Mode v0.4.0.
	ProtocolV2
)

// ProtocolVersions returns the published gateway contracts, oldest first. Hosts
// mount one route prefix per entry, so retiring a version needs no host edit.
func ProtocolVersions() []ProtocolVersion {
	return []ProtocolVersion{ProtocolV2, ProtocolV3}
}

// String returns the route version name.
func (v ProtocolVersion) String() string {
	switch v {
	case ProtocolV2:
		return "v2"
	case ProtocolV3:
		return "v3"
	default:
		return "unsupported"
	}
}

// TextSubprotocol returns the WebSocket subprotocol of the /voice/text route
// for this wire version.
func (v ProtocolVersion) TextSubprotocol() string { return "gomode.text." + v.String() }

// SessionSubprotocol returns the WebSocket subprotocol of the control
// WebSocket, the /voice/session/browser route, for this wire version.
func (v ProtocolVersion) SessionSubprotocol() string { return "gomode.session." + v.String() }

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

type protocolVersionKey struct{}

// WithProtocolVersion binds the route-selected wire contract to the session
// that the request opens.
func WithProtocolVersion(ctx context.Context, v ProtocolVersion) context.Context {
	return context.WithValue(ctx, protocolVersionKey{}, v)
}

// ProtocolVersionFromContext returns the wire contract bound by
// [WithProtocolVersion], or [ProtocolV3] when none is bound.
func ProtocolVersionFromContext(ctx context.Context) ProtocolVersion {
	v, _ := ctx.Value(protocolVersionKey{}).(ProtocolVersion)
	return v
}
