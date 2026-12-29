// Tests the shell's recovery card: Details disclosure, the voice line by cause, the local network hint, and the server switch.
package com.fghbuild.gomode.ui

import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.ServerFailure
import com.fghbuild.gomode.ui.theme.GoModeTheme
import com.fghbuild.gomode.ui.web.ServiceShellState
import com.fghbuild.gomode.ui.web.WebShellLoadState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

private val CAPTURE_DIR = File("build/shell-recovery")

private const val DETAIL = "failed to connect to /192.0.2.1 (port 8765) after 10000ms"

@RunWith(RobolectricTestRunner::class)
class ShellRecoveryStripTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var appSettingsOpened = 0
    private var cycled = 0

    @Test
    fun theLocalNetworkHintOpensTheAppsSettings() {
        show(failure(localNetworkHint = true), openAppSettings = true)
        composeRule.onAllNodesWithTag("gomode-shell-retry").assertCountEquals(1)
        // The card states voice once.
        composeRule.onAllNodesWithText("Voice", substring = true).assertCountEquals(1)
        composeRule
            .onNodeWithTag("gomode-shell-local-network-hint")
            .assertTextEquals("Allow Nearby devices to reach this service on your local network.")
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        assertEquals(1, appSettingsOpened)
    }

    @Test
    fun aFailedServiceCanSwitchToTheNextServer() {
        show(mutableStateOf(failure(localNetworkHint = false)), openAppSettings = true, canCycle = true)
        composeRule.onNodeWithTag("gomode-shell-next-app").performClick()
        assertEquals(1, cycled)
    }

    @Test
    fun aSoleServiceHasNoServerSwitch() {
        show(failure(localNetworkHint = false), openAppSettings = true)
        composeRule.onAllNodesWithTag("gomode-shell-next-app").assertCountEquals(0)
    }

    @Test
    fun aboveKeyguardTheHintOpensNothing() {
        show(failure(localNetworkHint = true), openAppSettings = false)
        composeRule.onNodeWithTag("gomode-shell-local-network-hint").assertHasNoClickAction()
    }

    @Test
    fun aFailureOfANonSuspectedServiceHasNoHint() {
        show(failure(localNetworkHint = false), openAppSettings = true)
        composeRule.onAllNodesWithTag("gomode-shell-retry").assertCountEquals(1)
        composeRule.onAllNodesWithTag("gomode-shell-local-network-hint").assertCountEquals(0)
    }

    private fun failure(localNetworkHint: Boolean) =
        requireNotNull(
            shellRecoveryState(
                ServiceShellState(
                    load =
                        WebShellLoadState.Failed(
                            ErrorDescription(ErrorCause.NETWORK, DETAIL),
                            networkFailure = true,
                        ),
                ),
                networkAvailable = true,
                localNetworkHint = localNetworkHint,
            ),
        )

    // The raw detail stays one activation away, and copies whole.
    @Test
    fun detailsExpandToTheRawErrorAndCopyIt() {
        show(failure(localNetworkHint = false), openAppSettings = true)
        composeRule
            .onNodeWithTag(
                "gomode-shell-recovery-cause",
            ).assertTextEquals("Could not open the service. The server is unreachable.")
        composeRule.onAllNodesWithText(DETAIL).assertCountEquals(0)
        composeRule.onNodeWithTag("gomode-shell-details").assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithTag("gomode-shell-details-text").assertTextEquals(DETAIL)
        composeRule.onNodeWithTag("gomode-shell-details-copy").performClick()
        composeRule.waitForIdle()
        val clipboard = composeRule.activity.getSystemService(ClipboardManager::class.java)
        assertEquals(DETAIL, clipboard.primaryClip?.getItemAt(0)?.text)
    }

    // A French phone reads the action and cause from the French catalog; the raw detail stays as the server wrote it.
    @Test
    @Config(qualifiers = "fr")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aFrenchPhoneReadsTheFailureInFrench() {
        show(failure(localNetworkHint = false), openAppSettings = true)
        composeRule
            .onNodeWithTag("gomode-shell-recovery-cause")
            .assertTextEquals("Impossible d’ouvrir le service. Le serveur est injoignable.")
        composeRule
            .onAllNodesWithText(
                "La voix est indisponible jusqu’à la reconnexion du service.",
            ).assertCountEquals(1)
        composeRule.onNodeWithTag("gomode-shell-details").assertTextContains("Détails", substring = true).performClick()
        composeRule.onNodeWithTag("gomode-shell-details-text").assertTextEquals(DETAIL)
        check(CAPTURE_DIR.mkdirs() || CAPTURE_DIR.isDirectory) { "Could not create the capture directory" }
        File(CAPTURE_DIR, "recovery-fr.png").outputStream().use {
            composeRule
                .onRoot()
                .captureToImage()
                .asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    // A German phone reads a server answer's request ID line in German; the code and message stay as sent.
    @Test
    @Config(qualifiers = "de")
    fun aServerAnswersDetailsShowItsCodeAndATranslatedRequestId() {
        val answer = ServerFailure(503, "VOICE_BRIDGE_UNAVAILABLE", "bridge restarting", "req-7")
        show(
            requireNotNull(
                shellRecoveryState(
                    ServiceShellState(
                        load = WebShellLoadState.Failed(ErrorDescription(ErrorCause.UNAVAILABLE, server = answer)),
                    ),
                    networkAvailable = true,
                    localNetworkHint = false,
                ),
            ),
            openAppSettings = true,
        )
        composeRule.onNodeWithTag("gomode-shell-details").performClick()
        composeRule
            .onNodeWithTag("gomode-shell-details-text")
            .assertTextEquals("VOICE_BRIDGE_UNAVAILABLE: bridge restarting\nAnfrage-ID: req-7")
    }

    // Only a failure that waiting may clear promises voice back.
    @Test
    fun theVoiceLineWaitsOnlyForACauseThatCanRecover() {
        val recovery = mutableStateOf(failure(localNetworkHint = false))
        show(recovery, openAppSettings = true)
        composeRule.onAllNodesWithText("Voice is unavailable until the service reconnects.").assertCountEquals(1)
        composeRule.runOnIdle { recovery.value = failureOf(ErrorCause.INCOMPATIBLE, DETAIL) }
        composeRule.onAllNodesWithText("Voice is unavailable.").assertCountEquals(1)
    }

    // Details stays open while a retry changes the text, and closes for another cause.
    @Test
    fun detailsFollowTheCauseNotTheText() {
        val recovery = mutableStateOf(failure(localNetworkHint = false))
        show(recovery, openAppSettings = true)
        composeRule.onNodeWithTag("gomode-shell-details").performClick()
        composeRule.runOnIdle { recovery.value = failureOf(ErrorCause.NETWORK, "$DETAIL again") }
        composeRule.onNodeWithTag("gomode-shell-details-text").assertTextEquals("$DETAIL again")
        composeRule.runOnIdle { recovery.value = failureOf(ErrorCause.SERVER, "HTTP 503") }
        composeRule.onAllNodesWithTag("gomode-shell-details-text").assertCountEquals(0)
    }

    private fun failureOf(
        cause: ErrorCause,
        detail: String,
    ) = requireNotNull(
        shellRecoveryState(
            ServiceShellState(load = WebShellLoadState.Failed(ErrorDescription(cause, detail))),
            networkAvailable = true,
            localNetworkHint = false,
        ),
    )

    private fun show(
        recovery: ShellRecoveryState,
        openAppSettings: Boolean,
    ) = show(mutableStateOf(recovery), openAppSettings)

    private fun show(
        recovery: State<ShellRecoveryState>,
        openAppSettings: Boolean,
        canCycle: Boolean = false,
    ) {
        composeRule.setContent {
            GoModeTheme {
                ShellRecoveryStrip(
                    recovery = recovery.value,
                    serviceID = "service",
                    voiceSessionActive = false,
                    onRetry = {},
                    onOpenSettings = {},
                    onCycleApp = if (canCycle) ({ cycled++ }) else null,
                    onOpenAppSettings = if (openAppSettings) ({ appSettingsOpened++ }) else null,
                )
            }
        }
        composeRule.waitForIdle()
    }
}
