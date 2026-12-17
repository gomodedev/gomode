// Tests text subprotocol matching for the published gateway contracts.

package api

import "testing"

func TestProtocolVersion(t *testing.T) {
	t.Parallel()
	t.Run("AcceptsTextSubprotocol", func(t *testing.T) {
		t.Parallel()
		for _, v := range ProtocolVersions() {
			own := v.TextSubprotocol()
			for _, headers := range [][]string{nil, {""}, {own}, {own + ", gomode.ticket.secret"}, {"gomode.text.future, " + own}} {
				if !v.AcceptsTextSubprotocol(headers) {
					t.Errorf("%s rejected matching or omitted protocol: %v", v, headers)
				}
			}
			for _, headers := range [][]string{{"gomode.text.future"}, {"unrelated"}} {
				if v.AcceptsTextSubprotocol(headers) {
					t.Errorf("%s accepted mismatched protocol: %v", v, headers)
				}
			}
		}
		if ProtocolV3.AcceptsTextSubprotocol([]string{"gomode.text.v2"}) || ProtocolV2.AcceptsTextSubprotocol([]string{"gomode.text.v3"}) {
			t.Error("a version accepted another version's subprotocol")
		}
	})
}
