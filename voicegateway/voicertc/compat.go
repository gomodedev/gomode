// Adapts the v2 session contract at the RTC and text transport boundaries.

// TODO(2026-12-22): delete this file with voiceapi.ProtocolV2; see its removal condition.

package voicertc

import (
	"encoding/json/v2"

	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// clientProtocolMessage returns data, a client message in wire version v, as
// v3. A v2 session.setup passes through the v2 schema, which strips each
// tool's readOnly and async, so a v2 client's tools always run as sync.
func clientProtocolMessage(v voiceapi.ProtocolVersion, data []byte) ([]byte, error) {
	if v != voiceapi.ProtocolV2 {
		return data, nil
	}
	var env voicev2.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return nil, err
	}
	if env.Kind != voicev2.MessageKindSessionSetup {
		return data, nil
	}
	var setup voicev2.SessionSetup
	if err := json.Unmarshal(data, &setup); err != nil {
		return nil, err
	}
	return json.Marshal(&setup)
}

// serverProtocolMessage returns data, a v3 gateway message, in wire version v.
// v2 reports a cancelled tool call as an interruption by the tool, and every
// other interruption as one by the user.
func serverProtocolMessage(v voiceapi.ProtocolVersion, data []byte) ([]byte, error) {
	if v != voiceapi.ProtocolV2 {
		return data, nil
	}
	var env voicev3.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return nil, err
	}
	switch env.Kind {
	case voicev3.MessageKindToolCancel:
		return json.Marshal(&voicev2.Interrupted{Kind: voicev2.MessageKindInterrupted, Source: voicev2.InterruptSourceTool, Message: "tool call cancelled"})
	case voicev3.MessageKindInterrupted:
		var msg voicev3.Interrupted
		if err := json.Unmarshal(data, &msg); err != nil {
			return nil, err
		}
		return json.Marshal(&voicev2.Interrupted{Kind: voicev2.MessageKindInterrupted, Source: voicev2.InterruptSourceUser, Message: msg.Message})
	default:
		return data, nil
	}
}
