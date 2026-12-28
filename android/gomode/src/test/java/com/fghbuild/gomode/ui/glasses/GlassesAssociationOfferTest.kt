// Tests the glasses screen's offer to restore a missing companion association.
package com.fghbuild.gomode.ui.glasses

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.companion.CompanionDeviceManager
import android.content.pm.PackageManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import com.fghbuild.eveng2.G2Scanner
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.gomode.LoadTolerantComposeRule
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.glasses.GlassesLink
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

private val HALO = GlassesDevice.Halo("00:11:22:33:44:55")
private const val OFFER = "gomode-glasses-associate"

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GlassesAssociationOfferTest {
    @get:Rule
    val composeRule = LoadTolerantComposeRule()

    private val context: Application = RuntimeEnvironment.getApplication()

    // The owner and settings run on the compose rule's test scheduler, whose current tasks its waits run.
    private val dispatcher = StandardTestDispatcher(composeRule.mainClock.scheduler)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun connectedGlassesOfferAMissingAssociationAlsoOnceAndroidRemovedIt() {
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, true)
        val adapter = shadowOf(context.getSystemService(BluetoothManager::class.java).adapter)
        adapter.setEnabled(true)
        adapter.setBondedDevices(
            setOf(context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(HALO.address)),
        )
        val companions = context.getSystemService(CompanionDeviceManager::class.java)
        val android = shadowOf(companions)
        android.addAssociation(HALO.address)
        val repository = SettingsRepository(MemoryPreferences(), scope)
        runBlocking { repository.updateGlasses(HALO) }
        composeRule.waitUntil { repository.settings.value.glasses == HALO }
        val owner =
            GlassesOwner(
                scope,
                context,
                repository,
                FakeHaloTransport(context),
                G2Scanner(context),
                FakeG2Firmware().connector,
                VoiceIssues(),
                ioDispatcher = dispatcher,
            )
        composeRule.setContent { GlassesScreen(owner, onNavigateBack = {}, onOpenInputs = {}) }
        composeRule.runOnIdle {
            owner.start()
            owner.connect(HALO)
        }
        composeRule.waitUntil { owner.state.value.link is GlassesLink.Connected && owner.state.value.saved == HALO }
        composeRule.onNodeWithTag(OFFER).assertDoesNotExist()

        // The user removes the association in Android's settings and returns.
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        companions.disassociate(companions.myAssociations.single().id)
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitUntilExactlyOneExists(hasTestTag(OFFER))
        composeRule.onNodeWithTag("gomode-glasses-unassociated").assertExists()

        // Android's dialog could not find glasses that are not connected; connecting them asks by itself.
        composeRule.runOnIdle { owner.disconnect() }
        composeRule.waitUntilDoesNotExist(hasTestTag(OFFER))
        composeRule.runOnIdle { owner.connect(HALO) }
        composeRule.waitUntilExactlyOneExists(hasTestTag(OFFER))

        assertNull(android.lastAssociationRequest)
        composeRule.onNodeWithTag(OFFER).performClick()
        composeRule.waitUntilDoesNotExist(hasTestTag(OFFER))
        composeRule.runOnIdle { assertNotNull(android.lastAssociationRequest) }

        // Forgetting the glasses ends the request without another offer.
        composeRule.onNodeWithTag("gomode-glasses-forget").performClick()
        composeRule.waitUntil { owner.state.value.saved == null }
        composeRule.onNodeWithTag(OFFER).assertDoesNotExist()
    }
}
