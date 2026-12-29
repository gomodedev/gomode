// A fake Even G2 link outlives its Activity with a foreground service whose notification's Disconnect action ends it.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.fakeG2Scanner
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.english
import com.fghbuild.gomode.notifications.NotificationId
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

// Documentation-range addresses; the fake firmware answers for them.
private val PAIR =
    G2Pair(
        "S200GCBD005308",
        G2Arm(G2Side.LEFT, "00:00:5E:00:53:08", "Even G2_7_L_005308"),
        G2Arm(G2Side.RIGHT, "00:00:5E:00:53:09", "Even G2_7_R_005309"),
    )
private const val TIMEOUT_MS = 30_000L
private const val POLL_MS = 100L

class BackgroundGlassesLinkTest {
    @get:Rule
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    @Test
    fun aLinkStaysConnectedInAForegroundServiceAfterItsActivityFinishesUntilTheNotificationDisconnectsIt() {
        val firmware = FakeG2Firmware()
        val scope = MainScope()
        lateinit var owner: GlassesOwner
        instrumentation.runOnMainSync {
            owner =
                GlassesOwner(
                    scope,
                    context,
                    SettingsRepository(MemoryPreferences()),
                    FakeHaloTransport(context),
                    fakeG2Scanner(),
                    firmware.connector,
                    VoiceIssues(),
                )
            scope.launch { holdProcessWhileLinked(context, owner) }
            owner.start()
        }
        try {
            // A connect while an Activity shows starts the service.
            ActivityScenario.launch(ComponentActivity::class.java).use {
                instrumentation.runOnMainSync { owner.connect(GlassesDevice.EvenG2(PAIR)) }
                waitFor("the link connects") { owner.state.value.link is GlassesLink.Connected }
            }

            // Instrumentation keeps the process important on its own, so the service's notification
            // shows that the service, not the test, holds it.
            val notice = linkNotification()
            assertTrue(notice.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
            assertEquals("Even G2", notice.extras.getString(Notification.EXTRA_TITLE))
            assertTrue(owner.state.value.link is GlassesLink.Connected)

            notice.actions
                .single { it.title == english(R.string.glasses_disconnect) }
                .actionIntent
                .send()
            waitFor("the link ends") { owner.state.value.link == GlassesLink.Disconnected }
            waitFor("the notification goes") {
                notifications.activeNotifications.none {
                    it.id ==
                        NotificationId.GLASSES
                }
            }
            // Disconnected is reported at once; the link closes the glasses after clearing their display.
            waitFor("the glasses close") { firmware.links.all { it.closed } }
        } finally {
            instrumentation.runOnMainSync { scope.cancel() }
        }
    }

    private fun linkNotification(): Notification {
        waitFor("the link notification shows") {
            notifications.activeNotifications.any {
                it.id ==
                    NotificationId.GLASSES
            }
        }
        return notifications.activeNotifications.single { it.id == NotificationId.GLASSES }.notification
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting until $what" }
            Thread.sleep(POLL_MS)
        }
    }
}
