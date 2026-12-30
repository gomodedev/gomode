// Talk in a fake Even G2 link's notification, tapped in the shade, starts voice with Go Mode finished or in Settings.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.app.NotificationManager
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.fakeG2Scanner
import com.fghbuild.gomode.GOMODE_LOAD_TIMEOUT_MS
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.R
import com.fghbuild.gomode.SystemUiRule
import com.fghbuild.gomode.awaitFreshObject
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.english
import com.fghbuild.gomode.goModeSettingsDataStore
import com.fghbuild.gomode.hasFreshObject
import com.fghbuild.gomode.notifications.ShellNotifications
import com.fghbuild.gomode.voice.ServerVoiceSwitchTest
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockWebServer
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

class GlassesTalkTest {
    @get:Rule(order = 0)
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.RECORD_AUDIO,
        )

    @get:Rule(order = 1)
    internal val systemUi = SystemUiRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context get() = instrumentation.targetContext
    private val application get() = context.applicationContext as GoModeApplication

    @Test
    fun theNotificationsTalkStartsVoiceAfterTheActivityFinished() =
        withGoModeLinked { scenario, fixture ->
            scenario.close()
            waitFor("Go Mode finishes") { resumedActivities().isEmpty() }
            check(fixture.sessions.isEmpty()) { "Voice started before Talk" }
            tapTalk()
            waitFor("a voice session starts", GOMODE_LOAD_TIMEOUT_MS) { fixture.sessions.isNotEmpty() }
        }

    @Test
    fun theNotificationsTalkClosesSettingsAndStartsVoice() =
        withGoModeLinked { _, fixture ->
            tap(By.desc(english(R.string.label_settings)), "Go Mode shows no Settings button")
            val settings = By.res("gomode-settings")
            waitFor("Settings opens") { device.hasFreshObject(instrumentation.uiAutomation, settings) }
            check(fixture.sessions.isEmpty()) { "Voice started before Talk" }
            tapTalk()
            waitFor("a voice session starts", GOMODE_LOAD_TIMEOUT_MS) { fixture.sessions.isNotEmpty() }
            waitFor("Settings closes") { !device.hasFreshObject(instrumentation.uiAutomation, settings) }
        }

    // Links fake glasses while Go Mode shows, which starts the link's service, then runs [body].
    private fun withGoModeLinked(
        body: (ActivityScenario<MainActivity>, ServerVoiceSwitchTest.HostedVoiceFixture) -> Unit,
    ) {
        runBlocking {
            context.goModeSettingsDataStore.edit { it.clear() }
            val fixture = ServerVoiceSwitchTest.HostedVoiceFixture(bearer = false)
            val server = MockWebServer().apply { dispatcher = fixture }
            server.start()
            val repository = application.settingsRepository
            repository.addService("Local stack", server.url("/").toString())
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(mode = VoiceSetupMode.FOLLOW_GATEWAY))
            }
            repository.settings.first { it.activeServiceURL.isNotBlank() && !it.voiceSetup.deviceSpeech }
            val firmware = FakeG2Firmware()
            val scope = MainScope()
            lateinit var owner: GlassesOwner
            instrumentation.runOnMainSync {
                owner =
                    GlassesOwner(
                        scope,
                        context,
                        repository,
                        FakeHaloTransport(context),
                        fakeG2Scanner(),
                        firmware.connector,
                        application.voiceIssues,
                    )
                scope.launch { holdProcessWhileLinked(context, owner) }
                owner.start()
            }
            try {
                // Not closed here: ActivityScenario tracks its Activity by intent, which Talk replaces, so its
                // close would time out. The finally block finishes the Activity instead.
                val scenario = ActivityScenario.launch(MainActivity::class.java)
                instrumentation.runOnMainSync { owner.connect(GlassesDevice.EvenG2(PAIR)) }
                withTimeout(TIMEOUT_MS) { owner.state.first { it.link is GlassesLink.Connected } }
                body(scenario, fixture)
            } finally {
                val shown = resumedActivities()
                instrumentation.runOnMainSync {
                    shown.forEach { it.finish() }
                    scope.cancel()
                }
                context.getSystemService(NotificationManager::class.java).cancelAll()
                ShellNotifications.cancelAll()
                context.goModeSettingsDataStore.edit { it.clear() }
                fixture.close()
                server.shutdown()
            }
        }
    }

    private fun tapTalk() {
        // The shade expands only its first notification, and a collapsed one hides its actions. Another
        // app's notification sorts above the silent glasses one, which thus always starts collapsed.
        ShellNotifications.post("Other", "Unrelated")
        device.executeShellCommand("cmd statusbar expand-notifications")
        tap(
            By.res("android", "expand_button").hasAncestor(
                By.res("com.android.systemui", "expandableNotificationRow").hasDescendant(By.text("Even G2")),
            ),
            "The shade shows no collapsed glasses notification",
        )
        tap(By.text(english(R.string.glasses_talk)), "The glasses notification offers no Talk")
    }

    // The shade animates as it opens and as a row expands, so find the target again once it settles.
    private fun tap(
        target: BySelector,
        missing: String,
    ) {
        requireNotNull(device.awaitFreshObject(instrumentation.uiAutomation, target, TIMEOUT_MS)) { missing }
        device.waitForIdle()
        requireNotNull(device.awaitFreshObject(instrumentation.uiAutomation, target, TIMEOUT_MS)) { missing }.click()
    }

    private fun resumedActivities(): List<MainActivity> {
        var activities = emptyList<MainActivity>()
        instrumentation.runOnMainSync {
            activities =
                ActivityLifecycleMonitorRegistry
                    .getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>()
        }
        return activities
    }

    private fun waitFor(
        what: String,
        timeoutMs: Long = TIMEOUT_MS,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting until $what" }
            Thread.sleep(POLL_MS)
        }
    }
}
