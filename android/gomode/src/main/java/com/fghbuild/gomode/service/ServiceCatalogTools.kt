// Stable shell tools discover and dispatch the active service's tools without changing model declarations.
//
// The declarations stay fixed for a session because realtime providers declare tools at setup. Calls
// target the active server. An optional server_id must name it, so a call prepared before a switch is
// rejected instead of reaching the newly active service. discover_service returns original MCP and
// frontend schemas, scoped server instructions, and resource descriptors; each MCP tool also names in
// call_with the dispatcher that calls it. dispatch_service_tool names an original tool name and explicit
// mcp or frontend kind, refreshes MCP metadata on demand, and validates arguments against the owning
// schema before execution. It is sync: the model's reply waits for its result. query_service_tool
// dispatches only an MCP tool whose annotations set readOnlyHint, and rejects any other toward
// dispatch_service_tool. Its own readOnlyHint makes voiceToolDeclarations declare it readOnly and
// async, so the reply goes on while the call runs and tool.cancel can stop it, as for a read-only MCP
// tool declared directly in Declare all. Only gateway sessions declare query_service_tool and see
// call_with: the local model runs every tool call before it replies, so it has dispatch_service_tool
// alone. Requests pin the participant's
// credentials and preparation generation; frontend calls also pin the owning page revision. Changed
// identities, removed services, and replaced pages reject pending results, and unavailable targets
// never fall through to another participant or tool kind. read_service_resource returns the actual
// contents, not a private context envelope.
package com.fghbuild.gomode.service

import com.fghbuild.gomode.voice.ToolCallValidator
import com.fghbuild.mcp.sdk.v1.ToolAnnotations
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val SERVER_ID_HINT =
    "Omit server_id, or pass the active server's ID to fail if the active server changed."

internal const val DISCOVER_TOOL = "discover_service"
internal const val DISPATCH_TOOL = "dispatch_service_tool"
internal const val QUERY_TOOL = "query_service_tool"
internal const val READ_RESOURCE_TOOL = "read_service_resource"

/** The catalog tool that calls MCP tool [tool]: [QUERY_TOOL] when it is read-only, else [DISPATCH_TOOL]. */
internal fun catalogDispatcher(tool: ToolDescriptor): String =
    if (tool.annotations?.readOnlyHint == true) QUERY_TOOL else DISPATCH_TOOL

/**
 * The tool that a model's call of [name] with [args] runs: the service's own tool for a catalog dispatcher,
 * else [name]. The arguments are not validated yet, so a dispatcher without a tool name keeps its own.
 */
internal fun calledToolName(
    name: String,
    args: JsonElement?,
): String {
    if (name != DISPATCH_TOOL && name != QUERY_TOOL) return name
    val tool = (args as? JsonObject)?.get("tool") as? JsonPrimitive
    return tool?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: name
}

/**
 * The catalog tools of a model session. [query] adds [QUERY_TOOL] and the call_with guidance that
 * names it, for gateway sessions only.
 */
internal fun serviceCatalogTools(query: Boolean): List<ToolDescriptor> {
    val discoverHint = if (query) " Each MCP tool's call_with names the tool to call it with." else ""
    val dispatchHint = if (query) " Call an MCP tool whose call_with is $QUERY_TOOL with $QUERY_TOOL instead." else ""
    val discover =
        ToolDescriptor(
            name = DISCOVER_TOOL,
            description =
                "Discover the active server's instructions, original MCP and frontend tool schemas, resources " +
                    "and current items. Use the original tool name and kind.$discoverHint $SERVER_ID_HINT",
            inputSchema =
                Json.parseToJsonElement(
                    """
                    {"type":"object","properties":{"server_id":{"type":"string","minLength":1}},
                      "additionalProperties":false}
                    """.trimIndent(),
                ),
        )
    val dispatch =
        ToolDescriptor(
            name = DISPATCH_TOOL,
            description =
                "Call a tool on the active server and wait for its result. kind distinguishes mcp from frontend " +
                    "even when names match. Discover the server first. Match the original schema.$dispatchHint " +
                    SERVER_ID_HINT,
            inputSchema =
                Json.parseToJsonElement(
                    """
                    {"type":"object","properties":{
                      "server_id":{"type":"string","minLength":1},
                      "kind":{"type":"string","enum":["frontend","mcp"]},
                      "tool":{"type":"string","minLength":1},"arguments":{"type":"object"}},
                      "required":["kind","tool","arguments"],"additionalProperties":false}
                    """.trimIndent(),
                ),
        )
    val queryTool =
        ToolDescriptor(
            name = QUERY_TOOL,
            description =
                "Run a read-only MCP tool on the active server in the background: only one whose call_with is " +
                    "$QUERY_TOOL. Say you are checking; answer when its result arrives. Discover the server " +
                    "first. Match the original schema. $SERVER_ID_HINT",
            inputSchema =
                Json.parseToJsonElement(
                    """
                    {"type":"object","properties":{
                      "server_id":{"type":"string","minLength":1},
                      "tool":{"type":"string","minLength":1},"arguments":{"type":"object"}},
                      "required":["tool","arguments"],"additionalProperties":false}
                    """.trimIndent(),
                ),
            annotations = ToolAnnotations(readOnlyHint = true),
        )
    val readResource =
        ToolDescriptor(
            name = READ_RESOURCE_TOOL,
            description =
                "Read additional detail from the active server using a resource URI discovered on it. $SERVER_ID_HINT",
            inputSchema =
                Json.parseToJsonElement(
                    """
                    {"type":"object","properties":{"server_id":{"type":"string","minLength":1},
                      "uri":{"type":"string","minLength":1,"maxLength":4096}},
                      "required":["uri"],"additionalProperties":false}
                    """.trimIndent(),
                ),
        )
    return if (query) listOf(discover, dispatch, queryTool, readResource) else listOf(discover, dispatch, readResource)
}

// Every catalog tool, for routing and argument validation; a session's declaration selects among them.
private val allCatalogTools = serviceCatalogTools(query = true)
internal val serviceCatalogToolNames = allCatalogTools.map { it.name }.toSet()
internal val catalogValidator = ToolCallValidator(allCatalogTools)
