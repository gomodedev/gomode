// Test doubles: FakeServer for voicegateway.Server, ServeSession, VoiceChoices

// Package voicegatewaytest fakes [voicegateway.Server] for tests that serve a voice gateway handler.
package voicegatewaytest

import (
	"context"
	"net/http"

	"github.com/gomodedev/gomode/voicegateway"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// FakeServer is a [voicegateway.Server] that lists no choices and implements
// none of the v2 method sets, so the handler serves no voice session.
type FakeServer struct{}

// ServeSession replies 503: with no choices, the handler never starts a
// session.
func (*FakeServer) ServeSession(_ context.Context, w http.ResponseWriter, _ *http.Request, _ voicegateway.SessionStart) error {
	w.WriteHeader(http.StatusServiceUnavailable)
	return nil
}

// VoiceChoices returns an empty catalog.
func (*FakeServer) VoiceChoices() voicev3.VoiceChoicesResp {
	return voicev3.VoiceChoicesResp{Choices: []voicev3.VoiceChoice{}}
}
