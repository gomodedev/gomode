// Tests the v2 session projections at the transport boundaries.

// TODO(2026-12-22): delete this file with voiceapi.ProtocolV2; see its removal condition.

package voicertc

import (
	"testing"

	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
)

func TestClientProtocolMessage(t *testing.T) {
	t.Parallel()
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		for _, tc := range []struct {
			name    string
			version voiceapi.ProtocolVersion
			in      string
			want    string
		}{
			{
				name:    "v2 tools run as sync",
				version: voiceapi.ProtocolV2,
				in:      `{"kind":"session.setup","voice":{"language":"en-US"},"tools":[{"name":"find","description":"Find","parameters":{"type":"object"},"readOnly":true,"async":true}],"context":{}}`,
				want:    `{"kind":"session.setup","voice":{"language":"en-US"},"tools":[{"name":"find","description":"Find","parameters":{"type":"object"}}],"context":{}}`,
			},
			{
				name:    "v2 other messages pass through",
				version: voiceapi.ProtocolV2,
				in:      `{"kind":"tool.result","id":"a","name":"find","result":{},"extra":1}`,
				want:    `{"kind":"tool.result","id":"a","name":"find","result":{},"extra":1}`,
			},
			{
				name:    "v3 passes through",
				version: voiceapi.ProtocolV3,
				in:      `{"kind":"session.setup","tools":[{"name":"find","readOnly":true,"async":true}]}`,
				want:    `{"kind":"session.setup","tools":[{"name":"find","readOnly":true,"async":true}]}`,
			},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				got, err := clientProtocolMessage(tc.version, []byte(tc.in))
				if err != nil {
					t.Fatal(err)
				}
				if string(got) != tc.want {
					t.Fatalf("got  %s\nwant %s", got, tc.want)
				}
			})
		}
	})
	t.Run("error", func(t *testing.T) {
		t.Parallel()
		if _, err := clientProtocolMessage(voiceapi.ProtocolV2, []byte(`{"kind":"session.setup","tools":{}}`)); err == nil {
			t.Fatal("accepted a malformed v2 setup")
		}
	})
}

func TestServerProtocolMessage(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name    string
		version voiceapi.ProtocolVersion
		in      string
		want    string
	}{
		{
			name:    "v2 tool cancellation interrupts by tool",
			version: voiceapi.ProtocolV2,
			in:      `{"kind":"tool.cancel","id":"bg-1"}`,
			want:    `{"kind":"interrupted","source":"tool","message":"tool call cancelled"}`,
		},
		{
			name:    "v2 interruption is by the user",
			version: voiceapi.ProtocolV2,
			in:      `{"kind":"interrupted","message":"turn cancelled"}`,
			want:    `{"kind":"interrupted","source":"user","message":"turn cancelled"}`,
		},
		{
			name:    "v2 other messages pass through",
			version: voiceapi.ProtocolV2,
			in:      `{"kind":"tool.call","id":"a","name":"find","args":{}}`,
			want:    `{"kind":"tool.call","id":"a","name":"find","args":{}}`,
		},
		{
			name:    "v3 passes through",
			version: voiceapi.ProtocolV3,
			in:      `{"kind":"tool.cancel","id":"bg-1"}`,
			want:    `{"kind":"tool.cancel","id":"bg-1"}`,
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			got, err := serverProtocolMessage(tc.version, []byte(tc.in))
			if err != nil {
				t.Fatal(err)
			}
			if string(got) != tc.want {
				t.Fatalf("got  %s\nwant %s", got, tc.want)
			}
		})
	}
}
