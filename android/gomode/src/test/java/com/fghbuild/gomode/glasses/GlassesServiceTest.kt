// Tests that the glasses foreground service runs exactly while a link runs, its notification, and its Disconnect action.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ServiceInfo
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Charge
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Protocol
import com.fghbuild.eveng2.G2Scanner
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.ble.HaloDeviceType
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

private const val ADDRESS = "00:11:22:33:44:55"
private val HALO = GlassesDevice.Halo(ADDRESS)
private val G2 =
    GlassesDevice.EvenG2(
        G2Pair(
            "7",
            G2Arm(G2Side.LEFT, "00:11:22:33:55:01", "Even G2_7_L_335501"),
            G2Arm(G2Side.RIGHT, "00:11:22:33:55:02", "Even G2_7_R_335502"),
        ),
    )

// The longest a connection's greeting may last.
private const val GREETING_LIMIT_MS = 10_000L
private val SERVICE = ComponentName("com.fghbuild.gomode", GlassesService::class.java.name)

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GlassesServiceTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val repository = SettingsRepository(MemoryPreferences())
    private val transport = FakeHaloTransport(context)
    private val firmware = FakeG2Firmware()
    private lateinit var owner: GlassesOwner

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        // Robolectric's adapter starts off; background connections wait for it to be on.
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun theServiceRunsFromConnectThroughReconnectingUntilDisconnect() =
        runServiceTest {
            assertNull(shadowOf(context).nextStartedService)
            connect(HALO)
            val service = deliverStart()
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)

            transport.present = false
            transport.halos.single().drop()
            runCurrent()
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNREACHABLE), owner.state.value.link)
            advanceTimeBy(RECONNECT_MAX_DELAY_MS)
            runCurrent()
            // The recovery step the glasses screen shows.
            assertTrue(shownText(), shownText().orEmpty().contains("Turn them on and keep them close"))
            assertNull(shadowOf(context).nextStartedService)
            assertNull(shadowOf(context).nextStoppedService)

            owner.disconnect()
            runCurrent()
            assertEquals(SERVICE, shadowOf(context).nextStoppedService.component)
        }

    @Test
    fun forgettingTheGlassesStopsTheService() =
        runServiceTest {
            connect(HALO)
            deliverStart()

            owner.forget()
            runCurrent()
            assertEquals(SERVICE, shadowOf(context).nextStoppedService.component)
        }

    @Test
    fun aPermanentFailureStopsTheService() =
        runServiceTest {
            connect(HALO)
            deliverStart()

            // The glasses that answer the reconnection are a Brilliant Frame, which Go Mode does not drive.
            transport.connectedType = HaloDeviceType.FRAME
            transport.halos.single().drop()
            advanceTimeBy(RECONNECT_INITIAL_DELAY_MS)
            runCurrent()
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)
            assertNotNull(owner.state.value.error)
            assertEquals(SERVICE, shadowOf(context).nextStoppedService.component)
        }

    @Test
    fun theNotificationShowsTheBatteriesAndItsDisconnectActionEndsTheLink() =
        runServiceTest {
            firmware.charge = G2Charge(71, charging = true)
            firmware.case = G2Charge(55, charging = false)
            connect(G2)
            val service = deliverStart()
            advanceTimeBy(2 * G2Protocol.BATTERY_QUIET_MS)
            runCurrent()
            val notification = shownNotification()
            assertEquals("Even G2", notification.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(
                "Connected · Glasses 71%, charging · Case 55%",
                notification.extras.getString(Notification.EXTRA_TEXT),
            )
            assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)

            val action = notification.actions.single { it.title == "Disconnect" }
            service.onStartCommand(shadowOf(action.actionIntent).savedIntent, 0, 2)
            runCurrent()
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)
            assertEquals(SERVICE, shadowOf(context).nextStoppedService.component)
        }

    @Test
    fun aLinkThatEndsBeforeTheStartArrivesStillPromotesThenStops() =
        runServiceTest {
            transport.hangConnects = true
            owner.connect(HALO)
            runCurrent()
            owner.disconnect()
            runCurrent()
            // Stopping before promotion would crash the app; the start's delivery stops the service.
            assertNull(shadowOf(context).nextStoppedService)

            val service = deliverStart()
            assertNotNull(shadowOf(service).lastForegroundNotification)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }

    @Test
    fun aRefusedStartLeavesTheLinkRunning() {
        val refusing =
            object : ContextWrapper(context) {
                override fun startForegroundService(service: Intent): ComponentName? =
                    throw ForegroundServiceStartNotAllowedException("The app is in the background")
            }
        runServiceTest(refusing) {
            connect(HALO)
            advanceTimeBy(RECONNECT_MAX_DELAY_MS)
            runCurrent()
            assertTrue(owner.state.value.link is GlassesLink.Connected)
        }
    }

    // The owner and its hold live in the test's background scope, so both end with the test.
    private fun runServiceTest(
        holdContext: Context = context,
        body: suspend TestScope.() -> Unit,
    ) = runTest {
        owner =
            GlassesOwner(
                backgroundScope,
                context,
                repository,
                transport,
                G2Scanner(context),
                firmware.connector,
                VoiceIssues(),
            )
        backgroundScope.launch { holdProcessWhileLinked(holdContext, owner) }
        owner.start()
        runCurrent()
        body()
    }

    // Connects [device] and lets its greeting end.
    private suspend fun TestScope.connect(device: GlassesDevice) {
        owner.connect(device)
        owner.state.first { it.link is GlassesLink.Connected }
        advanceTimeBy(GREETING_LIMIT_MS)
        runCurrent()
    }

    // Delivers the hold's start to a new service, as Android does, and returns the service.
    private fun TestScope.deliverStart(): GlassesService {
        val start = shadowOf(context).nextStartedService
        assertEquals(SERVICE, start.component)
        val service = Robolectric.buildService(GlassesService::class.java).create().get()
        service.onStartCommand(start, 0, 1)
        runCurrent()
        return service
    }

    private fun shownNotification(): Notification =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .allNotifications
            .single()

    private fun shownText(): String? = shownNotification().extras.getString(Notification.EXTRA_TEXT)
}
