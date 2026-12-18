// With more saved servers than the live-page cap, Go Mode keeps the cap, trims to the shown page, and runs every server's tools.
package com.fghbuild.gomode

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.webkit.CookieManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.execute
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
import org.junit.Test

class LivePageCapTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val application get() = context.applicationContext as GoModeApplication

    @Test
    fun liveWebViewsStayAtTheCapAndBackgroundTrimLeavesTheShownPage() {
        val memory = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo().also(memory::getMemoryInfo)
        check(!memory.isLowRamDevice && !info.lowMemory && info.availMem >= info.threshold) {
            "The device runs low on memory, which lowers the cap to 1"
        }
        val repository = application.settingsRepository
        val servers = List(SERVERS) { MockWebServer() }
        runBlocking { repository.settings.first { it.loadState == SettingsLoadState.Ready } }

        @Suppress("UNCHECKED_CAST") // The repository keeps its store private; the test restores it afterwards.
        val store =
            repository.javaClass.getDeclaredField("dataStore").run {
                isAccessible = true
                get(repository) as DataStore<Preferences>
            }
        val saved = runBlocking { store.data.first() }
        try {
            val ids =
                servers.mapIndexed { index, server ->
                    server.dispatcher = CapFixture(index)
                    server.start()
                    runBlocking { repository.addService("Cap $index", server.url("/").toString()) }
                }
            val owner = application.serviceShellOwner
            instrumentation.runOnMainSync { owner.start() }
            val entries =
                ids.map { id ->
                    awaitValue("$id's entry") { owner.entries.values.firstOrNull { it.key.serviceID == id } }
                }

            // The user opens each server in turn.
            entries.forEachIndexed { index, entry ->
                activate(ids[index])
                show(entry).use { waitFor("${entry.key.serviceID} to prepare") { prepared(owner, entry) } }
                waitFor("at most the cap live after showing ${index + 1}") { live(entries).size <= CAP }
            }
            waitFor("the most recently shown pages to stay live") { live(entries) == entries.takeLast(CAP) }

            // Each server's frontend tool runs, rebuilding a discarded page.
            entries.forEachIndexed { index, entry ->
                activate(ids[index])
                val result = call(owner.catalog, entry.key.serviceID)
                assertFalse(result.toString(), result.isError)
                val page = result.structuredContent.getValue("result").jsonObject
                assertEquals("server-$index", page.getValue("server").jsonPrimitive.content)
                waitFor("at most the cap live after calling ${index + 1}") { live(entries).size <= CAP }
            }

            val shown = entries.first()
            activate(ids.first())
            show(shown).use {
                waitFor("the shown page to prepare") { prepared(owner, shown) }
                instrumentation.runOnMainSync { application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) }
                waitFor("only the shown page to stay live") { live(entries) == listOf(shown) }
                entries.drop(1).forEach { assertEquals(WebShellLoadState.Discarded, it.state.value.load) }
            }
        } finally {
            runBlocking { store.updateData { saved } }
            servers.forEach { it.shutdown() }
            CookieManager.getInstance().removeAllCookies(null)
        }
    }

    private fun activate(id: String) =
        runBlocking {
            application.settingsRepository.switchService(id)
            application.settingsRepository.settings.first { it.activeServiceId == id }
            waitFor("$id to be active") {
                application.serviceShellOwner.state.value.settings.activeServiceId == id
            }
        }

    private fun prepared(
        owner: ServiceShellOwner,
        entry: ServiceShellSession,
    ) = entry.isFrontendReady &&
        owner.catalog.isReady(entry.key) &&
        entry.frontendTools.declarations.any { it.name == "select" }

    // Reads the owner's pages; callers run on the main thread.
    private fun live(entries: List<ServiceShellSession>) = entries.filter { it.hasPage }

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
        serviceID: String,
    ): McpToolResult =
        runBlocking {
            withContext(Dispatchers.Main) {
                requireNotNull(
                    catalog.execute(
                        "dispatch_service_tool",
                        buildJsonObject {
                            put("server_id", serviceID)
                            put("kind", "frontend")
                            put("tool", "select")
                            put("arguments", buildJsonObject {})
                        },
                        sessionID = "cap",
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
        awaitValue(what) { condition().takeIf { it } }
    }

    private fun <T : Any> awaitValue(
        what: String,
        value: () -> T?,
    ): T {
        val deadline = System.currentTimeMillis() + GOMODE_DEFAULT_TIMEOUT_MS
        while (true) {
            onMain(value)?.let { return it }
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(50)
        }
    }

    // A cookie-authenticated service whose page signs in through its cookie and declares select. Cookies
    // ignore ports, so every fixture sets the same one: a new cookie would change the others' MCP credentials.
    private class CapFixture(
        private val index: Int,
    ) : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.requestUrl?.encodedPath) {
                "/" -> page()
                "/.well-known/gomode.json" -> jsonResponse(SETTINGS)
                "/mcp" -> mcp(request)
                else -> MockResponse().setResponseCode(404)
            }

        private fun page(): MockResponse =
            MockResponse()
                .setHeader("Content-Type", "text/html")
                .setHeader("Set-Cookie", "session=signed-in; Path=/")
                .setBody(
                    """
                    <html><body>Cap fixture $index<script>$frontendPreparationFixtureScript
                    fixtureAuth('{"authChanged":true,"nativeAccess":true}');
                    fixtureTools(JSON.stringify([{name:'select',description:'Select',parameters:{type:'object'}}]));
                    window.executeGoModeVoiceTool = () => ({server: 'server-$index'});
                    </script></body></html>
                    """.trimIndent(),
                )

        private fun mcp(request: RecordedRequest): MockResponse {
            if (request.getHeader("Cookie")?.contains("session=signed-in") != true) {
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
        const val SERVERS = 5
        const val CAP = 3
        val SETTINGS =
            """
            {"service":"fixture","serviceVersion":"1","apiVersion":1,"webShell":{
            "bridgeVersion":3,"toolGroups":[{"name":"fixture","endpoint":"/mcp",
            "protocolVersion":"2026-07-28","authRequired":true}],
            "voiceGateway":{"required":false,"url":null,"authRequired":false}}}
            """.trimIndent()
    }
}
