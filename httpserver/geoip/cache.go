// Disk cache for named IP origin CIDR ranges.

package geoip

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"log/slog"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"time"

	geoipdata "github.com/gomodedev/gomode/httpserver/geoip/data/v2"
	"github.com/maruel/apisdkgen/apidto"
)

const originCacheMaxAge = 24 * time.Hour

type originCache struct {
	mu   sync.Mutex
	path string
	data map[string]geoipdata.Entry
}

// openOriginCache discards malformed files atomically so a refetch can rebuild
// them. Missing files are empty; other filesystem errors are returned.
func openOriginCache(ctx context.Context, log *slog.Logger, path string) (*originCache, error) {
	c := &originCache{path: path, data: make(map[string]geoipdata.Entry)}
	f, err := os.Open(path) //nolint:gosec // Operator-owned cache path.
	if err != nil {
		if os.IsNotExist(err) {
			return c, nil
		}
		return c, err
	}
	defer func() { _ = f.Close() }()
	raw, err := readDocument(f)
	if err != nil && !errors.Is(err, errDocumentTooLarge) {
		return c, err
	}
	var disk geoipdata.Cache
	if err == nil {
		err = json.Unmarshal(raw, &disk)
	}
	if err == nil && disk.Version != geoipdata.Version {
		err = fmt.Errorf("version %d, want %d", disk.Version, geoipdata.Version)
	}
	if err != nil {
		log.WarnContext(ctx, "discarding malformed IP origin cache", "path", path, "err", err)
		return c, nil
	}
	for k, e := range disk.Origins {
		c.data[k] = e
	}
	return c, nil
}

func loadOriginCache(ctx context.Context, log *slog.Logger, cacheDir string) *originCache {
	if cacheDir == "" {
		return nil
	}
	cache, err := openOriginCache(ctx, log, filepath.Join(cacheDir, "ip-origins.json"))
	if err != nil {
		log.WarnContext(ctx, "failed to load IP origin cache", "err", err)
		return nil
	}
	return cache
}

func (c *originCache) fresh(name string) ([]netip.Prefix, bool) {
	prefixes, updated, ok := c.get(name)
	if !ok || time.Since(updated) >= originCacheMaxAge {
		return nil, false
	}
	return prefixes, true
}

func (c *originCache) stale(name string) ([]netip.Prefix, bool) {
	prefixes, _, ok := c.get(name)
	return prefixes, ok
}

func (c *originCache) get(name string) ([]netip.Prefix, time.Time, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.data[name]
	if !ok || len(e.Prefixes) == 0 {
		return nil, time.Time{}, false
	}
	prefixes := make([]netip.Prefix, 0, len(e.Prefixes))
	for _, cidr := range e.Prefixes {
		p, err := netip.ParsePrefix(cidr)
		if err != nil {
			return nil, time.Time{}, false
		}
		prefixes = append(prefixes, p.Masked())
	}
	return prefixes, e.Updated.AsTime(), true
}

func (c *originCache) set(name string, prefixes []netip.Prefix) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	prefixStrings := make([]string, 0, len(prefixes))
	for _, p := range prefixes {
		prefixStrings = append(prefixStrings, p.Masked().String())
	}
	c.data[name] = geoipdata.Entry{Updated: apidto.Now(), Prefixes: prefixStrings}
	return c.flushLocked()
}

func (c *originCache) flushLocked() error {
	raw, err := json.Marshal(geoipdata.Cache{Version: geoipdata.Version, Origins: c.data}, jsontext.WithIndent("  "))
	if err != nil {
		return err
	}
	raw = append(raw, '\n')
	tmp := c.path + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, c.path)
}
