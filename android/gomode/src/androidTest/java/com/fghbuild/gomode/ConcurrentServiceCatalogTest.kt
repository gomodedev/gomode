// Emulator coverage for concurrent service streams, native alerts, and retained-page tool routing.
package com.fghbuild.gomode

import android.Manifest
import android.app.NotificationManager
import android.net.Uri
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.fghbuild.gomode.sdk.v1.Settings
import com.fghbuild.gomode.sdk.v1.ToolGroup
import com.fghbuild.gomode.sdk.v1.VoiceGatewaySettings
import com.fghbuild.gomode.sdk.v1.WebShellSettings
import com.fghbuild.gomode.service.CatalogNotification
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceReadiness
import com.fghbuild.gomode.ui.ServiceBootstrapState
import com.fghbuild.gomode.ui.ServiceNotifications
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.WebShellScreen
import com.fghbuild.gomode.voice.McpToolResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ConcurrentServiceCatalogTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val notificationPermissionRule: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    @Test
    fun visibleServiceAlertsAreSuppressedButOtherServicesAndBackgroundAlertsAreDelivered() {
        ParticipantFixture("A", liveNotifications = true).use { first ->
            ParticipantFixture("B", liveNotifications = true).use { second ->
                val entries = listOf(first.entry("a"), second.entry("b"))
                val manager = composeRule.activity.getSystemService(NotificationManager::class.java)
                manager.cancelAll()
                lateinit var catalog: ServiceCatalog
                val observed = CopyOnWriteArrayList<CatalogNotification>()
                var serviceVisible by mutableStateOf(true)
                var voiceActive by mutableStateOf(false)
                val voiceAlerts = CopyOnWriteArrayList<CatalogNotification>()
                composeRule.setContent {
                    val scope = rememberCoroutineScope()
                    catalog = remember { ServiceCatalog(scope, glassesExtensions = { null }) }
                    catalog.reconcile(entries.associateBy { it.key }, mapOf("a" to " Alpha ", "b" to " Beta "))
                    ServiceNotifications(
                        catalog,
                        entries.first().key,
                        serviceVisible,
                        voiceActive,
                        entries.map { it.key }.toSet(),
                        onVoiceNotification = { voiceAlerts += it },
                    )
                    DisposableEffect(catalog) {
                        val job = scope.launch { catalog.notifications.collect { observed += it } }
                        onDispose {
                            job.cancel()
                            catalog.close()
                            entries.forEach { it.close() }
                            manager.cancelAll()
                        }
                    }
                    entries.forEach { entry ->
                        WebShellScreen(
                            voiceConnected = false,
                            visible = entry === entries.first(),
                            reloadToken = 0,
                            serviceSession = entry,
                            onAuthInvalidated = {},
                        )
                    }
                }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    catalog.state.value.values
                        .count { it.readiness == ServiceReadiness.READY } == 2 &&
                        first.streams.get() >= 1 &&
                        second.streams.get() >= 1
                }
                val identities = entries.map { it.bearerStore.identityEpoch.value }
                val streamCounts = first.streams.get() to second.streams.get()
                composeRule.runOnIdle { catalog.networkChanged(false) }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    catalog.state.value.values
                        .all { it.readiness == ServiceReadiness.RECONNECTING }
                }
                composeRule.runOnIdle { catalog.networkChanged(true) }
                // These fixtures send no initial_state, so each restarted monitor's first read is its
                // baseline, and alerts it holds are never announced. That read can finish after the
                // stream opens; changing the alerts before it finishes would hide them.
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    catalog.state.value.values
                        .all { it.readiness == ServiceReadiness.READY && it.monitoring.activeNotifications != null } &&
                        first.streams.get() > streamCounts.first &&
                        second.streams.get() > streamCounts.second
                }
                composeRule.runOnIdle {
                    assertEquals(identities, entries.map { it.bearerStore.identityEpoch.value })
                    assertTrue(entries.all { it.state.value.load == WebShellLoadState.Ready })
                }
                first.notificationVersion.set(1)
                second.notificationVersion.set(1)
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    observed.map { it.source }.toSet() == entries.map { it.key }.toSet() &&
                        manager.serviceAlerts.size == 1
                }
                composeRule.runOnIdle {
                    assertEquals(
                        "Beta: Ready",
                        manager.serviceAlerts
                            .single()
                            .notification.extras
                            .getString("android.title"),
                    )
                    serviceVisible = false // Native settings hides the selected service.
                }
                // Delivery reads visibility and voice through rememberUpdatedState; recompose first.
                composeRule.waitForIdle()
                first.notificationVersion.set(2)
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { manager.serviceAlerts.size == 2 }
                composeRule.runOnIdle { serviceVisible = true }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { manager.serviceAlerts.size == 1 }
                composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                first.notificationVersion.set(3)
                // Compose's idling API waits for a resumed Activity; poll the platform while stopped.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (manager.serviceAlerts.size != 2 && System.nanoTime() < deadline) {
                    composeRule.mainClock.advanceTimeByFrame()
                    Thread.sleep(50)
                }
                assertEquals(2, manager.serviceAlerts.size)
                composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { manager.serviceAlerts.size == 1 }
                second.notificationTitle.set("Task #2 has a question")
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    catalog.state.value[entries[1].key]
                        ?.monitoring
                        ?.activeNotifications
                        ?.singleOrNull()
                        ?.title ==
                        "Beta: Task #2 has a question"
                }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    manager.serviceAlerts
                        .singleOrNull()
                        ?.notification
                        ?.extras
                        ?.getString("android.title") ==
                        "Beta: Task #2 has a question"
                }
                assertTrue(
                    manager.serviceAlerts
                        .single()
                        .notification.flags and
                        android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0,
                )
                // Resolved work on the other service also retracts its already-posted alert.
                second.notificationVersion.set(0)
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { manager.serviceAlerts.isEmpty() }
                second.notificationVersion.set(2)
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { manager.serviceAlerts.size == 1 }
                composeRule.runOnIdle { voiceActive = true }
                composeRule.waitForIdle()
                first.notificationVersion.set(4)
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { voiceAlerts.size == 1 }
                assertEquals(entries.first().key, voiceAlerts.single().source)
                assertEquals(1, manager.serviceAlerts.size)
                composeRule.runOnIdle {
                    assertTrue(
                        entries[1].bearerStore.receive(
                            Uri.parse(entries[1].key.url),
                            true,
                            entries[1].key.url,
                            """{"bearerToken":null}""",
                        ),
                    )
                }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { manager.serviceAlerts.isEmpty() }
            }
        }
    }

    @Test
    fun twoRetainedPagesKeepIndependentStreamsSchemasAndFrontendOwners() {
        ParticipantFixture("A").use { first ->
            ParticipantFixture("B").use { second ->
                val entries = listOf(first.entry("a"), second.entry("b"))
                var selected by mutableStateOf(entries.first())
                lateinit var catalog: ServiceCatalog
                val notifications = CopyOnWriteArrayList<CatalogNotification>()
                lateinit var scope: CoroutineScope
                composeRule.setContent {
                    scope = rememberCoroutineScope()
                    catalog = remember { ServiceCatalog(scope, glassesExtensions = { null }) }
                    catalog.reconcile(entries.associateBy { it.key }, mapOf("a" to "Alpha", "b" to "Beta"))
                    DisposableEffect(catalog) {
                        val job = scope.launch { catalog.notifications.collect { notifications += it } }
                        onDispose {
                            job.cancel()
                            catalog.close()
                            entries.forEach { it.close() }
                        }
                    }
                    entries.forEach { entry ->
                        key(
                            entry,
                            entry.state
                                .collectAsState()
                                .value.webViewGeneration,
                        ) {
                            WebShellScreen(
                                voiceConnected = false,
                                visible = entry === selected,
                                reloadToken = 0,
                                serviceSession = entry,
                                onAuthInvalidated = {},
                            )
                        }
                    }
                }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    catalog.state.value.values
                        .count { it.readiness == ServiceReadiness.READY } == 2 &&
                        first.streams.get() >= 1 &&
                        second.streams.get() >= 1 &&
                        notifications.size >= 2 &&
                        entries.all { it.isFrontendReady && it.frontendTools.declarations.isNotEmpty() }
                }
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val device = UiDevice.getInstance(instrumentation)
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    device.hasFreshObject(instrumentation.uiAutomation, By.text("Generic retained participant A"))
                }
                assertNotEquals(notifications[0].notification.id, notifications[1].notification.id)
                assertEquals(setOf("a", "b"), notifications.map { it.source.serviceID }.toSet())
                assertTrue(notifications.any { it.notification.title.startsWith("Alpha:") })
                assertTrue(notifications.any { it.notification.title.startsWith("Beta:") })
                for ((id, source) in listOf("a" to "A", "b" to "B")) {
                    for (kind in listOf("mcp", "frontend")) {
                        val pending =
                            scope.async {
                                catalog.execute(
                                    "dispatch_service_tool",
                                    buildJsonObject {
                                        put("server_id", id)
                                        put("kind", kind)
                                        put("tool", "duplicate")
                                        put("arguments", buildJsonObject { put("value", source) })
                                    },
                                    sessionID = "retained-pages",
                                ) { true }
                            }
                        composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { pending.isCompleted }
                        val result = runBlocking { pending.await() }
                        assertFalse("$id/$kind: ${requireNotNull(result)}", result.isError)
                        val structured = result.structuredContent
                        assertEquals(id, structured.getValue("server_id").jsonPrimitive.content)
                        assertEquals(
                            "$source-$kind",
                            structured
                                .getValue("result")
                                .jsonObject
                                .getValue("source")
                                .jsonPrimitive.content,
                        )
                    }
                }
                repeat(2) {
                    val initialStreams = listOf(first.streams.get(), second.streams.get())
                    val oldNotifications = notifications.toList()
                    lateinit var destroyed: WebView
                    composeRule.runOnUiThread {
                        destroyed = composeRule.activity.findViewById(R.id.web_shell)
                        assertTrue(requireNotNull(destroyed.webViewRenderProcess).terminate())
                    }
                    composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                        entries.all { it.state.value.load is WebShellLoadState.Failed }
                    }
                    composeRule.runOnIdle {
                        assertFalse(destroyed.isAttachedToWindow)
                        oldNotifications.forEach { assertNull(catalog.notificationForDelivery(it)) }
                        entries.forEach { it.reloadWeb() }
                    }
                    composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                        catalog.state.value.values
                            .count { it.readiness == ServiceReadiness.READY } == 2 &&
                            first.streams.get() == initialStreams[0] + 1 &&
                            second.streams.get() == initialStreams[1] + 1 &&
                            entries.all { it.frontendTools.declarations.size == 1 }
                    }
                    // Reconnection establishes a fresh notification baseline, not duplicate delivery.
                    composeRule.waitForIdle()
                    assertEquals(oldNotifications.size, notifications.size)
                }
                composeRule.runOnIdle { selected = entries[1] }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    device.hasFreshObject(instrumentation.uiAutomation, By.text("Generic retained participant B"))
                }
                composeRule.runOnUiThread {
                    composeRule.activity.findViewById<WebView>(R.id.web_shell).evaluateJavascript(
                        "fixtureAuth(JSON.stringify({bearerToken:null}))",
                        null,
                    )
                }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    catalog.state.value[entries[1].key]?.readiness == ServiceReadiness.WAITING_FOR_SIGN_IN
                }
                assertEquals(ServiceReadiness.READY, catalog.state.value[entries[0].key]?.readiness)
                val oldEvent = notifications.first { it.source == entries[1].key }
                composeRule.runOnIdle {
                    assertNull(catalog.notificationForDelivery(oldEvent))
                    composeRule.activity.findViewById<WebView>(R.id.web_shell).evaluateJavascript(
                        "fixtureAuth(JSON.stringify({bearerToken:'B-token'}))",
                        null,
                    )
                }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    catalog.state.value[entries[1].key]?.readiness == ServiceReadiness.READY &&
                        second.streams.get() >= 2
                }
                composeRule.runOnIdle {
                    assertNull(catalog.notificationForDelivery(oldEvent))
                    val originalEvent = notifications.first { it.source == entries[0].key }
                    // This event predates the renderer recovery and must stay revoked.
                    assertNull(catalog.notificationForDelivery(originalEvent))
                    val replacement = first.entry("a")
                    replacement.bearerStore.onNavigation(replacement.key.url)
                    replacement.bearerStore.receive(
                        Uri.parse(replacement.key.url),
                        true,
                        replacement.key.url,
                        "{\"bearerToken\":\"A-token\"}",
                    )
                    replacement.updateLoad(WebShellLoadState.Ready)
                    catalog.reconcile(mapOf(replacement.key to replacement, entries[1].key to entries[1]), emptyMap())
                    assertNull(catalog.notificationForDelivery(originalEvent))
                }
                composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                    first.streams.get() >= 2 && catalog.state.value[entries[0].key]?.readiness == ServiceReadiness.READY
                }
                composeRule.runOnIdle {
                    val originalEvent = notifications.first { it.source == entries[0].key }
                    assertNull(catalog.notificationForDelivery(originalEvent))
                    val replacedURL = ServiceShellSession(ServiceShellKey("a", entries[0].key.url + "replacement")) {}
                    catalog.reconcile(mapOf(replacedURL.key to replacedURL, entries[1].key to entries[1]), emptyMap())
                    assertNull(catalog.notificationForDelivery(originalEvent))
                    catalog.close()
                }
            }
        }
    }

    @Test
    fun queuedNotificationRejectsBearerLogoutAndReloginBeforeCollectorsCanRun() {
        ParticipantFixture("A").use { fixture ->
            val entry = fixture.entry("a")
            lateinit var catalog: ServiceCatalog
            val notifications = CopyOnWriteArrayList<CatalogNotification>()
            composeRule.setContent {
                val scope = rememberCoroutineScope()
                catalog = remember { ServiceCatalog(scope, glassesExtensions = { null }) }
                catalog.reconcile(mapOf(entry.key to entry), emptyMap())
                DisposableEffect(catalog) {
                    val job = scope.launch { catalog.notifications.collect { notifications += it } }
                    onDispose {
                        job.cancel()
                        catalog.close()
                        entry.close()
                    }
                }
                WebShellScreen(
                    voiceConnected = false,
                    reloadToken = 0,
                    serviceSession = entry,
                    onAuthInvalidated = {},
                )
            }
            composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { notifications.isNotEmpty() }
            val queued = notifications.first()
            composeRule.runOnIdle {
                assertNotNull(catalog.notificationForDelivery(queued))
                val origin = Uri.parse(entry.key.url)
                assertTrue(entry.bearerStore.receive(origin, true, entry.key.url, "{\"bearerToken\":null}"))
                assertTrue(entry.bearerStore.receive(origin, true, entry.key.url, "{\"bearerToken\":\"A-token\"}"))
                // This is the permission-approval gate before the catalog collector has a chance to observe logout.
                assertNull(catalog.notificationForDelivery(queued))
            }
            composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                fixture.streams.get() >= 2 && catalog.state.value[entry.key]?.readiness == ServiceReadiness.READY
            }
            composeRule.runOnIdle {
                assertNull(catalog.notificationForDelivery(queued))
                catalog.close()
            }
        }
    }

    @Test
    fun watchedResourceToolProjectsOnlyDomainContents() {
        ParticipantFixture("Private resource").use { fixture ->
            val entry = fixture.entry("a")
            lateinit var catalog: ServiceCatalog
            composeRule.setContent {
                val scope = rememberCoroutineScope()
                catalog = remember { ServiceCatalog(scope, glassesExtensions = { null }) }
                catalog.reconcile(mapOf(entry.key to entry), emptyMap())
                DisposableEffect(catalog) {
                    onDispose {
                        entry.close()
                    }
                }
                WebShellScreen(voiceConnected = false, reloadToken = 0, serviceSession = entry, onAuthInvalidated = {})
            }
            composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                catalog.state.value[entry.key]?.readiness ==
                    ServiceReadiness.READY
            }
            runBlocking {
                withContext(Dispatchers.Main) {
                    val result =
                        requireNotNull(
                            catalog.execute(
                                "read_service_resource",
                                buildJsonObject {
                                    put("server_id", "a")
                                    put("uri", "demo://documents/offscreen")
                                },
                                "watched-native",
                            ) { true },
                        )
                    assertFalse(result.isError)
                    val contents =
                        result.structuredContent
                            .getValue("result")
                            .jsonObject
                            .getValue("resource")
                    assertTrue(contents is JsonArray)
                    assertTrue(contents.toString().contains("Notes"))
                    assertTrue("Domain _meta body was redacted", contents.toString().contains("domain"))
                    assertFalse(contents.toString().contains("private-epoch"))
                    assertFalse(contents.toString().contains("private-content-metadata"))
                    assertFalse(contents.toString().contains("cacheScope"))
                    assertTrue(fixture.resourceSessions.contains("watched-native"))
                    val context =
                        requireNotNull(
                            catalog.execute(
                                "read_service_resource",
                                buildJsonObject {
                                    put("server_id", "a")
                                    put("uri", "fixture://context")
                                },
                                "watched-native",
                            ) { true },
                        )
                    assertFalse(context.isError)
                    assertTrue(context.structuredContent.toString().contains("demo://watched"))
                    assertFalse(context.structuredContent.toString().contains("private-route"))
                    assertFalse(context.structuredContent.toString().contains("private-epoch"))
                    assertFalse(context.structuredContent.toString().contains("dependencies"))
                }
            }
        }
    }

    @Test
    fun toolsOnlyParticipantDiscoversSchemasWithoutResourceRequests() {
        ParticipantFixture("Tools only", supportsResources = false).use { fixture ->
            val entry = fixture.entry("a")
            lateinit var catalog: ServiceCatalog
            composeRule.setContent {
                val scope = rememberCoroutineScope()
                catalog = remember { ServiceCatalog(scope, glassesExtensions = { null }) }
                catalog.reconcile(mapOf(entry.key to entry), emptyMap())
                DisposableEffect(catalog) {
                    onDispose {
                        catalog.close()
                        entry.close()
                    }
                }
                WebShellScreen(
                    voiceConnected = false,
                    reloadToken = 0,
                    serviceSession = entry,
                    onAuthInvalidated = {},
                )
            }
            composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
                catalog.state.value[entry.key]?.readiness == ServiceReadiness.READY
            }
            runBlocking {
                withContext(Dispatchers.Main) {
                    val discovered =
                        requireNotNull(
                            catalog.execute(
                                "discover_service",
                                buildJsonObject {
                                    put("server_id", "a")
                                },
                            ) { true },
                        )
                    assertFalse(discovered.isError)
                    val detail = discovered.structuredContent.getValue("result").jsonObject
                    assertTrue(detail.getValue("mcp_tools").toString().contains("duplicate"))
                    assertEquals("[]", detail.getValue("resources").toString())
                    assertEquals("[]", detail.getValue("resource_templates").toString())
                    val read =
                        requireNotNull(
                            catalog.execute(
                                "read_service_resource",
                                buildJsonObject {
                                    put("server_id", "a")
                                    put("uri", "fixture://catalog")
                                },
                            ) { true },
                        )
                    assertTrue(read.isError)
                    assertEquals(0, fixture.resourceRequests.get())
                    catalog.close()
                }
            }
        }
    }

    private val android.app.NotificationManager.serviceAlerts
        get() =
            activeNotifications.filter {
                it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY == 0
            }

    private class ParticipantFixture(
        val source: String,
        private val supportsResources: Boolean = true,
        private val liveNotifications: Boolean = false,
    ) : AutoCloseable {
        private val server = MockWebServer()
        val streams = AtomicInteger()
        val resourceRequests = AtomicInteger()
        val resourceSessions = CopyOnWriteArrayList<String?>()
        private val notificationReads = AtomicInteger()
        val notificationVersion = AtomicInteger()
        val notificationTitle = AtomicReference("Ready")

        init {
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.method == "GET") {
                            return MockResponse().setHeader("Content-Type", "text/html").setBody(
                                """
                                <html><body>Generic retained participant $source<script>$frontendPreparationFixtureScript
                                fixtureAuth(JSON.stringify({bearerToken:'$source-token'}));
                                fixtureTools(JSON.stringify([{
                                  name:'duplicate',description:'Frontend',parameters:{
                                  type:'object',properties:{value:{type:'string'}},
                                  required:['value'],additionalProperties:false}}]));
                                window.executeGoModeVoiceTool = (name,args) => (
                                  {source:'$source-frontend',value:args.value});
                                </script></body></html>
                                """.trimIndent(),
                            )
                        }
                        check(request.getHeader("Authorization") == "Bearer $source-token")
                        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val method = body.getValue("method").jsonPrimitive.content
                        if (method.startsWith("resources/")) {
                            resourceRequests.incrementAndGet()
                            if (!supportsResources) return MockResponse().setResponseCode(400)
                        }
                        if (method == "subscriptions/listen") {
                            streams.incrementAndGet()
                            val events =
                                listOf("fixture://catalog", "gomode://notifications")
                                    .joinToString("") { uri ->
                                        "data: " +
                                            buildJsonObject {
                                                put("jsonrpc", "2.0")
                                                put("method", "notifications/resources/updated")
                                                put("params", buildJsonObject { put("uri", uri) })
                                            } +
                                            "\n\n"
                                    }.let {
                                        if (liveNotifications) {
                                            it.repeat(10_000)
                                        } else {
                                            it +
                                                ": ping\n\n".repeat(10_000)
                                        }
                                    }
                            return MockResponse()
                                .setHeader("Content-Type", "text/event-stream")
                                .setChunkedBody(events, 512)
                                .throttleBody(512, 100, TimeUnit.MILLISECONDS)
                        }
                        val result =
                            when (method) {
                                "server/discover" -> {
                                    """
                                    {
                                      "supportedVersions": [
                                        "2026-07-28"
                                      ],
                                      "serverInfo": {
                                        "name": "fixture",
                                        "version": "1"
                                      },
                                      "capabilities": {
                                        "tools": {},
                                        "resources": {
                                          "subscribe": true
                                        }
                                      }
                                    }
                                    """.trimIndent()
                                }

                                "tools/list" -> {
                                    """
                                    {
                                      "tools": [
                                        {
                                          "name": "duplicate",
                                          "inputSchema": {
                                            "type": "object",
                                            "properties": {
                                              "value": {
                                                "type": "string"
                                              }
                                            },
                                            "required": [
                                              "value"
                                            ],
                                            "additionalProperties": false
                                          }
                                        }
                                      ]
                                    }
                                    """.trimIndent()
                                }

                                "tools/call" -> {
                                    """{"content":[],"structuredContent":{"source":"$source-mcp"},"isError":false}"""
                                }

                                "resources/list" -> {
                                    """
                                    {
                                      "resources": [
                                        {
                                          "uri": "fixture://catalog",
                                          "_meta": {"com.fghbuild.gomode/modelContext": true},
                                          "name": "items",
                                          "mimeType": "application/json"
                                        },
                                        {
                                          "uri": "gomode://notifications",
                                          "name": "notifications",
                                          "mimeType": "application/json"
                                        }
                                      ]
                                    }
                                    """.trimIndent()
                                }

                                "resources/read" -> {
                                    val uri =
                                        body
                                            .getValue("params")
                                            .jsonObject
                                            .getValue("uri")
                                            .jsonPrimitive.content
                                    val text =
                                        if (uri == "fixture://catalog") {
                                            """{"items":[{"id":"same","title":"Same item","state":"$source"}]}"""
                                        } else if (uri == "fixture://context") {
                                            """
                                            {"consultés":["demo://watched"],"sélection":{"documents":[]},"titre":"資料😀"}
                                            """.trimIndent()
                                        } else if (uri == "demo://documents/offscreen") {
                                            """{"title":"Notes","_meta":{"domain":"keep"}}"""
                                        } else if (liveNotifications) {
                                            val version = notificationVersion.get()
                                            if (version == 0) {
                                                "[]"
                                            } else {
                                                """[{"id":"event-$version","title":"${notificationTitle.get()}","body":"$source updated"}]"""
                                            }
                                        } else if (notificationReads.incrementAndGet() == 1) {
                                            "[]"
                                        } else {
                                            """[{"id":"same-event","title":"Ready","body":"$source updated"}]"""
                                        }
                                    resourceSessions +=
                                        body
                                            .getValue(
                                                "params",
                                            ).jsonObject["_meta"]
                                            ?.jsonObject
                                            ?.get("openai/session")
                                            ?.jsonPrimitive
                                            ?.content
                                    buildJsonObject {
                                        put(
                                            "contents",
                                            JsonArray(
                                                listOf(
                                                    buildJsonObject {
                                                        put("uri", uri)
                                                        put("text", text)
                                                        put(
                                                            "_meta",
                                                            buildJsonObject { put("private-content-metadata", true) },
                                                        )
                                                    },
                                                ),
                                            ),
                                        )
                                    }.toString()
                                }

                                else -> {
                                    error("Unexpected fixture method $method")
                                }
                            }
                        val decoded = Json.parseToJsonElement(result).jsonObject
                        val advertised =
                            if (method == "server/discover" && !supportsResources) {
                                decoded + ("capabilities" to buildJsonObject { put("tools", buildJsonObject {}) })
                            } else {
                                decoded
                            }
                        val privateResult =
                            if (method ==
                                "resources/read"
                            ) {
                                advertised +
                                    (
                                        "_meta" to
                                            Json.parseToJsonElement(
                                                """
                                                {"com.fghbuild.gomode/context":{
                                                 "uri":"fixture://context","epoch":"private-epoch","version":7,"dependencies":[]}}
                                                """.trimIndent(),
                                            )
                                    )
                            } else {
                                advertised
                            }
                        val fields =
                            privateResult +
                                mapOf(
                                    "resultType" to JsonPrimitive("complete"),
                                    "ttlMs" to JsonPrimitive(0),
                                    "cacheScope" to JsonPrimitive("private"),
                                )
                        return MockResponse().setHeader("Content-Type", "application/json").setBody(
                            buildJsonObject {
                                put("jsonrpc", "2.0")
                                put("id", body.getValue("id"))
                                put("result", JsonObject(fields))
                            }.toString(),
                        )
                    }
                }
            server.start()
        }

        fun entry(id: String): ServiceShellSession =
            ServiceShellSession(ServiceShellKey(id, server.url("/").toString())) {}.apply {
                updateBootstrap(
                    ServiceBootstrapState.Ready(
                        Settings(
                            service = "generic",
                            apiVersion = 1,
                            webShell =
                                WebShellSettings(
                                    bridgeVersion = 3,
                                    toolGroups =
                                        listOf(
                                            ToolGroup(
                                                name = "fixture",
                                                endpoint = "/mcp",
                                                protocolVersion = "2026-07-28",
                                                authRequired = true,
                                            ),
                                        ),
                                    voiceGateway = VoiceGatewaySettings(required = false),
                                ),
                        ),
                    ),
                )
            }

        override fun close() {
            server.close()
        }
    }
}

// Routing tests make the server their call names active, as a switch to it would.
private suspend fun ServiceCatalog.execute(
    name: String,
    args: JsonObject,
    sessionID: String? = null,
    locale: String? = null,
    isCurrent: () -> Boolean,
): McpToolResult? {
    val id = args["server_id"]?.jsonPrimitive?.content
    val active = state.value.keys.firstOrNull { it.serviceID == id } ?: state.value.keys.first()
    return execute(name, args, active, sessionID, locale, null, isCurrent)
}
