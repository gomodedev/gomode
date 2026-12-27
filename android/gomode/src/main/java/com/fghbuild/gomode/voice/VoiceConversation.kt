// Owns voice conversation identities, scoped context streams, and gateway authorization.
//
// Account generations are distinct from page availability. Navigation or renderer loss disables a
// participant's dispatch without replacing a shared gateway call. The call pins its sponsoring
// identity and credentials when connecting; explicit sponsor revocation, changed sponsor cookies,
// or sponsor removal ends it, while other participants may log out. A replacement account cannot
// enter an existing conversation: synchronous checks end the call before admitting its context or
// tools. First sign-in of a never-admitted participant is allowed. Each admitted participant pins
// its cookie identity, explicit account epoch, and the catalog's authorization snapshot at the
// resolved MCP endpoint; both must still match after page loss or catalog re-preparation before
// schemas, context, or tools can enter. Temporary unavailability keeps the call alive, and
// revocation cannot erase facts the model already learned.
//
// The local conversational LLM uses the same admitted identities and authorization snapshots
// without a gateway sponsor: a participant's logout disables that service temporarily, and a
// returning replacement account ends the conversation before admission.
//
// SettingsState.serverTools is pinned when a conversation begins. In DECLARE mode each model session
// declares the active server's tools and instructions at setup, since the gateway protocol cannot
// change declarations later. Once another server is active, or the declared server becomes ready
// after an incomplete declaration, needsModelRestart() asks the session to start a new model session
// on the same conversation, call, and transcript. The handoff the model passed to switch_server waits
// for the first model session that declares its target server's complete tools, which hears it once;
// a session that declares another server drops it. While the target loads, the interim session that
// declared it incomplete hears so. Once SWITCH_READY_DEADLINE_MS passes without it becoming declarable,
// state.switchOverdue turns true, the sessions list overdueServer() as a problem, and the current session
// hears that the server did not become ready, with the held handoff, once.
//
// Browser and native conversations share one client-owned openai/session value across instructions,
// resource reads, tools, and subscriptions. It stays stable across transport recovery and belongs
// to the conversation, not a transport connection. Background monitoring stays sessionless and is
// the sole owner of user-visible alerts.
//
// widget holds the gomode://widget content of the active server while the conversation is current,
// for the glasses clock; it follows the active server and never reaches the model.
package com.fghbuild.gomode.voice

import android.util.Log
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.sdk.v1.Widget
import com.fghbuild.gomode.service.DeclaredServerTools
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceMonitorState
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.service.VoiceTokenClient
import com.fghbuild.gomode.service.boundedModelText
import com.fghbuild.gomode.service.modelContextText
import com.fghbuild.gomode.service.serviceCatalogTools
import com.fghbuild.gomode.service.serviceOrigin
import com.fghbuild.gomode.ui.ServiceBootstrapState
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import java.util.UUID

// Give the selected host half a second to supply advisory context; other hosts
// update independently and never extend connection startup behind a slow peer.
private const val INITIAL_CONTEXT_BUDGET_MS = 500L
private const val CATALOG_CONTEXT_BUDGET = 12_000
private val ACTIVE_SECTION = Any()
private val NOTIFICATIONS_SECTION = Any()
private const val OTHER_SERVERS_LIMIT = 10
private const val OTHER_SERVER_LABEL_LIMIT = 64

// How long a server the model switched to may stay undeclarable before the wearer is told. A page that
// loads and an MCP server that answers make a server declarable within seconds; the catalog's discovery
// retries after 1, 2, and 4 s fit in this budget, the same one a gateway session gets to become ready.
internal const val SWITCH_READY_DEADLINE_MS = 15_000L

internal data class VoiceConversationState(
    val sponsor: String,
    val gateway: String = "",
    val choice: String = "",
    val voice: String = "",
    val serviceContext: String? = null,
    val phoneNotifications: String? = null,
    // Whether the target of the model's last switch missed SWITCH_READY_DEADLINE_MS; false again once a
    // model session declares another server or the target's complete tools.
    val switchOverdue: Boolean = false,
)

// Shared with the IO preparation owner; finishing authorization revokes retained native prefill too.
internal class VoiceConversationLifetime(
    val sessionID: String =
        UUID
            .randomUUID()
            .toString(),
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    var isCurrent = true
        private set

    fun finish() {
        isCurrent = false
        scope.cancel()
    }
}

internal data class LocalConversationPreparation(
    val setup: VoiceSetup,
    val lifetime: VoiceConversationLifetime,
)

// Main-thread owner. Credential/account checks also run synchronously at every model admission/dispatch boundary.
internal class VoiceConversation(
    private val settingsRepository: SettingsRepository,
    private val settingsClient: ServiceSettingsClient,
    private val catalog: ServiceCatalog,
    // Whether it captures when a model session starts decides whether the session declares read_notifications;
    // the notifications posted during the conversation are a context section.
    private val phoneNotifications: PhoneNotifications,
    private val authorityCurrent: () -> Boolean = { true },
    // Unit tests pass clients that answer in test time.
    private val voiceTokenClient: VoiceTokenClient = VoiceTokenClient(),
    private val gatewayHTTPClient: OkHttpClient = voiceGatewayHTTPClient,
    private val entries: () -> Map<ServiceShellKey, ServiceShellSession>,
) {
    private val mutableState = MutableStateFlow<VoiceConversationState?>(null)
    val state = mutableState.asStateFlow()
    private val mutableWidget = MutableStateFlow<Widget?>(null)

    /** The active server's widget while this conversation is current, as the header says. */
    val widget: StateFlow<Widget?> = mutableWidget.asStateFlow()
    private var conversation: Conversation? = null

    fun begin(
        recovery: Boolean,
        sessionID: String? = null,
    ) {
        if (recovery) {
            if (conversation == null) throw VoiceSetupException(userText(R.string.voice_setup_conversation_ended))
            requireCurrent()
            return
        }
        val settings = settingsRepository.settings.value
        val key = ServiceShellKey(settings.activeServiceId, settings.activeServiceURL)
        val sponsor =
            if (usesGatewayVoice(settings)) {
                entries()[key] ?: throw VoiceSetupException(userText(R.string.voice_setup_server_unavailable))
            } else {
                null
            }
        if (sponsor != null && !sponsor.bearerStore.authReady.value) {
            throw VoiceSetupException(userText(R.string.voice_setup_sign_in))
        }
        if (sponsor != null && !frontendReadyForConnection()) throw VoiceSetupException(FRONTEND_NOT_READY)
        conversation?.lifetime?.finish()
        mutableWidget.value = null
        sentContext = emptyMap()
        sentActive = null
        requestedSwitch = null
        handoff = null
        switchWait = null
        conversation =
            Conversation(
                settings,
                sponsor,
                sponsor?.bearerStore?.identityEpoch?.value,
                sponsor?.bearerStore?.token?.value,
                VoiceConversationLifetime(
                    sessionID ?: UUID
                        .randomUUID()
                        .toString(),
                ),
                System.currentTimeMillis(),
            )
        if (sponsor != null) rememberCredentials(key.url)
        admitParticipants()
        requireCurrent()
        mutableState.value =
            VoiceConversationState(settings.services.firstOrNull { it.id == key.serviceID }?.label ?: key.url)
        monitorContext(checkNotNull(conversation))
    }

    private fun monitorContext(current: Conversation) {
        if (current.contextSnapshots != null) return
        val snapshots = catalog.monitorVoiceContext(current.lifetime.scope, current.lifetime.sessionID)
        current.contextSnapshots = snapshots
        current.lifetime.scope.launch {
            snapshots.collect { snapshots ->
                if (conversation === current && isCurrent()) {
                    // Changing this value is the trigger for hosts to call contextUpdate().
                    mutableState.value =
                        mutableState.value?.copy(
                            serviceContext = catalog.contextSection(activeKey(), snapshots),
                        )
                }
            }
        }
        current.lifetime.scope.launch {
            combine(snapshots, settingsRepository.settings) { snapshots, settings ->
                snapshots[ServiceShellKey(settings.activeServiceId, settings.activeServiceURL)]?.widget
            }.collect { widget -> mutableWidget.value = widget.takeIf { conversation === current && isCurrent() } }
        }
        current.lifetime.scope.launch {
            phoneNotifications.notifications.collect { notifications ->
                if (conversation === current && isCurrent()) {
                    mutableState.value =
                        mutableState.value?.copy(
                            phoneNotifications = conversationNotificationsSection(notifications, current.startedAt),
                        )
                }
            }
        }
    }

    fun finish() {
        conversation?.lifetime?.finish()
        conversation = null
        mutableState.value = null
        mutableWidget.value = null
    }

    val sessionID: String
        get() = checkNotNull(conversation) { "Voice conversation ended" }.lifetime.sessionID

    fun frontendReadyForConnection(): Boolean {
        val selected = settingsRepository.settings.value
        if (selected.activeServiceURL.isBlank()) return true
        return entries()[ServiceShellKey(selected.activeServiceId, selected.activeServiceURL)]?.isFrontendReady == true
    }

    /** hasAuthority reports whether the owner still authorizes this conversation, begun or not. */
    fun hasAuthority(): Boolean = authorityCurrent()

    // Page availability can revoke dispatch without changing the gateway sponsor's authenticated identity.
    fun isCurrent(): Boolean {
        if (!hasAuthority()) return false
        val current = conversation ?: return false
        if (!current.lifetime.isCurrent) return false
        val sponsor = current.sponsor
        if (sponsor != null &&
            (
                entries()[sponsor.key] !== sponsor ||
                    sponsor.bearerStore.identityEpoch.value != current.sponsorEpoch
            )
        ) {
            return false
        }
        if (current.credentials.any { (endpoint, cookie) -> cookieFor(endpoint) != cookie }) return false
        for ((key, identity) in current.admitted) {
            val entry = entries()[key] ?: continue
            if (entry.bearerStore.authReady.value &&
                (
                    identity.entry !== entry ||
                        identity.epoch != entry.bearerStore.identityEpoch.value ||
                        identity.cookie != cookieFor(key.url) ||
                        identity.authorization?.let { !catalog.isAuthorizationCurrent(key, it) } == true
                )
            ) {
                return false
            }
        }
        return true
    }

    private fun requireCurrent() {
        if (!isCurrent()) throw VoiceSetupException(userText(R.string.voice_setup_account_changed))
    }

    fun tokenFor(endpoint: String): String? {
        requireCurrent()
        val current = conversation ?: return null
        val sponsor = current.sponsor ?: return null
        return current.bearer.takeIf { serviceOrigin(endpoint) == serviceOrigin(sponsor.key.url) }
    }

    suspend fun prepare(pinnedVoice: GatewayVoiceSelection?): VoiceSetup {
        val current = conversation ?: throw VoiceSetupException(userText(R.string.voice_setup_conversation_ended))
        requireCurrent()
        val cached = current.setup
        val setup =
            if (cached == null) {
                awaitFrontendContext(current)
                val loaded =
                    current.sponsor
                        ?.state
                        ?.value
                        ?.bootstrap as? ServiceBootstrapState.Ready
                prepareVoiceSetup(
                    settingsRepository,
                    settingsClient,
                    ::tokenFor,
                    voiceTokenClient = voiceTokenClient,
                    gatewayHTTPClient = gatewayHTTPClient,
                    pinnedVoice = pinnedVoice,
                    capturedSettings = current.settings,
                    loadedServiceSettings = loaded?.settings,
                    ensureCurrent = ::requireCurrent,
                ).also {
                    rememberCredentials(it.gatewayEndpointURL)
                    it.tokenEndpointURL?.let(::rememberCredentials)
                }
            } else {
                val service =
                    cached.tokenEndpointURL?.let { endpoint ->
                        voiceTokenClient.fetch(endpoint, cookieFor(endpoint), tokenFor(endpoint))
                    }
                cached.copy(service = service)
            }
        if (conversation !== current) throw VoiceSetupException(userText(R.string.voice_setup_conversation_replaced))
        requireCurrent()
        current.setup = setup
        mutableState.value =
            mutableState.value?.copy(
                gateway = setup.gatewayEndpointURL,
                choice = setup.voice?.choiceID.orEmpty(),
                voice = setup.voice?.voiceName.orEmpty(),
            )
        return withSessionTools(current, setup, gateway = true).copy(serviceContextText = initialContextText(current))
    }

    /** Setup for a new local model session in this conversation: [base] with the active server's tools. */
    fun restartLocal(base: VoiceSetup): VoiceSetup {
        val current = conversation ?: throw VoiceSetupException(userText(R.string.voice_setup_conversation_ended))
        requireCurrent()
        return withSessionTools(current, base, gateway = false).copy(serviceContextText = contextText())
    }

    /**
     * Whether the model session needs a replacement: it declared another server's tools, or the declared
     * server's tools became ready.
     */
    fun needsModelRestart(): Boolean {
        val declared = conversation?.declared ?: return false
        val active = activeKey()
        return declared.server != active || (!declared.complete && catalog.isDeclarable(active))
    }

    /**
     * [context] for a new model session, followed by what the session needs of the model's last switch:
     * that its target still loads or did not become ready, and the handoff once. The handoff waits while
     * the session declared its target server's tools incomplete before the deadline, and is dropped once a
     * session declares another server.
     */
    fun withSwitchContext(context: String): String {
        val declared = conversation?.declared ?: return context
        val wait = switchWait
        val notes = mutableListOf(context)
        val overdue = state.value?.switchOverdue == true
        if (wait != null && wait.serviceID == declared.server.serviceID && !declared.complete) {
            notes += if (overdue) notReadyNote(declared.server) else loadingNote(declared.server)
            if (overdue) wait.told = true
        }
        val (serviceID, text) = handoff ?: return notes.joined()
        val target = declared.server.serviceID == serviceID
        if (target && !declared.complete && !overdue) return notes.joined()
        handoff = null
        if (target) notes += handoffNote(text)
        return notes.joined()
    }

    /**
     * The saved label of the active server, when the model switched to it, it missed the deadline, and it is
     * still not declarable; null otherwise.
     */
    fun overdueServer(): String? {
        val wait = switchWait ?: return null
        if (state.value?.switchOverdue != true) return null
        val active = activeKey()
        if (active.serviceID != wait.serviceID || catalog.isDeclarable(active)) return null
        return serverLabel(active)
    }

    // What the current model session hears once its switch target misses the deadline, with the held
    // handoff; empty once it heard them, or when it declared another server or complete tools.
    private fun overdueNotes(): List<String> {
        val wait = switchWait ?: return emptyList()
        val declared = conversation?.declared ?: return emptyList()
        if (wait.told || state.value?.switchOverdue != true) return emptyList()
        if (declared.server.serviceID != wait.serviceID || declared.complete) return emptyList()
        wait.told = true
        val notes = mutableListOf(notReadyNote(declared.server))
        // switchTo() sets the handoff with the wait, so a held handoff is for its target.
        handoff?.let { (_, text) ->
            handoff = null
            notes += handoffNote(text)
        }
        return notes
    }

    private fun loadingNote(server: ServiceShellKey) =
        "Server ${serverName(server)} is still loading; its tools are not available yet."

    private fun notReadyNote(server: ServiceShellKey) =
        "Server ${serverName(server)} did not become ready; its tools stay unavailable."

    private fun handoffNote(text: String) = "Handoff from the previous server's session:\n$text"

    private fun List<String>.joined() = filter { it.isNotEmpty() }.joinToString("\n\n")

    // Declares the tools of a new model session: the native tools for the servers saved now, after the
    // catalog tools in DISCOVER and before the active server's tools in DECLARE. Recovery reuses a
    // cached setup, so it redeclares them too. Only a [gateway] session declares query_service_tool:
    // the local model holds its reply for every call.
    private fun withSessionTools(
        current: Conversation,
        setup: VoiceSetup,
        gateway: Boolean,
    ): VoiceSetup {
        val native =
            nativeVoiceTools(
                current.settings,
                settingsRepository.settings.value.services,
                readNotifications = phoneNotifications.capturing,
            )
        if (current.settings.serverTools != ServerTools.DECLARE) {
            current.query = gateway
            return setup.copy(tools = serviceCatalogTools(query = gateway) + native)
        }
        val declared = catalog.declare(activeKey())
        current.declared = declared
        switchWait?.let { wait ->
            if (declared.server.serviceID != wait.serviceID || declared.complete) endSwitchWait()
        }
        val tools = native + declared.tools
        Log.i(
            "GoModeVoice",
            "Declared ${tools.size} tools for ${declared.server.serviceID} " +
                "(${Json.encodeToString(tools).length} schema bytes, complete=${declared.complete})",
        )
        return setup.copy(tools = tools, systemInstruction = declared.instructions)
    }

    // Each new idle preparation follows an explicit disconnect/model/account boundary, never a focus change.
    suspend fun prepareLocal(): LocalConversationPreparation {
        begin(recovery = false)
        val current = checkNotNull(conversation)
        val settings = current.settings
        var prepared = false
        try {
            awaitFrontendContext(current)
            val setup =
                VoiceSetup(
                    serverName = initialVoiceCallerName(settings),
                    serverID = settings.activeServiceId.takeIf { it.isNotEmpty() },
                    gatewayEndpointURL = "",
                    service = null,
                    tokenEndpointURL = null,
                    gatewayHeaders = emptyMap(),
                    tools = emptyList(),
                    systemInstruction = "",
                    serviceContextText = "",
                ).let { withSessionTools(current, it, gateway = false) }
                    .copy(serviceContextText = initialContextText(current))
            prepared = true
            return LocalConversationPreparation(setup, current.lifetime)
        } finally {
            if (!prepared) current.lifetime.finish()
        }
    }

    private suspend fun initialContextText(current: Conversation): String {
        val snapshots = checkNotNull(current.contextSnapshots)
        val selected = ServiceShellKey(current.settings.activeServiceId, current.settings.activeServiceURL)
        if (catalog.hasContextResources(selected) && !snapshots.value[selected].contextReady()) {
            // Other services continue independently. Reconnect reuses this same
            // baseline and stream rather than starting another discovery pass.
            withTimeoutOrNull(INITIAL_CONTEXT_BUDGET_MS) { snapshots.first { it[selected].contextReady() } }
        }
        if (conversation !== current) throw VoiceSetupException(userText(R.string.voice_setup_conversation_replaced))
        requireCurrent()
        return contextText()
    }

    // Sections the current model session already received, keyed by owner. Empty until contextText()
    // sets the session baseline.
    private var sentContext: Map<Any, String> = emptyMap()

    // The active server the current model session last heard of. A switch is a change of this ID; a
    // renamed, added, or removed server changes the active section without one.
    private var sentActive: String? = null

    // The server whose switch the model requested; its own tool result already confirms the change.
    private var requestedSwitch: String? = null

    // Only the active server's context reaches the model; other services wait until the user switches. Phone
    // notifications come last, so they are the first section the budget drops.
    private fun contextSections(): Map<Any, String> {
        requireCurrent()
        admitParticipants()
        requireCurrent()
        val active = activeKey()
        val current = checkNotNull(conversation)
        val context = catalog.contextSection(active, current.contextSnapshots?.value.orEmpty())
        val notifications = conversationNotificationsSection(phoneNotifications.notifications.value, current.startedAt)
        return listOfNotNull(
            ACTIVE_SECTION to activeSection(active),
            context?.let { active to it },
            notifications?.let { NOTIFICATIONS_SECTION to it },
        ).toMap()
    }

    // Names the active server, then the other saved servers in saved order, so the model can pass
    // their IDs to switch_server:
    //
    //   Active server: <label> [<id>]
    //   Other servers: <label> [<id>], <label> [<id>]
    //
    // The second line is absent with one saved server. Labels are user text, bounded like the
    // active label but shorter; after OTHER_SERVERS_LIMIT servers, ", …" marks the cut. The
    // internal/voiceeval client mirrors this text exactly.
    private fun activeSection(active: ServiceShellKey): String {
        val services = settingsRepository.settings.value.services
        val line = "Active server: ${serverName(active)}"
        val others = services.filter { it.id != active.serviceID }
        if (others.isEmpty()) return line
        val listed =
            others.take(OTHER_SERVERS_LIMIT).joinToString(", ") {
                "${it.label.boundedModelText(OTHER_SERVER_LABEL_LIMIT)} [${it.id}]"
            }
        val cut = if (others.size > OTHER_SERVERS_LIMIT) ", …" else ""
        return "$line\nOther servers: $listed$cut"
    }

    private fun serverLabel(server: ServiceShellKey): String =
        settingsRepository.settings.value.services
            .firstOrNull { it.id == server.serviceID }
            ?.label ?: server.url

    // The server as the model passes it to switch_server: its bounded label and ID.
    private fun serverName(server: ServiceShellKey) =
        "${serverLabel(server).boundedModelText(256)} [${server.serviceID}]"

    private fun activeKey(): ServiceShellKey {
        val settings = settingsRepository.settings.value
        return ServiceShellKey(settings.activeServiceId, settings.activeServiceURL)
    }

    // The model's switch_server handoff and its target server; see withSwitchContext().
    private var handoff: Pair<String, String>? = null

    // The model's last switch to a server whose tools were not declarable then; see switchTo().
    private var switchWait: SwitchWait? = null

    /**
     * Makes [serviceID] active at the model's request, so the change is not announced back. [handoff]
     * seeds the first model session that declares that server's complete tools, unless the current one
     * already does. In DECLARE mode, a target whose tools are not declarable yet starts the deadline after
     * which the wearer and the current session learn it is not ready.
     */
    suspend fun switchTo(
        serviceID: String,
        handoff: String?,
    ) {
        requestedSwitch = serviceID
        val current = conversation
        val declared = current?.declared
        val heard = declared?.complete == true && declared.server.serviceID == serviceID
        this.handoff = handoff?.takeUnless { heard }?.let { serviceID to it }
        endSwitchWait()
        val target =
            settingsRepository.settings.value.services
                .firstOrNull { it.id == serviceID }
                ?.let { ServiceShellKey(it.id, it.url) }
        if (current != null && declared != null && target != null && !catalog.isDeclarable(target)) {
            val deadline =
                current.lifetime.scope.launch {
                    delay(SWITCH_READY_DEADLINE_MS)
                    if (!catalog.isDeclarable(target)) {
                        Log.w(
                            "GoModeVoice",
                            "Switch target $serviceID is not ready after ${SWITCH_READY_DEADLINE_MS}ms",
                        )
                        // Changing state is the trigger for hosts to call contextChanged().
                        mutableState.update { it?.copy(switchOverdue = true) }
                    }
                }
            switchWait = SwitchWait(serviceID, deadline)
        }
        settingsRepository.switchService(serviceID)
    }

    private fun endSwitchWait() {
        val wait = switchWait ?: return
        switchWait = null
        wait.deadline.cancel()
        mutableState.update { it?.copy(switchOverdue = false) }
    }

    /** Full context for a new model session; later calls to contextUpdate() send only changes. */
    fun contextText(): String {
        val sections = contextSections()
        sentContext = sections
        sentActive = activeKey().serviceID
        requestedSwitch = null
        return modelContextText(sections.values, CATALOG_CONTEXT_BUDGET, CATALOG_CONTEXT_BUDGET)
    }

    /** Whether the next contextUpdate() announces a server switch, without recording anything as sent. */
    fun announcesSwitch(): Boolean {
        if (sentContext.isEmpty()) return false
        val active = activeKey().serviceID
        return sentActive != active && requestedSwitch != active
    }

    /**
     * Sections changed since the last send, or null. It records the result as sent, so call it only
     * when the result goes to the model. Removed sections are not model content, except the phone
     * notifications section: its removal says none remain, so the model drops the list it holds. A switch
     * the model did not request is a notification, so the model announces the new active server.
     */
    fun contextUpdate(): VoiceContextUpdate? {
        // Hosts observe state before setup sends the baseline; that setup carries the full context.
        if (sentContext.isEmpty()) return null
        val sections = contextSections()
        val changed = sections.filter { (key, text) -> sentContext[key] != text }.values.toMutableList()
        if (NOTIFICATIONS_SECTION in sentContext && NOTIFICATIONS_SECTION !in sections) {
            changed += NO_CONVERSATION_NOTIFICATIONS
        }
        sentContext = sections
        val active = activeKey().serviceID
        val switched = sentActive != active
        sentActive = active
        val announce = switched && requestedSwitch != active
        if (switched) requestedSwitch = null
        val text =
            (
                listOf(modelContextText(changed, CATALOG_CONTEXT_BUDGET, CATALOG_CONTEXT_BUDGET)) +
                    overdueNotes()
            ).joined()
        if (text.isEmpty()) return null
        return VoiceContextUpdate(if (announce) "New notification: active server changed.\n\n$text" else text, announce)
    }

    suspend fun execute(
        name: String,
        args: JsonObject,
        sessionID: String,
        locale: String,
        isCurrentAttempt: () -> Boolean,
    ): McpToolResult? {
        requireCurrent()
        admitParticipants()
        requireCurrent()
        val declared = conversation?.declared
        val query = conversation?.query == true
        val result =
            catalog.execute(name, args, activeKey(), sessionID, locale, declared, query) {
                isCurrentAttempt() && isCurrent()
            }
        requireCurrent()
        return result
    }

    private fun rememberCredentials(endpoint: String) {
        val current = checkNotNull(conversation)
        current.credentials.putIfAbsent(endpoint, cookieFor(endpoint))
    }

    private fun admitParticipants() {
        val current = conversation ?: return
        entries().forEach { (key, entry) ->
            // Native MCP facts and schemas can contribute while frontend tools are still preparing.
            if (entry.bearerStore.authReady.value) {
                val identity =
                    current.admitted.getOrPut(key) {
                        current.lifetime.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            entry.frontendPreparation.setVoiceSession(current.lifetime.sessionID) {
                                conversation === current && isCurrent()
                            }
                            try {
                                awaitCancellation()
                            } finally {
                                entry.frontendPreparation.clearVoiceSession(current.lifetime.sessionID)
                            }
                        }
                        AdmittedIdentity(entry, entry.bearerStore.identityEpoch.value, cookieFor(key.url))
                    }
                if (identity.authorization == null) identity.authorization = catalog.authorization(key)
            }
        }
    }

    private suspend fun awaitFrontendContext(current: Conversation) {
        // Host context is advisory. Bound a stalled publisher without blocking
        // independent voice transport indefinitely; lifetime cancellation still wins.
        val prepared =
            withTimeoutOrNull(5_000) {
                for (identity in current.admitted.values.toList()) {
                    identity.entry.frontendPreparation.awaitVoiceSessionPrepared(current.lifetime.sessionID)
                }
                true
            }
        if (prepared == null) {
            for (identity in current.admitted.values) {
                val state = identity.entry.frontendPreparation.describeVoiceSession(current.lifetime.sessionID)
                Log.w("GoModeVoice", "Hosted voice context publication timed out: $state")
            }
        }
        requireCurrent()
    }
}

private class SwitchWait(
    val serviceID: String,
    // Cancelled once a model session declares another server or the target's complete tools.
    val deadline: Job,
) {
    // Whether a model session heard that the target missed the deadline.
    var told = false
}

private data class AdmittedIdentity(
    val entry: ServiceShellSession,
    val epoch: Long,
    val cookie: String?,
    var authorization: ServiceMcpAuthorization? = null,
)

private class Conversation(
    val settings: SettingsState,
    val sponsor: ServiceShellSession?,
    val sponsorEpoch: Long?,
    val bearer: String?,
    val lifetime: VoiceConversationLifetime,
    // When the conversation began, in milliseconds since the epoch; notifications posted since reach its context.
    val startedAt: Long,
) {
    var contextSnapshots: StateFlow<Map<ServiceShellKey, ServiceMonitorState>>? = null
    val admitted = mutableMapOf<ServiceShellKey, AdmittedIdentity>()
    val credentials = mutableMapOf<String, String?>()
    var setup: VoiceSetup? = null

    // The current model session's declaration in DECLARE mode; null in DISCOVER mode.
    var declared: DeclaredServerTools? = null

    // Whether the current DISCOVER model session declared query_service_tool, as gateway sessions do.
    var query = false
}

private fun com.fghbuild.gomode.service.ServiceMonitorState?.contextReady(): Boolean =
    this?.resources != null && snapshot?.resources?.values?.all { it != null } == true

/**
 * Tells [voice] that its context changed on each change of [settings], [catalog], or this conversation's
 * state while [voice] is connected and the conversation current. Returns only when cancelled.
 */
internal suspend fun VoiceConversation.followContext(
    voice: VoiceSessionController,
    settings: Flow<*>,
    catalog: Flow<*>,
) {
    combine(voice.state, settings, catalog, state) { voiceState, _, _, _ -> voiceState.connected && isCurrent() }
        .collect { changed -> if (changed) voice.contextChanged() }
}
