// Compose tests for when the voice panel opens its transcript: on session start, unless glasses show it.
package com.fghbuild.gomode.voice

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.fghbuild.gomode.LoadTolerantComposeRule
import com.fghbuild.gomode.R
import com.fghbuild.gomode.english
import com.fghbuild.gomode.ui.theme.GoModeTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VoicePanelTranscriptTest {
    @get:Rule
    val composeRule = LoadTolerantComposeRule()

    private val voiceState = mutableStateOf(VoiceState())

    @Test
    fun aStartingSessionShowsTheTranscript() {
        showPanel(glassesConnected = false)
        startSession()
        composeRule.onNodeWithTag("gomode-voice-transcript").assertIsDisplayed()
    }

    @Test
    fun aStartingSessionKeepsTheTranscriptBehindItsToggleWhileGlassesAreConnected() {
        showPanel(glassesConnected = true)
        startSession()
        composeRule.onNodeWithTag("gomode-voice-transcript").assertDoesNotExist()
        composeRule.onNodeWithContentDescription(english(R.string.voiceui_show_transcript)).performClick()
        composeRule.onNodeWithTag("gomode-voice-transcript").assertIsDisplayed()
    }

    private fun startSession() {
        voiceState.value =
            VoiceState(
                connected = true,
                transcript = listOf(TranscriptEntry(TranscriptSpeaker.USER, "What is next?", true)),
            )
        composeRule.waitForIdle()
    }

    private fun showPanel(glassesConnected: Boolean) {
        composeRule.setContent {
            GoModeTheme {
                VoicePanel(
                    voiceState = voiceState.value,
                    voiceEnabled = true,
                    onConnect = {},
                    onDisconnect = {},
                    onSelectMicrophoneMode = {},
                    onSelectDevice = {},
                    onOpenSettings = {},
                    serviceReconnect = null,
                    onCycleApp = {},
                    canCycleApps = false,
                    issues = emptyList(),
                    onDismissIssues = {},
                    onOpenAppSettings = {},
                    glassesConnected = glassesConnected,
                )
            }
        }
        composeRule.waitForIdle()
    }
}
