// Native voice tool declarations and dispatch for call control, saved server selection, and phone notifications.
//
// switch_server and the native picker change the visible page and the server the model can use
// while preserving one transport, Telecom call, audio owner, transcript, and foreground notification.
// The model finds server IDs in the context, which names the active server and up to ten others
// (VoiceConversation's activeSection), and in switch_server's server_id enum, which holds every
// saved ID, so a server the context cuts stays selectable by ID. The enum keeps the
// active server's ID: in Discover on demand the declaration outlives a switch, so the server just
// left must stay selectable. Only the active server's context and tools reach the model, including
// a server without a voice gateway. A switch the model did not request reaches it as a
// notification. Focus and participant context wait for pending tool results and model turn
// completion; an idle turn can complete without speech, while playback blocks context delivery
// until speech ends. Shared voice state reaches every retained page, and native notifications are
// suppressed for every participant while shared voice is active.
//
// Each model session declares the enum from the servers saved when it starts. Neither the gateway
// protocol nor the local engines can change declarations within a session, so native settings do
// not add or delete a service during voice (ServicesSetting). A rename keeps the ID and reaches the
// model as a context update.
//
// In ServerTools.DECLARE mode a switch starts a new model session that does not see this one, so
// switch_server also takes an optional handoff: the context the model chooses to carry to the new
// server. VoiceConversation holds it for that server's session; nothing else from the previous
// session reaches it.
//
// read_notifications and dismiss_notification (NotificationTools.kt) read the selected apps' notifications and
// dismiss one when the user asks.
//
// The nativeVoiceToolNames are reserved: hosted MCP and frontend tools must use other names. Go Mode may
// reserve a new native tool name at any time; rejecting a host tool or frontend registration that uses it is
// not a breaking change under the root AGENTS.md versioning rule and needs no new version.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val HANG_UP_TOOL_NAME = "hang_up"
internal const val MUTE_TOOL_NAME = "mute"
internal const val SWITCH_SERVER_TOOL_NAME = "switch_server"

private val hangUpTool =
    ToolDescriptor(
        name = HANG_UP_TOOL_NAME,
        description =
            "End the current voice conversation immediately when the user asks to hang up, " +
                "end the call, or stop voice mode.",
        inputSchema = buildJsonObject { put("type", "object") },
    )

private val muteTool =
    ToolDescriptor(
        name = MUTE_TOOL_NAME,
        description =
            "Mute the microphone during your reply and ignore the user's next spoken turn. " +
                "Call it when asked to mute, then answer the rest of the request in your current reply.",
        inputSchema =
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
            },
    )

internal val nativeVoiceToolNames =
    setOf(
        DISMISS_NOTIFICATION_TOOL_NAME,
        HANG_UP_TOOL_NAME,
        MUTE_TOOL_NAME,
        READ_NOTIFICATIONS_TOOL_NAME,
        SWITCH_SERVER_TOOL_NAME,
    )

internal const val HANDOFF_MAX_CHARS = 2_000

private const val SWITCH_HINT =
    "Switch the active Go Mode server when the user asks. Pass the server ID shown in brackets after its name " +
        "in the context. Ask which server if the name is ambiguous. "

// switch_server for [services]; in DECLARE mode the new server's session does not see this one, so
// the model passes what it needs in handoff.
private fun switchServerTool(
    serverTools: ServerTools,
    services: List<ServiceInstance>,
): ToolDescriptor {
    val declare = serverTools == ServerTools.DECLARE
    return ToolDescriptor(
        name = SWITCH_SERVER_TOOL_NAME,
        description =
            SWITCH_HINT +
                if (declare) {
                    "The switch starts a new session with only the new server's context and tools; it does not " +
                        "see this conversation. Put what it needs in handoff: the user's request, names, IDs, " +
                        "and decisions."
                } else {
                    "The conversation continues with only the new server's context and tools."
                },
        inputSchema =
            buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "server_id",
                            buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray { services.forEach { add(JsonPrimitive(it.id)) } })
                            },
                        )
                        if (declare) {
                            put(
                                "handoff",
                                buildJsonObject {
                                    put("type", "string")
                                    put("maxLength", HANDOFF_MAX_CHARS)
                                },
                            )
                        }
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("server_id")) })
                put("additionalProperties", false)
            },
    )
}

/**
 * The native tools of a model session. [settings] are the conversation's, whose language model and
 * server tools mode hold for its lifetime; [services] are the servers saved when the session starts.
 * [readNotifications] says whether the notification store captures when the session starts, with
 * notification access granted and an app selected; without both the notification tools could only answer
 * that Go Mode reads none, so neither is declared.
 */
internal fun nativeVoiceTools(
    settings: SettingsState,
    services: List<ServiceInstance>,
    readNotifications: Boolean,
): List<ToolDescriptor> =
    buildList {
        add(hangUpTool)
        add(muteTool)
        if (services.size >= 2) add(switchServerTool(settings.serverTools, services))
        if (readNotifications) {
            add(readNotificationsTool)
            add(dismissNotificationTool)
        }
    }

internal suspend fun executeNativeVoiceTool(
    name: String,
    args: JsonElement?,
    settingsRepository: SettingsRepository,
    notifications: ConversationNotifications,
    conversationID: String,
    switchServer: suspend (id: String, handoff: String?) -> Unit,
    onMute: () -> Unit,
    onDisconnect: () -> Unit,
): JsonObject? {
    if (name !in nativeVoiceToolNames) return null
    if (name == HANG_UP_TOOL_NAME) {
        onDisconnect()
        return JsonObject(emptyMap())
    }
    require(args is JsonObject) { "Native voice tool arguments must be a JSON object" }
    if (name == MUTE_TOOL_NAME) {
        require(args.isEmpty()) { "mute takes no arguments" }
        onMute()
        return JsonObject(emptyMap())
    }
    if (name == READ_NOTIFICATIONS_TOOL_NAME) {
        require(args.isEmpty()) { "read_notifications takes no arguments" }
        return notifications.read(conversationID, System.currentTimeMillis())
    }
    if (name == DISMISS_NOTIFICATION_TOOL_NAME) {
        val id = (args["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        require(args.keys == setOf("id") && !id.isNullOrBlank()) { "Provide an id from read_notifications" }
        return notifications.dismiss(conversationID, id)
    }
    val settings = settingsRepository.settings.value
    requireLoadedVoiceSettings(settings)
    val id = (args["server_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val accepted =
        if (settings.serverTools == ServerTools.DECLARE) {
            setOf("server_id", "handoff")
        } else {
            setOf("server_id")
        }
    require(accepted.containsAll(args.keys) && !id.isNullOrBlank()) { "Provide a server_id from the context" }
    val handoff = args["handoff"]?.let { (it as? JsonPrimitive)?.takeIf { it.isString }?.content }
    require(args["handoff"] == null || (handoff != null && handoff.length <= HANDOFF_MAX_CHARS)) {
        "handoff must be text of at most $HANDOFF_MAX_CHARS characters"
    }
    // Models do not always honor the declared enum.
    require(settings.services.any { it.id == id }) { "Unknown server ID: $id. Use a server ID from the context." }
    switchServer(id, handoff?.trim()?.takeIf { it.isNotEmpty() })
    return buildJsonObject { put("server_id", id) }
}
