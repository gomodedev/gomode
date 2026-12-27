// Exercises one gateway conversation across retained services, focus changes, and identity readiness.
package com.fghbuild.gomode.voice

import android.Manifest
import android.graphics.Bitmap
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.UiDevice
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.LocalEmulatorOnly
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.frontendPreparationFixtureScript
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.testing.jsonResponse
import com.fghbuild.gomode.ui.GoModeApp
import com.fghbuild.gomode.ui.theme.GoModeTheme
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ServerVoiceSwitchTest {
    // GoModeApp observes the application's glasses, as MainActivity passes them.
    private val glassesOwner
        get() =
            (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GoModeApplication)
                .glassesOwner

    @get:Rule(order = 0)
    val speech: TestRule = ModelFreeSpeechRule()

    @get:Rule(order = 1)
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)

    @get:Rule(order = 2)
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    @LocalEmulatorOnly
    @ModelFreeSpeech
    fun spokenTextSwitchKeepsOneConversationAcrossBothDirections() = exerciseSharedConversation(SpeechOwner.DEVICE)

    @Test
    fun spokenWebRtcSwitchKeepsOneConversationAcrossBothDirections() = exerciseSharedConversation(SpeechOwner.GATEWAY)

    @Test
    @ModelFreeSpeech
    fun textStartupProgressPrecedesReadiness() = exerciseStartupProgress(SpeechOwner.DEVICE)

    @Test
    fun webRtcStartupProgressPrecedesReadiness() = exerciseStartupProgress(SpeechOwner.GATEWAY)

    @Test
    @ModelFreeSpeech
    fun declaredTextToolsRestartTheGatewaySessionOnSwitch() = exerciseDeclaredTools(SpeechOwner.DEVICE)

    @Test
    fun declaredWebRtcToolsRestartTheGatewaySessionOnSwitch() = exerciseDeclaredTools(SpeechOwner.GATEWAY)

    private fun exerciseDeclaredTools(mode: SpeechOwner) =
        runTest {
            MockWebServer().use { cookieServer ->
                MockWebServer().use { bearerServer ->
                    val cookie = HostedVoiceFixture(bearer = false, replaceableRtc = true)
                    val bearer = HostedVoiceFixture(bearer = true, gateway = false, reloadBearer = false)
                    cookieServer.dispatcher = cookie
                    bearerServer.dispatcher = bearer
                    cookieServer.start()
                    bearerServer.start()
                    val repository = SettingsRepository(MemoryPreferences())
                    val bearerID = repository.addService("Bearer service", bearerServer.url("/").toString())
                    // Cookies ignore the port: a second host keeps the two services' cookie identities apart.
                    val cookieURL = cookieServer.url("/").toString().replace("localhost", "127.0.0.1")
                    val cookieID = repository.addService("Cookie service", cookieURL)
                    repository.selectSpeech(mode)
                    repository.updateServerTools(ServerTools.DECLARE)
                    repository.settings.first {
                        it.activeServiceId == cookieID &&
                            it.voiceSetup.deviceSpeech == (mode == SpeechOwner.DEVICE) &&
                            it.serverTools == ServerTools.DECLARE
                    }
                    val context = InstrumentationRegistry.getInstrumentation().targetContext
                    val owner = uninstalledLocalModels()
                    val shellOwner = ServiceShellOwner(context, repository, glassesExtensions = { null })
                    val mounted = mutableStateOf(true)
                    try {
                        composeRule.setContent {
                            if (mounted.value) GoModeTheme { GoModeApp(shellOwner, owner, glassesOwner) }
                        }
                        composeRule.waitUntil(30_000) {
                            composeRule
                                .onAllNodes(hasTestTag("gomode-voice-connect") and isEnabled())
                                .fetchSemanticsNodes()
                                .isNotEmpty()
                        }
                        composeRule.onNodeWithTag("gomode-voice-connect").performClick()
                        composeRule.waitUntil(30_000) { cookie.sessions.size == 1 }
                        waitForConnected()
                        val first = cookie.sessions.single()
                        val firstTools = cookie.setupMessages.single().toolNames()
                        assertTrue(firstTools.containsAll(listOf("echo", "revoke", "switch_server")))
                        assertFalse("discover_service" in firstTools || "dispatch_service_tool" in firstTools)
                        if (mode == SpeechOwner.GATEWAY) {
                            // Gateway speech finalizes its transcript line when the speech ends.
                            first.send("""{"kind":"speech.started"}""")
                            first.send(
                                """{"kind":"transcript.delta","speaker":"assistant","text":"The code word is cedar."}""",
                            )
                            first.send("""{"kind":"speech.ended"}""")
                        } else {
                            first.send("""{"kind":"assistant.text.delta","text":"The code word is cedar."}""")
                        }
                        first.send(directCommand("direct-cookie"))
                        composeRule.waitUntil(
                            30_000,
                        ) { cookie.toolResults.any { it.optString("id") == "direct-cookie" } }
                        // A declared tool's result arrives without the catalog envelope.
                        assertEquals("cookie", cookie.toolResult("direct-cookie").getString("source"))
                        // The bearer page publishes its tools before its sign-in reaches the app, and the
                        // catalog prepares its MCP tools after that. A switch before both complete declares
                        // only native tools, then restarts once the bearer is ready; await what the
                        // declaration requires instead of the page's publication.
                        val bearerSettings =
                            repository.settings.value.let { settings ->
                                settings.copy(
                                    activeServiceId = bearerID,
                                    activeServiceURL = settings.services.single { it.id == bearerID }.url,
                                )
                            }
                        withContext(Dispatchers.Main) { shellOwner.prepareCall(bearerSettings) {} }

                        first.send(
                            """{"kind":"tool.call","id":"switch","name":"switch_server",""" +
                                """"args":{"server_id":"$bearerID","handoff":"The user wants the larch report."}}""",
                        )
                        composeRule.waitUntil(30_000) { repository.settings.value.activeServiceId == bearerID }
                        composeRule.waitUntil(30_000) { cookie.sessions.size == 2 }
                        waitForConnected()
                        val restart = cookie.messages.indexOf(cookie.setupMessages[1])
                        // The new model session hears the handoff, not the conversation so far.
                        composeRule.waitUntil(30_000) {
                            cookie.messages.drop(restart + 1).any {
                                it.optString("kind") == "context.update" &&
                                    it.getJSONObject("context").getString("text").contains("larch report")
                            }
                        }
                        assertFalse(cookie.messages.drop(restart + 1).any { it.toString().contains("cedar") })
                        assertTrue(cookie.setupMessages[1].toolNames().containsAll(listOf("echo", "revoke")))
                        cookie.sessions[1].send(directCommand("direct-bearer"))
                        composeRule.waitUntil(
                            30_000,
                        ) { cookie.toolResults.any { it.optString("id") == "direct-bearer" } }
                        assertEquals("bearer", cookie.toolResult("direct-bearer").getString("source"))
                        assertEquals(1, cookie.callMetadata.size)
                        assertEquals(1, bearer.callMetadata.size)
                        assertEquals(
                            cookie.callMetadata.single().getString("openai/session"),
                            bearer.callMetadata.single().getString("openai/session"),
                        )
                        // Both gateway sessions name the conversation the MCP calls belong to.
                        val conversationIDs = cookie.setupMessages.map { it.optString("conversationID") }
                        assertEquals(
                            List(2) { cookie.callMetadata.single().getString("openai/session") },
                            conversationIDs,
                        )
                        assertTrue(conversationIDs[0].isNotEmpty())
                        assertTrue(
                            composeRule
                                .onAllNodesWithText("The code word is cedar.", substring = true)
                                .fetchSemanticsNodes()
                                .isNotEmpty(),
                        )
                    } finally {
                        composeRule.runOnIdle { mounted.value = false }
                        composeRule.waitForIdle()
                        composeRule.runOnIdle { shellOwner.close() }
                        owner.close()
                        cookie.close()
                        bearer.close()
                    }
                }
            }
        }

    private fun exerciseStartupProgress(mode: SpeechOwner) =
        runTest {
            MockWebServer().use { server ->
                val startup = CountDownLatch(1)
                val fixture = HostedVoiceFixture(bearer = false, startupGate = startup)
                server.dispatcher = fixture
                server.start()
                val repository = SettingsRepository(MemoryPreferences())
                val id = repository.addService("Local stack", server.url("/").toString())
                repository.selectSpeech(mode)
                repository.updateShowReasoning(true)
                repository.settings.first {
                    it.activeServiceId == id &&
                        it.voiceSetup.deviceSpeech == (mode == SpeechOwner.DEVICE) &&
                        it.showReasoning
                }
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val owner = uninstalledLocalModels()
                val shellOwner = ServiceShellOwner(context, repository, glassesExtensions = { null })
                val mounted = mutableStateOf(true)
                try {
                    composeRule.setContent {
                        if (mounted.value) GoModeTheme { GoModeApp(shellOwner, owner, glassesOwner) }
                    }
                    composeRule.waitUntil(30_000) {
                        composeRule
                            .onAllNodes(hasTestTag("gomode-voice-connect") and isEnabled())
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    composeRule.onNodeWithTag("gomode-voice-connect").performClick()
                    composeRule.waitUntil(30_000) {
                        composeRule
                            .onAllNodesWithText(
                                "Server is starting voice models…",
                            ).fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    composeRule.mainClock.advanceTimeBy(500)
                    composeRule.waitForIdle()
                    composeRule.onNodeWithText("Server is starting voice models…").assertIsDisplayed()
                    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    val file = File(context.getExternalFilesDir(null), "loading.png")
                    val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    val capture =
                        device.executeShellCommand(
                            "cp ${file.absolutePath} /sdcard/Download/local-stack-loading-${mode.name}.png",
                        )
                    check(capture.isBlank()) { "Loading screenshot failed: $capture" }
                    startup.countDown()
                    waitForConnected()
                    assertTrue(fixture.setupMessages.single().getBoolean("includeReasoning"))
                    composeRule.waitUntil(10_000) {
                        composeRule
                            .onAllNodesWithText(
                                "Server is starting voice models…",
                            ).fetchSemanticsNodes()
                            .isEmpty()
                    }
                } finally {
                    startup.countDown()
                    composeRule.runOnIdle { mounted.value = false }
                    composeRule.waitForIdle()
                    composeRule.runOnIdle { shellOwner.close() }
                    owner.close()
                    fixture.close()
                }
            }
        }

    private fun exerciseSharedConversation(mode: SpeechOwner) =
        runTest {
            MockWebServer().use { cookieServer ->
                MockWebServer().use { bearerServer ->
                    val pendingTool = CountDownLatch(1)
                    val cookie = HostedVoiceFixture(bearer = false, mcpToolGate = pendingTool)
                    val bearer = HostedVoiceFixture(bearer = true, gateway = false, reloadBearer = false)
                    cookieServer.dispatcher = cookie
                    bearerServer.dispatcher = bearer
                    cookieServer.start()
                    bearerServer.start()
                    val repository = SettingsRepository(MemoryPreferences())
                    val bearerID = repository.addService("Bearer service", bearerServer.url("/").toString())
                    // Cookies ignore the port: a second host keeps the two services' cookie identities apart.
                    val cookieURL = cookieServer.url("/").toString().replace("localhost", "127.0.0.1")
                    val cookieID = repository.addService("Cookie service", cookieURL)
                    repository.selectSpeech(mode)
                    repository.settings.first {
                        it.activeServiceId == cookieID &&
                            it.voiceSetup.deviceSpeech == (mode == SpeechOwner.DEVICE)
                    }
                    val context = InstrumentationRegistry.getInstrumentation().targetContext
                    val owner = uninstalledLocalModels()
                    val shellOwner = ServiceShellOwner(context, repository, glassesExtensions = { null })
                    val mounted = mutableStateOf(true)
                    try {
                        composeRule.setContent {
                            if (mounted.value) GoModeTheme { GoModeApp(shellOwner, owner, glassesOwner) }
                        }
                        composeRule.waitUntil(30_000) {
                            composeRule
                                .onAllNodes(hasTestTag("gomode-voice-connect") and isEnabled())
                                .fetchSemanticsNodes()
                                .isNotEmpty()
                        }
                        val currentPage = visiblePage(cookieURL)
                        composeRule.onNodeWithTag("gomode-web-open-settings").performClick()
                        composeRule.onNodeWithTag("gomode-settings").assertExists()
                        composeRule.onNodeWithTag("gomode-voice-connect").assertDoesNotExist()
                        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
                        composeRule.onNodeWithTag("gomode-settings").assertDoesNotExist()
                        composeRule.onNodeWithTag("gomode-voice-connect").performClick()
                        assertSame(currentPage, visiblePage(cookieURL))
                        composeRule.waitUntil(30_000) { cookie.sessions.size == 1 }
                        waitForConnected()
                        val conversation = cookie.sessions.single()
                        // This controlled-backend test supplies model events, not microphone input.
                        if (mode == SpeechOwner.DEVICE) {
                            composeRule.onNodeWithTag("gomode-microphone-mode").performClick()
                            composeRule.onNodeWithTag("gomode-microphone-mode").performClick()
                            waitForMicrophoneMuted()
                        } else {
                            composeRule.onNodeWithTag("gomode-microphone-mode").performClick()
                            conversation.send("""{"kind":"speech.started"}""")
                            composeRule.waitUntil(10_000) {
                                val microphone =
                                    composeRule
                                        .onAllNodesWithTag(
                                            "gomode-microphone-mode",
                                        ).fetchSemanticsNodes()
                                        .singleOrNull()
                                microphone != null &&
                                    microphone.config[SemanticsProperties.StateDescription] ==
                                    "Mute once. Muted until this reply ends."
                            }
                            conversation.send("""{"kind":"speech.ended"}""")
                            composeRule.waitUntil(10_000) {
                                val microphone =
                                    composeRule
                                        .onAllNodesWithTag(
                                            "gomode-microphone-mode",
                                        ).fetchSemanticsNodes()
                                        .singleOrNull()
                                microphone != null &&
                                    microphone.config[SemanticsProperties.StateDescription] == "Listening"
                            }
                        }
                        conversation.send(
                            if (mode == SpeechOwner.GATEWAY) {
                                """{"kind":"transcript.delta","speaker":"assistant","text":"The code word is cedar."}"""
                            } else {
                                """{"kind":"assistant.text.delta","text":"The code word is cedar."}"""
                            },
                        )
                        composeRule.waitUntil(30_000) { bearer.pageReady }
                        var discoveryAttempt = 0

                        fun discoverParticipant() {
                            conversation.send(
                                """{"kind":"tool.call","id":"ready-$discoveryAttempt","name":"discover_service","args":{"server_id":"$bearerID"}}""",
                            )
                        }

                        fun waitForBearerTools() {
                            discoveryAttempt++
                            discoverParticipant()
                            composeRule.waitUntil(30_000) {
                                val response =
                                    cookie.toolResults.firstOrNull { it.optString("id") == "ready-$discoveryAttempt" }
                                        ?: return@waitUntil false
                                val tools =
                                    response
                                        .getJSONObject("result")
                                        .optJSONObject("result")
                                        ?.optJSONArray("frontend_tools")
                                if (tools?.length() == 2) {
                                    true
                                } else {
                                    discoveryAttempt++
                                    discoverParticipant()
                                    false
                                }
                            }
                        }

                        // Only the active server accepts tools; the hidden bearer rejects them.
                        conversation.send(catalogCommand("inactive-frontend", bearerID, "frontend", "echo"))
                        composeRule.waitUntil(30_000) {
                            cookie.toolResults.any { it.optString("id") == "inactive-frontend" }
                        }
                        assertTrue(
                            cookie.toolResults
                                .single { it.optString("id") == "inactive-frontend" }
                                .getJSONObject("result")
                                .has("error"),
                        )
                        assertTrue(bearer.callMetadata.isEmpty())
                        conversation.send(catalogCommand("pending-source", cookieID, "mcp", "echo"))
                        assertTrue(cookie.toolStarted.await(10, TimeUnit.SECONDS))
                        composeRule.onNodeWithTag("gomode-next-app").performClick()
                        repository.settings.first { it.activeServiceId == bearerID }
                        pendingTool.countDown()
                        composeRule.waitUntil(
                            30_000,
                        ) { cookie.toolResults.any { it.optString("id") == "pending-source" } }
                        assertTrue(
                            cookie.toolResults
                                .single { it.optString("id") == "pending-source" }
                                .getJSONObject("result")
                                .getJSONObject("result")
                                .getString("source") == "cookie",
                        )
                        waitForBearerTools()
                        conversation.send(catalogCommand("active-frontend", bearerID, "frontend", "echo"))
                        composeRule.waitUntil(
                            30_000,
                        ) { cookie.toolResults.any { it.optString("id") == "active-frontend" } }
                        assertTrue(
                            cookie.toolResults
                                .single { it.optString("id") == "active-frontend" }
                                .getJSONObject("result")
                                .getJSONObject("result")
                                .getString("source") == "bearer",
                        )
                        conversation.send(catalogCommand("metadata-b", bearerID, "mcp", "echo"))
                        composeRule.waitUntil(30_000) { cookie.toolResults.any { it.optString("id") == "metadata-b" } }
                        // Context waits for speech output to end. Switching back before the bearer focus
                        // reaches the model would leave no change to send.
                        composeRule.waitUntil(30_000) {
                            cookie.messages.any {
                                it.optString("kind") == "context.update" &&
                                    activeServer(it.getJSONObject("context").getString("text"))
                                        ?.contains(bearerID) == true
                            }
                        }
                        val beforeManualFocus = cookie.messages.size
                        composeRule.onNodeWithTag("gomode-next-app").performClick()
                        repository.settings.first { it.activeServiceId == cookieID }
                        // Observe the manual focus before issuing a command that selects the preceding focus again.
                        composeRule.waitUntil(30_000) {
                            cookie.messages.drop(beforeManualFocus).any {
                                it.optString("kind") == "context.update" &&
                                    it
                                        .getJSONObject(
                                            "context",
                                        ).getString("text")
                                        .let { activeServer(it) }
                                        ?.contains(cookieID) == true &&
                                    it.optBoolean("generate")
                            }
                        }
                        conversation.send(switchCommand(bearerID))
                        composeRule.waitUntil(30_000) { repository.settings.value.activeServiceId == bearerID }
                        composeRule.waitUntil(30_000) { cookie.toolResults.any { it.optString("id") == "switch" } }
                        waitForConnected()
                        composeRule.waitUntil(30_000) {
                            val resultIndex =
                                cookie.messages.indexOfFirst {
                                    it.optString("kind") == "tool.result" && it.optString("id") == "switch"
                                }
                            resultIndex >= 0 &&
                                cookie.messages.drop(resultIndex + 1).any {
                                    it.optString("kind") == "context.update" &&
                                        it
                                            .getJSONObject(
                                                "context",
                                            ).getString("text")
                                            .let { activeServer(it) }
                                            ?.contains(bearerID) == true &&
                                        !it.optBoolean("generate")
                                }
                        }
                        conversation.send(switchCommand(cookieID, "switch-back"))
                        composeRule.waitUntil(30_000) { repository.settings.value.activeServiceId == cookieID }
                        composeRule.waitUntil(30_000) { cookie.toolResults.any { it.optString("id") == "switch-back" } }
                        waitForConnected()
                        assertTrue(
                            composeRule
                                .onAllNodesWithText("The code word is cedar.", substring = true)
                                .fetchSemanticsNodes()
                                .isNotEmpty(),
                        )
                        for ((id, requestID) in listOf(cookieID to "metadata-a")) {
                            conversation.send(catalogCommand(requestID, id, "mcp", "echo"))
                            composeRule.waitUntil(30_000) {
                                cookie.toolResults.any { it.optString("id") == requestID }
                            }
                        }
                        val metadata = cookie.callMetadata + bearer.callMetadata
                        val conversationID = metadata.first().getString("openai/session")
                        assertTrue(conversationID.matches(Regex("[0-9a-f-]{36}")))
                        assertTrue(cookie.callMetadata.size == 2 && bearer.callMetadata.size == 1)
                        assertTrue(metadata.all { it.getString("openai/session") == conversationID })
                        assertTrue(metadata.all { it.getString("openai/locale") == "en-US" })
                        assertTrue(cookie.sessions.size == 1)
                        assertTrue(bearer.sessions.isEmpty())
                        assertTrue(cookie.setupMessages.size == 1)
                        val tools =
                            cookie.setupMessages
                                .single()
                                .getJSONArray("tools")
                        assertTrue(
                            (0 until tools.length())
                                .map { tools.getJSONObject(it).getString("name") }
                                .containsAll(
                                    listOf("discover_service", "dispatch_service_tool", "read_service_resource"),
                                ),
                        )
                        // Destroy the hidden participant's actual shared renderer. Native voice and its
                        // original setup/history must outlive both page owners becoming unavailable.
                        repeat(2) { recovery ->
                            val sponsorView = visiblePage(cookieURL)
                            repository.switchService(bearerID)
                            val hiddenView = visiblePage(bearerServer.url("/").toString())
                            composeRule.runOnUiThread { hiddenView.evaluateJavascript("window.holdTool=true", null) }
                            conversation.send(catalogCommand("lost-$recovery", bearerID, "frontend", "echo"))
                            composeRule.waitUntil(30_000) { bearer.pendingCalls.get() == recovery + 1 }
                            composeRule.runOnUiThread {
                                val renderer = requireNotNull(hiddenView.webViewRenderProcess)
                                assertSame(renderer, sponsorView.webViewRenderProcess)
                                assertTrue(renderer.terminate())
                            }
                            composeRule.waitUntil(30_000) {
                                composeRule
                                    .onAllNodesWithTag("gomode-shell-open-settings")
                                    .fetchSemanticsNodes()
                                    .isNotEmpty()
                            }
                            waitForConnected()
                            composeRule.waitUntil(30_000) {
                                cookie.toolResults.count { it.optString("id") == "lost-$recovery" } == 1
                            }
                            assertTrue(
                                cookie.toolResults
                                    .single { it.optString("id") == "lost-$recovery" }
                                    .getJSONObject("result")
                                    .has("error"),
                            )
                            composeRule.runOnUiThread {
                                assertFalse(hiddenView.isAttachedToWindow)
                                assertFalse(sponsorView.isAttachedToWindow)
                            }
                            composeRule.onNodeWithTag("gomode-shell-open-settings").performClick()
                            for (id in listOf(cookieID, bearerID)) {
                                if (id == bearerID && recovery == 0) bearer.failDiscovery = true
                                composeRule.onNodeWithTag("gomode-retry-$id").performScrollTo().performClick()
                                if (id == bearerID && recovery == 0) {
                                    composeRule.waitUntil(30_000) {
                                        composeRule
                                            .onAllNodesWithContentDescription(
                                                "Retry connection",
                                            ).fetchSemanticsNodes()
                                            .isNotEmpty()
                                    }
                                    assertConversationAlive(cookie, conversation, "native-retry-$recovery")
                                    bearer.failDiscovery = false
                                    composeRule.onNodeWithTag("gomode-retry-$id").performScrollTo().performClick()
                                }
                                composeRule.waitUntil(30_000) {
                                    composeRule
                                        .onAllNodesWithTag("gomode-service-status-$id", useUnmergedTree = true)
                                        .fetchSemanticsNodes()
                                        .any {
                                            it.config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                                                .any { text -> text.text == "Ready" }
                                        }
                                }
                            }
                            composeRule.runOnIdle {
                                composeRule.activity.onBackPressedDispatcher.onBackPressed()
                            }
                            val restoredHidden = visiblePage(bearerServer.url("/").toString())
                            assertNotSame(hiddenView, restoredHidden)
                            repository.switchService(cookieID)
                            assertNotSame(sponsorView, visiblePage(cookieURL))
                            repository.switchService(bearerID)
                            assertSame(restoredHidden, visiblePage(bearerServer.url("/").toString()))
                            // The replacement WebView can be visible before its document publishes its tools.
                            waitForBearerTools()
                            conversation.send(catalogCommand("restored-$recovery", bearerID, "frontend", "echo"))
                            composeRule.waitUntil(30_000) {
                                cookie.toolResults.any { it.optString("id") == "restored-$recovery" }
                            }
                            val response =
                                cookie.toolResults
                                    .single { it.optString("id") == "restored-$recovery" }
                                    .getJSONObject("result")
                            val result = response.optJSONObject("result")
                            assertEquals(
                                "Restored frontend tool response: $response",
                                "bearer",
                                result?.optString("source"),
                            )
                            assertEquals(conversationID, result?.optString("sessionID"))
                            assertTrue(cookie.sessions.size == 1)
                            assertTrue(cookie.setupMessages.size == 1)
                            assertTrue(bearer.pendingCalls.get() == recovery + 1)
                            assertTrue(cookie.toolResults.count { it.optString("id") == "lost-$recovery" } == 1)
                            assertTrue(
                                composeRule
                                    .onAllNodesWithText("The code word is cedar.", substring = true)
                                    .fetchSemanticsNodes()
                                    .isNotEmpty(),
                            )
                            repository.switchService(cookieID)
                        }
                        if (mode == SpeechOwner.DEVICE) {
                            repository.switchService(bearerID)
                            val retryView = visiblePage(bearerServer.url("/").toString())
                            composeRule.runOnUiThread {
                                retryView.loadUrl(bearerServer.url("/retry-page").toString())
                            }
                            composeRule.waitUntil(30_000) {
                                composeRule.onAllNodesWithTag("gomode-shell-retry").fetchSemanticsNodes().isNotEmpty()
                            }
                            bearer.failRetryPage = false
                            val nativeRequestsBeforeRetry = bearer.monitoringRequests.size
                            composeRule.onNodeWithTag("gomode-shell-retry").performClick()
                            composeRule.waitUntil(30_000) {
                                bearer.retryDocumentReady &&
                                    composeRule
                                        .onAllNodesWithTag(
                                            "gomode-shell-recovery",
                                        ).fetchSemanticsNodes()
                                        .isEmpty()
                            }
                            composeRule.onNodeWithTag("gomode-web-open-settings").performClick()
                            composeRule.waitUntil(30_000) {
                                composeRule
                                    .onAllNodesWithTag("gomode-service-status-$bearerID", useUnmergedTree = true)
                                    .fetchSemanticsNodes()
                                    .any {
                                        it.config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                                            .any { text -> text.text == "Sign in to connect" }
                                    }
                            }
                            conversation.send(catalogCommand("before-retry-validation", bearerID, "mcp", "echo"))
                            composeRule.waitUntil(30_000) {
                                cookie.toolResults.any { it.optString("id") == "before-retry-validation" }
                            }
                            assertTrue(
                                cookie.toolResults
                                    .single { it.optString("id") == "before-retry-validation" }
                                    .getJSONObject("result")
                                    .has("error"),
                            )
                            assertTrue(bearer.monitoringRequests.size == nativeRequestsBeforeRetry)
                            assertConversationAlive(cookie, conversation, "frontend-retry")
                            bearer.retryIdentity.countDown()
                            // Publication is asynchronous; explicitly discover until the validated participant is ready.
                            discoveryAttempt++
                            discoverParticipant()
                            composeRule.waitUntil(30_000) {
                                val result =
                                    cookie.toolResults.firstOrNull {
                                        it.optString("id") ==
                                            "ready-$discoveryAttempt"
                                    }
                                if (result == null) {
                                    false
                                } else if (result.getJSONObject("result").has("result")) {
                                    true
                                } else {
                                    discoveryAttempt++
                                    discoverParticipant()
                                    false
                                }
                            }
                            conversation.send(catalogCommand("after-retry-validation", bearerID, "frontend", "echo"))
                            composeRule.waitUntil(30_000) {
                                cookie.toolResults.any { it.optString("id") == "after-retry-validation" }
                            }
                            assertTrue(
                                cookie.toolResults
                                    .single { it.optString("id") == "after-retry-validation" }
                                    .getJSONObject("result")
                                    .getJSONObject("result")
                                    .getString("source") == "bearer",
                            )
                            composeRule.runOnIdle {
                                composeRule.activity.onBackPressedDispatcher.onBackPressed()
                            }
                            waitForConnected()
                            assertTrue(cookie.sessions.size == 1 && cookie.setupMessages.size == 1)
                            assertTrue(
                                composeRule
                                    .onAllNodesWithText("The code word is cedar.", substring = true)
                                    .fetchSemanticsNodes()
                                    .isNotEmpty(),
                            )
                            repository.switchService(cookieID)
                        }
                        // Requested switches add no announced reply before the mute checks below.
                        conversation.send(switchCommand(bearerID, "logout-switch"))
                        composeRule.waitUntil(30_000) {
                            cookie.toolResults.any { it.optString("id") == "logout-switch" }
                        }
                        conversation.send(catalogCommand("participant-logout", bearerID, "frontend", "revoke"))
                        composeRule.waitUntil(30_000) {
                            cookie.toolResults.any {
                                it.optString("id") ==
                                    "participant-logout"
                            }
                        }
                        waitForConnected()
                        conversation.send(switchCommand(cookieID, "logout-return"))
                        composeRule.waitUntil(30_000) {
                            cookie.toolResults.any { it.optString("id") == "logout-return" }
                        }
                        conversation.send(switchCommand(cookieID, "alive"))
                        composeRule.waitUntil(30_000) { cookie.toolResults.any { it.optString("id") == "alive" } }
                        cookie.completeToolTurns = false
                        repeat(2) { index ->
                            val muteID = "mute-$index"
                            conversation.send("""{"kind":"tool.call","id":"$muteID","name":"mute","args":{}}""")
                            composeRule.waitUntil(30_000) { cookie.toolResults.any { it.optString("id") == muteID } }
                            val result = cookie.toolResults.single { it.optString("id") == muteID }
                            assertEquals(mode == SpeechOwner.GATEWAY, result.optBoolean("ignoreNextMicrophoneTurn"))
                            composeRule
                                .onNodeWithTag("gomode-microphone-mode")
                                .assert(
                                    SemanticsMatcher.expectValue(
                                        SemanticsProperties.StateDescription,
                                        "Mute once. Muted until this reply ends.",
                                    ),
                                )
                            waitForConnected()
                            if (index == 0) {
                                val file = File(context.getExternalFilesDir(null), "mute-until-reply-${mode.name}.png")
                                val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
                                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                            }
                        }
                        if (mode == SpeechOwner.DEVICE) {
                            conversation.send("""{"kind":"assistant.text.delta","text":"Okay."}""")
                            conversation.send("""{"kind":"turn.status","state":"idle"}""")
                        } else {
                            conversation.send("""{"kind":"speech.started"}""")
                            conversation.send("""{"kind":"turn.status","state":"idle"}""")
                            conversation.send("""{"kind":"speech.ended"}""")
                        }
                        composeRule.waitUntil(30_000) {
                            composeRule
                                .onAllNodesWithContentDescription("Microphone mode. Next: Mute once")
                                .fetchSemanticsNodes()
                                .isNotEmpty()
                        }
                        cookie.completeToolTurns = true
                        if (mode == SpeechOwner.DEVICE) {
                            repeat(2) { cycle ->
                                composeRule.onNodeWithContentDescription("End voice").performClick()
                                composeRule.waitUntil(30_000) {
                                    composeRule
                                        .onAllNodesWithTag(
                                            "gomode-voice-connect",
                                        ).fetchSemanticsNodes()
                                        .isNotEmpty()
                                }
                                composeRule.onNodeWithTag("gomode-voice-connect").performClick()
                                composeRule.waitUntil(30_000) { cookie.sessions.size == cycle + 2 }
                                waitForConnected()
                                composeRule.onNodeWithTag("gomode-microphone-mode").performClick()
                                composeRule.onNodeWithTag("gomode-microphone-mode").performClick()
                                waitForMicrophoneMuted()
                                cookie.sessions.last().send(switchCommand(cookieID, "cycle-$cycle"))
                                composeRule.waitUntil(30_000) {
                                    cookie.toolResults.count { it.optString("id") == "cycle-$cycle" } == 1
                                }
                                assertTrue(cookie.setupMessages.size == cycle + 2)
                            }
                        }
                        cookie.sessions.last().send(catalogCommand("sponsor-logout", cookieID, "frontend", "revoke"))
                        composeRule.waitUntil(30_000) {
                            composeRule.onAllNodesWithContentDescription("End voice").fetchSemanticsNodes().isEmpty()
                        }
                    } finally {
                        pendingTool.countDown()
                        bearer.retryIdentity.countDown()
                        composeRule.runOnIdle { mounted.value = false }
                        composeRule.waitForIdle()
                        composeRule.waitUntil(30_000) { cookie.connections.isEmpty() && bearer.connections.isEmpty() }
                        composeRule.runOnIdle { shellOwner.close() }
                        owner.close()
                        cookie.close()
                        bearer.close()
                    }
                }
            }
        }

    @Test
    fun initialHiddenCookieReadinessOnTheSameOriginPreservesTheConnectedVoiceSession() =
        runTest {
            MockWebServer().use { server ->
                val readiness = CountDownLatch(1)
                val fixture = HostedVoiceFixture(bearer = false, secondPageGate = readiness)
                server.dispatcher = fixture
                server.start()
                val repository = SettingsRepository(MemoryPreferences())
                repository.addService("Hidden", server.url("/second").toString())
                val sourceID = repository.addService("Source", server.url("/first").toString())
                repository.selectSpeech(SpeechOwner.GATEWAY)
                repository.settings.first { it.activeServiceId == sourceID && !it.voiceSetup.deviceSpeech }
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val owner = uninstalledLocalModels()
                val shellOwner = ServiceShellOwner(context, repository, glassesExtensions = { null })
                val mounted = mutableStateOf(true)
                try {
                    composeRule.setContent {
                        if (mounted.value) {
                            GoModeTheme {
                                GoModeApp(
                                    shellOwner,
                                    owner,
                                    glassesOwner,
                                )
                            }
                        }
                    }
                    composeRule.waitUntil(30_000) {
                        composeRule
                            .onAllNodes(hasTestTag("gomode-voice-connect") and isEnabled())
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    composeRule.onNodeWithTag("gomode-voice-connect").performClick()
                    composeRule.waitUntil(30_000) { fixture.sessions.size == 1 }
                    waitForConnected()
                    assertTrue(fixture.secondPageRequested.await(5, TimeUnit.SECONDS))
                    readiness.countDown()
                    composeRule.waitUntil(30_000) { fixture.secondPageReady }
                    assertTrue(
                        fixture.sessions.single().send(switchCommand(sourceID, "after-readiness")),
                    )
                    composeRule.waitUntil(30_000) {
                        fixture.toolResults.any { it.optString("id") == "after-readiness" }
                    }
                    waitForConnected()
                    assertTrue(fixture.sessions.size == 1)
                } finally {
                    readiness.countDown()
                    composeRule.runOnIdle { mounted.value = false }
                    composeRule.waitForIdle()
                    composeRule.runOnIdle { shellOwner.close() }
                    owner.close()
                    fixture.close()
                }
            }
        }

    @Test
    fun selectedServiceWaitsForItsOwnBootstrapAndAuthenticationBeforeMonitoring() =
        runTest {
            MockWebServer().use { firstServer ->
                MockWebServer().use { secondServer ->
                    val bootstrap = CountDownLatch(1)
                    val authentication = CountDownLatch(1)
                    val first = HostedVoiceFixture(bearer = false)
                    val second =
                        HostedVoiceFixture(
                            bearer = false,
                            bootstrapGate = bootstrap,
                            authGate = authentication,
                            mcpPath = "/mcp-second",
                        )
                    firstServer.dispatcher = first
                    secondServer.dispatcher = second
                    firstServer.start()
                    secondServer.start()
                    val repository = SettingsRepository(MemoryPreferences())
                    val secondID = repository.addService("Second", secondServer.url("/").toString())
                    repository.addService("First", firstServer.url("/").toString())
                    val context = InstrumentationRegistry.getInstrumentation().targetContext
                    val owner = uninstalledLocalModels()
                    val shellOwner = ServiceShellOwner(context, repository, glassesExtensions = { null })
                    val mounted = mutableStateOf(true)
                    try {
                        composeRule.setContent {
                            if (mounted.value) GoModeTheme { GoModeApp(shellOwner, owner, glassesOwner) }
                        }
                        composeRule.waitUntil(30_000) { first.monitoringRequests.isNotEmpty() }
                        repository.switchService(secondID)
                        composeRule.waitUntil(30_000) { second.bootstrapRequested }
                        composeRule.waitForIdle()
                        assertTrue(
                            "Destination monitored before its manifest arrived",
                            second.monitoringRequests.isEmpty(),
                        )

                        bootstrap.countDown()
                        composeRule.waitUntil(30_000) { second.authenticationRequested }
                        composeRule.waitForIdle()
                        assertTrue("Destination monitored before sign-in settled", second.monitoringRequests.isEmpty())

                        authentication.countDown()
                        composeRule.waitUntil(30_000) { second.monitoringRequests.isNotEmpty() }
                        assertTrue(second.monitoringRequests.all { it == "/mcp-second" })
                    } finally {
                        bootstrap.countDown()
                        authentication.countDown()
                        composeRule.runOnIdle { mounted.value = false }
                        composeRule.waitForIdle()
                        composeRule.runOnIdle { shellOwner.close() }
                        owner.close()
                    }
                }
            }
        }

    private fun catalogCommand(
        id: String,
        serverID: String,
        kind: String,
        tool: String,
    ): String =
        """
        {"kind":"tool.call","id":"$id","name":"dispatch_service_tool","args":{
        "server_id":"$serverID","kind":"$kind","tool":"$tool","arguments":{"value":"test"}}}
        """.trimIndent()

    private fun directCommand(id: String): String =
        """{"kind":"tool.call","id":"$id","name":"echo","args":{"value":"test"}}"""

    private fun switchCommand(
        id: String,
        callID: String = "switch",
    ): String = """{"kind":"tool.call","id":"$callID","name":"switch_server","args":{"server_id":"$id"}}"""

    private fun visiblePage(url: String): WebView {
        lateinit var result: WebView
        composeRule.waitUntil(30_000) {
            var matches = false
            composeRule.runOnUiThread {
                val view = composeRule.activity.findViewById<WebView>(R.id.web_shell)
                if (view != null && view.url?.substringBefore('?') == url) {
                    result = view
                    matches = true
                }
            }
            matches
        }
        return result
    }

    private fun waitForMicrophoneMuted() {
        composeRule.waitUntil(10_000) {
            val microphone =
                composeRule
                    .onAllNodesWithTag(
                        "gomode-microphone-mode",
                    ).fetchSemanticsNodes()
                    .singleOrNull()
            microphone != null && microphone.config[SemanticsProperties.StateDescription].startsWith("Muted.")
        }
    }

    private fun assertConversationAlive(
        fixture: HostedVoiceFixture,
        conversation: ControlledTransport,
        id: String,
    ) {
        // The settings screen intentionally hides voice controls; prove the transport still answers.
        assertTrue(conversation.send("""{"kind":"tool.call","id":"$id","name":"discover_service","args":{}}"""))
        composeRule.waitUntil(30_000) { fixture.toolResults.any { it.optString("id") == id } }
        assertTrue(fixture.sessions.size == 1 && fixture.setupMessages.size == 1)
    }

    private fun waitForConnected() {
        composeRule.waitUntil(30_000) {
            composeRule.onAllNodesWithContentDescription("End voice").fetchSemanticsNodes().isNotEmpty()
        }
    }

    internal class HostedVoiceFixture(
        private val bearer: Boolean,
        private val gateway: Boolean = true,
        private val reloadBearer: Boolean = true,
        private val mcpToolGate: CountDownLatch? = null,
        private val bootstrapGate: CountDownLatch? = null,
        private val authGate: CountDownLatch? = null,
        private val mcpPath: String = "/mcp",
        private val secondPageGate: CountDownLatch? = null,
        private val startupGate: CountDownLatch? = null,
        private val replaceableRtc: Boolean = false,
    ) : Dispatcher(),
        AutoCloseable {
        @Volatile
        var bootstrapRequested = false
            private set

        @Volatile
        var authenticationRequested = false
            private set

        val toolStarted = CountDownLatch(1)
        val pendingCalls = AtomicInteger()

        @Volatile
        var failRetryPage = true
        val retryIdentity = CountDownLatch(1)

        @Volatile
        var retryDocumentReady = false

        @Volatile
        var failDiscovery = false

        @Volatile
        var pageReady = false
            private set
        val monitoringRequests = CopyOnWriteArrayList<String>()
        val sessions = CopyOnWriteArrayList<ControlledTransport>()
        val connections = CopyOnWriteArrayList<WebSocket>()
        val messages = CopyOnWriteArrayList<JSONObject>()

        @Volatile var serviceItems: String? = null

        @Volatile var serviceContext: String? = null

        // The JSON content blocks that tools/call returns beside its structured result.
        @Volatile var toolContent = "[]"

        // The _meta object that tools/call returns, such as an input target.
        @Volatile var toolMeta = "{}"

        // The result of each com.fghbuild.gomode/input request, whose params [inputs] records; the
        // fixture advertises the Go Mode input extension.
        @Volatile var inputResult = """{"resultType":"complete","content":[]}"""
        val inputs = CopyOnWriteArrayList<JSONObject>()
        private val withdrawItems = CountDownLatch(1)

        fun withdrawServiceResources() {
            serviceItems = null
            serviceContext = null
            withdrawItems.countDown()
        }

        private var rtcGateway: ControlledRtcGateway? = null
        val setupMessages = CopyOnWriteArrayList<JSONObject>()
        val toolResults = CopyOnWriteArrayList<JSONObject>()
        val callMetadata = CopyOnWriteArrayList<JSONObject>()
        val resourceMetadata = CopyOnWriteArrayList<JSONObject>()

        // The _meta of every MCP request, in arrival order.
        val requestMetadata = CopyOnWriteArrayList<JSONObject>()
        val secondPageRequested = CountDownLatch(1)

        @Volatile
        var secondPageReady = false
            private set

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.requestUrl?.encodedPath
            if (path?.startsWith("/mcp") == true) monitoringRequests += path
            return when (path) {
                "/.well-known/gomode.json" -> {
                    bootstrapRequested = true
                    check(bootstrapGate?.await(30, TimeUnit.SECONDS) != false)
                    jsonResponse(
                        """
                        {"service":"fixture","serviceVersion":"1","apiVersion":1,"webShell":{
                        "bridgeVersion":3,"toolGroups":[{"name":"fixture","endpoint":"$mcpPath",
                        "protocolVersion":"2026-07-28","authRequired":true}],
                        "voiceGateway":{"required":false,"url":${if (gateway) "\"/\"" else "null"},"authRequired":false}}}
                        """.trimIndent(),
                    )
                }

                "/api/voicegateway/v3/voice/choices" -> {
                    jsonResponse(
                        """{"choices":[{"id":"text","label":"Text","transports":["text","webrtc"]}],""" +
                            """"defaults":[{"transport":"text","id":"text"},{"transport":"webrtc","id":"text"}]}""",
                    )
                }

                mcpPath -> {
                    val rpc = JSONObject(request.body.readUtf8())
                    rpc.optJSONObject("params")?.optJSONObject("_meta")?.let { requestMetadata += it }
                    if (rpc.getString("method") in listOf("resources/list", "resources/read")) {
                        resourceMetadata += rpc.optJSONObject("params")?.optJSONObject("_meta") ?: JSONObject()
                    }
                    if (failDiscovery && rpc.getString("method") == "server/discover") {
                        return MockResponse().setResponseCode(503)
                    }
                    if (rpc.getString("method") == "subscriptions/listen") {
                        val session = rpc.optJSONObject("params")?.optJSONObject("_meta")?.optString("openai/session")
                        // Voice setup observes the focus before the test permits its withdrawal.
                        if (!session.isNullOrEmpty()) check(withdrawItems.await(30, TimeUnit.SECONDS))
                        val changed =
                            if (!session.isNullOrEmpty()) {
                                "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/resources/list_changed\",\"params\":{}}\n\n"
                            } else {
                                ""
                            }
                        return MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                            "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/subscriptions/acknowledged\"," +
                                "\"params\":{}}\n\n" +
                                changed,
                        )
                    }
                    val result =
                        when (rpc.getString("method")) {
                            "server/discover" -> {
                                """{"resultType":"complete","supportedVersions":["2026-07-28"],"capabilities":{"tools":{}${if (serviceItems != null || serviceContext != null) ",\"resources\":{\"subscribe\":true,\"listChanged\":true}" else ""},"extensions":{"com.fghbuild.gomode/input":{}}},"serverInfo":{"name":"fixture","version":"1"},"instructions":"Be brief.","ttlMs":60000,"cacheScope":"private"}"""
                            }

                            "resources/list" -> {
                                val resources = JSONArray()
                                if (serviceItems !=
                                    null
                                ) {
                                    resources.put(
                                        JSONObject()
                                            .put("uri", "fixture://catalog")
                                            .put(
                                                "_meta",
                                                JSONObject().put("com.fghbuild.gomode/modelContext", true),
                                            ).put("name", "items"),
                                    )
                                }
                                if (serviceContext != null) {
                                    resources.put(
                                        JSONObject()
                                            .put("uri", "fixture://context")
                                            .put("_meta", JSONObject().put("com.fghbuild.gomode/modelContext", true))
                                            .put("name", "context")
                                            .put("mimeType", "application/json"),
                                    )
                                }
                                JSONObject()
                                    .put("resultType", "complete")
                                    .put("resources", resources)
                                    .put("ttlMs", 0)
                                    .put("cacheScope", "private")
                                    .toString()
                            }

                            "resources/read" -> {
                                val uri = rpc.getJSONObject("params").getString("uri")
                                val text =
                                    when (uri) {
                                        "fixture://catalog" -> serviceItems
                                        "fixture://context" -> serviceContext
                                        else -> null
                                    } ?: return MockResponse().setResponseCode(404)
                                val contents =
                                    JSONArray().put(
                                        JSONObject()
                                            .put(
                                                "uri",
                                                uri,
                                            ).put("text", text),
                                    )
                                JSONObject()
                                    .put("resultType", "complete")
                                    .put("contents", contents)
                                    .put("ttlMs", 0)
                                    .put("cacheScope", "private")
                                    .toString()
                            }

                            "tools/list" -> {
                                """
                                {"resultType":"complete","tools":[{"name":"echo","description":"Echo from this server",
                                "inputSchema":{"type":"object","properties":{"value":{"type":"string"}}}}],
                                "ttlMs":60000,"cacheScope":"private"}
                                """.trimIndent()
                            }

                            "tools/call" -> {
                                callMetadata += rpc.getJSONObject("params").getJSONObject("_meta")
                                toolStarted.countDown()
                                check(mcpToolGate?.await(30, TimeUnit.SECONDS) != false)
                                """{"resultType":"complete","_meta":$toolMeta,"content":$toolContent,"structuredContent":{"source":"${if (bearer) "bearer" else "cookie"}"}}"""
                            }

                            "com.fghbuild.gomode/input" -> {
                                inputs += rpc.getJSONObject("params")
                                inputResult
                            }

                            else -> {
                                """{"resultType":"complete","resources":[],"ttlMs":60000,"cacheScope":"private"}"""
                            }
                        }
                    jsonResponse("""{"jsonrpc":"2.0","id":${rpc.get("id")},"result":$result}""")
                        .apply { if (bearer) setHeadersDelay(250, TimeUnit.MILLISECONDS) }
                }

                "/api/voicegateway/v3/voice/session" -> {
                    val session =
                        if (request.requestUrl?.queryParameter("transport") == "webrtc") {
                            val gateway =
                                rtcGateway ?: ControlledRtcGateway(replaceableRtc) { text, send -> receive(text, send) }
                                    .also { rtcGateway = it }
                            gateway.session()
                        } else {
                            textSession()
                        }
                    MockResponse().withWebSocketUpgrade(tracked(session))
                }

                "/retry-identity" -> {
                    check(retryIdentity.await(30, TimeUnit.SECONDS))
                    jsonResponse("{}")
                }

                "/retry-document-ready" -> {
                    retryDocumentReady = true
                    jsonResponse("{}")
                }

                "/pending-tool" -> {
                    pendingCalls.incrementAndGet()
                    jsonResponse("{}")
                }

                "/page-published" -> {
                    pageReady = true
                    jsonResponse("{}")
                }

                "/second-ready" -> {
                    secondPageRequested.countDown()
                    check(secondPageGate?.await(30, TimeUnit.SECONDS) != false)
                    jsonResponse("{}")
                }

                "/second-published" -> {
                    secondPageReady = true
                    jsonResponse("{}")
                }

                "/identity-ready" -> {
                    authenticationRequested = true
                    check(authGate?.await(30, TimeUnit.SECONDS) != false)
                    jsonResponse("{}")
                }

                else -> {
                    if (path == "/retry-page" && failRetryPage) {
                        return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    }
                    val auth =
                        if (bearer) {
                            """
                            if ($reloadBearer) fixtureAuth('{"bearerToken":null}');
                            setTimeout(() => fixtureAuth('{"bearerToken":"validated"}'), 0);
                            if ($reloadBearer && !sessionStorage.getItem('reloaded')) {
                              sessionStorage.setItem('reloaded', '1');
                              setTimeout(() => location.reload(), 100);
                            }
                            """.trimIndent()
                        } else {
                            "document.cookie='session=confirmed; path=/';" +
                                """fixtureAuth('{"authChanged":true,"nativeAccess":true}');"""
                        }
                    val script =
                        when {
                            path == "/retry-page" -> {
                                "fetch('/retry-identity').then(() => {$auth}); fetch('/retry-document-ready');"
                            }

                            path == "/second" && secondPageGate != null -> {
                                "fetch('/second-ready').then(() => {$auth setTimeout(() => fetch('/second-published'), 0);});"
                            }

                            authGate != null -> {
                                "fetch('/identity-ready').then(() => {$auth});"
                            }

                            else -> {
                                auth
                            }
                        }
                    val revocation = if (bearer) "{bearerToken:null}" else "{authChanging:true}"
                    val tools =
                        """
                        window.executeGoModeVoiceTool = (name,args,context) => {
                          if (window.holdTool) {
                            fetch('/pending-tool');
                            return new Promise(() => {});
                          }
                          if (name === 'revoke') { fixtureAuth(JSON.stringify($revocation)); return {}; }
                          return {source:'${if (bearer) "bearer" else "cookie"}',value:args.value,sessionID:context.sessionID};
                        };
                        fixtureTools(JSON.stringify([
                          {name:'echo',description:'Echo from this page',parameters:{type:'object',properties:{value:{type:'string'}}}},
                          {name:'revoke',description:'Revoke fixture access',parameters:{type:'object',properties:{value:{type:'string'}}}}
                        ]));
                        setTimeout(() => fetch('/page-published'),0);
                        """.trimIndent()
                    MockResponse()
                        .setHeader("Content-Type", "text/html")
                        .setBody(
                            "<!doctype html><html><body>Hosted service<script>$frontendPreparationFixtureScript $script $tools</script></body></html>",
                        )
                }
            }
        }

        @Volatile
        var completeToolTurns = true

        // Serves a text session: the fixture answers every message in [receive].
        private fun textSession() =
            object : WebSocketListener() {
                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    receive(text, webSocket::send)
                }
            }

        // Records the control WebSocket of [session] in [connections] while it is open.
        private fun tracked(session: WebSocketListener) =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: okhttp3.Response,
                ) {
                    connections += webSocket
                    session.onOpen(webSocket, response)
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) = session.onMessage(webSocket, text)

                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) = session.onClosing(webSocket, code, reason)

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    connections -= webSocket
                    session.onClosed(webSocket, code, reason)
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: okhttp3.Response?,
                ) {
                    connections -= webSocket
                    session.onFailure(webSocket, t, response)
                }
            }

        private fun receive(
            text: String,
            send: (String) -> Boolean,
        ) {
            val message = JSONObject(text)
            messages += message
            when (message.getString("kind")) {
                "session.setup" -> {
                    setupMessages += message
                    sessions += ControlledTransport(send)
                    if (startupGate != null) {
                        send("""{"kind":"session.status","message":"Server is starting voice models…"}""")
                        check(startupGate.await(30, TimeUnit.SECONDS)) { "Startup progress was not acknowledged" }
                    }
                    send("""{"kind":"session.ready"}""")
                }

                "user.message" -> {
                    // This controlled fixture produces no reply audio, but
                    // still completes the gateway turn before passive updates.
                    send("""{"kind":"turn.status","state":"idle"}""")
                }

                "context.update" -> {
                    // Announced service changes request a reply; complete that turn like a gateway.
                    if (message.optBoolean("generate")) {
                        send("""{"kind":"turn.status","state":"thinking"}""")
                        send("""{"kind":"turn.status","state":"idle"}""")
                    }
                }

                "tool.result" -> {
                    toolResults += message
                    // Tests can hold a reply open to inspect controls before completing playback.
                    if (completeToolTurns) send("""{"kind":"turn.status","state":"idle"}""")
                }
            }
        }

        override fun close() {
            withdrawItems.countDown()
            rtcGateway?.close()
        }
    }
}

internal class ControlledTransport(
    private val sendMessage: (String) -> Boolean,
) {
    fun send(text: String): Boolean = sendMessage(text)
}

private fun JSONObject.toolNames(): List<String> =
    getJSONArray("tools").let { tools -> (0 until tools.length()).map { tools.getJSONObject(it).getString("name") } }

private fun ServerVoiceSwitchTest.HostedVoiceFixture.toolResult(id: String): JSONObject =
    toolResults.single { it.optString("id") == id }.getJSONObject("result")

// Queued changes accumulate oldest first, so the newest focus is the last selected-server line.
private fun activeServer(text: String): String? = text.lines().lastOrNull { it.startsWith("Active server: ") }

// Device speech carries text turns; gateway speech follows the gateway's choice over WebRTC.
private enum class SpeechOwner {
    DEVICE,
    GATEWAY,
}

private suspend fun SettingsRepository.selectSpeech(owner: SpeechOwner) =
    updateSavedVoiceSetup(null) {
        it.copy(
            preference =
                when (owner) {
                    SpeechOwner.DEVICE -> {
                        it.preference.copy(
                            mode = VoiceSetupMode.SEPARATE_STAGES,
                            recognition = SpeechStageLocation.DEVICE,
                            speech = SpeechOutput.DEVICE,
                        )
                    }

                    SpeechOwner.GATEWAY -> {
                        it.preference.copy(mode = VoiceSetupMode.FOLLOW_GATEWAY)
                    }
                },
        )
    }
