// Tests phone notifications on fake glasses: what shows, when, in which order, above what, how, and the setting.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.app.Application
import android.app.Notification
import android.bluetooth.BluetoothManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import androidx.core.graphics.createBitmap
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Panel
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.FakeG2Frame
import com.fghbuild.eveng2.testing.FakeG2Text
import com.fghbuild.eveng2.testing.fakeG2Scanner
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.notifications.PhoneNotification
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.notifications.statusBarNotification
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.testing.FakeHalo
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import kotlin.math.sqrt

private const val CHAT = "com.example.chat"

private val HALO = GlassesDevice.Halo("00:11:22:33:44:55")

// Documentation-range addresses for the fake pair.
private val G2 =
    GlassesDevice.EvenG2(
        G2Pair(
            "7",
            G2Arm(G2Side.LEFT, "00:00:5E:00:53:0A", "Even G2_7_L_00530A"),
            G2Arm(G2Side.RIGHT, "00:00:5E:00:53:0B", "Even G2_7_R_00530B"),
        ),
    )

// The first revision that GlassesOwner drives as Faceclaw firmware, which draws images.
private const val FACECLAW = "Faceclaw/45"

// A resource ID no installed app has.
private const val MISSING_RESOURCE = 0x7f080001

private const val ICON_PX = 24

// The longest a connection's greeting may last.
private const val GREETING_LIMIT_MS = 10_000L

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassesNotificationsTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val transport = FakeHaloTransport(context)
    private val store = MutableStateFlow<List<PhoneNotification>>(emptyList())
    private val enabled = MutableStateFlow(true)
    private val voice = MutableStateFlow(false)
    private val started = System.currentTimeMillis()
    private var posts = 0
    private val captured = PhoneNotifications()
    private val firmware = FakeG2Firmware()
    private lateinit var owner: GlassesOwner

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun aNewNotificationShowsItsAppTitleAndTextForItsTimeAndOlderOnesNever() =
        runRelayTest(
            PhoneNotification(
                "old",
                CHAT,
                "n1",
                "Chat",
                "Old",
                "Before",
                started - 60_000,
                alerts = true,
                clearable = true,
                live = false,
                messages = emptyList(),
                icon = null,
            ),
        ) {
            val halo = halo()
            assertFalse(halo.shows("• Chat · Old\nBefore"))

            post("ana", "Ana", "Lunch at noon?")
            assertTrue(halo.shows("• Chat · Ana\nLunch at noon?"))
            // Twenty seconds from the draw, long enough to read a few lines.
            advanceTimeBy(19_999)
            runCurrent()
            assertTrue(halo.shows("• Chat · Ana\nLunch at noon?"))
            advanceTimeBy(2)
            runCurrent()
            assertTrue(halo.shows(""))
        }

    @Test
    fun aBurstShowsTheNewestQueueOldestFirstEachForItsTime() =
        runRelayTest {
            val halo = halo()
            for (i in 1..GLASSES_NOTIFICATION_QUEUE + 2) post("k$i", "Message $i", "Text $i")
            val shown =
                (1..GLASSES_NOTIFICATION_QUEUE + 1).map {
                    val message =
                        (1..GLASSES_NOTIFICATION_QUEUE + 2).firstOrNull {
                            halo.shows(
                                "• Chat · Message $it\nText $it",
                            )
                        }
                    advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
                    runCurrent()
                    message
                }
            // The first two of five dropped out of a queue of three; nothing shows after the third.
            assertEquals(listOf(3, 4, 5, null), shown)
            assertTrue(halo.shows(""))
        }

    @Test
    fun voiceKeepsTheDisplayAndNotificationsWaitUntilItEnds() =
        runRelayTest {
            val halo = halo()
            post("ana", "Ana", "First")
            assertTrue(halo.shows("• Chat · Ana\nFirst"))

            // A voice start takes the notification down for the transcript.
            voice.value = true
            runCurrent()
            owner.show(GlassesFrame.Text("You: hello"))
            runCurrent()
            assertTrue(halo.shows("You: hello"))
            post("bo", "Bo", "Second")
            advanceTimeBy(2 * GLASSES_NOTIFICATION_MS)
            runCurrent()
            assertTrue(halo.shows("You: hello"))

            voice.value = false
            owner.show(GlassesFrame.Text(""))
            runCurrent()
            assertTrue(halo.shows("• Chat · Ana\nFirst"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            assertTrue(halo.shows("• Chat · Bo\nSecond"))
        }

    @Test
    fun theNewestLiveNotificationPinsWhileVoiceRunsWithoutATimeAndFollowsItsUpdates() =
        runRelayTest(notifications = captured.notifications, device = G2) {
            val navigation: Notification.Builder.() -> Unit = {
                setOngoing(true)
                setCategory(Notification.CATEGORY_NAVIGATION)
            }
            post(1, "250 m", "Turn left", navigation)
            assertEquals("no pin without voice", null, owner.pinned.value)

            voice.value = true
            runCurrent()
            assertEquals("• 250 m · Turn left", owner.pinned.value?.text)
            post(1, "100 m", "Turn left") {
                navigation()
                setOnlyAlertOnce(true)
            }
            post(2, "Ana", "Lunch?")
            advanceTimeBy(2 * GLASSES_NOTIFICATION_MS)
            runCurrent()
            assertEquals(
                "quiet updates follow, other posts do not pin",
                "• 100 m · Turn left",
                owner.pinned.value?.text,
            )

            // A long one keeps one row of the stock text container.
            post(
                1,
                "100 m",
                "Turn left onto the road that follows the river past the old mill and the bridge",
                navigation,
            )
            val pin = checkNotNull(owner.pinned.value)
            assertTrue(pin.text, pin.text.startsWith("• 100 m · Turn left") && pin.text.endsWith("…"))
            assertEquals(
                1,
                pin.screen.screenFit
                    .lines(pin.text)
                    .size,
            )

            enabled.value = false
            runCurrent()
            assertEquals("the setting gates the pin", null, owner.pinned.value)
            enabled.value = true
            runCurrent()
            assertTrue(owner.pinned.value != null)
            captured.remove(chatNotification(1, "", "").key)
            runCurrent()
            assertEquals("a removed notification unpins", null, owner.pinned.value)

            post(1, "50 m", "Turn left", navigation)
            assertTrue(owner.pinned.value != null)
            voice.value = false
            runCurrent()
            assertEquals("the end of voice unpins", null, owner.pinned.value)
        }

    @Test
    fun aNotificationRemovedBeforeItShowsNeverShowsAndOneRemovedWhileShownGoesDown() =
        runRelayTest {
            val halo = halo()
            voice.value = true
            runCurrent()
            post("ana", "Ana", "Gone")
            store.value = store.value.filter { it.key != "ana" }
            voice.value = false
            advanceTimeBy(GREETING_LIMIT_MS)
            runCurrent()
            assertTrue(halo.shows(""))
            assertFalse(halo.everShowed("• Chat · Ana\nGone"))

            post("bo", "Bo", "Read elsewhere")
            assertTrue(halo.shows("• Chat · Bo\nRead elsewhere"))
            store.value = emptyList()
            runCurrent()
            assertTrue(halo.shows(""))
        }

    @Test
    fun theSettingOffShowsNothingAndTakesTheShownNotificationDown() =
        runRelayTest {
            val halo = halo()
            post("ana", "Ana", "Shown")
            assertTrue(halo.shows("• Chat · Ana\nShown"))
            enabled.value = false
            runCurrent()
            assertTrue(halo.shows(""))

            post("bo", "Bo", "Hidden")
            advanceTimeBy(GLASSES_NOTIFICATION_MS)
            runCurrent()
            assertTrue(halo.shows(""))
            // Turning it on again does not replay what arrived while it was off.
            enabled.value = true
            runCurrent()
            assertTrue(halo.shows(""))
        }

    @Test
    fun unblockingAnAppKeepsTheNotificationsAlreadyInTheShadeOffTheGlasses() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            val shade =
                listOf(
                    statusBarNotification(CHAT, 1, started - 60_000) {
                        setContentTitle("Ana")
                        setContentText("Earlier")
                    },
                )
            captured.connect(setOf(CHAT), shade, {}) { "Chat" }
            runCurrent()
            captured.connect(emptySet(), shade, {}) { "Chat" }
            runCurrent()
            assertEquals(listOf("Ana"), captured.notifications.value.map { it.title })
            assertFalse(halo.everShowed("• Chat · Ana\nEarlier"))

            post(2, "Bo", "Now")
            assertTrue(halo.shows("• Chat · Bo\nNow"))
        }

    @Test
    fun progressUpdatesThatAlertOnceShowOnceAndANormalUpdateShowsAgain() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            post(1, "Download", "10%") { setOnlyAlertOnce(true) }
            assertTrue(halo.shows("• Chat · Download\n10%"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            post(1, "Download", "50%") { setOnlyAlertOnce(true) }
            // An ongoing notification's update is quiet without the flag too.
            post(2, "Song", "First") { setOngoing(true) }
            assertTrue(halo.shows("• Chat · Song\nFirst"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            post(2, "Song", "Second") { setOngoing(true) }
            advanceTimeBy(GLASSES_NOTIFICATION_MS)
            runCurrent()
            assertTrue(halo.shows(""))
            assertFalse(halo.everShowed("• Chat · Download\n50%"))
            assertFalse(halo.everShowed("• Chat · Song\nSecond"))

            post(3, "Ana", "Hello")
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            post(3, "Ana", "Two new messages")
            assertTrue(halo.shows("• Chat · Ana\nTwo new messages"))
        }

    @Test
    fun aFirstPostWhoseQuietUpdateArrivesBeforeTheRelayRunsStillShows() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            // The store's StateFlow conflates both posts into the quiet update.
            captured.post(chatNotification(1, "Route", "12 min") { setOngoing(true) }) { "Chat" }
            captured.post(chatNotification(1, "Route", "11 min") { setOngoing(true) }) { "Chat" }
            assertFalse(
                captured.notifications.value
                    .single()
                    .alerts,
            )
            runCurrent()
            assertTrue(halo.shows("• Chat · Route\n11 min"))
        }

    @Test
    fun quietUpdatesWhileShownKeepItsTimeAndTheNextReplacesItWithoutAClear() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            post(1, "Route", "12 min") { setOngoing(true) }
            post(2, "Ana", "Hello")
            val first = halo.messages.size - haloTextMessages("• Chat · Route\n12 min").size
            assertTrue(halo.shows("• Chat · Route\n12 min"))
            for (minutes in 11 downTo 10) {
                advanceTimeBy(2_000)
                post(1, "Route", "$minutes min") { setOngoing(true) }
                assertTrue(halo.shows("• Chat · Route\n$minutes min"))
            }
            advanceTimeBy(GLASSES_NOTIFICATION_MS - 4_000 - 1)
            runCurrent()
            assertTrue(halo.shows("• Chat · Route\n10 min"))
            advanceTimeBy(2)
            runCurrent()
            assertTrue(halo.shows("• Chat · Ana\nHello"))
            assertFalse(halo.everShowed("", from = first))
        }

    @Test
    fun anUpdateWhileWaitingKeepsItsPlaceAndAnAlertingUpdateWhileShownStartsItsTimeAgain() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            post(1, "Ana", "One")
            post(2, "Bo", "Two")
            post(3, "Cy", "Three")
            post(2, "Bo", "Two, edited")
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            assertTrue(halo.shows("• Chat · Bo\nTwo, edited"))

            advanceTimeBy(GLASSES_NOTIFICATION_MS - 1_000)
            post(2, "Bo", "Two, again")
            assertTrue(halo.shows("• Chat · Bo\nTwo, again"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS - 1)
            runCurrent()
            assertTrue(halo.shows("• Chat · Bo\nTwo, again"))
            advanceTimeBy(2)
            runCurrent()
            assertTrue(halo.shows("• Chat · Cy\nThree"))
        }

    @Test
    fun aNoticeShowsOverTheNotificationWhichReturnsUntilItsTimeEnds() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            post(1, "Ana", "Hello")
            owner.notify("Notice")
            runCurrent()
            assertTrue(halo.shows("Notice"))
            advanceTimeBy(GLASSES_PAGE_MIN_MS + 1)
            runCurrent()
            assertTrue(halo.shows("• Chat · Ana\nHello"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS - GLASSES_PAGE_MIN_MS)
            runCurrent()
            assertTrue(halo.shows(""))
        }

    @Test
    fun inputInspectionHidesTheNotificationWhoseTimeStartsWhenItIsDrawn() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            val inspection = owner.inspectInputs()
            runCurrent()
            post(1, "Ana", "Hello")
            advanceTimeBy(2 * GLASSES_NOTIFICATION_MS)
            runCurrent()
            assertFalse(halo.everShowed("• Chat · Ana\nHello"))

            inspection.close()
            runCurrent()
            assertTrue(halo.shows("• Chat · Ana\nHello"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS - 1)
            runCurrent()
            assertTrue(halo.shows("• Chat · Ana\nHello"))
            advanceTimeBy(2)
            runCurrent()
            assertTrue(halo.shows(""))
        }

    @Test
    fun theApplicationRelaysNotificationsOnlyWhileTheSettingIsOn() =
        runTest {
            val app = context as GoModeApplication
            val settings = app.settingsRepository
            settings.settings.first { it.loadState == SettingsLoadState.Ready }
            connectGlasses()
            app.attachGlasses(owner)
            app.phoneNotifications.connect(emptySet(), emptyList(), {}) { "Chat" }
            runCurrent()
            val halo = halo()
            app.phoneNotifications.post(chatNotification(1, "Ana", "On")) { "Chat" }
            runCurrent()
            assertTrue(halo.shows("• Chat · Ana\nOn"))

            settings.updateShowNotificationsOnGlasses(false)
            settings.settings.first { !it.showNotificationsOnGlasses }
            runCurrent()
            assertTrue(halo.shows(""))
            app.phoneNotifications.post(chatNotification(2, "Bo", "Off")) { "Chat" }
            advanceTimeBy(GLASSES_NOTIFICATION_MS)
            runCurrent()
            assertFalse(halo.everShowed("• Chat · Bo\nOff"))
        }

    @Test
    fun glassesThatDrawImagesShowTheAppsIconInWhiteBesideTheHeadingAndTheTextBelow() =
        runRelayTest(notifications = captured.notifications, device = G2, revision = FACECLAW) {
            val before = firmware.presented.size
            post(1, "Ana", "Lunch at noon?") { setSmallIcon(Icon.createWithBitmap(square(Color.RED))) }
            val frame = firmware.presented.last()
            assertTrue(firmware.presented.size > before)
            assertEquals(emptyList<FakeG2Text>(), frame.texts)
            // The red icon draws white, a 56 px square inside the 24 px margin.
            assertEquals(G2Panel.GREY_LEVELS - 1, frame.level(52, 52))
            assertEquals(0, frame.level(10, 52))
            assertTrue("heading beside the icon", frame.lit(100..600, 24..80))
            assertTrue("text below", frame.lit(24..600, 100..160))
            assertFalse("nothing further down", frame.lit(0..639, 200..479))

            // A quiet update with the same text and icon pixels draws nothing new.
            val drawn = firmware.presented.size
            post(1, "Ana", "Lunch at noon?") {
                setSmallIcon(Icon.createWithBitmap(square(Color.RED)))
                setOnlyAlertOnce(true)
            }
            assertEquals(drawn, firmware.presented.size)
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            assertFalse(firmware.presented.last().lit(0..639, 0..479))
        }

    @Test
    fun textOnlyGlassesShowABulletInPlaceOfTheIconAndOneLineOfText() =
        runRelayTest(notifications = captured.notifications, device = G2) {
            post(1, "Ana", "Hello  there\nfriend") { setSmallIcon(Icon.createWithBitmap(square(Color.WHITE))) }
            // Runs of whitespace, newlines included, show as one space.
            assertEquals("• Chat · Ana\nHello there friend", firmware.shownText())
        }

    @Test
    fun anIconThatDoesNotLoadShowsTheBulletTextOnGlassesThatDrawImages() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            // The Chat app is not installed, so its resources do not load.
            post(1, "Ana", "Hello") { setSmallIcon(Icon.createWithResource(CHAT, MISSING_RESOURCE)) }
            assertTrue(halo.shows("• Chat · Ana\nHello"))
        }

    @Test
    fun aLongNotificationKeepsItsStartCutAfterAWord() {
        val fit = MaxCharsFit(24)
        assertEquals(
            "• Chat · Ana\nLunch at…",
            glassesNotificationText("Chat · Ana", "Lunch at noon tomorrow please", fit),
        )
        assertEquals("• Chat · Ana\nLunch", glassesNotificationText("Chat · Ana", "Lunch", fit))
    }

    @Test
    fun aNotificationImageOnHaloStaysInsideTheSquareInItsCircle() {
        val image =
            notificationImage(
                "Messages · Ana Maria Rodrigues",
                "Lunch at noon? I booked the place on 5th, the one with the patio. ".repeat(4),
                square(Color.WHITE),
                HALO_DISPLAY,
            )
        val side = HALO_DISPLAY.width / sqrt(2.0)
        val inside = ((HALO_DISPLAY.width - side) / 2).toInt()..((HALO_DISPLAY.width + side) / 2).toInt()
        val lit =
            (0 until image.height).flatMap { y ->
                (0 until image.width).filter { x -> image.getPixel(x, y) != Color.BLACK }.map { x -> x to y }
            }
        assertTrue("the image draws something", lit.isNotEmpty())
        assertEquals(emptyList<Pair<Int, Int>>(), lit.filterNot { (x, y) -> x in inside && y in inside })
    }

    // Connects [device], fake glasses on G2 firmware [revision], lets its greeting end, and runs the relay
    // over [initial] and then [store]'s posts.
    private fun runRelayTest(
        vararg initial: PhoneNotification,
        notifications: StateFlow<List<PhoneNotification>> = store,
        device: GlassesDevice = HALO,
        revision: String? = null,
        body: suspend TestScope.() -> Unit,
    ) = runTest {
        firmware.revision = revision
        store.value = initial.toList()
        captured.connect(emptySet(), emptyList(), {}) { "Chat" }
        connectGlasses(device)
        backgroundScope.launch { owner.trackVoice(voice.map(::readyWhile)) }
        backgroundScope.launch { showPhoneNotifications(context, notifications, enabled, owner) }
        runCurrent()
        body()
    }

    // Connects fake [device] glasses through a new owner and lets its greeting end.
    private suspend fun TestScope.connectGlasses(device: GlassesDevice = HALO) {
        owner =
            GlassesOwner(
                backgroundScope,
                context,
                SettingsRepository(MemoryPreferences(), backgroundScope),
                transport,
                fakeG2Scanner(G2.pair),
                firmware.connector,
                VoiceIssues(),
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
        owner.start()
        owner.connect(device)
        owner.state.first { it.link is GlassesLink.Connected }
        advanceTimeBy(GREETING_LIMIT_MS)
        runCurrent()
    }

    private fun halo(): FakeHalo = transport.halos.single()

    private fun FakeHalo.shows(text: String): Boolean = lastSent(haloTextMessages(text))

    // Whether the Halo was told to show [text] at or after its message [from].
    private fun FakeHalo.everShowed(
        text: String,
        from: Int = 0,
    ): Boolean {
        val packed = haloTextMessages(text).map { (code, message) -> code to message.pack() }
        return messages.drop(from).windowed(packed.size).any { sent ->
            sent.zip(packed).all { (actual, wanted) ->
                actual.first == wanted.first && actual.second.contentEquals(wanted.second)
            }
        }
    }

    // An opaque [color] square, as an app's status-bar icon bitmap.
    private fun square(color: Int): Bitmap = createBitmap(ICON_PX, ICON_PX).apply { eraseColor(color) }

    // Whether any pixel in [xs] by [ys] is lit.
    private fun FakeG2Frame.lit(
        xs: IntRange,
        ys: IntRange,
    ): Boolean = ys.any { y -> xs.any { x -> level(x, y) > 0 } }

    // The Chat app's notification [id] as Android hands it to the listener, posted now.
    private fun chatNotification(
        id: Int,
        title: String,
        text: String,
        configure: Notification.Builder.() -> Unit = {},
    ) = statusBarNotification(CHAT, id, started + 60_000 + ++posts) {
        setContentTitle(title)
        setContentText(text)
        configure()
    }

    // Posts notification [id] of the Chat app to [captured], as Android delivers it to the listener.
    private fun TestScope.post(
        id: Int,
        title: String,
        text: String,
        build: Notification.Builder.() -> Unit = {},
    ) {
        captured.post(chatNotification(id, title, text, build)) { "Chat" }
        runCurrent()
    }

    // Posts a new notification of the Chat app, newest first as the store keeps them.
    private fun TestScope.post(
        key: String,
        title: String,
        text: String,
    ) {
        val posted =
            PhoneNotification(
                key,
                CHAT,
                key,
                "Chat",
                title,
                text,
                started + 60_000 + ++posts,
                alerts = true,
                clearable = true,
                live = false,
                messages = emptyList(),
                icon = null,
            )
        store.value = listOf(posted) + store.value.filter { it.key != key }
        runCurrent()
    }
}

// One screen shows text of at most [chars] characters.
private class MaxCharsFit(
    private val chars: Int,
) : ScreenFit {
    override fun fits(text: String) = text.length <= chars

    override fun lines(text: String) = text.chunked(chars)
}
