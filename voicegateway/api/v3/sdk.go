// SDK generation specification for the voice gateway API.

package v3

import (
	"reflect"

	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	"github.com/maruel/apisdkgen/apispec"
)

// SDKAPI is the SDK generation specification for the voice gateway API.
//
// Immutable.
var SDKAPI = apispec.Config[voiceapi.ErrorCode]{
	Routes: Routes,
	SDKPackagePaths: []string{
		reflect.TypeFor[StatusResp]().PkgPath(),
		reflect.TypeFor[voiceapi.ErrorCode]().PkgPath(),
	},
	ExtraSeeds: []reflect.Type{
		reflect.TypeFor[MessageEnvelope](),
		reflect.TypeFor[SessionSetup](),
		reflect.TypeFor[ContextUpdate](),
		reflect.TypeFor[UserMessage](),
		reflect.TypeFor[ToolResult](),
		reflect.TypeFor[TurnCancel](),
		reflect.TypeFor[SessionClose](),
		reflect.TypeFor[SessionResume](),
		reflect.TypeFor[SessionResumed](),
		reflect.TypeFor[PeerPlan](),
		reflect.TypeFor[PeerOffer](),
		reflect.TypeFor[PeerAnswer](),
		reflect.TypeFor[RTCOffer](),
		reflect.TypeFor[RTCAnswer](),
		reflect.TypeFor[SessionReady](),
		reflect.TypeFor[SessionStatus](),
		reflect.TypeFor[SessionUsage](),
		reflect.TypeFor[TranscriptDelta](),
		reflect.TypeFor[TranscriptDraft](),
		reflect.TypeFor[AssistantTextDelta](),
		reflect.TypeFor[ReasoningDelta](),
		reflect.TypeFor[SpeechStarted](),
		reflect.TypeFor[SpeechEnded](),
		reflect.TypeFor[UserSpeechStarted](),
		reflect.TypeFor[ToolCall](),
		reflect.TypeFor[ToolCancel](),
		reflect.TypeFor[TurnStatus](),
		reflect.TypeFor[Interrupted](),
		reflect.TypeFor[Error](),
	},
	DocumentExtraSeeds: true,
	KotlinPackage:      "com.fghbuild.voicegateway.sdk.v3",
	APIDocTitle:        "Voice Gateway v3 API Reference",
	APIDocIntro:        "JSON API served at `/api/voicegateway/v3/voice/`; sessions run over its control WebSocket.",
	ErrorCodes: []apispec.ErrorCodeSpec[voiceapi.ErrorCode]{
		{Code: voiceapi.CodeBadRequest, Status: 400},
		{Code: voiceapi.CodeVoiceBridgeUnavailable, Status: 503},
		{Code: voiceapi.CodeUnauthorized, Status: 401},
		{Code: voiceapi.CodeVoiceOfferFailed, Status: 500},
		{Code: voiceapi.CodeRateLimited, Status: 429},
		{Code: voiceapi.CodeNotFound, Status: 404},
		{Code: voiceapi.CodeForbidden, Status: 403},
	},
}
