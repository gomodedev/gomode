// Owns retained-service discovery, background alerts, conversation-scoped context streams, and tool routing.
//
// Each retained entry owns its MCP discovery, credential snapshot, retry worker, and resource
// monitor. Sign-in, logout, removal, and failures affect that entry alone. Participants need a
// first MCP tool group and need no voice gateway. Native settings shows each participant's
// readiness and retries a failed connection. Notification IDs stay distinct across services, and
// each notification carries its service's label.
//
// Gateway and local LLM conversations see only the active service: its labeled context, and its
// tools. In DISCOVER mode, catalog tools accept only its server ID, and detailed instructions,
// schemas, and resources are read on demand. In DECLARE mode, a model session declares the active
// server's MCP and frontend tools by name; those calls fail once another server is active, and the
// conversation restarts the model session with the new server's tools. Another service's context or
// tools never reach the model until the user switches to it.
// Hidden participants keep monitoring, so a switch has current context and their alerts still
// reach shared voice. A participant whose page was discarded with a settled cookie identity stays
// ready without reconnecting, and its declarations list the frontend tools the page left; a
// bearer-only one is not loaded until a new page signs in. A call to one of those frontend tools
// rebuilds the page, waits until the new page registers its tools, then dispatches, all within the
// invocation's deadline; a frozen hidden page is discarded first and rebuilt the same way. The MCP
// session survives a rebuilt page that confirms the same cookie identity, since its requests carry
// the same cookies and no bearer; an account change, a bearer, a revocation, or changed cookies
// reconnect it. A tool the rebuilt page no longer declares answers unavailable.
package com.fghbuild.gomode.service

import android.util.Log
import androidx.annotation.StringRes
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.describeError
import com.fghbuild.gomode.errors.describeServiceFailure
import com.fghbuild.gomode.sdk.v1.ClientExtensions
import com.fghbuild.gomode.ui.ServiceBootstrapState
import com.fghbuild.gomode.ui.web.FRONTEND_REBUILD_TIMEOUT_MS
import com.fghbuild.gomode.ui.web.FrontendVoiceTools
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.voice.McpToolResult
import com.fghbuild.gomode.voice.ServiceMcp
import com.fghbuild.gomode.voice.ServiceMcpAuthorization
import com.fghbuild.gomode.voice.ToolCallValidator
import com.fghbuild.gomode.voice.nativeVoiceToolNames
import com.fghbuild.gomode.voice.prepareServiceMcp
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val TAG = "GoModeCatalog"

/** A service's readiness: [label] names it in Settings, and [modelText] names it to the language model. */
internal enum class ServiceReadiness(
    @param:StringRes val label: Int,
    val modelText: String,
) {
    CONNECTING(R.string.service_readiness_connecting, "Connecting"),

    // Hidden services load their page when selected or when voice starts.
    NOT_LOADED(R.string.service_readiness_not_loaded, "Not loaded yet"),
    READY(R.string.service_readiness_ready, "Ready"),
    RECONNECTING(R.string.service_readiness_reconnecting, "Reconnecting"),
    UNAVAILABLE(R.string.service_readiness_unavailable, "Unavailable"),
    WAITING_FOR_PAGE(R.string.service_readiness_loading_page, "Loading page"),
    WAITING_FOR_SIGN_IN(R.string.service_readiness_sign_in, "Sign in to connect"),
}

internal data class CatalogService(
    val key: ServiceShellKey,
    val label: String,
    val readiness: ServiceReadiness,
    // Null while a monitor reconnects by itself; its reason stays on the monitoring state.
    val error: ErrorDescription?,
    val monitoring: ServiceMonitorState,
)

internal data class CatalogNotification(
    val source: ServiceShellKey,
    // The service's label, which a surface shows beside the alert rather than in its title.
    val label: String,
    val notification: ServiceNotification,
    val identityGeneration: Long,
)

// Activity/Main-thread owner. Each participant has a cancellable discovery worker and resource monitor.
// Selection is absent: shared gateway conversations use this catalog independently of visible-page focus.
// uses paces the retries of failed services; see ServiceRetry.
// glassesExtensions supplies the glasses extensions, display and input, that each participant's MCP requests declare.
internal class ServiceCatalog(
    parentScope: CoroutineScope,
    private val uses: StateFlow<Int>,
    val glassesExtensions: () -> ClientExtensions?,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val members = linkedMapOf<ServiceShellKey, Participant>()
    private var nextIdentityGeneration = 0L
    private var networkAvailable = true
    private val mutableState = MutableStateFlow<Map<ServiceShellKey, CatalogService>>(emptyMap())
    val state = mutableState.asStateFlow()
    private val mutableNotifications = MutableSharedFlow<CatalogNotification>(extraBufferCapacity = 64)
    val notifications = mutableNotifications.asSharedFlow()

    fun reconcile(
        entries: Map<ServiceShellKey, ServiceShellSession>,
        labels: Map<String, String>,
    ) {
        members.keys.filter { it !in entries }.forEach { members.remove(it)?.close() }
        entries.forEach { (key, entry) ->
            val current = members[key]
            val participant =
                if (current == null || current.entry !== entry) {
                    current?.close()
                    Participant(entry).also {
                        members[key] = it
                        it.start()
                    }
                } else {
                    current
                }
            participant.label = labels[key.serviceID].orEmpty().trim().ifEmpty { key.url }
        }
        publish()
    }

    fun retry(key: ServiceShellKey) {
        members[key]?.retry?.let { it.value++ }
    }

    // Retries [key] now if it is waiting out a failure, whose backoff can last minutes.
    fun retryReconnecting(key: ServiceShellKey) {
        if (members[key]?.status == ServiceReadiness.RECONNECTING) retry(key)
    }

    // A route change invalidates idle streams too: TCP may stay open on the abandoned network.
    fun networkChanged(available: Boolean) {
        networkAvailable = available
        members.values.forEach { it.retry.value++ }
    }

    // Return the original prepared authority, not credentials recaptured from a page URL.
    fun authorization(key: ServiceShellKey): ServiceMcpAuthorization? = members[key]?.prepared?.mcp?.authorization

    fun isAuthorizationCurrent(
        key: ServiceShellKey,
        authorization: ServiceMcpAuthorization,
    ): Boolean {
        val entry = members[key]?.entry ?: return false
        val settings = (entry.state.value.bootstrap as? ServiceBootstrapState.Ready)?.settings
        val endpoint =
            settings
                ?.webShell
                ?.toolGroups
                ?.firstOrNull()
                ?.let { resolveServiceURL(key.url, it.endpoint) }
        return authorization.isCurrent() && (settings == null || endpoint == authorization.endpointURL)
    }

    fun isReady(key: ServiceShellKey): Boolean {
        val member = members[key] ?: return false
        return member.prepared?.let(member::current) == true
    }

    fun hasContextResources(key: ServiceShellKey): Boolean {
        val member = members[key] ?: return false
        val prepared = member.prepared ?: return false
        return member.current(prepared) && prepared.mcp?.capabilities?.resources != null
    }

    fun notificationForDelivery(notification: CatalogNotification): CatalogNotification? {
        val member = members[notification.source] ?: return null
        val prepared = member.prepared ?: return null
        if (member.identityGeneration != notification.identityGeneration || !member.current(prepared)) return null
        val service = state.value[notification.source] ?: return null
        val current =
            service.monitoring.activeNotifications
                ?.firstOrNull { it.id == notification.notification.id } ?: return null
        return notification.copy(label = service.label, notification = current)
    }

    fun close() {
        members.values.forEach { it.close() }
        members.clear()
        scope.cancel()
        publish()
    }

    // The active server's labeled context, or null while it is not current or has none. Tool
    // schemas, instructions, and details are discovered on demand.
    fun contextSection(
        active: ServiceShellKey,
        snapshots: Map<ServiceShellKey, ServiceMonitorState>,
    ): String? {
        val entry = state.value[active] ?: return null
        val participant = members[active] ?: return null
        if (participant.prepared?.let(participant::current) != true) return null
        val body = snapshots[active]?.voiceContext.orEmpty()
        return serverSection(entry.label, active.serviceID, body).takeIf { it.isNotEmpty() }
    }

    // The conversation owns one item-only stream per prepared authority. Keep
    // unchanged sources alive when another participant joins or leaves; alerts
    // remain exclusively owned by each participant's background monitor.
    fun monitorVoiceContext(
        scope: CoroutineScope,
        sessionID: String,
    ): StateFlow<Map<ServiceShellKey, ServiceMonitorState>> {
        val snapshots = MutableStateFlow<Map<ServiceShellKey, ServiceMonitorState>>(emptyMap())
        scope.launch {
            val workers = mutableMapOf<ServiceShellKey, Pair<ServiceMcp, Job>>()
            try {
                state
                    .map {
                        members
                            .mapNotNull { (key, participant) ->
                                val prepared = participant.prepared
                                prepared
                                    ?.mcp
                                    ?.takeIf {
                                        participant.current(prepared) && it.capabilities.resources != null
                                    }?.let { key to it }
                            }.toMap()
                    }.distinctUntilChanged()
                    .collect { participants ->
                        for (key in workers.keys.toList()) {
                            if (workers.getValue(key).first.authorization !== participants[key]?.authorization) {
                                workers.remove(key)?.second?.cancelAndJoin()
                                snapshots.update { it - key }
                            }
                        }
                        for ((key, mcp) in participants) {
                            if (key in workers) continue
                            val participant = members[key] ?: continue
                            val authority = participant.prepared ?: continue
                            if (authority.mcp !== mcp) continue
                            val ready =
                                participant.entry.state.value.bootstrap as? ServiceBootstrapState.Ready ?: continue
                            val worker =
                                launch {
                                    val monitor =
                                        ServiceMonitor(
                                            this,
                                            key.serviceID,
                                            uses,
                                            sessionID,
                                            ServiceMonitorPurpose.CONVERSATION_CONTEXT,
                                        ) { _, _ -> mcp.client }
                                    try {
                                        monitor.start(key.url, ready.settings)
                                        monitor.state.collect { value ->
                                            val prepared = participant.prepared
                                            // Tool-schema refresh replaces PreparedService, but it
                                            // does not replace this credential-bound context owner.
                                            if (members[key] !== participant ||
                                                prepared == null ||
                                                !participant.current(prepared) ||
                                                prepared.identity != authority.identity ||
                                                prepared.mcp?.authorization !== mcp.authorization
                                            ) {
                                                return@collect
                                            }
                                            snapshots.update { it + (key to value) }
                                        }
                                    } finally {
                                        monitor.stop()
                                    }
                                }
                            workers[key] = mcp to worker
                        }
                    }
            } finally {
                workers.values.forEach { it.second.cancel() }
            }
        }
        return snapshots.asStateFlow()
    }

    // The active server's tools for one model session, from its prepared MCP schemas and the frontend
    // declarations of its ready or discarded page; incomplete while either is unavailable. Server tools
    // never shadow native tools, and an MCP tool shadows a frontend tool of the same name.
    fun declare(active: ServiceShellKey): DeclaredServerTools {
        val participant = members[active]
        val prepared = participant?.prepared?.takeIf(participant::current)
        val declarations = participant?.entry?.frontendDeclarations
        if (prepared == null || declarations == null) {
            return DeclaredServerTools(active, emptyList(), "", emptySet(), complete = false)
        }
        val mcp = prepared.mcp?.tools.orEmpty()
        val taken = nativeVoiceToolNames + mcp.map { it.name }
        val (frontend, shadowed) =
            declarations
                .map { ToolDescriptor(name = it.name, description = it.description, inputSchema = it.parameters) }
                .partition { it.name !in taken }
        if (shadowed.isNotEmpty()) {
            Log.w(TAG, "Frontend tools shadowed by MCP or native tools: ${shadowed.joinToString { it.name }}")
        }
        val resources =
            serviceCatalogTools(query = false).filter {
                it.name == READ_RESOURCE_TOOL && prepared.mcp?.capabilities?.resources != null
            }
        return DeclaredServerTools(
            active,
            mcp + frontend + resources,
            prepared.mcp?.instructions.orEmpty(),
            frontend.map { it.name }.toSet(),
            complete = true,
        )
    }

    // Whether declare() would now return a complete tool set for [key].
    fun isDeclarable(key: ServiceShellKey): Boolean = isReady(key) && members[key]?.entry?.frontendDeclarations != null

    // Tool failures are returned to the caller without affecting other services. With [declared],
    // only its names dispatch, and only while its server is active; otherwise only catalog tools do,
    // query_service_tool and discovery's call_with only when the session declared it: [query].
    suspend fun execute(
        name: String,
        args: JsonObject,
        active: ServiceShellKey,
        sessionID: String?,
        locale: String?,
        declared: DeclaredServerTools?,
        query: Boolean,
        isCurrent: () -> Boolean,
    ): McpToolResult? {
        if (declared != null && declared.tools.none { it.name == name }) return null
        if (name == QUERY_TOOL && !query) return null
        // A declared server tool takes the model's arguments as is; catalog tools wrap them.
        val direct = declared != null && name !in serviceCatalogToolNames
        if (!direct && name !in serviceCatalogToolNames) return null
        if (!direct) catalogValidator.validate(name, args)?.let { return catalogError(it) }
        if (!isCurrent()) return catalogError("Voice session ended.")
        if (declared != null && declared.server != active) {
            return catalogError("Active server changed. Its tools load after this turn.")
        }
        val id = args["server_id"]?.takeIf { !direct }?.jsonPrimitive?.content ?: active.serviceID
        if (id != active.serviceID) return catalogError("Server is not active. Use the active server from context.")
        val participant = members[active] ?: return catalogError("Active server is unavailable.")
        val directKind = if (direct) (if (name in declared.frontendNames) "frontend" else "mcp") else null
        val frontend =
            directKind == "frontend" || (name == DISPATCH_TOOL && args["kind"]?.jsonPrimitive?.content == "frontend")
        // Blink froze the hidden page, so it cannot answer; a rebuilt page can.
        if (frontend && participant.entry.frozen && isReady(active)) {
            participant.entry.discard("frozen when its frontend tool was called")
        }
        // A bearer-only service has no access while discarded, so it is not ready and cannot rebuild.
        if (!frontend || !participant.entry.frontendTools.needsPage || !isReady(active)) {
            return executeOn(participant, name, args, id, directKind, query, sessionID, locale, isCurrent)
        }
        // The invocation's deadline covers the rebuild of its discarded page, then its dispatch.
        return withTimeoutOrNull(FRONTEND_REBUILD_TIMEOUT_MS) {
            if (!participant.entry.rebuildPage(participant::awaitRebuilt)) {
                return@withTimeoutOrNull catalogError("Server page did not load.")
            }
            executeOn(participant, name, args, id, directKind, query, sessionID, locale, isCurrent)
        } ?: catalogError("Frontend voice tool timed out.")
    }

    // [directKind] is the kind of a declared server tool, and null for a catalog tool.
    private suspend fun executeOn(
        participant: Participant,
        name: String,
        args: JsonObject,
        id: String,
        directKind: String?,
        query: Boolean,
        sessionID: String?,
        locale: String?,
        isCurrent: () -> Boolean,
    ): McpToolResult {
        var prepared =
            participant.prepared ?: return catalogError("Server is not ready. ${participant.status.modelText}.")
        if (!participant.current(prepared) || !isCurrent()) return catalogError("Service authentication changed.")
        if (name == READ_RESOURCE_TOOL && prepared.mcp?.capabilities?.resources == null) {
            return catalogError("Resources are unavailable for this server.")
        }
        val frontend = FrontendTarget(participant.entry.frontendTools, participant.entry.frontendTools.revision)
        val result =
            try {
                // The draft subscription surface has no tool-list notifications. Resolve current schemas on demand.
                prepared = participant.refreshTools(prepared, isCurrent)
                if (!participant.current(prepared) || !isCurrent()) return catalogError("Caller or service changed.")
                when {
                    directKind != null -> {
                        participant.dispatch(prepared, directKind, name, args, frontend, sessionID, locale, isCurrent)
                    }

                    name == DISCOVER_TOOL -> {
                        participant.discover(prepared, sessionID, query, isCurrent)
                    }

                    name == QUERY_TOOL -> {
                        val tool = args.getValue("tool").jsonPrimitive.content
                        val descriptor = prepared.mcp?.tools?.find { it.name == tool }
                        if (descriptor == null || catalogDispatcher(descriptor) != QUERY_TOOL) {
                            catalogError("$tool is not a read-only MCP tool. Call it with $DISPATCH_TOOL.")
                        } else {
                            participant.dispatch(
                                prepared,
                                "mcp",
                                tool,
                                args.getValue("arguments").jsonObject,
                                frontend,
                                sessionID,
                                locale,
                                isCurrent,
                            )
                        }
                    }

                    name == READ_RESOURCE_TOOL -> {
                        val uri = args.getValue("uri").jsonPrimitive.content
                        val resource = checkNotNull(prepared.mcp).client.readResource(uri, sessionID).result
                        val contents =
                            resource.contents.map { it.copy(_meta = null) }

                        // TODO: This is the last JSON envelope the model sees: the read result is
                        // wrapped as {"resource": contents} and an oversized one becomes
                        // {"resource": uri, "status": "omitted"}. Every other model-facing path now
                        // sends server text verbatim and drops what does not fit (ModelContext.kt).
                        // Return the resource text itself, and on overflow a plain error result the
                        // model can act on, e.g. "Resource too large; use the server's tools."
                        val body = buildJsonObject { put("resource", Json.encodeToJsonElement(contents)) }
                        val limit = MODEL_CONTEXT_BUDGET
                        McpToolResult(
                            if (body.toString().length <= limit) {
                                body
                            } else {
                                buildJsonObject {
                                    put("resource", uri)
                                    put("status", "omitted")
                                }
                            },
                        )
                    }

                    else -> {
                        participant.dispatch(
                            prepared,
                            args.getValue("kind").jsonPrimitive.content,
                            args.getValue("tool").jsonPrimitive.content,
                            args.getValue("arguments").jsonObject,
                            frontend,
                            sessionID,
                            locale,
                            isCurrent,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // An answer that is not MCP's, such as a proxy's page; the model gets no cause from it.
                val failure = e.describeError()
                if (failure.cause == ErrorCause.INCOMPATIBLE || failure.server?.let { it.code == null } == true) {
                    Log.w(TAG, "$name failed: $failure")
                }
                catalogError(e.message ?: "Service request failed.")
            }
        if (!participant.current(prepared) ||
            !isCurrent()
        ) {
            return catalogError("Service identity or connection changed during the request.")
        }
        if (directKind != null) return result
        return McpToolResult(
            buildJsonObject {
                put("server_id", id)
                put("url", participant.entry.key.url)
                put("result", result.structuredContent)
            },
            result.isError,
            result.userContent,
            result.input,
        )
    }

    private fun publish() {
        mutableState.value =
            members.mapValues { (_, p) ->
                CatalogService(
                    p.entry.key,
                    p.label,
                    p.status,
                    p.error,
                    p.monitoring.copy(
                        activeNotifications = p.monitoring.activeNotifications?.map(p::sourceNotification),
                    ),
                )
            }
    }

    private inner class Participant(
        val entry: ServiceShellSession,
    ) {
        var identityGeneration = 0L
        var label = ""
        var status = ServiceReadiness.CONNECTING
        var error: ErrorDescription? = null
        var monitoring = ServiceMonitorState()
        var prepared: PreparedService? = null
        val retry = MutableStateFlow(0)
        private var job: Job? = null
        private var alertIdentityEpoch = entry.bearerStore.identityEpoch.value
        private var alertsRevoked = false

        fun sourceNotification(notification: ServiceNotification): ServiceNotification =
            notification.copy(
                id = Json.encodeToString(listOf(entry.key.serviceID, entry.key.url, notification.id)),
            )

        fun start() {
            job =
                scope.launch {
                    combine(
                        entry.state.map { Triple(it.bootstrap, it.load, it.pageRequested) }.distinctUntilChanged(),
                        combine(entry.bearerStore.authReady, entry.bearerStore.retainedAccess, ::Pair),
                        entry.bearerStore.authEpoch,
                        entry.bearerStore.token,
                        retry,
                    ) { (bootstrap, load, requested), (ready, retained), epoch, token, retry ->
                        // Native access retained from a discarded page's settled cookie identity needs no page,
                        // so the participant keeps its preparation while the page is discarded or rebuilt.
                        val access = if (ready && retained) WebShellLoadState.Ready else load
                        ParticipantIdentity(
                            bootstrap,
                            access,
                            requested && access != WebShellLoadState.Ready,
                            ready,
                            epoch,
                            token,
                            retry,
                        )
                    }.distinctUntilChanged().collectLatest { identity ->
                        identityGeneration = ++nextIdentityGeneration
                        prepared = null
                        val epoch = entry.bearerStore.identityEpoch.value
                        alertsRevoked = alertsRevoked || epoch != alertIdentityEpoch
                        alertIdentityEpoch = epoch
                        monitoring =
                            ServiceMonitorState(
                                activeNotifications = emptyList<ServiceNotification>().takeIf { alertsRevoked },
                            )
                        error = null
                        val ready = identity.bootstrap as? ServiceBootstrapState.Ready
                        when {
                            !networkAvailable -> {
                                status = ServiceReadiness.RECONNECTING
                                error = ErrorDescription(ErrorCause.OFFLINE)
                                publish()
                            }

                            ready == null -> {
                                status =
                                    if ((identity.bootstrap as? ServiceBootstrapState.Unvalidated)?.transient == true) {
                                        ServiceReadiness.RECONNECTING
                                    } else {
                                        ServiceReadiness.UNAVAILABLE
                                    }
                                error = identity.bootstrap.failure
                                publish()
                            }

                            identity.load is WebShellLoadState.Failed -> {
                                status = ServiceReadiness.UNAVAILABLE
                                error = identity.load.failure
                                publish()
                            }

                            identity.load != WebShellLoadState.Ready -> {
                                status =
                                    if (identity.pageRequested) {
                                        ServiceReadiness.WAITING_FOR_PAGE
                                    } else {
                                        ServiceReadiness.NOT_LOADED
                                    }
                                publish()
                            }

                            !identity.ready -> {
                                status = ServiceReadiness.WAITING_FOR_SIGN_IN
                                publish()
                            }

                            else -> {
                                connect(identity, ready)
                            }
                        }
                    }
                }
        }

        // Waits until a rebuilt page registered its frontend tools while this participant's preparation is
        // current; false once the page failed to load. A page that confirmed the retained cookie identity
        // leaves the preparation current. One whose sign-in changed the cookies the MCP session sends
        // reconnects it.
        suspend fun awaitRebuilt(): Boolean {
            var reconnected: PreparedService? = null
            return combine(
                mutableState,
                entry.state,
                entry.bearerStore.authReady,
                entry.frontendPreparation.ready,
            ) { _, page, _, _ ->
                val value = prepared
                when {
                    page.load is WebShellLoadState.Failed -> {
                        false
                    }

                    !entry.isFrontendReady || entry.frontendTools.needsPage -> {
                        null
                    }

                    value != null && current(value) -> {
                        true
                    }

                    else -> {
                        if (value != null && value !== reconnected && value.mcp?.authorization?.isCurrent() == false) {
                            reconnected = value
                            retry.value++
                        }
                        null
                    }
                }
            }.filterNotNull().first()
        }

        fun current(value: PreparedService): Boolean =
            networkAvailable &&
                members[entry.key] === this &&
                prepared === value &&
                entry.bearerStore.authReady.value &&
                (entry.state.value.load == WebShellLoadState.Ready || entry.bearerStore.retainedAccess.value) &&
                value.identity.bootstrap == entry.state.value.bootstrap &&
                value.identity.epoch == entry.bearerStore.authEpoch.value &&
                value.identity.token == entry.bearerStore.token.value &&
                (value.mcp?.authorization?.isCurrent() != false)

        // Each service independently retries network/discovery/schema failures.
        private suspend fun connect(
            identity: ParticipantIdentity,
            ready: ServiceBootstrapState.Ready,
        ) {
            val discoveryRetry = ServiceRetry("Service discovery", entry.key.serviceID, uses)
            while (true) {
                status = ServiceReadiness.CONNECTING
                publish()
                try {
                    val mcp =
                        if (ready.settings.webShell.toolGroups
                                .isEmpty()
                        ) {
                            null
                        } else {
                            prepareServiceMcp(
                                entry.key.url,
                                ready.settings,
                                entry.bearerStore::tokenFor,
                                glassesExtensions,
                            )
                        }
                    prepared = PreparedService(identity, mcp, ToolCallValidator(mcp?.tools.orEmpty()))
                    error = null
                    status = ServiceReadiness.READY
                    publish()
                    Log.i(TAG, "Connected to ${entry.key.serviceID} with ${mcp?.tools.orEmpty().size} tools")
                    if (mcp?.capabilities?.resources == null) {
                        alertsRevoked = false
                        monitoring = ServiceMonitorState(activeNotifications = emptyList())
                        publish()
                        awaitCancellation()
                    }
                    coroutineScope {
                        val monitor = ServiceMonitor(this, entry.key.serviceID, uses) { _, _ -> mcp.client }
                        try {
                            monitor.start(entry.key.url, ready.settings)
                            monitor.state.collect { value ->
                                if (value.activeNotifications != null) alertsRevoked = false
                                monitoring = if (alertsRevoked) value.copy(activeNotifications = emptyList()) else value
                                // A reconnecting monitor states its cause, as a failed discovery below does.
                                error = value.retryReason
                                status =
                                    if (value.retryReason == null) {
                                        ServiceReadiness.READY
                                    } else {
                                        ServiceReadiness.RECONNECTING
                                    }
                                publish()
                                value.notifications.forEach { notification ->
                                    mutableNotifications.emit(
                                        CatalogNotification(
                                            entry.key,
                                            label,
                                            sourceNotification(notification),
                                            identityGeneration,
                                        ),
                                    )
                                }
                            }
                        } finally {
                            monitor.stop()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    prepared = null
                    status = ServiceReadiness.RECONNECTING
                    val failure = e.describeServiceFailure()
                    error = failure
                    publish()
                    discoveryRetry.awaitNext(failure)
                }
            }
        }

        suspend fun refreshTools(
            value: PreparedService,
            isCurrent: () -> Boolean,
        ): PreparedService {
            check(current(value) && isCurrent()) { "Caller or service changed before tool discovery." }
            val mcp = value.mcp ?: return value
            val tools = mcp.client.listTools()
            check(current(value) && isCurrent()) { "Caller or service changed during tool discovery." }
            if (tools == mcp.tools) return value
            val refreshed = value.copy(mcp = mcp.copy(tools = tools), validator = ToolCallValidator(tools))
            prepared = refreshed
            return refreshed
        }

        suspend fun discover(
            value: PreparedService,
            sessionID: String?,
            query: Boolean,
            isCurrent: () -> Boolean,
        ): McpToolResult {
            check(current(value) && isCurrent()) { "Caller or service changed before resource discovery." }
            val resources =
                if (value.mcp?.capabilities?.resources != null) {
                    checkNotNull(value.mcp).client.listResources(sessionID)
                } else {
                    emptyList()
                }
            check(current(value) && isCurrent()) { "Caller or service changed during resource discovery." }
            val templates =
                if (value.mcp?.capabilities?.resources != null) {
                    checkNotNull(value.mcp).client.listResourceTemplates(sessionID)
                } else {
                    emptyList()
                }
            check(current(value) && isCurrent()) { "Caller or service changed during resource discovery." }
            val instructions =
                value.mcp
                    ?.client
                    ?.serverInstructions(sessionID)
                    .orEmpty()
            val context =
                value.mcp
                    ?.takeIf { it.capabilities.resources != null }
                    ?.client
                    ?.let { readInitialServiceContext(it, sessionID) }
                    .orEmpty()
            check(current(value) && isCurrent()) { "Caller or service changed during context discovery." }
            return McpToolResult(
                buildJsonObject {
                    put("instructions", instructions)
                    put("context", context)
                    put(
                        "mcp_tools",
                        JsonArray(
                            value.mcp?.tools.orEmpty().map {
                                val tool = Json.encodeToJsonElement(it).jsonObject
                                if (query) {
                                    JsonObject(tool + ("call_with" to JsonPrimitive(catalogDispatcher(it))))
                                } else {
                                    tool
                                }
                            },
                        ),
                    )
                    put(
                        "frontend_tools",
                        Json.encodeToJsonElement(entry.frontendDeclarations.orEmpty()),
                    )
                    put("resources", Json.encodeToJsonElement(resources))
                    put("resource_templates", Json.encodeToJsonElement(templates))
                },
            )
        }

        suspend fun dispatch(
            value: PreparedService,
            kind: String,
            tool: String,
            arguments: JsonObject,
            frontend: FrontendTarget,
            sessionID: String?,
            locale: String?,
            isCurrent: () -> Boolean,
        ): McpToolResult {
            return when (kind) {
                "mcp" -> {
                    value.validator.validate(tool, arguments)?.let { return catalogError(it) }
                    if (!current(value) ||
                        !isCurrent()
                    ) {
                        return catalogError("Caller or service changed before execution.")
                    }
                    val mcp = value.mcp ?: return catalogError("MCP tools are unavailable for this server.")
                    mcp.client.callTool(tool, arguments, sessionID, locale)
                }

                else -> {
                    if (frontend.owner.revision !=
                        frontend.revision
                    ) {
                        return catalogError("Hosted page changed before execution.")
                    }
                    val declarations = frontend.owner.declarations
                    // A rebuilt page may no longer declare a tool its discarded page left.
                    if (declarations.none { it.name == tool }) {
                        return catalogError("Frontend tool is unavailable on its owning page.")
                    }
                    val validator =
                        ToolCallValidator(
                            declarations.map { ToolDescriptor(name = it.name, inputSchema = it.parameters) },
                        )
                    validator.validate(tool, arguments)?.let { return catalogError(it) }
                    val conversation = sessionID ?: return catalogError("Frontend tools require a voice conversation.")
                    val result =
                        frontend.owner.execute(tool, arguments, conversation) {
                            current(value) && isCurrent() && frontend.owner.revision == frontend.revision
                        }
                            ?: return catalogError("Frontend tool is unavailable on its owning page.")
                    McpToolResult(result, result["error"] != null)
                }
            }
        }

        fun close() {
            prepared = null
            job?.cancel()
        }
    }
}

// [frontendNames] are the frontend tools among [tools]; the rest are MCP tools and read_service_resource.
internal data class DeclaredServerTools(
    val server: ServiceShellKey,
    val tools: List<ToolDescriptor>,
    val instructions: String,
    val frontendNames: Set<String>,
    val complete: Boolean,
)

private data class FrontendTarget(
    val owner: FrontendVoiceTools,
    val revision: Long,
)

private data class ParticipantIdentity(
    val bootstrap: ServiceBootstrapState,
    val load: WebShellLoadState,
    val pageRequested: Boolean,
    val ready: Boolean,
    val epoch: Long,
    val token: String?,
    val retry: Int,
)

private data class PreparedService(
    val identity: ParticipantIdentity,
    val mcp: ServiceMcp?,
    val validator: ToolCallValidator,
)

private fun catalogError(message: String): McpToolResult =
    McpToolResult(
        buildJsonObject {
            put("error", message)
        },
        true,
    )
