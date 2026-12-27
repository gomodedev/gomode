// Owns saved-service authentication, navigation, page generations, bootstrap, load, and frontend tools.
//
// Each saved service has one entry keyed by service identity and URL. The entry owns in-memory
// authentication, bootstrap and load state, reload counters, and its frontend tool registration.
// Entries and their WebViews live in the application: visited services keep their pages across
// selection changes, native settings, and Activity replacement, preparing voice initializes the
// remaining saved pages, and only the selected page attaches to the screen. Deleting a service or
// replacing its URL releases its view, credentials, and pending frontend calls. Page generations
// reject callbacks from replaced or disposed WebViews.
//
// Hidden pages stay authenticated and can publish frontend declarations. Voice startup does not
// wait for a hidden page's context publication, since Blink freezes a hidden page. Native permission
// requests, file pickers, JavaScript dialogs, external windows, and cross-origin navigation require
// a selected page in a started, unlocked shell; otherwise the entry needs attention. Hidden pages
// are paused individually, except a page built after a discard until it is first attached; all
// cannot take focus, mute audio, and stop hosted camera and microphone captures, including cloned
// and removed tracks. Retention requires WebView audio muting and document-start capture-guard
// support; unsupported WebView versions fail closed with an update message. Renderer loss invalidates dispatch and releases every affected view, which may cover
// several services. Native settings shows page failures and offers Reload page, which recreates
// only that page. Manual and automatic retries, reload, and full-document navigation clear page
// access and settle pending frontend calls; SPA history changes preserve access. Catalog access
// resumes after page readiness and freshly validated authentication. Recovery does not replay
// pending tools or restore state after process death.
//
// Discarding a page releases its WebView like a reload: it clears the bearer, page access,
// and pending frontend calls. Only its frontend declarations stay, listed for the model but needing
// a page to run, and a settled cookie identity keeps native access, since cookies and the HTTP cache
// live app-wide. Requesting the page builds a fresh one, which keeps those declarations until it
// registers its own. ServiceShellOwner decides when to discard; it leaves a page that is still
// loading or signing in, since discarding it would strand its service without access. A page
// paused PAGE_FREEZE_DELAY_MS ago is frozen: Blink stops it about a minute after it is hidden
// (kStopInBackground), so it can neither sign in nor answer a tool.
//
// A frontend tool call to a discarded page rebuilds it through rebuildPage(). The new page is never
// paused before it is attached: WebView reports a never-attached, unpaused page as visible, so Blink
// runs it without a window and does not freeze it, even in a background call with no Activity. It
// still has no native UI, focus, audio, or media capture, like every hidden page. Opening the service
// attaches that page instead of building another. A call that times out or is cancelled leaves the
// page loading, so it still signs in and restores the service's access; the owner discards it later.
// A frontend tool call to a frozen page discards it first, then rebuilds it the same way. Go Mode
// does not support bearer-only services (see ServiceBearerStore): without a settled cookie identity,
// a discarded service has no MCP access or tool list, and its tools return only once its page is
// opened.
//
// The rebuilt page's first document keeps the settled cookie identity's native access while it signs
// in (see ServiceBearerStore), so the catalog keeps the service's MCP session and a frontend tool call
// waits only for the page to register its tools. An account change, a bearer, or a revocation from
// that page still ends the session, as on a live page.
//
// Frontend tools dispatch only through their owning entry while native access is ready. Not-ready
// signals, preparation-owner replacement, identity changes, page replacement, and failed main-frame
// navigation clear declarations and reject pending results. A host without MCP groups can still
// supply frontend tools once its page confirms native access; the shell invents no MCP endpoint.
// Entries share Android WebView cookies, so services on one host share a cookie identity:
// account-changing signals synchronously invalidate same-host peers, while a new page's settled
// cookie readiness establishes only its own access.
package com.fghbuild.gomode.ui.web

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.retry
import com.fghbuild.gomode.service.isServiceURL
import com.fghbuild.gomode.service.resolveNotificationURL
import com.fghbuild.gomode.ui.ServiceBootstrapState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

private const val TAG = "GoModeServiceShell"

// Blink freezes a page about a minute after it is hidden (kStopInBackground).
internal const val PAGE_FREEZE_DELAY_MS = 60_000L

internal data class ServiceShellKey(
    val serviceID: String,
    val url: String,
)

internal data class ServiceShellState(
    val bootstrap: ServiceBootstrapState = ServiceBootstrapState.Unvalidated(),
    val load: WebShellLoadState = WebShellLoadState.Loading,
    val bootstrapReloadToken: Int = 0,
    val webReloadToken: Int = 0,
    val webViewGeneration: Long = 0,
    val pageRequested: Boolean = false,
    // The live page shows in a started shell.
    val shown: Boolean = false,
    val navigationURL: String? = null,
    val attentionRequired: Boolean = false,
) {
    /** The failure this service shows: its page load's when that failed, else its voice settings'. */
    val failure: ErrorDescription?
        get() = (load as? WebShellLoadState.Failed)?.failure ?: bootstrap.failure
}

// Each saved service owns its entry. Entries do not create isolated cookie profiles: services on the same host
// share WebView cookies, whatever their scheme, port, or path, since cookies are scoped by host (RFC 6265 section 8.5).
internal class ServiceShellSession(
    val key: ServiceShellKey,
    val onSharedIdentityChanged: () -> Unit,
) {
    val bearerStore = ServiceBearerStore(key.url)
    val frontendPreparation = FrontendPreparation()
    val frontendTools = FrontendVoiceTools { isFrontendReady }

    // A saved address that an older editor accepted, such as one with port 99999, would crash WebView's origin
    // rules on every launch. Its service states an invalid address from the start and never requests a page or its
    // settings; the saved address stays, so Settings can edit or delete it.
    val addressFailure: ErrorDescription? =
        ErrorDescription(ErrorCause.INVALID_ADDRESS, key.url)
            .takeUnless { key.url.isBlank() || isServiceURL(key.url) }
    private val mutableState =
        MutableStateFlow(
            ServiceShellState(
                bootstrap =
                    addressFailure?.let { ServiceBootstrapState.Error(it) } ?: ServiceBootstrapState.Unvalidated(),
            ),
        )
    val state = mutableState.asStateFlow()
    val isFrontendReady: Boolean
        get() =
            active &&
                bearerStore.authReady.value &&
                frontendPreparation.ready.value &&
                state.value.load == WebShellLoadState.Ready

    // The frontend tools the model may see: a prepared page's, or those its discarded page left. Null
    // while a page prepares them.
    val frontendDeclarations: List<FrontendToolDeclaration>?
        get() = frontendTools.declarations.takeIf { isFrontendReady || frontendTools.needsPage }
    private var active = true
    private var automaticRetryAvailable = true
    val canRetryAutomatically: Boolean get() = active && automaticRetryAvailable
    private var pageGeneration = 0L
    private var releasePage: (() -> Unit)? = null
    private var webPage: ServiceWebPage? = null
    private var webPageGeneration = -1L

    // Elapsed realtime at which the live page was last paused while hidden; null while it shows or runs
    // unpaused, such as a rebuilt page never attached.
    private var pausedAt: Long? = null

    // Elapsed realtime at which the live page last stopped showing, or MAX_VALUE while it shows; 0 when
    // never shown. The owner keeps the most recently shown pages live.
    var lastShownAt = 0L
        private set

    // Whether this service holds a live page.
    val hasPage: Boolean get() = releasePage != null

    // Whether the live page was paused long enough for Blink to freeze it.
    val frozen: Boolean get() = freezesAt?.let { it <= SystemClock.elapsedRealtime() } == true

    // When the live, paused page freezes; null while it shows or runs unpaused.
    val freezesAt: Long? get() = pausedAt?.takeIf { hasPage }?.plus(PAGE_FREEZE_DELAY_MS)

    // Whether the owner may discard the live page: it loaded and prepared its frontend, or settled a
    // signed-out identity, or froze. A page still loading or signing in stays, so a discard cannot strand
    // its service without access; a failed page stays to show its failure.
    val discardable: Boolean
        get() =
            hasPage &&
                (
                    frozen ||
                        (
                            state.value.load == WebShellLoadState.Ready &&
                                (isFrontendReady || bearerStore.signedOut)
                        )
                )

    suspend fun awaitFrontendReady(identity: Long) {
        combine(state, bearerStore.authReady, frontendPreparation.ready, bearerStore.identityEpoch) { _, _, _, epoch ->
            check(epoch == identity) { "Hosted identity changed during frontend preparation" }
            isFrontendReady
        }.first { it }
    }

    fun page(context: Context): ServiceWebPage {
        val generation = state.value.webViewGeneration
        if (webPageGeneration != generation) {
            releasePage?.invoke()
            webPage = ServiceWebPage(context, this)
            webPageGeneration = generation
        }
        return checkNotNull(webPage)
    }

    fun setVoiceConnected(connected: Boolean) {
        webPage?.setVoiceConnected(connected)
    }

    // Requests a page for a frontend tool call of a discarded one, then returns what [ready] returns once
    // the call can dispatch. The page stays requested when the call ends first, so it still signs in.
    suspend fun <T> rebuildPage(ready: suspend () -> T): T {
        check(active && frontendTools.needsPage) { "No discarded page to rebuild" }
        val started = SystemClock.elapsedRealtime()
        requestPage()
        return ready().also {
            val elapsed = SystemClock.elapsedRealtime() - started
            Log.i(TAG, "Rebuilt ${key.serviceID} page for a frontend tool in $elapsed ms")
        }
    }

    // Called by the live page when it shows or hides; [paused] when hiding paused it.
    fun pageVisibilityChanged(
        visible: Boolean,
        paused: Boolean,
    ) {
        val now = SystemClock.elapsedRealtime()
        if (state.value.shown || visible) lastShownAt = if (visible) Long.MAX_VALUE else now
        pausedAt = if (paused) pausedAt ?: now else null
        mutableState.update { it.copy(shown = visible) }
    }

    fun ownPage(release: () -> Unit) {
        releasePage = release
    }

    fun requireAttention() {
        mutableState.update { it.copy(attentionRequired = true) }
    }

    fun acknowledgeAttention() {
        mutableState.update { it.copy(attentionRequired = false) }
    }

    fun invalidateSharedIdentity() {
        frontendPreparation.invalidateIdentity()
        bearerStore.invalidateIdentity(accountChanged = true)
        frontendTools.clear()
        requireAttention()
        updateLoad(WebShellLoadState.Failed(ErrorDescription(ErrorCause.ACCOUNT_CHANGED)))
    }

    fun rendererLost() {
        pageUnavailable(ErrorDescription(ErrorCause.PAGE_STOPPED))
    }

    fun pageUnavailable(failure: ErrorDescription) {
        frontendPreparation.navigate()
        bearerStore.invalidateIdentity()
        frontendTools.clear()
        requireAttention()
        closePage(pageGeneration)
        updateLoad(WebShellLoadState.Failed(failure, recreatePage = true))
        val release = releasePage
        releasePage = null
        release?.invoke()
    }

    fun updateBootstrap(state: ServiceBootstrapState) {
        mutableState.update { it.copy(bootstrap = state) }
    }

    fun updateLoad(state: WebShellLoadState) {
        mutableState.update { it.copy(load = state) }
    }

    fun reloadBootstrap() {
        mutableState.update { it.copy(bootstrapReloadToken = it.bootstrapReloadToken + 1) }
    }

    fun requestPage() {
        if (active && addressFailure == null) mutableState.update { it.copy(pageRequested = true) }
    }

    fun navigate(url: String) {
        if (!active || addressFailure != null) return
        val target = requireNotNull(resolveNotificationURL(key.url, url)) { "Destination is outside this service" }
        resetAutomaticRetryBudget()
        invalidatePageAuthentication()
        mutableState.update {
            it.copy(navigationURL = target, webReloadToken = it.webReloadToken + 1, pageRequested = true)
        }
    }

    fun consumeNavigationURL(): String? {
        val url = mutableState.value.navigationURL
        mutableState.update { it.copy(navigationURL = null) }
        return url
    }

    fun resetAutomaticRetryBudget() {
        automaticRetryAvailable = true
    }

    fun consumeAutomaticRetry(): Boolean {
        if (!canRetryAutomatically) return false
        automaticRetryAvailable = false
        return true
    }

    fun reloadWeb() = requestReload(automatic = false)

    fun retryWebAutomatically() = requestReload(automatic = true)

    private fun requestReload(automatic: Boolean) {
        if (!active || (mutableState.value.load as? WebShellLoadState.Failed)?.failure?.cause?.retry == false) return
        if (automatic) {
            if (!consumeAutomaticRetry()) return
        } else {
            resetAutomaticRetryBudget()
        }
        invalidatePageAuthentication()
        mutableState.update { state ->
            val failure = state.load as? WebShellLoadState.Failed
            if (failure?.failure?.cause?.retry == false) return@update state
            if (failure?.recreatePage == true) {
                state.copy(
                    load = WebShellLoadState.Reconnecting,
                    attentionRequired = false,
                    webViewGeneration = state.webViewGeneration + 1,
                    pageRequested = true,
                )
            } else {
                state.copy(
                    load = WebShellLoadState.Reconnecting,
                    webReloadToken = state.webReloadToken + 1,
                    pageRequested = true,
                )
            }
        }
    }

    // A trusted main-frame document started: it must prepare its frontend anew, and validate access
    // independently of the account pinned by voice unless it replaces a discarded page.
    fun startDocument() {
        frontendPreparation.navigate()
        bearerStore.startDocument()
        frontendTools.retirePage()
    }

    // Every replacement document must validate access independently of the account pinned by voice.
    fun invalidatePageAuthentication() {
        frontendPreparation.navigate()
        bearerStore.invalidateIdentity()
        frontendTools.retirePage()
    }

    fun reloadPage(reload: () -> Unit) {
        if (!active) return
        invalidatePageAuthentication()
        reload()
    }

    fun openPage(): Long {
        frontendPreparation.navigate()
        frontendTools.retirePage()
        pageGeneration++
        return pageGeneration
    }

    fun isCurrentPage(generation: Long): Boolean = active && pageGeneration == generation

    fun closePage(generation: Long) {
        if (!isCurrentPage(generation)) return
        frontendPreparation.navigate()
        pageGeneration++
        frontendTools.clear()
        val release = releasePage
        releasePage = null
        release?.invoke()
    }

    // A no-op without a live page. Declarations stay from a prepared page, or from a discarded one while
    // its replacement prepares. [reason] is logged, so a device run can follow the retention policy.
    fun discard(reason: String) {
        if (!active) return
        val release = releasePage ?: return
        Log.i(TAG, "Discarded ${key.serviceID} page: $reason")
        val retain = isFrontendReady || frontendTools.needsPage
        frontendPreparation.navigate()
        bearerStore.discard()
        if (retain) frontendTools.discard() else frontendTools.clear()
        pageGeneration++
        releasePage = null
        webPage = null
        pausedAt = null
        if (state.value.shown) lastShownAt = SystemClock.elapsedRealtime()
        mutableState.update {
            it.copy(
                load = WebShellLoadState.Discarded,
                webViewGeneration = it.webViewGeneration + 1,
                pageRequested = false,
                shown = false,
                attentionRequired = false,
            )
        }
        release()
    }

    fun invalidateIdentity() {
        frontendPreparation.invalidateIdentity()
        frontendTools.clear()
    }

    fun close() {
        frontendPreparation.navigate()
        active = false
        pageGeneration++
        bearerStore.deactivate()
        frontendTools.clear()
        val release = releasePage
        releasePage = null
        release?.invoke()
    }
}

// Application-owned entries share cookies by host, but never native authorization or page ownership.
internal class ServiceShellRegistry {
    private val entries = linkedMapOf<ServiceShellKey, ServiceShellSession>()

    fun reconcile(keys: Set<ServiceShellKey>): Map<ServiceShellKey, ServiceShellSession> {
        entries.keys.filter { it !in keys }.forEach { entries.remove(it)?.close() }
        keys.forEach { key ->
            entries.getOrPut(key) {
                ServiceShellSession(key) {
                    entries[key]?.let(::invalidateSharedCookies)
                }
            }
        }
        return entries.toMap()
    }

    // An account change on one page changes the cookies every service on its host reads.
    fun invalidateSharedCookies(source: ServiceShellSession) {
        val host =
            source.key.url
                .toUri()
                .host ?: return
        entries.values
            .filter {
                it !== source &&
                    it.key.url
                        .toUri()
                        .host
                        .equals(host, ignoreCase = true)
            }.forEach { it.invalidateSharedIdentity() }
    }

    fun close() {
        entries.values.forEach { it.close() }
        entries.clear()
    }
}
