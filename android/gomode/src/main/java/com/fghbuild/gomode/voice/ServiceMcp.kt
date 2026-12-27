// Prepares a service's MCP tools independently of its voice gateway configuration.
//
// The shell uses the first webShell.toolGroups entry and registers every tool it lists.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.sdk.v1.ClientExtensions
import com.fghbuild.gomode.sdk.v1.Settings
import com.fghbuild.gomode.service.resolveServiceURL
import com.fghbuild.mcp.sdk.v1.Capabilities
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal data class ServiceMcp(
    val client: McpClient,
    val instructions: String,
    val capabilities: Capabilities,
    val tools: List<ToolDescriptor>,
    val authorization: ServiceMcpAuthorization,
)

// Retained across catalog preparation so a conversation checks the authority it actually admitted.
internal class ServiceMcpAuthorization(
    val endpointURL: String,
    private val credentials: VoiceMcpCredentials,
) {
    fun isCurrent(): Boolean = credentials.isCurrent()
}

internal suspend fun prepareServiceMcp(
    serviceURL: String,
    settings: Settings,
    bearerTokenFor: (String) -> String?,
    glassesExtensions: () -> ClientExtensions?,
    sessionID: String? = null,
): ServiceMcp {
    // TODO: Share progressive skill activation with voice setup. Load names and descriptions
    // from the manifest and fetch SKILL.md from skillUrl when supplied (SkillFrontmatter in dto.go).
    // Match activation hints such as location on-device and keep considered locations and activation
    // state local. On activation, read server instructions and intersect tools/list with the
    // gomode.mcpServers[].tools allowlist. Cap active skills, unregister tools when their skill
    // stops matching, and resolve duplicate tool names deterministically. Keep a single tool group
    // working without additional configuration. Expose active skills and tools in native voice state
    // and verify activation, deactivation, and tool-name collisions with multi-skill fixtures.
    val group =
        settings.webShell.toolGroups
            .firstOrNull()
            ?: throw VoiceSetupException(userText(R.string.voice_setup_no_tools))
    val endpoint = resolveServiceURL(serviceURL, group.endpoint)
    if (group.authRequired && cookieFor(endpoint).isNullOrBlank() && bearerTokenFor(endpoint).isNullOrBlank()) {
        throw VoiceSetupException(userText(R.string.voice_setup_sign_in))
    }
    val credentials =
        VoiceMcpCredentials(
            cookieFor(endpoint),
            bearerTokenFor(endpoint),
            { cookieFor(endpoint) },
            { bearerTokenFor(endpoint) },
        )
    val client =
        McpClient(
            endpoint,
            group.protocolVersion,
            credentials::cookieForRequest,
            glasses = glassesExtensions,
            bearerTokenProvider = credentials::bearerForRequest,
        )
    // Stateless requests: one round trip instead of two, which a cold car dial on cellular pays in full.
    val (discovery, tools) =
        coroutineScope {
            val discovery = async { client.serverDiscover(sessionID) }
            val tools = async { client.listTools(sessionID) }
            discovery.await() to tools.await()
        }
    require(tools.none { it.name in nativeVoiceToolNames }) {
        "MCP tool conflicts with a reserved native voice tool."
    }
    return ServiceMcp(
        client,
        discovery.instructions.orEmpty(),
        discovery.capabilities,
        tools,
        ServiceMcpAuthorization(endpoint, credentials),
    )
}
