// Tests phone notifications on fake Halo glasses: what shows, when, in which order, above what, and the setting.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.app.Application
import android.app.Notification
import android.bluetooth.BluetoothManager
import android.os.Process
import android.service.notification.StatusBarNotification
import com.fghbuild.eveng2.G2Scanner
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.notifications.PhoneNotification
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.testing.FakeHalo
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

private const val CHAT = "com.example.chat"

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
    private val captured = PhoneNotifications(context.packageName)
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
                "n1",
                "Chat",
                "Old",
                "Before",
                started - 60_000,
                alerts = true,
                clearable = true,
                messages = emptyList(),
            ),
        ) {
            val halo = halo()
            assertFalse(halo.shows("Chat · Old\nBefore"))

            post("ana", "Ana", "Lunch at noon?")
            assertTrue(halo.shows("Chat · Ana\nLunch at noon?"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS - 1)
            runCurrent()
            assertTrue(halo.shows("Chat · Ana\nLunch at noon?"))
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
                                "Chat · Message $it\nText $it",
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
            assertTrue(halo.shows("Chat · Ana\nFirst"))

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
            assertTrue(halo.shows("Chat · Ana\nFirst"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            assertTrue(halo.shows("Chat · Bo\nSecond"))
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
            assertFalse(halo.everShowed("Chat · Ana\nGone"))

            post("bo", "Bo", "Read elsewhere")
            assertTrue(halo.shows("Chat · Bo\nRead elsewhere"))
            store.value = emptyList()
            runCurrent()
            assertTrue(halo.shows(""))
        }

    @Test
    fun theSettingOffShowsNothingAndTakesTheShownNotificationDown() =
        runRelayTest {
            val halo = halo()
            post("ana", "Ana", "Shown")
            assertTrue(halo.shows("Chat · Ana\nShown"))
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
    fun progressUpdatesThatAlertOnceShowOnceAndANormalUpdateShowsAgain() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            post(1, "Download", "10%") { setOnlyAlertOnce(true) }
            assertTrue(halo.shows("Chat · Download\n10%"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            post(1, "Download", "50%") { setOnlyAlertOnce(true) }
            // An ongoing notification's update is quiet without the flag too.
            post(2, "Song", "First") { setOngoing(true) }
            assertTrue(halo.shows("Chat · Song\nFirst"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            post(2, "Song", "Second") { setOngoing(true) }
            advanceTimeBy(GLASSES_NOTIFICATION_MS)
            runCurrent()
            assertTrue(halo.shows(""))
            assertFalse(halo.everShowed("Chat · Download\n50%"))
            assertFalse(halo.everShowed("Chat · Song\nSecond"))

            post(3, "Ana", "Hello")
            advanceTimeBy(GLASSES_NOTIFICATION_MS + 1)
            runCurrent()
            post(3, "Ana", "Two new messages")
            assertTrue(halo.shows("Chat · Ana\nTwo new messages"))
        }

    @Test
    fun aFirstPostWhoseQuietUpdateArrivesBeforeTheRelayRunsStillShows() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            // The store's StateFlow conflates both posts into the quiet update.
            captured.post(statusBarNotification(1, "Route", "12 min") { setOngoing(true) }) { "Chat" }
            captured.post(statusBarNotification(1, "Route", "11 min") { setOngoing(true) }) { "Chat" }
            assertFalse(
                captured.notifications.value
                    .single()
                    .alerts,
            )
            runCurrent()
            assertTrue(halo.shows("Chat · Route\n11 min"))
        }

    @Test
    fun quietUpdatesWhileShownKeepItsTimeAndTheNextReplacesItWithoutAClear() =
        runRelayTest(notifications = captured.notifications) {
            val halo = halo()
            post(1, "Route", "12 min") { setOngoing(true) }
            post(2, "Ana", "Hello")
            val first = halo.messages.size - haloTextMessages("Chat · Route\n12 min").size
            assertTrue(halo.shows("Chat · Route\n12 min"))
            for (minutes in 11 downTo 10) {
                advanceTimeBy(2_000)
                post(1, "Route", "$minutes min") { setOngoing(true) }
                assertTrue(halo.shows("Chat · Route\n$minutes min"))
            }
            advanceTimeBy(GLASSES_NOTIFICATION_MS - 4_000 - 1)
            runCurrent()
            assertTrue(halo.shows("Chat · Route\n10 min"))
            advanceTimeBy(2)
            runCurrent()
            assertTrue(halo.shows("Chat · Ana\nHello"))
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
            assertTrue(halo.shows("Chat · Bo\nTwo, edited"))

            advanceTimeBy(GLASSES_NOTIFICATION_MS - 1_000)
            post(2, "Bo", "Two, again")
            assertTrue(halo.shows("Chat · Bo\nTwo, again"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS - 1)
            runCurrent()
            assertTrue(halo.shows("Chat · Bo\nTwo, again"))
            advanceTimeBy(2)
            runCurrent()
            assertTrue(halo.shows("Chat · Cy\nThree"))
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
            assertTrue(halo.shows("Chat · Ana\nHello"))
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
            assertFalse(halo.everShowed("Chat · Ana\nHello"))

            inspection.close()
            runCurrent()
            assertTrue(halo.shows("Chat · Ana\nHello"))
            advanceTimeBy(GLASSES_NOTIFICATION_MS - 1)
            runCurrent()
            assertTrue(halo.shows("Chat · Ana\nHello"))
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
            connectHalo()
            app.attachGlasses(owner)
            app.phoneNotifications.connect(setOf(CHAT), emptyList(), {}) { "Chat" }
            runCurrent()
            val halo = halo()
            app.phoneNotifications.post(statusBarNotification(1, "Ana", "On") {}) { "Chat" }
            runCurrent()
            assertTrue(halo.shows("Chat · Ana\nOn"))

            settings.updateShowNotificationsOnGlasses(false)
            settings.settings.first { !it.showNotificationsOnGlasses }
            runCurrent()
            assertTrue(halo.shows(""))
            app.phoneNotifications.post(statusBarNotification(2, "Bo", "Off") {}) { "Chat" }
            advanceTimeBy(GLASSES_NOTIFICATION_MS)
            runCurrent()
            assertFalse(halo.everShowed("Chat · Bo\nOff"))
        }

    @Test
    fun aLongNotificationKeepsItsStartCutAfterAWord() {
        val fit = MaxCharsFit(24)
        val notification =
            PhoneNotification(
                "k",
                "n1",
                "Chat",
                "Ana",
                "Lunch  at\nnoon tomorrow please",
                0,
                alerts = true,
                clearable = true,
                messages = emptyList(),
            )
        assertEquals("Chat · Ana\nLunch at…", glassesNotificationText(notification, fit))
        assertEquals("Chat · Ana\nLunch", glassesNotificationText(notification.copy(text = "Lunch"), fit))
    }

    // Connects a fake Halo, lets its greeting end, and runs the relay over [initial] and then [store]'s posts.
    private fun runRelayTest(
        vararg initial: PhoneNotification,
        notifications: StateFlow<List<PhoneNotification>> = store,
        body: suspend TestScope.() -> Unit,
    ) = runTest {
        store.value = initial.toList()
        captured.connect(setOf(CHAT), emptyList(), {}) { "Chat" }
        connectHalo()
        backgroundScope.launch { owner.trackVoice(voice) }
        backgroundScope.launch { showPhoneNotifications(notifications, enabled, owner) }
        runCurrent()
        body()
    }

    // Connects a fake Halo through a new owner and lets its greeting end.
    private suspend fun TestScope.connectHalo() {
        owner =
            GlassesOwner(
                backgroundScope,
                context,
                SettingsRepository(MemoryPreferences()),
                transport,
                G2Scanner(context),
                FakeG2Firmware().connector,
                VoiceIssues(),
            )
        owner.start()
        owner.connect(GlassesDevice.Halo("00:11:22:33:44:55"))
        owner.state.first { it.link is GlassesLink.Connected }
        advanceTimeBy(GREETING_LIMIT_MS)
        runCurrent()
    }

    private fun halo(): FakeHalo = transport.halos.single()

    // A notification of the Chat app as Android hands it to the listener, posted now.
    private fun statusBarNotification(
        id: Int,
        title: String,
        text: String,
        build: Notification.Builder.() -> Unit,
    ): StatusBarNotification {
        val notification =
            Notification
                .Builder(context, "channel")
                .setContentTitle(title)
                .setContentText(text)
                .apply(build)
                .build()
        // The system builds these; the only public constructor, deprecated with its score, is the test's way in.
        @Suppress("DEPRECATION")
        return StatusBarNotification(
            CHAT,
            CHAT,
            id,
            null,
            0,
            0,
            0,
            notification,
            Process.myUserHandle(),
            started + 60_000 + ++posts,
        )
    }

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

    // Posts notification [id] of the Chat app to [captured], as Android delivers it to the listener.
    private fun TestScope.post(
        id: Int,
        title: String,
        text: String,
        build: Notification.Builder.() -> Unit = {},
    ) {
        captured.post(statusBarNotification(id, title, text, build)) { "Chat" }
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
                key,
                "Chat",
                title,
                text,
                started + 60_000 + ++posts,
                alerts = true,
                clearable = true,
                messages = emptyList(),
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
