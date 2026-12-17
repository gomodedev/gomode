// Origin-scoped frontend declarations and conversation-bound asynchronous WebView tool dispatch.
//
// Native owns each invocation identifier and its deadline, then checks page, identity,
// registration, and call authority before settling the request once. New invocations and
// cancellations carry the invoking conversation's openai/session ID. Both sides retire pending work
// on cancellation, expiry, call or transport replacement, preparation invalidation, and disposal.
// Late, duplicate, old-page, subframe, and foreign-origin completions cannot settle a new
// invocation.
//
// Discarding the page retires its registration but keeps its declarations, marked as needing a page:
// the model still sees them, and a call must rebuild the page before it dispatches. A new page keeps them
// until its registration replaces them; every other clear drops them.
package com.fghbuild.gomode.ui.web

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.core.net.toUri
import com.fghbuild.gomode.voice.nativeVoiceToolNames
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.UUID
import kotlin.coroutines.resume

/**
 * A frontend tool's declaration from the bridge-3 readiness message. It has no readOnly or async hint:
 * the gateway may cancel an async call and the model may repeat it, so frontend tools always run sync.
 */
@Serializable
internal data class FrontendToolDeclaration(
    val name: String,
    val description: String,
    val parameters: JsonElement?,
)

// The deadline of one frontend tool invocation, from its dispatch to a live page.
internal const val FRONTEND_TOOL_TIMEOUT_MS = 5_000L

// The deadline of a frontend tool invocation whose discarded page must load first: on a slow network, a page
// load takes seconds even from the HTTP cache, then the page signs in and its server's MCP session reconnects.
internal const val FRONTEND_REBUILD_TIMEOUT_MS = 15_000L

internal class FrontendVoiceTools(
    private val canDispatch: () -> Boolean = { true },
) {
    private data class Invocation(
        val continuation: CancellableContinuation<JsonObject>,
        val view: WebView,
        val generation: Long,
        val binding: JsonObject,
        val sessionID: String,
        val requiresSessionEcho: Boolean,
        val isCurrent: () -> Boolean,
    )

    private val pending = mutableMapOf<String, Invocation>()
    private var generation = 0L
    private var requiresSessionEcho = false
    private var owner = WeakReference<WebView>(null)
    private var registeredURL: String? = null
    private var binding = JsonObject(emptyMap())
    val revision: Long get() = generation
    val isReady: Boolean get() = canDispatch()

    @Volatile
    var declarations: List<FrontendToolDeclaration> = emptyList()
        private set

    // The declarations outlived their page, which must run again before they dispatch.
    var needsPage = false
        private set

    fun register(
        view: WebView,
        payload: String,
        preparation: JSONObject,
    ) {
        val tools = Json.decodeFromString<List<FrontendToolDeclaration>>(payload)
        require(tools.map { it.name }.distinct().size == tools.size)
        require(tools.none { it.name in nativeVoiceToolNames })
        val next =
            buildJsonObject {
                for (key in listOf("document", "token", "scope")) {
                    val value = preparation.getString(key)
                    require(value.isNotBlank() && value.length <= 128)
                    put(key, value)
                }
            }
        val url = requireNotNull(view.url) { "Frontend document URL is unavailable" }
        val nextRequiresSessionEcho = preparation.opt("voiceSessionVersion") == 1
        // Document identity owns this registration; a same-origin SPA route may
        // change while its initial-context acknowledgement is still pending.
        if (owner.get() === view &&
            ownsOrigin(view) &&
            binding == next &&
            declarations == tools &&
            requiresSessionEcho == nextRequiresSessionEcho
        ) {
            return
        }
        invalidate()
        requiresSessionEcho = nextRequiresSessionEcho
        owner = WeakReference(view)
        registeredURL = url
        binding = next
        declarations = tools
        needsPage = false
    }

    fun clear(view: WebView) {
        if (owner.get() === view) clear()
    }

    fun clear() {
        invalidate()
        owner.clear()
        registeredURL = null
        binding = JsonObject(emptyMap())
        declarations = emptyList()
        needsPage = false
        requiresSessionEcho = false
    }

    // Retires the page's registration. Declarations a discarded page left stay until a new page registers.
    fun retirePage() {
        if (!needsPage) clear()
    }

    fun discard() {
        val retained = declarations
        clear()
        declarations = retained
        needsPage = true
    }

    // Main-thread ownership ensures cancellation and result delivery settle each invocation once.
    fun invalidate() {
        generation++
        val retired = pending.toMap()
        pending.clear()
        retired.forEach { (id, call) ->
            cancelJavascript(id, call)
            if (call.continuation.isActive) call.continuation.resume(error("Hosted identity or page changed."))
        }
    }

    // The WebMessage owner validates trusted origin, main frame, page generation and authentication first.
    fun complete(
        view: WebView,
        payload: String,
    ) {
        val message = runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return
        val id = (message["invocation"] as? JsonPrimitive)?.content ?: return
        val call = pending[id] ?: return
        if (call.view !== view || call.binding.any { (key, value) -> message[key] != value }) return
        val sessionID = message["sessionID"]
        if (sessionID == null && call.requiresSessionEcho) return
        if (sessionID != null &&
            (sessionID !is JsonPrimitive || !sessionID.isString || sessionID.content != call.sessionID)
        ) {
            return
        }
        if (!call.continuation.isActive) return
        pending.remove(id)
        val result =
            if (!current(call)) {
                error("Hosted page changed during voice tool execution.")
            } else {
                message["result"] as? JsonObject ?: error("Frontend voice tool returned an invalid result.")
            }
        call.continuation.resume(result)
    }

    suspend fun execute(
        name: String,
        args: JsonObject,
        sessionID: String,
        isCurrent: () -> Boolean,
    ): JsonObject? =
        withContext(Dispatchers.Main) {
            if (sessionID.isBlank() ||
                sessionID.length > 256
            ) {
                return@withContext error("Voice conversation is unavailable.")
            }
            if (!isCurrent()) return@withContext error("Voice session ended.")
            if (needsPage) return@withContext error("Frontend tool is unavailable until its server's page loads.")
            if (!canDispatch()) return@withContext error("Hosted frontend is not ready.")
            if (declarations.none { it.name == name }) return@withContext null
            val view = owner.get() ?: return@withContext null
            if (!ownsOrigin(view)) return@withContext error("Hosted page origin changed.")
            val id = UUID.randomUUID().toString()
            withTimeoutOrNull(FRONTEND_TOOL_TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    val call =
                        Invocation(continuation, view, generation, binding, sessionID, requiresSessionEcho, isCurrent)
                    pending[id] = call
                    continuation.invokeOnCancellation {
                        // Cancellation may originate off Main; WebView access always returns to its thread.
                        val cancel = { if (pending.remove(id) === call) cancelJavascript(id, call) }
                        if (Looper.myLooper() ==
                            Looper.getMainLooper()
                        ) {
                            cancel()
                        } else {
                            Handler(Looper.getMainLooper()).post { cancel() }
                        }
                    }
                    val request =
                        buildJsonObject {
                            call.binding.forEach { (key, value) -> put(key, value) }
                            put("invocation", id)
                            put("sessionID", sessionID)
                            put("name", name)
                            put("args", args)
                        }
                    if (!continuation.isActive) return@suspendCancellableCoroutine
                    if (!current(call)) {
                        pending.remove(id)
                        continuation.resume(error("Hosted page changed before voice tool execution."))
                        return@suspendCancellableCoroutine
                    }
                    view.evaluateJavascript("window.dispatchGoModeVoiceTool?.($request)", null)
                }
            } ?: error("Frontend voice tool timed out.")
        }

    private fun current(call: Invocation): Boolean =
        call.isCurrent() &&
            canDispatch() &&
            owner.get() === call.view &&
            generation == call.generation &&
            ownsOrigin(call.view)

    private fun cancelJavascript(
        id: String,
        call: Invocation,
    ) {
        if (owner.get() !== call.view || !ownsOrigin(call.view)) return
        val request =
            buildJsonObject {
                call.binding.forEach { (key, value) -> put(key, value) }
                put("invocation", id)
                put("sessionID", call.sessionID)
            }
        call.view.evaluateJavascript("window.cancelGoModeVoiceTool?.($request)", null)
    }

    private fun ownsOrigin(view: WebView): Boolean =
        view.url?.let { url -> registeredURL?.let { isTrustedPermissionOrigin(url.toUri(), it) } } == true

    private fun error(message: String) = buildJsonObject { put("error", message) }
}
