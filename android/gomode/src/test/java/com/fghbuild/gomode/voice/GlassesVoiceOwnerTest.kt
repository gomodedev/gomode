// Tests which glasses voice gestures start background voice, which leave the shell, and the notices of the rest.
package com.fghbuild.gomode.voice

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2InputEvent
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Scanner
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.SpeechStage
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.glasses.GLASSES_LOG_TAG
import com.fghbuild.gomode.glasses.GlassesAction
import com.fghbuild.gomode.glasses.GlassesLink
import com.fghbuild.gomode.glasses.GlassesMicrophoneStream
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.glasses.VoicePhase
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.service.credentialedHTTPClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.ServiceBootstrapState
import com.fghbuild.gomode.ui.web.HostedWebViewCompat
import com.fghbuild.gomode.ui.web.HostedWebViewFeatures
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.completeFrontendPreparation
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import java.net.SocketTimeoutException
import java.time.Duration

private val G2_PAIR =
    G2Pair(
        "7",
        G2Arm(G2Side.LEFT, "00:11:22:33:56:01", "Even G2_7_L_335601"),
        G2Arm(G2Side.RIGHT, "00:11:22:33:56:02", "Even G2_7_R_335602"),
    )

private const val NOTICE_LOG = "Glasses notice: "
private const val PREPARATION_LOG = "Glasses voice preparation: "

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GlassesVoiceOwnerTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private lateinit var repository: SettingsRepository
    private lateinit var glasses: GlassesOwner

    // The shell's pages, which withGlasses builds.
    private lateinit var pages: ServiceShellOwner

    // The call owner that the gestures ask while voice hears a headset, which withGlasses builds.
    private lateinit var calls: CarDialVoiceOwner

    // Main's, which runTest adopts, so test HTTP clients answer in the test's time.
    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        shadowOf(context).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_LOCAL_NETWORK,
        )
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun theRefusalNamesWhatTheWearerCanChange() =
        runTest {
            repository = SettingsRepository(MemoryPreferences(), backgroundScope)
            repository.addService("Saved server", "https://example.test")
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(mode = VoiceSetupMode.FOLLOW_GATEWAY))
            }
            val on = repository.settings.first { it.activeServiceURL.isNotBlank() }
            val device =
                on.copy(voiceSetup = on.voiceSetup.withStage(SpeechStage.RECOGNITION, SpeechStageLocation.DEVICE))
            // No link notification shows here, so the fallback points at Go Mode.
            val open = R.string.glasses_notice_open_app
            assertNull(refusal(on, heard = true))
            assertEquals(open, refusal(on, heard = false))
            assertEquals(open, refusal(device, heard = true))
            shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
            assertEquals(open, refusal(on, heard = true))
        }

    @Test
    fun whileAnActivityIsStartedTheShellTakesTheGestures() =
        withGlasses(activityStarted = true) { firmware, _, shell ->
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertEquals(listOf(GlassesAction.TOGGLE_VOICE), shell)
        }

    @Test
    fun whileAnActivityIsStartedTheShellTakesTheWakeWordAsAStart() =
        withGlasses(activityStarted = true) { firmware, _, shell ->
            firmware.sayWakeWord()
            runCurrent()
            assertEquals(listOf(GlassesAction.START_VOICE), shell)
        }

    // A Bluetooth headset makes voice hear the phone, which Android silences in the background; a call that
    // opens the call screen gains it. The gesture needs no call redirection role, which these tests never hold.
    // The call's notification alone opens no screen on an unlocked phone, so the gesture launches it too.
    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun theWakeWordWithABluetoothHeadsetStartsACall() =
        withGlasses(activityStarted = false) { firmware, owner, shell ->
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            (context as GoModeApplication).voiceAudioInput.bluetoothConnected(true)
            firmware.sayWakeWord()
            runCurrent()
            assertEquals(emptyList<GlassesAction>(), shell)
            assertFalse(owner.busy)
            assertEquals(CarDialStatus.WAITING, calls.state.value.status)
            assertEquals("Saved server", calls.state.value.serverName)
            assertEquals(Notification.CATEGORY_CALL, callScreen()?.category)
            val screen = shadowOf(context).nextStartedActivity
            assertEquals(MainActivity::class.java.name, screen?.component?.className)
            assertEquals(calls.state.value.identity, screen?.getStringExtra(MainActivity.EXTRA_CAR_REQUEST))
            assertEquals(emptyList<String>(), notices())
        }

    // Android drops the launch without a companion association, and nobody taps the notification.
    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun aCallWhoseScreenNeverOpensSaysHowToStartVoice() =
        withGlasses(activityStarted = false) { firmware, _, _ ->
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            (context as GoModeApplication).voiceAudioInput.bluetoothConnected(true)
            firmware.sayWakeWord()
            runCurrent()
            assertTrue(calls.isBusy)
            ShadowSystemClock.advanceBy(Duration.ofMillis(CAR_DIAL_REQUEST_MS))
            advanceTimeBy(251)
            assertFalse(calls.isBusy)
            assertNull(callScreen())
            assertEquals(listOf(context.getString(R.string.glasses_notice_open_app)), notices())
        }

    // Without the microphone permission, CarDialVoiceOwner refuses the call, and the notice points at Go Mode.
    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun aRefusedCallKeepsTheNotice() =
        withGlasses(activityStarted = false) { firmware, owner, _ ->
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
            (context as GoModeApplication).voiceAudioInput.bluetoothConnected(true)
            firmware.sayWakeWord()
            runCurrent()
            assertFalse(owner.busy)
            assertFalse(calls.isBusy)
            assertNull(callScreen())
            assertEquals(listOf(context.getString(R.string.glasses_notice_open_app)), notices())
        }

    // A pick of the glasses keeps voice hearing them while a headset is connected, so the gesture starts the
    // background session, which fails at once here, and registers no call.
    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun whileVoiceHearsTheGlassesDespiteAHeadsetTheGestureRegistersNoCall() =
        withGlasses(activityStarted = false) { firmware, owner, _ ->
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            val input = (context as GoModeApplication).voiceAudioInput
            input.bluetoothConnected(true)
            input.choose(VoiceAudioChoice.STREAM)
            try {
                firmware.sayWakeWord()
                runCurrent()
                assertFalse(owner.busy)
                assertFalse(calls.isBusy)
                assertNull(callScreen())
                assertTrue(notices().contains(context.getString(R.string.glasses_notice_voice_unavailable)))
            } finally {
                input.choose(VoiceAudioChoice.AUTOMATIC)
            }
        }

    // Voice hears the phone without a Bluetooth device when the glasses offer no microphone, as Halo glasses or
    // Even G2 glasses off the head do; a call would play on the phone, so the gesture points at Go Mode.
    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun withoutAGlassesMicrophoneOrAHeadsetTheGesturePointsAtGoMode() =
        withGlasses(activityStarted = false) { firmware, owner, _ ->
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            (context as GoModeApplication).voiceAudioInput.offer(null)
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertFalse(owner.busy)
            assertFalse(calls.isBusy)
            assertNull(callScreen())
            assertEquals(listOf(context.getString(R.string.glasses_notice_open_app)), notices())
        }

    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun withoutAServiceTheWakeWordAsksToAddOne() =
        withGlasses(activityStarted = false) { firmware, owner, _ ->
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            (context as GoModeApplication).voiceAudioInput.bluetoothConnected(true)
            repository.removeService(repository.settings.value.activeServiceId)
            repository.settings.first { it.activeServiceURL.isBlank() }
            firmware.sayWakeWord()
            runCurrent()
            assertFalse(owner.busy)
            assertFalse(calls.isBusy)
            assertEquals(listOf(context.getString(R.string.glasses_notice_add_service)), notices())
        }

    // Without a session, a mute is the shell's: it says voice is off.
    @Test
    fun anIdleMuteIsLeftToTheShell() =
        withGlasses(activityStarted = false) { firmware, _, shell ->
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.LONG_PRESS, G2InputEvent.SOURCE_RIGHT_TEMPLE)
            runCurrent()
            assertEquals(listOf(GlassesAction.TOGGLE_MUTE), shell)
        }

    // Robolectric cannot load the service page, so the session that the gesture starts fails at once. The
    // emulator's locked-voice scenario covers a session that connects and the gesture that ends it.
    @Test
    fun aSessionThatCannotStartSaysSoOnTheGlasses() =
        withGlasses(activityStarted = false) { firmware, owner, shell ->
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertFalse(owner.busy)
            assertEquals(emptyList<GlassesAction>(), shell)
            assertTrue(notices().contains(context.getString(R.string.glasses_notice_voice_unavailable)))
        }

    // Only a resumed shell can ask for the grant, so a start whose page load fails with a network error while
    // it is missing says where to allow it, without naming it as the cause.
    @Test
    @Config(shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class])
    fun aPageThatCannotConnectWithoutLocalNetworkAccessHintsAtIt() =
        // A .local name needs no lookup to qualify.
        withGlasses(activityStarted = false, serviceURL = "https://service.local") { firmware, owner, _ ->
            failPage(firmware, owner, networkFailure = true)
            assertEquals(
                listOf(context.getString(R.string.glasses_notice_voice_unavailable_local_network)),
                notices(),
            )
        }

    // A failure that the grant cannot fix keeps the plain notice.
    @Test
    @Config(shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class])
    fun aPageThatFailsOtherwiseKeepsThePlainNotice() =
        withGlasses(activityStarted = false) { firmware, owner, _ ->
            failPage(firmware, owner, networkFailure = false)
            assertEquals(listOf(context.getString(R.string.glasses_notice_voice_unavailable)), notices())
        }

    // A voice gateway on a local network host that cannot connect gets the hint whenever access is missing: voice
    // sessions do not classify their errors.
    @Test
    @Config(shadows = [HostedWebViewFeatures::class, HostedWebViewCompat::class])
    fun aGatewayThatCannotConnectWithoutLocalNetworkAccessHintsAtIt() {
        val manifest =
            TestHttp(scheduler) { request ->
                if (request.url.encodedPath == "/.well-known/gomode.json") {
                    200 to
                        """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,"toolGroups":[],""" +
                        """"voiceGateway":{"required":false,"url":"/"}}}"""
                } else {
                    503 to ""
                }
            }
        val gateway = TestHttp(scheduler) { throw SocketTimeoutException("connect timed out") }
        withGlasses(
            activityStarted = false,
            serviceURL = "https://service.local/",
            settingsClient = ServiceSettingsClient(manifest.client(credentialedHTTPClient)),
            gatewayClient = gateway.client(voiceGatewayHTTPClient),
        ) { firmware, owner, _ ->
            shadowOf(context).denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
            pages.start()
            val page =
                pages.state
                    .first { it.entries.isNotEmpty() }
                    .entries.values
                    .single()
            page.state.first { it.bootstrap is ServiceBootstrapState.Ready }
            page.bearerStore.onNavigation(page.key.url)
            assertTrue(
                page.bearerStore.receive(Uri.parse(page.key.url), true, page.key.url, """{"bearerToken":"fixture"}"""),
            )
            page.updateLoad(WebShellLoadState.Ready)
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            // The start waits for a frontend preparation that begins after it asks.
            runUntil("No frontend preparation") { "FRONTEND" in preparations() }
            completeFrontendPreparation(page)
            runUntil("No notice") { !owner.busy }
            assertEquals(listOf("/api/voicegateway/v3/voice/choices"), gateway.requests.map { it.url.encodedPath })
            assertEquals(
                listOf(context.getString(R.string.glasses_notice_voice_unavailable_local_network)),
                notices(),
            )
        }
    }

    // Pages hop through the main looper; each round runs what is due there and in test time, without advancing it.
    private fun TestScope.runUntil(
        failure: String,
        done: () -> Boolean,
    ) {
        repeat(1_000) {
            if (done()) return
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
        }
        fail(failure)
    }

    private suspend fun TestScope.failPage(
        firmware: FakeG2Firmware,
        owner: GlassesVoiceOwner,
        networkFailure: Boolean,
    ) {
        shadowOf(context).denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
        firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
        runCurrent()
        assertTrue(owner.busy)
        pages.entries.values
            .single()
            .updateLoad(
                WebShellLoadState.Failed(ErrorDescription(ErrorCause.NETWORK), networkFailure = networkFailure),
            )
        runCurrent()
        assertFalse(owner.busy)
    }

    // As the double tap does, the wake word starts a session, which fails at once here. While voice hears the
    // glasses, it registers no call, which Android would let unsilence the phone microphone.
    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun theWakeWordStartsASession() =
        withGlasses(activityStarted = false) { firmware, owner, shell ->
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            firmware.sayWakeWord()
            runCurrent()
            assertFalse(owner.busy)
            assertFalse(calls.isBusy)
            assertNull(callScreen())
            assertEquals(emptyList<GlassesAction>(), shell)
            assertTrue(notices().contains(context.getString(R.string.glasses_notice_voice_unavailable)))
        }

    @Test
    fun whileAnotherSessionRunsTheShellTakesTheGesture() =
        withGlasses(activityStarted = false) { firmware, owner, shell ->
            val other = backgroundScope.launch { glasses.trackVoice(MutableStateFlow(VoicePhase.READY)) }
            runCurrent()
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertFalse(owner.busy)
            assertEquals(listOf(GlassesAction.TOGGLE_VOICE), shell)
            other.cancel()
        }

    // A car call claims voice before its session exists; its own handler, not this owner, takes the gesture.
    @Test
    fun whileACallStartsTheShellTakesTheGesture() =
        withGlasses(activityStarted = false) { firmware, owner, shell ->
            val call = Any()
            glasses.claimVoice(call, true)
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertFalse(owner.busy)
            assertEquals(listOf(GlassesAction.TOGGLE_VOICE), shell)
            glasses.claimVoice(call, false)
        }

    // The page preparation stages the start logged.
    private fun preparations() =
        ShadowLog
            .getLogsForTag(GLASSES_LOG_TAG)
            .map { it.msg }
            .filter { it.startsWith(PREPARATION_LOG) }
            .map { it.removePrefix(PREPARATION_LOG) }

    // The call screen's full-screen notification, which a call request posts.
    private fun callScreen(): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .allNotifications
            .singleOrNull { it.fullScreenIntent != null }

    // The notices the glasses were asked to show, from GlassesOwner.notify's log.
    private fun notices() =
        ShadowLog
            .getLogsForTag(GLASSES_LOG_TAG)
            .map { it.msg }
            .filter { it.startsWith(NOTICE_LOG) }
            .map { it.removePrefix(NOTICE_LOG) }

    private fun refusal(
        settings: SettingsState,
        heard: Boolean,
    ) = glassesVoiceRefusal(context, settings, heard)

    // Connects fake Even G2 glasses with a saved gateway service and the glasses stream selected, as
    // followGlassesMicrophone would without a Bluetooth headset, and runs [body] with a GlassesVoiceOwner and
    // the actions that reach the shell.
    private fun withGlasses(
        activityStarted: Boolean,
        serviceURL: String = "https://example.test",
        settingsClient: ServiceSettingsClient = ServiceSettingsClient(),
        gatewayClient: OkHttpClient = voiceGatewayHTTPClient,
        body: suspend TestScope.(FakeG2Firmware, GlassesVoiceOwner, List<GlassesAction>) -> Unit,
    ) = runTest {
        // Settings publish in the test's background scope, in the test's time.
        repository = SettingsRepository(MemoryPreferences(), backgroundScope)
        ServiceShellOwner(context, repository, glassesExtensions = { null }, settingsClient).use { shellPages ->
            pages = shellPages
            repository.addService("Saved server", serviceURL)
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(mode = VoiceSetupMode.FOLLOW_GATEWAY))
            }
            repository.settings.first { it.activeServiceURL.isNotBlank() }
            val firmware = FakeG2Firmware().apply { revision = "Faceclaw/45" }
            glasses =
                GlassesOwner(
                    backgroundScope,
                    context,
                    repository,
                    FakeHaloTransport(context),
                    G2Scanner(context),
                    firmware.connector,
                    VoiceIssues(),
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            val input = (context as GoModeApplication).voiceAudioInput
            val model = uninstalledLocalModels()
            calls =
                CarDialVoiceOwner(
                    context,
                    repository,
                    lazyOf(model),
                    lazyOf(pages),
                    lazyOf(glasses),
                    VoiceIssues(),
                    settingsClient,
                    gatewayClient,
                )
            val owner =
                GlassesVoiceOwner(
                    context,
                    repository,
                    pages,
                    glasses,
                    VoiceIssues(),
                    MutableStateFlow(activityStarted),
                    lazyOf(calls),
                    gatewayClient,
                )
            try {
                val shell = mutableListOf<GlassesAction>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    glasses.actions.collect { shell += it }
                }
                glasses.connect(GlassesDevice.EvenG2(G2_PAIR))
                glasses.state.first { it.link is GlassesLink.Connected }
                input.offer(
                    GlassesMicrophoneStream(
                        checkNotNull(glasses.microphone.first { it != null }).microphone,
                        backgroundScope,
                    ),
                )
                body(firmware, owner, shell)
            } finally {
                owner.close()
                calls.close()
                model.close()
                input.offer(null)
                input.bluetoothConnected(false)
            }
        }
    }
}
