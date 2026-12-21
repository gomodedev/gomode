// Tests that rtctest peers gather IPv4 loopback host candidates for local TURN relays.

package rtctest

import (
	"strings"
	"testing"

	"github.com/pion/webrtc/v4"
)

func TestNewAPI(t *testing.T) {
	t.Parallel()
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		api, err := NewAPI()
		if err != nil {
			t.Fatal(err)
		}
		pc, err := api.NewPeerConnection(webrtc.Configuration{})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = pc.Close() })
		if _, err := pc.CreateDataChannel("test", nil); err != nil {
			t.Fatal(err)
		}
		offer, err := pc.CreateOffer(nil)
		if err != nil {
			t.Fatal(err)
		}
		gathered := webrtc.GatheringCompletePromise(pc)
		if err := pc.SetLocalDescription(offer); err != nil {
			t.Fatal(err)
		}
		<-gathered
		sdp := pc.LocalDescription().SDP
		found := false
		for line := range strings.SplitSeq(sdp, "\n") {
			if strings.HasPrefix(line, "a=candidate:") && strings.Contains(line, " 127.0.0.1 ") && strings.Contains(line, " typ host") {
				found = true
				break
			}
		}
		if !found {
			t.Fatalf("expected IPv4 loopback host candidate in SDP:\n%s", sdp)
		}
	})
}
