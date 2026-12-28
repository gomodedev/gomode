// Compose tests for the voice panel's problem list: one line, bullets per key, resolution, and one X.
package com.fghbuild.gomode.voice

import android.graphics.Bitmap
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.fghbuild.gomode.LoadTolerantComposeRule
import com.fghbuild.gomode.R
import com.fghbuild.gomode.english
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.ServerFailure
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.ui.theme.GoModeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

// Where captures of the panel go, relative to the module directory that Gradle runs unit tests in.
private val CAPTURE_DIR = File("build/voice-issues")

@RunWith(RobolectricTestRunner::class)
class VoiceIssueListTest {
    @get:Rule
    val composeRule = LoadTolerantComposeRule()

    private val issues = VoiceIssues()
    private var appSettingsOpened = 0

    @Test
    fun aFieldProblemOfAnotherOriginIsStale() {
        val a = VoiceIssueOrigin.Setup("a", "https://a.example", 0)
        val b = VoiceIssueOrigin.Setup("b", "https://b.example", 0)
        issues.raise(
            VoiceIssueKey.SAVE_SPEAKING_VOICE,
            UserText.Failure(R.string.failed_save_speaking_voice, ErrorDescription(ErrorCause.STORAGE)),
            a,
        )
        issues.raise(
            VoiceIssueKey.SAVE_SPEECH,
            UserText.Failure(R.string.failed_save_speech, ErrorDescription(ErrorCause.STORAGE)),
            a,
        )
        assertEquals(null, issues.state.value.message(VoiceIssueKey.SAVE_SPEAKING_VOICE, b))
        issues.resolveStale(VoiceIssueKey.SAVE_SPEAKING_VOICE, a)
        assertEquals(2, issues.state.value.entries.size)
        issues.resolveStale(VoiceIssueKey.SAVE_SPEAKING_VOICE, b)
        assertEquals(
            listOf(VoiceIssueKey.SAVE_SPEECH),
            issues.state.value.entries
                .map { it.key },
        )
    }

    @Test
    fun aSingleProblemShowsAsOneLineWithoutABullet() {
        issues.raise(VoiceIssueKey.CONNECTION, userText(R.string.voice_gateway_unreachable))
        showPanel()
        composeRule.onAllNodesWithTag("gomode-voice-issue").assertCountEquals(1)
        composeRule.onAllNodesWithTag("gomode-voice-issue-bullet", useUnmergedTree = true).assertCountEquals(0)
        composeRule
            .onNodeWithTag("gomode-voice-issue-message", useUnmergedTree = true)
            .assertTextEquals("Could not reach the voice gateway.")
    }

    @Test
    fun eachKeyShowsOneBulletAndARepeatedKeyReplacesItsBulletInPlace() {
        issues.raise(VoiceIssueKey.CONNECTION, userText(R.string.voice_gateway_unreachable))
        issues.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
        issues.raise(VoiceIssueKey.CONNECTION, userText(R.string.voice_connection_timed_out))
        showPanel()
        composeRule.onAllNodesWithTag("gomode-voice-issue").assertCountEquals(2)
        composeRule.onAllNodesWithTag("gomode-voice-issue-bullet", useUnmergedTree = true).assertCountEquals(2)
        assertEquals(listOf("Voice connection timed out.", "Could not switch the audio device."), shownMessages())
    }

    @Test
    fun aProblemLeavesTheListWhenItsSourceResolvesIt() {
        issues.raise(VoiceIssueKey.CONNECTION, userText(R.string.voice_gateway_unreachable))
        issues.raise(VoiceIssueKey.GATEWAY, userText(R.string.voice_model_failed))
        showPanel()
        composeRule.onAllNodesWithTag("gomode-voice-issue-bullet", useUnmergedTree = true).assertCountEquals(2)
        issues.resolve(VoiceIssueKey.CONNECTION)
        composeRule.waitForIdle()
        assertEquals(listOf("The language model failed."), shownMessages())
        composeRule.onAllNodesWithTag("gomode-voice-issue-bullet", useUnmergedTree = true).assertCountEquals(0)
        issues.resolve(VoiceIssueKey.GATEWAY)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("gomode-voice-issues").assertDoesNotExist()
    }

    @Test
    fun oneXClearsEveryProblemIncludingThoseBeyondTheNewestThree() {
        issues.raise(VoiceIssueKey.CONNECTION, userText(R.string.voice_gateway_unreachable))
        issues.raise(VoiceIssueKey.GATEWAY, userText(R.string.voice_model_failed))
        issues.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
        issues.raise(VoiceIssueKey.CAR_CALL, userText(R.string.voice_call_start_failed))
        showPanel()
        assertEquals(
            listOf(
                "The language model failed.",
                "Could not switch the audio device.",
                "Could not start the voice call.",
            ),
            shownMessages(),
        )
        composeRule.onNodeWithTag("gomode-voice-issues-dismiss").performClick()
        composeRule.waitForIdle()
        assertEquals(emptyList<VoiceIssue>(), issues.state.value.entries)
        composeRule.onNodeWithTag("gomode-voice-issues").assertDoesNotExist()
    }

    @Test
    fun aLongProblemIsCutWithAnEllipsisAndReadInFull() {
        val message = userText(R.string.voice_speech_language_missing, "reason ".repeat(60).trim())
        issues.raise(VoiceIssueKey.SERVER_NOT_READY, message)
        showPanel()
        val shown = shownMessages().single()
        assertEquals(MAX_VOICE_ISSUE_CHARS, shown.length)
        assertEquals('…', shown.last())
        composeRule
            .onNodeWithTag("gomode-voice-issue-message", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(message.english())))
    }

    // A server's saved label of any length leaves the reason in the shown line; the capture shows it.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anUnreadyServerWithALongLabelKeepsItsReason() {
        val label = "Home Assistant on the basement rack behind the second router, kitchen wing ".repeat(3).trim()
        issues.raise(VoiceIssueKey.SERVER_NOT_READY, serverNotReadyMessage(label))
        showPanel()
        assertTrue(shownMessages().single().endsWith("is not ready. Voice continues without its tools."))
        check(CAPTURE_DIR.mkdirs() || CAPTURE_DIR.isDirectory) { "Could not create the capture directory" }
        File(CAPTURE_DIR, "server-not-ready.png").outputStream().use {
            composeRule
                .onRoot()
                .captureToImage()
                .asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    // A gateway's HTTP error keeps its code, message, and request ID under Details, not in the listed sentence.
    @Test
    fun aServerFailuresDetailsShowItsCodeAndRequestId() {
        val unauthorized = ServerFailure(401, "UNAUTHORIZED", "token expired", "req-1")
        issues.raise(
            VoiceIssueKey.CONNECTION,
            voiceConnectionFailed(ErrorDescription(ErrorCause.UNAUTHORIZED, server = unauthorized)),
        )
        showPanel()
        assertEquals(listOf("Voice connection failed. Sign in again."), shownMessages())
        composeRule.onNodeWithTag("gomode-voice-issue-details").performClick()
        composeRule
            .onNodeWithTag("gomode-voice-issue-details-text")
            .assertTextEquals("UNAUTHORIZED: token expired\nRequest ID: req-1")
    }

    @Test
    fun onlyAProblemThatLocalNetworkAccessMayCauseShowsTheHint() {
        issues.raise(VoiceIssueKey.CONNECTION, userText(R.string.voice_gateway_unreachable))
        showPanel()
        composeRule.onNodeWithTag("gomode-voice-issue-local-network").assertDoesNotExist()
        issues.raise(VoiceIssueKey.CAR_CALL, userText(R.string.voice_setup_frontend_not_ready), localNetworkHint = true)
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("gomode-voice-issue-local-network").assertCountEquals(1)
        composeRule.onNodeWithTag("gomode-voice-issue-local-network").assertHasClickAction().performClick()
        assertEquals(1, appSettingsOpened)
    }

    // Above keyguard the settings cannot open, so the shell passes no callback and the hint is plain text.
    @Test
    fun withoutACallbackTheHintOpensNothing() {
        issues.raise(VoiceIssueKey.CAR_CALL, userText(R.string.voice_setup_frontend_not_ready), localNetworkHint = true)
        showPanel(openAppSettings = false)
        composeRule.onNodeWithTag("gomode-voice-issue-message", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("gomode-voice-issue-local-network").assertHasNoClickAction()
    }

    @Test
    fun aSettingsFieldProblemIsListedOnlyWhileSettingsAreHidden() {
        issues.raise(
            VoiceIssueKey.SAVE_SPEECH,
            UserText.Failure(R.string.failed_save_speech, ErrorDescription(ErrorCause.STORAGE)),
        )
        val hide = issues.showSettings()
        showPanel()
        composeRule.onNodeWithTag("gomode-voice-issues").assertDoesNotExist()
        hide()
        hide()
        composeRule.waitForIdle()
        assertEquals(listOf("Could not save the speech output. Storage on this phone is unavailable."), shownMessages())
    }

    private fun shownMessages(): List<String> =
        composeRule
            .onAllNodesWithTag("gomode-voice-issue-message", useUnmergedTree = true)
            .fetchSemanticsNodes()
            .map { node -> node.config[SemanticsProperties.Text].joinToString("") { it.text } }

    // Lists and dismisses like the shell: the X resolves every listed problem.
    private fun showPanel(openAppSettings: Boolean = true) {
        composeRule.setContent {
            val state by issues.state.collectAsState()
            GoModeTheme {
                VoicePanel(
                    voiceState = VoiceState(),
                    voiceEnabled = true,
                    onConnect = {},
                    onDisconnect = {},
                    onSelectMicrophoneMode = {},
                    onSelectDevice = {},
                    onOpenSettings = {},
                    serviceReconnect = null,
                    onCycleApp = {},
                    canCycleApps = false,
                    issues = state.listed,
                    onDismissIssues = { issues.resolve(*state.listed.map { it.key }.toTypedArray()) },
                    onOpenAppSettings = if (openAppSettings) ({ appSettingsOpened++ }) else null,
                )
            }
        }
        composeRule.waitForIdle()
    }
}
