// With local network access refused, a service at a local network address shows the local network hint.
package com.fghbuild.gomode

import android.net.Uri
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalNetworkHintTest : GoModeE2eTestBase() {
    // android_e2e.py revokes ACCESS_LOCAL_NETWORK and marks it refused, so the shell does not ask. The
    // emulator reaches the host's loopback, where the fixture listens, at 10.0.2.2 through its Wi-Fi, and
    // Android blocks that interface without the grant.
    @Test
    @DeniedLocalNetworkPermission
    fun aServiceOnTheLocalNetworkShowsTheHintWhileAccessIsRefused() {
        val hosted = Uri.parse(baseUrl)
        val local =
            hosted
                .buildUpon()
                .encodedAuthority("10.0.2.2:${hosted.port}")
                .build()
                .toString()
        composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
            composeRule.onAllNodesWithTag("gomode-service-url").fetchSemanticsNodes().isNotEmpty()
        }
        fillServiceField("gomode-service-url", local)
        dismissServiceKeyboard()
        composeRule.onNodeWithTag("gomode-create-service").performScrollTo().performClick()
        composeRule.waitUntil(GOMODE_LOAD_TIMEOUT_MS) {
            composeRule.onAllNodesWithTag("gomode-shell-local-network-hint").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule
            .onNodeWithTag("gomode-shell-local-network-hint")
            .assertTextEquals(english(R.string.local_network_hint, english(R.string.action_allow_nearby_devices)))
    }
}
