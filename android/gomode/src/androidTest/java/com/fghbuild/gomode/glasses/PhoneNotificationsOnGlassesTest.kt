// Unblocked shell notifications show on fake Even G2 glasses while the setting is on, with a bullet or icon.
package com.fghbuild.gomode.glasses

import android.Manifest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Panel
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.FakeG2Frame
import com.fghbuild.eveng2.testing.fakeG2Scanner
import com.fghbuild.gomode.LocalEmulatorOnly
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.notifications.PhoneNotification
import com.fghbuild.gomode.notifications.ShellNotifications
import com.fghbuild.gomode.notifications.ShellNotifications.allowListener
import com.fghbuild.gomode.notifications.ShellNotifications.block
import com.fghbuild.gomode.notifications.ShellNotifications.cancelAll
import com.fghbuild.gomode.notifications.ShellNotifications.disallowListener
import com.fghbuild.gomode.notifications.ShellNotifications.post
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val PAIR =
    G2Pair(
        "7",
        G2Arm(G2Side.LEFT, "00:00:5E:00:53:0A", "Even G2_7_L_00530A"),
        G2Arm(G2Side.RIGHT, "00:00:5E:00:53:0B", "Even G2_7_R_00530B"),
    )
private const val TIMEOUT_MS = 30_000L
private const val POLL_MS = 50L
private const val SETTLE_MS = 2_000L

// The first revision that GlassesOwner drives as Faceclaw firmware, which draws images.
private const val FACECLAW = "Faceclaw/45"

// The square of the app icon in a notification image on the Even G2 panel.
private val ICON = 24..80

class PhoneNotificationsOnGlassesTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.BLUETOOTH_CONNECT)

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = ShellNotifications.app
    private val store = app.phoneNotifications

    @Before
    fun setUp() {
        cancelAll()
        block(false)
        setting(true)
        allowListener()
    }

    @After
    fun tearDown() {
        disallowListener()
        cancelAll()
        block(false)
        setting(true)
    }

    @Test
    fun stockFirmwareShowsAPostedNotificationAfterABulletAndNoneWithTheSettingOff() =
        runBlocking {
            val firmware = FakeG2Firmware()
            val scope = MainScope()
            try {
                relayTo(firmware, scope)

                post("Ana", "Lunch")
                val appName = awaitCaptured("Ana").appName
                awaitShown(firmware) { it == "• $appName · Ana\nLunch" }

                // Turning the setting off takes it down, and nothing new shows.
                setting(false)
                awaitShown(firmware) { it == "" }
                post("Bo", "Hidden")
                awaitCaptured("Bo")
                // Nothing signals a notification the relay skipped; give it time to show one.
                delay(SETTLE_MS)
                assertEquals(0, firmware.requests.count { it.text?.contains("Hidden") == true })
            } finally {
                scope.cancel()
            }
        }

    @Test
    @LocalEmulatorOnly
    fun unblockingTheShellKeepsItsOlderNotificationsOff() =
        runBlocking {
            val firmware = FakeG2Firmware()
            val scope = MainScope()
            try {
                relayTo(firmware, scope)
                block(true)
                post("Ana", "Earlier")
                // Past the relay's window for new posts, the notification is old when unblocking adds it.
                delay(GLASSES_NOTIFICATION_RECENT_MS + SETTLE_MS)
                assertEquals(emptyList<PhoneNotification>(), store.notifications.value.filter { it.title == "Ana" })
                block(false)
                val appName = awaitCaptured("Ana").appName
                delay(SETTLE_MS)
                assertEquals(0, firmware.requests.count { it.text?.contains("Earlier") == true })

                post("Bo", "Now")
                awaitShown(firmware) { it == "• $appName · Bo\nNow" }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun faceclawFirmwareShowsAPostedNotificationWithItsAppsIcon() =
        runBlocking {
            val firmware = FakeG2Firmware().apply { revision = FACECLAW }
            val scope = MainScope()
            try {
                relayTo(firmware, scope)
                post("Ana", "Lunch")
                awaitCaptured("Ana")
                // One image, no stock-font text, whose icon draws white at the top left inside the margin,
                // where no greeting frame draws.
                val shown =
                    withTimeoutOrNull(TIMEOUT_MS) {
                        while (firmware.presented.lastOrNull()?.showsIcon() != true) delay(POLL_MS)
                        true
                    }
                assertEquals("Glasses show the icon", true, shown)
            } finally {
                scope.cancel()
            }
        }

    // Connects fake glasses on [firmware] through a new owner in [scope] and relays notifications to them.
    private suspend fun relayTo(
        firmware: FakeG2Firmware,
        scope: CoroutineScope,
    ) {
        val glasses =
            withContext(scope.coroutineContext) {
                GlassesOwner(
                    scope,
                    context,
                    SettingsRepository(MemoryPreferences()),
                    FakeHaloTransport(context),
                    fakeG2Scanner(),
                    firmware.connector,
                    VoiceIssues(),
                ).also { it.connect(GlassesDevice.EvenG2(PAIR)) }
            }
        withTimeout(TIMEOUT_MS) { glasses.state.first { it.link is GlassesLink.Connected } }
        scope.launch { app.relayPhoneNotifications(glasses) }
    }

    private fun FakeG2Frame.showsIcon(): Boolean =
        texts.isEmpty() && ICON.any { y -> ICON.any { x -> level(x, y) == G2Panel.GREY_LEVELS - 1 } }

    // Saves the app's glasses notification setting and waits until its settings say so.
    private fun setting(on: Boolean) =
        runBlocking {
            app.settingsRepository.updateShowNotificationsOnGlasses(on)
            app.settingsRepository.settings.first { it.showNotificationsOnGlasses == on }
        }

    private suspend fun awaitCaptured(title: String): PhoneNotification =
        withTimeout(TIMEOUT_MS) { store.notifications.first { list -> list.any { it.title == title } } }
            .first { it.title == title }

    private suspend fun awaitShown(
        firmware: FakeG2Firmware,
        matches: (String?) -> Boolean,
    ) {
        val shown =
            withTimeoutOrNull(TIMEOUT_MS) {
                while (!matches(firmware.shownText())) delay(POLL_MS)
                true
            }
        assertEquals("Glasses show ${firmware.shownText()}", true, shown)
    }
}
