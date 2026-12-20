// Tests local and remote access, real MCP tool dispatch, embedded assets, and isolated voice authorization.

package gatewayfrontend

import (
	"bytes"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"io"
	"log/slog"
	"maps"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"

	"github.com/andybalholm/brotli"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/httpserver"
	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/internal/voicegatewaytest"
	"github.com/gomodedev/gomode/mcp"
	"github.com/gomodedev/gomode/voicegateway"
)

func TestNewHandler(t *testing.T) {
	t.Parallel()
	h, err := NewHandler(testlog.New(t), &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 3480}, "", &voicegatewaytest.FakeServer{})
	if err != nil {
		t.Fatal(err)
	}
	request := func(method, target, body string) *http.Request {
		r := httptest.NewRequestWithContext(t.Context(), method, "http://127.0.0.1:3480"+target, strings.NewReader(body))
		r.RemoteAddr = "127.0.0.1:12345"
		return r
	}
	t.Run("access policy", func(t *testing.T) {
		t.Parallel()
		for _, tc := range []struct{ name, host, peer, origin, site string }{
			{name: "DNS rebinding", host: "attacker.example:3480"},
			{name: "different local service", host: "127.0.0.1:3481"},
			{name: "remote peer", peer: "192.0.2.1:1234"},
			{name: "foreign origin", origin: "https://attacker.example"},
			{name: "null origin", origin: "null"},
			{name: "cross site fetch", site: "cross-site"},
		} {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()
				r := request("GET", "/.well-known/gomode.json", "")
				if tc.host != "" {
					r.Host = tc.host
				}
				if tc.peer != "" {
					r.RemoteAddr = tc.peer
				}
				r.Header.Set("Origin", tc.origin)
				r.Header.Set("Sec-Fetch-Site", tc.site)
				w := httptest.NewRecorder()
				h.ServeHTTP(w, r)
				if w.Code != http.StatusForbidden {
					t.Fatalf("status=%d", w.Code)
				}
			})
		}
		for _, host := range []string{"localhost:3480", "127.0.0.1:3480", "[::1]:3480"} {
			r := request("GET", "/.well-known/gomode.json", "")
			r.Host = host
			r.Header.Set("Origin", "http://"+host)
			w := httptest.NewRecorder()
			h.ServeHTTP(w, r)
			if w.Code != http.StatusOK {
				t.Fatalf("%s status=%d", host, w.Code)
			}
		}
	})
	t.Run("discovery and MCP", func(t *testing.T) {
		t.Parallel()
		w := httptest.NewRecorder()
		h.ServeHTTP(w, request("GET", "/.well-known/gomode.json", ""))
		var settings struct {
			Service  string `json:"service"`
			WebShell struct {
				VoiceGateway struct {
					URL string `json:"url"`
				} `json:"voiceGateway"`
			} `json:"webShell"`
		}
		if err := json.Unmarshal(w.Body.Bytes(), &settings); err != nil {
			t.Fatal(err)
		}
		if settings.Service != "voice-gateway" || settings.WebShell.VoiceGateway.URL != "/test/" {
			t.Fatalf("settings=%+v", settings)
		}
		for _, method := range []string{"server/discover", "tools/list", "resources/list", "tools/call"} {
			params := map[string]any{"_meta": map[string]any{"io.modelcontextprotocol/protocolVersion": mcp.ProtocolVersion, "io.modelcontextprotocol/clientInfo": map[string]string{"name": "test", "version": "1"}, "io.modelcontextprotocol/clientCapabilities": map[string]any{}}}
			if method == "tools/call" {
				params["name"] = "echo"
				params["arguments"] = map[string]string{"text": "hello from MCP"}
			}
			body, err := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
			if err != nil {
				t.Fatal(err)
			}
			r := request("POST", "/api/mcp", string(body))
			r.Header.Set("Content-Type", "application/json")
			r.Header.Set("Mcp-Protocol-Version", mcp.ProtocolVersion)
			r.Header.Set("Mcp-Method", method)
			if method == "tools/call" {
				r.Header.Set("Mcp-Name", "echo")
			}
			w := httptest.NewRecorder()
			h.ServeHTTP(w, r)
			var rpc struct {
				Result jsontext.Value    `json:"result"`
				Error  *mcp.JSONRPCError `json:"error"`
			}
			if err := json.Unmarshal(w.Body.Bytes(), &rpc); err != nil {
				t.Fatal(err)
			}
			if w.Code != 200 || rpc.Error != nil {
				t.Fatalf("%s status=%d body=%s", method, w.Code, w.Body)
			}
			if method == "resources/list" {
				var result struct {
					ResultType string           `json:"resultType"`
					TTLMS      int              `json:"ttlMs"`
					CacheScope string           `json:"cacheScope"`
					Resources  []jsontext.Value `json:"resources"`
				}
				if err := json.Unmarshal(rpc.Result, &result); err != nil {
					t.Fatal(err)
				}
				if result.ResultType != "complete" || result.TTLMS <= 0 || result.CacheScope != "private" || result.Resources == nil || len(result.Resources) != 0 {
					t.Fatalf("invalid resources list: %s", rpc.Result)
				}
			}
			if method == "tools/call" {
				var result struct {
					StructuredContent struct {
						Text string `json:"text"`
					} `json:"structuredContent"`
				}
				if err := json.Unmarshal(rpc.Result, &result); err != nil {
					t.Fatal(err)
				}
				if result.StructuredContent.Text != "hello from MCP" {
					t.Fatalf("result=%s", rpc.Result)
				}
			}
		}
	})
	t.Run("assets", func(t *testing.T) {
		t.Parallel()
		w := httptest.NewRecorder()
		h.ServeHTTP(w, request("GET", "/", ""))
		if w.Code != 200 || w.Header().Get("Cache-Control") != "no-cache" || w.Header().Get("Content-Encoding") != "" {
			t.Fatalf("headers=%v status=%d", w.Header(), w.Code)
		}
		identity := bytes.Clone(w.Body.Bytes())
		for _, encoding := range []string{"br", "br;q=0.5", "*", "br;q=0, identity", "br;q=1, identity;q=0"} {
			r := request("GET", "/", "")
			r.Header.Set("Accept-Encoding", encoding)
			w := httptest.NewRecorder()
			h.ServeHTTP(w, r)
			if w.Code != 200 {
				t.Fatalf("%s status=%d", encoding, w.Code)
			}
			body := w.Body.Bytes()
			if w.Header().Get("Content-Encoding") == "br" {
				var err error
				body, err = io.ReadAll(brotli.NewReader(bytes.NewReader(body)))
				if err != nil {
					t.Fatal(err)
				}
			}
			if !bytes.Equal(body, identity) {
				t.Fatal("different asset representations")
			}
			if encoding == "br;q=0, identity" && w.Header().Get("Content-Encoding") != "" {
				t.Fatal("served excluded brotli")
			}
			if encoding == "br;q=0.5" && w.Header().Get("Content-Encoding") != "br" {
				t.Fatal("ignored accepted brotli")
			}
		}
		r := request("GET", "/", "")
		r.Header.Set("Accept-Encoding", "br;q=0, identity;q=0")
		w = httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != 406 || w.Header().Get("Vary") != "Accept-Encoding" {
			t.Fatalf("status=%d headers=%v", w.Code, w.Header())
		}
		for _, target := range []string{"/assets/missing.js", "/missing", "/api/missing", "/index.html.br"} {
			w := httptest.NewRecorder()
			h.ServeHTTP(w, request("GET", target, ""))
			if w.Code != 404 {
				t.Fatalf("%s status=%d", target, w.Code)
			}
		}
	})
	t.Run("host API remains separate", func(t *testing.T) {
		t.Parallel()
		api, err := voicegateway.NewHandler(testlog.New(t), nil, &voicegatewaytest.FakeServer{})
		if err != nil {
			t.Fatal(err)
		}
		for _, target := range []string{"/", "/.well-known/gomode.json", "/api/mcp"} {
			w := httptest.NewRecorder()
			api.ServeHTTP(w, request("GET", target, ""))
			if w.Code != 404 {
				t.Fatalf("public API exposes %s", target)
			}
		}
		w := httptest.NewRecorder()
		r := request("GET", "/api/voicegateway/v3/voice/session?transport=webrtc", "")
		r.Header.Set("Sec-WebSocket-Protocol", "gomode.session.v3")
		api.ServeHTTP(w, r)
		if w.Code != 401 {
			t.Fatalf("unauthenticated API status=%d", w.Code)
		}
	})
}

func TestRemoteFrontend(t *testing.T) {
	t.Parallel()
	for _, origin := range []string{"http://192.0.2.1:3480", "https://voice.example.com", "https://[2001:db8::1]:8443"} {
		t.Run(origin, func(t *testing.T) {
			t.Parallel()
			var lc net.ListenConfig
			ln, err := lc.Listen(t.Context(), "tcp", "0.0.0.0:0")
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = ln.Close() })
			h, err := NewHandler(testlog.New(t), ln.Addr(), "", &voicegatewaytest.FakeServer{})
			if err != nil {
				t.Fatal(err)
			}
			for _, target := range []string{"/", "/.well-known/gomode.json", "/test/api/voicegateway/v3/voice/choices"} {
				r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, origin+target, http.NoBody)
				r.RemoteAddr = "192.0.2.2:12345"
				r.Header.Set("Origin", origin)
				w := httptest.NewRecorder()
				h.ServeHTTP(w, r)
				if w.Code != http.StatusOK {
					t.Fatalf("%s status=%d body=%s", target, w.Code, w.Body)
				}
			}
			for _, tc := range []struct{ name, host, requestOrigin, site string }{
				{name: "host differs from origin", host: "attacker.example", requestOrigin: origin},
				{name: "wrong origin", requestOrigin: "https://attacker.example"},
				{name: "null origin", requestOrigin: "null"},
				{name: "wrong scheme", requestOrigin: "ftp://" + strings.SplitN(origin, "://", 2)[1]},
				{name: "cross site", site: "cross-site"},
			} {
				t.Run(tc.name, func(t *testing.T) {
					t.Parallel()
					r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, origin+"/", http.NoBody)
					r.RemoteAddr = "192.0.2.2:12345"
					if tc.host != "" {
						r.Host = tc.host
					}
					r.Header.Set("Origin", tc.requestOrigin)
					r.Header.Set("Sec-Fetch-Site", tc.site)
					r.Header.Set("X-Forwarded-Host", r.Host)
					w := httptest.NewRecorder()
					h.ServeHTTP(w, r)
					if w.Code != http.StatusForbidden {
						t.Fatalf("status=%d", w.Code)
					}
				})
			}
			// Navigation and non-browser clients may omit Origin.
			r := httptest.NewRequestWithContext(t.Context(), http.MethodGet, origin+"/", http.NoBody)
			r.RemoteAddr = "192.0.2.2:12345"
			w := httptest.NewRecorder()
			h.ServeHTTP(w, r)
			if w.Code != http.StatusOK {
				t.Fatalf("navigation status=%d", w.Code)
			}
		})
	}
}

func TestRegistry(t *testing.T) {
	t.Parallel()
	var logs bytes.Buffer
	r := newRegistry(slog.New(slog.NewJSONHandler(&logs, &slog.HandlerOptions{Level: slog.LevelDebug})))
	t.Run("CallTool", func(t *testing.T) {
		t.Parallel()
		t.Run("valid Unicode boundary", func(t *testing.T) {
			t.Parallel()
			text := strings.Repeat("😀", 2000)
			args, err := json.Marshal(echoInput{Text: text})
			if err != nil {
				t.Fatal(err)
			}
			result, err := r.CallTool(t.Context(), &mcp.ToolsCallParams{Name: "echo", Arguments: args})
			if err != nil {
				t.Fatal(err)
			}
			if out, ok := result.Structured.(echoOutput); result.IsError || !ok || out.Text != text {
				t.Fatalf("valid Unicode text rejected: %+v", result)
			}
		})
		t.Run("error beyond Unicode boundary", func(t *testing.T) {
			t.Parallel()
			args, err := json.Marshal(echoInput{Text: strings.Repeat("😀", 2001)})
			if err != nil {
				t.Fatal(err)
			}
			result, err := r.CallTool(t.Context(), &mcp.ToolsCallParams{Name: "echo", Arguments: args})
			if err != nil {
				t.Fatal(err)
			}
			if !result.IsError {
				t.Fatal("oversized Unicode text accepted")
			}
		})
	})
	t.Run("show_cards", func(t *testing.T) {
		t.Parallel()
		h := &mcp.Handler{Log: testlog.New(t), Registry: r}
		// post sends method with params through h, declaring input when withInput holds.
		post := func(t *testing.T, method mcp.Method, params map[string]any, withInput bool) (mcp.InputResult, *mcp.JSONRPCError) {
			capabilities := map[string]any{}
			if withInput {
				capabilities["extensions"] = map[string]any{gomode.InputExtension: map[string]any{"inputs": []string{"down", "no", "up", "yes"}}}
			}
			params = maps.Clone(params)
			params["_meta"] = map[string]any{"io.modelcontextprotocol/protocolVersion": mcp.ProtocolVersion, "io.modelcontextprotocol/clientInfo": map[string]string{"name": "test", "version": "1"}, "io.modelcontextprotocol/clientCapabilities": capabilities}
			body, err := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
			if err != nil {
				t.Fatal(err)
			}
			req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/mcp", bytes.NewReader(body))
			req.Header.Set("Mcp-Protocol-Version", mcp.ProtocolVersion)
			req.Header.Set("Mcp-Method", string(method))
			if method == mcp.MethodToolsCall {
				req.Header.Set("Mcp-Name", "show_cards")
			}
			w := httptest.NewRecorder()
			h.HandleMCP(w, req)
			// A tools/call result decodes as an input result: both carry content and _meta.
			var rpc struct {
				Result mcp.InputResult   `json:"result"`
				Error  *mcp.JSONRPCError `json:"error"`
			}
			if err := json.Unmarshal(w.Body.Bytes(), &rpc); err != nil {
				t.Fatalf("%s: %v: %s", method, err, w.Body)
			}
			return rpc.Result, rpc.Error
		}
		// shown returns the glasses text of res and the handle of its target, if any.
		shown := func(t *testing.T, res mcp.InputResult) (text, handle string) {
			for _, c := range res.Content {
				if len(c.Annotations.Audience) == 1 && c.Annotations.Audience[0] == mcp.RoleUser {
					text = c.Text
				}
			}
			if raw, ok := res.Meta[gomode.InputExtension]; ok {
				data, err := json.Marshal(raw)
				if err != nil {
					t.Fatal(err)
				}
				var target gomode.InputTarget
				if err := json.Unmarshal(data, &target); err != nil || target.Validate() != nil {
					t.Fatalf("target %s: %v", data, err)
				}
				handle = target.Handle
			}
			return text, handle
		}
		call := map[string]any{"name": "show_cards", "arguments": map[string]any{"count": 2}}
		t.Run("valid", func(t *testing.T) {
			t.Parallel()
			res, rpcErr := post(t, mcp.MethodToolsCall, call, true)
			text, handle := shown(t, res)
			if rpcErr != nil || text != "Card 1/2" || handle == "" {
				t.Fatalf("show_cards = %q, %q, %+v", text, handle, rpcErr)
			}
			for _, step := range []struct {
				input, source, side, want string
				more                      bool
			}{
				{"up", "temple", "left", "Card 1/2", true},
				{"up", "temple", "right", "Card 1/2", true},
				{"yes", "head", "", "Card 2/2", true},
				{"no", "head", "", "Card 1/2", true},
				{"down", "ring", "", "Card 2/2", true},
				{"yes", "head", "", "All 2 cards read.", false},
			} {
				p := map[string]any{"handle": handle, "input": step.input, "source": step.source}
				if step.side != "" {
					p["side"] = step.side
				}
				res, rpcErr := post(t, mcp.MethodInput, p, true)
				text, next := shown(t, res)
				if rpcErr != nil || text != step.want || (next != "") != step.more {
					t.Fatalf("%s from %s %s = %q, %q, %+v; want %q", step.input, step.source, step.side, text, next, rpcErr, step.want)
				}
				var entry struct {
					Msg    string `json:"msg"`
					Input  string `json:"input"`
					Source string `json:"source"`
					Side   string `json:"side"`
				}
				line, err := logs.ReadBytes('\n')
				if err != nil {
					t.Fatalf("read input log: %v", err)
				}
				if err := json.Unmarshal(line, &entry); err != nil {
					t.Fatalf("decode input log: %v", err)
				}
				if entry.Msg != "glasses card input" || entry.Input != step.input || entry.Source != step.source || entry.Side != step.side {
					t.Fatalf("input log = %+v; want %s from %s %q", entry, step.input, step.source, step.side)
				}
				handle = next
			}
			res, rpcErr = post(t, mcp.MethodToolsCall, call, false)
			if text, handle := shown(t, res); rpcErr != nil || text != "Card 1/2" || handle != "" {
				t.Fatalf("show_cards without input = %q, %q, %+v; want no target", text, handle, rpcErr)
			}
		})
		t.Run("error", func(t *testing.T) {
			t.Parallel()
			res, _ := post(t, mcp.MethodToolsCall, call, true)
			_, handle := shown(t, res)
			for _, h := range []string{"2.2.forged", "2.2", strings.Replace(handle, "1.2", "2.2", 1)} {
				if _, rpcErr := post(t, mcp.MethodInput, map[string]any{"handle": h, "input": "yes"}, true); rpcErr == nil || rpcErr.Code != mcp.InvalidParamsCode {
					t.Fatalf("handle %q = %+v, want %d", h, rpcErr, mcp.InvalidParamsCode)
				}
			}
		})
	})
}

func TestProxyFrontend(t *testing.T) {
	t.Parallel()
	frontend, err := NewHandler(testlog.New(t), &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 3479}, "https://Voice.Example:443/", &voicegatewaytest.FakeServer{})
	if err != nil {
		t.Fatal(err)
	}
	api, err := voicegateway.NewHandler(testlog.New(t), nil, &voicegatewaytest.FakeServer{})
	if err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	mux.Handle("/api/voicegateway/", api)
	mux.Handle("/", frontend)
	hosts, err := httpserver.NewHostPolicy(httpserver.HostPolicyOptions{ExternalURL: "https://voice.example"})
	if err != nil {
		t.Fatal(err)
	}
	h, err := httpserver.NewHandler(mux, httpserver.Options{Logger: testlog.New(t), Hosts: hosts, TrustedProxies: []netip.Prefix{netip.MustParsePrefix("127.0.0.1/32")}})
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		path, origin string
		status       int
	}{
		{"/", "https://voice.example", 200},
		{"/.well-known/gomode.json", "https://voice.example", 200},
		{"/test/api/voicegateway/v3/voice/choices", "https://voice.example", 200},
		{"/test/api/voicegateway/v3/voice/choices", "http://voice.example", 403},
	} {
		r := httptest.NewRequestWithContext(t.Context(), "GET", "https://voice.example"+tc.path, http.NoBody)
		r.RemoteAddr = "127.0.0.1:123"
		r.Header.Set("Origin", tc.origin)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != tc.status {
			t.Errorf("%s origin %s: status = %d, body = %s", tc.path, tc.origin, w.Code, w.Body.String())
		}
	}
	r := httptest.NewRequestWithContext(t.Context(), "GET", "https://voice.example/api/voicegateway/v3/voice/session?transport=webrtc", http.NoBody)
	r.RemoteAddr = "127.0.0.1:123"
	r.Header.Set("Sec-WebSocket-Protocol", "gomode.session.v3")
	r.Header.Set("Authorization", "Bearer invalid")
	r.Header.Set("X-Service-Kind", "test")
	r.Header.Set("X-Service-Instance", "local")
	r.Header.Set("X-Service-Origin", "https://voice.example")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != http.StatusUnauthorized {
		t.Errorf("standalone native session status = %d", w.Code)
	}
}
