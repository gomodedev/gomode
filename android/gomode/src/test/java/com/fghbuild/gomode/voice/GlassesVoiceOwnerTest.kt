// Tests which glasses voice gestures start background voice, which leave the shell, and the notices of the rest.
package com.fghbuild.gomode.voice

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2InputEvent
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Scanner
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.SpeechStage
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.glasses.GLASSES_LOG_TAG
import com.fghbuild.gomode.glasses.GlassesAction
import com.fghbuild.gomode.glasses.GlassesLink
import com.fghbuild.gomode.glasses.GlassesMicrophoneStream
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.glasses.VoicePhase
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog

private val G2_PAIR =
    G2Pair(
        "7",
        G2Arm(G2Side.LEFT, "00:11:22:33:56:01", "Even G2_7_L_335601"),
        G2Arm(G2Side.RIGHT, "00:11:22:33:56:02", "Even G2_7_R_335602"),
    )

private const val NOTICE_LOG = "Glasses notice: "

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GlassesVoiceOwnerTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private lateinit var repository: SettingsRepository
    private lateinit var glasses: GlassesOwner

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT)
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
            val gateway = repository.settings.first { it.activeServiceURL.isNotBlank() }
            val on = gateway.copy(glassesMicrophoneForVoice = true)
            val device =
                on.copy(voiceSetup = on.voiceSetup.withStage(SpeechStage.RECOGNITION, SpeechStageLocation.DEVICE))
            // No link notification shows here, so the fallback points at Go Mode.
            val open = R.string.glasses_notice_open_app
            assertNull(refusal(on, microphone = true, heard = true))
            assertEquals(R.string.glasses_notice_add_service, refusal(SettingsState(), microphone = true, heard = true))
            assertEquals(
                R.string.glasses_notice_turn_on_glasses_microphone,
                refusal(gateway, microphone = true, heard = false),
            )
            assertEquals(open, refusal(on, microphone = true, heard = false))
            assertEquals(open, refusal(on, microphone = false, heard = false))
            assertEquals(open, refusal(device, microphone = true, heard = true))
            shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
            assertEquals(open, refusal(on, microphone = true, heard = true))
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

    @Test
    fun withTheGlassesMicrophoneOffTheGestureAsksToTurnItOn() =
        withGlasses(activityStarted = false) { firmware, owner, shell ->
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertEquals(emptyList<GlassesAction>(), shell)
            assertFalse(owner.busy)
            assertEquals(listOf(context.getString(R.string.glasses_notice_turn_on_glasses_microphone)), notices())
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
            repository.updateGlassesMicrophoneForVoice(true)
            repository.settings.first { it.glassesMicrophoneForVoice }
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertFalse(owner.busy)
            assertEquals(emptyList<GlassesAction>(), shell)
            assertTrue(notices().contains(context.getString(R.string.glasses_notice_voice_unavailable)))
        }

    // As the double tap does, the wake word starts a session, which fails at once here.
    @Test
    fun theWakeWordStartsASession() =
        withGlasses(activityStarted = false) { firmware, owner, shell ->
            repository.updateGlassesMicrophoneForVoice(true)
            repository.settings.first { it.glassesMicrophoneForVoice }
            firmware.sayWakeWord()
            runCurrent()
            assertFalse(owner.busy)
            assertEquals(emptyList<GlassesAction>(), shell)
            assertTrue(notices().contains(context.getString(R.string.glasses_notice_voice_unavailable)))
        }

    @Test
    fun whileAnotherSessionRunsTheShellTakesTheGesture() =
        withGlasses(activityStarted = false) { firmware, owner, shell ->
            repository.updateGlassesMicrophoneForVoice(true)
            repository.settings.first { it.glassesMicrophoneForVoice }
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
            repository.updateGlassesMicrophoneForVoice(true)
            repository.settings.first { it.glassesMicrophoneForVoice }
            val call = Any()
            glasses.claimVoice(call, true)
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            runCurrent()
            assertFalse(owner.busy)
            assertEquals(listOf(GlassesAction.TOGGLE_VOICE), shell)
            glasses.claimVoice(call, false)
        }

    // The notices the glasses were asked to show, from GlassesOwner.notify's log.
    private fun notices() =
        ShadowLog
            .getLogsForTag(GLASSES_LOG_TAG)
            .map { it.msg }
            .filter { it.startsWith(NOTICE_LOG) }
            .map { it.removePrefix(NOTICE_LOG) }

    private fun refusal(
        settings: SettingsState,
        microphone: Boolean,
        heard: Boolean,
    ) = glassesVoiceRefusal(context, settings, microphone, heard)

    // Connects fake Even G2 glasses with a saved gateway service and the glasses stream selected, as
    // followGlassesMicrophone would once its setting is on, and runs [body] with a GlassesVoiceOwner and
    // the actions that reach the shell.
    private fun withGlasses(
        activityStarted: Boolean,
        body: suspend TestScope.(FakeG2Firmware, GlassesVoiceOwner, List<GlassesAction>) -> Unit,
    ) = runTest {
        // Settings publish in the test's background scope, in the test's time.
        repository = SettingsRepository(MemoryPreferences(), backgroundScope)
        ServiceShellOwner(context, repository, glassesExtensions = { null }).use { pages ->
            repository.addService("Saved server", "https://example.test")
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
            val owner =
                GlassesVoiceOwner(
                    context,
                    repository,
                    pages,
                    glasses,
                    VoiceIssues(),
                    MutableStateFlow(activityStarted),
                )
            try {
                val shell = mutableListOf<GlassesAction>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    glasses.actions.collect { shell += it }
                }
                glasses.connect(GlassesDevice.EvenG2(G2_PAIR))
                glasses.state.first { it.link is GlassesLink.Connected }
                input.select(
                    GlassesMicrophoneStream(
                        checkNotNull(glasses.microphone.first { it != null }).microphone,
                        backgroundScope,
                    ),
                )
                body(firmware, owner, shell)
            } finally {
                owner.close()
                input.select(VoiceAudioSource.PhoneMicrophone)
            }
        }
    }
}
