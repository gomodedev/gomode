// Test fixtures: recorded voice gateway text session JSONL, gateway replies by message kind

// Package voicetest holds recorded voice gateway sessions and the fixture services they run against.
//
// testdata/text_session.jsonl holds the recording in the activity log format of
// voicegateway/voicertc/data/v2, with fixed timestamps and response IDs.
// voicegateway/voicertc's TestServeTextChoice/trace drives the production text
// session with its client messages, checks that the activity log matches the
// messages on the wire, and fails when the log differs from the recording.
// Regenerate it with:
//
//	go test ./voicegateway/voicertc -run 'TestServeTextChoice/trace' -update
//
// The web voice tests replay the file, and the Android voice fixture serves its
// gateway replies, so client tests cannot assume messages the gateway does not
// send.
//
// # Scenarios
//
// testdata/scenarios/<name>/scenario.json is a [Scenario]: the user's turns, the
// fixture services, their instructions, MCP tools, and tool results, and the
// [Checks] a live run must pass. Go and the Android unit tests
// decode it strictly, rejecting unknown members; [Service.Handler] serves a
// service. Beside it, <mode>/session-<n>.jsonl, where mode is a [ServerTools]
// value, holds the n-th gateway session of one conversation recorded against
// the scenario in that mode, in the activity log format. A Declare-all switch
// restarts the gateway session with the same session.setup conversationID, so
// it records a session per server. Recordings refer to servers by
// the ID of each [Service] and to a service's URL as https://<ID>.invalid; replay maps the
// IDs and URLs a client uses, and the conversationID, to the recorded ones.
// Gateway frames are the scripted model behavior a replay feeds the client;
// client frames are what the client must send in reply. A recording's
// user.message texts are a prefix of the scenario's turns.
//
// The Android client wrote the client frames. Its VoiceRecordingReplayTest
// replays each recording through DeviceVoiceSession and rewrites the client
// frames, keeping the gateway frames' messages and labelling every frame with
// the protocol the client speaks, with:
//
//	cd android && VOICE_REPLAY_UPDATE=1 ./gradlew :gomode:testDebugUnitTest \
//	    --tests '*VoiceRecordingReplayTest' --rerun
package voicetest

import (
	_ "embed"
	"encoding/json/jsontext"

	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"

	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// TextSession returns the recorded text session in wire order.
func TextSession() []activitydata.Record {
	return decodeRecording("testdata/text_session.jsonl", textSession)
}

// GatewayReplies returns the gateway messages recorded after the first client
// message of kind, up to the next client message. It returns nil when no
// client message has that kind.
func GatewayReplies(kind voicev3.MessageKind) []jsontext.Value {
	records := TextSession()
	for i, r := range records {
		if r.Source != activitydata.SourceClient || r.Kind != string(kind) {
			continue
		}
		var replies []jsontext.Value
		for _, reply := range records[i+1:] {
			if reply.Source == activitydata.SourceClient {
				break
			}
			replies = append(replies, reply.Message)
		}
		return replies
	}
	return nil
}

//go:embed testdata/text_session.jsonl
var textSession []byte
