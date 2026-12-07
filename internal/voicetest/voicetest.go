// Package voicetest replays a voice gateway text session recorded by the gateway's activity log.
//
// testdata/text_session.jsonl holds the recording in the activity log format of
// voicegateway/voicertc/data/v2, with fixed timestamps and response IDs.
// voicegateway/voicertc's TestServeTextSessionTrace drives the production text
// session with its client messages, checks that the activity log matches the
// messages on the wire, and fails when the log differs from the recording.
// Regenerate it with:
//
//	go test ./voicegateway/voicertc -run TestServeTextSessionTrace -update
//
// The web voice tests replay the file, and the Android voice fixture serves its
// gateway replies, so client tests cannot assume messages the gateway does not
// send.
package voicetest

import (
	"bytes"
	_ "embed"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"fmt"

	activitydata "github.com/gomodedev/gomode/voicegateway/voicertc/data/v2"

	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
)

// TextSession returns the recorded text session in wire order.
func TextSession() []activitydata.Record {
	lines := bytes.Split(bytes.TrimSuffix(textSession, []byte{'\n'}), []byte{'\n'})
	records := make([]activitydata.Record, 0, len(lines))
	for i, line := range lines {
		var record activitydata.Record
		if err := json.Unmarshal(line, &record); err != nil {
			panic(fmt.Sprintf("voicetest: decode testdata/text_session.jsonl line %d: %v", i+1, err))
		}
		if record.Kind == "" || (record.Source != activitydata.SourceClient && record.Source != activitydata.SourceGateway) {
			panic(fmt.Sprintf("voicetest: line %d: want a message kind from client or gateway", i+1))
		}
		records = append(records, record)
	}
	return records
}

// GatewayReplies returns the gateway messages recorded after the first client
// message of kind, up to the next client message. It returns nil when no
// client message has that kind.
func GatewayReplies(kind voicev2.MessageKind) []jsontext.Value {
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
