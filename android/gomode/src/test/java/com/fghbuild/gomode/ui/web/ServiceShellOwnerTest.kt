// Verifies bounded page and manifest recovery across startup failures and route changes, and live-page retention.
package com.fghbuild.gomode.ui.web

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.net.ConnectivityManager
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.service.ServiceCatalogTest
import com.fghbuild.gomode.service.ServiceReadiness
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.ServiceBootstrapState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ServiceShellOwnerTest {
    @Test
    fun networkRetriesLateFailuresOncePerRouteAndPreservesHealthyPages() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val context = RuntimeEnvironment.getApplication()
            val owner =
                ServiceShellOwner(
                    context,
                    SettingsRepository(MemoryPreferences(), backgroundScope),
                    glassesExtensions = { null },
                )
            val connectivity = shadowOf(context.getSystemService(ConnectivityManager::class.java))
            try {
                owner.start()
                runCurrent()
                val entry = owner.entries.values.single()
                entry.updateLoad(WebShellLoadState.Ready)
                val callback = connectivity.networkCallbacks.single()
                callback.onBlockedStatusChanged(ShadowNetwork.newInstance(41), false)
                runCurrent()
                assertEquals(0, entry.state.value.webReloadToken)
                entry.updateLoad(
                    WebShellLoadState.Failed(ErrorDescription(ErrorCause.NETWORK), networkFailure = true),
                )
                runCurrent()
                assertEquals(1, entry.state.value.webReloadToken)
                entry.updateLoad(
                    WebShellLoadState.Failed(ErrorDescription(ErrorCause.NETWORK), networkFailure = true),
                )
                runCurrent()
                assertEquals(1, entry.state.value.webReloadToken)
                callback.onBlockedStatusChanged(ShadowNetwork.newInstance(42), false)
                runCurrent()
                assertEquals(2, entry.state.value.webReloadToken)
                entry.updateLoad(WebShellLoadState.Failed(ErrorDescription(ErrorCause.ACCOUNT_CHANGED)))
                callback.onBlockedStatusChanged(ShadowNetwork.newInstance(43), false)
                runCurrent()
                assertEquals(2, entry.state.value.webReloadToken)
            } finally {
                owner.close()
                Dispatchers.resetMain()
            }
            assertTrue(connectivity.networkCallbacks.isEmpty())
        }

    // A cold start can fail its first page load on an unchanged route, for example right after an install.
    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun validatedBootstrapRetriesAColdStartPageFailureOnce() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val server = MockWebServer()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            server.enqueue(MockResponse().setBody(SETTINGS_JSON))
            server.start()
            val context = RuntimeEnvironment.getApplication()
            val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
            val owner = ServiceShellOwner(context, settings, glassesExtensions = { null })
            try {
                settings.addService("Service", server.url("/").toString())
                owner.start()
                val entry =
                    owner.state
                        .map { snapshot -> snapshot.entries.values.singleOrNull { it.key.url.isNotBlank() } }
                        .filterNotNull()
                        .first()
                entry.updateLoad(
                    WebShellLoadState.Failed(ErrorDescription(ErrorCause.NETWORK), networkFailure = true),
                )
                runCurrent()
                assertEquals("no evidence yet that the service is reachable", 0, entry.state.value.webReloadToken)
                entry.state.first { it.bootstrap is ServiceBootstrapState.Ready }
                runCurrent()
                assertEquals(1, entry.state.value.webReloadToken)
                entry.updateLoad(
                    WebShellLoadState.Failed(ErrorDescription(ErrorCause.NETWORK), networkFailure = true),
                )
                runCurrent()
                assertEquals("one retry per validation", 1, entry.state.value.webReloadToken)
                entry.updateLoad(WebShellLoadState.Ready)
                entry.reloadWeb()
                runCurrent()
                assertEquals(2, entry.state.value.webReloadToken)
                entry.updateLoad(
                    WebShellLoadState.Failed(ErrorDescription(ErrorCause.NETWORK), networkFailure = true),
                )
                runCurrent()
                assertEquals("a manual reload is not reachability evidence", 2, entry.state.value.webReloadToken)
                assertEquals(2, server.requestCount)
            } finally {
                owner.close()
                server.shutdown()
                Dispatchers.resetMain()
            }
        }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun pageLoadAfterValidatedBootstrapSpendsItsRetry() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val server = MockWebServer()
            server.enqueue(MockResponse().setBody(SETTINGS_JSON))
            server.start()
            val context = RuntimeEnvironment.getApplication()
            val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
            val owner = ServiceShellOwner(context, settings, glassesExtensions = { null })
            try {
                settings.addService("Service", server.url("/").toString())
                owner.start()
                val entry =
                    owner.state
                        .map { snapshot -> snapshot.entries.values.singleOrNull { it.key.url.isNotBlank() } }
                        .filterNotNull()
                        .first()
                entry.state.first { it.bootstrap is ServiceBootstrapState.Ready }
                runCurrent()
                entry.updateLoad(WebShellLoadState.Ready)
                runCurrent()
                entry.reloadWeb()
                runCurrent()
                assertEquals(1, entry.state.value.webReloadToken)
                entry.updateLoad(
                    WebShellLoadState.Failed(ErrorDescription(ErrorCause.NETWORK), networkFailure = true),
                )
                runCurrent()
                assertEquals("the earlier validation was spent by the load", 1, entry.state.value.webReloadToken)
            } finally {
                owner.close()
                server.shutdown()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun bootstrapRetriesTransientFailuresWithBackoffUntilAFinalAnswer() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val server = MockWebServer()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(401))
            server.start()
            val context = RuntimeEnvironment.getApplication()
            val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
            val owner = ServiceShellOwner(context, settings, glassesExtensions = { null })
            try {
                settings.addService("Service", server.url("/").toString())
                owner.start()
                val entry =
                    owner.state
                        .map { snapshot -> snapshot.entries.values.singleOrNull { it.key.url.isNotBlank() } }
                        .filterNotNull()
                        .first()
                val final =
                    entry.state
                        .map { it.bootstrap }
                        .filterIsInstance<ServiceBootstrapState.Unvalidated>()
                        .first { it.failure?.server?.status == 401 }
                assertFalse(final.transient)
                assertEquals(3, server.requestCount)
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals("a final answer stops automatic retries", 3, server.requestCount)
            } finally {
                owner.close()
                server.shutdown()
                Dispatchers.resetMain()
            }
        }

    // A cold start can fetch settings before Android grants the process network access.
    @Test
    fun unblockedRouteRefetchesSettingsWithoutWaitingForBackoff() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val server = MockWebServer()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            server.enqueue(MockResponse().setBody(SETTINGS_JSON))
            server.start()
            val context = RuntimeEnvironment.getApplication()
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val connectivity = shadowOf(manager)
            val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
            val owner = ServiceShellOwner(context, settings, glassesExtensions = { null })
            try {
                settings.addService("Service", server.url("/").toString())
                owner.start()
                val entry =
                    owner.state
                        .map { snapshot -> snapshot.entries.values.singleOrNull { it.key.url.isNotBlank() } }
                        .filterNotNull()
                        .first()
                entry.state.first { (it.bootstrap as? ServiceBootstrapState.Unvalidated)?.transient == true }
                val callback = connectivity.networkCallbacks.single()
                val network = requireNotNull(manager.activeNetwork)
                callback.onBlockedStatusChanged(network, true)
                runCurrent()
                callback.onBlockedStatusChanged(network, false)
                entry.state.first { it.bootstrap is ServiceBootstrapState.Ready }
                assertTrue("refetched after ${currentTime}ms", currentTime < 1_000)
                assertEquals(2, server.requestCount)
            } finally {
                owner.close()
                server.shutdown()
                Dispatchers.resetMain()
            }
        }

    // Android blocks a local service until the user grants access; a grant is evidence, as a new route is.
    @Test
    fun aLocalNetworkGrantReloadsAFailedPageAndRefetchesSettingsWithoutWaitingForBackoff() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val server = MockWebServer()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            server.enqueue(MockResponse().setBody(SETTINGS_JSON))
            server.start()
            val context = RuntimeEnvironment.getApplication()
            val access = (context as GoModeApplication).localNetworkAccess
            val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
            val owner = ServiceShellOwner(context, settings, glassesExtensions = { null })
            try {
                settings.addService("Service", server.url("/").toString())
                owner.start()
                val entry =
                    owner.state
                        .map { snapshot -> snapshot.entries.values.singleOrNull { it.key.url.isNotBlank() } }
                        .filterNotNull()
                        .first()
                entry.state.first { (it.bootstrap as? ServiceBootstrapState.Unvalidated)?.transient == true }
                entry.updateLoad(
                    WebShellLoadState.Failed(ErrorDescription(ErrorCause.NETWORK), networkFailure = true),
                )
                runCurrent()
                assertEquals(0, entry.state.value.webReloadToken)
                shadowOf(context).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
                access.refresh()
                runCurrent()
                assertEquals(1, entry.state.value.webReloadToken)
                entry.state.first { it.bootstrap is ServiceBootstrapState.Ready }
                assertTrue("refetched after ${currentTime}ms", currentTime < 1_000)
                assertEquals(2, server.requestCount)
            } finally {
                owner.close()
                server.shutdown()
                Dispatchers.resetMain()
            }
        }

    // Android holds a blocked connect until TCP retransmits it, so a grant restarts a load still in flight.
    @Test
    @Config(shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class])
    fun aLocalNetworkGrantRestartsAPageStillLoading() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val server = MockWebServer()
            server.enqueue(MockResponse().setBody(SETTINGS_JSON))
            server.start()
            val context = RuntimeEnvironment.getApplication()
            val access = (context as GoModeApplication).localNetworkAccess
            val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
            val owner = ServiceShellOwner(context, settings, glassesExtensions = { null })
            try {
                settings.addService("Service", server.url("/").toString())
                owner.start()
                val entry =
                    owner.state
                        .map { snapshot -> snapshot.entries.values.singleOrNull { it.key.url.isNotBlank() } }
                        .filterNotNull()
                        .first()
                entry.state.first { it.bootstrap is ServiceBootstrapState.Ready }
                entry.requestPage()
                entry.updateLoad(WebShellLoadState.Loading)
                runCurrent()
                val loading = entry.state.value.webReloadToken
                shadowOf(context).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
                access.refresh()
                runCurrent()
                assertEquals(loading + 1, entry.state.value.webReloadToken)
                // A page that has loaded keeps its document.
                entry.updateLoad(WebShellLoadState.Ready)
                shadowOf(context).denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
                access.refresh()
                runCurrent()
                shadowOf(context).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
                access.refresh()
                runCurrent()
                assertEquals(loading + 1, entry.state.value.webReloadToken)
            } finally {
                owner.close()
                server.shutdown()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun aLocalNetworkGrantReconnectsTheCatalog() =
        runTest {
            ServiceCatalogTest.Fixture("Grant").use { fixture ->
                withMcpService(fixture) { owner, _, entry ->
                    val context = RuntimeEnvironment.getApplication()
                    owner.catalog.state.first { it[entry.key]?.readiness == ServiceReadiness.READY }
                    val before = checkNotNull(owner.catalog.authorization(entry.key))
                    shadowOf(context).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
                    (context as GoModeApplication).localNetworkAccess.refresh()
                    owner.catalog.state.first {
                        val now = owner.catalog.authorization(entry.key)
                        it[entry.key]?.readiness == ServiceReadiness.READY && now != null && now !== before
                    }
                }
            }
        }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun aCallRetriesAServiceThatWaitsOutAFailure() =
        runTest {
            ServiceCatalogTest.Fixture("Waiting").use { fixture ->
                fixture.failDiscovery = true
                fixture.discoveryFailure = MockResponse().setResponseCode(429).setHeader("Retry-After", "3600")
                withMcpService(fixture) { owner, settings, entry ->
                    // A call requests the page, whose first load drops the sign-in.
                    entry.requestPage()
                    runCurrent()
                    prepareSignedInPage(entry, bearer = "token")
                    owner.catalog.state.first { it[entry.key]?.readiness == ServiceReadiness.RECONNECTING }
                    fixture.failDiscovery = false
                    val started = currentTime
                    assertEquals(entry, owner.prepareCall(settings.settings.value) {})
                    assertTrue("waited ${currentTime - started} ms", currentTime - started < 3_600_000)
                }
            }
        }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun openingGoModeOrConnectingVoiceRetriesAServiceThatWaitsOutAFailure() =
        runTest {
            val uses =
                listOf<(ServiceShellOwner) -> Unit>(
                    { it.setVoiceConnected(VoiceOwner.GLASSES, true) },
                    { Robolectric.buildActivity(Activity::class.java).setup() },
                    // While the Activity stays open.
                    { it.setVoiceConnected(VoiceOwner.SHELL, true) },
                )
            for (use in uses) {
                ServiceCatalogTest.Fixture("Waiting").use { fixture ->
                    fixture.failDiscovery = true
                    fixture.discoveryFailure = MockResponse().setResponseCode(404)
                    withMcpService(fixture) { owner, _, entry ->
                        // The wait after the eleventh failed attempt lasts 10 minutes.
                        while (fixture.requests.count { it.getHeader("Mcp-Method") == "server/discover" } < 11) {
                            delay(1_000)
                        }
                        owner.catalog.state.first { it[entry.key]?.readiness == ServiceReadiness.RECONNECTING }
                        fixture.failDiscovery = false
                        val started = currentTime
                        use(owner)
                        owner.catalog.state.first { it[entry.key]?.readiness == ServiceReadiness.READY }
                        assertTrue("waited ${currentTime - started} ms", currentTime - started < 500_000)
                    }
                }
            }
        }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun aCallFetchesSettingsThatWaitOutAFailure() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val server = MockWebServer()
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "3600"))
            server.enqueue(MockResponse().setBody(SETTINGS_JSON))
            server.start()
            val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
            val owner = ServiceShellOwner(RuntimeEnvironment.getApplication(), settings, glassesExtensions = { null })
            try {
                val id = settings.addService("Service", server.url("/").toString())
                owner.start()
                val entry =
                    owner.state
                        .map { snapshot -> snapshot.entries.values.singleOrNull { it.key.serviceID == id } }
                        .filterNotNull()
                        .first()
                entry.state.first { it.bootstrap.failure != null }
                val started = currentTime
                val call = launch { owner.prepareCall(settings.settings.value) {} }
                entry.state.first { it.bootstrap is ServiceBootstrapState.Ready }
                assertTrue("waited ${currentTime - started} ms", currentTime - started < 3_600_000)
                call.cancelAndJoin()
            } finally {
                owner.close()
                server.shutdown()
                Dispatchers.resetMain()
            }
        }

    // The shell shows no session of the glasses, and reports its own voice as disconnected each time it opens.
    @Test
    fun oneOwnersVoiceStaysConnectedWhileAnotherReportsNone() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
            val owner = ServiceShellOwner(RuntimeEnvironment.getApplication(), settings, glassesExtensions = { null })
            try {
                owner.setVoiceConnected(VoiceOwner.GLASSES, true)
                owner.setVoiceConnected(VoiceOwner.SHELL, false)
                assertTrue(GoModeHostBridge().isVoiceConnected())
                owner.setVoiceConnected(VoiceOwner.GLASSES, false)
                assertFalse(GoModeHostBridge().isVoiceConnected())
            } finally {
                owner.close()
                Dispatchers.resetMain()
            }
        }

    // Runs [block] with one saved service, whose page is ready and signed in and whose MCP endpoint is [fixture]'s.
    private suspend fun TestScope.withMcpService(
        fixture: ServiceCatalogTest.Fixture,
        block: suspend (ServiceShellOwner, SettingsRepository, ServiceShellSession) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val mcp = fixture.server.dispatcher
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    if (request.path == "/.well-known/gomode.json") {
                        MockResponse().setBody(MCP_SETTINGS_JSON)
                    } else {
                        mcp.dispatch(request)
                    }
            }
        server.start()
        val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
        val owner = ServiceShellOwner(RuntimeEnvironment.getApplication(), settings, glassesExtensions = { null })
        try {
            settings.addService("Service", server.url("/").toString())
            owner.start()
            val entry =
                owner.state
                    .map { snapshot -> snapshot.entries.values.singleOrNull { it.key.url.isNotBlank() } }
                    .filterNotNull()
                    .first()
            entry.state.first { it.bootstrap is ServiceBootstrapState.Ready }
            prepareSignedInPage(entry, bearer = "token")
            block(owner, settings, entry)
        } finally {
            owner.close()
            server.shutdown()
            Dispatchers.resetMain()
        }
    }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun theCapKeepsTheShownPageAndTheMostRecentlyShown() =
        runTest {
            livePages().use { pages ->
                pages.showInOrder()
                pages.settleAll()
                assertEquals(pages.entries.takeLast(3), pages.live())
                pages.entries.take(2).forEach { assertEquals(WebShellLoadState.Discarded, it.state.value.load) }
            }
        }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun aLowRamDeviceOrLowMemoryKeepsOnlyTheShownPage() =
        runTest {
            val manager = shadowOf(RuntimeEnvironment.getApplication().getSystemService(ActivityManager::class.java))
            val lowMemory =
                listOf(
                    { manager.setIsLowRamDevice(true) },
                    { manager.setMemoryInfo(ActivityManager.MemoryInfo().apply { lowMemory = true }) },
                    {
                        manager.setMemoryInfo(
                            ActivityManager.MemoryInfo().apply {
                                availMem = 100
                                threshold = 200
                            },
                        )
                    },
                )
            for (signal in lowMemory) {
                signal()
                livePages().use { pages ->
                    pages.showInOrder()
                    pages.settleAll()
                    assertEquals(listOf(pages.shown), pages.live())
                }
                manager.setIsLowRamDevice(false)
                manager.setMemoryInfo(ActivityManager.MemoryInfo())
            }
        }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun aTimedOutRebuildKeepsItsPageUntilItSignsIn() =
        runTest {
            val manager = shadowOf(RuntimeEnvironment.getApplication().getSystemService(ActivityManager::class.java))
            manager.setIsLowRamDevice(true)
            try {
                livePages().use { pages ->
                    pages.showInOrder()
                    pages.settleAll()
                    val rebuilt = pages.entries.first()
                    assertTrue(rebuilt.frontendTools.needsPage)
                    launch { rebuilt.rebuildPage { awaitCancellation() } }.also {
                        runCurrent()
                        it.cancelAndJoin()
                    }
                    runCurrent()
                    assertEquals(listOf(rebuilt, pages.shown), pages.live().sortedBy { pages.entries.indexOf(it) })
                    rebuilt.updateLoad(WebShellLoadState.Ready)
                    runCurrent()
                    assertTrue("a loaded page signing in stays", rebuilt.hasPage)
                    prepareSignedInPage(rebuilt)
                    runCurrent()
                    assertEquals(listOf(pages.shown), pages.live())
                }
            } finally {
                manager.setIsLowRamDevice(false)
            }
        }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun backgroundAndRunningTrimLevelsDiscardEveryPageNotShown() =
        runTest {
            @Suppress("DEPRECATION") // Android 13, this app's minSdk, still delivers the running levels.
            val levels =
                listOf(
                    ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
                    ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
                    ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
                )
            for (level in levels) {
                livePages().use { pages ->
                    pages.showInOrder()
                    pages.settleAll()
                    val loading = pages.entries.first()
                    loading.requestPage()
                    runCurrent()
                    assertTrue(loading.hasPage)
                    pages.owner.onTrimMemory(level)
                    assertEquals("level $level", listOf(loading, pages.shown), pages.live())
                }
            }
        }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun uiHiddenDiscardsHiddenPagesAsTheyFreezeUntilAPageShows() =
        runTest {
            livePages().use { pages ->
                pages.showInOrder()
                pages.settleAll()
                val (oldest, recent, shown) = pages.live()
                // Go Mode leaves the screen.
                pages.hide(shown)
                pages.owner.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                assertEquals("no hidden page froze yet", 3, pages.live().size)
                // The older hidden pages freeze first; the page shown last freezes a second later.
                pages.elapse(PAGE_FREEZE_DELAY_MS - 1_000)
                assertEquals(listOf(shown), pages.live())
                assertEquals(WebShellLoadState.Discarded, oldest.state.value.load)
                assertEquals(WebShellLoadState.Discarded, recent.state.value.load)

                pages.show(shown)
                pages.hide(shown)
                pages.elapse(PAGE_FREEZE_DELAY_MS)
                assertEquals("showing a page ends the trim", listOf(shown), pages.live())
            }
        }

    @Test
    @Config(
        shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class],
        instrumentedPackages = ["androidx.webkit"],
    )
    fun voicePreparationLeavesDiscardedPagesAlone() =
        runTest {
            livePages().use { pages ->
                pages.showInOrder()
                pages.settleAll()
                pages.owner.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
                val discarded = pages.entries.dropLast(1)
                discarded.forEach { assertEquals(WebShellLoadState.Discarded, it.state.value.load) }
                val preparation =
                    launch { pages.owner.prepareCall(pages.settings.settings.value) {} }
                runCurrent()
                discarded.forEach {
                    assertFalse(it.state.value.pageRequested)
                    assertFalse(it.hasPage)
                }
                assertTrue(pages.shown.hasPage)
                preparation.cancelAndJoin()
            }
        }

    // Five saved services, each with a page the owner built; the last one is active.
    private suspend fun TestScope.livePages(): LivePages {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(SETTINGS_JSON)
            }
        server.start()
        val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
        val ids = (0 until 5).map { settings.addService("Service $it", server.url("/$it/").toString()) }
        settings.switchService(ids.last())
        settings.settings.first { it.activeServiceId == ids.last() && it.services.size == ids.size }
        val owner = ServiceShellOwner(RuntimeEnvironment.getApplication(), settings, glassesExtensions = { null })
        owner.start()
        runCurrent()
        val entries = ids.map { id -> owner.entries.values.single { it.key.serviceID == id } }
        entries.forEach { it.requestPage() }
        runCurrent()
        check(entries.all { it.hasPage })
        return LivePages(this, server, settings, owner, entries)
    }

    private class LivePages(
        private val test: TestScope,
        private val server: MockWebServer,
        val settings: SettingsRepository,
        val owner: ServiceShellOwner,
        val entries: List<ServiceShellSession>,
    ) : AutoCloseable {
        private val context = RuntimeEnvironment.getApplication()
        private val attachments = mutableMapOf<ServiceShellSession, Any>()

        val shown get() = entries.last()

        // Shows each page a second after the previous one, leaving the last one shown.
        fun showInOrder() {
            entries.forEach { entry ->
                ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
                show(entry)
                if (entry !== shown) hide(entry)
            }
        }

        fun show(entry: ServiceShellSession) {
            val attachment = attachments.getOrPut(entry) { Any() }
            val page = entry.page(context)
            page.attach(attachment, context, WebMediaPermissions(context), {}, {}, {}, {})
            page.setHostVisible(attachment, true)
            test.runCurrent()
        }

        fun hide(entry: ServiceShellSession) {
            entry.page(context).setHostVisible(attachments.getValue(entry), false)
            test.runCurrent()
        }

        fun settleAll() {
            entries.forEach(::prepareSignedInPage)
            test.runCurrent()
        }

        // Advances the clock Blink and the owner read.
        fun elapse(ms: Long) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
            test.advanceTimeBy(ms)
            test.runCurrent()
        }

        // The services holding a live page, in saved order.
        fun live() = entries.filter { it.hasPage }

        override fun close() {
            owner.close()
            server.shutdown()
            Dispatchers.resetMain()
        }
    }

    private companion object {
        const val MCP_SETTINGS_JSON = """
            {
              "service": "generic",
              "apiVersion": 1,
              "webShell": {
                "bridgeVersion": 3,
                "toolGroups": [
                  {"name": "fixture", "endpoint": "/mcp", "protocolVersion": "2026-07-28", "authRequired": true}
                ],
                "voiceGateway": {"required": false}
              }
            }
        """
        const val SETTINGS_JSON = """
            {
              "service": "generic",
              "serviceVersion": "1",
              "apiVersion": 1,
              "webShell": {"bridgeVersion": 3, "toolGroups": [], "voiceGateway": {"required": false}}
            }
        """
    }
}
