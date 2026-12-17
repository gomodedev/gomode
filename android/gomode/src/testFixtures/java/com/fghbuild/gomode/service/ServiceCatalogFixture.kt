// Routes catalog tool calls to the server each call names, for catalog routing tests.
package com.fghbuild.gomode.service

import com.fghbuild.gomode.voice.McpToolResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

// Routing tests make the server their call names active, as a switch to it would. [query] is a gateway
// session's catalog, with query_service_tool.
internal suspend fun ServiceCatalog.execute(
    name: String,
    args: JsonObject,
    sessionID: String? = null,
    locale: String? = null,
    query: Boolean = true,
    isCurrent: () -> Boolean,
): McpToolResult? {
    val id = args["server_id"]?.jsonPrimitive?.content
    val active = state.value.keys.firstOrNull { it.serviceID == id } ?: state.value.keys.first()
    return execute(name, args, active, sessionID, locale, null, query, isCurrent)
}
