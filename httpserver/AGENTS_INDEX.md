# Reusable Go http server

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `accesslog.go`: HTTP access logging with streaming and upgrade support.
- `accesslog_test.go`: Tests for slog HTTP access logging middleware.
- `geoip/cache.go`: Disk cache for named IP origin CIDR ranges.
- `geoip/cache_test.go`: Tests for named IP origin cache behavior.
- `geoip/config.go`: Optional GeoIP configuration shared by HTTP hosts and standalone gateways.
- `geoip/config_test.go`: Tests shared optional GeoIP configuration modes, validation and cache ownership.
- `geoip/data/v2/data.go`: IP-origin cache format v2: Cache, Entry, on-disk persisted schema
- `geoip/data/v2/schema.go`: Storage schema specification for the IP-origin cache file.
- `geoip/geoip.go`: GeoIP Checker: MaxMind database, country allowlist, CheckOrigin by client IP
- `geoip/geoip_test.go`: Tests for IP geolocation lookup functionality.
- `geoip/origin.go`: Named IP origin matching and background refresh of remote network ranges.
- `geoip/origin_test.go`: Tests for refreshing, fetching and parsing published IP ranges.
- `handler.go`: Request metadata, execution tracing, access logging and optional edge policies.
- `handler_external_test.go`: Tests trusted proxy chains and expected public authority enforcement.
- `hostpolicy.go`: Host acceptance and external URL discovery from trusted request metadata.
- `hostpolicy_external_test.go`: Tests shared proxy trust, host enforcement and read-only external URL discovery.
- `http.go`: HTTP request helpers: trusted proxy prefixes, client IP resolution, canonical Origin
- `http_external_test.go`: Tests shared origin validation, proxy prefix parsing and client address resolution.
- `ratelimit/ratelimit.go`: Rate limiter: per-key token buckets, 429 Retry-After headers
- `ratelimit/ratelimit_test.go`: Tests token-bucket admission, retry waits, bucket bounds, and rate limit response headers.
