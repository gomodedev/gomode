// Owns retained service pages, their catalog, and Settings' drafts across calls and Activity replacement.
//
// Only the shown page and the most recently shown stay live, LIVE_PAGE_CAP in all; the active
// service's page ranks next to the shown one, so a call's target outlives a voice server switch in
// the background. The cap drops to 1 on a low-RAM device, or when ActivityManager reports low memory
// as a hidden page would stay live. TRIM_MEMORY_BACKGROUND discards every page not shown, and so do the
// running levels Android 13 still delivers. After TRIM_MEMORY_UI_HIDDEN, each hidden page is discarded
// once it freezes, until a page shows again. Every discard keeps a page still loading or signing in
// (see ServiceShellSession.discardable) and is logged with its reason. Voice preparation loads the saved
// pages that never loaded, so each settles its identity, but leaves discarded pages alone: their
// declarations and cookie access serve the call, and a frontend tool call rebuilds its page.
package com.fghbuild.gomode.ui.web

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.net.Network
import android.os.SystemClock
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.sdk.v1.ClientExtensions
import com.fghbuild.gomode.service.DefaultNetworkMonitor
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceReadiness
import com.fghbuild.gomode.service.ServiceRetry
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.ui.ServiceBootstrapState
import com.fghbuild.gomode.ui.fetchBootstrapState
import com.fghbuild.gomode.ui.mayBeLocalNetworkBlock
import com.fghbuild.gomode.ui.settings.SettingsEdits
import com.fghbuild.gomode.voice.voiceGatewayURL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val LIVE_PAGE_CAP = 3
private const val LOW_MEMORY_LIVE_PAGE_CAP = 1
private const val MIB = 1024 * 1024

internal enum class ServiceCallStage { PAGE, SIGN_IN, TOOLS, FRONTEND }

/** Who holds a voice session. The shell also reports the call's session, which it shows. */
internal enum class VoiceOwner { CALL, GLASSES, SHELL }

// What shows that a failed page may now load.
private data class Evidence(
    val network: Network?,
    val load: WebShellLoadState,
    val reachable: Boolean,
    val localNetworkGranted: Boolean,
)

internal data class ServiceShellSnapshot(
    val settings: SettingsState,
    val entries: Map<ServiceShellKey, ServiceShellSession> = emptyMap(),
)

internal class ServiceShellOwner(
    private val context: Context,
    val settingsRepository: SettingsRepository,
    glassesExtensions: () -> ClientExtensions?,
    // Unit tests pass one that answers in test time.
    private val settingsClient: ServiceSettingsClient = ServiceSettingsClient(),
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val registry = ServiceShellRegistry()
    private val application = context.applicationContext as GoModeApplication
    private val voiceOwners = MutableStateFlow(emptySet<VoiceOwner>())

    // The ways Go Mode is in use, which pace the retries of failed services; see ServiceRetry.
    private val uses =
        combine(application.activityStarted, voiceOwners) { started, owners -> owners.size + if (started) 1 else 0 }
            .stateIn(scope, SharingStarted.Eagerly, if (application.activityStarted.value) 1 else 0)
    val catalog = ServiceCatalog(scope, uses, glassesExtensions)

    /**
     * What the user typed in Settings and has not saved. A call, a notification, a voice start, or the lock can
     * close Settings, and a call can replace the whole shell, so the drafts wait here for Settings to open again.
     * Only what the user does in Settings saves an address, such as leaving its field or pressing Back, never an
     * interruption: a half-typed address can be valid and name another server.
     */
    val settingsEdits = SettingsEdits(settingsRepository, scope)
    private val workers = mutableMapOf<ServiceShellSession, Job>()
    private val mutableState = MutableStateFlow(ServiceShellSnapshot(settingsRepository.settings.value))
    val state = mutableState.asStateFlow()
    val entries: Map<ServiceShellKey, ServiceShellSession> get() = state.value.entries

    private var settingsJob: Job? = null
    private val networkMonitor = DefaultNetworkMonitor(context)

    /** The default network once [start] runs; null without one. */
    val network: StateFlow<Network?> get() = networkMonitor.network

    // A grant of local network access unblocks every connection it held, like a new route.
    private val localNetworkAccess = application.localNetworkAccess
    private val localNetworkGranted = localNetworkAccess.granted
    private val activityManager = context.getSystemService(ActivityManager::class.java)

    // Set by TRIM_MEMORY_UI_HIDDEN until a page shows again; hidden pages are then discarded as they freeze.
    private var uiHidden = false
    private var freezeCheck: Job? = null

    private val mutableLocalNetworkSuspects = MutableStateFlow(emptySet<ServiceShellKey>())

    /**
     * The services whose failure missing local network access may cause: one that mayBeLocalNetworkBlock
     * classifies, while access is missing and the phone has a network, at a host that LocalNetworkAccess.mayBlock
     * places on the local network. The shell and Settings show the hint for these.
     */
    val localNetworkSuspects: StateFlow<Set<ServiceShellKey>> = mutableLocalNetworkSuspects.asStateFlow()

    /**
     * Whether a voice call or glasses voice start that failed gets the local network hint, by the rule of
     * [localNetworkSuspects]. A failure while the page loads, signs in, or prepares its tools or frontend
     * needs the page's own failure to qualify. A failure to connect to the voice gateway needs only the
     * gateway's host to qualify: voice sessions do not classify their errors, and the hint only names a
     * possible cause.
     */
    suspend fun voiceStartMayBeLocalNetworkBlock(
        settings: SettingsState?,
        gateway: Boolean,
    ): Boolean {
        localNetworkAccess.refresh()
        if (localNetworkGranted.value || network.value == null) return false
        val key = settings?.let { ServiceShellKey(it.activeServiceId, it.activeServiceURL) } ?: return gateway
        val state = entries[key]?.state?.value
        if (gateway) {
            val gatewayURL =
                (state?.bootstrap as? ServiceBootstrapState.Ready)?.let {
                    runCatching { voiceGatewayURL(key.url, it.settings) }.getOrNull()
                }
            return localNetworkAccess.mayBlock(gatewayURL ?: key.url)
        }
        return state?.mayBeLocalNetworkBlock() == true && localNetworkAccess.mayBlock(key.url)
    }

    // Cold dial construction must not start page/network work before Telecom ownership.
    fun start() {
        if (settingsJob != null) return
        networkMonitor.start()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var previous = networkMonitor.network.value
            catalog.networkChanged(previous != null)
            networkMonitor.network.collect { network ->
                if (network != previous) {
                    previous = network
                    catalog.networkChanged(network != null)
                }
            }
        }
        scope.launch {
            localNetworkGranted.drop(1).filter { it }.collect {
                catalog.networkChanged(networkMonitor.network.value != null)
            }
        }
        scope.launch {
            settingsRepository.settings
                .filter { it.loadState == SettingsLoadState.Ready }
                .map { settings -> settings.services.map { it.url }.toSet() }
                .distinctUntilChanged()
                .collect(application.serviceIcons::retain)
        }
        reconcile(settingsRepository.settings.value)
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                settingsRepository.settings.collect { reconcile(it) }
            }
        settingsJob = job
        job.start()
    }

    private fun reconcile(settings: SettingsState) {
        val keys =
            settings.services.map { ServiceShellKey(it.id, it.url) }.toSet() +
                ServiceShellKey(settings.activeServiceId, settings.activeServiceURL)
        val current = registry.reconcile(keys)
        workers.keys.filter { it !in current.values }.forEach { workers.remove(it)?.cancel() }
        current.values.forEach { entry ->
            workers.getOrPut(entry) { scope.launch { maintain(entry) } }
        }
        catalog.reconcile(current, settings.services.associate { it.id to it.label })
        mutableState.value = ServiceShellSnapshot(settings, current)
    }

    private suspend fun maintain(entry: ServiceShellSession) =
        coroutineScope {
            launch {
                var previous = networkMonitor.network.value
                var previousLoad = entry.state.value.load
                var previousReachable = entry.state.value.bootstrap is ServiceBootstrapState.Ready
                var previousGranted = localNetworkGranted.value
                var recovered = false
                combine(
                    networkMonitor.network,
                    entry.state.map { it.load }.distinctUntilChanged(),
                    entry.state.map { it.bootstrap is ServiceBootstrapState.Ready }.distinctUntilChanged(),
                    localNetworkGranted,
                ) { network, load, reachable, granted -> Evidence(network, load, reachable, granted) }
                    .collect { (network, load, reachable, granted) ->
                        // A load that completes after the evidence has used it.
                        if (load != previousLoad && load == WebShellLoadState.Ready) recovered = false
                        // A new route or a newly validated settings fetch shows the service may now load.
                        // The fetch retries transient failures, so it also covers a first page load that
                        // failed at process start on an unchanged route.
                        val newlyGranted = granted && !previousGranted
                        if ((network != previous && network != null) ||
                            (reachable && !previousReachable) ||
                            newlyGranted
                        ) {
                            recovered = true
                            entry.resetAutomaticRetryBudget()
                        }
                        // A connect that Android blocked keeps waiting on TCP's own retransmission after the
                        // grant, so a load still in flight restarts instead of finishing tens of seconds later.
                        if (newlyGranted &&
                            network != null &&
                            entry.state.value.pageRequested &&
                            (load == WebShellLoadState.Loading || load == WebShellLoadState.Reconnecting)
                        ) {
                            entry.reloadWeb()
                        }
                        previous = network
                        previousLoad = load
                        previousReachable = reachable
                        previousGranted = granted
                        // The failure can arrive after the evidence. Each piece of evidence authorizes one
                        // retry, so an unreachable host is not reloaded repeatedly.
                        if (network != null &&
                            recovered &&
                            (load as? WebShellLoadState.Failed)?.networkFailure == true
                        ) {
                            recovered = false
                            entry.retryWebAutomatically()
                        }
                    }
            }
            launch {
                var previousReload: Int? = null
                // A grant restarts a fetch that waits out its backoff.
                combine(
                    entry.state.map { it.bootstrapReloadToken }.distinctUntilChanged(),
                    networkMonitor.network,
                    localNetworkGranted,
                ) { reload, network, _ -> reload to network }.collectLatest { (reload, network) ->
                    if (network != null &&
                        entry.key.url.isNotBlank() &&
                        entry.addressFailure == null &&
                        (previousReload != reload || entry.state.value.bootstrap !is ServiceBootstrapState.Ready)
                    ) {
                        previousReload = reload
                        entry.updateBootstrap(ServiceBootstrapState.Unvalidated())
                        // DNS and sockets can fail briefly at process start or route handover.
                        val retry = ServiceRetry("Service settings fetch", entry.key.serviceID, uses)
                        while (true) {
                            val fetched = fetchBootstrapState(entry.key.url, settingsClient)
                            entry.updateBootstrap(fetched)
                            val failure = fetched.failure ?: break
                            if ((fetched as? ServiceBootstrapState.Unvalidated)?.transient != true) {
                                retry.logFailure(failure)
                                break
                            }
                            retry.awaitNext(failure)
                        }
                    }
                }
            }
            launch {
                try {
                    combine(
                        entry.state.map { it.mayBeLocalNetworkBlock() }.distinctUntilChanged(),
                        localNetworkGranted,
                        networkMonitor.network.map { it != null }.distinctUntilChanged(),
                    ) { failed, granted, online -> failed && !granted && online }
                        .distinctUntilChanged()
                        .collectLatest { candidate ->
                            val suspect = candidate && localNetworkAccess.mayBlock(entry.key.url)
                            mutableLocalNetworkSuspects.update { if (suspect) it + entry.key else it - entry.key }
                        }
                } finally {
                    mutableLocalNetworkSuspects.update { it - entry.key }
                }
            }
            launch {
                combine(
                    entry.state,
                    entry.bearerStore.authEpoch,
                    entry.bearerStore.authReady,
                    entry.frontendPreparation.ready,
                ) { _, _, _, _ -> }.collect { retainPages() }
            }
            entry.state
                .map { Triple(it.pageRequested, it.webViewGeneration, it.webReloadToken) }
                .distinctUntilChanged()
                .collect { (requested, _, reload) ->
                    if (requested && entry.key.url.isNotBlank()) entry.page(context).load(reload)
                }
        }

    suspend fun prepareCall(
        settings: SettingsState,
        onStage: (ServiceCallStage) -> Unit,
    ): ServiceShellSession {
        onStage(ServiceCallStage.PAGE)
        start()
        val key = ServiceShellKey(settings.activeServiceId, settings.activeServiceURL)
        val current = state.first { key in it.entries }.entries
        val target = current.getValue(key)
        target.requestPage()
        // Neither the settings fetch nor, below, discovery may sit out a wait that can last minutes.
        if ((target.state.value.bootstrap as? ServiceBootstrapState.Unvalidated)?.transient == true) {
            target.reloadBootstrap()
        }
        current.values
            .filter { it.key.url.isNotBlank() && it.state.value.load != WebShellLoadState.Discarded }
            .forEach { it.requestPage() }
        val ready =
            target.state.first {
                it.load == WebShellLoadState.Ready ||
                    it.load is WebShellLoadState.Failed ||
                    it.bootstrap is ServiceBootstrapState.Error
            }
        check(
            ready.load == WebShellLoadState.Ready && ready.bootstrap !is ServiceBootstrapState.Error,
        ) { "Service page is unavailable" }
        onStage(ServiceCallStage.SIGN_IN)
        target.bearerStore.authReady.first { it }
        val identity = target.bearerStore.identityEpoch.value
        catalog.retryReconnecting(key)
        while (true) {
            onStage(ServiceCallStage.TOOLS)
            combine(catalog.state, target.bearerStore.identityEpoch) { services, epoch ->
                check(epoch == identity) { "Hosted identity changed during service preparation" }
                services[target.key]?.readiness == ServiceReadiness.READY && catalog.isReady(key)
            }.first { it }
            onStage(ServiceCallStage.FRONTEND)
            target.awaitFrontendReady(identity)
            check(entries[key] === target) { "Saved service changed during preparation" }
            if (target.isFrontendReady && catalog.isReady(key)) return target
        }
    }

    // Applies Android's memory trim [level] to the live pages.
    fun onTrimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            uiHidden = true
            retainPages()
            return
        }
        val name =
            when (level) {
                ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "TRIM_MEMORY_BACKGROUND"
                else -> "trim level $level"
            }
        entries.values
            .filter { !it.state.value.shown && it.discardable }
            .forEach { it.discard("$name discards every page not shown") }
    }

    // Discards the live pages beyond the cap and, after TRIM_MEMORY_UI_HIDDEN, the frozen ones.
    private fun retainPages() {
        val live = entries.values.filter { it.hasPage }
        if (live.any { it.state.value.shown }) uiHidden = false
        if (uiHidden) {
            live
                .filter { !it.state.value.shown && it.frozen && it.discardable }
                .forEach { it.discard("frozen after TRIM_MEMORY_UI_HIDDEN") }
        }
        val settings = state.value.settings
        val active = ServiceShellKey(settings.activeServiceId, settings.activeServiceURL)
        val ranked =
            live
                .filter { it.hasPage }
                .sortedWith(
                    compareByDescending<ServiceShellSession> { it.state.value.shown }
                        .thenByDescending { it.key == active }
                        .thenByDescending { it.lastShownAt },
                )
        if (ranked.size > 1) {
            val (cap, reason) = liveCap()
            ranked.drop(cap).filter { it.discardable }.forEach { it.discard(reason) }
        }
        scheduleFreezeCheck()
    }

    // Reads the memory signals only as a hidden page would stay live.
    private fun liveCap(): Pair<Int, String> {
        if (activityManager.isLowRamDevice) return LOW_MEMORY_LIVE_PAGE_CAP to "low-RAM device keeps 1 live page"
        val memory = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo)
        if (memory.lowMemory || memory.availMem < memory.threshold) {
            return LOW_MEMORY_LIVE_PAGE_CAP to
                "low memory keeps 1 live page: ${memory.availMem / MIB} MiB available, " +
                "threshold ${memory.threshold / MIB} MiB"
        }
        return LIVE_PAGE_CAP to "more than $LIVE_PAGE_CAP live pages"
    }

    private fun scheduleFreezeCheck() {
        freezeCheck?.cancel()
        freezeCheck = null
        if (!uiHidden) return
        val now = SystemClock.elapsedRealtime()
        val next =
            entries.values
                .mapNotNull { it.freezesAt }
                .filter { it > now }
                .minOrNull() ?: return
        freezeCheck =
            scope.launch {
                delay(next - now)
                retainPages()
            }
    }

    /** Records whether the voice of [owner] is connected, and tells the pages whether any owner's is. */
    fun setVoiceConnected(
        owner: VoiceOwner,
        connected: Boolean,
    ) {
        voiceOwners.update { if (connected) it + owner else it - owner }
        GoModeHostBridge.setVoiceConnected(voiceOwners.value.isNotEmpty())
        entries.values.forEach { it.notifyVoiceChange() }
    }

    override fun close() {
        scope.cancel()
        networkMonitor.close()
        catalog.close()
        registry.close()
    }
}
