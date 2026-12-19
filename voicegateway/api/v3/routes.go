// Voice gateway API route declarations used by the SDK generator.

package v3

import (
	"reflect"

	"github.com/maruel/apisdkgen/apispec"
)

// Routes lists the voice gateway JSON API endpoints used by the SDK generator.
// It excludes the control WebSocket routes, which carry no JSON request or
// response body and speak the messages of [MessageKind]:
//
//   - GET /api/voicegateway/v3/voice/session/browser redeems a session ticket.
//   - GET /api/voicegateway/v3/voice/session serves native clients. It takes
//     the session's transport and optional choiceID as query parameters and
//     the gomode.session.v3 subprotocol. A standalone gateway authorizes the
//     upgrade with the Authorization bearer token and the X-Service-Kind,
//     X-Service-Instance and X-Service-Origin headers that carry the other
//     [ServiceAuthorization] fields; an embedding host authenticates it.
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
}
