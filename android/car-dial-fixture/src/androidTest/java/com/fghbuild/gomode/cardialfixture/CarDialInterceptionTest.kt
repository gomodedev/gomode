// Exercises call redirection through Telecom with a separate app process and controlled phone account.
package com.fghbuild.gomode.cardialfixture

import android.Manifest
import android.app.KeyguardManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.junit.runners.model.Statement
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class CarDialInterceptionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val component = ComponentName(context, FixtureConnectionService::class.java)
    private val account = PhoneAccountHandle(component, "controlled-managed-call")
    private val selfManagedAccount = PhoneAccountHandle(component, "controlled-self-managed-call")
    private var previousRoleHolders = emptyList<String>()
    private var originalSettings: String? = null
    private var originalComponentState = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
    private var originalProbeState = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
    private var hadMicrophonePermission = false
    private var previousCall = ""
    private var snapshotCaptured = false
    private var nativeOnboarding = false
    private var currentTestName = "unknown"

    // Device changes that a test still has to undo, oldest first; guarded by itself.
    private val restorations = mutableListOf<() -> Unit>()

    // Outside fixture setup/teardown: refused devices cannot reach either
    // setup mutations or teardown with snapshots that were never initialized.
    @get:Rule(order = 0)
    val deviceRule: TestRule =
        CarDialFixtureDeviceRule(::shell) {
            context.getSystemService(KeyguardManager::class.java).isDeviceSecure
        }

    @get:Rule(order = 1)
    val recognitionPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    // Order 2 wraps order 3 so failure diagnostics capture the live UI before tearDown kills the app.
    @get:Rule(order = 2)
    val fixtureLifecycleRule: TestRule =
        TestRule { base, description ->
            object : Statement() {
                override fun evaluate() {
                    currentTestName = description.methodName
                    val failures = mutableListOf<Throwable>()
                    try {
                        setUp()
                        base.evaluate()
                    } catch (failure: Throwable) {
                        failures += failure
                    } finally {
                        try {
                            tearDown()
                        } catch (cleanup: Throwable) {
                            failures += cleanup
                        }
                    }
                    MultipleFailureException.assertEmpty(failures)
                }
            }
        }

    @get:Rule(order = 3)
    val failureDiagnosticsRule: TestRule =
        object : TestWatcher() {
            override fun failed(
                e: Throwable,
                description: Description,
            ) {
                captureFailureDiagnostics("${description.testClass.simpleName}_${description.methodName}")
            }
        }

    private fun setUp() {
        previousRoleHolders =
            shell("cmd role get-role-holders ${RoleManager.ROLE_CALL_REDIRECTION}")
                .lines()
                .map(String::trim)
                .filter(String::isNotBlank)
        originalComponentState =
            context.packageManager.getComponentEnabledSetting(
                ComponentName(APP, "$APP.voice.CarDialRedirectionService"),
            )
        originalProbeState =
            context.packageManager.getComponentEnabledSetting(
                ComponentName(APP, "$APP.voice.CarDialLaunchProbeService"),
            )
        hadMicrophonePermission =
            context.packageManager.checkPermission(Manifest.permission.RECORD_AUDIO, APP) ==
            PackageManager.PERMISSION_GRANTED
        originalSettings = shell("run-as $APP sh -c 'test ! -f $SETTINGS || base64 $SETTINGS'").ifBlank { null }
        snapshotCaptured = true
        warmDefaultDialer()
        // Settings preparation owns the initial process reclamation as well.
        writeSettings(includeServer = true)
        // Pure routing tests must not accidentally launch voice if an earlier test/run granted mic.
        shell("pm revoke $APP ${Manifest.permission.RECORD_AUDIO}")
        shell("pm grant ${context.packageName} ${Manifest.permission.CALL_PHONE}")
        telecom.registerPhoneAccount(
            PhoneAccount
                .builder(account, "Controlled managed calls")
                .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
                .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_TEL))
                .build(),
        )
        // CAPABILITY_SELF_MANAGED is deprecated in API 37 in favor of transactional calls,
        // but this fixture verifies that a ConnectionService self-managed call bypasses redirection.
        @Suppress("DEPRECATION")
        val selfManagedCapability = PhoneAccount.CAPABILITY_SELF_MANAGED
        telecom.registerPhoneAccount(
            PhoneAccount
                .builder(selfManagedAccount, "Controlled self-managed calls")
                .setCapabilities(selfManagedCapability)
                .setSupportedUriSchemes(listOf("gomode"))
                .build(),
        )
        shell("cmd telecom set-phone-account-enabled ${component.flattenToString()} ${account.id} 0")
        shell("run-as $APP pm enable $REDIRECTION")
        shell("cmd role add-role-holder ${RoleManager.ROLE_CALL_REDIRECTION} $APP")
        assertEquals(APP, shell("cmd role get-role-holders ${RoleManager.ROLE_CALL_REDIRECTION}").trim())
    }

    private fun tearDown() {
        if (!snapshotCaptured) return
        val pending = synchronized(restorations) { restorations.reversed() }
        val failures = pending.mapNotNull { runCatching { restoreOnce(it) }.exceptionOrNull() }
        MultipleFailureException.assertEmpty(
            failures + listOfNotNull(runCatching(::restoreFixture).exceptionOrNull()),
        )
    }

    private fun restoreFixture() {
        if (hasFresh(By.text("Set as default"))) device.pressBack()
        shell("cmd role remove-role-holder ${RoleManager.ROLE_CALL_REDIRECTION} $APP")
        // Observe owner cancellation before restoring a previous role/component selection.
        // Debug probe Activities do not own Telecom calls; stop their owned service by UID.
        shell("run-as $APP am stopservice --user 0 -n $APP/.voice.VoiceService")
        val releaseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (activeTelecomCalls().contains("self_mng") && System.nanoTime() < releaseDeadline) Thread.sleep(100)
        restoreComponentState(PROBE_REDIRECTION, originalProbeState)
        restoreComponentState(REDIRECTION, originalComponentState)
        previousRoleHolders.forEach {
            shell("cmd role add-role-holder ${RoleManager.ROLE_CALL_REDIRECTION} $it")
        }
        // UI-only setup tests leave MainActivity in Android's LAST_ACTIVITY state.
        // Routing/voice tests still prove ordinary cached-process reclamation below.
        if (nativeOnboarding) shell("am force-stop $APP")
        killApp()
        shell("pm ${if (hadMicrophonePermission) "grant" else "revoke"} $APP ${Manifest.permission.RECORD_AUDIO}")
        val saved = originalSettings
        if (saved == null) {
            shell("run-as $APP rm -f $SETTINGS")
        } else {
            restoreSettings(saved)
        }
        telecom.unregisterPhoneAccount(account)
        telecom.unregisterPhoneAccount(selfManagedAccount)
        FixtureConnectionService.connections.clear()
    }

    // Telecom binds the default dialer's InCallService when a dial is placed. A cold dialer
    // process took 2.4 s to bind on a CI emulator, after redirection had canceled the dial; the
    // Google Dialer then opened an in-call screen for that ended call and kept it above Go Mode.
    // Go Mode returns to the front then; the aLateDialerCallScreen tests cover that. The other tests keep
    // the ordinary order: a running dialer binds within tens of milliseconds, before redirection answers.
    private fun warmDefaultDialer() {
        val dialer = shell("cmd role get-role-holders ${RoleManager.ROLE_DIALER}").trim()
        if (dialer.isEmpty() || shell("pidof $dialer").isNotBlank()) return
        shell("am start -W -a android.intent.action.DIAL -p $dialer")
        device.pressHome()
        assertTrue("Default dialer $dialer did not start", shell("pidof $dialer").isNotBlank())
    }

    // Runs [block], then [restore]. A timed-out test leaves its thread, which can stay blocked in [block], and
    // runs tearDown on another one; tearDown then restores in its place.
    private fun restoringAfter(
        restore: () -> Unit,
        block: () -> Unit,
    ) {
        synchronized(restorations) { restorations += restore }
        val scenario = runCatching(block)
        val restoration = runCatching { restoreOnce(restore) }
        // Report both failures if cleanup fails after the scenario already failed.
        MultipleFailureException.assertEmpty(
            listOfNotNull(scenario.exceptionOrNull(), restoration.exceptionOrNull()),
        )
    }

    // Holds the lock while it restores, so that tearDown waits for a restoration that already runs.
    private fun restoreOnce(restore: () -> Unit) =
        synchronized(restorations) { if (restorations.remove(restore)) restore() }

    // Keeps the dialer's own call screen, which can turn the display on first, out of the way.
    private fun withoutDefaultDialer(block: () -> Unit) {
        val dialer = shell("cmd role get-role-holders ${RoleManager.ROLE_DIALER}").trim()
        restoringAfter({ shell("pm enable $dialer") }) {
            val disabled = shell("pm disable-user --user 0 $dialer")
            assertTrue(disabled, disabled.contains("disabled-user"))
            block()
        }
    }

    // Makes the dialer cold-start for the next dial, so that it opens its call screen after Go Mode's.
    private fun stopDefaultDialer() {
        val dialer = shell("cmd role get-role-holders ${RoleManager.ROLE_DIALER}").trim()
        shell("am force-stop $dialer")
        assertTrue("Default dialer $dialer still runs", shell("pidof $dialer").isBlank())
    }

    private fun restoreComponentState(
        name: String,
        state: Int,
    ) {
        val command =
            when (state) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> "enable"
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> "disable"
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> "disable-user"
                else -> "default-state"
            }
        shell("run-as $APP pm $command $name")
    }

    @Test
    @LocalEmulatorOnly
    fun genericDialUsesTheLatestActiveServer() {
        shell("pm grant $APP ${Manifest.permission.RECORD_AUDIO}")
        // CarDialRedirectionTest owns resolution order, including a server number's override,
        // which warmSettingsDialOpensTheResolvedServerWebView dials end to end. This proves a
        // non-default selection reaches the locked native surface.
        writeSettings(
            includeServer = true,
            includeSecondServer = true,
            activeID = SECOND_SERVER_ID,
            mode = "CLOUD",
            url = fixtureURL(),
        )
        assertTrue("Expected ordinary process death", shell("pidof $APP").isBlank())
        withSecureKeyguard {
            val before = fixtureStats()
            dial(GENERIC_NUMBER)
            awaitVoice("CLOUD", before)
            assertLockedNativeSurface()
            assertTrue(
                "Wrong dial target: expected Second fixture",
                hasFresh(By.res("car_dial_server").text("Second fixture")),
            )
            endNativeVoice()
            awaitVoiceClosed()
        }
    }

    @Test
    fun coldSecureKeyguardExchangesCloudOpusInBothDirections() {
        prepareVoice("CLOUD")
        withSecureKeyguard {
            val before = fixtureStats()
            dial(NUMBER)
            awaitVoice("CLOUD", before)
            assertLockedNativeSurface()
            assertNotNull(awaitFresh(By.textContains("Your service is ready.")))
            assertTrue(hasFresh(By.textContains("How is the service doing?")))
            assertNotNull(
                awaitFresh(
                    By.res(Pattern.compile("gomode-voice-audio-[0-9]+")),
                ),
            )
            assertTrue(device.takeScreenshot(File(context.getExternalFilesDir(null), "locked-call-transcript.png")))
            endNativeVoice()
            awaitVoiceClosed()
        }
    }

    @Test
    @LocalEmulatorOnly
    fun warmSettingsDialOpensTheResolvedServerWebView() {
        val firstURL = "${fixtureURL()}/?server=first"
        val secondURL = "${fixtureURL()}/?server=second"
        writeSettings(
            includeServer = true,
            includeSecondServer = true,
            activeID = SECOND_SERVER_ID,
            url = firstURL,
            secondURL = secondURL,
        )
        shell("pm grant $APP ${Manifest.permission.RECORD_AUDIO}")
        shell("am start -W -n $APP/.MainActivity")
        assertNotNull(awaitFresh(By.textStartsWith(secondURL), timeoutMs = 15_000))
        // CarDialRedirectionTest owns resolution order; these dials prove a non-default
        // selection and a server number's override reach the resolved WebView. Both dial
        // from the same warm shell, so the second also leaves a page another call opened.
        for ((number, expectedURL, targetID) in listOf(
            Triple(GENERIC_NUMBER, secondURL, SECOND_SERVER_ID),
            Triple(NUMBER, firstURL, FIRST_SERVER_ID),
        )) {
            requireNotNull(awaitFresh(By.desc("Settings"))).click()
            assertNotNull(awaitFresh(By.res("gomode-settings")))
            val before = fixtureStats()
            dial(number)
            awaitVoice("CLOUD", before)
            assertUnlockedShell()
            assertNotNull("Wrong service page", awaitFresh(By.textStartsWith(expectedURL), timeoutMs = 15_000))
            assertFalse(hasFresh(By.res("gomode-settings")))
            assertNotNull(awaitFresh(By.desc("End voice")))
            assertEquals(before.getInt("rtcSetups") + 1, fixtureStats().getInt("rtcSetups"))
            assertTrue(
                browserTool("warm-$number", "fixture_echo", targetID).getString("url").startsWith(expectedURL),
            )
            awaitFreshText("Tool count: 1")
            endNativeVoice()
            awaitVoiceClosed()
        }
    }

    @Test
    fun lockedFrontendPreparationMustFinishBeforeVoiceTransportStarts() {
        prepareVoice("CLOUD")
        frontendBlocked(true)
        val before = fixtureStats()
        try {
            withSecureKeyguard {
                dial(NUMBER)
                awaitFrontendWaiting(before)
                assertNoTransport(before)
                val waiting = startupTimingRecords().last { it.contains("event=stage_started stage=FRONTEND") }
                val attempt = waiting.substringAfter("attempt=").substringBefore(' ')
                assertTrue(waiting, waiting.contains("source=CAR") && waiting.contains("remaining_ms="))
                assertLockedNativeSurface()
                assertTrue(device.takeScreenshot(File(context.getExternalFilesDir(null), "frontend-locked-wait.png")))
                assertNoTransport(before)
                frontendBlocked(false)
                awaitVoice("CLOUD", before)
                assertEquals(1, nativeTransportStarts())
                assertEquals(before.getInt("rtcOffers") + 1, fixtureStats().getInt("rtcOffers"))
                assertEquals(before.getInt("textSetups"), fixtureStats().getInt("textSetups"))
                assertStartupOutcome(attempt, "CONNECTED")
                endNativeVoice()
                awaitVoiceClosed()
            }
        } finally {
            frontendBlocked(false)
        }
    }

    @Test
    @LocalEmulatorOnly
    fun hangingUpDuringFrontendPreparationIgnoresLateReadyAndRetainsTheWarmPage() {
        prepareVoice("CLOUD")
        frontendBlocked(true)
        val before = fixtureStats()
        try {
            withSecureKeyguard {
                dial(NUMBER)
                awaitFrontendWaiting(before)
                val waiting = startupTimingRecords().last { it.contains("event=stage_started stage=FRONTEND") }
                val attempt = waiting.substringAfter("attempt=").substringBefore(' ')
                endNativeVoice()
                awaitVoiceClosed()
                assertNoTransport(before)
                assertStartupOutcome(attempt, "CANCELED")
                frontendBlocked(false)
                awaitFrontendPublished(before)
                awaitVoiceClosed()
                assertNoTransport(before)
                val prepared = fixtureStats().getInt("frontendPreparations")
                dial(NUMBER)
                awaitVoice("CLOUD", before)
                assertEquals(1, nativeTransportStarts())
                assertEquals(before.getInt("rtcOffers") + 1, fixtureStats().getInt("rtcOffers"))
                assertEquals(prepared, fixtureStats().getInt("frontendPreparations"))
                assertTrue(browserTool("after-cancel", "fixture_echo").getInt("count") > 0)
                endNativeVoice()
                awaitVoiceClosed()
            }
        } finally {
            frontendBlocked(false)
        }
    }

    @Test
    @LocalEmulatorOnly
    fun lockedStartupShowsOnlyNativeCallControls() {
        prepareVoice("CLOUD")
        settingsBlocked(true)
        try {
            withSecureKeyguard {
                val before = fixtureStats()
                dial(NUMBER)
                awaitSettingsRequest(before)
                assertNotNull(awaitFresh(By.res("car_dial_status").text("Connecting voice…")))
                assertTrue(device.takeScreenshot(File(context.getExternalFilesDir(null), "locked-call-connecting.png")))
                assertLockedNativeSurface()
                endNativeVoice()
                awaitVoiceClosed()
            }
        } finally {
            settingsBlocked(false)
        }
    }

    @Test
    @LocalEmulatorOnly
    fun lockedFailureCanBeDismissedWithoutUnlocking() {
        writeSettings(includeServer = true, url = "http://localhost:1")
        shell("pm grant $APP ${Manifest.permission.RECORD_AUDIO}")
        withSecureKeyguard {
            dial(NUMBER)
            assertNotNull(
                awaitFresh(By.text("Service page unavailable."), timeoutMs = SETUP_TIMEOUT_S * 1_000),
            )
            assertLockedNativeSurface()
            assertTrue(device.takeScreenshot(File(context.getExternalFilesDir(null), "locked-call-failed.png")))
            awaitVoiceClosed()
            endNativeVoice()
            assertTrue(awaitFreshGone(By.res("car_dial_end")))
            assertSecureKeyguardShowing()
        }
    }

    @Test
    @LocalEmulatorOnly
    fun optedInLockedCallShowsTheOrdinaryServiceAndHidesItAfterHangup() {
        exerciseOptedInLockScreen(warm = false)
    }

    @Test
    @LocalEmulatorOnly
    fun optedInWarmCallKeepsTheOrdinaryServiceVisibleAcrossUnlockAndRelock() {
        exerciseOptedInLockScreen(warm = true)
    }

    private fun exerciseOptedInLockScreen(warm: Boolean) {
        writeSettings(includeServer = true, url = fixtureURL(), showServiceOnLockScreen = true)
        shell("pm grant $APP ${Manifest.permission.RECORD_AUDIO}")
        if (warm) {
            shell("am start -W -n $APP/.MainActivity")
            assertUnlockedShell()
        }
        withSecureKeyguard {
            val before = fixtureStats()
            dial(NUMBER)
            awaitVoice("CLOUD", before)
            assertUnlockedShell()
            assertSecureKeyguardShowing()
            // Settings/Glasses must not become a route to Android permission dialogs above keyguard.
            val settings = requireNotNull(awaitFresh(By.desc("Settings")))
            settings.click()
            device.waitForIdle()
            assertFalse(hasFresh(By.res("gomode-settings")))
            assertFalse(hasFresh(By.desc("Manage glasses")))
            assertUnlockedShell()
            val shown = browserTool("locked-normal-ui", "fixture_echo")
            assertTrue(shown.getBoolean("visible"))
            awaitFreshText("Tool count: 1")
            assertTrue(device.takeScreenshot(File(context.getExternalFilesDir(null), "locked-service-ui.png")))
            if (warm) {
                unlockFixtureKeyguard()
                assertUnlockedShell()
                requireNotNull(awaitFresh(By.desc("Settings"))).click()
                assertNotNull(awaitFresh(By.res("gomode-settings")))
                device.sleep()
                device.wakeUp()
                assertUnlockedShell()
                assertFalse(hasFresh(By.res("gomode-settings")))
                val relocked = browserTool("relocked-normal-ui", "fixture_state")
                assertTrue(relocked.getBoolean("visible"))
                assertEquals(shown.getString("document"), relocked.getString("document"))
            }
            endNativeVoice()
            awaitVoiceClosed()
            assertTrue(awaitFreshGone(By.text("Voice fixture server")))
            assertSecureKeyguardShowing()
        }
    }

    @Test
    @LocalEmulatorOnly
    fun aLateDialerCallScreenDoesNotCoverALockedCall() {
        prepareVoice("CLOUD")
        shell("am start -W -n $APP/.MainActivity")
        assertUnlockedShell()
        withSecureKeyguard {
            val before = fixtureStats()
            stopDefaultDialer()
            dial(NUMBER)
            awaitVoice("CLOUD", before)
            assertNotNull(awaitFresh(By.res("car_dial_end")))
            assertLockedNativeSurface()
            endNativeVoice()
            awaitVoiceClosed()
        }
    }

    // The dialer can also open its call screen after Go Mode's but before the display is on; both then stop
    // with the display off. The dialer did so in 1 of 26 runs, so a fixture screen takes its place here.
    @Test
    @LocalEmulatorOnly
    fun aCallScreenThatOpensBeforeTheDisplayTurnsOnDoesNotCoverTheCall() {
        prepareVoice("CLOUD")
        withoutDefaultDialer {
            withSecureKeyguard {
                val before = fixtureStats()
                dialUntilCallScreenResumes(NUMBER)
                context.startActivity(
                    Intent(context, FixtureActivity::class.java)
                        .putExtra(FixtureActivity.EXTRA_SHOW_WHEN_LOCKED, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
                )
                awaitVoice("CLOUD", before)
                assertNotNull(awaitFresh(By.res("car_dial_end")))
                assertLockedNativeSurface()
                endNativeVoice()
                awaitVoiceClosed()
            }
        }
    }

    // A display that the user turns off during a call must not come back on: Go Mode was in front, not covered.
    @Test
    @LocalEmulatorOnly
    fun turningTheDisplayOffDuringALockedCallKeepsItOff() {
        prepareVoice("CLOUD")
        withSecureKeyguard {
            val before = fixtureStats()
            dial(NUMBER)
            assertNotNull(awaitFresh(By.res("car_dial_end"), timeoutMs = SETUP_TIMEOUT_S * 1_000))
            val slept = shell("date +%s.%3N").trim()
            device.sleep()
            // Go Mode returns, if it does, before Android records the stop.
            awaitCallScreenStopped()
            val log = shell("logcat -d -T $slept -s GoModeCarDial:I")
            assertFalse(log, log.contains("returning to the front"))
            assertFalse("The call turned the display back on", device.isScreenOn)
            device.wakeUp()
            awaitVoice("CLOUD", before)
            assertLockedNativeSurface()
            endNativeVoice()
            awaitVoiceClosed()
        }
    }

    // Returns as soon as Go Mode's resumed call screen starts the call.
    private fun dialUntilCallScreenResumes(number: String) {
        val now = shell("date +%s.%3N").trim()
        val log =
            instrumentation.uiAutomation.executeShellCommand(
                "timeout $SETUP_TIMEOUT_S logcat -T $now -m 1 -e preparation: -s GoModeCarDial:I",
            )
        dial(number)
        val started = ParcelFileDescriptor.AutoCloseInputStream(log).bufferedReader().use { it.readText() }
        assertTrue("Go Mode did not start the call: $started", started.contains("Car voice preparation"))
    }

    @Test
    fun aLateDialerCallScreenDoesNotCoverAnUnlockedCall() {
        prepareVoice("CLOUD")
        shell("am start -W -n $APP/.MainActivity")
        assertUnlockedShell()
        val before = fixtureStats()
        stopDefaultDialer()
        dial(NUMBER)
        awaitVoice("CLOUD", before)
        assertUnlockedShell()
        endNativeVoice()
        awaitVoiceClosed()
    }

    @Test
    @LocalEmulatorOnly
    fun warmLockedDialHidesTheExistingHostedPageUntilUnlock() {
        prepareVoice("CLOUD")
        shell("am start -W -n $APP/.MainActivity")
        assertUnlockedShell()
        withSecureKeyguard {
            val before = fixtureStats()
            dial(NUMBER)
            awaitVoice("CLOUD", before)
            assertLockedNativeSurface()
            val hidden = browserTool("warm-locked", "fixture_echo")
            assertFalse(hidden.getBoolean("visible"))
            assertFalse(hasFresh(By.text("Voice fixture server")))
            unlockFixtureKeyguard()
            assertUnlockedShell()
            awaitFreshText("Tool count: 1")
            val visible = browserTool("warm-unlocked", "fixture_state")
            assertEquals(hidden.getString("document"), visible.getString("document"))
            assertTrue(visible.getBoolean("visible"))
            endNativeVoice()
            awaitVoiceClosed()
        }
    }

    @Test
    fun coldLockedBrowserToolMutationsSurviveUnlockAndActivityRecreation() {
        prepareVoice("CLOUD", "${fixtureURL()}/?server=locked")
        withSecureKeyguard {
            val before = fixtureStats()
            dial(NUMBER)
            awaitVoice("CLOUD", before)
            assertLockedNativeSurface()
            val first = browserTool("locked-first", "fixture_echo")
            assertEquals(1, first.getInt("count"))
            assertFalse(first.getBoolean("visible"))
            assertTrue(first.getBoolean("connected"))
            assertTrue(first.getString("url").contains("server=locked"))
            assertLockedNativeSurface()
            unlockFixtureKeyguard()
            assertUnlockedShell()
            awaitFreshText("Tool count: 1")
            device.setOrientationLeft()
            try {
                assertUnlockedShell()
                val second = browserTool("unlocked-second", "fixture_echo")
                assertEquals(first.getString("document"), second.getString("document"))
                assertEquals(2, second.getInt("count"))
                assertTrue(second.getBoolean("visible"))
                assertTrue(second.getBoolean("connected"))
                device.setOrientationNatural()
                assertUnlockedShell()
                awaitFreshText("Tool count: 2")
                assertEquals(before.getInt("rtcSetups") + 1, fixtureStats().getInt("rtcSetups"))
                device.sleep()
                device.wakeUp()
                assertTrue(awaitFreshGone(By.text("Voice fixture server")))
                val hidden = awaitPageVisibility("locked-state", visible = false)
                assertEquals(first.getString("document"), hidden.getString("document"))
                unlockFixtureKeyguard()
                assertUnlockedShell()
                val state = awaitPageVisibility("resumed-state", visible = true)
                assertEquals(first.getString("document"), state.getString("document"))
                assertEquals(2, state.getInt("count"))
                device.sleep()
                device.wakeUp()
                // Browser logout revokes the native call even while its UI is behind keyguard.
                sendBrowserTool("locked-logout", "fixture_logout")
                awaitVoiceClosed()
            } finally {
                device.unfreezeRotation()
            }
        }
    }

    @Test
    fun coldLockedDeviceSpeechDispatchesTheHostedBrowserTool() {
        prepareVoice("DEVICE")
        withFixtureSpeechRecognizer {
            withSecureKeyguard {
                val before = fixtureStats()
                val recognizerStarts = FixtureSpeechRecognitionService.startCount
                dial(NUMBER)
                awaitVoice("DEVICE", before)
                // The fixture recognizer never speaks, so connecting must send no model turn.
                val connected = fixtureStats()
                assertEquals(
                    "Connecting sent a model turn: $connected",
                    before.getInt("textTurns"),
                    connected.getInt("textTurns"),
                )
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (FixtureSpeechRecognitionService.startCount <= recognizerStarts && System.nanoTime() < deadline) {
                    Thread.sleep(50)
                }
                assertTrue(
                    "Android did not start the fixture recognizer",
                    FixtureSpeechRecognitionService.startCount > recognizerStarts,
                )
                assertLockedNativeSurface()
                val result = browserTool("locked-device", "fixture_echo")
                assertEquals(1, result.getInt("count"))
                assertFalse(result.getBoolean("visible"))
                assertTrue(result.getBoolean("connected"))
                endNativeVoice()
                awaitVoiceClosed()
            }
        }
    }

    private fun withFixtureSpeechRecognizer(block: () -> Unit) {
        // The owned image is API 37. Transaction 2 is its framework TestApi's
        // IRecognitionServiceManager.setTemporaryComponent(ComponentName):
        // main/core/java/android/speech/IRecognitionServiceManager.aidl
        check(Build.VERSION.SDK_INT == 37) { "The temporary speech fixture requires the API 37 test image" }
        val scenario =
            runCatching {
                val provider = "${context.packageName}.FixtureSpeechRecognitionService"
                val result = shell("service call speech_recognition 2 i32 1 s16 ${context.packageName} s16 $provider")
                assertTrue(result, result.contains("Parcel(NULL)"))
                block()
            }
        val restoration =
            runCatching {
                val result = shell("service call speech_recognition 2 i32 0")
                assertTrue(result, result.contains("Parcel(NULL)"))
            }
        // Android also expires this test override after 60 seconds if instrumentation dies.
        MultipleFailureException.assertEmpty(listOfNotNull(scenario.exceptionOrNull(), restoration.exceptionOrNull()))
    }

    private fun sendBrowserTool(
        id: String,
        tool: String,
        serverID: String = FIRST_SERVER_ID,
    ) {
        fixtureRequest(
            "/fixture/tool",
            JSONObject()
                .apply {
                    put("id", id)
                    put("name", "dispatch_service_tool")
                    put(
                        "args",
                        JSONObject().apply {
                            put("server_id", serverID)
                            put("kind", "frontend")
                            put("tool", tool)
                            put("arguments", JSONObject())
                        },
                    )
                }.toString(),
        )
    }

    private fun browserTool(
        id: String,
        tool: String,
        serverID: String = FIRST_SERVER_ID,
    ): JSONObject {
        sendBrowserTool(id, tool, serverID)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val results = fixtureStats().optJSONArray("toolResults")
            for (index in 0 until (results?.length() ?: 0)) {
                val result = requireNotNull(results).getJSONObject(index)
                if (result.getString("id") == id) {
                    val value = result.getJSONObject("result")
                    assertFalse("Browser tool failed: $value", value.has("error"))
                    return value.getJSONObject("result")
                }
            }
            Thread.sleep(100)
        }
        throw AssertionError("No browser result for $id: ${fixtureStats()}")
    }

    // The page learns its visibility from Activity lifecycle callbacks, which can follow the window change.
    private fun awaitPageVisibility(
        id: String,
        visible: Boolean,
    ): JSONObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var probe = 0
        while (true) {
            val state = browserTool("$id-${probe++}", "fixture_state")
            if (state.getBoolean("visible") == visible) return state
            if (System.nanoTime() >= deadline) throw AssertionError("Page visibility did not become $visible: $state")
        }
    }

    @Test
    @LocalEmulatorOnly
    fun unlockedDialUsesMainShellThroughoutDelayedStartup() {
        prepareVoice("CLOUD")
        settingsBlocked(true)
        try {
            val before = fixtureStats()
            dial(NUMBER)
            awaitSettingsRequest(before)
            awaitMicrophoneForeground()
            awaitMainActivityResumed()
            assertFalse(hasFresh(By.res("car_dial_end")))
            settingsBlocked(false)
            awaitVoice("CLOUD", before)
            assertUnlockedShell()
            val first = browserTool("unlocked-start", "fixture_echo")
            assertEquals(1, first.getInt("count"))
            awaitFreshText("Tool count: 1")
            endNativeVoice()
            awaitVoiceClosed()
            // The first service is already visible on the next dial. Reuse that
            // document without detaching it into a second Activity's hierarchy.
            val warmBefore = fixtureStats()
            dial(NUMBER)
            awaitVoice("CLOUD", warmBefore)
            assertUnlockedShell()
            val second = browserTool("unlocked-warm", "fixture_echo")
            assertEquals(first.getString("document"), second.getString("document"))
            assertEquals(2, second.getInt("count"))
            awaitFreshText("Tool count: 2")
            endNativeVoice()
            awaitVoiceClosed()
        } finally {
            settingsBlocked(false)
        }
    }

    @Test
    fun coldUnlockedDialShowsHostedServerAndControlsTheSameCall() {
        prepareVoice("CLOUD")
        val before = fixtureStats()
        dial(NUMBER)
        awaitVoice("CLOUD", before)
        assertUnlockedShell()

        fun microphone(nextMode: String): androidx.test.uiautomator.UiObject2 {
            awaitFresh(By.desc("Microphone mode. Next: $nextMode"))?.let { return it }
            device.dumpWindowHierarchy(File(context.getExternalFilesDir(null), "microphone-mode.xml"))
            device.takeScreenshot(File(context.getExternalFilesDir(null), "microphone-mode.png"))
            throw AssertionError("Microphone control did not offer $nextMode")
        }
        for (nextMode in listOf("Mute once", "Muted", "Listening")) microphone(nextMode).click()
        microphone("Mute once")
        device.setOrientationLeft()
        try {
            assertUnlockedShell()
            assertNotNull(awaitFresh(By.desc("End voice")))
            assertEquals(before.getInt("rtcSetups") + 1, fixtureStats().getInt("rtcSetups"))
            endNativeVoice()
            awaitVoiceClosed()
            // Returning to normal controls must start a new manual call rather
            // than reconnecting a disposed car-owned controller.
            val manualBefore = fixtureStats()
            requireNotNull(awaitFresh(By.desc("Connect voice assistant"))).click()
            awaitVoice("CLOUD", manualBefore)
            assertEquals(before.getInt("rtcSetups") + 2, fixtureStats().getInt("rtcSetups"))
            endNativeVoice()
            awaitVoiceClosed()
        } finally {
            device.unfreezeRotation()
        }
    }

    // AndroidComposeViewAccessibilityDelegateCompat.isEnabled$ui() returns false under
    // UiAutomation when no AccessibilityService is enabled, so Compose skips
    // TYPE_WINDOW_CONTENT_CHANGED events and AccessibilityInteractionClient keeps serving
    // stale cached nodes (and WebView updates asynchronously). Clear the cache on every poll.
    // Returns the first of [selectors] found on a pass.
    private fun awaitFresh(
        vararg selectors: BySelector,
        timeoutMs: Long = 5_000,
    ): androidx.test.uiautomator.UiObject2? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        do {
            instrumentation.uiAutomation.clearCache()
            selectors.firstNotNullOfOrNull { device.findObject(it) }?.let { return it }
            Thread.sleep(50)
        } while (System.nanoTime() < deadline)
        return null
    }

    private fun awaitFreshGone(
        selector: BySelector,
        timeoutMs: Long = 5_000,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        do {
            instrumentation.uiAutomation.clearCache()
            if (!device.hasObject(selector)) return true
            Thread.sleep(50)
        } while (System.nanoTime() < deadline)
        return false
    }

    private fun hasFresh(selector: BySelector): Boolean {
        instrumentation.uiAutomation.clearCache()
        return device.hasObject(selector)
    }

    private fun findFresh(selector: BySelector): androidx.test.uiautomator.UiObject2? {
        instrumentation.uiAutomation.clearCache()
        return device.findObject(selector)
    }

    private fun captureFailureDiagnostics(label: String) {
        runCatching {
            val dir = File(context.getExternalFilesDir(null), "failure-diagnostics").apply { mkdirs() }
            val safe = label.replace(Regex("[^A-Za-z0-9._-]"), "_")
            instrumentation.uiAutomation.clearCache()
            device.dumpWindowHierarchy(File(dir, "$safe.xml"))
            device.takeScreenshot(File(dir, "$safe.png"))
        }.onFailure { error ->
            Log.w("CarDialTestDiagnostics", "Could not capture failure diagnostics for $label", error)
        }
    }

    private fun awaitFreshText(text: String) {
        assertNotNull("$text not shown; visible: ${visibleText()}", awaitFresh(By.text(text)))
    }

    // SystemUI can verify the PIN and finish its bouncer-to-gone transition yet
    // never run the keyguard exit animation, leaving the keyguard locked. Seen
    // on CI when a launcher relaunch's CLOSE transition overlapped the unlock.
    // Dismiss again then, entering the PIN only if SystemUI asks for it again.
    private fun unlockFixtureKeyguard() {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val pinEntry = By.res("com.android.systemui", "pinEntry")
        shell("wm dismiss-keyguard")
        assertNotNull("PIN entry did not appear", awaitFresh(pinEntry))
        for (attempt in 1..3) {
            if (attempt > 1) {
                Log.w("CarDialTestDiagnostics", "Keyguard still locked after PIN; dismissing again ($attempt)")
                shell("wm dismiss-keyguard")
            }
            if (awaitFresh(pinEntry, timeoutMs = 2_000) != null) {
                shell("input text $PROBE_PIN")
                shell("input keyevent 66")
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (keyguard.isKeyguardLocked && System.nanoTime() < deadline) Thread.sleep(50)
            if (!keyguard.isKeyguardLocked) return
        }
        throw AssertionError("PIN entry did not unlock keyguard")
    }

    private fun assertUnlockedShell() {
        if (awaitFresh(By.text("Voice fixture server"), timeoutMs = 15_000) == null) {
            throw AssertionError(
                "Hosted server not visible: ${shell("dumpsys window policy")} ${shell("dumpsys activity top")}",
            )
        }
        assertFalse(hasFresh(By.res("car_dial_end")))
        awaitMainActivityResumed()
    }

    // The redirection service starts MainActivity while the dialer's in-call
    // screen is still resuming, so Android may briefly resume the dialer first.
    private fun awaitMainActivityResumed() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var activities: String
        do {
            activities = shell("dumpsys activity activities")
            if (activities.lines().any { it.contains("topResumedActivity=") && it.contains("MainActivity") }) return
            Thread.sleep(50)
        } while (System.nanoTime() < deadline)
        throw AssertionError("MainActivity did not resume: $activities")
    }

    @Test
    @LocalEmulatorOnly
    fun backgroundedActivityStartsCloudModeAndDuplicateDialDoesNotStartAnotherSession() {
        prepareVoice("CLOUD")
        shell("am start -n $APP/.MainActivity")
        awaitFresh(By.pkg(APP))
        device.pressHome()
        assertTrue(shell("pidof $APP").isNotBlank())
        val before = fixtureStats()
        dial(NUMBER)
        awaitVoice("CLOUD", before)
        assertUnlockedShell()
        dial(NUMBER)
        awaitDuplicateDialResolved()
        // Telecom may retain the current call or yield it to the managed outgoing
        // attempt before redirection. Either outcome must keep at most the original session.
        if (fixtureStats().getInt("rtcActive") == 1) endNativeVoice()
        awaitVoiceClosed()
        // An accepted duplicate would log its own startup, even one that ended before its transport.
        val startups = startupTimingRecords().filter { it.contains("event=started ") }
        assertEquals(startups.toString(), 1, startups.size)
        assertEquals(before.getInt("rtcSetups") + 1, fixtureStats().getInt("rtcSetups"))
    }

    @Test
    @LocalEmulatorOnly
    fun replacementCallHangupDuringDelayedSetupPreventsLateSession() {
        prepareVoice("CLOUD")
        settingsBlocked(true)
        try {
            val before = fixtureStats()
            dial(NUMBER)
            awaitSettingsRequest(before)
            awaitMicrophoneForeground()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!activeTelecomCalls().contains("self_mng") && System.nanoTime() < deadline) {
                Thread.sleep(50)
            }
            assertTrue("Replacement call was not registered before setup", activeTelecomCalls().contains("self_mng"))
            endNativeVoice()
            awaitVoiceClosed()
            // Ending startup abandons its settings request, so no late response can start a session.
            awaitFixture("settings request abandoned") {
                it.getInt("settingsAbandoned") > before.getInt("settingsAbandoned")
            }
            settingsBlocked(false)
            val after = fixtureStats()
            assertEquals(before.getInt("rtcOffers"), after.getInt("rtcOffers"))
            assertEquals(before.getInt("textSetups"), after.getInt("textSetups"))
            assertFalse(shell("dumpsys activity services $APP").contains("isForeground=true"))
        } finally {
            settingsBlocked(false)
        }
    }

    @Test
    fun losingRoleDuringVoiceEndsMicrophoneAndTransport() {
        // Emulator SpeechRecognizer can end DEVICE mode with language-unavailable
        // before the role is revoked. Exercise this provider-independent owner gate
        // with stable cloud media; locked text startup has its own transport test.
        prepareVoice("CLOUD")
        val before = fixtureStats()
        dial(NUMBER)
        awaitVoice("CLOUD", before)
        shell("cmd role remove-role-holder ${RoleManager.ROLE_CALL_REDIRECTION} $APP")
        assertEquals("", shell("cmd role get-role-holders ${RoleManager.ROLE_CALL_REDIRECTION}").trim())
        awaitVoiceClosed()
    }

    @Test
    fun unavailableHostKeepsOriginalDialCanceledAndReleasesMicrophone() {
        prepareVoice("CLOUD", "http://localhost:1")
        val before = fixtureStats()
        dial(NUMBER)
        assertNotNull(
            "Native failure was not displayed",
            awaitFresh(By.text("Service page unavailable."), timeoutMs = SETUP_TIMEOUT_S * 1_000),
        )
        awaitVoiceClosed()
        assertTrue(FixtureConnectionService.connections.isEmpty())
        assertEquals(before.getInt("rtcOffers"), fixtureStats().getInt("rtcOffers"))
    }

    private fun prepareVoice(
        mode: String,
        url: String = fixtureURL(),
    ) {
        writeSettings(includeServer = true, mode = mode, url = url)
        shell("pm grant $APP ${Manifest.permission.RECORD_AUDIO}")
    }

    private fun fixtureURL(): String =
        requireNotNull(
            InstrumentationRegistry.getArguments().getString("baseUrl"),
        ) { "Run make android-e2e to supply the controlled gateway fixture" }

    private fun fixtureStats(): JSONObject = JSONObject(fixtureRequest("/fixture/stats"))

    // Holds the app's service discovery request so a test observes delayed startup exactly.
    private fun settingsBlocked(blocked: Boolean) {
        fixtureRequest("/fixture/config", """{"settingsBlocked":$blocked}""")
    }

    // The first wait after a dial, so it covers a cold start: Telecom allows the redirection 5 s, then
    // CAR_DIAL_REQUEST_MS allows the call screen 5 s more to resume. Only then does the app ask for
    // microphone foreground and, after that, for the settings; await the foreground after this.
    private fun awaitSettingsRequest(before: JSONObject) {
        awaitFixture("settings request held", timeoutS = SETUP_TIMEOUT_S) {
            it.getInt("settingsRequests") > before.getInt("settingsRequests")
        }
    }

    private fun awaitFixture(
        description: String,
        timeoutS: Long = 10,
        condition: (JSONObject) -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutS)
        while (System.nanoTime() < deadline) {
            if (condition(fixtureStats())) return
            Thread.sleep(50)
        }
        throw AssertionError("Fixture never observed $description: ${fixtureStats()}")
    }

    private fun frontendBlocked(blocked: Boolean) {
        fixtureRequest("/fixture/config", """{"frontendBlocked":$blocked}""")
    }

    private fun assertNoTransport(before: JSONObject) {
        assertEquals("Native voice.connect began before frontend preparation", 0, nativeTransportStarts())
        val current = fixtureStats()
        for (key in listOf("rtcOffers", "rtcSetups", "textSetups", "micFrames")) {
            assertEquals(
                "Transport began before frontend preparation: $current",
                before.getInt(key),
                current.getInt(key),
            )
        }
    }

    private fun nativeStartupDiagnostics(): String {
        val pid = shell("pidof $APP").trim().toIntOrNull() ?: return ""
        return shell("logcat --pid=$pid -d -s GoModeCarDial:I *:S")
    }

    private fun nativeTransportStarts(): Int =
        nativeStartupDiagnostics().lineSequence().count { it.contains("Starting prepared voice transport") }

    private fun startupTimingRecords(): List<String> {
        val pid = shell("pidof $APP").trim().toIntOrNull() ?: return emptyList()
        return shell("logcat --pid=$pid -d -s GoModeVoiceStartup:I *:S")
            .lineSequence()
            .filter { it.contains("source=CAR") }
            .toList()
    }

    private fun assertStartupOutcome(
        attempt: String,
        outcome: String,
    ) {
        val terminal =
            startupTimingRecords().filter {
                it.contains(
                    "attempt=$attempt ",
                ) &&
                    it.contains("event=finished")
            }
        assertEquals(terminal.toString(), 1, terminal.size)
        assertTrue(terminal.toString(), terminal.single().contains("outcome=$outcome "))
    }

    private fun awaitFrontendWaiting(before: JSONObject) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            val stats = fixtureStats()
            if (stats.getInt("frontendPreparations") > before.getInt("frontendPreparations") &&
                stats.getInt("mcpToolLists") > before.getInt("mcpToolLists") &&
                nativeStartupDiagnostics().contains("Car voice preparation: FRONTEND")
            ) {
                awaitMicrophoneForeground()
                assertNoTransport(before)
                return
            }
            Thread.sleep(50)
        }
        throw AssertionError("Frontend did not reach its controlled preparation barrier: ${fixtureStats()}")
    }

    private fun awaitFrontendPublished(before: JSONObject) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (fixtureStats().getInt("frontendPublished") > before.getInt("frontendPublished")) return
            Thread.sleep(50)
        }
        throw AssertionError("Frontend did not publish its released preparation: ${fixtureStats()}")
    }

    private fun fixtureRequest(
        path: String,
        body: String? = null,
    ): String {
        val connection = URI(fixtureURL() + path).toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            check(connection.responseCode == 200) { "Fixture HTTP ${connection.responseCode}" }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    // TODO: The DEVICE branch proves a live session from fixture counters (textSetups, textActive).
    // It used to require a model turn, which only the removed connect greeting produced; the
    // fixture recognizer never speaks. Both are gateway internals. Prefer user-visible evidence:
    // e.g. have FixtureSpeechRecognitionService return one utterance and assert its transcript and
    // reply appear in the voice panel, so the test covers a real exchange again.
    private fun awaitVoice(
        mode: String,
        before: JSONObject,
    ) {
        // Telecom routing, ICE and DTLS share the emulator with a loaded host, so
        // the setup budget is generous; the media evidence below has its own.
        val connectedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SETUP_TIMEOUT_S)
        while (!voiceConnected() && System.nanoTime() < connectedDeadline) {
            Thread.sleep(100)
        }
        if (!voiceConnected()) {
            throw AssertionError("${voiceFailureSummary()}\n${voiceFailureDiagnostics(before)}")
        }
        awaitMicrophoneForeground()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        var stats = fixtureStats()
        while (System.nanoTime() < deadline) {
            stats = fixtureStats()
            val complete =
                if (mode == "DEVICE") {
                    // Connecting sends no model turn; an active text session is the evidence.
                    stats.getInt("textSetups") == before.getInt("textSetups") + 1 && stats.getInt("textActive") == 1
                } else {
                    stats.getInt("rtcSetups") == before.getInt("rtcSetups") + 1 &&
                        stats.getInt("micFrames") >= before.getInt("micFrames") + 5 &&
                        stats.getInt("assistantPackets") >= before.getInt("assistantPackets") + 5 &&
                        stats.getInt("receiverReports") > before.getInt("receiverReports")
                }
            if (complete) {
                // DEVICE mode has no RTC uplink; its frame counter holds only earlier sessions.
                if (mode != "DEVICE") assertTwentyMillisecondMicFrames(stats)
                return
            }
            Thread.sleep(100)
        }
        throw AssertionError(
            "No real $mode media/turn evidence: before=$before after=$stats\n${voiceFailureDiagnostics(before)}",
        )
    }

    // The gateway's microphone clock and downlink budget assume 20ms uplink
    // frames, which libwebrtc takes from ptime rather than from a minimum packet
    // time. One 20ms frame decodes to 960 samples at the fixture's 48kHz rate.
    private fun assertTwentyMillisecondMicFrames(stats: JSONObject) {
        val counts = stats.optJSONObject("micFrameSamples") ?: JSONObject()
        val sizes = counts.keys().asSequence().associateWith { counts.getInt(it) }
        assertEquals(
            "microphone frame sizes at the 48kHz decode rate: $sizes",
            "960",
            sizes.maxByOrNull { it.value }?.key,
        )
    }

    // Reads a fresh tree; see awaitFresh. On CI the cached voice button kept the "Cancel" description
    // of the connecting phase for 50 s, beside a fresh "Listening…" that only a connected session shows.
    private fun voiceConnected(): Boolean =
        hasFresh(By.res("car_dial_status").text("Voice connected")) ||
            hasFresh(By.desc("End voice"))

    // Names the stage a voice start stopped at: the app's startup records and session
    // log, the fixture counters, and Telecom's record of the latest call.
    private fun voiceFailureDiagnostics(before: JSONObject): String {
        val log =
            shell(
                "logcat -d -s GoModeCarDial:V GoModeVoiceStartup:V GoModeVoiceSession:V " +
                    "GoModeDeviceVoice:V GoModeTelecom:V " +
                    // libwebrtc's network enumeration, socket binding and candidate gathering.
                    "android_network_monitor.cc:V basic_port_allocator.cc:V " +
                    "basic_packet_socket_factory.cc:V physical_socket_server.cc:V *:S",
            )
        val call = latestCallRecord(shell("dumpsys telecom")).take(4_000)
        instrumentation.uiAutomation.clearCache()
        val windows = ByteArrayOutputStream().also { device.dumpWindowHierarchy(it) }.toString()
        return "fixture before=$before\nfixture after=${fixtureStats()}\napp log:\n$log\nTelecom call:\n$call\n" +
            "windows:\n$windows"
    }

    private fun voiceStatusText(): String = findFresh(By.res("car_dial_status"))?.text ?: "no status"

    // Tells a missing Go Mode window apart from a session that did not connect, and names the app
    // process's last voice session record. Each test starts a fresh process, so its PID scopes the log.
    private fun voiceFailureSummary(): String {
        val pid = shell("pidof $APP").trim()
        val record =
            if (pid.isEmpty()) {
                "app process not running"
            } else {
                shell("logcat -d --pid=$pid -s GoModeVoiceSession:V GoModeDeviceVoice:V *:S")
                    .lineSequence()
                    .map { it.substringAfter(": ", "") }
                    .lastOrNull { it.isNotBlank() && !it.startsWith("ICE candidate") }
                    ?: "none"
            }
        val window = if (hasFresh(By.pkg(APP))) "status: ${voiceStatusText()}" else "Go Mode window not showing"
        return "Voice did not connect; $window; last voice record: $record"
    }

    private fun awaitMicrophoneForeground() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val services = shell("dumpsys activity services $APP")
            if (services.contains("isForeground=true") && services.contains("types=0x00000080")) return
            Thread.sleep(50)
        }
        throw AssertionError("Voice did not obtain microphone foreground ownership")
    }

    private fun endNativeVoice() {
        // Telecom can reject a duplicate before redirection and show an informational
        // dialog over the still-live native call surface. Dismiss only its OK button.
        findFresh(By.res("android", "button1").text("OK"))?.click()
        // The replacement call can register before the call screen or the shell's voice bar draws.
        val end = awaitFresh(By.res("car_dial_end"), By.desc("Cancel"), By.desc("End voice"))
        requireNotNull(end) { "Voice End control unavailable" }.click()
    }

    private fun awaitVoiceClosed() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val stats = fixtureStats()
            val foreground = shell("dumpsys activity services $APP").contains("isForeground=true")
            if (!foreground &&
                stats.getInt("textActive") == 0 &&
                stats.getInt("rtcActive") == 0 &&
                !activeTelecomCalls().contains("self_mng")
            ) {
                return
            }
            Thread.sleep(100)
        }
        throw AssertionError(
            "Voice ownership survived teardown: ${fixtureStats()} ${shell(
                "dumpsys activity services $APP",
            )} ${activeTelecomCalls()}",
        )
    }

    private fun activeTelecomCalls(): String = shell("dumpsys telecom").substringBefore("mCallAudioManager:")

    private fun awaitDuplicateDialResolved() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SETUP_TIMEOUT_S)
        while (System.nanoTime() < deadline) {
            val current = latestCallRecord(shell("dumpsys telecom"))
            if (callRecordID(current) != callRecordID(previousCall) &&
                current.contains("USER_CONFIRMATION") &&
                !current.contains("SET_DISCONNECTED")
            ) {
                // Android can ask whether to end the existing self-managed call before
                // even consulting redirection. Decline only that new pending managed dial.
                // The record can outlive its dialog while Telecom resolves the pending
                // attempt. Re-read the record rather than acting on that stale snapshot.
                findFresh(By.res("android", "button2"))?.click()
            }
            if (callRecordID(current) != callRecordID(previousCall) && current.contains("SET_DISCONNECTED")) {
                assertFalse("Duplicate dial created a phone connection", current.contains("START_CONNECTION"))
                assertTrue(FixtureConnectionService.connections.isEmpty())
                return
            }
            Thread.sleep(50)
        }
        throw AssertionError("Duplicate dial did not finish through Telecom")
    }

    private fun awaitCallScreenStopped() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        var activities: String
        do {
            activities = shell("dumpsys activity activities")
            val screen =
                activities.split("* Hist ").drop(1).firstOrNull { "$APP/.MainActivity" in it.lineSequence().first() }
            if (screen?.contains("state=STOPPED") == true) return
            Thread.sleep(50)
        } while (System.nanoTime() < deadline)
        throw AssertionError("The call screen did not stop: $activities")
    }

    private fun assertLockedNativeSurface() {
        val activities = shell("dumpsys activity activities")
        assertTrue(
            activities,
            activities.lines().any {
                it.contains("topResumedActivity=") &&
                    it.contains("MainActivity")
            },
        )
        // A previous MainActivity can remain as a stopped task record after process death.
        // It must not be the resumed surface or contain any live hosted views above keyguard.
        val top = shell("dumpsys activity top")
        assertFalse("Cold locked launch exposed hosted views", top.contains("android.webkit.WebView{"))
        assertSecureKeyguardShowing()
    }

    private fun assertSecureKeyguardShowing() {
        // API 37's KeyguardServiceDelegate dump states whether the keyguard shows, but no longer whether it is secure.
        val policy = shell("dumpsys window policy")
        assertTrue(policy, policy.contains("showing=true"))
        assertTrue("Keyguard is not secure", context.getSystemService(KeyguardManager::class.java).isDeviceSecure)
    }

    private fun withSecureKeyguard(block: () -> Unit) {
        val disabled = shell("locksettings get-disabled").trim()
        val lockDelay = shell("settings get secure lock_screen_lock_after_timeout").trim()
        check(lockDelay == "null" || lockDelay.toLongOrNull() != null) { "Unexpected keyguard lock delay: $lockDelay" }
        val restore = {
            shell("locksettings clear --old $PROBE_PIN")
            shell("locksettings set-disabled $disabled")
            shell(
                if (lockDelay == "null") {
                    "settings delete secure lock_screen_lock_after_timeout"
                } else {
                    "settings put secure lock_screen_lock_after_timeout $lockDelay"
                },
            )
            assertEquals(lockDelay, shell("settings get secure lock_screen_lock_after_timeout").trim())
            wakeAndDismissKeyguard()
        }
        restoringAfter(restore) {
            try {
                enterSecureKeyguard()
                block()
            } catch (failure: Throwable) {
                captureFailureDiagnostics("${currentTestName}_locked")
                throw failure
            }
        }
    }

    private fun enterSecureKeyguard() {
        val pin = shell("locksettings set-pin $PROBE_PIN")
        assertTrue(pin, pin.contains("set to"))
        shell("locksettings set-disabled false")
        // The fixture needs an immediately locked display, independent of
        // Android's configured delay between sleeping and locking it.
        val delay = shell("settings put secure lock_screen_lock_after_timeout 0")
        assertTrue(delay, delay.isBlank())
        device.sleep()
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while ((!keyguard.isDeviceSecure || !keyguard.isKeyguardLocked || device.isScreenOn) &&
            System.nanoTime() < deadline
        ) {
            Thread.sleep(50)
        }
        assertTrue(
            "Fixture did not enter secure keyguard",
            keyguard.isDeviceSecure && keyguard.isKeyguardLocked,
        )
        assertFalse("Fixture display did not sleep", device.isScreenOn)
    }

    @Test
    @LocalEmulatorOnly
    fun hangingUpPendingManagedDialStillLaunchesProbeWithoutCancellationCallback() {
        enableLaunchProbe()
        killApp()
        dial(NUMBER)
        awaitPendingRedirection()
        instrumentation.uiAutomation.adoptShellPermissionIdentity(Manifest.permission.ANSWER_PHONE_CALLS)
        try {
            // A real Telecom disconnect, as used by call controls, rather than a synthetic
            // app callback or Bluetooth broadcast. No phone-network connection is created.
            assertTrue("Original pending dial could not be hung up", endManagedCall())
        } finally {
            instrumentation.uiAutomation.dropShellPermissionIdentity()
        }
        // endCall() posts removal asynchronously onto Telecom's main handler before returning.
        val destroyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        var ended = latestCallRecord(shell("dumpsys telecom"))
        while (!ended.contains("DESTROYED") && System.nanoTime() < destroyDeadline) {
            Thread.sleep(20)
            ended = latestCallRecord(shell("dumpsys telecom"))
        }
        assertTrue(ended, ended.contains("DESTROYED") && !ended.contains("REDIRECTION_COMPLETED_USER"))
        // This assertion intentionally records the platform limitation, not desired product
        // behavior: microphone FGS starts AFTER the original call was already destroyed.
        awaitProbeForeground()
        assertTrue(FixtureConnectionService.connections.isEmpty())
    }

    // Android's deprecated managed-call endpoint is needed to reproduce a user hanging up
    // during redirection. Its replacement, InCallService, would make this fixture a dialer.
    @Suppress("DEPRECATION")
    private fun endManagedCall(): Boolean = telecom.endCall()

    private fun enableLaunchProbe() {
        shell("cmd role remove-role-holder ${RoleManager.ROLE_CALL_REDIRECTION} $APP")
        shell("run-as $APP pm disable $REDIRECTION")
        shell("run-as $APP pm enable $PROBE_REDIRECTION")
        shell("cmd role add-role-holder ${RoleManager.ROLE_CALL_REDIRECTION} $APP")
        assertEquals(APP, shell("cmd role get-role-holders ${RoleManager.ROLE_CALL_REDIRECTION}").trim())
        shell("pm grant $APP ${Manifest.permission.RECORD_AUDIO}")
    }

    private fun awaitPendingRedirection() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SETUP_TIMEOUT_S)
        while (System.nanoTime() < deadline) {
            val current = latestCallRecord(shell("dumpsys telecom"))
            if (callRecordID(current) != callRecordID(previousCall) && current.contains("REDIRECTION_SENT_USER")) return
            Thread.sleep(20)
        }
        throw AssertionError("Telecom did not request redirection")
    }

    private fun awaitProbeForeground() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val services = shell("dumpsys activity services $APP")
            if (services.contains("isForeground=true") && services.contains("types=0x00000080")) return
            Thread.sleep(50)
        }
        throw AssertionError("Probe did not obtain microphone foreground ownership")
    }

    @Test
    fun nativeSetupUsesRealMicrophoneAndRoleDialogsAndOffersReselectionAfterRoleLoss() {
        nativeOnboarding = true
        shell("cmd role remove-role-holder ${RoleManager.ROLE_CALL_REDIRECTION} $APP")
        shell("run-as $APP pm disable $REDIRECTION")
        shell("pm revoke $APP ${Manifest.permission.RECORD_AUDIO}")
        openNativeSettings()
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            context.packageManager.checkPermission(Manifest.permission.RECORD_AUDIO, APP),
        )
        // CarDialSettingTest owns the prerequisite states and disable/enable; this proves
        // Android's real permission dialog and role chooser, and live role-loss detection.
        clickNativeText("Allow microphone")
        allowMicrophoneInSystemDialog()
        clickNativeText("Enable dial-to-start")
        acceptRoleChooser()
        scrollToText("Dial-to-start is on.")
        assertEquals(APP, shell("cmd role get-role-holders ${RoleManager.ROLE_CALL_REDIRECTION}").trim())
        assertTrue(redirectionEnabled())
        shell("cmd role remove-role-holder ${RoleManager.ROLE_CALL_REDIRECTION} $APP")
        scrollToText("Select Go Mode again")
        assertTrue(shell("cmd role get-role-holders ${RoleManager.ROLE_CALL_REDIRECTION}").isBlank())
        clickNativeText("Select Go Mode again")
        acceptRoleChooser()
        scrollToText("Dial-to-start is on.")
        scrollToText("Go Mode: +1-867-555-0100")
        scrollToText("Create contacts")
    }

    private fun allowMicrophoneInSystemDialog() {
        val resourceID = Pattern.compile(".*:id/permission_allow_foreground_only_button")
        val button =
            device.wait(
                {
                    findNode { node ->
                        node.isEnabled && node.viewIdResourceName?.let { resourceID.matcher(it).matches() } == true
                    }
                },
                5_000,
            )
        requireNotNull(button) { "Android microphone permission dialog did not open" }
        // The accessibility node can be visible before the window is ready for coordinate taps.
        assertTrue(
            "Android microphone permission button rejected the click",
            button.performAction(AccessibilityNodeInfo.ACTION_CLICK),
        )
        assertTrue(
            "Android microphone permission dialog did not close",
            awaitFreshGone(By.res(resourceID)),
        )
        assertEquals(
            "Android did not grant microphone permission",
            PackageManager.PERMISSION_GRANTED,
            context.packageManager.checkPermission(Manifest.permission.RECORD_AUDIO, APP),
        )
        awaitMainActivityResumed()
    }

    private fun redirectionEnabled(): Boolean =
        context.packageManager.getComponentEnabledSetting(ComponentName(APP, "$APP.voice.CarDialRedirectionService")) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    private fun openNativeSettings() {
        device.wakeUp()
        shell("wm dismiss-keyguard")
        // Android owns role dialogs independently of the requesting app process.
        // Dismiss any dialog left by a failed test before starting a fresh Activity.
        device.pressBack()
        val launch = shell("am start -W -f 0x10008000 -n $APP/.MainActivity")
        assertTrue(launch, launch.contains("Status: ok"))
        // A configured but unavailable fixture host exposes the native recovery Settings action.
        val settings = awaitFresh(By.desc("Settings"))
        settings?.click()
        assertNotNull("Native settings did not open", awaitFresh(By.res("gomode-settings")))
    }

    // Compose reports only on-screen rows, so page the settings column through its accessibility
    // scroll actions, down until it reports no further page and then up, until the text shows. The
    // text may also await a state change, such as a role grant. A page scroll leaves every row it
    // reveals on screen, so the text can be returned as soon as it shows, mid-animation.
    private fun scrollToText(text: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        var action = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
        var previousLayout: String? = null
        while (findFresh(By.text(text))?.visibleBounds?.isEmpty != false) {
            if (System.nanoTime() > deadline) {
                throw AssertionError("Native control not shown: $text; visible: ${visibleText()}")
            }
            val settings = findNode { it.viewIdResourceName == "gomode-settings" }
            // An animated page scroll moves the rows between polls; the next page starts once they stop.
            val layout = settings?.let(::childBounds)
            if (settings != null && layout == previousLayout && !settings.performAction(action.id)) {
                action =
                    if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD) {
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD
                    } else {
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
                    }
            }
            previousLayout = layout
            Thread.sleep(50)
        }
    }

    private fun childBounds(node: AccessibilityNodeInfo): String =
        (0 until node.childCount).joinToString { index ->
            val bounds = Rect()
            node.getChild(index)?.getBoundsInScreen(bounds)
            bounds.toShortString()
        }

    private fun findNode(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (matches(node)) return node
            repeat(node.childCount) { index -> node.getChild(index)?.let { find(it)?.let { match -> return match } } }
            return null
        }
        instrumentation.uiAutomation.clearCache()
        return instrumentation.uiAutomation.rootInActiveWindow?.let(::find)
    }

    private fun visibleText(): String {
        val text = mutableListOf<String>()

        fun collect(node: AccessibilityNodeInfo) {
            node.text?.toString()?.let(text::add)
            repeat(node.childCount) { index -> node.getChild(index)?.let(::collect) }
        }
        instrumentation.uiAutomation.clearCache()
        instrumentation.uiAutomation.rootInActiveWindow?.let(::collect)
        return text.joinToString()
    }

    private fun clickNativeText(
        text: String,
        scroll: Boolean = true,
    ) {
        if (scroll) scrollToText(text)
        var button = requireNotNull(findNode { it.text?.toString() == text }) { visibleText() }
        while (!button.isClickable && button.parent != null) button = button.parent
        button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun acceptRoleChooser() {
        val dialog = awaitFresh(By.text("Set as default"))
        val rolePackage = requireNotNull(dialog) { "Android role chooser did not open" }.applicationPackage
        val select = awaitFresh(By.text("Go Mode").pkg(rolePackage))
        requireNotNull(select) { "Android role chooser did not list Go Mode" }.click()
        val accept = awaitFresh(By.text("Set as default").enabled(true))
        requireNotNull(accept) { "Android role chooser had no confirmation" }.click()
    }

    @Test
    fun presentationSeparatorsMatchButOtherNumbersRetainTheirAccountAndAddress() {
        // setUp reclaimed the process, so this also proves cancellation from a cold start.
        // Telecom's completed call log independently proves it, rather than a PID that may
        // disappear after the short-lived service replies.
        dial("+1 (867) 555-01.01")
        awaitCanceledCall()
        assertTrue(FixtureConnectionService.connections.isEmpty())
        // CarDialRedirectionTest owns which numbers match; one ordinary number and one
        // near miss prove Telecom keeps the original address and account.
        listOf("5550123", "${NUMBER}9").forEach { number ->
            dial(number)
            val request = FixtureConnectionService.connections.poll(5, TimeUnit.SECONDS)
            requireNotNull(request) { "Telecom did not pass through $number" }
            assertEquals(Uri.fromParts("tel", number, null), request.address)
            assertEquals(account, request.accountHandle)
        }
    }

    @Test
    @LocalEmulatorOnly
    fun androidRemovesPostDialDigitsBeforeRequestingRedirection() {
        // The platform supplies the network portion alone to CallRedirectionService.
        dial("$NUMBER;123")
        awaitCanceledCall()
        assertTrue(FixtureConnectionService.connections.isEmpty())
    }

    // Telecom's timeout path leaks its binding to the redirection service; see killApp. Without
    // recovery, one late answer fails every later case's process reclamation.
    @Test
    fun aTimedOutRedirectionStillLetsTheNextCaseReclaimTheApp() {
        shell("settings put secure $REDIRECTION_TIMEOUT_SETTING 1")
        try {
            dial(NUMBER)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SETUP_TIMEOUT_S)
            var current = ""
            while (System.nanoTime() < deadline) {
                current = latestCallRecord(shell("dumpsys telecom"))
                if (callRecordID(current) != callRecordID(previousCall) && current.contains("DESTROYED")) break
                Thread.sleep(50)
            }
            assertTrue("Telecom did not time out:\n$current", current.contains("REDIRECTION_TIMED_OUT_USER"))
        } finally {
            shell("settings delete secure $REDIRECTION_TIMEOUT_SETTING")
        }
        killApp()
    }

    @Test
    fun removedServerCancelsGenericDialPassesThroughItsNumberAndOwnCallDoesNotReenterRedirection() {
        writeSettings(includeServer = false)
        dial(GENERIC_NUMBER)
        awaitCanceledCall()
        assertTrue(FixtureConnectionService.connections.isEmpty())
        assertFalse(activeTelecomCalls().contains("self_mng"))
        assertFalse(hasFresh(By.res("car_dial_status")))
        dial(NUMBER)
        val request = FixtureConnectionService.connections.poll(5, TimeUnit.SECONDS)
        requireNotNull(request) { "Removed server identifier was intercepted" }
        assertEquals(NUMBER, request.address.schemeSpecificPart)
        assertEquals(account, request.accountHandle)
        // Reproduce the display timeout between calls: HOME alone would leave the
        // previous Activity TOP_SLEEPING and therefore ineligible for am kill.
        device.sleep()
        writeSettings(includeServer = true)
        val ownAddress = Uri.fromParts("gomode", NUMBER, null)
        telecom.placeCall(
            ownAddress,
            Bundle().apply {
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, selfManagedAccount)
            },
        )
        val own = FixtureConnectionService.connections.poll(5, TimeUnit.SECONDS)
        requireNotNull(own) { "Self-managed call did not reach its connection service" }
        assertEquals(ownAddress, own.address)
        assertEquals(selfManagedAccount, own.accountHandle)
        assertFalse(own.accountHandle == account)
    }

    private fun dial(number: String) {
        FixtureConnectionService.connections.clear()
        previousCall = latestCallRecord(shell("dumpsys telecom"))
        telecom.placeCall(
            Uri.fromParts("tel", number, null),
            Bundle().apply {
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account)
            },
        )
    }

    private fun awaitCanceledCall() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SETUP_TIMEOUT_S)
        var dump = ""
        while (System.nanoTime() < deadline) {
            dump = shell("dumpsys telecom")
            val current = latestCallRecord(dump)
            if (callRecordID(current) != callRecordID(previousCall) &&
                current.contains("REDIRECTION_COMPLETED_USER") &&
                current.contains("Code: (CANCELED)")
            ) {
                assertFalse(
                    "Android's redirection response deadline expired",
                    current.contains("REDIRECTION_TIMED_OUT_USER"),
                )
                assertFalse("A canceled dial reached a connection service", current.contains("START_CONNECTION"))
                return
            }
            Thread.sleep(50)
        }
        throw AssertionError("No new Telecom cancellation found:\n${latestCallRecord(dump)}")
    }

    private fun latestCallRecord(dump: String): String = dump.substringAfterLast("CallTC@")

    private fun callRecordID(record: String): String = record.substringBefore(' ')

    // A binding also lives while ActivityManager starts the process for it ("Pending") or
    // waits to restart a killed service for it ("Restarting"). Both list the binding as
    // requested=false and the UID as cached or nonexistent, as if Telecom had unbound.
    private fun hasActiveRedirectionBinding(dump: String): Boolean {
        val bound =
            (dump.contains(REDIRECTION) || dump.contains(PROBE_REDIRECTION)) &&
                (dump.contains("requested=true") || dump.contains("hasBound=true"))
        val awaitingProcess =
            dump.lines().map(String::trim).any { line ->
                (line.startsWith("* Pending ServiceRecord{") || line.startsWith("* Restarting ServiceRecord{")) &&
                    (line.contains(REDIRECTION) || line.contains(PROBE_REDIRECTION))
            }
        return bound || awaitingProcess
    }

    private fun wakeAndDismissKeyguard() {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        check(!keyguard.isDeviceSecure) {
            "Restore the fixture-owned secure keyguard before dismissing it"
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            device.wakeUp()
            // A wake request can return during a pending sleep/keyguard transition.
            // Reissue dismissal until Android confirms it, rather than waiting after
            // a single request that the transition may have ignored.
            shell("wm dismiss-keyguard")
            if (device.isScreenOn && !keyguard.isKeyguardLocked) return
            Thread.sleep(50)
        } while (System.nanoTime() < deadline)
        assertTrue("Fixture cleanup did not wake the display", device.isScreenOn)
        assertFalse("Fixture cleanup did not dismiss keyguard", keyguard.isKeyguardLocked)
    }

    private fun killApp() {
        wakeAndDismissKeyguard()
        // Most calls follow an earlier reclamation: setUp after tearDown, then a test's own
        // settings. A gone process has no Activity slot to vacate or service to stop; the
        // Telecom and binding checks below still run, since a pending bind can restart it.
        if (shell("pidof $APP").isNotBlank()) vacateForeground()
        // `cmd telecom` reaches the same service as /system/bin/telecom without starting a
        // VM through app_process, which costs over a second on the emulator.
        // Phone ConnectionService callbacks and placeCall return before Telecom finishes
        // unbinding and updating process importance. Reclaiming during that transition can
        // leave an old binding pending while a following test changes components/settings.
        shell("cmd telecom wait-on-handlers")
        val uid = context.packageManager.getApplicationInfo(APP, PackageManager.ApplicationInfoFlags.of(0)).uid
        val settleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        var services = ""
        var calls = ""
        var uidState = ""
        while (System.nanoTime() < settleDeadline) {
            services = shell("dumpsys activity services $APP")
            calls = activeTelecomCalls()
            uidState = shell("am get-uid-state $uid").trim()
            val processState = uidState.substringBefore(' ').toIntOrNull()
            // Cached ConnectionRecord indexes and inactive ServiceRecords can outlive
            // unbinding. Only a requested, bound, pending, or restarting service owns this
            // transition; see hasActiveRedirectionBinding.
            var bound = hasActiveRedirectionBinding(services)
            val ownedCall = calls.lines().any { it.contains("[Call id=") && it.contains(APP) }
            // Telecom binds the redirection service only while a call awaits its answer. Its timeout
            // path completes the call without unbinding, and the answer that follows no longer
            // unbinds either (android15-release CallRedirectionProcessor.processTimeoutForCallRedirection
            // and finishCallRedirection), so the binding outlives every call and ActivityManager
            // restarts the killed service for it. A force-stop brings the service down with its
            // connections.
            if (bound && calls.lines().none { it.contains("[Call id=") }) {
                Log.w(
                    "CarDialTestDiagnostics",
                    "Force-stopping $APP: Telecom kept its redirection binding after the call ended",
                )
                shell("am force-stop $APP")
                services = shell("dumpsys activity services $APP")
                bound = hasActiveRedirectionBinding(services)
            }
            // ActivityManager's cached states start at 16; 20 is nonexistent. Wait for
            // actual cached/gone importance rather than guessing from a hidden window.
            if (!bound &&
                !ownedCall &&
                !services.contains("isForeground=true") &&
                processState != null &&
                processState >= 16
            ) {
                break
            }
            Thread.sleep(100)
        }
        assertFalse(
            "Telecom retained redirection binding:\n$services",
            hasActiveRedirectionBinding(services),
        )
        assertFalse(
            "Owned call survived teardown:\n$calls",
            calls.lines().any {
                it.contains("[Call id=") &&
                    it.contains(APP)
            },
        )
        assertTrue(
            "App did not become cached or gone: $uidState",
            (uidState.substringBefore(' ').toIntOrNull() ?: 0) >= 16,
        )
        // Model ordinary background process reclamation. Repeated SIGKILL of a service
        // process makes Android throttle later binds as repeated crashes instead.
        shell("am kill $APP")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (shell("pidof $APP").isNotBlank() && System.nanoTime() < deadline) {
            Thread.sleep(100)
        }
        assertTrue("Go Mode did not leave the foreground", shell("pidof $APP").isBlank())
    }

    private fun vacateForeground() {
        findFresh(By.res("car_dial_end"))?.click()
        // HOME retains the previous app in LAST_ACTIVITY, where am kill cannot
        // reclaim it. Use the fixture's own UID: system-UID Settings does not
        // reliably replace Android's previous-app slot.
        context.startActivity(
            Intent(context, FixtureActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
            ),
        )
        assertNotNull(awaitFresh(By.res("android", "text1").text("Car dial test")))
        device.pressHome()
        shell("run-as $APP am stopservice --user 0 -n $APP/.voice.VoiceService")
    }

    private fun writeSettings(
        includeServer: Boolean,
        mode: String = "CLOUD",
        url: String = "https://fixture.invalid",
        includeSecondServer: Boolean = false,
        activeID: String = FIRST_SERVER_ID,
        secondURL: String = url,
        showServiceOnLockScreen: Boolean = false,
    ) {
        killApp()
        val file = File(context.cacheDir, "dial.preferences_pb")
        file.delete()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        runBlocking {
            store.edit {
                it[stringPreferencesKey("SERVICES")] =
                    if (includeServer) {
                        val first = """{"id":"$FIRST_SERVER_ID","label":"Dial fixture","url":"$url"}"""
                        val second = """{"id":"$SECOND_SERVER_ID","label":"Second fixture","url":"$secondURL"}"""
                        if (includeSecondServer) "[$first,$second]" else "[$first]"
                    } else {
                        "[]"
                    }
                it[stringPreferencesKey("ACTIVE_SERVICE_ID")] = activeID
                it[stringPreferencesKey("VOICE_MODE")] = mode
                it[booleanPreferencesKey("SHOW_SERVICE_ON_LOCK_SCREEN")] = showServiceOnLockScreen
            }
        }
        scope.cancel()
        restoreSettings(Base64.getEncoder().encodeToString(file.readBytes()))
    }

    private fun restoreSettings(encoded: String) {
        shell("run-as $APP mkdir -p files/datastore")
        val compact = encoded.filterNot(Char::isWhitespace)
        shell("printf '%s' '$compact' | base64 -d | run-as $APP sh -c 'cat > $SETTINGS'")
    }

    private fun shell(command: String): String {
        // UiAutomation executes commands directly, without shell metacharacter handling.
        val descriptors = instrumentation.uiAutomation.executeShellCommandRwe("sh")
        ParcelFileDescriptor.AutoCloseOutputStream(descriptors[1]).bufferedWriter().use {
            it.write(command)
            it.newLine()
        }
        val output = ParcelFileDescriptor.AutoCloseInputStream(descriptors[0]).bufferedReader().use { it.readText() }
        val error = ParcelFileDescriptor.AutoCloseInputStream(descriptors[2]).bufferedReader().use { it.readText() }
        return output + error
    }

    companion object {
        private const val APP = "com.fghbuild.gomode"
        private const val REDIRECTION = "$APP/.voice.CarDialRedirectionService"
        private const val PROBE_REDIRECTION = "$APP/.voice.CarDialLaunchProbeService"
        private const val PROBE_PIN = "1234"
        private const val SETTINGS = "files/datastore/gomode_settings.preferences_pb"

        // Telecom's Timeouts.getUserDefinedCallRedirectionTimeoutMillis, 5 s by default.
        private const val REDIRECTION_TIMEOUT_SETTING = "telecom.user_defined_call_redirection_timeout"

        // Telecom routing, ICE and DTLS share the emulator with a loaded host. Every first wait after a
        // dial uses it: the app's process may start first, and Telecom's own 5 s runs only from its binding.
        private const val SETUP_TIMEOUT_S = 45L

        // First allocated fixed-server slot; the generic shortcut has its own reserved number.
        private const val NUMBER = "+18675550101"
        private const val GENERIC_NUMBER = "+18675550100"
        private const val FIRST_SERVER_ID = "00000000-0000-0000-0000-000000000001"
        private const val SECOND_SERVER_ID = "00000000-0000-0000-0000-000000000002"
    }
}
