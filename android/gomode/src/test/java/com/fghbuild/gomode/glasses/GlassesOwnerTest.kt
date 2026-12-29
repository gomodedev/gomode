// Tests the app-scoped glasses owner against fake Halo and Even G2 transports: connect, reconnect, failures, switching.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Charge
import com.fghbuild.eveng2.G2InputEvent
import com.fghbuild.eveng2.G2Microphone
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Panel
import com.fghbuild.eveng2.G2Protocol
import com.fghbuild.eveng2.G2Scanner
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.G2TextPage
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.FakeG2Frame
import com.fghbuild.eveng2.testing.FakeG2Tone
import com.fghbuild.gomode.GREETING
import com.fghbuild.gomode.R
import com.fghbuild.gomode.VOICE_LISTENING_TEXT
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.english
import com.fghbuild.gomode.englishFailure
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.sdk.v1.ClientExtensions
import com.fghbuild.gomode.sdk.v1.Input
import com.fghbuild.gomode.sdk.v1.InputDevice
import com.fghbuild.gomode.sdk.v1.InputSide
import com.fghbuild.gomode.sdk.v1.InputSource
import com.fghbuild.gomode.sdk.v1.InputSourceCapability
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.glasses.GlassesInputsScreen
import com.fghbuild.gomode.ui.glasses.GlassesScreen
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.ble.HaloDeviceType
import com.fghbuild.halo.ble.HaloScannedDevice
import com.fghbuild.halo.msg.ClickType
import com.fghbuild.halo.testing.FakeHalo
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

private const val ADDRESS = "00:11:22:33:44:55"
private const val OTHER_ADDRESS = "00:11:22:33:44:66"
private const val FRAME_ADDRESS = "00:11:22:33:44:77"
private const val G2_LEFT_ADDRESS = "00:11:22:33:55:01"
private const val G2_RIGHT_ADDRESS = "00:11:22:33:55:02"

// Arm names as an Even G2 pair advertises them: the pair field, the side, and the address's last three bytes.
private val G2_PAIR =
    G2Pair(
        "7",
        G2Arm(G2Side.LEFT, G2_LEFT_ADDRESS, "Even G2_7_L_335501"),
        G2Arm(G2Side.RIGHT, G2_RIGHT_ADDRESS, "Even G2_7_R_335502"),
    )
private val HALO = GlassesDevice.Halo(ADDRESS)
private val LISTENING = GlassesStatus(VOICE_LISTENING_TEXT, R.drawable.ic_mic)
private val MUTED = GlassesStatus("Muted", R.drawable.ic_mic_off)

// Five LC3 frames of 40 bytes and a 5-byte trailer.
private const val G2_MICROPHONE_PACKET_BYTES = 205
private val G2 = GlassesDevice.EvenG2(G2_PAIR)
private val STOCK_G2_INPUT =
    InputDevice(listOf(Input.Down, Input.Up, Input.Yes), listOf(InputSourceCapability(InputSource.Head)))

private val FACECLAW_G2_INPUT =
    InputDevice(listOf(Input.Down, Input.No, Input.Up, Input.Yes), listOf(InputSourceCapability(InputSource.Head)))

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassesOwnerTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private lateinit var repository: SettingsRepository
    private val transport = ScanningHaloTransport(context)
    private val firmware = FakeG2Firmware()
    private lateinit var owner: GlassesOwner

    // The owner's wall clock, in milliseconds since the epoch; a test moves it.
    private var wallClock = 0L

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        // Robolectric's adapter starts off; background connections wait for it to be on.
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun scanningListsHaloAndEvenG2AndConnectingAHaloSavesItStartsTheAppAndShowsTheLatestText() =
        runOwnerTest {
            advertise(G2_PAIR.left, G2_PAIR.right)
            owner.start()
            owner.startScan()
            runCurrent()
            // The scan also found a Brilliant Frame, which Go Mode does not drive.
            assertEquals(
                listOf(ScannedGlasses(G2, "Even G2 7", null), ScannedGlasses(HALO, "Halo AB", -50)),
                owner.state.value.devices,
            )

            owner.connect(
                owner.state.value.devices
                    .single { it.device is GlassesDevice.Halo }
                    .device,
            )
            owner.state.first { it.link is GlassesLink.Connected }
            finishGreeting()
            assertEquals(false, owner.state.value.scanning)
            assertEquals(HALO, repository.settings.first { it.glasses != null }.glasses)
            val halo = transport.halos.single()
            assertTrue(halo.files.toString(), halo.files.containsAll(listOf("text_page.lua", "main.lua")))
            assertEquals(Shown.Clear, halo.shown().last())

            owner.show(GlassesFrame.Text("one\ntwo"))
            runCurrent()
            assertEquals(listOf(Shown.Clear, Shown.Page(lines = 2)), halo.shown().takeLast(2))
        }

    @Test
    fun theConnectionOutlivesTheActivityThatShowedTheHaloScreen() =
        runOwnerTest {
            connectSavedGlasses()
            val first = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            first.get().setContent { GlassesScreen(owner, onNavigateBack = {}, onOpenInputs = {}) }
            owner.show(GlassesFrame.Text("before"))
            runCurrent()

            first.pause().stop().destroy()
            val second = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            second.get().setContent { GlassesScreen(owner, onNavigateBack = {}, onOpenInputs = {}) }
            owner.show(GlassesFrame.Text("after\nreplacement"))
            runCurrent()

            assertEquals(GlassesLink.Connected(HALO_DISPLAY, HaloScreenFit, null), owner.state.value.link)
            assertEquals(0, transport.disconnects)
            assertEquals(
                listOf(Shown.Clear, Shown.Page(lines = 1), Shown.Page(lines = 2)),
                transport.halos
                    .single()
                    .shown()
                    .takeLast(3),
            )
            second.pause().stop().destroy()
        }

    @Test
    fun aDroppedHaloWaitsInOneBackgroundConnectionUntilItReturnsAndShowsTheTextAgain() =
        runOwnerTest {
            connectSavedGlasses()
            assertEquals(ClientExtensions(display = HALO_DISPLAY), owner.connectedExtensions)
            owner.show(GlassesFrame.Text("hello"))
            runCurrent()
            // Connecting to saved glasses is direct.
            assertEquals(0, transport.backgroundConnects)

            transport.present = false
            transport.halos.single().drop()
            runCurrent()
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNREACHABLE), owner.state.value.link)
            assertEquals(null, owner.connectedExtensions)
            assertEquals(1, transport.connects)

            advanceTimeBy(RECONNECT_INITIAL_DELAY_MS)
            runCurrent()
            assertEquals(1, transport.waiting.value)
            // The glasses stay off for an hour: the one background connection keeps waiting, and
            // nothing else connects.
            advanceTimeBy(60 * RECONNECT_MAX_DELAY_MS)
            runCurrent()
            assertEquals(2, transport.connects)
            assertEquals(1, transport.backgroundConnects)
            assertEquals(1, transport.waiting.value)
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNREACHABLE), owner.state.value.link)

            transport.present = true
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            assertEquals(0, transport.waiting.value)
            assertEquals(listOf(Shown.Page(lines = 1)), transport.halos.last().shown())
            assertEquals(HALO_DISPLAY, owner.connectedExtensions?.display)
        }

    @Test
    fun aHaloThatDropsAgainAtOnceReconnectsWithBackoff() =
        runOwnerTest {
            connectSavedGlasses()
            // Each background connection comes up and fails before the glasses take the app.
            transport.unreachableAttempts = 2
            transport.halos.single().drop()
            runCurrent()

            advanceTimeBy(RECONNECT_INITIAL_DELAY_MS)
            runCurrent()
            assertEquals(2, transport.connects)
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNREACHABLE), owner.state.value.link)
            // The failed attempt doubles the delay before the next one.
            advanceTimeBy(2 * RECONNECT_INITIAL_DELAY_MS - 1)
            assertEquals(2, transport.connects)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, transport.connects)
            advanceTimeBy(4 * RECONNECT_INITIAL_DELAY_MS)
            owner.state.first { it.link is GlassesLink.Connected }
            assertEquals(4, transport.connects)
            assertEquals(3, transport.backgroundConnects)
        }

    @Test
    fun forgettingGlassesThatAreAwayReleasesTheirBackgroundConnection() =
        runOwnerTest {
            connectSavedGlasses()
            transport.present = false
            transport.halos.single().drop()
            advanceTimeBy(RECONNECT_INITIAL_DELAY_MS)
            runCurrent()
            assertEquals(1, transport.waiting.value)

            owner.forget()
            runCurrent()
            assertEquals(0, transport.waiting.value)
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)
            transport.present = true
            advanceTimeBy(RECONNECT_MAX_DELAY_MS)
            runCurrent()
            assertEquals(2, transport.connects)
            assertEquals(1, transport.halos.size)
        }

    @Test
    fun bluetoothTurningOffReleasesTheBackgroundConnectionUntilItIsBackOn() =
        runOwnerTest {
            connectSavedGlasses()
            transport.present = false
            transport.halos.single().drop()
            advanceTimeBy(RECONNECT_INITIAL_DELAY_MS)
            runCurrent()
            assertEquals(1, transport.waiting.value)

            setBluetooth(on = false)
            runCurrent()
            assertEquals(0, transport.waiting.value)
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNREACHABLE), owner.state.value.link)
            // Nothing is armed while Bluetooth is off.
            advanceTimeBy(RECONNECT_MAX_DELAY_MS)
            runCurrent()
            assertEquals(2, transport.connects)

            setBluetooth(on = true)
            runCurrent()
            assertEquals(3, transport.connects)
            assertEquals(1, transport.waiting.value)
            transport.present = true
            owner.state.first { it.link is GlassesLink.Connected }
        }

    @Test
    fun glassesThatRejectTextReconnectAsUnresponsive() =
        runOwnerTest {
            connectSavedGlasses()
            transport.halos.single().rejectMessages = true
            owner.show(GlassesFrame.Text("hello"))
            runCurrent()
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNRESPONSIVE), owner.state.value.link)
            assertEquals(1, transport.disconnects)
        }

    @Test
    fun forgettingClearsTheDisplayDisconnectsAndStopsReconnecting() =
        runOwnerTest {
            connectSavedGlasses()
            owner.show(GlassesFrame.Text("hello"))
            runCurrent()

            owner.forget()
            runCurrent()
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)
            assertEquals(null, owner.connectedExtensions?.display)
            assertEquals(
                listOf(Shown.Clear, Shown.Page(lines = 1), Shown.Clear),
                transport.halos
                    .single()
                    .shown()
                    .takeLast(3),
            )
            assertEquals(1, transport.disconnects)
            repository.settings.first { it.glasses == null }
            owner.state.first { it.saved == null }

            advanceTimeBy(RECONNECT_MAX_DELAY_MS)
            runCurrent()
            assertEquals(1, transport.connects)
        }

    @Test
    fun autoConnectConnectsToTheSavedGlassesWhenTheOwnerStarts() =
        runOwnerTest {
            repository.updateGlasses(HALO)
            repository.updateGlassesAutoConnect(true)
            repository.settings.first { it.glassesAutoConnect && it.glasses == HALO }

            owner.start()
            owner.state.first { it.link is GlassesLink.Connected }
            assertEquals(1, transport.connects)
        }

    @Test
    fun disconnectingWhileConnectingNeverReportsARetry() =
        runOwnerTest {
            val links = recordLinks()
            transport.hangConnects = true
            owner.connect(HALO)
            runCurrent()
            assertEquals(GlassesLink.Connecting, owner.state.value.link)

            owner.disconnect()
            runCurrent()
            advanceTimeBy(RECONNECT_MAX_DELAY_MS)
            runCurrent()
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)
            assertTrue("$links", links.none { it is GlassesLink.Reconnecting })
            assertEquals(1, transport.connects)
        }

    @Test
    fun switchingGlassesWhileConnectingNeverReportsARetry() =
        runOwnerTest {
            val links = recordLinks()
            transport.hangConnects = true
            owner.connect(HALO)
            runCurrent()

            transport.hangConnects = false
            owner.connect(GlassesDevice.Halo(OTHER_ADDRESS))
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            assertTrue("$links", links.none { it is GlassesLink.Reconnecting })
            assertEquals(listOf(ADDRESS, OTHER_ADDRESS), transport.attempts)
            assertEquals(
                OTHER_ADDRESS,
                transport.halos
                    .single()
                    .device.platformDevice.address,
            )
        }

    @Test
    fun aFrameStopsTheLinkWithAnAccurateErrorAndNoRetry() =
        runOwnerTest {
            transport.connectedType = HaloDeviceType.FRAME
            owner.connect(GlassesDevice.Halo(FRAME_ADDRESS))
            runCurrent()
            advanceTimeBy(RECONNECT_MAX_DELAY_MS)
            runCurrent()
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)
            assertEquals(userText(R.string.glasses_halo_only), owner.state.value.error)
            assertEquals(1, transport.connects)
            assertEquals(1, transport.disconnects)
        }

    @Test
    fun anEvenG2OpensOneTextContainerAndUpdatesItInPlace() =
        runOwnerTest {
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            assertEquals(
                GlassesLink.Connected(G2_DISPLAY, G2ScreenFit(G2TextPage()), STOCK_G2_INPUT),
                owner.state.value.link,
            )
            // MCP requests declare a 576×288 rectangle of 16 grey levels.
            assertEquals(
                ClientExtensions(G2_DISPLAY, STOCK_G2_INPUT),
                owner.connectedExtensions,
            )
            assertEquals(G2, repository.settings.first { it.glasses != null }.glasses)

            owner.show(GlassesFrame.Text("one\ntwo"))
            runCurrent()
            owner.show(GlassesFrame.Text("three"))
            runCurrent()
            assertEquals(
                listOf(
                    "RIGHT auth",
                    "LEFT auth",
                    "RIGHT prelude",
                    "RIGHT settings",
                    "RIGHT shutdown",
                    "RIGHT create ",
                    "RIGHT update one\ntwo",
                    "RIGHT update three",
                ),
                firmware.requests.filter { it.kind != "heartbeat" }.map { it.toString() },
            )
        }

    @Test
    fun anEvenG2sMicrophoneRunsWhileCollectedUntilItsConnectionEnds() =
        runOwnerTest {
            owner.start()
            assertEquals(null, owner.microphone.value)
            owner.connect(G2)
            val microphone = owner.microphone.first { it != null }!!
            finishGreeting()
            assertFalse(firmware.microphone)

            val heard = mutableListOf<ShortArray>()
            val listening =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    microphone.microphone.collect { heard += it }
                }
            runCurrent()
            assertTrue(firmware.microphone)
            // Any 205 bytes decode to 50 ms of samples.
            firmware.speak(ByteArray(G2_MICROPHONE_PACKET_BYTES))
            runCurrent()
            assertEquals(listOf(G2Microphone.SAMPLES_PER_PACKET), heard.map { it.size })

            owner.disconnect()
            runCurrent()
            assertEquals(null, owner.microphone.value)
            assertTrue(listening.isCompleted)
            assertFalse(firmware.microphone)

            // The owner keeps its G2Glasses: a finished collector must not start the next connection's microphone.
            owner.connect(G2)
            owner.microphone.first { it != null }
            finishGreeting()
            assertFalse(firmware.microphone)
        }

    @Test
    fun anEvenG2sBatteriesStayInTheStateUntilItsConnectionEnds() =
        runOwnerTest {
            firmware.charge = G2Charge(71, charging = true)
            firmware.case = G2Charge(55, charging = false)
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            assertEquals(emptyList<GlassesBattery>(), owner.state.value.batteries)

            finishGreeting()
            advanceTimeBy(2 * G2Protocol.BATTERY_QUIET_MS)
            runCurrent()
            assertEquals(
                listOf(
                    GlassesBattery(GlassesBatteryPart.GLASSES, 71, charging = true),
                    GlassesBattery(GlassesBatteryPart.CASE, 55, charging = false),
                ),
                owner.state.value.batteries,
            )

            // Out of the case, the case's reading goes.
            firmware.case = null
            firmware.pushCase()
            runCurrent()
            assertEquals(
                listOf(GlassesBatteryPart.GLASSES),
                owner.state.value.batteries
                    .map { it.part },
            )

            owner.disconnect()
            assertEquals(emptyList<GlassesBattery>(), owner.state.value.batteries)
        }

    @Test
    fun aDroppedEvenG2LeavesNoBatteriesWhileItReconnects() =
        runOwnerTest {
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            finishGreeting()
            advanceTimeBy(2 * G2Protocol.BATTERY_QUIET_MS)
            runCurrent()
            assertEquals(1, owner.state.value.batteries.size)

            firmware.link(G2Side.RIGHT).drop(status = 8)
            owner.state.first { it.link is GlassesLink.Reconnecting }
            assertEquals(emptyList<GlassesBattery>(), owner.state.value.batteries)
        }

    // The owner keeps one G2Glasses: the old link's teardown closes it, and must not end the new session.
    @Test
    fun anEvenG2ConnectedRightAfterADisconnectKeepsItsNewSession() =
        runOwnerTest {
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()

            owner.disconnect()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            owner.show(GlassesFrame.Text("still here"))
            runCurrent()
            assertEquals("RIGHT update still here", firmware.requests.last { it.kind == "update" }.toString())
            assertTrue(firmware.links.takeLast(2).none { it.closed })
        }

    // As soon as the link reports connected, the buzzer plays; before, the phone must play the chime.
    @Test
    fun aChimePlaysOnTheBuzzerOfAnEvenG2OnFaceclawFirmware() =
        runOwnerTest {
            val chime = listOf(GlassesTone(523, 120), GlassesTone(0, 35), GlassesTone(659, 120))
            firmware.revision = "Faceclaw/45"
            owner.start()
            assertFalse(owner.chime(chime))
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            assertTrue(owner.chime(chime))
            runCurrent()
            assertEquals(
                listOf(FakeG2Tone(523, 50, 120), FakeG2Tone(1, 0, 35), FakeG2Tone(659, 50, 120)),
                firmware.sounds.single().tones,
            )
        }

    // Off the head, the phone plays the chime: the wearer listens elsewhere, such as on headphones.
    @Test
    fun aChimeLeavesTheBuzzerWhileTheGlassesAreOffTheHead() =
        runOwnerTest {
            val chime = listOf(GlassesTone(523, 120))
            firmware.revision = "Faceclaw/45"
            firmware.worn = true
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            firmware.wear(false)
            runCurrent()
            assertFalse(owner.chime(chime))
            runCurrent()
            assertTrue(firmware.sounds.isEmpty())
            firmware.wear(true)
            runCurrent()
            assertTrue(owner.chime(chime))
        }

    @Test
    fun anEvenG2OnFaceclawFirmwareDrawsTextAndImagesOnItsWholePanel() =
        runOwnerTest {
            firmware.revision = "Faceclaw/45"
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            assertEquals(
                GlassesLink.Connected(
                    G2_FACECLAW_DISPLAY,
                    G2PanelFit,
                    FACECLAW_G2_INPUT,
                ),
                owner.state.value.link,
            )
            // MCP requests declare a 640×480 rectangle of 16 grey levels that takes PNG images.
            assertEquals(
                ClientExtensions(G2_FACECLAW_DISPLAY, FACECLAW_G2_INPUT),
                owner.connectedExtensions,
            )

            owner.show(GlassesFrame.Text("one\ntwo"))
            runCurrent()
            assertEquals(listOf("one", "two"), firmware.presented.last().lines)

            // White, black, green, and white at 40 % opacity, centred on the panel.
            val image =
                Bitmap.createBitmap(4, 1, Bitmap.Config.ARGB_8888).apply {
                    setPixel(0, 0, Color.WHITE)
                    setPixel(1, 0, Color.BLACK)
                    setPixel(2, 0, Color.GREEN)
                    setPixel(3, 0, Color.argb(102, 255, 255, 255))
                }
            owner.show(GlassesFrame.Image(image))
            runCurrent()
            val frame = firmware.presented.last()
            assertEquals(listOf(0, 15, 0, 9, 6, 0), (317..322).map { frame.level(it, 239) })
            assertEquals(emptyList<String>(), frame.lines)
        }

    @Test
    fun aDroppedEvenG2WaitsInOneBackgroundConnectionPerArmUntilItReturns() =
        runOwnerTest {
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            owner.show(GlassesFrame.Text("hello"))
            runCurrent()
            assertEquals(emptyList<G2Side>(), firmware.backgroundAttempts)

            firmware.reachable = { false }
            firmware.link(G2Side.RIGHT).drop(status = 8)
            runCurrent()
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNREACHABLE), owner.state.value.link)
            assertEquals(null, owner.connectedExtensions?.display)

            advanceTimeBy(RECONNECT_INITIAL_DELAY_MS)
            runCurrent()
            assertEquals(2, firmware.waiting.value)
            advanceTimeBy(60 * RECONNECT_MAX_DELAY_MS)
            runCurrent()
            assertEquals(listOf(G2Side.LEFT, G2Side.RIGHT), firmware.backgroundAttempts.sorted())
            assertEquals(2, firmware.waiting.value)
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNREACHABLE), owner.state.value.link)

            firmware.reachable = { true }
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            assertEquals(0, firmware.waiting.value)
            assertEquals("RIGHT create hello", firmware.requests.last { it.kind == "create" }.toString())
            assertEquals(ClientExtensions(G2_DISPLAY, STOCK_G2_INPUT), owner.connectedExtensions)
        }

    @Test
    fun anEvenG2ThatRejectsGoModeBacksOffBetweenBackgroundAttempts() =
        runOwnerTest {
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            firmware.authenticates = { false }
            firmware.link(G2Side.LEFT).drop(status = 8)
            runCurrent()

            // Each attempt connects both arms and waits out AUTH; the delays between them double.
            val authAttempts = { firmware.backgroundAttempts.count { it == G2Side.RIGHT } }
            advanceTimeBy(RECONNECT_INITIAL_DELAY_MS)
            runCurrent()
            assertEquals(1, authAttempts())
            advanceTimeBy(G2Protocol.AUTH_TIMEOUT_MS)
            runCurrent()
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNRESPONSIVE), owner.state.value.link)
            advanceTimeBy(2 * RECONNECT_INITIAL_DELAY_MS - 1)
            assertEquals(1, authAttempts())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, authAttempts())
            assertTrue(firmware.links.dropLast(2).all { it.closed })
        }

    @Test
    fun anEvenG2ThatStopsAnsweringReconnectsAsUnresponsive() =
        runOwnerTest {
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            firmware.answersUpdates = false
            owner.show(GlassesFrame.Text("hello"))
            owner.state.first { it.link is GlassesLink.Reconnecting }
            assertEquals(GlassesLink.Reconnecting(GlassesProblem.UNRESPONSIVE), owner.state.value.link)
            assertTrue(firmware.links.all { it.closed })
        }

    @Test
    fun anEvenG2PageThatTheGlassesCloseReturnsWithTheLatestFrame() =
        runOwnerTest {
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            owner.show(GlassesFrame.Text("hello"))
            runCurrent()
            val page = firmware.pageSession

            // The page closed before it settled, so the next one follows a pause.
            firmware.exitPage(type = G2InputEvent.EXIT, session = page)
            advanceTimeBy(G2Protocol.PAGE_RETURN_DELAY_MS)
            runCurrent()
            assertTrue(firmware.pageSession != page)
            assertEquals("hello", firmware.shownText())
            assertTrue(owner.state.value.link is GlassesLink.Connected)
            assertEquals(null, owner.state.value.error)
            assertEquals(2, firmware.attempts.size)
            assertTrue(firmware.links.none { it.closed })
        }

    @Test
    fun turningAutoConnectOnConnectsToTheSavedGlassesUnlessAConnectionRuns() =
        runOwnerTest {
            repository.updateGlasses(HALO)
            repository.settings.first { it.glasses == HALO }
            owner.start()
            runCurrent()
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)

            owner.updateAutoConnect(true)
            owner.state.first { it.link is GlassesLink.Connected }
            repository.settings.first { it.glassesAutoConnect }
            owner.updateAutoConnect(false)
            owner.updateAutoConnect(true)
            runCurrent()
            assertEquals(1, transport.connects)
            assertTrue(owner.state.value.link is GlassesLink.Connected)
        }

    @Test
    fun turningAutoConnectOnWithoutNearbyDevicesSavesItAndReportsThePermission() =
        runOwnerTest {
            shadowOf(context).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            repository.updateGlasses(HALO)
            repository.settings.first { it.glasses == HALO }
            owner.start()
            runCurrent()
            assertEquals(null, owner.state.value.error)

            owner.updateAutoConnect(true)
            repository.settings.first { it.glassesAutoConnect }
            assertEquals(userText(R.string.glasses_error_nearby_devices), owner.state.value.error)
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)
            assertEquals(0, transport.connects)
        }

    @Test
    fun anUnexpectedEvenG2TransportFailureIsPermanent() =
        runOwnerTest {
            firmware.failure = { SecurityException("BLUETOOTH_CONNECT") }
            owner.connect(G2)
            owner.state.first { it.error != null }
            assertEquals(GlassesLink.Disconnected, owner.state.value.link)
            assertEquals(
                englishFailure(R.string.glasses_failed_even_g2, ErrorCause.PERMISSION),
                owner.state.value.error
                    .english(),
            )
            val attempts = firmware.attempts.size

            advanceTimeBy(RECONNECT_MAX_DELAY_MS)
            runCurrent()
            assertEquals(attempts, firmware.attempts.size)
        }

    @Test
    fun switchingBetweenHaloAndEvenG2KeepsOnePairConnectedAndSavesTheNewOne() =
        runOwnerTest {
            val links = recordLinks()
            // What each connection found of the other model's link.
            val haloDisconnectsAtG2Arms = mutableListOf<Int>()
            val g2ClosedAtHaloAttempts = mutableListOf<Boolean>()
            firmware.connected = { haloDisconnectsAtG2Arms += transport.disconnects }
            transport.connecting = { g2ClosedAtHaloAttempts += firmware.links.all { it.closed } }
            connectSavedGlasses()
            owner.show(GlassesFrame.Text("hello"))
            runCurrent()

            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected && it.saved == G2 }
            runCurrent()
            // The Halo was cleared and disconnected before either G2 arm connected; the G2 shows the same text.
            assertEquals(listOf(1, 1), haloDisconnectsAtG2Arms)
            assertEquals(
                Shown.Clear,
                transport.halos
                    .single()
                    .shown()
                    .last(),
            )
            assertEquals("hello", firmware.shownText())
            assertEquals(ClientExtensions(G2_DISPLAY, STOCK_G2_INPUT), owner.connectedExtensions)
            assertEquals(G2, repository.settings.first { it.glasses == G2 }.glasses)

            owner.connect(HALO)
            owner.state.first { it.link is GlassesLink.Connected && it.saved == HALO }
            runCurrent()
            assertEquals(listOf("RIGHT update ", "RIGHT shutdown"), firmware.requests.takeLast(2).map { it.toString() })
            // The G2 page was cleared and closed, and both arms disconnected, before the Halo connection began.
            assertEquals(listOf(true, true), g2ClosedAtHaloAttempts)
            assertEquals(2, transport.halos.size)
            assertTrue(transport.halos.last().lastSent(haloTextMessages("hello")))
            assertEquals(ClientExtensions(display = HALO_DISPLAY), owner.connectedExtensions)
            assertEquals(HALO, repository.settings.first { it.glasses == HALO }.glasses)
            assertTrue("$links", links.none { it is GlassesLink.Reconnecting })
        }

    @Test
    fun anImageDrawsOnHaloAndEvenG2WhichDrawsNoImagesIsLeftBlank() =
        runOwnerTest {
            connectSavedGlasses()
            val image = Bitmap.createBitmap(64, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
            owner.notify("Open Go Mode")
            owner.show(GlassesFrame.Image(image))
            runCurrent()
            val halo = transport.halos.single()
            // The image ends the notice; its 40 rows take two strips.
            assertTrue(halo.lastSent(haloImageMessages(image)))
            assertEquals(Shown.Page(lines = 2), halo.shown().last())

            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected && it.saved == G2 }
            runCurrent()
            assertEquals("", firmware.shownText())
        }

    @Test
    fun theScreenFollowsTheConnectedDisplay() =
        runOwnerTest {
            val fits = mutableListOf<ScreenFit?>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                owner.screen.collect {
                    fits +=
                        it?.screenFit
                }
            }
            connectSavedGlasses()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected && it.saved == G2 }
            owner.disconnect()
            runCurrent()
            assertEquals(listOf(null, HaloScreenFit, null, G2ScreenFit(G2TextPage()), null), fits)
        }

    @Test
    fun aHaloPressAndEvenG2DoubleTapsToggleVoiceAndSingleTapsAndStockLongPressesDoNothing() =
        runOwnerTest {
            val actions = mutableListOf<GlassesAction>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { owner.actions.collect { actions += it } }
            connectSavedGlasses()
            val halo = transport.halos.single()
            halo.pressButton(ClickType.DOUBLE)
            halo.pressButton(ClickType.LONG)
            halo.pressButton(ClickType.SINGLE)
            runCurrent()
            assertEquals(listOf(GlassesAction.TOGGLE_VOICE), actions)

            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected && it.saved == G2 }
            finishGreeting()
            // Single taps of either temple, as text and system events, and of the ring act on nothing.
            firmware.touch(G2Side.RIGHT, G2InputEvent.CLICK)
            firmware.systemInput(G2Side.LEFT, G2InputEvent.CLICK, G2InputEvent.SOURCE_LEFT_TEMPLE)
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.CLICK, G2InputEvent.SOURCE_RIGHT_TEMPLE)
            firmware.systemInput(G2Side.LEFT, G2InputEvent.CLICK, G2InputEvent.SOURCE_RING)
            // Stock firmware opens its own menu on a long press, which therefore acts on nothing here.
            firmware.touch(G2Side.RIGHT, G2InputEvent.LONG_PRESS)
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.LONG_PRESS, G2InputEvent.SOURCE_RIGHT_TEMPLE)
            runCurrent()
            assertEquals(listOf(GlassesAction.TOGGLE_VOICE), actions)

            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            firmware.systemInput(G2Side.LEFT, G2InputEvent.DOUBLE_CLICK, G2InputEvent.SOURCE_LEFT_TEMPLE)
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK, G2InputEvent.SOURCE_RIGHT_TEMPLE)
            firmware.systemInput(G2Side.LEFT, G2InputEvent.DOUBLE_CLICK, G2InputEvent.SOURCE_RING)
            runCurrent()
            assertEquals(List(5) { GlassesAction.TOGGLE_VOICE }, actions)
            // Nothing an action does reaches the glasses on its own.
            assertEquals(
                GlassesLink.Connected(G2_DISPLAY, G2ScreenFit(G2TextPage()), STOCK_G2_INPUT),
                owner.state.value.link,
            )
            assertEquals("", firmware.shownText())
        }

    @Test
    fun onFaceclawFirmwareALongPressOfEitherTempleOrTheRingTogglesMute() =
        runOwnerTest {
            firmware.revision = "Faceclaw/45"
            val actions = mutableListOf<GlassesAction>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { owner.actions.collect { actions += it } }
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            finishGreeting()
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.LONG_PRESS, G2InputEvent.SOURCE_LEFT_TEMPLE)
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.LONG_PRESS, G2InputEvent.SOURCE_RIGHT_TEMPLE)
            // g2flash forwards a ring long press as R1 report type 0, system event 9.
            firmware.ringReport(type = 0, event = G2InputEvent.LONG_PRESS, tick = 1_000)
            // Single taps still act on nothing, and double taps toggle voice.
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.CLICK, G2InputEvent.SOURCE_RIGHT_TEMPLE)
            firmware.ringReport(type = 1, event = G2InputEvent.CLICK, tick = 2_000)
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK, G2InputEvent.SOURCE_LEFT_TEMPLE)
            runCurrent()
            assertEquals(List(3) { GlassesAction.TOGGLE_MUTE } + GlassesAction.TOGGLE_VOICE, actions)
        }

    @Test
    fun evenG2SwipesAreInputsAndActOnNothing() =
        runOwnerTest {
            val actions = mutableListOf<GlassesAction>()
            val inputs = mutableListOf<WearerInput>()
            val unconfined = UnconfinedTestDispatcher(testScheduler)
            backgroundScope.launch(unconfined) { owner.actions.collect { actions += it } }
            backgroundScope.launch(unconfined) { owner.wearerInputs.collect { inputs += it } }
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            finishGreeting()
            // Each arm has its own link, so each input arrives before the next goes out.
            firmware.touch(G2Side.RIGHT, type = G2InputEvent.SCROLL_DOWN)
            runCurrent()
            firmware.systemInput(G2Side.LEFT, G2InputEvent.SCROLL_UP, G2InputEvent.SOURCE_RING)
            runCurrent()
            // Send the same swipe through the opposite link so only the event source identifies the temple.
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.SCROLL_DOWN, G2InputEvent.SOURCE_LEFT_TEMPLE)
            runCurrent()
            firmware.systemInput(G2Side.LEFT, G2InputEvent.SCROLL_DOWN, G2InputEvent.SOURCE_RIGHT_TEMPLE)
            runCurrent()
            assertEquals(
                listOf(
                    WearerInput(Input.Down, null, null),
                    WearerInput(Input.Up, InputSource.Ring, null),
                    WearerInput(Input.Down, InputSource.Temple, InputSide.Left),
                    WearerInput(Input.Down, InputSource.Temple, InputSide.Right),
                ),
                inputs,
            )
            assertEquals(emptyList<GlassesAction>(), actions)
        }

    @Test
    fun evenG2EventsAreListedNewestFirst() =
        runOwnerTest {
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            finishGreeting()
            firmware.touch(G2Side.RIGHT, type = G2InputEvent.DOUBLE_CLICK)
            firmware.systemInput(G2Side.RIGHT, type = G2InputEvent.RELEASE, source = G2InputEvent.SOURCE_LEFT_TEMPLE)
            runCurrent()
            val older =
                listOf(
                    GlassesEvent(GlassesGesture.RELEASE, GlassesInputPlace.LEFT),
                    // A text event names no temple.
                    GlassesEvent(GlassesGesture.DOUBLE_TAP),
                )
            assertEquals(older, owner.inputs.value.map { it.event })

            // A tap, which acts on nothing, is listed too.
            firmware.touch(G2Side.LEFT, type = G2InputEvent.CLICK)
            runCurrent()
            val tapped = listOf(GlassesEvent(GlassesGesture.TAP)) + older
            assertEquals(tapped, owner.inputs.value.map { it.event })

            // The wake word is no Even Hub event, but is listed with them.
            firmware.sayWakeWord()
            runCurrent()
            assertEquals(listOf(GlassesEvent(GlassesGesture.WAKE_WORD)) + tapped, owner.inputs.value.map { it.event })
        }

    @Test
    fun theInputsScreenMirrorsInputsOnTheGlassesAndKeepsGesturesFromActingWhileItIsStarted() =
        runOwnerTest {
            val actions = mutableListOf<GlassesAction>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { owner.actions.collect { actions += it } }
            var offered = 0
            owner.takeActionsFirst(this) {
                offered++
                false
            }
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            finishGreeting()
            owner.show(GlassesFrame.Text("transcript"))
            val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            activity.get().setContent { GlassesInputsScreen(owner, onNavigateBack = {}) }
            shadowOf(Looper.getMainLooper()).idle()
            // The fake firmware changes IMU state immediately and lets the command's reply time out.
            advanceTimeBy(G2Protocol.COMMAND_TIMEOUT_MS + 1)
            assertEquals("Input events\nTry a gesture", firmware.shownText())

            firmware.touch(G2Side.RIGHT, type = G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertEquals(0 to 0, offered to actions.size)
            val shown = checkNotNull(firmware.shownText()).lines()
            assertEquals(
                listOf(english(R.string.glasses_input_events), english(R.string.glasses_gesture_double_tap)),
                shown,
            )

            // A stopped screen, as when Go Mode goes to the background, gives the glasses and actions back.
            activity.pause().stop()
            advanceTimeBy(G2Protocol.COMMAND_TIMEOUT_MS + 1)
            assertEquals("transcript", firmware.shownText())
            firmware.touch(G2Side.RIGHT, type = G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertEquals(1 to 1, offered to actions.size)
            activity.destroy()
        }

    @Test
    fun headRecognitionContinuesAcrossInspectionAndVoiceAndOnlyVoiceForwardsIt() =
        runOwnerTest {
            firmware.revision = "Faceclaw/45"
            firmware.worn = true
            val forwarded = mutableListOf<WearerInput>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                owner.wearerInputs.collect { forwarded += it }
            }
            val voice = MutableStateFlow(false)
            val observer = backgroundScope.launch { owner.trackVoice(voice.map(::readyWhile)) }
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            assertFalse(firmware.imu)

            val inspection = owner.inspectInputs()
            advanceTimeBy(G2Protocol.COMMAND_TIMEOUT_MS + 1)
            assertTrue(firmware.imu)
            assertTrue(firmware.compass)
            assertFalse(firmware.light)
            for (x in listOf(0f, -0.5f, 0f)) {
                firmware.accelerate(x, 0f, 1f)
                runCurrent()
            }
            // Voice starting while the screen is open preserves the in-progress gesture.
            voice.value = true
            runCurrent()
            firmware.accelerate(-0.5f, 0f, 1f)
            runCurrent()
            assertEquals(listOf(GlassesGesture.HEAD_NOD), owner.inputs.value.map { it.event.gesture })
            assertTrue(forwarded.isEmpty())

            inspection.close()
            runCurrent()
            assertTrue(firmware.imu)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
            for (x in listOf(0f, -0.5f, 0f, -0.5f)) {
                firmware.accelerate(x, 0f, 1f)
                runCurrent()
            }
            assertEquals(List(2) { GlassesGesture.HEAD_NOD }, owner.inputs.value.map { it.event.gesture })
            assertEquals(listOf(WearerInput(Input.Yes, InputSource.Head, null)), forwarded)

            observer.cancel()
            runCurrent()
            assertFalse(firmware.imu)
        }

    @Test
    fun headRecognitionStopsTheMotionSensorsWhileTheGlassesAreOffTheHead() =
        runOwnerTest {
            firmware.revision = "Faceclaw/45"
            firmware.worn = true
            backgroundScope.launch { owner.trackVoice(MutableStateFlow(VoicePhase.READY)) }
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            advanceTimeBy(G2Protocol.COMMAND_TIMEOUT_MS + 1)
            assertTrue(firmware.imu)
            assertTrue(firmware.compass)

            firmware.wear(false)
            advanceTimeBy(G2Protocol.COMMAND_TIMEOUT_MS + 1)
            assertFalse(firmware.imu)
            assertFalse(firmware.compass)

            firmware.wear(true)
            advanceTimeBy(G2Protocol.COMMAND_TIMEOUT_MS + 1)
            assertTrue(firmware.imu)
            assertTrue(firmware.compass)
        }

    @Test
    fun aVoiceToggleThatNothingCollectsAsksToOpenGoMode() =
        runOwnerTest {
            repository.addService("Local stack", "https://example.com")
            repository.settings.first { it.activeServiceURL.isNotBlank() }
            connectSavedGlasses()
            val halo = transport.halos.single()
            halo.pressButton(ClickType.SINGLE)
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages(context.getString(R.string.glasses_notice_open_app))))

            advanceTimeBy(GLASSES_PAGE_MIN_MS + 1)
            assertTrue(halo.lastSent(haloTextMessages("")))
        }

    @Test
    fun aVoiceToggleThatNothingCollectsWithoutAServiceAsksToAddOne() =
        runOwnerTest {
            connectSavedGlasses()
            val halo = transport.halos.single()
            halo.pressButton(ClickType.SINGLE)
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages(context.getString(R.string.glasses_notice_add_service))))
        }

    @Test
    fun aMuteThatNothingCollectsSaysOnTheGlassesThatVoiceIsOff() =
        runOwnerTest {
            firmware.revision = "Faceclaw/45"
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            finishGreeting()
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.LONG_PRESS, G2InputEvent.SOURCE_RIGHT_TEMPLE)
            runCurrent()
            assertEquals(listOf(context.getString(R.string.glasses_notice_voice_off)), firmware.presented.last().lines)
        }

    @Test
    fun theFirstActionHandlersTakeTheActionsTheyActOnInOrderAndLeaveTheRest() =
        runOwnerTest {
            val actions = mutableListOf<GlassesAction>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { owner.actions.collect { actions += it } }
            var take = true
            val offered = mutableListOf<GlassesAction>()
            var laterOffered = 0
            val first = Any()
            val later = Any()
            owner.takeActionsFirst(first) {
                offered += it
                take
            }
            owner.takeActionsFirst(later) {
                laterOffered++
                false
            }
            connectSavedGlasses()
            val halo = transport.halos.single()
            halo.pressButton(ClickType.SINGLE)
            runCurrent()
            assertEquals(Triple(1, 0, 0), Triple(offered.size, laterOffered, actions.size))

            take = false
            halo.pressButton(ClickType.SINGLE)
            runCurrent()
            assertEquals(Triple(2, 1, 1), Triple(offered.size, laterOffered, actions.size))

            owner.takeActionsFirst(first, null)
            halo.pressButton(ClickType.SINGLE)
            runCurrent()
            assertEquals(Triple(2, 2, 2), Triple(offered.size, laterOffered, actions.size))
            assertEquals(List(2) { GlassesAction.TOGGLE_VOICE }, offered)
        }

    @Test
    fun aConnectionGreetsOnTheGlassesThenShowsTheFrame() =
        runOwnerTest {
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            assertEquals("Go", firmware.shownText())
            // The typed text has ended and holds.
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(GREETING, firmware.shownText())
            advanceTimeBy(GREETING_LIMIT_MS)
            runCurrent()
            assertEquals("", firmware.shownText())
        }

    @Test
    fun contentEndsTheGreetingAndAReconnectionDoesNotCoverIt() =
        runOwnerTest {
            owner.start()
            owner.connect(HALO)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            val halo = transport.halos.single()
            assertTrue(halo.shown().isNotEmpty())
            assertFalse(halo.lastSent(haloTextMessages("")))

            owner.show(GlassesFrame.Text("hello"))
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages("hello")))
            advanceTimeBy(GREETING_LIMIT_MS)
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages("hello")))

            halo.drop()
            advanceTimeBy(RECONNECT_INITIAL_DELAY_MS)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            assertEquals(listOf(Shown.Page(lines = 1)), transport.halos.last().shown())
        }

    @Test
    fun theLogoTogglesOverContentWithoutADeadlineAndContentEndsIt() =
        runOwnerTest {
            owner.toggleLogo()
            connectSavedGlasses()
            owner.show(GlassesFrame.Text("hello"))
            runCurrent()
            val halo = transport.halos.single()
            assertTrue(halo.lastSent(haloTextMessages("hello")))

            owner.toggleLogo()
            finishGreeting()
            advanceTimeBy(GREETING_LIMIT_MS)
            runCurrent()
            assertFalse(halo.lastSent(haloTextMessages("hello")))
            owner.toggleLogo()
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages("hello")))

            owner.toggleLogo()
            runCurrent()
            owner.show(GlassesFrame.Text("bye"))
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages("bye")))
            finishGreeting()
            assertTrue(halo.lastSent(haloTextMessages("bye")))
        }

    @Test
    fun voiceShowsTheLogoAtItsStartAndCollapsesItAtItsEndUnlessAnotherSessionRuns() =
        runOwnerTest {
            connectSavedGlasses()
            val halo = transport.halos.single()
            val manual = MutableStateFlow(false)
            val call = MutableStateFlow(false)
            backgroundScope.launch { owner.trackVoice(manual.map(::readyWhile)) }
            backgroundScope.launch { owner.trackVoice(call.map(::readyWhile)) }
            runCurrent()
            manual.value = true
            runCurrent()
            assertNotEquals(Shown.Clear, halo.shown().last())
            finishGreeting()
            assertEquals(Shown.Clear, halo.shown().last())

            val running = halo.messages.size
            call.value = true
            finishGreeting()
            assertEquals(running, halo.messages.size)

            manual.value = false
            finishGreeting()
            assertEquals(running, halo.messages.size)
            call.value = false
            runCurrent()
            assertNotEquals(Shown.Clear, halo.shown().last())
            finishGreeting()
            assertEquals(Shown.Clear, halo.shown().last())

            val ended = halo.messages.size
            call.value = true
            runCurrent()
            assertNotEquals(ended, halo.messages.size)
        }

    @Test
    fun voiceHoldsTheLogoWithAnOrbitingArcWhileItConnects() =
        runOwnerTest {
            connectSavedGlasses()
            val halo = transport.halos.single()
            val phase = MutableStateFlow(VoicePhase.OFF)
            backgroundScope.launch { owner.trackVoice(phase) }
            runCurrent()
            phase.value = VoicePhase.CONNECTING
            finishGreeting()
            assertNotEquals(Shown.Clear, halo.shown().last())
            // Halo draws each arc step as an image, so the test advances two turns, not minutes.
            val turn = 1_000L
            val greeted = halo.messages.size
            advanceTimeBy(turn)
            runCurrent()
            val firstTurn = halo.messages.size
            assertNotEquals("the arc moves while voice connects", greeted, firstTurn)
            advanceTimeBy(turn)
            runCurrent()
            assertNotEquals("the arc keeps orbiting past a turn", firstTurn, halo.messages.size)
            assertNotEquals(Shown.Clear, halo.shown().last())
            phase.value = VoicePhase.READY
            advanceTimeBy(turn)
            runCurrent()
            assertEquals("the logo fades once voice is ready", Shown.Clear, halo.shown().last())
            val ready = halo.messages.size
            advanceTimeBy(2 * turn)
            runCurrent()
            assertEquals("the arc stops once voice is ready", ready, halo.messages.size)
        }

    @Test
    fun aStatusFrameEndsTheHeldLogoButNotANotice() =
        runOwnerTest {
            connectSavedGlasses()
            val halo = transport.halos.single()
            backgroundScope.launch { owner.trackVoice(MutableStateFlow(VoicePhase.CONNECTING)) }
            finishGreeting()
            owner.show(GlassesFrame.Text("", LISTENING))
            runCurrent()
            assertTrue(halo.lastSent(haloVoiceImage("", LISTENING)))

            owner.notify("Microphone muted")
            runCurrent()
            owner.show(GlassesFrame.Text("", MUTED))
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages("Microphone muted")))
            advanceTimeBy(glassesPageMillis("Microphone muted") + 1)
            runCurrent()
            assertTrue(halo.lastSent(haloVoiceImage("", MUTED)))
        }

    @Test
    fun theVoiceStatusShowsAroundTheGreetingWhichEndsOnItsOwnOnTheFaceclawPanel() =
        runOwnerTest {
            firmware.revision = "Faceclaw/45"
            // On the head, voice starts the motion sensors, whose start the fake never answers.
            firmware.worn = false
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            finishGreeting()
            val phase = MutableStateFlow(VoicePhase.CONNECTING)
            backgroundScope.launch { owner.trackVoice(phase) }

            // The lit pixels of the logo's area, and of the rows below it, which the status takes.
            fun logo() = firmware.presented.last().lit(86 until 394)

            fun status() = firmware.presented.last().lit(394 until 480)
            advanceTimeBy(400)
            runCurrent()
            val early = logo()
            assertTrue(early > 0)
            assertEquals(0, status())

            phase.value = VoicePhase.READY
            owner.show(GlassesFrame.Text("", LISTENING))
            runCurrent()
            assertEquals("the logo stays", early, logo())
            assertTrue("the status shows at once", status() > 0)
            advanceTimeBy(700)
            runCurrent()
            assertTrue("the logo goes on to its end", logo() > early)
            val listening = status()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("the logo left", 0, logo())
            assertEquals(listening, status())

            // Words end a greeting at once.
            phase.value = VoicePhase.OFF
            owner.show(GlassesFrame.Text(""))
            finishGreeting()
            phase.value = VoicePhase.READY
            advanceTimeBy(400)
            owner.show(GlassesFrame.Text("", LISTENING))
            runCurrent()
            owner.show(GlassesFrame.Text("Hi.", LISTENING))
            runCurrent()
            val words = logo()
            finishGreeting()
            assertEquals(words, logo())
        }

    // Halo draws the voice screen as an image, so a status change there draws another icon.
    @Test
    fun aStatusLineChangeUnderTheSameWordsKeepsANoticeAndNewWordsEndIt() =
        runOwnerTest {
            connectSavedGlasses()
            val halo = transport.halos.single()
            owner.show(GlassesFrame.Text("You: hello\nHi.", LISTENING, source = 1))
            runCurrent()
            assertTrue(halo.lastSent(haloVoiceImage("You: hello\nHi.", LISTENING)))

            owner.notify("Microphone muted")
            runCurrent()
            // A status line that stock Even G2 wraps cuts the same words differently there.
            owner.show(GlassesFrame.Text("Hi.", GlassesStatus("Calling tool: search…", R.drawable.ic_build), 1))
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages("Microphone muted")))
            val thinking = GlassesStatus("Thinking…", R.drawable.ic_psychology)
            owner.show(GlassesFrame.Text("Hi.\nYou: more", thinking, source = 2))
            runCurrent()
            assertTrue(halo.lastSent(haloVoiceImage("Hi.\nYou: more", thinking)))
        }

    // Stock Even G2 draws no images, so it shows the voice screen as text, its status line last.
    @Test
    fun aStatusFrameShowsAsTextOnGlassesThatDrawNoImages() =
        runOwnerTest {
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            owner.show(GlassesFrame.Text("You: hello\nHi.", LISTENING, source = 1))
            runCurrent()
            assertEquals("You: hello\nHi.\n$VOICE_LISTENING_TEXT", firmware.shownText())
        }

    // The Halo messages of the voice screen of [text] above [status] at the owner's time now.
    private fun haloVoiceImage(
        text: String,
        status: GlassesStatus,
    ) = haloImageMessages(
        GlassesVoiceImage(HALO_DISPLAY, VOICE_LISTENING_TEXT).draw(
            context.resources,
            text,
            status,
            glassesClock(wallClock),
            null,
            null,
        ),
    )

    // The phone sends nothing for output the glasses already show: a voice frame from another source that
    // draws the same pixels, or a notice in the words on the display, whose reading time still runs.
    @Test
    fun outputTheGlassesAlreadyShowSendsNothing() =
        runOwnerTest {
            connectSavedGlasses()
            val halo = transport.halos.single()
            owner.show(GlassesFrame.Text("Hi.", LISTENING, source = 1))
            runCurrent()
            assertTrue(halo.lastSent(haloVoiceImage("Hi.", LISTENING)))
            val voice = halo.messages.size
            owner.show(GlassesFrame.Text("Hi.", LISTENING, source = 2))
            runCurrent()
            assertEquals(voice, halo.messages.size)

            owner.show(GlassesFrame.Text("Hello"))
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages("Hello")))
            val text = halo.messages.size
            owner.notify("Hello")
            runCurrent()
            assertEquals(text, halo.messages.size)
            // A status under blank text leaves the notice up until its reading time ends.
            owner.show(GlassesFrame.Text("", LISTENING))
            runCurrent()
            assertEquals(text, halo.messages.size)
            advanceTimeBy(glassesPageMillis("Hello") + 1)
            runCurrent()
            assertTrue(halo.lastSent(haloVoiceImage("", LISTENING)))
        }

    // The clock turns only on a voice image that shows, so the glasses never draw on their own while blank.
    @Test
    fun theVoiceImageDrawsAgainEachMinuteOnlyWhileItShows() =
        runOwnerTest {
            connectSavedGlasses()
            val halo = transport.halos.single()
            owner.show(GlassesFrame.Text("Hi.", LISTENING, source = 1))
            runCurrent()
            val before = haloVoiceImage("Hi.", LISTENING)
            assertTrue(halo.lastSent(before))

            wallClock += Duration.ofMinutes(1).toMillis()
            advanceTimeBy(60_000)
            runCurrent()
            assertFalse(halo.lastSent(before))
            assertTrue(halo.lastSent(haloVoiceImage("Hi.", LISTENING)))

            owner.show(GlassesFrame.Text(""))
            runCurrent()
            val sent = halo.messages.size
            wallClock += Duration.ofMinutes(5).toMillis()
            advanceTimeBy(5 * 60_000)
            runCurrent()
            assertEquals(sent, halo.messages.size)
        }

    @Test
    fun aMinuteThatTurnsWhileTheVoiceImageIsSentDrawsItAgainAtOnce() =
        runOwnerTest {
            firmware.revision = "Faceclaw/45"
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            val before = firmware.presented.size
            // The firmware reads its clock as it presents a frame, within the phone's send.
            firmware.clock = {
                if (firmware.presented.size == before) wallClock += Duration.ofMinutes(1).toMillis()
                wallClock
            }
            owner.show(GlassesFrame.Text("Hi.", LISTENING, source = 1))
            runCurrent()
            val (stale, current) = firmware.presented.drop(before)
            assertTrue((0 until 480).any { y -> (0 until 640).any { x -> stale.level(x, y) != current.level(x, y) } })
            assertEquals(before + 2, firmware.presented.size)
        }

    @Test
    fun aNoticeEndsTheGreeting() =
        runOwnerTest {
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            owner.notify("Notice")
            runCurrent()
            assertEquals("Notice", firmware.shownText())
            advanceTimeBy(GLASSES_PAGE_MIN_MS + 1)
            runCurrent()
            assertEquals("", firmware.shownText())
        }

    @Test
    fun aLongNoticeStaysForItsReadingTime() =
        runOwnerTest {
            connectSavedGlasses()
            val halo = transport.halos.single()
            val error = "Voice gateway rejected the call: the service is restarting, try again in a minute"
            owner.notify(error)
            runCurrent()
            assertTrue(glassesPageMillis(error) > GLASSES_PAGE_MIN_MS)
            advanceTimeBy(GLASSES_PAGE_MIN_MS + 1)
            assertTrue(halo.lastSent(haloTextMessages(error)))
            advanceTimeBy(glassesPageMillis(error) - GLASSES_PAGE_MIN_MS)
            assertTrue(halo.lastSent(haloTextMessages("")))
        }

    @Test
    fun aNoticeStaysItsReadingTimeAfterABusyLinkDrawsIt() =
        runOwnerTest {
            owner.start()
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            advanceTimeBy(GLASSES_PAGE_MIN_MS)
            // The stock firmware does not answer the motion sensor's start, so the link waits for it.
            backgroundScope.launch { owner.trackVoice(MutableStateFlow(VoicePhase.READY)) }
            runCurrent()
            owner.notify("Voice gateway unavailable")
            runCurrent()
            assertNotEquals("Voice gateway unavailable", firmware.shownText())
            advanceTimeBy(GLASSES_PAGE_MIN_MS)
            runCurrent()
            assertEquals("Voice gateway unavailable", firmware.shownText())
            advanceTimeBy(GLASSES_PAGE_MIN_MS + 1)
            runCurrent()
            assertEquals("", firmware.shownText())
        }

    @Test
    fun aNoticeWithoutGlassesIsNotShownWhenTheyConnect() =
        runOwnerTest {
            owner.start()
            owner.notify("Notice")
            owner.connect(G2)
            owner.state.first { it.link is GlassesLink.Connected }
            runCurrent()
            assertTrue(firmware.requests.none { it.text == "Notice" })
        }

    @Test
    fun aNoticeOutlastsBlankTextAndYieldsToText() =
        runOwnerTest {
            connectSavedGlasses()
            val halo = transport.halos.single()
            owner.notify("Notice")
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages("Notice")))
            // A transcript that clears as voice fails to start must not erase the notice that says why.
            owner.show(GlassesFrame.Text(""))
            advanceTimeBy(GLASSES_PAGE_MIN_MS / 2)
            assertTrue(halo.lastSent(haloTextMessages("Notice")))

            owner.show(GlassesFrame.Text("You: hello"))
            runCurrent()
            assertTrue(halo.lastSent(haloTextMessages("You: hello")))
            advanceTimeBy(GLASSES_PAGE_MIN_MS + 1)
            assertTrue(halo.lastSent(haloTextMessages("You: hello")))
        }

    // The owner lives in the test's background scope, so connected glasses end with the test; settings publish there too,
    // in the test's time.
    private fun runOwnerTest(body: suspend TestScope.() -> Unit) =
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
                    clock = { wallClock },
                )
            body()
        }

    // Records every link state the owner publishes from now on.
    private fun TestScope.recordLinks(): List<GlassesLink> {
        val links = mutableListOf<GlassesLink>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { owner.state.collect { links += it.link } }
        return links
    }

    // Each arm advertises its name; Robolectric reports these results when a scan starts.
    private fun advertise(vararg arms: G2Arm) {
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        for (arm in arms) {
            val device = adapter.getRemoteDevice(arm.address).also { shadowOf(it).setName(arm.name) }
            @Suppress("DEPRECATION") // The public constructor without advertising-extension fields is enough here.
            shadowOf(adapter.bluetoothLeScanner).addScanResult(ScanResult(device, null, -60, 0))
        }
    }

    // Turns the Bluetooth adapter off or on, as the system reports it to receivers.
    private fun setBluetooth(on: Boolean) {
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(on)
        val state = if (on) BluetoothAdapter.STATE_ON else BluetoothAdapter.STATE_OFF
        context.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, state),
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    // Connects the saved Halo and lets its greeting end.
    private suspend fun TestScope.connectSavedGlasses() {
        owner.start()
        owner.connect(HALO)
        owner.state.first { it.link is GlassesLink.Connected }
        finishGreeting()
    }

    private fun TestScope.finishGreeting() {
        advanceTimeBy(GREETING_LIMIT_MS)
        runCurrent()
    }
}

// The phase of a voice session that has [started], for tests that follow one without a connecting phase.
internal fun readyWhile(started: Boolean) = if (started) VoicePhase.READY else VoicePhase.OFF

// The longest a connection's greeting may last.
private const val GREETING_LIMIT_MS = 10_000L

// How many pixels of [rows] the panel lights.
private fun FakeG2Frame.lit(rows: IntRange): Int =
    rows.sumOf { y -> (0 until G2Panel.WIDTH_PX).count { x -> level(x, y) > 0 } }

// What a fake Halo was told to show through Go Mode's app on the glasses.
private sealed interface Shown {
    data object Clear : Shown

    data class Page(
        val lines: Int,
    ) : Shown
}

private fun FakeHalo.shown(): List<Shown> =
    messages.mapNotNull { (code, payload) ->
        when {
            code == HALO_CLEAR -> Shown.Clear
            code == HALO_PAGE && payload[0] == 0xFF.toByte() -> Shown.Page(lines = payload[5].toInt())
            else -> null
        }
    }

// Scans find one Halo and one Brilliant Frame, named through Robolectric's Bluetooth shadow.
private class ScanningHaloTransport(
    context: Context,
) : FakeHaloTransport(context) {
    private val adapter = context.getSystemService(BluetoothManager::class.java).adapter

    override fun scan(): Flow<HaloScannedDevice> =
        flow {
            emit(HaloScannedDevice(named(ADDRESS, "Halo AB"), rssi = -50, HaloDeviceType.HALO))
            emit(HaloScannedDevice(named(FRAME_ADDRESS, "Frame CD"), rssi = -40, HaloDeviceType.FRAME))
            awaitCancellation()
        }

    private fun named(
        address: String,
        name: String,
    ): BluetoothDevice = adapter.getRemoteDevice(address).also { shadowOf(it).setName(name) }
}
