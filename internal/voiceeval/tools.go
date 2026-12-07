// Declares the native and catalog voice tools as Android does and answers the model's calls to them.

package voiceeval

import (
	"encoding/json/jsontext"
	"encoding/json/v2"

	"github.com/gomodedev/gomode/mcp"
	voicev2 "github.com/gomodedev/gomode/voicegateway/api/v2"
)

// Tool names and descriptions are NativeVoiceTools.kt's and ServiceCatalogTools.kt's.
const (
	hangUpTool       = "hang_up"
	muteTool         = "mute"
	switchServerTool = "switch_server"
	discoverTool     = "discover_service"
	dispatchTool     = "dispatch_service_tool"
	readResourceTool = "read_service_resource"
	// handoffMaxChars bounds switch_server's handoff in UTF-16 code units, as Kotlin counts.
	handoffMaxChars = 2000
	serverIDHint    = "Omit server_id, or pass the active server's ID to fail if the active server changed."
	switchHint      = "Switch the active Go Mode server when the user asks. Pass the server ID shown in brackets after its name " +
		"in the context. Ask which server if the name is ambiguous. "
)

var (
	hangUp = voicev2.ToolDeclaration{
		Name:        hangUpTool,
		Description: "End the current voice conversation immediately when the user asks to hang up, end the call, or stop voice mode.",
		Parameters:  jsontext.Value(`{"type":"object"}`),
	}
	mute = voicev2.ToolDeclaration{
		Name: muteTool,
		Description: "Mute the microphone during your reply and ignore the user's next spoken turn. " +
			"Call it when asked to mute, then answer the rest of the request in your current reply.",
		Parameters: jsontext.Value(`{"type":"object","additionalProperties":false}`),
	}
)

// catalogTools reach the active server in Discover on demand.
var catalogTools = []voicev2.ToolDeclaration{
	{
		Name: discoverTool,
		Description: "Discover the active server's instructions, original MCP and frontend tool schemas, resources " +
			"and current items. Use the original tool name and kind. " + serverIDHint,
		Parameters: jsontext.Value(`{"type":"object","properties":{"server_id":{"type":"string","minLength":1}},"additionalProperties":false}`),
	},
	{
		Name: dispatchTool,
		Description: "Call a tool on the active server. kind distinguishes mcp from frontend even when names match. " +
			"Discover the server first. Match the original schema. " + serverIDHint,
		Parameters: jsontext.Value(`{"type":"object","properties":{"server_id":{"type":"string","minLength":1},` +
			`"kind":{"type":"string","enum":["frontend","mcp"]},"tool":{"type":"string","minLength":1},"arguments":{"type":"object"}},` +
			`"required":["kind","tool","arguments"],"additionalProperties":false}`),
	},
	{
		Name:        readResourceTool,
		Description: "Read additional detail from the active server using a resource URI discovered on it. " + serverIDHint,
		Parameters: jsontext.Value(`{"type":"object","properties":{"server_id":{"type":"string","minLength":1},` +
			`"uri":{"type":"string","minLength":1,"maxLength":4096}},"required":["uri"],"additionalProperties":false}`),
	},
}

// catalogResult is what a catalog tool returns, in Android's member order: the model reads these bytes.
type catalogResult struct {
	ServerID string         `json:"server_id"`
	URL      string         `json:"url"`
	Result   jsontext.Value `json:"result"`
}

// catalogArgs are the arguments of the catalog tools; dispatch_service_tool takes them all.
type catalogArgs struct {
	ServerID  *string        `json:"server_id"`
	Kind      string         `json:"kind"`
	Tool      string         `json:"tool"`
	Arguments jsontext.Value `json:"arguments"`
}

// switchArgs is the handoff of switch_server's arguments.
type switchArgs struct {
	Handoff string `json:"handoff"`
}

// discovery is discover_service's result for a server without context, frontend tools, or resources.
type discovery struct {
	Instructions      string               `json:"instructions"`
	Context           string               `json:"context"`
	MCPTools          []mcp.ToolDescriptor `json:"mcp_tools"`
	FrontendTools     []struct{}           `json:"frontend_tools"`
	Resources         []struct{}           `json:"resources"`
	ResourceTemplates []struct{}           `json:"resource_templates"`
}

// objectSchema is schema, or an empty object schema when it is absent or empty, as Android declares it.
func objectSchema(schema any) jsontext.Value {
	data, err := json.Marshal(schema)
	if err != nil || string(data) == "null" || string(data) == "{}" {
		return jsontext.Value(`{"type":"object"}`)
	}
	return data
}
