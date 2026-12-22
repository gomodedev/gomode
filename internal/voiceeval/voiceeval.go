// Voice eval client: gateway text session WebSocket, saved servers, tool declarations, MCP tool calls

// Package voiceeval plays voice eval scenarios through a gateway text session as the Android client does.
//
// [Client] holds one conversation on the gateway text route of
// voicegateway/api/v3, as Android's DeviceVoiceSession does with the gateway
// language model over a shared VoiceConversation. The recordings of
// internal/voicetest pin its frames to the Android client's: the replay test
// beside this file plays each one, as Android's VoiceRecordingReplayTest does.
//
// A conversation pins its [voicetest.ServerTools] mode. Each gateway session
// sends session.setup with one conversationID and the context
// "Active server: <label> [<id>]", followed by a line "Other servers: <label>
// [<id>], …" when other servers are saved. Discover on demand declares the
// catalog tools, which reach the active server, and the native tools; a switch
// keeps the session, and once the turn ends the client sends the new context.
// Declare all declares the native tools and the active server's MCP tools, with
// its MCP instructions as the system instruction; once a turn ends with another
// server active, the client closes the session and starts another, which hears
// only the handoff the model passed to switch_server for that server.
//
// The client is sequential. It reads gateway frames only while a session
// starts or a turn runs, and answers each tool call before reading on, so a
// tool.cancel always names an answered call and needs no action. A turn
// ends at turn.status idle after the turn's thinking, or at interrupted; then
// the client sends pending context, restarts the session when Declare all
// requires it, and asks for the next user utterance. hang_up ends the
// conversation without a result, as Android disconnects first.
//
// Servers are scenario services: discovery and MCP without authorization,
// with no frontend tools, resources, or context resources.
package voiceeval

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"iter"
	"log/slog"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"unicode/utf16"

	"github.com/coder/websocket"

	"github.com/gomodedev/gomode"
	"github.com/gomodedev/gomode/internal/voicetest"
	"github.com/gomodedev/gomode/mcp"
	voiceapi "github.com/gomodedev/gomode/voicegateway/api"
	voicev3 "github.com/gomodedev/gomode/voicegateway/api/v3"
)

// Server is one saved Go Mode server.
type Server struct {
	// ID is the server ID that the context lists and switch_server takes.
	ID string
	// Label is the name the user saved the server under.
	Label string
	// URL is the server's origin, which serves its discovery manifest.
	URL string
}

// Conn is one gateway text session: one JSON message per WebSocket text frame.
type Conn interface {
	// Read returns the next gateway message.
	Read(ctx context.Context) ([]byte, error)
	// Write sends one client message.
	Write(ctx context.Context, msg []byte) error
	// Close ends the session.
	Close() error
}

// Dialer opens gateway sessions.
type Dialer interface {
	// Dial opens one gateway text session.
	Dial(ctx context.Context) (Conn, error)
}

// TextDialer opens text sessions on a gateway's native control WebSocket.
type TextDialer struct {
	// URL is the gateway's /api/voicegateway/v3/voice/session route with
	// transport=text and the choiceID query parameters.
	URL string
}

// Dial opens a text session at d.URL.
func (d *TextDialer) Dial(ctx context.Context) (Conn, error) {
	conn, resp, err := websocket.Dial(ctx, d.URL, &websocket.DialOptions{
		Subprotocols: []string{voiceapi.ProtocolV3.SessionSubprotocol()},
	})
	if resp != nil && resp.Body != nil {
		_ = resp.Body.Close()
	}
	if err != nil {
		return nil, err
	}
	conn.SetReadLimit(1 << 20)
	return &textConn{conn}, nil
}

// Client plays conversations against the saved servers.
type Client struct {
	// ServerTools is how the client declares the active server's tools; the caller validates it.
	ServerTools voicetest.ServerTools
	// Servers are the saved servers; the first is active when a conversation starts.
	Servers []Server
	// Language is the BCP 47 language of the session and of MCP requests.
	Language string
	// HTTP reaches the servers.
	HTTP *http.Client
	// Gateway opens each gateway session.
	Gateway Dialer
	// Log receives the conversation's text.
	Log *slog.Logger
}

// Run plays one conversation. Whenever the conversation waits for the user, it
// takes the user's next utterance from turns; it returns nil once turns ends or
// the model hangs up.
func (c *Client) Run(ctx context.Context, turns iter.Seq[string]) error {
	if c.Log == nil {
		return errors.New("a logger is required")
	}
	if len(c.Servers) == 0 {
		return errors.New("a server is required")
	}
	schemas := make(map[string]jsontext.Value, len(catalogTools))
	for _, t := range catalogTools {
		schemas[t.Name] = t.Parameters
	}
	catalog, err := newValidator(schemas)
	if err != nil {
		return err
	}
	v := &conversation{c: c, id: rand.Text(), activeID: c.Servers[0].ID, catalogValidator: catalog}
	for _, s := range c.Servers {
		svc, err := v.prepare(ctx, s)
		if err != nil {
			return fmt.Errorf("prepare %s: %w", s.ID, err)
		}
		v.services = append(v.services, svc)
	}
	next, stop := iter.Pull(turns)
	defer stop()
	defer v.close()
	if err := v.start(ctx, ""); err != nil {
		return err
	}
	for {
		if err := v.flush(ctx); err != nil {
			return err
		}
		text, ok := next()
		if !ok {
			return nil
		}
		c.Log.InfoContext(ctx, "voiceeval: user", "text", text)
		if err := v.send(ctx, &voicev3.UserMessage{Kind: voicev3.MessageKindUserMessage, Text: text}); err != nil {
			return err
		}
		if hungUp, err := v.turn(ctx); hungUp || err != nil {
			return err
		}
	}
}

// passive logs a gateway message that needs no answer, and fails on a fatal error.
func (c *Client) passive(ctx context.Context, kind voicev3.MessageKind, data []byte) error {
	switch kind {
	case voicev3.MessageKindAssistantTextDelta:
		var delta voicev3.AssistantTextDelta
		if err := json.Unmarshal(data, &delta); err != nil {
			return err
		}
		c.Log.InfoContext(ctx, "voiceeval: assistant", "text", delta.Text)
	case voicev3.MessageKindError:
		var msg voicev3.Error
		if err := json.Unmarshal(data, &msg); err != nil {
			return err
		}
		if !msg.Recoverable {
			return fmt.Errorf("gateway error: %s", msg.Message)
		}
		c.Log.WarnContext(ctx, "voiceeval: gateway error", "message", msg.Message)
	default:
	}
	return nil
}

// get decodes the JSON document at u.
func (c *Client) get(ctx context.Context, u string, v any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, http.NoBody)
	if err != nil {
		return err
	}
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return err
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("GET %s: status %d", u, resp.StatusCode)
	}
	return json.UnmarshalRead(resp.Body, v)
}

// conversation is the state Android's VoiceConversation and DeviceVoiceSession keep for one conversation.
type conversation struct {
	c *Client
	// id is the conversationID of every session.setup, and the MCP session.
	id               string
	services         []*service
	activeID         string
	catalogValidator *validator
	conn             Conn
	// declared is the server whose tools the current session declared, in Declare all.
	declared *service
	// sent is the server context the current session last received.
	sent string
	// handoff is the trimmed handoff of the last switch_server, for the active server's next session.
	handoff string
}

func (v *conversation) active() *service {
	for _, s := range v.services {
		if s.ID == v.activeID {
			return s
		}
	}
	panic("voiceeval: unknown active server " + v.activeID)
}

// Bounds of the other servers that [conversation.serverContext] lists.
const (
	otherServersLimit     = 10
	otherServerLabelLimit = 64
)

// serverContext is the context that names the active server to the model, then
// the other saved servers in saved order, exactly as Android's
// VoiceConversation.activeSection does.
func (v *conversation) serverContext() string {
	a := v.active()
	var b strings.Builder
	fmt.Fprintf(&b, "Active server: %s [%s]", boundedModelText(a.Label, 256), a.ID)
	n := 0
	for _, s := range v.services {
		if s.ID == a.ID {
			continue
		}
		if n == 0 {
			b.WriteString("\nOther servers: ")
		} else {
			b.WriteString(", ")
		}
		if n == otherServersLimit {
			b.WriteString("…")
			break
		}
		fmt.Fprintf(&b, "%s [%s]", boundedModelText(s.Label, otherServerLabelLimit), s.ID)
		n++
	}
	return b.String()
}

// boundedModelText keeps the first limit UTF-16 code units of s without
// splitting a surrogate pair, as Android's String.boundedModelText does.
func boundedModelText(s string, limit int) string {
	n := 0
	for i, r := range s {
		n += utf16.RuneLen(r)
		if n > limit {
			return s[:i]
		}
	}
	return s
}

// start opens a gateway session for the active server, waits for session.ready,
// and sends handoff, the previous session's handoff context, when there is one.
func (v *conversation) start(ctx context.Context, handoff string) error {
	conn, err := v.c.Gateway.Dial(ctx)
	if err != nil {
		return fmt.Errorf("dial gateway: %w", err)
	}
	v.conn = conn
	setup := voicev3.SessionSetup{
		Kind:           voicev3.MessageKindSessionSetup,
		Voice:          voicev3.VoiceConfig{Language: v.c.Language},
		Tools:          v.declarations(),
		Context:        voicev3.Context{Text: v.serverContext()},
		ConversationID: v.id,
	}
	if v.c.ServerTools == voicetest.ServerToolsDeclare {
		v.declared = v.active()
		setup.Context.SystemInstruction = v.declared.instructions
	}
	v.sent = setup.Context.Text
	data, err := json.Marshal(&setup)
	if err != nil {
		return err
	}
	if err := v.conn.Write(ctx, data); err != nil {
		return err
	}
	for {
		kind, data, err := v.read(ctx)
		if err != nil {
			return err
		}
		if kind == voicev3.MessageKindSessionReady {
			break
		}
		if err := v.c.passive(ctx, kind, data); err != nil {
			return err
		}
	}
	if handoff == "" {
		return nil
	}
	return v.send(ctx, &voicev3.ContextUpdate{Kind: voicev3.MessageKindContextUpdate, Context: voicev3.Context{Text: handoff}})
}

// flush runs once the conversation waits for the user. In Declare all it starts
// a new session when another server is active; otherwise it sends the server
// context when it changed. The model made every switch, so the context
// announces nothing.
func (v *conversation) flush(ctx context.Context) error {
	if v.declared != nil && v.declared.ID != v.activeID {
		text := ""
		if v.handoff != "" {
			text = "Handoff from the previous server's session:\n" + v.handoff
			v.handoff = ""
		}
		v.close()
		return v.start(ctx, text)
	}
	if line := v.serverContext(); line != v.sent {
		v.sent = line
		return v.send(ctx, &voicev3.ContextUpdate{Kind: voicev3.MessageKindContextUpdate, Context: voicev3.Context{Text: line}})
	}
	return nil
}

// turn reads the gateway frames of one turn and answers its tool calls.
func (v *conversation) turn(ctx context.Context) (hungUp bool, err error) {
	// An idle status before the turn's thinking ends an earlier turn.
	thinking := false
	for {
		kind, data, err := v.read(ctx)
		if err != nil {
			return false, err
		}
		switch kind {
		case voicev3.MessageKindTurnStatus:
			var status voicev3.TurnStatus
			if err := json.Unmarshal(data, &status); err != nil {
				return false, err
			}
			thinking = thinking || status.State == voicev3.TurnStateThinking
			if thinking && status.State == voicev3.TurnStateIdle {
				return false, nil
			}
		case voicev3.MessageKindInterrupted:
			return false, nil
		case voicev3.MessageKindToolCall:
			var call voicev3.ToolCall
			if err := json.Unmarshal(data, &call); err != nil {
				return false, err
			}
			v.c.Log.InfoContext(ctx, "voiceeval: tool call", "name", call.Name, "args", string(call.Args))
			result, hungUp := v.execute(ctx, &call)
			if hungUp {
				return true, nil
			}
			if err := v.send(ctx, &voicev3.ToolResult{Kind: voicev3.MessageKindToolResult, ID: call.ID, Name: call.Name, Result: result}); err != nil {
				return false, err
			}
		default:
			if err := v.c.passive(ctx, kind, data); err != nil {
				return false, err
			}
		}
	}
}

func (v *conversation) read(ctx context.Context) (voicev3.MessageKind, []byte, error) {
	data, err := v.conn.Read(ctx)
	if err != nil {
		return "", nil, fmt.Errorf("read gateway: %w", err)
	}
	var env voicev3.MessageEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return "", nil, fmt.Errorf("gateway message: %w", err)
	}
	return env.Kind, data, nil
}

func (v *conversation) send(ctx context.Context, msg any) error {
	data, err := json.Marshal(msg)
	if err != nil {
		return err
	}
	return v.conn.Write(ctx, data)
}

func (v *conversation) close() {
	if v.conn != nil {
		_ = v.conn.Close()
		v.conn = nil
	}
}

// prepare fetches s's discovery manifest and its first tool group's instructions and tools.
func (v *conversation) prepare(ctx context.Context, s Server) (*service, error) {
	base, err := url.Parse(s.URL)
	if err != nil {
		return nil, err
	}
	var settings gomode.Settings
	if err := v.c.get(ctx, base.JoinPath("/.well-known/gomode.json").String(), &settings); err != nil {
		return nil, err
	}
	if err := settings.Validate(); err != nil {
		return nil, err
	}
	if len(settings.WebShell.ToolGroups) == 0 {
		return nil, errors.New("discovery declares no tool group")
	}
	group := settings.WebShell.ToolGroups[0]
	endpoint, err := base.Parse(group.Endpoint)
	if err != nil {
		return nil, err
	}
	svc := &service{Server: s, endpoint: endpoint.String(), protocolVersion: group.ProtocolVersion}
	var discover mcp.ServerDiscoverResult
	if err := v.call(ctx, svc, mcp.MethodServerDiscover, "", map[string]any{}, &discover); err != nil {
		return nil, err
	}
	svc.instructions = discover.Instructions
	schemas := map[string]jsontext.Value{}
	for cursor := ""; ; {
		params := map[string]any{}
		if cursor != "" {
			params["cursor"] = cursor
		}
		var list mcp.ToolsListResult
		if err := v.call(ctx, svc, mcp.MethodToolsList, "", params, &list); err != nil {
			return nil, err
		}
		for _, tool := range list.Tools {
			schema, err := json.Marshal(tool.InputSchema)
			if err != nil {
				return nil, err
			}
			schemas[tool.Name] = schema
		}
		svc.tools = append(svc.tools, list.Tools...)
		if cursor = list.NextCursor; cursor == "" {
			break
		}
	}
	if svc.validator, err = newValidator(schemas); err != nil {
		return nil, err
	}
	return svc, nil
}

// callTool calls the MCP tool name and returns what Android passes to the model: the structured
// content, else the first text block that is not for the user alone as {"error": text}, else {}.
func (v *conversation) callTool(ctx context.Context, svc *service, name string, args jsontext.Value) (jsontext.Value, error) {
	var result toolsCallResult
	if err := v.call(ctx, svc, mcp.MethodToolsCall, name, map[string]any{"name": name, "arguments": args}, &result); err != nil {
		return nil, err
	}
	if len(result.StructuredContent) != 0 && result.StructuredContent.Kind() == '{' {
		return result.StructuredContent, nil
	}
	for i := range result.Content {
		if block := &result.Content[i]; block.Type == mcp.ContentTypeText && !slices.Equal(block.Annotations.Audience, []mcp.Role{mcp.RoleUser}) {
			return errorResult(block.Text), nil
		}
	}
	return jsontext.Value(`{}`), nil
}

// call sends one MCP request to svc, naming the tool in Mcp-Name when there is one, and decodes its result.
func (v *conversation) call(ctx context.Context, svc *service, method mcp.Method, name string, params map[string]any, result any) error {
	params["_meta"] = mcp.RequestMeta{
		ProtocolVersion: svc.protocolVersion,
		ClientInfo:      mcp.Implementation{Name: "voiceeval", Version: "1"},
		Locale:          v.c.Language, Session: v.id,
	}
	encoded, err := json.Marshal(params, json.Deterministic(true))
	if err != nil {
		return err
	}
	body, err := json.Marshal(mcp.JSONRPCRequest{JSONRPC: "2.0", ID: jsontext.Value(`1`), Method: method, Params: encoded})
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, svc.endpoint, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	req.Header.Set("Mcp-Protocol-Version", svc.protocolVersion)
	req.Header.Set("Mcp-Method", string(method))
	if name != "" {
		req.Header.Set("Mcp-Name", name)
	}
	resp, err := v.c.HTTP.Do(req)
	if err != nil {
		return err
	}
	defer func() { _ = resp.Body.Close() }()
	var rpc rpcResponse
	if err := json.UnmarshalRead(resp.Body, &rpc); err != nil {
		return fmt.Errorf("%s: status %d: %w", method, resp.StatusCode, err)
	}
	if rpc.Error != nil {
		return fmt.Errorf("%s: %s", method, rpc.Error.Message)
	}
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("%s: status %d", method, resp.StatusCode)
	}
	return json.Unmarshal(rpc.Result, result)
}

// declarations returns the tools a new gateway session declares: the catalog tools then the native tools in
// Discover on demand, the native tools then the active server's MCP tools in Declare all. switch_server
// needs another server. As on Android, an MCP tool with readOnlyHint, or query_service_tool, which calls only
// those, is declared readOnly and async; every other tool stays sync and may have side effects.
func (v *conversation) declarations() []voicev3.ToolDeclaration {
	var out []voicev3.ToolDeclaration
	if v.c.ServerTools == voicetest.ServerToolsDiscover {
		out = slices.Clone(catalogTools)
	}
	if len(v.services) > 1 {
		out = append(out, hangUp, mute, v.switchServer())
	} else {
		out = append(out, hangUp, mute)
	}
	if v.c.ServerTools == voicetest.ServerToolsDeclare {
		for _, tool := range v.active().tools {
			d := voicev3.ToolDeclaration{Name: tool.Name, Description: tool.Description, Parameters: objectSchema(tool.InputSchema)}
			if tool.Annotations != nil && tool.Annotations.ReadOnlyHint {
				d.ReadOnly = true
				d.Async = true
			}
			out = append(out, d)
		}
	}
	return out
}

// execute answers one tool call as DeviceVoiceSession does, or returns hangUp when the model ended the
// conversation, which Android does before it answers.
func (v *conversation) execute(ctx context.Context, call *voicev3.ToolCall) (result jsontext.Value, hangUp bool) {
	// Android answers the native tools by name, declared or not.
	if slices.Contains([]string{hangUpTool, muteTool, switchServerTool}, call.Name) {
		if call.Name == hangUpTool {
			return nil, true
		}
		var args map[string]jsontext.Value
		if json.Unmarshal(call.Args, &args) != nil || args == nil {
			return errorResult("Native voice tool arguments must be a JSON object"), false
		}
		return v.native(call.Name, args), false
	}
	args := call.Args
	if args.Kind() != '{' {
		args = jsontext.Value(`{}`)
	}
	if v.c.ServerTools == voicetest.ServerToolsDeclare {
		return v.direct(ctx, call.Name, args), false
	}
	return v.catalog(ctx, call.Name, args), false
}

// native answers mute and switch_server.
func (v *conversation) native(name string, args map[string]jsontext.Value) jsontext.Value {
	if name == muteTool {
		// A text client has no microphone to mute.
		if len(args) != 0 {
			return errorResult("mute takes no arguments")
		}
		return jsontext.Value(`{}`)
	}
	accepted := []string{"server_id"}
	if v.c.ServerTools == voicetest.ServerToolsDeclare {
		accepted = append(accepted, "handoff")
	}
	var id string
	raw := args["server_id"]
	valid := raw.Kind() == '"' && json.Unmarshal(raw, &id) == nil && strings.TrimSpace(id) != ""
	for key := range args {
		valid = valid && slices.Contains(accepted, key)
	}
	if !valid {
		return errorResult("Provide a server_id from the context")
	}
	var handoff string
	if raw, ok := args["handoff"]; ok && (raw.Kind() != '"' || json.Unmarshal(raw, &handoff) != nil || len(utf16.Encode([]rune(handoff))) > handoffMaxChars) {
		return errorResult(fmt.Sprintf("handoff must be text of at most %d characters", handoffMaxChars))
	}
	if !slices.ContainsFunc(v.services, func(s *service) bool { return s.ID == id }) {
		return errorResult("Unknown server ID: " + id + ". Use a server ID from the context.")
	}
	v.activeID = id
	v.handoff = strings.TrimSpace(handoff)
	return mustMarshal(map[string]string{"server_id": id})
}

// direct calls a declared server tool in Declare all with the model's arguments as is.
func (v *conversation) direct(ctx context.Context, name string, args jsontext.Value) jsontext.Value {
	declared := v.declared
	if !slices.ContainsFunc(declared.tools, func(t mcp.ToolDescriptor) bool { return t.Name == name }) {
		return errorResult("Unknown catalog tool")
	}
	if declared.ID != v.activeID {
		return errorResult("Active server changed. Its tools load after this turn.")
	}
	if msg := declared.validator.validate(name, args); msg != "" {
		return errorResult(msg)
	}
	result, err := v.callTool(ctx, declared, name, args)
	if err != nil {
		return errorResult(err.Error())
	}
	return result
}

// catalog calls a catalog tool in Discover on demand and wraps what the active server returned.
func (v *conversation) catalog(ctx context.Context, name string, args jsontext.Value) jsontext.Value {
	if !slices.ContainsFunc(catalogTools, func(t voicev3.ToolDeclaration) bool { return t.Name == name }) {
		return errorResult("Unknown catalog tool")
	}
	if msg := v.catalogValidator.validate(name, args); msg != "" {
		return errorResult(msg)
	}
	var target catalogArgs
	if err := json.Unmarshal(args, &target); err != nil {
		return errorResult(err.Error())
	}
	active := v.active()
	if target.ServerID != nil && *target.ServerID != active.ID {
		return errorResult("Server is not active. Use the active server from context.")
	}
	// Scenario services advertise no resources.
	if name == readResourceTool {
		return errorResult("Resources are unavailable for this server.")
	}
	var result jsontext.Value
	switch {
	case name == discoverTool:
		tools := make([]discoveredTool, 0, len(active.tools))
		for i := range active.tools {
			tools = append(tools, discoveredTool{ToolDescriptor: active.tools[i], CallWith: catalogDispatcher(&active.tools[i])})
		}
		result = mustMarshal(&discovery{Instructions: active.instructions, MCPTools: tools})
	case name == queryTool && !slices.ContainsFunc(active.tools, func(t mcp.ToolDescriptor) bool {
		return t.Name == target.Tool && catalogDispatcher(&t) == queryTool
	}):
		result = errorResult(target.Tool + " is not a read-only MCP tool. Call it with " + dispatchTool + ".")
	case name == dispatchTool && target.Kind != "mcp":
		// Scenario services have no hosted page, so no frontend tools.
		result = errorResult("Unknown tool. Use an advertised tool name.")
	default:
		if msg := active.validator.validate(target.Tool, target.Arguments); msg != "" {
			result = errorResult(msg)
		} else if out, err := v.callTool(ctx, active, target.Tool, target.Arguments); err != nil {
			result = errorResult(err.Error())
		} else {
			result = out
		}
	}
	return mustMarshal(&catalogResult{ServerID: active.ID, URL: active.URL, Result: result})
}

// switchServer is switch_server over the saved servers. Its server_id enum lists every saved server, the
// active one included, as Android's does. In Declare all, the new server's session does not see this one,
// so the model passes what it needs in handoff.
func (v *conversation) switchServer() voicev3.ToolDeclaration {
	ids := make([]string, 0, len(v.services))
	for _, s := range v.services {
		ids = append(ids, s.ID)
	}
	if v.c.ServerTools == voicetest.ServerToolsDiscover {
		return voicev3.ToolDeclaration{
			Name:        switchServerTool,
			Description: switchHint + "The conversation continues with only the new server's context and tools.",
			Parameters:  jsontext.Value(fmt.Sprintf(`{"type":"object","properties":{"server_id":{"type":"string","enum":%s}},"required":["server_id"],"additionalProperties":false}`, mustMarshal(ids))),
		}
	}
	return voicev3.ToolDeclaration{
		Name: switchServerTool,
		Description: switchHint + "The switch starts a new session with only the new server's context and tools; it does not " +
			"see this conversation. Put what it needs in handoff: the user's request, names, IDs, and decisions.",
		Parameters: jsontext.Value(fmt.Sprintf(`{"type":"object","properties":{"server_id":{"type":"string","enum":%s},"handoff":{"type":"string","maxLength":%d}},"required":["server_id"],"additionalProperties":false}`, mustMarshal(ids), handoffMaxChars)),
	}
}

// textConn is a [Conn] over a WebSocket on the gateway's text route.
type textConn struct{ c *websocket.Conn }

// Read returns the next frame, which the gateway always sends as text.
func (t *textConn) Read(ctx context.Context) ([]byte, error) {
	kind, data, err := t.c.Read(ctx)
	if err != nil {
		return nil, err
	}
	if kind != websocket.MessageText {
		return nil, fmt.Errorf("gateway sent a %s frame, want text", kind)
	}
	return data, nil
}

func (t *textConn) Write(ctx context.Context, msg []byte) error {
	return t.c.Write(ctx, websocket.MessageText, msg)
}

func (t *textConn) Close() error { return t.c.Close(websocket.StatusNormalClosure, "") }

// toolsCallResult is the part of a tools/call result Android reads. StructuredContent keeps the
// server's bytes, which the model receives as is.
type toolsCallResult struct {
	Content           []mcp.ContentBlock `json:"content"`
	StructuredContent jsontext.Value     `json:"structuredContent"`
}

// rpcResponse is a JSON-RPC response whose result is decoded once its error is checked.
type rpcResponse struct {
	Result jsontext.Value    `json:"result"`
	Error  *mcp.JSONRPCError `json:"error"`
}
