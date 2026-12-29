// Emulator test of the voice panel under a hosted page, with the captures of the voice preview reference.
package com.fghbuild.gomode.voice

import android.media.AudioDeviceInfo
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.fghbuild.gomode.R
import com.fghbuild.gomode.english
import com.fghbuild.gomode.ui.theme.GoModeTheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class VoicePanelSceneTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun documentationSceneShowsTasksAndAnOngoingConversation() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val html = assets.open("host.html").bufferedReader().use { it.readText() }
        val scene = JSONObject(assets.open("conversation.json").bufferedReader().use { it.readText() })
        val entries = scene.getJSONArray("transcript")
        val transcript =
            (0 until entries.length()).map { index ->
                val entry = entries.getJSONObject(index)
                TranscriptEntry(
                    speaker =
                        when (entry.getString("speaker")) {
                            "user" -> TranscriptSpeaker.USER
                            "assistant" -> TranscriptSpeaker.ASSISTANT
                            else -> error("Invalid fixture speaker")
                        },
                    text = entry.getString("text"),
                    final = entry.getBoolean("final"),
                )
            }
        val state =
            mutableStateOf(
                VoiceState(
                    connected = false,
                    activeTool = scene.getString("tool"),
                    transcript = transcript,
                    availableDevices =
                        listOf(
                            AudioDevice(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Phone speaker"),
                            AudioDevice(2, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, "Earpiece"),
                        ),
                    selectedDeviceId = 1,
                ),
            )
        val loaded = AtomicBoolean(false)
        composeRule.runOnUiThread { composeRule.activity.enableEdgeToEdge() }
        composeRule.setContent {
            GoModeTheme {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
                    AndroidView(
                        modifier = Modifier.weight(1f),
                        factory = { context ->
                            WebView(context).apply {
                                webViewClient =
                                    object : WebViewClient() {
                                        override fun onPageFinished(
                                            view: WebView?,
                                            url: String?,
                                        ) {
                                            loaded.set(true)
                                        }
                                    }
                                loadDataWithBaseURL("https://fixture.invalid/", html, "text/html", "UTF-8", null)
                            }
                        },
                        onRelease = { it.destroy() },
                    )
                    VoicePanel(
                        voiceState = state.value,
                        voiceEnabled = true,
                        onConnect = {
                            state.value =
                                state.value.copy(
                                    connected = true,
                                    activeTool = scene.getString("tool"),
                                    toolHistory =
                                        listOf(
                                            ToolInvocation(1, "task_list"),
                                            ToolInvocation(2, "project_read"),
                                            ToolInvocation(3, scene.getString("tool")),
                                        ),
                                )
                        },
                        onDisconnect = { state.value = state.value.copy(connected = false, activeTool = null) },
                        onSelectMicrophoneMode = { state.value = state.value.copy(microphoneMode = it) },
                        onSelectDevice = { state.value = state.value.copy(selectedDeviceId = it) },
                        onOpenSettings = {},
                        serviceReconnect = null,
                        onCycleApp = {},
                        canCycleApps = true,
                        issues = emptyList(),
                        onDismissIssues = {},
                        onOpenAppSettings = {},
                    )
                }
            }
        }
        composeRule.waitUntil(10_000) { loaded.get() }
        composeRule.onNodeWithContentDescription(english(R.string.voiceui_connect)).assertIsDisplayed()
        capture("documentation-idle")
        composeRule.onNodeWithContentDescription(english(R.string.voiceui_connect)).performClick()
        composeRule.onNodeWithContentDescription("Calling tool: ${scene.getString("tool")}…").assertIsDisplayed()
        val log =
            composeRule
                .onNodeWithTag(
                    "gomode-voice-transcript",
                ).assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val end = composeRule.onNodeWithTag("gomode-voice-transcript-end").fetchSemanticsNode().boundsInRoot
        assertTrue("Short transcripts must not reserve empty space", log.bottom - end.bottom < 2f)
        composeRule.onNodeWithContentDescription(english(R.string.voiceui_end_voice)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(english(R.string.voiceui_next_server)).assertIsDisplayed()
        val earpiece = composeRule.onNodeWithTag("gomode-voice-audio-2").assertIsDisplayed()
        val speaker = composeRule.onNodeWithTag("gomode-voice-audio-1").assertIsDisplayed()
        speaker.assertIsOn()
        earpiece.performClick().assertIsOn()
        speaker.performClick().assertIsOn()
        capture("documentation")
        composeRule.onNodeWithContentDescription(english(R.string.voiceui_hide_transcript)).performClick()
        composeRule.onNodeWithTag("gomode-voice-transcript").assertDoesNotExist()
        val restore =
            composeRule
                .onNodeWithContentDescription(
                    english(R.string.voiceui_show_transcript),
                ).assertIsDisplayed()
        val microphone = composeRule.onNodeWithTag("gomode-microphone-mode").fetchSemanticsNode().boundsInRoot
        val routeBounds = speaker.fetchSemanticsNode().boundsInRoot
        val level = composeRule.onNodeWithTag("gomode-voice-level").fetchSemanticsNode().boundsInRoot
        assertEquals(microphone.center.y, routeBounds.center.y, 1f)
        assertEquals(microphone.center.y, level.center.y, 1f)
        val hangup =
            composeRule
                .onNodeWithContentDescription(
                    english(R.string.voiceui_end_voice),
                ).fetchSemanticsNode()
                .boundsInRoot
        assertTrue(microphone.right <= level.left)
        assertTrue(level.right <= hangup.left)
        assertEquals(hangup.center.y, level.center.y, 1f)
        val activity =
            composeRule
                .onNodeWithContentDescription(
                    "Calling tool: ${scene.getString("tool")}…",
                ).fetchSemanticsNode()
                .boundsInRoot
        val restoreBounds = restore.fetchSemanticsNode().boundsInRoot
        assertTrue(restoreBounds.bottom <= activity.top)
        assertTrue(restoreBounds.right <= hangup.left)
        assertEquals(hangup.center.y, restoreBounds.center.y, 1f)
        capture("documentation-hidden")
        composeRule.onNodeWithContentDescription(english(R.string.voiceui_show_transcript)).performClick()
        composeRule.onNodeWithTag("gomode-voice-transcript").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(english(R.string.voiceui_end_voice)).performClick()
        composeRule.onNodeWithContentDescription(english(R.string.voiceui_connect)).assertIsDisplayed()
        speaker.assertIsDisplayed().assertIsOn()
        capture("documentation-ended")
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureVoicePanel") != "true") return
        composeRule.waitForIdle()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        // Touch the inert hosted page so captures show the panel without control focus.
        device.click(device.displayWidth / 2, device.displayHeight / 4)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("gomode-voice-actions").captureToImage()
        device.waitForIdle()
        val path = "/data/local/tmp/gomode-voice-panel-$name.png"
        device.executeShellCommand("screencap -p $path")
        assertTrue(device.executeShellCommand("stat -c %s $path").trim().toLong() > 0)
    }
}
