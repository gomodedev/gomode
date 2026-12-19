// Standalone voice test frontend with configurable remote access and same-origin checks.

// Package gatewayfrontend serves the standalone voice test host.
package gatewayfrontend

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"embed"
	"encoding/base64"
	"fmt"
	"io"
	"io/fs"
	"iter"
	"log/slog"
	"mime"
	"net"
	"net/http"
	"net/netip"
	"path"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/andybalholm/brotli"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/httpserver"
	"github.com/gomodedev/gomode/mcp"
	"github.com/gomodedev/gomode/voicegateway"
)

// NewHandler returns the frontend's discovery, MCP, voice and asset routes.
//
// Loopback listeners require local peers and authorities; other listeners allow
// remote access. The address includes the actual port assigned by the listener.
// An explicit externalURL permits proxy access to a loopback listener; the caller
// must enforce that expected origin. These routes have no host authentication;
// anyone who can reach the listener can use the configured voice backends. log
// receives MCP and voice request failures.
func NewHandler(log *slog.Logger, addr net.Addr, externalURL string, bridge voicegateway.MediaBridge, sessions voicegateway.SessionServer, text voicegateway.TextSessionServer) (http.Handler, error) {
	origin, err := httpserver.CanonicalOrigin(externalURL)
	if err != nil {
		return nil, err
	}
	externalURL = origin
	host, port, err := net.SplitHostPort(addr.String())
	if err != nil {
		return nil, err
	}
	ip, err := netip.ParseAddr(host)
	if err != nil {
		return nil, fmt.Errorf("frontend listener IP: %w", err)
	}
	localOnly := ip.IsLoopback() && externalURL == ""
	dist, err := fs.Sub(files, "dist")
	if err != nil {
		return nil, err
	}
	settings := gomode.Settings{
		Service: "voice-gateway", ServiceVersion: "1.0.0", APIVersion: 1,
		WebShell: gomode.WebShellSettings{
			BridgeVersion: 3,
			ToolGroups:    []gomode.ToolGroup{{Name: "test", Description: "Voice testing tools", Endpoint: "/api/mcp", ProtocolVersion: mcp.ProtocolVersion}},
			VoiceGateway:  gomode.VoiceGatewaySettings{URL: "/test/"},
		},
	}
	discovery, err := gomode.NewHandler(&settings)
	if err != nil {
		return nil, err
	}
	mux := http.NewServeMux()
	mux.Handle("GET /.well-known/gomode.json", discovery)
	registry := newRegistry(log)
	mh := &mcp.Handler{Log: log, Registry: registry, ServerInfo: mcp.Implementation{Name: "voice-gateway", Version: "1.0.0"}}
	mux.HandleFunc("/api/mcp", mh.HandleMCP)
	mux.Handle("/test/api/voicegateway/", http.StripPrefix("/test", voicegateway.NewEmbeddedHandler(log, func() voicegateway.MediaBridge { return bridge }, sessions, text)))
	assets := &assetHandler{dist: dist}
	mux.Handle("GET /{$}", assets)
	mux.Handle("GET /assets/", assets)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if localOnly {
			// Check peer and authority to prevent DNS rebinding on local listeners.
			peer, _, err := net.SplitHostPort(r.RemoteAddr)
			ip, parseErr := netip.ParseAddr(peer)
			host, requestedPort, hostErr := net.SplitHostPort(r.Host)
			hostIP, _ := netip.ParseAddr(host)
			if err != nil || parseErr != nil || !ip.IsLoopback() || hostErr != nil || requestedPort != port || (host != "localhost" && !hostIP.IsLoopback()) {
				http.Error(w, "local frontend access required", http.StatusForbidden)
				return
			}
		}
		// TLS may terminate at a reverse proxy. Require the same authority for
		// either HTTP scheme without trusting forwarded headers.
		origin := r.Header.Get("Origin")
		sameOrigin := origin == "" || origin == "http://"+r.Host || origin == "https://"+r.Host
		if externalURL != "" {
			sameOrigin = origin == "" || origin == externalURL
		}
		if !sameOrigin || r.Header.Get("Sec-Fetch-Site") == "cross-site" {
			http.Error(w, "same-origin frontend access required", http.StatusForbidden)
			return
		}
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; connect-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'")
		// Bound MCP input before the reusable handler buffers its JSON envelope.
		r.Body = http.MaxBytesReader(w, r.Body, 1<<20)
		mux.ServeHTTP(w, r)
	}), nil
}

type assetHandler struct {
	dist  fs.FS
	cache sync.Map // name to *asset
}

func (h *assetHandler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	name := strings.TrimPrefix(r.URL.Path, "/")
	if name == "" {
		name = "index.html"
	}
	if !fs.ValidPath(name) || path.Clean(name) != name || strings.HasSuffix(name, ".br") {
		http.NotFound(w, r)
		return
	}
	compressed, err := fs.ReadFile(h.dist, name+".br")
	if err != nil {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Vary", "Accept-Encoding")
	br, identity, explicitIdentity := encodingQualities(r.Header.Get("Accept-Encoding"))
	body := compressed
	switch {
	case br > 0 && (!explicitIdentity || br >= identity):
		w.Header().Set("Content-Encoding", "br")
	case identity > 0:
		entry, _ := h.cache.LoadOrStore(name, &asset{})
		a := entry.(*asset) //nolint:forcetypeassert // The cache stores only *asset values.
		a.once.Do(func() { a.body, a.err = io.ReadAll(brotli.NewReader(bytes.NewReader(compressed))) })
		if a.err != nil {
			http.Error(w, "cannot decode embedded asset", http.StatusInternalServerError)
			return
		}
		body = a.body
	default:
		http.Error(w, "no acceptable content encoding", http.StatusNotAcceptable)
		return
	}
	w.Header().Set("Content-Type", mime.TypeByExtension(path.Ext(name)))
	if name == "index.html" {
		w.Header().Set("Cache-Control", "no-cache")
	} else {
		w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
	}
	sum := sha256.Sum256(body)
	w.Header().Set("ETag", fmt.Sprintf("\"%x\"", sum[:16]))
	http.ServeContent(w, r, name, time.Time{}, bytes.NewReader(body))
}

type asset struct {
	once sync.Once
	body []byte
	err  error
}

// encodingQualities handles explicit exclusions before wildcard defaults.
func encodingQualities(header string) (br, identity float64, explicitIdentity bool) {
	qualities := make(map[string]float64)
	for part := range strings.SplitSeq(header, ",") {
		fields := strings.Split(part, ";")
		name := strings.ToLower(strings.TrimSpace(fields[0]))
		if name == "" {
			continue
		}
		q := 1.0
		for _, field := range fields[1:] {
			key, value, ok := strings.Cut(strings.TrimSpace(field), "=")
			if !ok || !strings.EqualFold(key, "q") {
				q = 0
				break
			}
			parsed, err := strconv.ParseFloat(value, 64)
			if err != nil || !(parsed >= 0 && parsed <= 1) {
				q = 0
				break
			}
			q = parsed
		}
		if previous, ok := qualities[name]; !ok || q < previous {
			qualities[name] = q
		}
	}
	br, ok := qualities["br"]
	if !ok {
		br = qualities["*"]
	}
	identity, ok = qualities["identity"]
	explicitIdentity = ok
	if !ok {
		identity = 1
		if star, exists := qualities["*"]; exists && star == 0 {
			identity = 0
		}
	}
	return br, identity, explicitIdentity
}

type echoInput struct {
	Text string `json:"text" jsonschema:"maxLength=2000,description=The text to echo"`
}
type echoOutput struct {
	Text string `json:"text"`
}

type cardsInput struct {
	Count int `json:"count,omitzero" jsonschema:"minimum=1,maximum=20,description=How many cards to show; 3 when omitted"`
}
type cardsOutput struct {
	Count int `json:"count"`
}

// cardInputs are the inputs a card takes: yes and down show the next card, no
// and up the previous one.
var cardInputs = []gomode.Input{gomode.InputDown, gomode.InputNo, gomode.InputUp, gomode.InputYes}

// registry serves echo and show_cards, whose cards on the glasses take the
// wearer's input through [gomode.InputExtension].
type registry struct {
	log   *slog.Logger
	echo  mcp.ToolSpec
	cards mcp.ToolSpec
	// key signs card handles, which carry the card shown and the count.
	key []byte
}

func newRegistry(log *slog.Logger) *registry {
	r := &registry{
		log: log,
		echo: mcp.NewToolSpec("echo", "Echo", "Echo a phrase through the server to verify MCP tool execution.", func(_ context.Context, req *mcp.ToolRequest[echoInput]) mcp.ToolResult[echoOutput] {
			if utf8.RuneCountInString(req.Arguments.Text) > 2000 {
				return mcp.ToolError[echoOutput]("Text must be at most 2000 characters.")
			}
			return mcp.TypedToolResult(echoOutput{Text: req.Arguments.Text})
		}),
		key: []byte(rand.Text()),
	}
	r.cards = mcp.NewToolSpec("show_cards", "Show cards", "Show numbered cards on the user's glasses, which the user steps through with head nods and swipes; the result says how many show.", func(_ context.Context, req *mcp.ToolRequest[cardsInput]) mcp.ToolResult[cardsOutput] {
		n := req.Arguments.Count
		if n == 0 {
			n = 3
		}
		if n < 1 || n > 20 {
			return mcp.ToolError[cardsOutput]("count must be from 1 to 20.")
		}
		res := mcp.ToolResult[cardsOutput]{Structured: cardsOutput{Count: n}, Content: []mcp.ContentBlock{cardText(1, n)}}
		if _, ok, err := mcp.ClientInput(&req.Params.Meta); ok && err == nil {
			res.Meta = mcp.MetaObject{gomode.InputExtension: r.cardTarget(1, n)}
		}
		return res
	})
	return r
}

func (*registry) Instructions(context.Context, *mcp.RequestMeta) (string, error) {
	return "You are a voice assistant in the Voice Gateway live test page. Have a natural conversation. When asked, use echo to test the server MCP roundtrip, show_cards to test glasses input, or set_test_note to change the visible browser note. No product data is connected.", nil
}
func (r *registry) Tools(context.Context, *mcp.RequestMeta) ([]mcp.ToolDescriptor, error) {
	specs := []*mcp.ToolSpec{&r.echo, &r.cards}
	tools := make([]mcp.ToolDescriptor, 0, len(specs))
	for _, s := range specs {
		tools = append(tools, mcp.ToolDescriptor{Name: s.Name, Title: s.Title, Description: s.Description, InputSchema: s.InputSchema, OutputSchema: s.OutputSchema})
	}
	return tools, nil
}
func (r *registry) CallTool(ctx context.Context, params *mcp.ToolsCallParams) (mcp.RawToolResult, error) {
	switch params.Name {
	case r.echo.Name:
		return r.echo.Handler(ctx, params)
	case r.cards.Name:
		return r.cards.Handler(ctx, params)
	default:
		return mcp.RawToolResult{}, mcp.ErrInvalidParams("unknown tool: %s", params.Name)
	}
}
func (*registry) ListResources(context.Context, string) (mcp.ResourcesListResult, error) {
	return mcp.ResourcesListResult{ResultType: mcp.ResultTypeComplete, Resources: []mcp.ResourceDescriptor{}, TTLMS: mcp.DefaultTTLMS, CacheScope: mcp.CacheScopePrivate}, nil
}
func (*registry) Resources(context.Context) iter.Seq2[mcp.ResourceDescriptor, error] {
	return func(func(mcp.ResourceDescriptor, error) bool) {}
}
func (*registry) ReadResource(_ context.Context, params *mcp.ResourcesReadParams) (mcp.ResourcesReadResult, error) {
	return mcp.ResourcesReadResult{}, mcp.ErrInvalidParams("unknown resource: %s", params.URI)
}

// HandleInput steps through the cards a show_cards handle names. Past the last
// card, the cards end and take no more input.
func (r *registry) HandleInput(ctx context.Context, params *mcp.InputParams) (mcp.InputResult, error) {
	i, n, ok := r.parseCardHandle(params.Handle)
	if !ok {
		return mcp.InputResult{}, mcp.ErrInvalidParams("unknown handle")
	}
	switch params.Input {
	case gomode.InputDown, gomode.InputYes:
		i++
	case gomode.InputNo, gomode.InputUp:
		i = max(i-1, 1)
	default:
		return mcp.InputResult{}, mcp.ErrInvalidParams("cards take no %q input", params.Input)
	}
	r.log.DebugContext(ctx, "glasses card input", "input", params.Input, "source", params.Source, "side", params.Side)
	if i > n {
		return mcp.InputResult{Content: []mcp.ContentBlock{mcp.GlassesText(fmt.Sprintf("All %d cards read.", n))}}, nil
	}
	return mcp.InputResult{
		Meta:    mcp.MetaObject{gomode.InputExtension: r.cardTarget(i, n)},
		Content: []mcp.ContentBlock{cardText(i, n)},
	}, nil
}

func cardText(i, n int) mcp.ContentBlock {
	return mcp.GlassesText(fmt.Sprintf("Card %d/%d", i, n))
}

// cardTarget returns the target of card i of n, whose handle is "i.n.mac".
func (r *registry) cardTarget(i, n int) gomode.InputTarget {
	state := strconv.Itoa(i) + "." + strconv.Itoa(n)
	return gomode.InputTarget{Handle: state + "." + base64.RawURLEncoding.EncodeToString(r.cardMAC(state)), Inputs: cardInputs}
}

// parseCardHandle returns card i of n that handle h names, or false when h is
// not a handle cardTarget made.
func (r *registry) parseCardHandle(h string) (i, n int, ok bool) {
	before, after, ok := strings.CutLast(h, ".")
	if !ok {
		return 0, 0, false
	}
	mac, err := base64.RawURLEncoding.DecodeString(after)
	if err != nil || !hmac.Equal(mac, r.cardMAC(before)) {
		return 0, 0, false
	}
	is, ns, _ := strings.Cut(before, ".")
	i, errI := strconv.Atoi(is)
	n, errN := strconv.Atoi(ns)
	return i, n, errI == nil && errN == nil
}

func (r *registry) cardMAC(state string) []byte {
	m := hmac.New(sha256.New, r.key)
	m.Write([]byte(state))
	return m.Sum(nil)
}

var (
	_ mcp.Registry      = (*registry)(nil)
	_ mcp.InputRegistry = (*registry)(nil)
)

// files holds the production build of src/ as precompressed assets. Regenerate
// it with make fix.
//
//go:embed dist
var files embed.FS
