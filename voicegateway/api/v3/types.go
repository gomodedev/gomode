// Exported request and response types for the voice gateway API.

package v3

import (
	"slices"
)

// VoiceSessionTicketReq authorizes a browser control WebSocket upgrade.
// Embedded hosts authenticate this HTTP request before dispatch.
type VoiceSessionTicketReq struct {
	// ChoiceID selects a choice that offers Transport, bound to the issued
	// ticket. Empty uses the transport's default choice.
	ChoiceID string `json:"choiceID,omitempty"`
	// Transport is the session's transport, bound to the issued ticket.
	Transport VoiceTransport `json:"transport"`
	// Service authorizes a session on a standalone gateway.
	Service *ServiceAuthorization `json:"service,omitzero"`
}

// VoiceSessionTicketResp carries a single-use ticket that expires after 30
// seconds. Connect to /api/voicegateway/v3/voice/session/browser with the
// gomode.ticket.<ticket> WebSocket subprotocol alongside gomode.session.v3.
// Never put it in a URL or store it persistently.
type VoiceSessionTicketResp struct {
	Ticket string `json:"ticket"`
}

// ServiceAuthorization identifies the host and carries its scoped gateway token.
type ServiceAuthorization struct {
	Kind       string `json:"kind"`
	InstanceID string `json:"instanceID"`
	BaseURL    string `json:"baseURL"`
	Token      string `json:"token"`
}

// VoiceTransport identifies how clients communicate with a voice choice.
type VoiceTransport string

// Clients ignore a transport they do not know, so a gateway can offer a new
// one beside these.
const (
	// VoiceTransportText carries text with client speech recognition and synthesis.
	VoiceTransportText VoiceTransport = "text"
	// VoiceTransportWebRTC carries audio through a WebRTC peer connection to
	// the gateway.
	VoiceTransportWebRTC VoiceTransport = "webrtc"
)

// VoiceChoice describes a selectable backend without exposing its credentials.
type VoiceChoice struct {
	// ID is the operator-configured id. It stays the same while the choice's
	// settings change, so clients save it; a saved id the catalog no longer
	// lists falls back to the default.
	ID         string           `json:"id"`
	Label      string           `json:"label"`
	Transports []VoiceTransport `json:"transports"`
	// Voices lists the selectable voices. Omitted when the choice does not
	// offer voice selection.
	Voices []Voice `json:"voices,omitempty"`
	// SpeechModes lists supported input/output ownership combinations.
	// Missing metadata from older gateways means transport defaults only.
	SpeechModes []SpeechConfig `json:"speechModes,omitempty"`
	// Composable allows independent recognition and synthesis model selections.
	Composable bool `json:"composable,omitzero"`
	// Media is the remote end of the media peer of the webrtc transport:
	// gateway or provider. Omitted when the choice does not offer webrtc.
	// Clients ignore a choice whose media they do not support, as they ignore
	// an unknown transport.
	Media PeerRemote `json:"media,omitempty"`
}

// Voice is one selectable voice of a voice choice or synthesis model.
type Voice struct {
	// Name is the [SessionSetup].voice.name that selects this voice.
	Name string `json:"name"`
	// Language is the ISO 639-1 code of the only language the voice speaks,
	// such as "fr". Clients offer the voice only in sessions whose language
	// tag has that base subtag, and session.setup rejects it in another.
	// Empty means the voice speaks every language the model does.
	Language string `json:"language,omitempty"`
	// Default marks the voice a session speaks with when [SessionSetup].voice.name
	// is empty and the session language is one the voice speaks. A list has
	// either one default without a language or at most one default per
	// language; clients reject a list that mixes both. A list without a
	// default leaves the choice to the provider.
	Default bool `json:"default,omitzero"`
}

// RecognitionModel identifies one configured recognition stage without
// exposing endpoints or credentials.
type RecognitionModel struct {
	// ID is the operator-configured id; it stays the same while the stage's
	// settings change.
	ID    string `json:"id"`
	Label string `json:"label"`
}

// SynthesisModel identifies one configured synthesis stage without exposing
// endpoints or credentials.
type SynthesisModel struct {
	// ID is the operator-configured id; it stays the same while the stage's
	// settings change.
	ID    string `json:"id"`
	Label string `json:"label"`
	// Voices lists the selectable voices. Omitted when the stage offers no
	// voice selection.
	Voices []Voice `json:"voices,omitempty"`
}

// VoiceChoiceDefault names the choice a transport family uses when a session
// omits choiceID. A family is one transport: WebRTC audio for gateway speech,
// or text for client speech with a gateway LLM.
type VoiceChoiceDefault struct {
	// Transport is the family this default applies to.
	Transport VoiceTransport `json:"transport"`
	// ID names a choice that offers Transport.
	ID string `json:"id"`
}

// VoiceChoicesResp advertises the available voice choices and one default per
// offered family.
type VoiceChoicesResp struct {
	Choices []VoiceChoice `json:"choices"`
	// Defaults holds one entry per offered transport, ordered by transport name.
	Defaults []VoiceChoiceDefault `json:"defaults"`
	// RecognitionModels lists gateway recognition stages in preference order.
	RecognitionModels []RecognitionModel `json:"recognitionModels,omitempty"`
	// SynthesisModels lists gateway synthesis stages in preference order.
	SynthesisModels []SynthesisModel `json:"synthesisModels,omitempty"`
}

// DefaultChoiceID returns the default choice for transport, or "" when the
// gateway offers no choice for it.
func (r *VoiceChoicesResp) DefaultChoiceID(transport VoiceTransport) string {
	for _, d := range r.Defaults {
		if d.Transport == transport {
			return d.ID
		}
	}
	return ""
}

// VoiceGatewayInfoResp describes the gateway server itself, apart from the
// voice catalog, so it stays available when the catalog fails.
type VoiceGatewayInfoResp struct {
	// Version is the build identity of the Go Mode module the gateway runs: a
	// release such as v0.7.1, a pseudo-version, or (devel). Clients display it
	// verbatim and must not parse it. Omitted when the build has no metadata.
	Version string `json:"version,omitempty"`
}

// DefaultChoices returns one default per transport offered by choices.
//
// A transport uses the first preferred entry that names a choice offering it,
// and otherwise the first choice that offers it. Transports no choice offers are
// omitted.
func DefaultChoices(choices []VoiceChoice, preferred []VoiceChoiceDefault) []VoiceChoiceDefault {
	var out []VoiceChoiceDefault
	for _, transport := range []VoiceTransport{VoiceTransportText, VoiceTransportWebRTC} {
		id := ""
		for _, p := range preferred {
			if p.Transport == transport && choiceOffers(choices, p.ID, transport) {
				id = p.ID
				break
			}
		}
		if id == "" {
			for i := range choices {
				if slices.Contains(choices[i].Transports, transport) {
					id = choices[i].ID
					break
				}
			}
		}
		if id != "" {
			out = append(out, VoiceChoiceDefault{Transport: transport, ID: id})
		}
	}
	return out
}

func choiceOffers(choices []VoiceChoice, id string, transport VoiceTransport) bool {
	return id != "" && slices.ContainsFunc(choices, func(ch VoiceChoice) bool {
		return ch.ID == id && slices.Contains(ch.Transports, transport)
	})
}
