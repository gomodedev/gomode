// A saved address that an older editor accepted, with a port WebView rejects, shows an invalid address, not a crash.
package com.fghbuild.gomode

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fghbuild.gomode.errors.ErrorCause
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InvalidStoredAddressTest : GoModeE2eTestBase() {
    @Test
    fun aStoredAddressWithAnInvalidPortShowsTheInvalidAddressCause() {
        // The repository stores what it is given; only the editor checks addresses.
        val repository = (composeRule.activity.application as GoModeApplication).settingsRepository
        runBlocking { repository.addService("Older build", "http://10.0.2.2:99999") }
        composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
            composeRule.onAllNodesWithTag("gomode-shell-recovery-cause").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule
            .onNodeWithTag("gomode-shell-recovery-cause")
            .assertTextEquals(englishFailure(R.string.failed_open_service, ErrorCause.INVALID_ADDRESS))
        composeRule.onAllNodesWithTag("gomode-web-shell").assertCountEquals(0)
        composeRule.onAllNodesWithTag("gomode-shell-retry").assertCountEquals(0)
    }
}
