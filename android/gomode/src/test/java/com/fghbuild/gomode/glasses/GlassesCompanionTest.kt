// Tests the glasses' companion association: asked on connect, waking the owner for the saved glasses only, and removal.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.app.Application
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.companion.AssociationRequest
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.pm.PackageManager
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Scanner
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowCompanionDeviceManager

private const val HALO_ADDRESS = "00:11:22:33:44:55"
private val HALO = GlassesDevice.Halo(HALO_ADDRESS)
private val OTHER_HALO = GlassesDevice.Halo("00:11:22:33:44:66")
private val G2 =
    GlassesDevice.EvenG2(
        G2Pair(
            "7",
            G2Arm(G2Side.LEFT, "00:11:22:33:55:01", "Even G2_7_L_335501"),
            G2Arm(G2Side.RIGHT, "00:11:22:33:55:02", "Even G2_7_R_335502"),
        ),
    )

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GlassesCompanionTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private lateinit var repository: SettingsRepository
    private val transport = FakeHaloTransport(context)
    private val firmware = FakeG2Firmware()
    private val companions = context.getSystemService(CompanionDeviceManager::class.java)
    private val companionShadow: ShadowCompanionDeviceManager get() = shadowOf(companions)
    private lateinit var owner: GlassesOwner

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        // Robolectric's adapter starts off; background connections wait for it to be on.
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP, true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun anAppearanceOfTheSavedGlassesConnectsThem() =
        runCompanionTest {
            save(G2, autoConnect = true)
            // An Even G2 pair's association is its left arm's.
            companionShadow.addAssociation(G2.pair.left.address)

            owner.appeared(companions.myAssociations.single().id)
            owner.state.first { it.link is GlassesLink.Connected }
        }

    @Test
    fun anAppearanceOfOtherGlassesOrWithAutoConnectOffConnectsNothing() =
        runCompanionTest {
            companionShadow.addAssociation(HALO_ADDRESS)
            val association = companions.myAssociations.single().id

            save(G2, autoConnect = true)
            owner.appeared(association)
            runCurrent()
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)

            save(HALO, autoConnect = false)
            owner.appeared(association)
            runCurrent()
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)
            assertTrue(transport.halos.isEmpty())
            assertTrue(firmware.links.isEmpty())
        }

    @Test
    fun aConnectedLinkAsksOnceForTheGlassesAssociationAndObservesItsPresence() =
        runCompanionTest {
            bond(HALO_ADDRESS)
            owner.start()
            connect(HALO)

            val request = companionShadow.lastAssociationRequest
            assertTrue(request.isSingleDevice)
            assertEquals(AssociationRequest.DEVICE_PROFILE_GLASSES, request.deviceProfile)
            val callback = companionShadow.lastAssociationCallback
            val consent = PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE).intentSender
            callback.onAssociationPending(consent)
            assertSame(consent, owner.state.value.consent)
            owner.consentLaunched()
            assertNull(owner.state.value.consent)
            assertFalse("Offered while Android asks", owner.state.value.unassociated)

            companionShadow.addAssociation(HALO_ADDRESS)
            val association = companions.myAssociations.single()
            callback.onAssociationCreated(association)
            assertTrue(companionShadow.isObservingDevicePresence(association.id))

            // The next connect finds the association and asks nothing.
            connect(HALO)
            assertSame(request, companionShadow.lastAssociationRequest)
            assertFalse(owner.state.value.unassociated)
        }

    @Test
    fun glassesThatAndroidDoesNotKnowAreNotAskedFor() =
        runCompanionTest {
            owner.start()
            connect(HALO)
            assertNull(companionShadow.lastAssociationRequest)
        }

    // A reinstall restores the saved glasses from a backup without their association, and auto-connect asks nothing.
    @Test
    fun savedGlassesWithoutAnAssociationOfferItUntilAndroidGrantsIt() =
        runCompanionTest {
            bond(HALO_ADDRESS)
            save(HALO, autoConnect = true)
            owner.start()
            owner.state.first { it.link is GlassesLink.Connected && it.saved == HALO }
            assertNull(companionShadow.lastAssociationRequest)
            assertTrue(owner.state.value.unassociated)

            owner.associate(HALO)
            runCurrent()
            assertFalse(owner.state.value.unassociated)
            companionShadow.addAssociation(HALO_ADDRESS)
            companionShadow.lastAssociationCallback.onAssociationCreated(companions.myAssociations.single())
            assertFalse(owner.state.value.unassociated)
        }

    @Test
    fun aRefusedAssociationIsOfferedAgainAndLeavesTheConnection() =
        runCompanionTest {
            bond(HALO_ADDRESS)
            owner.start()
            connect(HALO)

            companionShadow.lastAssociationCallback.onFailure("Canceled")
            assertTrue(owner.state.value.link is GlassesLink.Connected)
            assertTrue(owner.state.value.unassociated)

            owner.forget()
            awaitSaved(null)
            assertFalse(owner.state.value.unassociated)
        }

    @Test
    fun androidsAnswersAfterTheUserDisconnectsChangeNothing() =
        runCompanionTest {
            bond(HALO_ADDRESS)
            owner.start()
            connect(HALO)
            val callback = companionShadow.lastAssociationCallback

            owner.disconnect()
            val consent = PendingIntent.getActivity(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE).intentSender
            callback.onAssociationPending(consent)
            assertNull(owner.state.value.consent)

            // A late refusal of that request leaves the next one running.
            connect(HALO)
            val next = companionShadow.lastAssociationCallback
            callback.onFailure("Canceled")
            assertFalse(owner.state.value.unassociated)
            next.onAssociationPending(consent)
            assertSame(consent, owner.state.value.consent)
        }

    @Test
    fun startingKeepsAndObservesTheSavedGlassesAssociation() =
        runCompanionTest {
            companionShadow.addAssociation(HALO_ADDRESS)
            val association = companions.myAssociations.single().id
            save(HALO, autoConnect = false)

            owner.start()
            awaitSaved(HALO)
            assertEquals(listOf(association), companions.myAssociations.map { it.id })
            assertTrue(companionShadow.isObservingDevicePresence(association))
        }

    @Test
    fun connectingOtherGlassesOrForgettingRemovesThePreviousAssociation() =
        runCompanionTest {
            owner.start()
            owner.connect(HALO)
            awaitSaved(HALO)
            companionShadow.addAssociation(HALO_ADDRESS)

            owner.connect(OTHER_HALO)
            awaitSaved(OTHER_HALO)
            assertTrue(companions.myAssociations.isEmpty())

            companionShadow.addAssociation(OTHER_HALO.address)
            owner.forget()
            awaitSaved(null)
            assertTrue(companions.myAssociations.isEmpty())
        }

    // Connects [device] as the glasses screen does, and waits for the link and any association request.
    private suspend fun TestScope.connect(device: GlassesDevice) {
        owner.connect(device)
        owner.associate(device)
        owner.state.first { it.link is GlassesLink.Connected }
        runCurrent()
    }

    // Android knows a bond to [address], so its discovery would find the glasses at once.
    private fun bond(address: String) {
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice(address)))
    }

    // Waits until the owner shows [device] as saved, after keeping only its association.
    private suspend fun awaitSaved(device: GlassesDevice?) {
        owner.state.first { it.saved == device }
    }

    // Saves [device] and waits until settings show it: they publish in a coroutine of their own, so the
    // owner would otherwise read the previous glasses.
    private suspend fun save(
        device: GlassesDevice,
        autoConnect: Boolean,
    ) {
        repository.updateGlasses(device)
        repository.updateGlassesAutoConnect(autoConnect)
        repository.settings.first { it.glasses == device && it.glassesAutoConnect == autoConnect }
    }

    // The owner lives in the test's background scope, so connected glasses end with the test; settings publish there
    // too, in the test's time.
    private fun runCompanionTest(body: suspend TestScope.() -> Unit) =
        runTest {
            repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            owner =
                GlassesOwner(
                    backgroundScope,
                    context,
                    repository,
                    transport,
                    G2Scanner(context),
                    firmware.connector,
                    VoiceIssues(),
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            body()
        }
}
