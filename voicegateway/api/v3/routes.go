// Voice gateway API route declarations used by the SDK generator.

package v3

import (
	"reflect"

	"github.com/maruel/apisdkgen/apispec"
)

// Routes lists the voice gateway JSON API endpoints used by the SDK generator.
// It excludes the WebSocket routes, which carry no JSON request or response
// body: GET /api/voicegateway/v3/voice/session/browser, which redeems a session
// ticket, and GET /api/voicegateway/v3/voice/text, Android's text sessions.
// Each speaks the messages of [MessageKind].
//
// The /rtc routes serve only Android, which still opens WebRTC sessions with an
// HTTP offer.
//
// Immutable.
var Routes = []apispec.Route{
	{Name: "voiceGatewayInfo", Doc: "Describes the gateway server, such as its build version.", Method: "GET", Path: "/api/voicegateway/v3/voice/info", Resp: reflect.TypeFor[VoiceGatewayInfoResp](), Category: "Voice", HeadersArg: true},
	{Name: "voiceChoices", Doc: "Lists available voice choices and their supported transports.", Method: "GET", Path: "/api/voicegateway/v3/voice/choices", Resp: reflect.TypeFor[VoiceChoicesResp](), Category: "Voice", HeadersArg: true},
	{
		Category:   "Voice",
		HeadersArg: true,
		Name:       "voiceSessionTicket",
		Doc:        "Authorizes a browser control WebSocket upgrade with a short-lived, single-use ticket.",
		Method:     "POST",
		Path:       "/api/voicegateway/v3/voice/session/ticket",
		Req:        reflect.TypeFor[VoiceSessionTicketReq](),
		Resp:       reflect.TypeFor[VoiceSessionTicketResp](),
	},
	{
		Category:               "Voice",
		HeadersArg:             true,
		Name:                   "voiceRTCOffer",
		Doc:                    "Exchanges a WebRTC SDP offer for an answer, opening an Android data channel session.",
		Method:                 "POST",
		Path:                   "/api/voicegateway/v3/voice/rtc/offer",
		Req:                    reflect.TypeFor[VoiceRTCOfferReq](),
		Resp:                   reflect.TypeFor[VoiceRTCAnswerResp](),
		SkipContentNegotiation: true,
	},
	{
		Category:               "Voice",
		HeadersArg:             true,
		Name:                   "diagnoseVoiceRTC",
		Doc:                    "Returns structured WebRTC connectivity diagnostics for a voice bridge session.",
		Method:                 "POST",
		Path:                   "/api/voicegateway/v3/voice/rtc/{sessionID}/diagnostics",
		Req:                    reflect.TypeFor[VoiceRTCDiagnosticsReq](),
		Resp:                   reflect.TypeFor[VoiceRTCDiagnosticsResp](),
		SkipContentNegotiation: true,
	},
	{
		Category:               "Voice",
		HeadersArg:             true,
		Name:                   "closeVoiceRTC",
		Doc:                    "Closes a WebRTC voice bridge session.",
		Method:                 "POST",
		Path:                   "/api/voicegateway/v3/voice/rtc/{sessionID}",
		Resp:                   reflect.TypeFor[StatusResp](),
		SkipContentNegotiation: true,
	},
}
