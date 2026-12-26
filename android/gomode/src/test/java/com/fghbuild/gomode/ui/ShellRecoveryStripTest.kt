// Tests that the shell's recovery card offers Android's settings for the app only while local network access
// is missing, and never above keyguard.
package com.fghbuild.gomode.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.fghbuild.gomode.ui.theme.GoModeTheme
import com.fghbuild.gomode.ui.web.WebShellLoadState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ShellRecoveryStripTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var appSettingsOpened = 0

    @Test
    fun aFailureWhileAccessIsMissingOffersTheAppsSettingsBesideRetry() {
        show(failure("If this service is on your local network, allow Nearby devices."), openAppSettings = true)
        composeRule.onAllNodesWithTag("gomode-shell-retry").assertCountEquals(1)
        composeRule.onAllNodesWithTag("gomode-shell-local-network-hint").assertCountEquals(1)
        // The card states voice once.
        composeRule.onAllNodesWithText("Voice", substring = true).assertCountEquals(1)
        composeRule.onNodeWithTag("gomode-shell-open-app-settings").performClick()
        assertEquals(1, appSettingsOpened)
    }

    @Test
    fun aboveKeyguardTheAppsSettingsControlHides() {
        show(failure("If this service is on your local network, allow Nearby devices."), openAppSettings = false)
        composeRule.onAllNodesWithTag("gomode-shell-open-app-settings").assertCountEquals(0)
    }

    @Test
    fun aFailureWithAccessOffersOnlyRetry() {
        show(failure(null), openAppSettings = true)
        composeRule.onAllNodesWithTag("gomode-shell-retry").assertCountEquals(1)
        composeRule.onAllNodesWithTag("gomode-shell-open-app-settings").assertCountEquals(0)
        composeRule.onAllNodesWithTag("gomode-shell-local-network-hint").assertCountEquals(0)
    }

    private fun failure(localNetworkHint: String?) =
        requireNotNull(
            shellRecoveryState(
                bootstrapError = null,
                webLoadState = WebShellLoadState.Failed("The service took too long to respond.", networkFailure = true),
                bootstrapFailure = null,
                bootstrapUnreached = false,
                localNetworkHint = localNetworkHint,
            ),
        )

    private fun show(
        recovery: ShellRecoveryState,
        openAppSettings: Boolean,
    ) {
        composeRule.setContent {
            GoModeTheme {
                ShellRecoveryStrip(
                    recovery = recovery,
                    voiceSessionActive = false,
                    onRetry = {},
                    onOpenSettings = {},
                    onOpenAppSettings = if (openAppSettings) ({ appSettingsOpened++ }) else null,
                )
            }
        }
        composeRule.waitForIdle()
    }
}
