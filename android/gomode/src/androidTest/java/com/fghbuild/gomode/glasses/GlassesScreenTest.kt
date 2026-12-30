// Glasses screen from native settings: scan, auto-connect, retry, and Halo and Even G2 links outliving their Activity.
package com.fghbuild.gomode.glasses

import android.Manifest
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2ArmConnector
import com.fghbuild.eveng2.G2ArmLink
import com.fghbuild.eveng2.G2Exception
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Side
import com.fghbuild.gomode.GOMODE_DEFAULT_TIMEOUT_MS
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.GoModeE2eTestBase
import com.fghbuild.gomode.LocalEmulatorOnly
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.english
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

// Documentation-range addresses that no glasses answer to.
private const val UNREACHABLE_ADDRESS = "00:00:5E:00:53:01"
private const val UNREACHABLE_SERIAL = "S200GCBD005303"
private val UNREACHABLE_G2 =
    G2Pair(
        UNREACHABLE_SERIAL,
        G2Arm(G2Side.LEFT, "00:00:5E:00:53:03", "Even G2_7_L_005303"),
        G2Arm(G2Side.RIGHT, "00:00:5E:00:53:04", "Even G2_7_R_005304"),
    )

@RunWith(AndroidJUnit4::class)
class GlassesScreenTest : GoModeE2eTestBase() {
    @get:Rule(order = 1)
    val bluetoothPermissionRule: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)

    private val app =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as GoModeApplication

    // The application owns the glasses across tests; leave them idle for the next one.
    @After
    fun releaseGlasses() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            app.glassesOwner.stopScan()
            app.glassesOwner.disconnect()
        }
        app.g2ArmConnector = null
    }

    @Test
    fun settingsOpenGlassesWhichScansAndPersistsAutoConnect() {
        openGlassesScreen()
        // Without saved glasses there is nothing to connect.
        composeRule.onNodeWithTag("gomode-glasses-saved").assertDoesNotExist()
        composeRule.onNodeWithTag("gomode-glasses-connect").assertDoesNotExist()

        composeRule.onNodeWithTag("gomode-glasses-scan").performClick()
        // The emulator's Bluetooth stack scans for both models; no glasses advertise there.
        waitForTag("gomode-glasses-stop-scan")
        // A running scan shows its indicator instead of claiming nothing was found.
        composeRule.onNodeWithTag("gomode-glasses-scanning").assertExists()
        composeRule.onNodeWithText(english(R.string.glasses_none_found)).assertDoesNotExist()
        composeRule.onNodeWithTag("gomode-glasses-stop-scan").performClick()
        waitForTag("gomode-glasses-scan")
        composeRule.onNodeWithTag("gomode-glasses-scanning").assertDoesNotExist()
        composeRule.onNodeWithText(english(R.string.glasses_none_found)).assertExists()
        composeRule.onNodeWithTag("gomode-glasses-error").assertDoesNotExist()

        composeRule.onNodeWithTag("gomode-glasses-auto-connect").assertIsOff().performClick()
        composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { app.settingsRepository.settings.value.glassesAutoConnect }
        composeRule.onNodeWithTag("gomode-glasses-auto-connect").assertIsOn()

        composeRule.onNodeWithContentDescription(english(R.string.action_back)).performClick()
        waitForTag("gomode-settings")
    }

    @Test
    fun savedHaloStaysLinkedAcrossActivityReplacementUntilDisconnected() {
        savedGlassesStayLinkedAcrossActivityReplacement(
            GlassesDevice.Halo(UNREACHABLE_ADDRESS),
            UNREACHABLE_ADDRESS,
        )
    }

    @Test
    @LocalEmulatorOnly
    fun savedEvenG2StaysLinkedAcrossActivityReplacementUntilDisconnected() {
        // The platform would pair with the right arm until its 35 s page timeout, after the test, and
        // then toast "Can't communicate with" over the next one; public APIs cannot cancel a pairing.
        app.g2ArmConnector = PendingG2Arms
        savedGlassesStayLinkedAcrossActivityReplacement(GlassesDevice.EvenG2(UNREACHABLE_G2), UNREACHABLE_SERIAL)
    }

    @Test
    fun retryNowConnectsSavedGlassesThatWaitToReconnectAtOnce() {
        val arms = RefusingG2Arms()
        app.g2ArmConnector = arms
        runBlocking { app.settingsRepository.updateGlasses(GlassesDevice.EvenG2(UNREACHABLE_G2)) }
        openGlassesScreen()
        waitForTag("gomode-glasses-connect")
        composeRule.onNodeWithTag("gomode-glasses-connect").performClick()
        // The direct attempt fails, and the next one waits for the glasses to advertise.
        waitForTag("gomode-glasses-retry")
        val direct = arms.direct.get()

        composeRule.onNodeWithTag("gomode-glasses-retry").performClick()
        composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) { arms.direct.get() > direct }
        assertEquals(GlassesDevice.EvenG2(UNREACHABLE_G2), app.settingsRepository.settings.value.glasses)
    }

    // Halo connects through the platform's Bluetooth stack, which retries the unreachable glasses; Even G2
    // arms wait in PendingG2Arms. Either way the link stays connecting until Disconnect.
    private fun savedGlassesStayLinkedAcrossActivityReplacement(
        glasses: GlassesDevice,
        identity: String,
    ) {
        runBlocking { app.settingsRepository.updateGlasses(glasses) }
        openGlassesScreen()
        composeRule.onNodeWithTag("gomode-glasses-saved", useUnmergedTree = true).assertTextEquals(identity)
        waitForTag("gomode-glasses-connect")
        composeRule.onNodeWithTag("gomode-glasses-connect").performClick()
        waitForTag("gomode-glasses-disconnect")

        // System back leaves the input events screen for the glasses screen, and that for settings.
        composeRule.onNodeWithTag("gomode-glasses-open-inputs").performClick()
        waitForTag("gomode-glasses-inputs")
        pressActivityBack()
        waitForTag("gomode-glasses-screen")
        pressActivityBack()
        waitForTag("gomode-settings")
        composeRule.onNodeWithTag("gomode-manage-glasses").performScrollTo().performClick()
        waitForTag("gomode-glasses-screen")

        composeRule.activityRule.scenario.recreate()
        openGlassesScreen()
        // The application's owner kept connecting while the Activity was replaced.
        waitForTag("gomode-glasses-disconnect")
        assertNotEquals(GlassesLink.Disconnected, app.glassesOwner.state.value.link)

        composeRule.onNodeWithTag("gomode-glasses-disconnect").performClick()
        composeRule
            .onNodeWithTag("gomode-glasses-link-state", useUnmergedTree = true)
            .assertContentDescriptionEquals(english(R.string.glasses_link_disconnected))
        waitForTag("gomode-glasses-connect")
    }

    private fun openGlassesScreen() {
        waitForTag("gomode-settings")
        composeRule.onNodeWithTag("gomode-manage-glasses").performScrollTo().performClick()
        waitForTag("gomode-glasses-screen")
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(GOMODE_DEFAULT_TIMEOUT_MS) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }
}

// Arms that never answer: bonding waits until the session ends it.
private object PendingG2Arms : G2ArmConnector {
    override suspend fun bond(arm: G2Arm): Unit = awaitCancellation()

    override suspend fun connect(
        arm: G2Arm,
        background: Boolean,
    ): G2ArmLink = awaitCancellation()
}

// Arms that refuse a direct connection at once and leave a background one pending; [direct] counts
// the direct attempts.
private class RefusingG2Arms : G2ArmConnector {
    val direct = AtomicInteger()

    override suspend fun bond(arm: G2Arm) = Unit

    override suspend fun connect(
        arm: G2Arm,
        background: Boolean,
    ): G2ArmLink {
        if (background) awaitCancellation()
        direct.incrementAndGet()
        throw G2Exception("unreachable")
    }
}
