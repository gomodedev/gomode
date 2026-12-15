// Named IP origin matching and background refresh of remote network ranges.

package geoip

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/netip"
	"slices"
	"sync/atomic"
	"time"

	"github.com/maruel/roundtrippers"
)

// origin matches a named network without performing I/O.
type origin interface {
	Name() string
	Contains(a netip.Addr) bool
}

type localOrigin struct{}

func (localOrigin) Name() string { return "local" }

func (localOrigin) Contains(addr netip.Addr) bool {
	return addr.IsLoopback() || addr.IsPrivate() || addr.IsUnspecified() || addr.IsLinkLocalUnicast()
}

var tailscalePrefix = netip.MustParsePrefix("100.64.0.0/10")

type tailscaleOrigin struct{}

func (tailscaleOrigin) Name() string { return "tailscale" }

func (tailscaleOrigin) Contains(addr netip.Addr) bool { return tailscalePrefix.Contains(addr) }

// prefixOrigin matches any of its loaded network prefixes.
type prefixOrigin struct {
	name     string
	prefixes []netip.Prefix
}

func (o *prefixOrigin) Name() string { return o.name }

func (o *prefixOrigin) Contains(addr netip.Addr) bool {
	return slices.ContainsFunc(o.prefixes, func(p netip.Prefix) bool { return p.Contains(addr) })
}

type fetchPrefixesFromURL func(ctx context.Context, url string) ([]netip.Prefix, error)

// Delays before downloading the ranges of an origin again after a failure. They double from the first to the last.
const (
	originRetryMin = time.Minute
	originRetryMax = time.Hour
)

// urlOrigin matches published prefixes that refresh replaces while requests are served.
type urlOrigin struct {
	name  string
	urls  []string
	fetch fetchPrefixesFromURL

	// prefixes is nil until the first load.
	prefixes atomic.Pointer[[]netip.Prefix]
	// partial is true when prefixes misses the ranges of a URL that failed. Only refresh uses it once started.
	partial bool
}

func (o *urlOrigin) Name() string { return o.name }

func (o *urlOrigin) Contains(addr netip.Addr) bool {
	prefixes := o.prefixes.Load()
	return prefixes != nil && slices.ContainsFunc(*prefixes, func(p netip.Prefix) bool { return p.Contains(addr) })
}

// loadCache uses the cached prefixes whatever their age, and returns how long they stay fresh.
func (o *urlOrigin) loadCache(cache *originCache) time.Duration {
	if cache == nil {
		return 0
	}
	prefixes, updated, ok := cache.get(o.name)
	if !ok {
		return 0
	}
	o.prefixes.Store(&prefixes)
	// A timestamp in the future must not postpone the refresh further.
	return min(originCacheMaxAge-time.Since(updated), originCacheMaxAge)
}

// refresh downloads the prefixes after delay, then each time they expire, until ctx is done.
func (o *urlOrigin) refresh(ctx context.Context, log *slog.Logger, cache *originCache, delay time.Duration) {
	retry := originRetryMin
	for {
		select {
		case <-ctx.Done():
			return
		case <-time.After(delay):
		}
		err := o.download(ctx, log, cache)
		if ctx.Err() != nil {
			return
		}
		if err == nil {
			delay, retry = originCacheMaxAge, originRetryMin
			continue
		}
		delay, retry = retry, min(2*retry, originRetryMax)
		loaded := 0
		if prefixes := o.prefixes.Load(); prefixes != nil {
			loaded = len(*prefixes)
		}
		log.WarnContext(ctx, "failed to refresh IP origin", "origin", o.name, "prefixes", loaded, "partial", o.partial, "retry", delay, "err", err)
	}
}

// download replaces the prefixes. On failure it keeps a complete list, even when stale, over a partial one.
func (o *urlOrigin) download(ctx context.Context, log *slog.Logger, cache *originCache) error {
	fetchCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	prefixes, err := o.fetchPrefixes(fetchCtx)
	if err == nil && len(prefixes) == 0 {
		err = errors.New("no IP range published")
	}
	if err != nil {
		if len(prefixes) > 0 && (o.partial || o.prefixes.Load() == nil) {
			o.partial = true
			o.prefixes.Store(&prefixes)
		}
		return err
	}
	o.partial = false
	o.prefixes.Store(&prefixes)
	if cache != nil {
		if err := cache.set(o.name, prefixes); err != nil {
			log.WarnContext(ctx, "failed to update IP origin cache", "origin", o.name, "err", err)
		}
	}
	return nil
}

func (o *urlOrigin) fetchPrefixes(ctx context.Context) ([]netip.Prefix, error) {
	var errs []error
	var prefixes []netip.Prefix
	for _, url := range o.urls {
		fetched, err := o.fetch(ctx, url)
		if err != nil {
			errs = append(errs, err)
			continue
		}
		prefixes = append(prefixes, fetched...)
	}
	return prefixes, errors.Join(errs...)
}

// builtInOrigins classifies local networks even when provider matching is disabled.
func builtInOrigins() []origin {
	return []origin{localOrigin{}, tailscaleOrigin{}}
}

// defaultOrigins registers built-in and provider origins in matching order.
// Each call returns new origins so that a refresh never changes another checker.
func defaultOrigins() []origin {
	return append(builtInOrigins(),
		// Anthropic outbound API range, listed at https://platform.claude.com/docs/en/api/ip-addresses.
		&prefixOrigin{name: "anthropic", prefixes: []netip.Prefix{netip.MustParsePrefix("160.79.104.0/21")}},
		&urlOrigin{name: "github", urls: []string{defaultGitHubMetaURL}, fetch: fetchGitHubHookCIDRsFrom},
		&urlOrigin{name: "openai", urls: openAIIPRangeURLs, fetch: fetchOpenAICIDRsFrom},
	)
}

// GitHub

// githubMetaResponse is the minimal shape of https://api.github.com/meta.
type githubMetaResponse struct {
	Hooks []string `json:"hooks"`
}

// retryPolicy403 extends the default retry policy to also retry on 403.
type retryPolicy403 struct {
	*roundtrippers.ExponentialBackoff
}

func (p *retryPolicy403) ShouldRetry(req *http.Request, start time.Time, try int, err error, resp *http.Response) bool {
	if resp != nil && resp.StatusCode == http.StatusForbidden {
		// Present the 403 as a 429 so that the limits of the default policy still apply.
		r := *resp
		r.StatusCode = http.StatusTooManyRequests
		resp = &r
	}
	return p.ExponentialBackoff.ShouldRetry(req, start, try, err, resp)
}

// defaultGitHubMetaURL is the canonical GitHub meta API endpoint.
const defaultGitHubMetaURL = "https://api.github.com/meta"

// fetchGitHubHookCIDRsFrom fetches GitHub webhook IP ranges from a URL.
//
// It is described at https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/about-githubs-ip-addresses
//
// The URL parameter allows tests to substitute a local server.
func fetchGitHubHookCIDRsFrom(ctx context.Context, url string) ([]netip.Prefix, error) {
	client := &http.Client{
		Transport: &roundtrippers.Retry{
			Transport: http.DefaultTransport,
			Policy: &retryPolicy403{
				ExponentialBackoff: &roundtrippers.DefaultRetryPolicy,
			},
		},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, http.NoBody)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("GitHub meta API returned %d", resp.StatusCode)
	}
	var meta githubMetaResponse
	if err := decodeJSON(resp.Body, &meta); err != nil {
		return nil, fmt.Errorf("decode GitHub meta: %w", err)
	}
	prefixes := make([]netip.Prefix, 0, len(meta.Hooks))
	for _, cidr := range meta.Hooks {
		p, err := netip.ParsePrefix(cidr)
		if err != nil {
			return nil, fmt.Errorf("invalid CIDR %q in GitHub meta: %w", cidr, err)
		}
		prefixes = append(prefixes, p.Masked())
	}
	return prefixes, nil
}

// OpenAI

var openAIIPRangeURLs = []string{
	"https://openai.com/chatgpt-connectors.json",
	"https://openai.com/chatgpt-agents.json",
}

type openAIIPRangeResponse struct {
	Prefixes []openAIIPRangePrefix `json:"prefixes"`
}

type openAIIPRangePrefix struct {
	IPv4Prefix string `json:"ipv4Prefix"`
	IPv6Prefix string `json:"ipv6Prefix"`
}

// fetchOpenAICIDRsFrom fetches OpenAI published IP ranges from a URL.
//
// It is described at https://developers.openai.com/api/docs/guides/ip-addresses
//
// The URL parameter allows tests to substitute a local server.
func fetchOpenAICIDRsFrom(ctx context.Context, url string) ([]netip.Prefix, error) {
	client := &http.Client{
		Transport: &roundtrippers.Retry{
			Transport: http.DefaultTransport,
			Policy:    &retryPolicy403{ExponentialBackoff: &roundtrippers.DefaultRetryPolicy},
		},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, http.NoBody)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("OpenAI IP range URL %q returned %d", url, resp.StatusCode)
	}
	var ranges openAIIPRangeResponse
	if err := decodeJSON(resp.Body, &ranges); err != nil {
		return nil, fmt.Errorf("decode OpenAI IP ranges %q: %w", url, err)
	}
	prefixes := make([]netip.Prefix, 0, len(ranges.Prefixes))
	for _, prefix := range ranges.Prefixes {
		for _, cidr := range []string{prefix.IPv4Prefix, prefix.IPv6Prefix} {
			if cidr == "" {
				continue
			}
			p, err := netip.ParsePrefix(cidr)
			if err != nil {
				return nil, fmt.Errorf("invalid CIDR %q in OpenAI IP ranges %q: %w", cidr, url, err)
			}
			prefixes = append(prefixes, p.Masked())
		}
	}
	return prefixes, nil
}

// Published network lists and the origin cache must fit within 4 MiB. Reading
// one bounded document lets decoding reject trailing data as well as oversized
// responses, without retaining an unbounded HTTP body or operator-edited file.
func decodeJSON(r io.Reader, dst any) error {
	raw, err := readDocument(r)
	if err != nil {
		return err
	}
	return json.Unmarshal(raw, dst)
}

var errDocumentTooLarge = errors.New("IP origin document exceeds 4 MiB")

func readDocument(r io.Reader) ([]byte, error) {
	const maxDocument = 4 << 20
	raw, err := io.ReadAll(io.LimitReader(r, maxDocument+1))
	if err != nil {
		return nil, err
	}
	if len(raw) > maxDocument {
		return nil, errDocumentTooLarge
	}
	return raw, nil
}
