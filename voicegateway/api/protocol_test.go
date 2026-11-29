// Tests text subprotocol matching for the published gateway contract.

package api

import "testing"

func TestProtocolVersion(t *testing.T) {
	t.Parallel()
	t.Run("AcceptsTextSubprotocol", func(t *testing.T) {
		t.Parallel()
		for _, headers := range [][]string{nil, {""}, {"gomode.text.v2"}, {"gomode.text.v2, gomode.ticket.secret"}, {"gomode.text.future, gomode.text.v2"}} {
			if !ProtocolV2.AcceptsTextSubprotocol(headers) {
				t.Errorf("matching or omitted protocol rejected: %v", headers)
			}
		}
		for _, headers := range [][]string{{"gomode.text.future"}, {"unrelated"}} {
			if ProtocolV2.AcceptsTextSubprotocol(headers) {
				t.Errorf("mismatched protocol accepted: %v", headers)
			}
		}
	})
}
