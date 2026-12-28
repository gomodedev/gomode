// MCP Streamable HTTP endpoint: Handler, JSON-RPC, Registry interfaces, subscriptions, Skills extension, DTOs

// Package mcp implements the Model Context Protocol HTTP endpoint, Skills extension, and SDK DTOs.
//
// Implement [SubscriptionRegistry] to publish resource changes. Draft clients use
// subscriptions/listen. For released Streamable HTTP clients, configure one [NewSessionStore] for the
// server lifetime and pass it through [Handler.Sessions]. Its owner returns a stable authenticated
// principal key, including login session, task, or authorization scope boundaries, never
// credentials. Authenticate every request before dispatch; a session ID grants no authorization.
// Handlers and their authorized registries may be request-local while sharing the store. Bind
// streaming request contexts to the host's login-session expiry and revocation, and recheck
// changing workspace or role authorization in registries.
//
// Released clients initialize an owner-bound Mcp-Session-Id, subscribe with resources/subscribe, and
// open a GET with Accept: text/event-stream. Resource discovery activates resource-list
// notifications. Subscriptions survive stream reconnection; each reconnect invalidates the current
// subscribed snapshots so clients catch up with resources/read. Clients unsubscribe with
// resources/unsubscribe and close the session with HTTP DELETE. Disconnected sessions expire after
// fifteen idle minutes. Streams deliver snapshot invalidations, not a durable event log, so clients
// read the resource and compare stable item IDs. A resource update never wakes a model by itself;
// voice clients distinguish passive context from alerts that require a response.
//
// openai/session in request _meta is the client's optional conversation identity, independent of the
// host login session. [Registry.Instructions] receives request metadata, and
// [SubscriptionRegistry.SubscribeResourceUpdates] receives the complete subscription params. Resource
// reads, including initial subscription snapshots and deduplication reads, receive the same
// metadata. Hosts own session validation, bounded retention, authorization, and sessionless
// fallback.
package mcp

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"image"
	"image/png"
	"io"
	"iter"
	"log/slog"
	"net/http"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/invopop/jsonschema"
	"github.com/maruel/apisdkgen/apidto"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/sse"
)

const (
	jsonRPCVersion = "2.0"

	// ProtocolVersion is the native MCP protocol version.
	//
	// Native support owns server/discover, required per-request _meta,
	// Mcp-Method/Mcp-Name headers, resultType, ttlMs, and cacheScope. Released
	// initialize-based versions 2025-06-18 and 2025-11-25 are isolated in
	// compat.go so their DTOs can be deleted when those clients are no longer
	// supported.
	ProtocolVersion = "2026-07-28"

	// DefaultTTLMS is the default cache lifetime returned by MCP list/read methods.
	DefaultTTLMS = 10_000

	// SkillsExtension identifies the official MCP Skills extension.
	SkillsExtension = "io.modelcontextprotocol/skills"

	// OAuthClientCredentialsExtension identifies the official MCP OAuth
	// Client Credentials extension. Its authorization backend is the OAuth 2.0
	// client-credentials grant (RFC 6749 §4.4) in the oauthserver package.
	OAuthClientCredentialsExtension = "io.modelcontextprotocol/oauth-client-credentials"
)

// ErrorCode is a JSON-RPC error code used by MCP responses.
type ErrorCode int

// JSON-RPC error codes returned by the MCP handler.
const (
	ParseErrorCode     ErrorCode = -32700
	InvalidRequestCode ErrorCode = -32600
	MethodNotFoundCode ErrorCode = -32601
	InvalidParamsCode  ErrorCode = -32602
	InternalErrorCode  ErrorCode = -32603

	// TODO: Reconcile these codes with the MCP draft (-32021 and -32022),
	// preserving compatibility for the protocol versions that Go Mode serves.

	MissingRequiredClientCapabilityCode ErrorCode = -32003
	UnsupportedProtocolVersionCode      ErrorCode = -32004
)

// Method is an MCP JSON-RPC method name.
type Method string

// Official MCP extensions are negotiated through the capabilities.extensions map.
// This package implements Skills and OAuth Client Credentials:
//
//   - MCP Apps (io.modelcontextprotocol/ui):
//     https://modelcontextprotocol.io/extensions/apps/overview
//   - MCP Tasks (io.modelcontextprotocol/tasks):
//     https://modelcontextprotocol.io/extensions/tasks/overview
//   - OAuth Client Credentials (io.modelcontextprotocol/oauth-client-credentials):
//     https://modelcontextprotocol.io/extensions/auth/oauth-client-credentials
//   - Enterprise-Managed Authorization
//     (io.modelcontextprotocol/enterprise-managed-authorization):
//     https://modelcontextprotocol.io/extensions/auth/enterprise-managed-authorization
//   - Skills (io.modelcontextprotocol/skills):
//     https://modelcontextprotocol.io/extensions/skills/overview
//
// See https://modelcontextprotocol.io/extensions/overview for the official catalog.

// MCP method names supported by the handler.
const (
	MethodServerDiscover        Method = "server/discover"
	MethodToolsList             Method = "tools/list"
	MethodToolsCall             Method = "tools/call"
	MethodResourcesList         Method = "resources/list"
	MethodResourcesRead         Method = "resources/read"
	MethodResourceTemplatesList Method = "resources/templates/list"
	MethodSkillsGet             Method = "skills/get"
	MethodSkillsList            Method = "skills/list"
	MethodSubscriptionsListen   Method = "subscriptions/listen"
	// MethodInput is the Go Mode input request; see [gomode.InputExtension].
	MethodInput Method = "com.fghbuild.gomode/input"
)

// NotificationMethod is an MCP JSON-RPC notification method name.
type NotificationMethod string

// MCP notification method names sent by the handler.
const (
	NotificationMethodSubscriptionsAcknowledged NotificationMethod = "notifications/subscriptions/acknowledged"
	NotificationMethodSubscriptionsInitialState NotificationMethod = "notifications/subscriptions/initial_state"
	NotificationMethodResourcesListChanged      NotificationMethod = "notifications/resources/list_changed"
	NotificationMethodResourcesUpdated          NotificationMethod = "notifications/resources/updated"
)

// ResultType describes whether an MCP result is complete or partial.
type ResultType string

// Result type values used by MCP responses.
const (
	ResultTypeComplete ResultType = "complete"
)

// CacheScope describes who may cache an MCP result.
type CacheScope string

// Cache scope values used by MCP responses.
const (
	CacheScopePublic  CacheScope = "public"
	CacheScopePrivate CacheScope = "private"
)

// ContentType identifies the kind of content block in a tool result.
type ContentType string

// Content type values used by MCP tool results.
const (
	ContentTypeAudio        ContentType = "audio"
	ContentTypeImage        ContentType = "image"
	ContentTypeResource     ContentType = "resource"
	ContentTypeResourceLink ContentType = "resource_link"
	ContentTypeText         ContentType = "text"
)

// Handler serves the MCP JSON-RPC HTTP endpoint.
type Handler struct {
	Registry   Registry
	ServerInfo Implementation
	// OAuthClientCredentials advertises the official
	// io.modelcontextprotocol/oauth-client-credentials extension in the
	// server/discover capabilities (SEP-2133). Set it when the host's
	// authorization server accepts OAuth 2.0 client-credentials grants
	// (RFC 6749 §4.4), letting machine-to-machine clients skip interactive
	// user authorization.
	OAuthClientCredentials bool
	// Sessions owns released-protocol notification sessions independently of
	// request-local registry authorization. Hosts may share it across handlers.
	// A nil store keeps released clients stateless.
	Sessions *SessionStore
	// Log receives request failures and stream diagnostics. It is required.
	Log *slog.Logger
}

// HandleMCP handles one MCP HTTP request, dispatching to the native
// 2026-07-28 protocol or the released Streamable HTTP protocol handler
// based on the request shape.
func (h *Handler) HandleMCP(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		// The native 2026-07-28 transport is POST-only; a GET is a released
		// client opening a session's notification stream.
		h.handleCompat(w, r)
		return
	}
	body, err := io.ReadAll(r.Body)
	if err != nil {
		h.writeResponse(w, http.StatusBadRequest, JSONRPCResponse{JSONRPC: jsonRPCVersion, Error: rpcError(ParseErrorCode, "Parse error")})
		return
	}
	r.Body = io.NopCloser(bytes.NewReader(body))
	if isNativeMCPRequest(r, body) {
		h.handleNative(w, r)
		return
	}
	h.handleCompat(w, r)
}

// isNativeMCPRequest reports whether a POST uses the native 2026-07-28
// revision. That transport requires an Mcp-Method header on every request,
// which every native client (frontend, Android, generated SDKs) always
// sets. server/discover is exclusive to the 2026-07-28 revision, so it is
// treated as native even without the header to preserve protocol diagnostics.
// Released clients send neither the header nor server/discover.
func isNativeMCPRequest(r *http.Request, body []byte) bool {
	if r.Header.Get("Mcp-Method") != "" {
		return true
	}
	var probe struct {
		Method Method `json:"method"`
	}
	_ = json.Unmarshal(body, &probe)
	return probe.Method == MethodServerDiscover
}

// handleNative handles one MCP HTTP request using the native 2026-07-28
// protocol revision.
func (h *Handler) handleNative(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		rpcErr := rpcError(InvalidRequestCode, "Method not allowed")
		h.logMCPFailure(r, http.StatusMethodNotAllowed, nil, rpcErr, nil)
		h.writeResponse(w, http.StatusMethodNotAllowed, JSONRPCResponse{JSONRPC: jsonRPCVersion, Error: rpcErr})
		return
	}
	var req JSONRPCRequest
	if err := json.UnmarshalRead(r.Body, &req, json.RejectUnknownMembers(true)); err != nil {
		rpcErr := rpcError(ParseErrorCode, "Parse error")
		h.logMCPFailure(r, http.StatusBadRequest, nil, rpcErr, err)
		h.writeResponse(w, http.StatusBadRequest, JSONRPCResponse{JSONRPC: jsonRPCVersion, Error: rpcErr})
		return
	}
	if req.JSONRPC != jsonRPCVersion || req.Method == "" || !validJSONRPCRequestID(req.ID) {
		rpcErr := rpcError(InvalidRequestCode, "Invalid Request")
		h.logMCPFailure(r, http.StatusBadRequest, &req, rpcErr, nil)
		h.writeResponse(w, http.StatusBadRequest, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Error: rpcErr})
		return
	}
	// Transport-layer rejections (bad HTTP method, unparseable body, failed
	// _meta/header validation) carry a non-200 status. Once a request is valid
	// MCP it reaches dispatch, whose protocol errors use the transport status
	// mandated by the 2026-07-28 Streamable HTTP binding.
	if status, rpcErr := validateMCPRequest(r, &req); rpcErr != nil {
		h.logMCPFailure(r, status, &req, rpcErr, nil)
		h.writeResponse(w, status, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Error: rpcErr})
		return
	}
	if req.Method == MethodSubscriptionsListen {
		if rpcErr := h.handleSubscription(r.Context(), w, req.ID, req.Params); rpcErr != nil {
			status := rpcHTTPStatus(rpcErr)
			h.logMCPFailure(r, status, &req, rpcErr, nil)
			h.writeResponse(w, status, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Error: rpcErr})
		}
		return
	}
	result, rpcErr := h.dispatch(r.Context(), req.Method, req.Params, r.Header)
	if rpcErr != nil {
		status := rpcHTTPStatus(rpcErr)
		h.logMCPFailure(r, status, &req, rpcErr, nil)
		h.writeResponse(w, status, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Error: rpcErr})
		return
	}
	h.writeResponse(w, http.StatusOK, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Result: result})
}

// dispatch routes a validated MCP request to its handler. Returned rpcErr values
// are JSON-RPC errors; handleMCP maps them to the transport status required by
// the 2026-07-28 Streamable HTTP binding.
func (h *Handler) dispatch(ctx context.Context, method Method, params jsontext.Value, header http.Header) (result any, rpcErr *JSONRPCError) {
	switch method {
	case MethodServerDiscover:
		var p RequestParams
		if err := decodeParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		instructions, err := h.Registry.Instructions(ctx, &p.Meta)
		if err != nil {
			return nil, rpcError(InternalErrorCode, err.Error())
		}
		t := ServerDiscoverResult{
			ResultType:        ResultTypeComplete,
			SupportedVersions: []string{ProtocolVersion},
			Capabilities:      h.capabilities(),
			ServerInfo:        h.serverInfo(),
			Instructions:      instructions,
			TTLMS:             DefaultTTLMS,
			CacheScope:        CacheScopePrivate,
		}
		return t, nil
	case MethodToolsList:
		var p PaginatedRequestParams
		if err := decodeParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		tools, err := h.Registry.Tools(ctx, &p.Meta)
		if err != nil {
			return nil, rpcError(InternalErrorCode, err.Error())
		}
		page, next, err := paginate(tools, p.Cursor)
		if err != nil {
			return nil, rpcError(InvalidParamsCode, err.Error())
		}
		t := ToolsListResult{
			ResultType: ResultTypeComplete,
			NextCursor: next,
			Tools:      page,
			TTLMS:      DefaultTTLMS,
			CacheScope: CacheScopePrivate,
		}
		return t, nil
	case MethodToolsCall:
		var p ToolsCallParams
		if err := decodeParams(params, &p); err != nil || p.Name == "" {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		if err := h.validateToolParamHeaders(ctx, &p.Meta, header, p.Name, p.Arguments); err != nil {
			return nil, rpcError(InvalidRequestCode, err.Error())
		}
		res, err := h.Registry.CallTool(ctx, &p)
		if err != nil {
			return nil, registryError(err)
		}
		t := ToolCallResult{
			Meta:       res.Meta,
			ResultType: ResultTypeComplete,
			Content:    toolResultContent(&res),
			IsError:    res.IsError,
		}
		if !res.IsError {
			t.StructuredContent = res.Structured
		}
		for i := range t.Content {
			if err := t.Content[i].Validate(); err != nil {
				return nil, rpcError(InternalErrorCode, fmt.Sprintf("invalid tool content %d: %v", i, err))
			}
		}
		return t, nil
	case MethodSkillsList:
		var p PaginatedRequestParams
		if err := decodeParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		registry, ok := h.Registry.(SkillsRegistry)
		if !ok {
			return nil, rpcError(MethodNotFoundCode, "Method not found")
		}
		res, err := registry.ListSkills(ctx, p.Cursor)
		if err != nil {
			return nil, registryError(err)
		}
		return res, nil
	case MethodSkillsGet:
		var p SkillsGetParams
		if err := decodeParams(params, &p); err != nil || p.URI == "" {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		registry, ok := h.Registry.(SkillsRegistry)
		if !ok {
			return nil, rpcError(MethodNotFoundCode, "Method not found")
		}
		res, err := registry.GetSkill(ctx, p.URI)
		if err != nil {
			return nil, registryError(err)
		}
		return res, nil
	case MethodInput:
		registry, ok := h.Registry.(InputRegistry)
		if !ok {
			return nil, rpcError(MethodNotFoundCode, "Method not found")
		}
		var p InputParams
		if err := decodeParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		if err := p.Validate(); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params: "+err.Error())
		}
		res, err := registry.HandleInput(ctx, &p)
		if err != nil {
			return nil, registryError(err)
		}
		res.ResultType = ResultTypeComplete
		if res.Content == nil {
			res.Content = []ContentBlock{}
		}
		for i := range res.Content {
			if err := res.Content[i].Validate(); err != nil {
				return nil, rpcError(InternalErrorCode, fmt.Sprintf("invalid input content %d: %v", i, err))
			}
		}
		return res, nil
	case MethodResourcesList:
		var p PaginatedRequestParams
		if err := decodeParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		res, err := h.Registry.ListResources(ctx, p.Cursor)
		if err != nil {
			return nil, registryError(err)
		}
		return res, nil
	case MethodResourceTemplatesList:
		var p PaginatedRequestParams
		if err := decodeParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		templates, err := h.resourceTemplates(ctx)
		if err != nil {
			return nil, registryError(err)
		}
		page, next, err := paginate(templates, p.Cursor)
		if err != nil {
			return nil, rpcError(InvalidParamsCode, err.Error())
		}
		return ResourceTemplatesListResult{ResultType: ResultTypeComplete, NextCursor: next, ResourceTemplates: page, TTLMS: DefaultTTLMS, CacheScope: CacheScopePrivate}, nil
	case MethodResourcesRead:
		var p ResourcesReadParams
		if err := decodeParams(params, &p); err != nil || p.URI == "" {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		res, err := h.Registry.ReadResource(ctx, &p)
		if err != nil {
			return nil, registryError(err)
		}
		for i := range res.Contents {
			if err := res.Contents[i].Validate(); err != nil {
				return nil, rpcError(InternalErrorCode, fmt.Sprintf("invalid resource content %d: %v", i, err))
			}
		}
		return res, nil
	default:
		return nil, rpcError(MethodNotFoundCode, "Method not found")
	}
}

func (h *Handler) writeResponse(w http.ResponseWriter, status int, resp JSONRPCResponse) {
	// TODO(observability): Measure final encoded MCP response bytes and write
	// failures here, labeled only by method family, status, and result/error.
	// This transport boundary sees JSON envelope overhead that registry-level
	// logical result measurements cannot include.
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	// Sorted map keys keep results byte-stable, as model prompt caches need.
	if err := json.MarshalWrite(w, resp, json.Deterministic(true)); err != nil {
		h.Log.Warn("write mcp response", "err", err)
	}
}

func (h *Handler) capabilities() Capabilities {
	capabilities := Capabilities{Tools: ToolsCapability{}, Resources: ResourcesCapability{}}
	if _, ok := h.Registry.(SubscriptionRegistry); ok {
		capabilities.Resources.Subscribe = true
		capabilities.Resources.ListChanged = true
	}
	_, skills := h.Registry.(SkillsRegistry)
	_, input := h.Registry.(InputRegistry)
	if skills || input || h.OAuthClientCredentials {
		capabilities.Extensions = Extensions{}
	}
	if skills {
		capabilities.Extensions[SkillsExtension] = jsontext.Value(`{}`)
	}
	if input {
		capabilities.Extensions[gomode.InputExtension] = jsontext.Value(`{}`)
	}
	if h.OAuthClientCredentials {
		capabilities.Extensions[OAuthClientCredentialsExtension] = jsontext.Value(`{}`)
	}
	return capabilities
}

func (h *Handler) serverInfo() Implementation {
	info := h.ServerInfo
	if info.Version == "" {
		info.Version = "unknown"
	}
	return info
}

func (h *Handler) resourceTemplates(ctx context.Context) ([]ResourceTemplateDescriptor, error) {
	if registry, ok := h.Registry.(ResourceTemplatesRegistry); ok {
		return registry.ResourceTemplates(ctx)
	}
	return []ResourceTemplateDescriptor{}, nil
}

func (h *Handler) handleSubscription(ctx context.Context, w http.ResponseWriter, id, params jsontext.Value) *JSONRPCError {
	registry, ok := h.Registry.(SubscriptionRegistry)
	if !ok {
		return rpcError(MethodNotFoundCode, "Method not found")
	}
	var p SubscriptionsListenParams
	if err := decodeParams(params, &p); err != nil {
		return rpcError(InvalidParamsCode, "Invalid params")
	}
	stream, ok := w.(subscriptionStreamWriter)
	if !ok {
		return rpcError(InternalErrorCode, "streaming unavailable")
	}
	// Registration may allocate before its iterator starts. Own cancellation
	// across acknowledgment/initial-state failures as well as normal streaming.
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	subID := mcpSubscriptionID(id)
	changes, err := registry.SubscribeResourceUpdates(ctx, &p)
	if err != nil {
		return registryError(err)
	}
	if ctx.Err() != nil {
		return nil
	}
	// Registration precedes these authorized reads. Any queued invalidation is
	// delivered after initial state, including mutations concurrent with the read;
	// an invalidation watermark cannot establish read-snapshot equality.
	initialReads := h.readInitialSubscriptionState(ctx, &p)
	if ctx.Err() != nil {
		return nil
	}
	out := sse.New(stream)
	w.WriteHeader(http.StatusOK)
	if err := writeMCPNotification(out, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodSubscriptionsAcknowledged, Params: SubscriptionNotificationParams{Meta: mcpSubscriptionMeta(subID), Notifications: &p.Notifications}}); err != nil {
		h.Log.WarnContext(ctx, "write mcp subscription acknowledgment", "err", err)
		return nil
	}
	if !h.writeInitialSubscriptionState(ctx, out, subID, p.Notifications, initialReads) {
		return nil
	}
	h.streamSubscriptionNotifications(ctx, out, subID, &p, changes)
	return nil
}

// subscriptionInitialRead is the pre-ack read of one subscribed target: the
// contents to deliver and a read failure that delivers no initial-state payload
// for that target.
type subscriptionInitialRead struct {
	contents []ResourceContent
	readErr  error
}

// readInitialSubscriptionState reads every subscribed target through the
// registered resources/read path before the acknowledgment is written, so
// the delivered initial state comes from the authorized caller's snapshot.
func (h *Handler) readInitialSubscriptionState(ctx context.Context, params *SubscriptionsListenParams) map[string]subscriptionInitialRead {
	reads := make(map[string]subscriptionInitialRead, len(params.Notifications.ResourceSubscriptions))
	for _, uri := range params.Notifications.ResourceSubscriptions {
		res, err := h.Registry.ReadResource(ctx, &ResourcesReadParams{Meta: params.Meta, URI: uri})
		if err != nil {
			reads[uri] = subscriptionInitialRead{readErr: err}
			continue
		}
		reads[uri] = subscriptionInitialRead{contents: res.Contents}
	}
	return reads
}

// writeInitialSubscriptionState delivers the initial state of each subscribed
// target right after the acknowledgment from the pre-ack read, closing the
// read-then-subscribe staleness gap without classifying pre-subscribe
// mutations as post-subscribe changes.
//
// Every target also receives the legacy resources/updated notification after
// the initial_state (when one was delivered); that re-read burst is
// intentionally kept so a client that does not consume the native notification
// keeps today's behavior. Targets whose pre-ack read failed receive only the
// resources/updated re-read, because they have no contents to deliver.
// Registry invalidations queued during these reads remain deliverable after the
// initial state; the transport never guesses snapshot equality. Returns false
// if a write fails so the caller skips the change loop.
func (h *Handler) writeInitialSubscriptionState(ctx context.Context, stream *sse.Stream, subID string, filter SubscriptionFilter, reads map[string]subscriptionInitialRead) bool {
	if filter.ResourcesListChanged {
		if err := writeMCPNotification(stream, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodResourcesListChanged, Params: SubscriptionNotificationParams{Meta: mcpSubscriptionMeta(subID)}}); err != nil {
			h.Log.WarnContext(ctx, "write mcp initial resources list notification", "err", err)
			return false
		}
	}
	for _, uri := range filter.ResourceSubscriptions {
		read := reads[uri]
		if read.readErr != nil {
			h.Log.WarnContext(ctx, "read mcp subscription initial state", "uri", uri, "err", read.readErr)
		} else if err := writeMCPNotification(stream, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodSubscriptionsInitialState, Params: SubscriptionsInitialStateParams{Meta: mcpSubscriptionMeta(subID), URI: uri, Contents: read.contents}}); err != nil {
			h.Log.WarnContext(ctx, "write mcp initial subscription state notification", "err", err)
			return false
		}
		if err := writeMCPNotification(stream, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodResourcesUpdated, Params: SubscriptionNotificationParams{Meta: mcpSubscriptionMeta(subID), URI: uri}}); err != nil {
			h.Log.WarnContext(ctx, "write mcp initial resource update notification", "err", err)
			return false
		}
	}
	return true
}

type subscriptionStreamWriter interface {
	http.ResponseWriter
	http.Flusher
}

func (h *Handler) streamSubscriptionNotifications(ctx context.Context, stream *sse.Stream, subID string, params *SubscriptionsListenParams, changes iter.Seq2[ResourceUpdate, error]) {
	filter := params.Notifications
	for update, err := range changes {
		if err != nil {
			h.Log.WarnContext(ctx, "mcp resource update stream stopped", "err", err)
			return
		}
		if update.KeepAlive {
			if err := stream.KeepAlive(); err != nil {
				h.Log.WarnContext(ctx, "write mcp subscription heartbeat", "err", err)
				return
			}
			continue
		}
		if update.ResourcesListChanged && filter.ResourcesListChanged {
			if err := writeMCPNotification(stream, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodResourcesListChanged, Params: SubscriptionNotificationParams{Meta: mcpSubscriptionMeta(subID)}}); err != nil {
				h.Log.WarnContext(ctx, "write mcp resources notification", "err", err)
				return
			}
		}
		for _, uri := range update.ResourceURIs {
			if !slices.Contains(filter.ResourceSubscriptions, uri) {
				continue
			}

			if err := writeMCPNotification(stream, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodResourcesUpdated, Params: SubscriptionNotificationParams{Meta: mcpSubscriptionMeta(subID), URI: uri}}); err != nil {
				h.Log.WarnContext(ctx, "write mcp resource update notification", "err", err)
				return
			}
		}
	}
}

func mcpSubscriptionID(id jsontext.Value) string {
	var s string
	if err := json.Unmarshal(id, &s); err == nil {
		return s
	}
	return string(id)
}

func mcpSubscriptionMeta(id string) MetaObject {
	return MetaObject{"io.modelcontextprotocol/subscriptionId": id}
}

func (h *Handler) logMCPFailure(r *http.Request, status int, req *JSONRPCRequest, rpcErr *JSONRPCError, err any) {
	attrs := []any{
		"status", status,
		"http_method", r.Method,
		"path", r.URL.Path,
	}
	if req != nil {
		if req.Method != "" {
			attrs = append(attrs, "mcp_method", req.Method)
		}
		if len(req.ID) != 0 {
			attrs = append(attrs, "id", string(req.ID))
		}
	}
	if rpcErr != nil {
		attrs = append(attrs, "rpc_code", rpcErr.Code)
		if err == nil {
			err = rpcErr.Message
		}
	}
	if err != nil {
		attrs = append(attrs, "err", err)
	}
	h.Log.ErrorContext(r.Context(), "mcp request failed", attrs...)
}

func writeMCPNotification(stream *sse.Stream, msg JSONRPCNotification) error {
	data, err := json.Marshal(msg, json.Deterministic(true))
	if err != nil {
		return err
	}
	return stream.Data(data)
}

func (h *Handler) validateToolParamHeaders(ctx context.Context, meta *RequestMeta, header http.Header, name string, args jsontext.Value) error {
	tools, err := h.Registry.Tools(ctx, meta)
	if err != nil {
		return err
	}
	var schema *jsonschema.Schema
	for _, tool := range tools {
		if tool.Name == name {
			schema = tool.InputSchema
			break
		}
	}
	if schema == nil {
		return nil
	}
	headers, err := HeaderParams(schema)
	if err != nil {
		return err
	}
	if len(headers) == 0 {
		return nil
	}
	arguments, err := decodeJSONObject(args)
	if err != nil {
		return fmt.Errorf("invalid arguments for header validation: %w", err)
	}
	for _, hp := range headers {
		bodyValue, ok := jsonValueAtPath(arguments, hp.Path)
		gotRaw := header.Get("Mcp-Param-" + hp.Header)
		if !ok {
			if gotRaw != "" {
				return fmt.Errorf("header mismatch: Mcp-Param-%s header is present but parameter is absent", hp.Header)
			}
			continue
		}
		if gotRaw == "" {
			return fmt.Errorf("header mismatch: Mcp-Param-%s header is required", hp.Header)
		}
		got, err := decodeMCPHeaderValue(gotRaw)
		if err != nil {
			return fmt.Errorf("header mismatch: Mcp-Param-%s header is malformed", hp.Header)
		}
		want, err := mcpPrimitiveHeaderValue(bodyValue)
		if err != nil {
			return fmt.Errorf("header mismatch: parameter for Mcp-Param-%s is not header-compatible: %w", hp.Header, err)
		}
		if got != want {
			return fmt.Errorf("header mismatch: Mcp-Param-%s header does not match request params", hp.Header)
		}
	}
	return nil
}

// handleCompat serves released Streamable HTTP requests and optional
// owner-bound resource notification sessions.
func (h *Handler) handleCompat(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		h.handleCompatStream(w, r)
		return
	}
	var req JSONRPCRequest
	if err := json.UnmarshalRead(r.Body, &req); err != nil {
		h.writeResponse(w, http.StatusOK, JSONRPCResponse{JSONRPC: jsonRPCVersion, Error: rpcError(ParseErrorCode, "Parse error")})
		return
	}
	var session *compatSession
	if r.Header.Get("Mcp-Session-Id") != "" {
		var ok bool
		if session, ok = h.compatRequestSession(w, r); !ok {
			return
		}
	}
	// Requests without a valid id are notifications (e.g.
	// notifications/initialized); they take no response body.
	if !validJSONRPCRequestID(req.ID) {
		w.WriteHeader(http.StatusAccepted)
		return
	}
	if req.Method == "resources/subscribe" || req.Method == "resources/unsubscribe" {
		h.handleCompatResourceSubscription(w, r, &req, session)
		return
	}
	result, rpcErr := h.dispatchCompat(r.Context(), req.Method, req.Params)
	if rpcErr != nil {
		h.logMCPFailure(r, http.StatusOK, &req, rpcErr, nil)
		h.writeResponse(w, http.StatusOK, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Error: rpcErr})
		return
	}
	if req.Method == "initialize" && h.compatStreamingEnabled() {
		if session != nil {
			http.Error(w, "initialize must not reuse a session", http.StatusBadRequest)
			return
		}
		if !h.createCompatSession(w, r) {
			return
		}
	}
	if req.Method == MethodResourcesList && session != nil {
		h.Sessions.mu.Lock()
		if !session.listChanged {
			session.listChanged = true
			session.notifyLocked()
		}
		h.Sessions.mu.Unlock()
	}
	h.writeResponse(w, http.StatusOK, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Result: result})
}

// dispatchCompat routes a released request to its handler and builds the
// released result envelope.
func (h *Handler) dispatchCompat(ctx context.Context, method Method, params jsontext.Value) (any, *JSONRPCError) {
	switch method {
	case "initialize":
		var p compatInitializeParams
		if err := decodeCompatParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		instructions, err := h.Registry.Instructions(ctx, &p.Meta)
		if err != nil {
			return nil, rpcError(InternalErrorCode, err.Error())
		}
		return compatInitializeResult{
			ProtocolVersion: negotiateCompatVersion(p.ProtocolVersion),
			Capabilities:    h.compatCapabilities(),
			ServerInfo:      h.serverInfo(),
			Instructions:    instructions,
		}, nil
	case "ping":
		return struct{}{}, nil
	case MethodToolsList:
		var p PaginatedRequestParams
		if err := decodeCompatParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		tools, err := h.Registry.Tools(ctx, &p.Meta)
		if err != nil {
			return nil, rpcError(InternalErrorCode, err.Error())
		}
		page, next, err := paginate(tools, p.Cursor)
		if err != nil {
			return nil, rpcError(InvalidParamsCode, err.Error())
		}
		return compatListToolsResult{Tools: page, NextCursor: next}, nil
	case MethodToolsCall:
		var p ToolsCallParams
		if err := decodeCompatParams(params, &p); err != nil || p.Name == "" {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		res, err := h.Registry.CallTool(ctx, &p)
		if err != nil {
			return nil, registryError(err)
		}
		out := compatCallToolResult{
			Meta:    res.Meta,
			Content: toolResultContent(&res),
			IsError: res.IsError,
		}
		if !res.IsError {
			out.StructuredContent = res.Structured
		}
		for i := range out.Content {
			if err := out.Content[i].Validate(); err != nil {
				return nil, rpcError(InternalErrorCode, "invalid tool content")
			}
		}
		return out, nil
	case MethodResourcesList:
		var p PaginatedRequestParams
		if err := decodeCompatParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		res, err := h.Registry.ListResources(ctx, p.Cursor)
		if err != nil {
			return nil, registryError(err)
		}
		return compatListResourcesResult{Resources: res.Resources, NextCursor: res.NextCursor}, nil
	case MethodResourceTemplatesList:
		var p PaginatedRequestParams
		if err := decodeCompatParams(params, &p); err != nil {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		templates, err := h.resourceTemplates(ctx)
		if err != nil {
			return nil, registryError(err)
		}
		page, next, err := paginate(templates, p.Cursor)
		if err != nil {
			return nil, rpcError(InvalidParamsCode, err.Error())
		}
		return compatListResourceTemplatesResult{ResourceTemplates: page, NextCursor: next}, nil
	case MethodResourcesRead:
		var p ResourcesReadParams
		if err := decodeCompatParams(params, &p); err != nil || p.URI == "" {
			return nil, rpcError(InvalidParamsCode, "Invalid params")
		}
		res, err := h.Registry.ReadResource(ctx, &p)
		if err != nil {
			return nil, registryError(err)
		}
		for i := range res.Contents {
			if err := res.Contents[i].Validate(); err != nil {
				return nil, rpcError(InternalErrorCode, "invalid resource content")
			}
		}
		return compatReadResourceResult{Contents: res.Contents}, nil
	default:
		return nil, rpcError(MethodNotFoundCode, "Method not found")
	}
}

func (h *Handler) compatStreamingEnabled() bool {
	_, ok := h.Registry.(SubscriptionRegistry)
	return ok && h.Sessions != nil
}

func (h *Handler) compatCapabilities() compatServerCapabilities {
	caps := compatServerCapabilities{}
	if h.compatStreamingEnabled() {
		caps.Resources.Subscribe = true
		caps.Resources.ListChanged = true
	}
	return caps
}

func (h *Handler) createCompatSession(w http.ResponseWriter, r *http.Request) bool {
	owner, err := h.Sessions.owner(r.Context())
	if err != nil || owner == "" {
		http.Error(w, "session owner unavailable", http.StatusUnauthorized)
		return false
	}
	now := time.Now()
	h.Sessions.mu.Lock()
	defer h.Sessions.mu.Unlock()
	for id, session := range h.Sessions.sessions {
		if session.streamCancel == nil && !session.expiresAt.After(now) {
			delete(h.Sessions.sessions, id)
		}
	}
	if len(h.Sessions.sessions) >= compatSessionLimit {
		http.Error(w, "MCP session capacity reached", http.StatusServiceUnavailable)
		return false
	}
	id := rand.Text()
	h.Sessions.sessions[id] = &compatSession{owner: owner, expiresAt: now.Add(compatSessionIdleTTL), changed: make(chan struct{})}
	w.Header().Set("Mcp-Session-Id", id)
	return true
}

func (h *Handler) compatRequestSession(w http.ResponseWriter, r *http.Request) (*compatSession, bool) {
	if !h.compatStreamingEnabled() {
		http.Error(w, "unknown MCP session", http.StatusNotFound)
		return nil, false
	}
	id := r.Header.Get("Mcp-Session-Id")
	if id == "" {
		http.Error(w, "Mcp-Session-Id is required", http.StatusBadRequest)
		return nil, false
	}
	owner, err := h.Sessions.owner(r.Context())
	if err != nil || owner == "" {
		http.Error(w, "session owner unavailable", http.StatusUnauthorized)
		return nil, false
	}
	h.Sessions.mu.Lock()
	defer h.Sessions.mu.Unlock()
	session := h.Sessions.sessions[id]
	now := time.Now()
	if session == nil || session.owner != owner {
		http.Error(w, "unknown MCP session", http.StatusNotFound)
		return nil, false
	}
	if session.streamCancel == nil && !session.expiresAt.After(now) {
		delete(h.Sessions.sessions, id)
		http.Error(w, "expired MCP session", http.StatusNotFound)
		return nil, false
	}
	session.expiresAt = now.Add(compatSessionIdleTTL)
	return session, true
}

func (h *Handler) handleCompatResourceSubscription(w http.ResponseWriter, r *http.Request, req *JSONRPCRequest, session *compatSession) {
	if session == nil {
		http.Error(w, "initialize a notification session first", http.StatusBadRequest)
		return
	}
	var params ResourcesReadParams
	if err := decodeCompatParams(req.Params, &params); err != nil || params.URI == "" || len(params.URI) > 4096 {
		h.writeResponse(w, http.StatusOK, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Error: rpcError(InvalidParamsCode, "Invalid resource URI")})
		return
	}
	if req.Method == "resources/subscribe" {
		// Authorize subscription under this POST's current principal, not the
		// initializer's context. Cancellation also releases registry setup work.
		ctx, cancel := context.WithCancel(r.Context())
		_, err := h.Registry.(SubscriptionRegistry).SubscribeResourceUpdates(ctx, &SubscriptionsListenParams{ //nolint:forcetypeassert // compatStreamingEnabled gates this path.
			Meta:          params.Meta,
			Notifications: SubscriptionFilter{ResourceSubscriptions: []string{params.URI}},
		})
		cancel()
		if err != nil {
			h.writeResponse(w, http.StatusOK, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Error: registryError(err)})
			return
		}
	}
	h.Sessions.mu.Lock()
	if h.Sessions.sessions[r.Header.Get("Mcp-Session-Id")] != session {
		h.Sessions.mu.Unlock()
		http.Error(w, "unknown MCP session", http.StatusNotFound)
		return
	}
	exists := slices.Contains(session.resources, params.URI)
	var rpcErr *JSONRPCError
	if req.Method == "resources/subscribe" && !exists {
		if len(session.resources) >= compatSubscriptionLimit {
			rpcErr = rpcError(InvalidParamsCode, "too many resource subscriptions")
		} else {
			session.resources = append(session.resources, params.URI)
			session.notifyLocked()
		}
	} else if req.Method == "resources/unsubscribe" && exists {
		session.resources = slices.DeleteFunc(session.resources, func(uri string) bool { return uri == params.URI })
		session.notifyLocked()
	}
	h.Sessions.mu.Unlock()
	if rpcErr != nil {
		h.writeResponse(w, http.StatusOK, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Error: rpcErr})
		return
	}
	h.writeResponse(w, http.StatusOK, JSONRPCResponse{JSONRPC: jsonRPCVersion, ID: req.ID, Result: struct{}{}})
}

func (h *Handler) handleCompatStream(w http.ResponseWriter, r *http.Request) {
	if !h.compatStreamingEnabled() || (r.Method != http.MethodGet && r.Method != http.MethodDelete) {
		w.Header().Set("Allow", http.MethodPost)
		http.Error(w, "no notification stream for this method", http.StatusMethodNotAllowed)
		return
	}
	session, ok := h.compatRequestSession(w, r)
	if !ok {
		return
	}
	if r.Method == http.MethodDelete {
		h.Sessions.mu.Lock()
		delete(h.Sessions.sessions, r.Header.Get("Mcp-Session-Id"))
		if session.streamCancel != nil {
			session.streamCancel()
		}
		session.notifyLocked()
		h.Sessions.mu.Unlock()
		w.WriteHeader(http.StatusOK)
		return
	}
	if !strings.Contains(r.Header.Get("Accept"), "text/event-stream") {
		http.Error(w, "Accept must include text/event-stream", http.StatusNotAcceptable)
		return
	}
	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()
	h.Sessions.mu.Lock()
	if h.Sessions.sessions[r.Header.Get("Mcp-Session-Id")] != session {
		h.Sessions.mu.Unlock()
		http.Error(w, "unknown MCP session", http.StatusNotFound)
		return
	}
	if session.streamCancel != nil {
		session.streamCancel()
	}
	session.streamID++
	streamID := session.streamID
	session.streamCancel = cancel
	h.Sessions.mu.Unlock()
	defer func() {
		h.Sessions.mu.Lock()
		if session.streamID == streamID {
			session.streamCancel = nil
			session.expiresAt = time.Now().Add(compatSessionIdleTTL)
		}
		h.Sessions.mu.Unlock()
	}()
	subscription, err := h.subscribeCompatResources(ctx, session)
	if err != nil {
		if ctx.Err() != nil {
			return
		}
		rpcErr := registryError(err)
		status := rpcHTTPStatus(rpcErr)
		h.logMCPFailure(r, status, nil, rpcErr, err)
		h.writeResponse(w, status, JSONRPCResponse{JSONRPC: jsonRPCVersion, Error: rpcErr})
		return
	}
	stream := sse.New(w)
	for {
		changed, err := h.streamCompatResources(stream, subscription) //nolint:contextcheck // The subscription carries the stream context.
		if err != nil {
			h.Log.WarnContext(ctx, "released MCP notification stream stopped", "err", err)
			return
		}
		if !changed || ctx.Err() != nil {
			return
		}
		subscription, err = h.subscribeCompatResources(ctx, session)
		if err != nil {
			h.Log.WarnContext(ctx, "rearm released MCP notification stream", "err", err)
			return
		}
	}
}

// compatResourceSubscription owns one registered filter until streaming ends or
// a filter replacement retires it. Setup failure cancels before ownership transfers.
type compatResourceSubscription struct {
	ctx     context.Context
	cancel  context.CancelFunc
	filter  SubscriptionFilter
	changed <-chan struct{}
	changes iter.Seq2[ResourceUpdate, error]
}

func (h *Handler) subscribeCompatResources(ctx context.Context, session *compatSession) (compatResourceSubscription, error) {
	h.Sessions.mu.Lock()
	filter := SubscriptionFilter{ResourcesListChanged: session.listChanged, ResourceSubscriptions: slices.Clone(session.resources)}
	changed := session.changed
	h.Sessions.mu.Unlock()
	ctx, cancel := context.WithCancel(ctx)
	// Empty filters still register ongoing authorization checks. Released GETs
	// remain sessionless; only metadata-bearing POSTs bind a conversation.
	changes, err := h.Registry.(SubscriptionRegistry).SubscribeResourceUpdates(ctx, &SubscriptionsListenParams{Notifications: filter}) //nolint:forcetypeassert // compatStreamingEnabled gates every caller.
	if err != nil {
		cancel()
		return compatResourceSubscription{}, err
	}
	if err := ctx.Err(); err != nil {
		cancel()
		return compatResourceSubscription{}, err
	}
	return compatResourceSubscription{ctx: ctx, cancel: cancel, filter: filter, changed: changed, changes: changes}, nil
}

// streamCompatResources serves one registered filter and retires it before
// returning true for replacement. Each registration invalidates its snapshots;
// these notifications are not a durable occurrence log and do not request a
// model turn. The client owns that policy.
func (h *Handler) streamCompatResources(stream *sse.Stream, subscription compatResourceSubscription) (bool, error) {
	ctx, filter, changed := subscription.ctx, subscription.filter, subscription.changed
	var wg sync.WaitGroup
	defer func() { subscription.cancel(); wg.Wait() }()
	if ctx.Err() != nil {
		return false, nil
	}
	updates := make(chan compatResourceUpdate)
	wg.Go(func() {
		defer close(updates)
		for update, err := range subscription.changes {
			select {
			case <-ctx.Done():
				return
			case updates <- compatResourceUpdate{update: update, err: err}:
			}
			if err != nil {
				return
			}
		}
	})
	// Initial and replacement filters register before their first response
	// write, including filters with no resource interest.
	if err := stream.KeepAlive(); err != nil {
		return false, err
	}
	// Changes during setup must re-arm before reading or notifying under an old filter.
	select {
	case <-changed:
		return true, nil
	default:
	}
	for _, uri := range filter.ResourceSubscriptions {
		if err := writeMCPNotification(stream, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodResourcesUpdated, Params: SubscriptionNotificationParams{URI: uri}}); err != nil {
			return false, err
		}
	}
	if filter.ResourcesListChanged {
		if err := writeMCPNotification(stream, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodResourcesListChanged}); err != nil {
			return false, err
		}
	}
	ticker := time.NewTicker(compatHeartbeatInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return false, nil
		case <-changed:
			return true, nil
		case <-ticker.C:
			if err := stream.KeepAlive(); err != nil {
				return false, err
			}
		case event, ok := <-updates:
			if !ok {
				if ctx.Err() != nil {
					return false, nil
				}
				return false, errors.New("resource subscription ended")
			}
			if event.err != nil {
				return false, event.err
			}
			if event.update.KeepAlive {
				if err := stream.KeepAlive(); err != nil {
					return false, err
				}
			}
			if event.update.ResourcesListChanged && filter.ResourcesListChanged {
				if err := writeMCPNotification(stream, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodResourcesListChanged}); err != nil {
					return false, err
				}
			}
			for _, uri := range event.update.ResourceURIs {
				if !slices.Contains(filter.ResourceSubscriptions, uri) {
					continue
				}
				if err := writeMCPNotification(stream, JSONRPCNotification{JSONRPC: jsonRPCVersion, Method: NotificationMethodResourcesUpdated, Params: SubscriptionNotificationParams{URI: uri}}); err != nil {
					return false, fmt.Errorf("notify resource update: %w", err)
				}
			}
		}
	}
}

// Registry supplies MCP tools, resources, instructions, and subscription invalidations to Handler.
type Registry interface {
	// Instructions returns caller guidance, including conversation-specific
	// context from metadata. Meta must be non-nil and must not be modified.
	Instructions(ctx context.Context, meta *RequestMeta) (string, error)
	// Tools returns the tools the caller may call. A registry may list tools
	// by the client capabilities in meta, such as a display that
	// [ClientDisplay] decodes, since clients declare them per request. Meta
	// must be non-nil and must not be modified.
	Tools(ctx context.Context, meta *RequestMeta) ([]ToolDescriptor, error)
	// CallTool executes the decoded request. Params must be non-nil and must
	// not be modified during the call.
	CallTool(ctx context.Context, params *ToolsCallParams) (RawToolResult, error)
	ListResources(ctx context.Context, cursor string) (ResourcesListResult, error)
	Resources(ctx context.Context) iter.Seq2[ResourceDescriptor, error]
	// ReadResource reads the decoded request, including caller metadata. Params
	// must be non-nil and must not be modified during the call.
	ReadResource(ctx context.Context, params *ResourcesReadParams) (ResourcesReadResult, error)
}

// SubscriptionRegistry supplies optional resource change streams.
type SubscriptionRegistry interface {
	// SubscribeResourceUpdates observes the requested filters and caller metadata.
	// Params must be non-nil and must not be modified during the subscription.
	SubscribeResourceUpdates(ctx context.Context, params *SubscriptionsListenParams) (iter.Seq2[ResourceUpdate, error], error)
}

// ResourceTemplatesRegistry supplies optional host-owned parameterized resources.
type ResourceTemplatesRegistry interface {
	ResourceTemplates(ctx context.Context) ([]ResourceTemplateDescriptor, error)
}

// SkillsRegistry supplies the optional io.modelcontextprotocol/skills extension.
type SkillsRegistry interface {
	ListSkills(ctx context.Context, cursor string) (SkillsListResult, error)
	GetSkill(ctx context.Context, uri string) (SkillsGetResult, error)
}

// InputRegistry supplies the optional Go Mode input extension; see
// [gomode.InputExtension]. A Registry that implements it advertises the
// extension. Its tools add a [gomode.InputTarget] to a result's Meta, under
// [gomode.InputExtension], only when [ClientInput] reports that the request
// declared input.
type InputRegistry interface {
	// HandleInput applies one input of the wearer to the content its handle
	// identifies and returns the glasses content to show next, with the next
	// target in Meta when that content takes input. Params must be non-nil and
	// must not be modified during the call. Return [ErrInvalidParams] for a
	// handle the server does not accept, as the handle comes from the client.
	HandleInput(ctx context.Context, params *InputParams) (InputResult, error)
}

// RawToolResult is the transport-neutral output from a tool handler.
//
// Both `content[0].text` and `structuredContent` derive from Structured.
// Single-field JSON objects with string "result", "error", or "content", and
// two-field objects with string "title" and "content", unwrap to plain text in
// `content[0].text`. Every other object serializes as full deterministic JSON
// in `content[0].text` so MCP clients that ignore `structuredContent` still
// receive every field.
type RawToolResult struct {
	Meta       MetaObject
	Structured any
	// Content follows the text block that represents Structured in the
	// result's content, such as the blocks [GlassesText] and [GlassesImage] build.
	Content []ContentBlock
	IsError bool
}

// ResourceUpdate describes authoritative state invalidations from the registry.
// Registries own target selection and semantic change detection. Transports never
// reread resources or enumerate catalogs to validate an invalidation. A queued
// update may conservatively repeat initial state; it must never be suppressed by
// inferring request echoes or comparing only a partial content projection.
type ResourceUpdate struct {
	// KeepAlive requests an SSE heartbeat without a resource notification.
	KeepAlive bool
	// ResourcesListChanged reports changed descriptor membership or metadata.
	ResourcesListChanged bool
	// ResourceURIs identify resources invalidated by committed state changes.
	ResourceURIs []string
}

// JSONRPCRequest is a JSON-RPC request that expects a response.
type JSONRPCRequest struct {
	JSONRPC string         `json:"jsonrpc"`
	ID      jsontext.Value `json:"id,omitzero"`
	Method  Method         `json:"method"`
	Params  jsontext.Value `json:"params,omitempty"`
}

// JSONRPCResponse is a JSON-RPC response containing either a result or an error.
type JSONRPCResponse struct {
	JSONRPC string         `json:"jsonrpc"`
	ID      jsontext.Value `json:"id,omitzero"`
	Result  any            `json:"result,omitzero"`
	Error   *JSONRPCError  `json:"error,omitzero"`
}

// JSONRPCError is a JSON-RPC error object.
type JSONRPCError struct {
	// Code identifies the error type.
	Code ErrorCode `json:"code"`
	// Message is a concise single-sentence description of the error.
	Message string `json:"message"`
	// Data carries sender-defined additional error information.
	Data any `json:"data,omitzero"`
}

type unsupportedProtocolVersionData struct {
	Supported []string `json:"supported"`
	Requested string   `json:"requested"`
}

// MetaObject is metadata attached to MCP interactions.
//
// MCP reserves protocol-level key names. Implementations should use prefixed
// reverse-DNS keys for their own metadata.
type MetaObject map[string]any

// ToolErrorCodeMetaKey identifies an application semantic error code on a tool result.
//
// The value is a string from the application's error-code catalog. It is carried in
// _meta so tool execution errors retain their established content and
// structuredContent envelopes.
const ToolErrorCodeMetaKey = "com.fghbuild.gomode/errorCode"

// OpenAIUserLocation contains optional client location hints. Only the device's
// IANA timezone is used; these untrusted hints must not influence authorization.
type OpenAIUserLocation struct {
	// Timezone is the caller device's IANA timezone, such as America/Toronto.
	Timezone string `json:"timezone,omitempty"`
}

// OpenAIRequestMeta contains OpenAI-specific client metadata extensions.
// Embedding it in [RequestMeta] keeps its namespaced fields flat on the wire.
// These optional, self-reported values do not establish authenticated identity.
//
// Reference: https://developers.openai.com/plugins/reference#_meta-fields-the-client-provides
type OpenAIRequestMeta struct {
	// Locale requests a language and regional convention using a BCP 47 tag,
	// such as en-CA or fr-CA.
	Locale string `json:"openai/locale,omitempty"`
	// Organization carries an anonymized identifier for the caller's ChatGPT
	// organization, when the client provides one.
	Organization string `json:"openai/organization,omitempty"`
	// Session groups tool calls from the same ChatGPT conversation using an
	// anonymized conversation identifier.
	Session string `json:"openai/session,omitempty"`
	// Subject carries an anonymized user identifier for call correlation or
	// rate-limit accounting; it is not an authentication credential.
	Subject string `json:"openai/subject,omitempty"`
	// UserAgent is a best-effort client hint for analytics or presentation;
	// it is not a reliable indication of client capabilities.
	UserAgent string `json:"openai/userAgent,omitempty"`
	// UserLocation is an optional formatting hint supplied by the client.
	UserLocation OpenAIUserLocation `json:"openai/userLocation,omitzero"`
}

// RequestMeta is the metadata object required in MCP request params.
type RequestMeta struct {
	OpenAIRequestMeta

	// ProtocolVersion is the MCP protocol version used for this request.
	//
	// For HTTP, it must match the MCP-Protocol-Version header.
	ProtocolVersion string `json:"io.modelcontextprotocol/protocolVersion"`
	// ClientInfo identifies the client software making the request.
	ClientInfo Implementation `json:"io.modelcontextprotocol/clientInfo"`
	// ClientCapabilities declares client capabilities for this request.
	ClientCapabilities ClientCapabilities `json:"io.modelcontextprotocol/clientCapabilities"`
	// ProgressToken requests out-of-band progress notifications for this request.
	ProgressToken any `json:"progressToken,omitzero"`
	// DeprecatedLogLevel requests server log message notifications for this request.
	//
	// Deprecated as of protocol version 2026-07-28, but still present in that
	// schema. This is native 2026-07-28 compatibility, not released-version
	// compat.go support; remove it only after the upstream 2026+ schema drops it.
	DeprecatedLogLevel string `json:"io.modelcontextprotocol/logLevel,omitempty"`
	// Extra preserves forward-compatible metadata fields.
	Extra MetaObject `json:"-"`
}

// UnmarshalJSON decodes RequestMeta while preserving forward-compatible _meta fields.
func (m *RequestMeta) UnmarshalJSON(data []byte) error {
	// A distinct type avoids recursively invoking this method.
	type requestMeta RequestMeta
	var meta requestMeta
	if err := json.Unmarshal(data, &meta); err != nil {
		return err
	}
	if err := json.Unmarshal(data, &meta.Extra); err != nil {
		return err
	}
	for _, key := range requestMetaJSONKeys {
		delete(meta.Extra, key)
	}
	if len(meta.Extra) == 0 {
		meta.Extra = nil
	}
	*m = RequestMeta(meta)
	return nil
}

// MarshalJSON encodes RequestMeta with preserved forward-compatible _meta fields.
//
//nolint:gocritic // Value receiver ensures json.Marshaler runs for RequestMeta value fields.
func (m RequestMeta) MarshalJSON() ([]byte, error) {
	type requestMeta RequestMeta
	data, err := json.Marshal(requestMeta(m))
	if err != nil || len(m.Extra) == 0 {
		return data, err
	}
	var fields map[string]jsontext.Value
	if err := json.Unmarshal(data, &fields); err != nil {
		return nil, err
	}
	for key, value := range m.Extra {
		if slices.Contains(requestMetaJSONKeys, key) {
			continue
		}
		encoded, err := json.Marshal(value)
		if err != nil {
			return nil, err
		}
		fields[key] = encoded
	}
	return json.Marshal(fields, json.Deterministic(true))
}

// JSON tags, including promoted OpenAI fields, define the reserved metadata keys.
var requestMetaJSONKeys = func() []string {
	var keys []string
	for _, field := range reflect.VisibleFields(reflect.TypeFor[RequestMeta]()) {
		name, _, _ := strings.Cut(field.Tag.Get("json"), ",")
		if name != "" && name != "-" {
			keys = append(keys, name)
		}
	}
	return keys
}()

// ClientCapabilities describes capabilities the client supports for a request.
type ClientCapabilities struct {
	// Experimental contains non-standard capabilities supported by the client.
	Experimental Extensions `json:"experimental,omitempty"`
	// DeprecatedRoots is present if the client supports listing roots.
	//
	// Deprecated as of protocol version 2026-07-28, but still present in that
	// schema. This is native 2026-07-28 compatibility, not released-version
	// compat.go support; remove it only after the upstream 2026+ schema drops it.
	DeprecatedRoots MetaObject `json:"roots,omitempty"`
	// DeprecatedSampling is present if the client supports server-initiated LLM sampling.
	//
	// Deprecated as of protocol version 2026-07-28, but still present in that
	// schema. This is native 2026-07-28 compatibility, not released-version
	// compat.go support; remove it only after the upstream 2026+ schema drops it.
	DeprecatedSampling *SamplingCapability `json:"sampling,omitzero"`
	// Elicitation is present if the client supports server-initiated user elicitation.
	Elicitation *ElicitationCapability `json:"elicitation,omitzero"`
	// Extensions contains optional MCP extensions supported by the client.
	Extensions Extensions `json:"extensions,omitempty"`
}

// SamplingCapability describes deprecated client sampling support.
type SamplingCapability struct {
	// Context declares context inclusion support.
	Context MetaObject `json:"context,omitempty"`
	// Tools declares tool-use support.
	Tools MetaObject `json:"tools,omitempty"`
}

// ElicitationCapability describes client elicitation support.
type ElicitationCapability struct {
	// Form declares support for form-mode elicitation.
	Form MetaObject `json:"form,omitempty"`
	// URL declares support for URL-mode elicitation.
	URL MetaObject `json:"url,omitempty"`
}

// Extensions stores namespaced MCP extension payloads.
//
// The draft schema constrains values to JSON objects. RawMessage keeps the DTO
// forward-compatible; validate extension values before depending on object shape.
type Extensions map[string]jsontext.Value

// ClientDisplay decodes the display a Go Mode client declares in m through the
// [gomode.DisplayExtension] client capability. ok is false when m declares no
// display. err reports a declared value that is not a valid [gomode.Display];
// the server then treats the display as unusable. Clients declare capabilities
// per request, so decode it from each request's metadata.
//
// It lives here rather than in package gomode to keep that package free of
// this package's dependencies.
func ClientDisplay(m *RequestMeta) (d gomode.Display, ok bool, err error) {
	raw, ok := m.ClientCapabilities.Extensions[gomode.DisplayExtension]
	if !ok {
		return gomode.Display{}, false, nil
	}
	// Unknown fields are optional additions from later clients.
	if err = json.Unmarshal(raw, &d); err == nil {
		err = d.Validate()
	}
	if err != nil {
		return gomode.Display{}, true, fmt.Errorf("%s: %w", gomode.DisplayExtension, err)
	}
	return d, true, nil
}

// ClientInput decodes the inputs a Go Mode client declares in m through the
// [gomode.InputExtension] client capability. ok is false when m declares none.
// err reports a declared value that is not a valid [gomode.InputDevice]; the
// server then sends no input target. Clients declare capabilities per
// request, so decode it from each request's metadata.
func ClientInput(m *RequestMeta) (d gomode.InputDevice, ok bool, err error) {
	raw, ok := m.ClientCapabilities.Extensions[gomode.InputExtension]
	if !ok {
		return gomode.InputDevice{}, false, nil
	}
	// Unknown fields are optional additions from later clients.
	if err = json.Unmarshal(raw, &d); err == nil {
		err = d.Validate()
	}
	if err != nil {
		return gomode.InputDevice{}, true, fmt.Errorf("%s: %w", gomode.InputExtension, err)
	}
	return d, true, nil
}

// InputParams is the request params payload for com.fghbuild.gomode/input;
// see [gomode.InputExtension].
type InputParams struct {
	Meta RequestMeta `json:"_meta"`
	// Handle is the handle of the newest [gomode.InputTarget], verbatim.
	Handle string `json:"handle"`
	// Input is what the wearer did; the target lists it.
	Input gomode.Input `json:"input"`
	// Source is what the wearer moved or touched, when the client knows it.
	Source gomode.InputSource `json:"source,omitempty"`
	// Side is the wearer's side of Source, when the client knows it.
	Side gomode.InputSide `json:"side,omitempty"`
}

// Validate returns an error if p is malformed. It accepts any non-empty
// Input, which the registry checks against the handle, and any Source and
// Side.
func (p *InputParams) Validate() error {
	var errs []error
	if err := gomode.ValidateInputHandle(p.Handle); err != nil {
		errs = append(errs, err)
	}
	if p.Input == "" {
		errs = append(errs, errors.New("input is required"))
	}
	return errors.Join(errs...)
}

// InputResult is the response payload for com.fghbuild.gomode/input; see
// [gomode.InputExtension].
type InputResult struct {
	// Meta holds the next [gomode.InputTarget] under
	// [gomode.InputExtension] when Content takes input.
	Meta       MetaObject `json:"_meta,omitempty"`
	ResultType ResultType `json:"resultType"`
	// Content holds the glasses blocks to show in place of the held ones,
	// such as [GlassesText] builds. Without one the display draws, the held
	// content ends.
	Content []ContentBlock `json:"content"`
}

// GlassesText returns a text content block that a Go Mode client shows on the
// connected glasses and never gives the model, as [gomode.DisplayExtension]
// documents. Add it to the Content of a [ToolResult] when the request declares a
// display; the client lays text out and pages a long one.
func GlassesText(text string) ContentBlock {
	return ContentBlock{Type: ContentTypeText, Text: text, Annotations: Annotations{Audience: []Role{RoleUser}}}
}

// GlassesImage returns an image content block that a Go Mode client shows on
// the connected glasses d describes and never gives the model, as
// [gomode.DisplayExtension] documents. It encodes img as a PNG, which d must
// draw, and img must fit d: at most d.Width by d.Height pixels. Draw it for
// d's shape and colours; the client reduces colours to d.BitsPerPixel. Add
// the block to the Content of a [ToolResult]; on a display that draws text alone, add
// a [GlassesText] block instead.
func GlassesImage(d *gomode.Display, img image.Image) (ContentBlock, error) {
	if !d.DrawsImages(pngMIMEType) {
		return ContentBlock{}, errors.New("the display draws no PNG images")
	}
	if size := img.Bounds().Size(); size.X <= 0 || size.Y <= 0 || size.X > d.Width || size.Y > d.Height {
		return ContentBlock{}, fmt.Errorf("a %dx%d image does not fit the %dx%d display", size.X, size.Y, d.Width, d.Height)
	}
	var b bytes.Buffer
	if err := png.Encode(&b, img); err != nil {
		return ContentBlock{}, err
	}
	return ContentBlock{
		Type:        ContentTypeImage,
		Data:        base64.StdEncoding.EncodeToString(b.Bytes()),
		MimeType:    pngMIMEType,
		Annotations: Annotations{Audience: []Role{RoleUser}},
	}, nil
}

const pngMIMEType = "image/png"

// RequestParams contains common MCP request metadata.
type RequestParams struct {
	Meta RequestMeta `json:"_meta"`
}

// ServerDiscoverResult is the result returned for a server/discover request.
type ServerDiscoverResult struct {
	ResultType ResultType `json:"resultType"`
	// SupportedVersions lists MCP protocol versions supported by this server.
	SupportedVersions []string `json:"supportedVersions"`
	// Capabilities advertises server features.
	Capabilities Capabilities `json:"capabilities"`
	// ServerInfo describes the server software implementation.
	ServerInfo Implementation `json:"serverInfo"`
	// Instructions gives natural-language guidance for using the server effectively.
	//
	// Clients may include it in an LLM system prompt. It should not duplicate tool
	// descriptions.
	Instructions string `json:"instructions,omitempty"`
	// TTLMS hints how long clients may cache this response in milliseconds.
	TTLMS int `json:"ttlMs"`
	// CacheScope indicates whether the response may be cached publicly or privately.
	CacheScope CacheScope `json:"cacheScope"`
}

// Capabilities describes server-supported MCP features.
type Capabilities struct {
	// Experimental contains non-standard capabilities supported by the server.
	Experimental Extensions `json:"experimental,omitempty"`
	// DeprecatedLogging is present if the server supports sending log messages to the client.
	//
	// Deprecated as of protocol version 2026-07-28, but still present in that
	// schema. This is native 2026-07-28 compatibility, not released-version
	// compat.go support; remove it only after the upstream 2026+ schema drops it.
	DeprecatedLogging MetaObject `json:"logging,omitempty"`
	// Completions is present if the server supports argument completion suggestions.
	Completions MetaObject `json:"completions,omitempty"`
	// Prompts is present if the server offers prompt templates.
	Prompts *PromptsCapability `json:"prompts,omitzero"`
	// Resources is present if the server offers resources to read.
	Resources ResourcesCapability `json:"resources,omitzero"`
	// Tools is present if the server offers tools to call.
	Tools ToolsCapability `json:"tools"`
	// Extensions contains optional MCP extensions supported by the server.
	Extensions Extensions `json:"extensions,omitempty"`
}

// PromptsCapability describes prompt support advertised by the server.
type PromptsCapability struct {
	// ListChanged indicates support for prompt list change notifications.
	ListChanged bool `json:"listChanged,omitzero"`
}

// ToolsCapability describes tool support advertised by the server.
type ToolsCapability struct {
	// ListChanged indicates support for tool list change notifications.
	ListChanged bool `json:"listChanged,omitzero"`
}

// ResourcesCapability describes resource support advertised by the server.
type ResourcesCapability struct {
	// Subscribe indicates support for subscribing to individual resource updates.
	Subscribe bool `json:"subscribe,omitzero"`
	// ListChanged indicates support for resource list change notifications.
	ListChanged bool `json:"listChanged,omitzero"`
}

// Implementation describes an MCP client or server implementation.
type Implementation struct {
	// Icons contains optional sized icons for UI display.
	Icons []Icon `json:"icons,omitempty"`
	// Name is the programmatic implementation identifier.
	Name string `json:"name"`
	// Title is a human-readable display name.
	Title string `json:"title,omitempty"`
	// Version is the implementation version.
	Version string `json:"version"`
	// Description explains what this implementation does.
	Description string `json:"description,omitempty"`
	// WebsiteURL is an optional website for this implementation.
	WebsiteURL string `json:"websiteUrl,omitempty"`
}

// Icon describes an optionally-sized icon for UI display.
type Icon struct {
	// Src is an icon URI, such as an HTTPS URL or data URI.
	Src string `json:"src"`
	// MimeType overrides a missing or generic source MIME type.
	MimeType string `json:"mimeType,omitempty"`
	// Sizes lists supported dimensions, such as "48x48" or "any".
	Sizes []string `json:"sizes,omitempty"`
	// Theme indicates whether the icon targets a light or dark background.
	Theme string `json:"theme,omitempty"`
}

// PaginatedRequestParams contains common request metadata and an optional cursor.
type PaginatedRequestParams struct {
	Meta RequestMeta `json:"_meta"`
	// Cursor is an opaque pagination token.
	Cursor string `json:"cursor,omitempty"`
}

// ToolsListResult is the response payload for tools/list.
type ToolsListResult struct {
	Meta       MetaObject       `json:"_meta,omitempty"`
	ResultType ResultType       `json:"resultType"`
	NextCursor string           `json:"nextCursor,omitempty"`
	Tools      []ToolDescriptor `json:"tools"`
	TTLMS      int              `json:"ttlMs"`
	CacheScope CacheScope       `json:"cacheScope"`
}

// ToolDescriptor describes a tool the client can call.
type ToolDescriptor struct {
	Meta  MetaObject `json:"_meta,omitempty"`
	Icons []Icon     `json:"icons,omitempty"`
	// Name is the programmatic tool identifier.
	Name string `json:"name"`
	// Title is a human-readable display name.
	Title string `json:"title,omitempty"`
	// Description helps clients and LLMs understand the tool.
	Description string `json:"description,omitempty"`
	// InputSchema defines the expected JSON object arguments for the tool.
	InputSchema *jsonschema.Schema `json:"inputSchema"`
	// OutputSchema defines the structuredContent shape for successful results.
	OutputSchema *jsonschema.Schema `json:"outputSchema,omitzero"`
	// Annotations contains optional tool behavior hints.
	Annotations *ToolAnnotations `json:"annotations,omitzero"`
}

// ToolAnnotations describe MCP tool behavior hints.
type ToolAnnotations struct {
	// Title is a human-readable title for the tool.
	Title string `json:"title,omitempty"`
	// ReadOnlyHint indicates the tool does not modify its environment.
	ReadOnlyHint bool `json:"readOnlyHint,omitzero"`
	// DestructiveHint indicates the tool may perform destructive updates.
	// MCP treats an absent hint as true; an unset hint is omitted.
	DestructiveHint *bool `json:"destructiveHint,omitzero"`
	// IdempotentHint indicates repeated calls with the same arguments have no additional effect.
	IdempotentHint bool `json:"idempotentHint,omitzero"`
	// OpenWorldHint indicates the tool may interact with external entities.
	// MCP treats an absent hint as true; an unset hint is omitted.
	OpenWorldHint *bool `json:"openWorldHint,omitzero"`
}

// ToolsCallParams is the request params payload for tools/call.
type ToolsCallParams struct {
	Meta RequestMeta `json:"_meta"`
	// InputResponses carries responses to server-initiated requests from a prior input_required result.
	InputResponses jsontext.Value `json:"inputResponses,omitempty"`
	// RequestState carries opaque state from a prior input_required result.
	RequestState string `json:"requestState,omitempty"`
	// Name identifies the tool to invoke.
	Name string `json:"name"`
	// Arguments contains tool arguments as a JSON object.
	Arguments jsontext.Value `json:"arguments,omitempty"`
}

// ToolCallResult is the response payload for a tool call.
type ToolCallResult struct {
	Meta       MetaObject `json:"_meta,omitempty"`
	ResultType ResultType `json:"resultType"`
	// Content is the unstructured result of the tool call.
	Content []ContentBlock `json:"content"`
	// StructuredContent is optional JSON matching the tool output schema on success.
	StructuredContent any `json:"structuredContent,omitzero"`
	// IsError indicates the tool call ended in an error visible to the model.
	IsError bool `json:"isError,omitzero"`
}

// ContentBlock is an MCP content item.
//
// The draft schema models this as a union. Validate checks that only fields for
// the selected content type are present.
type ContentBlock struct {
	Meta  MetaObject `json:"_meta,omitempty"`
	Icons []Icon     `json:"icons,omitempty"`
	// Type identifies the content variant.
	Type ContentType `json:"type"`
	// Name is used by resource_link content.
	Name string `json:"name,omitempty"`
	// Title is a human-readable display name.
	Title string `json:"title,omitempty"`
	// Text is the text content for text blocks.
	Text string `json:"text,omitempty"`
	// Data is base64-encoded data for image and audio blocks.
	Data string `json:"data,omitempty"`
	// URI identifies resource_link content.
	URI string `json:"uri,omitempty"`
	// Description helps clients and LLMs understand linked resources.
	Description string `json:"description,omitempty"`
	// MimeType is required for image and audio content and optional for resources.
	MimeType string `json:"mimeType,omitempty"`
	// Size is the raw resource size in bytes, if known.
	Size int64 `json:"size,omitzero"`
	// Resource contains embedded resource contents for resource blocks.
	Resource ResourceContent `json:"resource,omitzero"`
	// Annotations provide optional client metadata.
	Annotations Annotations `json:"annotations,omitzero"`
}

// Validate checks that the content block matches the draft schema variant for its type.
func (c *ContentBlock) Validate() error {
	if c == nil {
		return errors.New("content block is nil")
	}
	switch c.Type {
	case ContentTypeText:
		if c.Text == "" {
			return errors.New("text content requires text")
		}
		if c.hasMediaFields() || c.hasResourceLinkFields() || !c.Resource.IsZero() {
			return errors.New("text content contains fields from another content type")
		}
	case ContentTypeImage:
		if c.Data == "" || c.MimeType == "" {
			return errors.New("image content requires data and mimeType")
		}
		if c.Text != "" || c.hasResourceLinkFields() || !c.Resource.IsZero() {
			return errors.New("image content contains fields from another content type")
		}
	case ContentTypeAudio:
		if c.Data == "" || c.MimeType == "" {
			return errors.New("audio content requires data and mimeType")
		}
		if c.Text != "" || c.hasResourceLinkFields() || !c.Resource.IsZero() {
			return errors.New("audio content contains fields from another content type")
		}
	case ContentTypeResourceLink:
		if c.Name == "" || c.URI == "" {
			return errors.New("resource_link content requires name and uri")
		}
		if c.Text != "" || c.Data != "" || !c.Resource.IsZero() {
			return errors.New("resource_link content contains fields from another content type")
		}
	case ContentTypeResource:
		if err := c.Resource.Validate(); err != nil {
			return fmt.Errorf("resource content requires valid embedded resource: %w", err)
		}
		if c.Text != "" || c.Data != "" || c.hasResourceLinkFields() || c.MimeType != "" {
			return errors.New("resource content contains fields from another content type")
		}
	default:
		return fmt.Errorf("unknown content type %q", c.Type)
	}
	return nil
}

func (c *ContentBlock) hasMediaFields() bool {
	return c.Data != "" || c.MimeType != ""
}

func (c *ContentBlock) hasResourceLinkFields() bool {
	return len(c.Icons) > 0 || c.Name != "" || c.Title != "" || c.URI != "" || c.Description != "" || c.Size != 0
}

// Annotations provide optional metadata for MCP resources and content.
type Annotations struct {
	// Audience describes who the data is intended for.
	Audience []Role `json:"audience,omitempty"`
	// Priority describes importance from 0 to 1, with 1 most important.
	Priority *float64 `json:"priority,omitempty"`
	// LastModified is an ISO 8601 timestamp for the last modification time.
	LastModified string `json:"lastModified,omitempty"`
}

// IsZero reports whether annotations are absent for json omitzero.
func (a Annotations) IsZero() bool {
	return len(a.Audience) == 0 && a.Priority == nil && a.LastModified == ""
}

// Role identifies an MCP audience role.
type Role string

// MCP annotation audience roles.
const (
	RoleUser      Role = "user"
	RoleAssistant Role = "assistant"
)

// ResourceLink identifies an MCP resource referenced from content.
type ResourceLink struct {
	Type  ContentType `json:"type"`
	Icons []Icon      `json:"icons,omitempty"`
	// Name is the programmatic resource identifier.
	Name string `json:"name"`
	// Title is a human-readable display name.
	Title string `json:"title,omitempty"`
	// URI identifies the resource.
	URI string `json:"uri"`
	// Description helps clients and LLMs understand the resource.
	Description string `json:"description,omitempty"`
	// MimeType is the resource MIME type, if known.
	MimeType string `json:"mimeType,omitempty"`
	// Size is the raw resource size in bytes, if known.
	Size int64 `json:"size,omitzero"`
}

// MarshalJSON encodes resource links with the schema-required resource_link type.
//
//nolint:gocritic // Value receiver ensures json.Marshaler runs for ResourceLink values.
func (r ResourceLink) MarshalJSON() ([]byte, error) {
	type resourceLink ResourceLink
	if r.Type == "" {
		r.Type = ContentTypeResourceLink
	}
	return json.Marshal(resourceLink(r))
}

// ResourcesListResult is the response payload for resources/list.
type ResourcesListResult struct {
	Meta       MetaObject           `json:"_meta,omitempty"`
	ResultType ResultType           `json:"resultType"`
	NextCursor string               `json:"nextCursor,omitempty"`
	Resources  []ResourceDescriptor `json:"resources"`
	TTLMS      int                  `json:"ttlMs"`
	CacheScope CacheScope           `json:"cacheScope"`
}

// SkillsGetParams identifies a skill by its SKILL.md resource URI.
type SkillsGetParams struct {
	Meta RequestMeta `json:"_meta"`
	URI  string      `json:"uri"`
}

// SkillResource describes one complete, digest-verified file in a skill.
type SkillResource struct {
	URI    string `json:"uri"`
	Digest string `json:"digest"`
	Size   int64  `json:"size"`
}

// Skill describes one Agent Skill served through the MCP Skills extension.
type Skill struct {
	URI         string          `json:"uri"`
	Frontmatter map[string]any  `json:"frontmatter"`
	Resources   []SkillResource `json:"resources"`
}

// SkillsListResult is the response payload for skills/list.
type SkillsListResult struct {
	Meta       MetaObject `json:"_meta,omitempty"`
	ResultType ResultType `json:"resultType"`
	NextCursor string     `json:"nextCursor,omitempty"`
	Skills     []Skill    `json:"skills"`
	TTLMS      int        `json:"ttlMs"`
	CacheScope CacheScope `json:"cacheScope"`
}

// SkillsGetResult is the response payload for skills/get.
type SkillsGetResult struct {
	Meta       MetaObject `json:"_meta,omitempty"`
	ResultType ResultType `json:"resultType"`
	Skill      Skill      `json:"skill"`
	TTLMS      int        `json:"ttlMs"`
	CacheScope CacheScope `json:"cacheScope"`
}

// ResourceDescriptor describes a resource the server can read.
type ResourceDescriptor struct {
	Meta  MetaObject `json:"_meta,omitempty"`
	Icons []Icon     `json:"icons,omitempty"`
	// URI identifies this resource.
	URI string `json:"uri"`
	// Name is the programmatic resource identifier.
	Name string `json:"name"`
	// Title is a human-readable display name.
	Title string `json:"title,omitempty"`
	// Description helps clients and LLMs understand the resource.
	Description string `json:"description,omitempty"`
	// MimeType is the resource MIME type, if known.
	MimeType string `json:"mimeType,omitempty"`
	// Annotations provide optional client metadata.
	Annotations *Annotations `json:"annotations,omitzero"`
	// Size is the raw resource size in bytes, if known.
	Size int64 `json:"size,omitzero"`
}

// ResourceTemplatesListResult is the response payload for resources/templates/list.
type ResourceTemplatesListResult struct {
	Meta              MetaObject                   `json:"_meta,omitempty"`
	ResultType        ResultType                   `json:"resultType"`
	NextCursor        string                       `json:"nextCursor,omitempty"`
	ResourceTemplates []ResourceTemplateDescriptor `json:"resourceTemplates"`
	TTLMS             int                          `json:"ttlMs"`
	CacheScope        CacheScope                   `json:"cacheScope"`
}

// ResourceTemplateDescriptor describes a parameterized MCP resource.
type ResourceTemplateDescriptor struct {
	Meta  MetaObject `json:"_meta,omitempty"`
	Icons []Icon     `json:"icons,omitempty"`
	// Name is the programmatic template identifier.
	Name string `json:"name"`
	// Title is a human-readable display name.
	Title string `json:"title,omitempty"`
	// URITemplate is an RFC 6570 URI template for constructing resource URIs.
	URITemplate string `json:"uriTemplate"`
	// Description helps clients and LLMs understand the template.
	Description string `json:"description,omitempty"`
	// MimeType is the MIME type for matching resources, if uniform.
	MimeType string `json:"mimeType,omitempty"`
	// Annotations provide optional client metadata.
	Annotations *Annotations `json:"annotations,omitzero"`
}

// ResourcesReadParams is the request params payload for resources/read.
type ResourcesReadParams struct {
	Meta RequestMeta `json:"_meta"`
	// InputResponses carries responses to server-initiated requests from a prior input_required result.
	InputResponses jsontext.Value `json:"inputResponses,omitempty"`
	// RequestState carries opaque state from a prior input_required result.
	RequestState string `json:"requestState,omitempty"`
	// URI identifies the resource to read.
	URI string `json:"uri"`
}

// ResourcesReadResult is the response payload for resources/read.
type ResourcesReadResult struct {
	Meta       MetaObject `json:"_meta,omitempty"`
	ResultType ResultType `json:"resultType"`
	// Contents contains text or blob resource contents.
	Contents []ResourceContent `json:"contents"`
	// TTLMS hints how long clients may cache this response in milliseconds.
	TTLMS int `json:"ttlMs"`
	// CacheScope indicates whether the response may be cached publicly or privately.
	CacheScope CacheScope `json:"cacheScope"`
}

// ResourceContent contains resource data returned by resources/read.
type ResourceContent struct {
	Meta MetaObject `json:"_meta,omitempty"`
	// URI identifies this resource.
	URI string `json:"uri"`
	// MimeType is the resource MIME type, if known.
	MimeType string `json:"mimeType,omitempty"`
	// Text contains textual resource contents.
	Text string `json:"text,omitempty"`
	// Blob contains base64-encoded binary resource contents.
	Blob string `json:"blob,omitempty"`
}

// IsZero reports whether resource content is absent for json omitzero.
func (r ResourceContent) IsZero() bool {
	return len(r.Meta) == 0 && r.URI == "" && r.MimeType == "" && r.Text == "" && r.Blob == ""
}

// Validate checks that resource content matches exactly one draft schema variant.
func (r ResourceContent) Validate() error {
	if r.URI == "" {
		return errors.New("resource content requires uri")
	}
	hasText := r.Text != ""
	hasBlob := r.Blob != ""
	if hasText == hasBlob {
		return errors.New("resource content requires exactly one of text or blob")
	}
	return nil
}

// SubscriptionsListenParams is the request params payload for subscriptions/listen.
type SubscriptionsListenParams struct {
	Meta RequestMeta `json:"_meta"`
	// Notifications declares notification types the client opts in to.
	Notifications SubscriptionFilter `json:"notifications"`
}

// SubscriptionFilter describes MCP subscription notifications requested by a client.
type SubscriptionFilter struct {
	// ResourcesListChanged requests resource list change notifications.
	ResourcesListChanged bool `json:"resourcesListChanged,omitzero"`
	// ResourceSubscriptions requests updates for individual resource URIs.
	ResourceSubscriptions []string `json:"resourceSubscriptions,omitempty"`
}

// JSONRPCNotification is a JSON-RPC notification that does not expect a response.
type JSONRPCNotification struct {
	JSONRPC string             `json:"jsonrpc"`
	Method  NotificationMethod `json:"method"`
	Params  any                `json:"params,omitempty"`
}

// SubscriptionNotificationParams is the payload for subscription notifications.
type SubscriptionNotificationParams struct {
	Meta MetaObject `json:"_meta,omitempty"`
	// Notifications is the subset of requested notification types the server accepted.
	Notifications *SubscriptionFilter `json:"notifications,omitzero"`
	// URI identifies an updated resource.
	URI string `json:"uri,omitempty"`
}

// SubscriptionsInitialStateParams is the payload for the
// notifications/subscriptions/initial_state notification.
type SubscriptionsInitialStateParams struct {
	Meta MetaObject `json:"_meta,omitempty"`
	// URI is the subscribed target whose initial state was delivered.
	URI string `json:"uri"`
	// Contents is the resources/read result for the same target, so a client
	// that applies the payload holds the post-subscription state without a
	// second read.
	Contents []ResourceContent `json:"contents"`
}

// HeaderParam maps an MCP input-schema property to a required HTTP header.
type HeaderParam struct {
	Header string
	Path   []string
}

// HeaderParams returns the parameter headers mirrored by a tool schema, one per
// property marked with x-mcp-header.
//
// It walks the whole schema, so nested properties, array items, and union
// branches are included. A malformed marker (wrong type or invalid token) or
// two properties claiming the same header is an error; [ValidateToolSchema]
// surfaces those at startup and in catalog tests.
func HeaderParams(schema *jsonschema.Schema) ([]HeaderParam, error) {
	var params []HeaderParam
	seen := map[string]struct{}{}
	var walk func(*jsonschema.Schema, []string) error
	walk = func(s *jsonschema.Schema, path []string) error {
		if s == nil {
			return nil
		}
		if raw, ok := s.Extras["x-mcp-header"]; ok {
			header, ok := raw.(string)
			if !ok || !validMCPHeaderToken(header) {
				return fmt.Errorf("invalid x-mcp-header %q", raw)
			}
			key := strings.ToLower(header)
			if _, ok := seen[key]; ok {
				return fmt.Errorf("duplicate x-mcp-header %q", header)
			}
			if !mcpHeaderCompatibleSchema(s) {
				return fmt.Errorf("x-mcp-header %q is applied to a non-primitive schema", header)
			}
			seen[key] = struct{}{}
			params = append(params, HeaderParam{Header: header, Path: append([]string(nil), path...)})
		}
		if s.Properties != nil {
			for key, child := range s.Properties.FromOldest() {
				if err := walk(child, append(path, key)); err != nil {
					return err
				}
			}
		}
		if s.Items != nil {
			return walk(s.Items, path)
		}
		for _, child := range s.AnyOf {
			if err := walk(child, path); err != nil {
				return err
			}
		}
		for _, child := range s.OneOf {
			if err := walk(child, path); err != nil {
				return err
			}
		}
		for _, child := range s.AllOf {
			if err := walk(child, path); err != nil {
				return err
			}
		}
		return nil
	}
	return params, walk(schema, nil)
}

// mcpHeaderCompatibleSchema reports whether a schema property can be mirrored
// into an Mcp-Param-* HTTP header.
//
// Header mirroring carries exactly one value, so a property qualifies when it is
// a primitive (string, integer, or boolean) or a oneOf/anyOf union whose every
// branch is primitive. The union case lets one property accept an integer or a
// string — task_number takes 1, "#1", or a stable task ID — while the decoded
// body value still matches the header verbatim. Composite properties (objects,
// arrays, and $refs) are rejected because no single header value represents
// them.
//
// It gates both sides of the feature: AddHeaderToProperty only marks compatible
// properties, and HeaderParams rejects a schema that marks an incompatible one.
func mcpHeaderCompatibleSchema(s *jsonschema.Schema) bool {
	if mcpPrimitiveSchemaType(s.Type) {
		return true
	}
	// A property that accepts every primitive union branch is still a single
	// header value; task_number uses this for integer-or-"#N" strings.
	branches := s.OneOf
	if len(branches) == 0 {
		branches = s.AnyOf
	}
	if len(branches) == 0 {
		return false
	}
	for _, branch := range branches {
		if !mcpPrimitiveSchemaType(branch.Type) {
			return false
		}
	}
	return true
}

// mcpPrimitiveSchemaType reports whether a JSON schema type is a single
// header-mirrorable primitive.
func mcpPrimitiveSchemaType(schemaType string) bool {
	switch schemaType {
	case "string", "integer", "boolean":
		return true
	default:
		return false
	}
}

// ValidateToolSchema reports whether a tool input or output schema is safe to
// advertise and serve.
//
// It rejects a schema that cannot be encoded for the wire, that requires a
// property it does not declare, or that mirrors parameter headers in a way the
// request path rejects (see HeaderParams). [ToolSpec.Validate] calls it so a
// malformed catalog fails before a client sees it.
func ValidateToolSchema(schema *jsonschema.Schema) error {
	if schema == nil {
		return errors.New("tool schema is nil")
	}
	if _, err := HeaderParams(schema); err != nil {
		return err
	}
	if err := validateSchemaRequired(schema); err != nil {
		return err
	}
	if _, err := json.Marshal(schema); err != nil {
		return fmt.Errorf("encode schema: %w", err)
	}
	return nil
}

// validateSchemaRequired checks that every required property is declared,
// recursing into nested properties, array items, and union branches.
func validateSchemaRequired(schema *jsonschema.Schema) error {
	if schema == nil {
		return nil
	}
	for _, name := range schema.Required {
		if schema.Properties == nil {
			return fmt.Errorf("required property %q is not declared", name)
		}
		if _, ok := schema.Properties.Get(name); !ok {
			return fmt.Errorf("required property %q is not declared", name)
		}
	}
	if schema.Properties != nil {
		for key, child := range schema.Properties.FromOldest() {
			if err := validateSchemaRequired(child); err != nil {
				return fmt.Errorf("property %q: %w", key, err)
			}
		}
	}
	if schema.Items != nil {
		if err := validateSchemaRequired(schema.Items); err != nil {
			return fmt.Errorf("items: %w", err)
		}
	}
	for _, group := range [][]*jsonschema.Schema{schema.OneOf, schema.AnyOf, schema.AllOf} {
		for _, child := range group {
			if err := validateSchemaRequired(child); err != nil {
				return err
			}
		}
	}
	return nil
}

func validMCPHeaderToken(s string) bool {
	if s == "" {
		return false
	}
	for _, r := range s {
		if r > 127 || !strings.ContainsRune("!#$%&'*+-.^_`|~0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz", r) {
			return false
		}
	}
	return true
}

// decodeJSONObject returns the members of the JSON object data; empty data
// and null are an empty object.
func decodeJSONObject(data jsontext.Value) (map[string]jsontext.Value, error) {
	v := map[string]jsontext.Value{}
	if len(data) == 0 {
		return v, nil
	}
	if err := json.Unmarshal(data, &v); err != nil {
		return nil, err
	}
	return v, nil
}

// jsonValueAtPath returns the value at path in obj; ok is false when a member
// on path is absent or null, or its parent is not an object.
func jsonValueAtPath(obj map[string]jsontext.Value, path []string) (jsontext.Value, bool) {
	for i, key := range path {
		v, ok := obj[key]
		if !ok || v.Kind() == 'n' {
			return nil, false
		}
		if i == len(path)-1 {
			return v, true
		}
		obj = nil
		if v.Kind() != '{' || json.Unmarshal(v, &obj) != nil {
			return nil, false
		}
	}
	return nil, false
}

func decodeMCPHeaderValue(s string) (string, error) {
	if strings.HasPrefix(s, "=?base64?") && strings.HasSuffix(s, "?=") {
		data, err := base64.StdEncoding.DecodeString(strings.TrimSuffix(strings.TrimPrefix(s, "=?base64?"), "?="))
		if err != nil {
			return "", err
		}
		return string(data), nil
	}
	return s, nil
}

// mcpPrimitiveHeaderValue returns the header text of a JSON string, boolean,
// or integer; an integer keeps its JSON text.
func mcpPrimitiveHeaderValue(v jsontext.Value) (string, error) {
	switch v.Kind() {
	case '"':
		var s string
		err := json.Unmarshal(v, &s)
		return s, err
	case 't':
		return "true", nil
	case 'f':
		return "false", nil
	case '0':
		if _, err := strconv.ParseInt(string(v), 10, 64); err != nil {
			return "", err
		}
		return string(v), nil
	default:
		return "", fmt.Errorf("unsupported JSON %s", v.Kind())
	}
}

func rpcHTTPStatus(err *JSONRPCError) int {
	switch err.Code {
	case MethodNotFoundCode:
		return http.StatusNotFound
	case InvalidRequestCode:
		return http.StatusBadRequest
	default:
		return http.StatusOK
	}
}

// validJSONRPCRequestID reports whether id, valid JSON or empty, is a string
// or a number.
func validJSONRPCRequestID(id jsontext.Value) bool {
	k := id.Kind()
	return k == '"' || k == '0'
}

const mcpDefaultPageSize = 100

func paginate[T any](items []T, cursor string) (page []T, next string, err error) {
	start := 0
	if cursor != "" {
		var convErr error
		start, convErr = strconv.Atoi(cursor)
		if convErr != nil || start < 0 {
			return nil, "", errors.New("invalid cursor")
		}
	}
	if start >= len(items) {
		return []T{}, "", nil
	}
	end := min(start+mcpDefaultPageSize, len(items))
	if end < len(items) {
		next = strconv.Itoa(end)
	}
	return items[start:end], next, nil
}

func validateMCPRequest(r *http.Request, req *JSONRPCRequest) (int, *JSONRPCError) {
	var p RequestParams
	if err := json.Unmarshal(req.Params, &p); err != nil {
		return http.StatusBadRequest, rpcError(InvalidParamsCode, "Invalid params")
	}
	meta := p.Meta
	if meta.ProtocolVersion == "" || meta.ClientInfo.Name == "" || meta.ClientInfo.Version == "" {
		return http.StatusBadRequest, rpcError(InvalidParamsCode, "Invalid params: required _meta fields missing")
	}
	headerVersion := r.Header.Get("Mcp-Protocol-Version")
	if headerVersion == "" {
		return http.StatusBadRequest, rpcError(InvalidRequestCode, "Header mismatch: MCP-Protocol-Version header is required")
	}
	if headerVersion != meta.ProtocolVersion {
		return http.StatusBadRequest, rpcError(InvalidRequestCode, "Header mismatch: MCP-Protocol-Version header does not match request _meta")
	}
	if meta.ProtocolVersion != ProtocolVersion {
		return http.StatusBadRequest, &JSONRPCError{
			Code:    UnsupportedProtocolVersionCode,
			Message: "Unsupported protocol version",
			Data: unsupportedProtocolVersionData{
				Supported: []string{ProtocolVersion},
				Requested: meta.ProtocolVersion,
			},
		}
	}
	if got := r.Header.Get("Mcp-Method"); got == "" {
		return http.StatusBadRequest, rpcError(InvalidRequestCode, "Header mismatch: Mcp-Method header is required")
	} else if got != string(req.Method) {
		return http.StatusBadRequest, rpcError(InvalidRequestCode, "Header mismatch: Mcp-Method header does not match request method")
	}
	name, required, err := mcpRequestName(req.Method, req.Params)
	if err != nil {
		return http.StatusBadRequest, rpcError(InvalidParamsCode, "Invalid params")
	}
	if !required {
		return http.StatusOK, nil
	}
	if got := r.Header.Get("Mcp-Name"); got == "" {
		return http.StatusBadRequest, rpcError(InvalidRequestCode, "Header mismatch: Mcp-Name header is required")
	} else if got != name {
		return http.StatusBadRequest, rpcError(InvalidRequestCode, "Header mismatch: Mcp-Name header does not match request params")
	}
	return http.StatusOK, nil
}

func mcpRequestName(method Method, params jsontext.Value) (name string, required bool, err error) {
	switch method {
	case MethodToolsCall:
		var p ToolsCallParams
		if err := decodeParams(params, &p); err != nil {
			return "", true, err
		}
		if p.Name == "" {
			return "", true, errors.New("name is required")
		}
		return p.Name, true, nil
	case MethodResourcesRead:
		var p ResourcesReadParams
		if err := decodeParams(params, &p); err != nil {
			return "", true, err
		}
		if p.URI == "" {
			return "", true, errors.New("uri is required")
		}
		return p.URI, true, nil
	default:
		return "", false, nil
	}
}

func decodeParams(data jsontext.Value, out any) error {
	if len(data) == 0 || bytes.Equal(data, []byte("null")) {
		return nil
	}
	return json.Unmarshal(data, out, json.RejectUnknownMembers(true))
}

func rpcError(code ErrorCode, message string) *JSONRPCError {
	return &JSONRPCError{Code: code, Message: message}
}

// invalidParamsError marks a registry failure caused by bad client input — an
// unknown tool or resource, or undecodable arguments — so the dispatcher reports
// it as a JSON-RPC invalid-params error. Unmarked registry errors are treated as
// internal faults (e.g. a backend lookup failing while building the tool catalog).
type invalidParamsError struct{ err error }

func (e invalidParamsError) Error() string { return e.err.Error() }

func (e invalidParamsError) Unwrap() error { return e.err }

// ErrInvalidParams marks a registry error as client-caused invalid params.
func ErrInvalidParams(format string, args ...any) error {
	return invalidParamsError{err: fmt.Errorf(format, args...)}
}

// registryError maps a registry error to a JSON-RPC error: invalid params for
// client-input faults, internal for everything else.
func registryError(err error) *JSONRPCError {
	if _, ok := errors.AsType[invalidParamsError](err); ok {
		return rpcError(InvalidParamsCode, err.Error())
	}
	return rpcError(InternalErrorCode, err.Error())
}

func jsonStringField(fields map[string]jsontext.Value, key string) (string, bool) {
	data, ok := fields[key]
	if !ok {
		return "", false
	}
	var value string
	if err := json.Unmarshal(data, &value); err != nil {
		return "", false
	}
	return value, true
}

// ToolHandler executes a tool with its complete decoded request parameters.
// Parameters must be non-nil and must not be modified during the call.
type ToolHandler func(context.Context, *ToolsCallParams) (RawToolResult, error)

// ToolRequest pairs common request metadata with decoded tool arguments.
// Handlers receive a non-nil pointer and must not modify the request during the call.
// Only T contributes to the model-visible input schema.
type ToolRequest[T any] struct {
	Params    RequestParams
	Arguments T
}

// ToolSpec describes a server-side tool implementation.
type ToolSpec struct {
	Name         string
	Title        string
	Description  string
	InputSchema  *jsonschema.Schema
	OutputSchema *jsonschema.Schema
	Annotations  *ToolAnnotations
	Handler      ToolHandler
}

// NewToolSpec builds a [ToolSpec] with reflected input and output schemas.
func NewToolSpec[In, Out any](name, title, description string, handler func(context.Context, *ToolRequest[In]) ToolResult[Out]) ToolSpec {
	inputSchema := SchemaFor[In]()
	AddHeaderToProperty(inputSchema, "task_number", "Task-Number")
	// Output values can contain recursive structures such as compound table
	// filters. Keep their definitions instead of infinitely inlining them.
	r := jsonschema.Reflector{Anonymous: true, Mapper: toolTypeSchema}
	outputSchema := r.ReflectFromType(reflect.TypeFor[Out]())
	// MCP exposes an object at the schema root. Keep its definition as well:
	// recursive properties may still reference that root through $defs.
	if root := outputSchema.Definitions[strings.TrimPrefix(outputSchema.Ref, "#/$defs/")]; root != nil {
		expanded := *root
		expanded.Version = outputSchema.Version
		expanded.Definitions = outputSchema.Definitions
		outputSchema = &expanded
	}
	return ToolSpec{
		Name:         name,
		Title:        title,
		Description:  description,
		InputSchema:  inputSchema,
		OutputSchema: outputSchema,
		Handler: func(ctx context.Context, params *ToolsCallParams) (RawToolResult, error) {
			args, err := DecodeToolArgument[In](params.Arguments)
			if err != nil {
				return RawToolResult{}, ErrInvalidParams("invalid arguments: %w", err)
			}
			return handler(ctx, &ToolRequest[In]{Params: RequestParams{Meta: params.Meta}, Arguments: args}).toRawToolResult(), nil
		},
	}
}

// Validate reports whether s is safe to advertise: its input schema and, when
// set, its output schema pass [ValidateToolSchema], and a tool that is not
// read-only states DestructiveHint. MCP reads a missing destructiveHint as
// true; requiring it keeps each tool's choice visible where it is declared.
// Hosts call it for every tool at startup.
func (s *ToolSpec) Validate() error {
	if err := ValidateToolSchema(s.InputSchema); err != nil {
		return fmt.Errorf("tool %s input schema: %w", s.Name, err)
	}
	if s.OutputSchema != nil {
		if err := ValidateToolSchema(s.OutputSchema); err != nil {
			return fmt.Errorf("tool %s output schema: %w", s.Name, err)
		}
	}
	if s.Annotations == nil || !s.Annotations.ReadOnlyHint && s.Annotations.DestructiveHint == nil {
		return fmt.Errorf("tool %s is not read-only, so its annotations must set DestructiveHint", s.Name)
	}
	return nil
}

// ToolResult carries a tool handler's output. The T type parameter exists only
// to drive output-schema generation in [NewToolSpec] (via the [0]T phantom field);
// it does NOT constrain Structured, which stays any so error paths can substitute
// a different payload. Concretely, ToolError[T] puts an [ErrorOutput] in
// Structured regardless of T, so the emitted structuredContent is not guaranteed
// to match the advertised outputSchema — IsError signals when it diverges. Treat
// outputSchema as a hint for success results, not a wire contract.
type ToolResult[T any] struct {
	Meta       MetaObject
	Structured any
	// Content follows the text block that represents Structured; see the
	// Content of [RawToolResult].
	Content []ContentBlock
	IsError bool
	_       [0]T
}

// TypedToolResult returns a successful structured tool result.
//
// In the wire response, structured is emitted as `structuredContent` and also
// rendered into `content[0].text`: single-field text wrappers ([TextOutput],
// [ErrorOutput], or `{"content": "..."}`) and `{"title": "...", "content": "..."}`
// unwrap to plain text, while multi-field structs serialize as full
// deterministic JSON so MCP clients that ignore `structuredContent` still
// receive every field.
func TypedToolResult[T any](structured T) ToolResult[T] {
	return ToolResult[T]{Structured: structured}
}

// TextToolResult returns a successful text output result.
func TextToolResult(message string) ToolResult[TextOutput] {
	return TypedToolResult(TextOutput{Result: message})
}

// ToolError returns an MCP tool error result.
func ToolError[T any](message string) ToolResult[T] {
	return ToolResult[T]{Structured: ErrorOutput{Error: message}, IsError: true}
}

// ToolErrorWithMeta returns an MCP tool error result with metadata.
func ToolErrorWithMeta[T any](message string, meta MetaObject) ToolResult[T] {
	return ToolResult[T]{Meta: meta, Structured: ErrorOutput{Error: message}, IsError: true}
}

func (r ToolResult[T]) toRawToolResult() RawToolResult {
	return RawToolResult{Meta: r.Meta, Structured: r.Structured, Content: r.Content, IsError: r.IsError}
}

// toolResultContent is the content of r's CallToolResult: the text that
// represents r.Structured, then r.Content.
func toolResultContent(r *RawToolResult) []ContentBlock {
	return append([]ContentBlock{{Type: ContentTypeText, Text: toolResultText(r.Structured)}}, r.Content...)
}

func toolResultText(v any) string {
	data, err := json.Marshal(v, json.Deterministic(true))
	if err != nil {
		return fmt.Sprint(v)
	}
	var fields map[string]jsontext.Value
	if err := json.Unmarshal(data, &fields); err == nil {
		switch len(fields) {
		case 1:
			if text, ok := jsonStringField(fields, "result"); ok {
				return text
			}
			if text, ok := jsonStringField(fields, "error"); ok {
				return text
			}
			if content, ok := jsonStringField(fields, "content"); ok {
				return content
			}
		case 2:
			if content, ok := jsonStringField(fields, "content"); ok {
				if title, ok := jsonStringField(fields, "title"); ok {
					if title != "" {
						return strings.TrimSpace(title + "\n\n" + content)
					}
					return content
				}
			}
		}
	}
	return string(data)
}

// AddHeaderToProperty marks a primitive schema property as mirrored in an MCP parameter header.
func AddHeaderToProperty(schema *jsonschema.Schema, property, header string) {
	if schema == nil || schema.Properties == nil {
		return
	}
	prop, ok := schema.Properties.Get(property)
	if !ok || !mcpHeaderCompatibleSchema(prop) {
		return
	}
	if prop.Extras == nil {
		prop.Extras = map[string]any{}
	}
	prop.Extras["x-mcp-header"] = header
}

// DecodeToolArgument decodes strict JSON tool arguments into T.
func DecodeToolArgument[T any](data jsontext.Value) (T, error) {
	var arg T
	if len(data) == 0 || bytes.Equal(data, []byte("null")) {
		return arg, nil
	}
	err := json.Unmarshal(data, &arg, json.RejectUnknownMembers(true))
	return arg, err
}

// ResourceJSON encodes value as a JSON MCP resource read result.
func ResourceJSON(uri string, value any) (ResourcesReadResult, error) {
	data, err := json.Marshal(value, jsontext.WithIndent("  "), json.Deterministic(true))
	if err != nil {
		return ResourcesReadResult{}, err
	}
	return ResourcesReadResult{ResultType: ResultTypeComplete, Contents: []ResourceContent{{URI: uri, MimeType: "application/json", Text: string(data)}}, TTLMS: DefaultTTLMS, CacheScope: CacheScopePrivate}, nil
}

// SchemaFor reflects T into a JSON schema suitable for MCP descriptors.
func SchemaFor[T any]() *jsonschema.Schema {
	r := jsonschema.Reflector{Anonymous: true, DoNotReference: true, Mapper: toolTypeSchema}
	return r.ReflectFromType(reflect.TypeFor[T]())
}

// toolTypeSchema maps the apidto types in tool schemas. Tool arguments and
// results reach the model, which reads an instant best as RFC 3339 text, the
// form encoding/json/v2 gives time.Time, so apidto.Time is refused. An
// apidto.Duration is a number of seconds, which the model reads directly;
// reflection would otherwise describe its opaque struct as an empty object.
func toolTypeSchema(t reflect.Type) *jsonschema.Schema {
	switch t {
	case reflect.TypeFor[apidto.Time]():
		panic("mcp: tool schema holds apidto.Time; the model reads times as RFC 3339, so use time.Time")
	case reflect.TypeFor[apidto.Duration]():
		return &jsonschema.Schema{Type: "number", Description: "Seconds, with millisecond precision"}
	}
	return nil
}

// TextOutput is the standard human-readable successful tool payload.
type TextOutput struct {
	Result string `json:"result" jsonschema_description:"Human-readable tool result"`
}

// ErrorOutput is the standard human-readable tool error payload.
type ErrorOutput struct {
	Error string `json:"error" jsonschema_description:"Human-readable error message"`
}
