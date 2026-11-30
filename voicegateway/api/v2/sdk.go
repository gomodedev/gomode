// SDK generation specification for the voice gateway API.

package v2

import (
	"encoding/json/jsontext"
	"reflect"

	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	"github.com/maruel/apisdkgen/apispec"
)

// SDKAPI is the SDK generation specification for the voice gateway API.
//
// Immutable
var SDKAPI = apispec.Config[voiceapi.ErrorCode]{
	Routes: Routes,
	SDKPackagePaths: map[string]struct{}{
		reflect.TypeFor[StatusResp]().PkgPath():             {},
		reflect.TypeFor[voiceapi.ErrorResponse]().PkgPath(): {},
	},
	ExtraSeeds: []reflect.Type{
		reflect.TypeFor[voiceapi.ErrorResponse](),
		reflect.TypeFor[MessageEnvelope](),
		reflect.TypeFor[SessionSetup](),
		reflect.TypeFor[ContextUpdate](),
		reflect.TypeFor[UserMessage](),
		reflect.TypeFor[ToolResult](),
		reflect.TypeFor[TurnCancel](),
		reflect.TypeFor[SessionClose](),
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
		reflect.TypeFor[TurnStatus](),
		reflect.TypeFor[Interrupted](),
		reflect.TypeFor[Error](),
	},
	DocumentExtraSeeds: true,
	AcceptBreaks: apispec.AcceptedBreaks{
		Tag:    "v0.6.0",
		Breaks: []string{`type SessionSetup: field "tools" no longer accepts null`},
	},
	KotlinPackage: "com.fghbuild.voicegateway.sdk.v2",
	APIDocTitle:   "Voice Gateway v2 API Reference",
	APIDocIntro:   "RESTful JSON signaling API served at `/api/voicegateway/v2/voice/`.",
	SpecialTypes: []apispec.SpecialType{
		{
			Type:       reflect.TypeFor[jsontext.Value](),
			TSType:     "any /* json.RawMessage */",
			KTType:     "JsonElement",
			SwiftType:  "JSONValue",
			DocType:    "JSONValue",
			TSValidate: "%[1]s",
		},
		{
			Type:      reflect.TypeFor[map[string]any](),
			TSType:    "{ [key: string]: any /* json.RawMessage */}",
			KTType:    "Map<String, JsonElement>",
			SwiftType: "[String: JSONValue]",
			DocType:   "Record<string, JSONValue>",
		},
	},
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
