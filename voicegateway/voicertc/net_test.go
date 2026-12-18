// Tests IPv4 host address selection and the IPv4-only transport.

package voicertc

import (
	"net"
	"testing"
)

func TestIceCandidateIPv4(t *testing.T) {
	t.Parallel()
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		for _, raw := range []string{"192.168.1.10", "100.64.1.2", "10.0.0.5"} {
			if !iceCandidateIPv4(net.ParseIP(raw)) {
				t.Fatalf("iceCandidateIPv4(%s) = false, want true", raw)
			}
		}
	})

	t.Run("rejects loopback and link local", func(t *testing.T) {
		t.Parallel()
		for _, raw := range []string{"127.0.0.1", "169.254.10.20"} {
			if iceCandidateIPv4(net.ParseIP(raw)) {
				t.Fatalf("iceCandidateIPv4(%s) = true, want false", raw)
			}
		}
	})
}

func TestNewIPv4Net(t *testing.T) {
	t.Parallel()
	n := newIPv4Net(t.Context(), []net.IP{net.ParseIP("192.168.1.10"), net.ParseIP("100.64.1.2")})
	interfaces, err := n.Interfaces()
	if err != nil {
		t.Fatal(err)
	}
	if len(interfaces) != 1 {
		t.Fatalf("len(interfaces) = %d, want 1", len(interfaces))
	}
	addrs, err := interfaces[0].Addrs()
	if err != nil {
		t.Fatal(err)
	}
	if len(addrs) != 2 {
		t.Fatalf("len(addrs) = %d, want 2", len(addrs))
	}
}

func TestBestIPv4Candidate(t *testing.T) {
	t.Parallel()
	t.Run("prefers non link local", func(t *testing.T) {
		t.Parallel()
		got, ok := bestIPv4Candidate([]net.IP{
			net.ParseIP("127.0.0.1"),
			net.ParseIP("169.254.10.20"),
			net.ParseIP("192.168.1.10"),
		})
		if !ok {
			t.Fatal("expected candidate")
		}
		if !got.Equal(net.ParseIP("192.168.1.10")) {
			t.Fatalf("candidate = %s, want 192.168.1.10", got)
		}
	})

	t.Run("uses link local offline address", func(t *testing.T) {
		t.Parallel()
		got, ok := bestIPv4Candidate([]net.IP{
			net.ParseIP("127.0.0.1"),
			net.ParseIP("169.254.10.20"),
		})
		if !ok {
			t.Fatal("expected candidate")
		}
		if !got.Equal(net.ParseIP("169.254.10.20")) {
			t.Fatalf("candidate = %s, want 169.254.10.20", got)
		}
	})

	t.Run("uses loopback when only local use is available", func(t *testing.T) {
		t.Parallel()
		got, ok := bestIPv4Candidate([]net.IP{net.ParseIP("127.0.0.1")})
		if !ok {
			t.Fatal("expected candidate")
		}
		if !got.Equal(net.ParseIP("127.0.0.1")) {
			t.Fatalf("candidate = %s, want 127.0.0.1", got)
		}
	})

	t.Run("rejects empty candidates", func(t *testing.T) {
		t.Parallel()
		_, ok := bestIPv4Candidate(nil)
		if ok {
			t.Fatal("unexpected candidate")
		}
	})
}
