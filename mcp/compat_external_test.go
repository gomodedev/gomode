// Tests the released Streamable HTTP protocol handler and its resource subscriptions over HTTP/SSE sessions.

package mcp_test

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"iter"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gomodedev/gomode/internal/testlog"
	"github.com/gomodedev/gomode/mcp"
	"github.com/gomodedev/gomode/mcp/mcptest"
)

// compatTestHandler returns a Handler backed by the shared fake registry.
func compatTestHandler(t testing.TB) *mcp.Handler {
	return &mcp.Handler{Log: testlog.New(t), Registry: mcptest.FakeRegistry{}, ServerInfo: mcp.Implementation{Name: "example", Version: "test"}}
}

func postCompat(t *testing.T, h *mcp.Handler, body string) (*httptest.ResponseRecorder, mcp.JSONRPCResponse) {
	req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/example/v1/mcp", strings.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json, text/event-stream")
	w := httptest.NewRecorder()
	h.HandleMCP(w, req)
	var resp mcp.JSONRPCResponse
	if w.Body.Len() > 0 {
		if err := json.UnmarshalRead(w.Body, &resp); err != nil {
			t.Fatalf("decode response: %v (body %q)", err, w.Body.String())
		}
	}
	return w, resp
}

func TestCompatHandler(t *testing.T) {
	t.Parallel()

	// Captured verbatim from `claude --version 2.1.177` and `codex 0.137.0`
	// connecting to a local MCP server over the released Streamable HTTP
	// transport. These are the exact initialize bodies each client sends.
	clients := []struct {
		name        string
		initialize  string
		wantVersion string
	}{
		{
			name:        "claude_code",
			initialize:  `{"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{"roots":{},"elicitation":{}},"clientInfo":{"name":"claude-code","title":"Claude Code","version":"2.1.177","description":"Anthropic's agentic coding tool","websiteUrl":"https://claude.com/claude-code"}},"jsonrpc":"2.0","id":0}`,
			wantVersion: "2025-11-25",
		},
		{
			name:        "codex",
			initialize:  `{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{"elicitation":{}},"clientInfo":{"name":"codex-mcp-client","title":"Codex","version":"0.137.0"}}}`,
			wantVersion: "2025-06-18",
		},
	}

	for _, c := range clients {
		t.Run(c.name+"_initialize", func(t *testing.T) {
			t.Parallel()
			h := compatTestHandler(t)
			w, resp := postCompat(t, h, c.initialize)
			if w.Code != http.StatusOK {
				t.Fatalf("status = %d, want 200", w.Code)
			}
			if resp.Error != nil {
				t.Fatalf("unexpected error: %#v", resp.Error)
			}
			result, _ := resp.Result.(map[string]any)
			if got := result["protocolVersion"]; got != c.wantVersion {
				t.Fatalf("protocolVersion = %v, want %s", got, c.wantVersion)
			}
			caps, ok := result["capabilities"].(map[string]any)
			if !ok {
				t.Fatalf("capabilities missing: %#v", result)
			}
			if _, ok := caps["tools"]; !ok {
				t.Fatalf("capabilities.tools missing: %#v", caps)
			}
			info, _ := result["serverInfo"].(map[string]any)
			if info["name"] != "example" {
				t.Fatalf("serverInfo.name = %v, want example", info["name"])
			}
		})
	}

	// The released handler must NOT require the Mcp-Method/Mcp-Name headers or
	// the _meta-nested params that the native 2026-07-28 endpoint enforces.
	t.Run("notifications_initialized_no_body", func(t *testing.T) {
		t.Parallel()
		h := compatTestHandler(t)
		req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/example/v1/mcp",
			strings.NewReader(`{"method":"notifications/initialized","jsonrpc":"2.0"}`))
		w := httptest.NewRecorder()
		h.HandleMCP(w, req)
		if w.Code != http.StatusAccepted {
			t.Fatalf("status = %d, want 202", w.Code)
		}
		if w.Body.Len() != 0 {
			t.Fatalf("notification produced a body: %q", w.Body.String())
		}
	})

	t.Run("tools_list", func(t *testing.T) {
		t.Parallel()
		h := compatTestHandler(t)
		// Codex sends tools/list with a _meta progressToken; it must be tolerated.
		_, resp := postCompat(t, h, `{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"progressToken":0}}}`)
		if resp.Error != nil {
			t.Fatalf("unexpected error: %#v", resp.Error)
		}
		result, _ := resp.Result.(map[string]any)
		tools, ok := result["tools"].([]any)
		if !ok || len(tools) == 0 {
			t.Fatalf("tools = %#v, want non-empty list", result["tools"])
		}
		// Released result must not carry envelope fields exclusive to the
		// 2026-07-28 revision.
		for _, k := range []string{"resultType", "ttlMs", "cacheScope"} {
			if _, ok := result[k]; ok {
				t.Fatalf("released tools/list result leaked 2026-07-28 field %q: %#v", k, result)
			}
		}
	})

	t.Run("tools_call", func(t *testing.T) {
		t.Parallel()
		h := compatTestHandler(t)
		_, resp := postCompat(t, h, `{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{}}}`)
		if resp.Error != nil {
			t.Fatalf("unexpected error: %#v", resp.Error)
		}
		result, _ := resp.Result.(map[string]any)
		content, ok := result["content"].([]any)
		if !ok || len(content) == 0 {
			t.Fatalf("content = %#v, want non-empty", result["content"])
		}
		if _, ok := result["resultType"]; ok {
			t.Fatalf("released tools/call result leaked resultType: %#v", result)
		}
		if _, ok := result["_meta"]; ok {
			t.Fatalf("successful tools/call result has metadata: %#v", result)
		}
	})

	t.Run("empty_results", func(t *testing.T) {
		t.Parallel()
		empty := mcp.RawToolResult{Structured: map[string]any{}}
		h := &mcp.Handler{Log: testlog.New(t), Registry: mcptest.FakeRegistry{CallResult: &empty}, ServerInfo: mcp.Implementation{Name: "example", Version: "test"}}
		for _, tc := range []struct {
			name, body, field string
		}{
			{"ping", `{"jsonrpc":"2.0","id":3,"method":"ping"}`, ""},
			{"tools/call", `{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{}}}`, "structuredContent"},
		} {
			req := httptest.NewRequestWithContext(t.Context(), http.MethodPost, "/api/example/v1/mcp", strings.NewReader(tc.body))
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("Accept", "application/json, text/event-stream")
			w := httptest.NewRecorder()
			h.HandleMCP(w, req)
			var resp struct {
				Result jsontext.Value `json:"result"`
			}
			if err := json.UnmarshalRead(w.Body, &resp); err != nil {
				t.Fatalf("%s: %v", tc.name, err)
			}
			got := resp.Result
			if tc.field != "" {
				var fields map[string]jsontext.Value
				if err := json.Unmarshal(got, &fields); err != nil {
					t.Fatalf("%s: %v", tc.name, err)
				}
				got = fields[tc.field]
			}
			if string(got) != "{}" {
				t.Fatalf("%s %s = %q, want {}", tc.name, tc.field, got)
			}
		}
	})

	t.Run("tool_error_metadata", func(t *testing.T) {
		t.Parallel()
		result := mcp.RawToolResult{
			Meta:       mcp.MetaObject{mcp.ToolErrorCodeMetaKey: "UNKNOWN_REPOSITORY"},
			Structured: mcp.ErrorOutput{Error: "unknown repository"},
			IsError:    true,
		}
		h := &mcp.Handler{Log: testlog.New(t), Registry: mcptest.FakeRegistry{CallResult: &result}, ServerInfo: mcp.Implementation{Name: "example", Version: "test"}}
		_, resp := postCompat(t, h, `{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{}}}`)
		if resp.Error != nil {
			t.Fatalf("unexpected error: %#v", resp.Error)
		}
		got, _ := resp.Result.(map[string]any)
		meta, _ := got["_meta"].(map[string]any)
		if code := meta[mcp.ToolErrorCodeMetaKey]; code != "UNKNOWN_REPOSITORY" {
			t.Fatalf("error code metadata = %#v, want UNKNOWN_REPOSITORY", code)
		}
		if _, ok := got["structuredContent"]; ok {
			t.Fatalf("structuredContent present on tool error: %#v", got)
		}
	})

	// Claude Code calls resources/list during its handshake (Codex does not),
	// so the released path must answer it with a released-shaped result.
	t.Run("resources_list", func(t *testing.T) {
		t.Parallel()
		h := compatTestHandler(t)
		_, resp := postCompat(t, h, `{"jsonrpc":"2.0","id":4,"method":"resources/list","params":{}}`)
		if resp.Error != nil {
			t.Fatalf("unexpected error: %#v", resp.Error)
		}
		result, _ := resp.Result.(map[string]any)
		resources, ok := result["resources"].([]any)
		if !ok || len(resources) == 0 {
			t.Fatalf("resources = %#v, want non-empty list", result["resources"])
		}
		// The released envelope must not leak the resultType discriminator the
		// 2026-07-28 revision uses.
		if _, ok := result["resultType"]; ok {
			t.Fatalf("released resources/list result leaked resultType: %#v", result)
		}
	})

	t.Run("resources_list_errors", func(t *testing.T) {
		t.Parallel()

		cases := []struct {
			name   string
			err    error
			params string
			want   mcp.ErrorCode
		}{
			{name: "catalog", err: errors.New("invalid server catalog"), want: mcp.InternalErrorCode},
			{name: "cursor", err: mcp.ErrInvalidParams("invalid cursor"), params: `"cursor":"bad"`, want: mcp.InvalidParamsCode},
		}
		for _, tc := range cases {
			t.Run(tc.name, func(t *testing.T) {
				t.Parallel()

				h := &mcp.Handler{Log: testlog.New(t), Registry: mcptest.FakeRegistry{ListErr: tc.err}, ServerInfo: mcp.Implementation{Name: "example", Version: "test"}}
				_, resp := postCompat(t, h, `{"jsonrpc":"2.0","id":4,"method":"resources/list","params":{`+tc.params+`}}`)
				if resp.Error == nil || resp.Error.Code != tc.want {
					t.Fatalf("error = %#v, want code %d", resp.Error, tc.want)
				}
			})
		}
	})

	t.Run("resources_read", func(t *testing.T) {
		t.Parallel()
		h := compatTestHandler(t)
		_, resp := postCompat(t, h, `{"jsonrpc":"2.0","id":5,"method":"resources/read","params":{"uri":"example://tasks"}}`)
		if resp.Error != nil {
			t.Fatalf("unexpected error: %#v", resp.Error)
		}
		result, _ := resp.Result.(map[string]any)
		contents, ok := result["contents"].([]any)
		if !ok || len(contents) == 0 {
			t.Fatalf("contents = %#v, want non-empty list", result["contents"])
		}
	})

	t.Run("get_returns_405", func(t *testing.T) {
		t.Parallel()
		h := compatTestHandler(t)
		req := httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/api/example/v1/mcp", nil)
		req.Header.Set("Accept", "text/event-stream")
		w := httptest.NewRecorder()
		h.HandleMCP(w, req)
		if w.Code != http.StatusMethodNotAllowed {
			t.Fatalf("GET status = %d, want 405", w.Code)
		}
	})

	t.Run("unknown_method", func(t *testing.T) {
		t.Parallel()
		h := compatTestHandler(t)
		_, resp := postCompat(t, h, `{"jsonrpc":"2.0","id":3,"method":"prompts/list","params":{}}`)
		if resp.Error == nil || resp.Error.Code != mcp.MethodNotFoundCode {
			t.Fatalf("error = %#v, want method not found", resp.Error)
		}
	})
}

type compatOwnerKey struct{}

type compatPostResponse struct {
	status int
	header http.Header
	result jsontext.Value
}

type compatStreamRegistry struct {
	mcptest.FakeRegistry

	mu                  sync.Mutex
	changed             chan struct{}
	stopped             chan struct{}
	version             int
	subscriptionSession string
}

func (r *compatStreamRegistry) ListResources(context.Context, string) (mcp.ResourcesListResult, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return mcp.ResourcesListResult{Resources: []mcp.ResourceDescriptor{{URI: "fixture://catalog", Name: fmt.Sprintf("tasks-%d", r.version)}}}, nil
}

func (r *compatStreamRegistry) Resources(ctx context.Context) iter.Seq2[mcp.ResourceDescriptor, error] {
	return func(yield func(mcp.ResourceDescriptor, error) bool) {
		resources, err := r.ListResources(ctx, "")
		if err != nil {
			yield(mcp.ResourceDescriptor{}, err)
			return
		}
		for i := range resources.Resources {
			if !yield(resources.Resources[i], nil) {
				return
			}
		}
	}
}

func (r *compatStreamRegistry) ReadResource(ctx context.Context, p *mcp.ResourcesReadParams) (mcp.ResourcesReadResult, error) {
	if p.URI != "fixture://catalog" {
		return mcp.ResourcesReadResult{}, mcp.ErrInvalidParams("resource not allowed")
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	return mcp.ResourceJSON(p.URI, map[string]int{"version": r.version})
}

func (r *compatStreamRegistry) SubscribeResourceUpdates(ctx context.Context, p *mcp.SubscriptionsListenParams) (iter.Seq2[mcp.ResourceUpdate, error], error) {
	f := p.Notifications
	for _, uri := range f.ResourceSubscriptions {
		if uri != "fixture://catalog" {
			return nil, mcp.ErrInvalidParams("resource not allowed")
		}
	}
	r.mu.Lock()
	changed := r.changed
	r.subscriptionSession = p.Meta.Session
	r.mu.Unlock()
	return func(yield func(mcp.ResourceUpdate, error) bool) {
		defer func() { r.stopped <- struct{}{} }()
		for {
			select {
			case <-ctx.Done():
				return
			case <-changed:
				r.mu.Lock()
				changed = r.changed
				r.mu.Unlock()
				if !yield(mcp.ResourceUpdate{ResourceURIs: []string{"fixture://catalog"}, ResourcesListChanged: f.ResourcesListChanged}, nil) {
					return
				}
			}
		}
	}, nil
}

func (r *compatStreamRegistry) change() {
	r.mu.Lock()
	r.version++
	close(r.changed)
	r.changed = make(chan struct{})
	r.mu.Unlock()
}

func TestReleasedResourceNotifications(t *testing.T) {
	t.Parallel()
	for _, version := range []string{"2025-06-18", "2025-11-25"} {
		t.Run(version, func(t *testing.T) {
			t.Parallel()
			registry := &compatStreamRegistry{changed: make(chan struct{}), stopped: make(chan struct{}, 4)}
			sessions := mcp.NewSessionStore(func(ctx context.Context) (string, error) {
				owner, ok := ctx.Value(compatOwnerKey{}).(string)
				if !ok {
					return "", errors.New("missing owner")
				}
				return owner, nil
			})
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				h := &mcp.Handler{Log: testlog.New(t), Registry: registry, Sessions: sessions}
				h.HandleMCP(w, r.WithContext(context.WithValue(r.Context(), compatOwnerKey{}, r.Header.Get("Authorization"))))
			}))
			t.Cleanup(server.Close)
			client := server.Client()
			post := func(owner, session, method string, params any) (compatPostResponse, mcp.JSONRPCResponse) {
				body, err := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
				if err != nil {
					t.Fatal(err)
				}
				req, err := http.NewRequestWithContext(t.Context(), http.MethodPost, server.URL, bytes.NewReader(body))
				if err != nil {
					t.Fatal(err)
				}
				req.Header.Set("Authorization", owner)
				req.Header.Set("Content-Type", "application/json")
				req.Header.Set("Mcp-Protocol-Version", version)
				if session != "" {
					req.Header.Set("Mcp-Session-Id", session)
				}
				resp, err := client.Do(req)
				if err != nil {
					t.Fatal(err)
				}
				defer func() { _ = resp.Body.Close() }()
				var out mcp.JSONRPCResponse
				var wire struct {
					Result jsontext.Value `json:"result"`
				}
				if resp.StatusCode == http.StatusOK {
					body, err := io.ReadAll(resp.Body)
					if err != nil {
						t.Fatal(err)
					}
					if err := json.Unmarshal(body, &out); err != nil {
						t.Fatal(err)
					}
					if err := json.Unmarshal(body, &wire); err != nil {
						t.Fatal(err)
					}
				}
				return compatPostResponse{status: resp.StatusCode, header: resp.Header, result: wire.Result}, out
			}
			resp, out := post("alice", "", "initialize", map[string]string{"protocolVersion": version})
			if out.Error != nil {
				t.Fatalf("initialize: %#v", out.Error)
			}
			session := resp.header.Get("Mcp-Session-Id")
			if session == "" {
				t.Fatal("initialize did not establish a push session")
			}
			result := as[map[string]any](t, out.Result)
			resources := as[map[string]any](t, as[map[string]any](t, result["capabilities"])["resources"])
			if resources["subscribe"] != true {
				t.Fatalf("resources capability = %#v", resources)
			}
			resp, out = post("alice", session, "resources/subscribe", map[string]any{
				"uri":   "fixture://catalog",
				"_meta": map[string]string{"openai/session": "conversation"},
			})
			if resp.status != http.StatusOK || out.Error != nil {
				t.Fatalf("subscribe status %d: %#v", resp.status, out.Error)
			}
			// Released clients require the empty result object, not an absent result.
			if string(resp.result) != "{}" {
				t.Fatalf("subscribe result = %s, want {}", resp.result)
			}
			resp, out = post("alice", session, "ping", map[string]any{})
			if resp.status != http.StatusOK || out.Error != nil || string(resp.result) != "{}" {
				t.Fatalf("ping: %d %s %#v", resp.status, resp.result, out.Error)
			}
			registry.mu.Lock()
			subscriptionSession := registry.subscriptionSession
			registry.mu.Unlock()
			if subscriptionSession != "conversation" {
				t.Fatalf("subscription conversation = %q", subscriptionSession)
			}
			_, out = post("alice", session, "resources/subscribe", map[string]string{"uri": "private://other"})
			if out.Error == nil {
				t.Fatal("unauthorized resource subscribed")
			}
			resp, _ = post("bob", session, "ping", map[string]any{})
			if resp.status != http.StatusNotFound {
				t.Fatalf("another owner reused session: HTTP %d", resp.status)
			}
			open := func() (*http.Response, *bufio.Scanner, context.CancelFunc) {
				ctx, cancel := context.WithCancel(t.Context())
				req, err := http.NewRequestWithContext(ctx, http.MethodGet, server.URL, http.NoBody)
				if err != nil {
					t.Fatal(err)
				}
				req.Header.Set("Authorization", "alice")
				req.Header.Set("Mcp-Session-Id", session)
				req.Header.Set("Mcp-Protocol-Version", version)
				req.Header.Set("Accept", "text/event-stream")
				response, err := client.Do(req)
				if err != nil {
					cancel()
					t.Fatal(err)
				}
				if response.StatusCode != http.StatusOK {
					cancel()
					_ = response.Body.Close()
					t.Fatalf("SSE status %d", response.StatusCode)
				}
				return response, bufio.NewScanner(response.Body), cancel
			}
			response, scanner, cancel := open()
			t.Cleanup(func() { cancel(); _ = response.Body.Close() })
			read := func() map[string]any {
				result := make(chan map[string]any, 1)
				go func() {
					for scanner.Scan() {
						if data, ok := strings.CutPrefix(scanner.Text(), "data: "); ok {
							var v map[string]any
							if err := json.Unmarshal([]byte(data), &v); err != nil {
								result <- map[string]any{"error": fmt.Sprint(err)}
								return
							}
							result <- v
							return
						}
					}
					result <- map[string]any{"error": fmt.Sprint(scanner.Err())}
				}()
				select {
				case v := <-result:
					return v
				case <-time.After(3 * time.Second):
					cancel()
					t.Fatal("resource notification not delivered")
					return nil
				}
			}
			initial := read()
			if initial["method"] != "notifications/resources/updated" {
				t.Fatalf("initial invalidation = %#v", initial)
			}
			registry.change()
			notification := read()
			if notification["method"] != "notifications/resources/updated" || as[map[string]any](t, notification["params"])["uri"] != "fixture://catalog" {
				t.Fatalf("resource change = %#v", notification)
			}
			cancel()
			_ = response.Body.Close()
			select {
			case <-registry.stopped:
			case <-time.After(3 * time.Second):
				t.Fatal("disconnect did not release registry subscription")
			}
			registry.change()
			response, scanner, cancel = open()
			notification = read()
			if notification["method"] != "notifications/resources/updated" {
				t.Fatalf("reconnect invalidation = %#v", notification)
			}
			resp, out = post("alice", session, "resources/unsubscribe", map[string]string{"uri": "fixture://catalog"})
			if resp.status != http.StatusOK || out.Error != nil {
				t.Fatalf("unsubscribe: %d %#v", resp.status, out.Error)
			}
			select {
			case <-registry.stopped:
			case <-time.After(3 * time.Second):
				t.Fatal("unsubscribe did not release registry subscription")
			}
			resp, out = post("alice", session, "resources/list", map[string]any{})
			if resp.status != http.StatusOK || out.Error != nil {
				t.Fatalf("list resources: %d %#v", resp.status, out.Error)
			}
			if got := read(); got["method"] != "notifications/resources/list_changed" {
				t.Fatalf("resource discovery did not activate list notifications: %#v", got)
			}
			registry.change()
			if got := read(); got["method"] != "notifications/resources/list_changed" {
				t.Fatalf("resource list change = %#v", got)
			}
			req, _ := http.NewRequestWithContext(t.Context(), http.MethodDelete, server.URL, http.NoBody)
			req.Header.Set("Authorization", "alice")
			req.Header.Set("Mcp-Session-Id", session)
			deleted, err := client.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := io.Copy(io.Discard, deleted.Body); err != nil {
				t.Fatal(err)
			}
			if err := deleted.Body.Close(); err != nil {
				t.Fatal(err)
			}
			if deleted.StatusCode != http.StatusOK {
				t.Fatalf("delete session: %d", deleted.StatusCode)
			}
			select {
			case <-registry.stopped:
			case <-time.After(3 * time.Second):
				t.Fatal("DELETE did not stop the session stream")
			}
			resp, _ = post("alice", session, "ping", map[string]any{})
			if resp.status != http.StatusNotFound {
				t.Fatalf("deleted session accepted: %d", resp.status)
			}
		})
	}
}

// as returns v as a T and fails the test when v holds another type.
func as[T any](t testing.TB, v any) T {
	x, ok := v.(T)
	if !ok {
		t.Fatalf("got %T, want %T", v, x)
	}
	return x
}
