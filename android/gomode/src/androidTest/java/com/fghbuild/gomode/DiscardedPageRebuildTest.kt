// With Go Mode in the background, a frontend tool call rebuilds a discarded page that runs unattached and muted.
package com.fghbuild.gomode

import android.webkit.CookieManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.execute
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.testing.jsonResponse
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.WebShellScreen
import com.fghbuild.gomode.voice.McpToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DiscardedPageRebuildTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun backgroundCallRebuildsADiscardedPageAndOpeningAttachesIt() {
        val fixture = RebuildFixture()
        MockWebServer().use { server ->
            server.dispatcher = fixture
            server.start()
            val repository = SettingsRepository(MemoryPreferences())
            runBlocking {
                val id = repository.addService("Rebuild", server.url("/").toString())
                repository.settings.first { it.activeServiceId == id }
            }
            lateinit var owner: ServiceShellOwner
            instrumentation.runOnMainSync {
                owner = ServiceShellOwner(context, repository, glassesExtensions = { null })
                owner.start()
            }
            try {
                val entry = onMain { owner.entries.values.single() }
                // The first page is shown, then Go Mode leaves the screen.
                show(entry).use {
                    waitFor("the shown page to prepare its tools") {
                        entry.isFrontendReady &&
                            owner.catalog.isReady(entry.key) &&
                            entry.frontendTools.declarations.map { it.name } == listOf("select", "removed")
                    }
                }
                onMain {
                    entry.discard("test")
                    assertEquals(WebShellLoadState.Discarded, entry.state.value.load)
                    assertTrue(entry.frontendTools.needsPage)
                    assertTrue("a cookie identity keeps native access", owner.catalog.isReady(entry.key))
                }

                val result = call(owner.catalog, "select")
                assertFalse(result.toString(), result.isError)
                val page = result.structuredContent.getValue("result").jsonObject
                assertEquals("page-2", page.getValue("source").jsonPrimitive.content)
                assertEquals("value", page.getValue("value").jsonPrimitive.content)
                assertEquals(
                    "a never-attached, unpaused page counts as visible and is not frozen",
                    "visible",
                    page.getValue("visibility").jsonPrimitive.content,
                )
                assertEquals("false", page.getValue("media").jsonPrimitive.content)
                val rebuilt =
                    onMain {
                        entry.page(context).also {
                            assertTrue(it.unattached)
                            assertFalse(it.webView.isAttachedToWindow)
                            assertTrue(WebViewCompat.isAudioMuted(it.webView))
                            assertEquals(listOf("select"), entry.frontendTools.declarations.map { tool -> tool.name })
                        }
                    }

                val removed = call(owner.catalog, "removed")
                assertTrue(removed.toString(), removed.isError)
                assertTrue(
                    removed.toString(),
                    removed.structuredContent
                        .toString()
                        .contains("Frontend tool is unavailable on its owning page."),
                )

                show(entry).use { scenario ->
                    waitFor("the rebuilt page to attach") { rebuilt.webView.isAttachedToWindow }
                    scenario.onActivity { activity ->
                        assertSame(rebuilt.webView, activity.findViewById(R.id.web_shell))
                        assertFalse(rebuilt.unattached)
                    }
                }
                assertEquals("opening the service built no other page", 2, fixture.pageLoads.get())
            } finally {
                instrumentation.runOnMainSync { owner.close() }
                CookieManager.getInstance().removeAllCookies(null)
            }
        }
    }

    private fun show(entry: ServiceShellSession): ActivityScenario<ComponentActivity> =
        ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                WebShellScreen(
                    voiceConnected = false,
                    reloadToken = 0,
                    serviceSession = entry,
                    onAuthInvalidated = {},
                )
            }
        }

    // Invokes a frontend tool the way a voice call's catalog does, on the main thread that owns the shell.
    private fun call(
        catalog: ServiceCatalog,
        tool: String,
    ): McpToolResult =
        runBlocking {
            withContext(Dispatchers.Main) {
                requireNotNull(
                    catalog.execute(
                        "dispatch_service_tool",
                        buildJsonObject {
                            put(
                                "server_id",
                                catalog.state.value.keys
                                    .single()
                                    .serviceID,
                            )
                            put("kind", "frontend")
                            put("tool", tool)
                            put("arguments", buildJsonObject { put("value", "value") })
                        },
                        sessionID = "rebuild",
                    ) { true },
                )
            }
        }

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(block) }
        return checkNotNull(value).getOrThrow()
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + GOMODE_DEFAULT_TIMEOUT_MS
        while (!onMain(condition)) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(50)
        }
    }

    // A cookie-authenticated service: each page load sets the session cookie, signs in through it, and
    // declares select; only the first load also declares removed.
    private class RebuildFixture : Dispatcher() {
        val pageLoads = AtomicInteger()

        override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.requestUrl?.encodedPath) {
                "/" -> page(pageLoads.incrementAndGet())
                "/.well-known/gomode.json" -> jsonResponse(SETTINGS)
                "/mcp" -> mcp(request)
                else -> MockResponse().setResponseCode(404)
            }

        private fun page(load: Int): MockResponse {
            val removed = if (load == 1) ",{name:'removed',description:'Removed',parameters:{type:'object'}}" else ""
            return MockResponse()
                .setHeader("Content-Type", "text/html")
                .setHeader("Set-Cookie", "session=rebuild; Path=/")
                .setBody(
                    """
                    <html><body>Rebuild fixture<script>$frontendPreparationFixtureScript
                    fixtureAuth('{"authChanged":true,"nativeAccess":true}');
                    fixtureTools(JSON.stringify([{name:'select',description:'Select',parameters:{type:'object'}}$removed]));
                    window.executeGoModeVoiceTool = (name, args) => ({
                      source: 'page-$load', value: args.value, visibility: document.visibilityState,
                      media: String(goModeHost.isMediaAllowed())});
                    </script></body></html>
                    """.trimIndent(),
                )
        }

        private fun mcp(request: RecordedRequest): MockResponse {
            if (request.getHeader("Cookie")?.contains("session=rebuild") != true) {
                return MockResponse().setResponseCode(401)
            }
            val rpc = JSONObject(request.body.readUtf8())
            val result =
                when (rpc.getString("method")) {
                    "server/discover" -> {
                        """{"resultType":"complete","supportedVersions":["2026-07-28"],"capabilities":{"tools":{}},""" +
                            """"serverInfo":{"name":"fixture","version":"1"},"ttlMs":60000,"cacheScope":"private"}"""
                    }

                    "tools/list" -> {
                        """{"resultType":"complete","tools":[],"ttlMs":60000,"cacheScope":"private"}"""
                    }

                    else -> {
                        return MockResponse().setResponseCode(400)
                    }
                }
            return jsonResponse("""{"jsonrpc":"2.0","id":${rpc.get("id")},"result":$result}""")
        }
    }

    private companion object {
        val SETTINGS =
            """
            {"service":"fixture","serviceVersion":"1","apiVersion":1,"webShell":{
            "bridgeVersion":3,"toolGroups":[{"name":"fixture","endpoint":"/mcp",
            "protocolVersion":"2026-07-28","authRequired":true}],
            "voiceGateway":{"required":false,"url":null,"authRequired":false}}}
            """.trimIndent()
    }
}
