// Tests for refreshing, fetching and parsing published IP ranges.

package geoip

import (
	"context"
	"encoding/json/v2"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"slices"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/maruel/roundtrippers"
)

// fakeOrigin refreshes an origin whose downloads the test answers. It must run in a synctest bubble: waiting for the
// next download advances the virtual time to it.
type fakeOrigin struct {
	*urlOrigin

	start    time.Time
	requests chan string
	replies  chan string // The prefix to return, empty for none, or "error".
}

func startOrigin(t *testing.T, cache *originCache, urls ...string) *fakeOrigin {
	f := &fakeOrigin{start: time.Now(), requests: make(chan string), replies: make(chan string)}
	f.urlOrigin = &urlOrigin{name: "svc", urls: urls, fetch: func(ctx context.Context, url string) ([]netip.Prefix, error) {
		select {
		case f.requests <- url:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		switch r := <-f.replies; r {
		case "error":
			return nil, errors.New("offline")
		case "":
			return nil, nil
		default:
			return []netip.Prefix{netip.MustParsePrefix(r)}, nil
		}
	}}
	delay := f.loadCache(cache)
	go f.refresh(t.Context(), testlog.New(t), cache, delay)
	return f
}

// answer waits for the next download, checks its URL and the time since the start, then replies.
func (f *fakeOrigin) answer(t *testing.T, url string, at time.Duration, reply string) {
	if got := <-f.requests; got != url {
		t.Errorf("downloaded %q, want %q", got, url)
	}
	if got := time.Since(f.start); got != at {
		t.Errorf("downloaded %s after %s, want %s", url, got, at)
	}
	f.replies <- reply
	synctest.Wait()
}

func (f *fakeOrigin) check(t *testing.T, want ...string) {
	for _, ip := range []string{oldIP, newIP, otherIP} {
		if got := f.Contains(netip.MustParseAddr(ip)); got != slices.Contains(want, ip) {
			t.Errorf("Contains(%s) = %t, want %t", ip, got, !got)
		}
	}
}

// Each address is in the prefix of the same name.
const (
	oldIP, oldPrefix     = "198.51.100.5", "198.51.100.0/24"
	newIP, newPrefix     = "203.0.113.5", "203.0.113.0/24"
	otherIP, otherPrefix = "192.0.2.5", "192.0.2.0/24"
)

func TestURLOrigin(t *testing.T) {
	t.Parallel()
	openCache := func(t *testing.T, age time.Duration) *originCache {
		dir := t.TempDir()
		writeOriginCache(t, dir, "svc", time.Now().Add(-age), []string{oldPrefix})
		return loadOriginCache(t.Context(), testlog.New(t), dir)
	}
	for _, tc := range []struct {
		name string
		run  func(t *testing.T)
	}{
		{"fresh cache", func(t *testing.T) {
			cache := openCache(t, time.Hour)
			f := startOrigin(t, cache, "a")
			f.check(t, oldIP)
			f.answer(t, "a", 23*time.Hour, newPrefix)
			f.check(t, newIP)
			if got, _, _ := cache.get("svc"); len(got) != 1 || got[0].String() != newPrefix {
				t.Errorf("cached prefixes = %v", got)
			}
			f.answer(t, "a", 47*time.Hour, otherPrefix)
			f.check(t, otherIP)
		}},
		{"cache from the future", func(t *testing.T) {
			f := startOrigin(t, openCache(t, -1000*time.Hour), "a")
			f.answer(t, "a", 24*time.Hour, newPrefix)
			f.check(t, newIP)
		}},
		{"stale cache", func(t *testing.T) {
			f := startOrigin(t, openCache(t, 25*time.Hour), "a")
			for _, minutes := range []int{0, 1, 3, 7, 15, 31, 63, 123, 183} {
				f.check(t, oldIP)
				f.answer(t, "a", time.Duration(minutes)*time.Minute, "error")
			}
			f.answer(t, "a", 243*time.Minute, newPrefix)
			f.check(t, newIP)
		}},
		{"empty list", func(t *testing.T) {
			f := startOrigin(t, openCache(t, 25*time.Hour), "a")
			f.answer(t, "a", 0, "")
			f.check(t, oldIP)
		}},
		{"partial download without cache", func(t *testing.T) {
			f := startOrigin(t, nil, "a", "b")
			f.check(t)
			f.answer(t, "a", 0, newPrefix)
			f.answer(t, "b", 0, "error")
			f.check(t, newIP)
			f.answer(t, "a", time.Minute, newPrefix)
			f.answer(t, "b", time.Minute, otherPrefix)
			f.check(t, newIP, otherIP)
		}},
		{"partial download with cache", func(t *testing.T) {
			f := startOrigin(t, openCache(t, 25*time.Hour), "a", "b")
			f.answer(t, "a", 0, newPrefix)
			f.answer(t, "b", 0, "error")
			f.check(t, oldIP)
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			synctest.Test(t, tc.run)
		})
	}
}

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
