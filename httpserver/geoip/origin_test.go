// Tests for fetching and parsing published IP ranges.

package geoip

import (
	"encoding/json/v2"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/maruel/roundtrippers"
)

func TestRetryPolicy403(t *testing.T) {
	t.Parallel()
	limits := roundtrippers.DefaultRetryPolicy
	for _, tc := range []struct {
		name    string
		status  int
		try     int
		elapsed time.Duration
		want    bool
	}{
		{name: "forbidden", status: http.StatusForbidden, want: true},
		{name: "forbidden after the last retry", status: http.StatusForbidden, try: limits.MaxTryCount},
		{name: "forbidden after the maximum duration", status: http.StatusForbidden, elapsed: 2 * limits.MaxDuration},
		{name: "too many requests", status: http.StatusTooManyRequests, want: true},
		{name: "not found", status: http.StatusNotFound},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			p := retryPolicy403{ExponentialBackoff: &limits}
			req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "https://example.com/", http.NoBody)
			resp := &http.Response{StatusCode: tc.status}
			if got := p.ShouldRetry(req, time.Now().Add(-tc.elapsed), tc.try, nil, resp); got != tc.want {
				t.Errorf("ShouldRetry() = %t, want %t", got, tc.want)
			}
			if resp.StatusCode != tc.status {
				t.Errorf("response status changed to %d", resp.StatusCode)
			}
		})
	}
}

func TestFetchOpenAICIDRsFrom(t *testing.T) {
	t.Parallel()
	t.Run("valid", func(t *testing.T) {
		t.Parallel()
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			if err := json.MarshalWrite(w, map[string]any{
				"creationTime": "2026-06-03T17:15:21.316989",
				"prefixes": []map[string]string{
					{"ipv4Prefix": "20.0.53.96/28"},
					{"ipv6Prefix": "2001:db8::/48"},
				},
			}); err != nil {
				t.Error(err)
			}
		}))
		t.Cleanup(srv.Close)

		prefixes, err := fetchOpenAICIDRsFrom(t.Context(), srv.URL)
		if err != nil {
			t.Fatalf("fetchOpenAICIDRsFrom: %v", err)
		}
		if len(prefixes) != 2 {
			t.Fatalf("len(prefixes) = %d, want 2", len(prefixes))
		}
		if got := prefixes[0].String(); got != "20.0.53.96/28" {
			t.Errorf("prefixes[0] = %q, want %q", got, "20.0.53.96/28")
		}
		if got := prefixes[1].String(); got != "2001:db8::/48" {
			t.Errorf("prefixes[1] = %q, want %q", got, "2001:db8::/48")
		}
	})
	t.Run("invalid", func(t *testing.T) {
		t.Parallel()
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			if err := json.MarshalWrite(w, map[string]any{
				"prefixes": []map[string]string{{"ipv4Prefix": "not-a-cidr"}},
			}); err != nil {
				t.Error(err)
			}
		}))
		t.Cleanup(srv.Close)

		if _, err := fetchOpenAICIDRsFrom(t.Context(), srv.URL); err == nil {
			t.Error("expected error for invalid CIDR")
		}
	})
}

func TestDecodeJSON(t *testing.T) {
	t.Parallel()
	for _, raw := range []string{`{} {}`, strings.Repeat(" ", 4<<20) + `{}`} {
		var v any
		if err := decodeJSON(strings.NewReader(raw), &v); err == nil {
			t.Fatal("invalid or oversized document accepted")
		}
	}
}
