// Voice activity log format v2: JSONL records, client and gateway sources, zst archive

// Package v2 defines version 2 of the persisted voice activity records, independent of the session protocol.
// Each file holds the records of one session in <minute>-<session>.jsonl.
// A completed session's file is archived as <minute>-<session>.jsonl.zst.
package v2

import (
	"encoding/json/jsontext"

	"github.com/maruel/apisdkgen/apidto"
)

// Source identifies which side of the session emitted an activity message.
type Source string

const (
	// SourceClient identifies activity from the client.
	SourceClient Source = "client"
	// SourceGateway identifies activity from the gateway.
	SourceGateway Source = "gateway"
)

// Record is one JSONL activity entry. Message retains the complete opaque protocol message.
//
// Protocol names the gateway contract of Message, such as "v2".
type Record struct {
	Timestamp apidto.Time    `json:"ts"`
	Source    Source         `json:"src"`
	Protocol  string         `json:"protocol"`
	Kind      string         `json:"kind"`
	Message   jsontext.Value `json:"msg"`
}
