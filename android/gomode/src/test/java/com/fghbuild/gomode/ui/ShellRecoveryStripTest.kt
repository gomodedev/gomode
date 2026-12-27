// Tests the shell's recovery card: Details disclosure, the voice line by cause, the local network hint, and the server switch.
package com.fghbuild.gomode.ui

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.fghbuild.gomode.service.FailureCause
import com.fghbuild.gomode.service.ServiceFailure
import com.fghbuild.gomode.ui.theme.GoModeTheme
import com.fghbuild.gomode.ui.web.ServiceShellState
import com.fghbuild.gomode.ui.web.WebShellLoadState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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
                            ServiceFailure(FailureCause.UNREACHABLE, DETAIL),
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
        composeRule.onNodeWithTag("gomode-shell-recovery-cause").assertTextEquals("Can't reach the service.")
        composeRule.onAllNodesWithText(DETAIL).assertCountEquals(0)
        composeRule.onNodeWithTag("gomode-shell-details").assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithTag("gomode-shell-details-text").assertTextEquals(DETAIL)
        composeRule.onNodeWithTag("gomode-shell-details-copy").performClick()
        composeRule.waitForIdle()
        val clipboard = composeRule.activity.getSystemService(ClipboardManager::class.java)
        assertEquals(DETAIL, clipboard.primaryClip?.getItemAt(0)?.text)
    }

    // Only a failure that may clear by itself or on Retry promises voice back.
    @Test
    fun theVoiceLineWaitsOnlyForACauseThatCanRecover() {
        val recovery = mutableStateOf(failure(localNetworkHint = false))
        show(recovery, openAppSettings = true)
        composeRule.onAllNodesWithText("Voice is unavailable until the service reconnects.").assertCountEquals(1)
        composeRule.runOnIdle { recovery.value = failureOf(FailureCause.INCOMPATIBLE, DETAIL) }
        composeRule.onAllNodesWithText("Voice is unavailable.").assertCountEquals(1)
    }

    // Details stays open while a retry changes the text, and closes for another cause.
    @Test
    fun detailsFollowTheCauseNotTheText() {
        val recovery = mutableStateOf(failure(localNetworkHint = false))
        show(recovery, openAppSettings = true)
        composeRule.onNodeWithTag("gomode-shell-details").performClick()
        composeRule.runOnIdle { recovery.value = failureOf(FailureCause.UNREACHABLE, "$DETAIL again") }
        composeRule.onNodeWithTag("gomode-shell-details-text").assertTextEquals("$DETAIL again")
        composeRule.runOnIdle { recovery.value = failureOf(FailureCause.SERVICE_ERROR, "HTTP 503") }
        composeRule.onAllNodesWithTag("gomode-shell-details-text").assertCountEquals(0)
    }

    private fun failureOf(
        cause: FailureCause,
        detail: String,
    ) = requireNotNull(
        shellRecoveryState(
            ServiceShellState(load = WebShellLoadState.Failed(ServiceFailure(cause, detail))),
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
