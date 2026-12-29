// Fake Even G2 glasses' gestures: starting voice from Settings, notices of why an action cannot act, and voice errors.
package com.fghbuild.gomode.voice

import android.Manifest
import android.app.NotificationManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2InputEvent
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.fakeG2Scanner
import com.fghbuild.gomode.DeniedMicrophonePermission
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.LocalEmulatorOnly
import com.fghbuild.gomode.R
import com.fghbuild.gomode.awaitFreshObject
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeechStage
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.english
import com.fghbuild.gomode.glasses.GlassesLink
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.glasses.GlassesService
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.GoModeApp
import com.fghbuild.gomode.ui.theme.GoModeTheme
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.regex.Pattern

private val PAIR =
    G2Pair(
        "7",
        G2Arm(G2Side.LEFT, "00:00:5E:00:53:08", "Even G2_7_L_005308"),
        G2Arm(G2Side.RIGHT, "00:00:5E:00:53:09", "Even G2_7_R_005309"),
    )
private const val TIMEOUT_MS = 30_000L
private const val VOICE_SESSION = "/api/voicegateway/v3/voice/session"

// The microphone stays as the suite left it: granted by the cases that need it, revoked for the
// microphone prompt by the denied-microphone suite.
class GlassesGestureTest {
    @get:Rule(order = 0)
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.BLUETOOTH_CONNECT)

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val repository = SettingsRepository(MemoryPreferences())
    private var shellShown by mutableStateOf(true)

    // These glasses hold no link notification, so there is no Talk to point at. Voice hears the glasses, as it
    // does without a Bluetooth headset; hearing the phone, the gesture would start a call instead.
    @Test
    fun aDoubleTapWhileGoModeIsInTheBackgroundWithDeviceRecognitionAsksToOpenIt() =
        withGoMode { firmware, fixture ->
            runBlocking {
                repository.updateSavedVoiceSetup(null) {
                    it.copy(preference = it.preference.withStage(SpeechStage.RECOGNITION, SpeechStageLocation.DEVICE))
                }
                repository.settings.first { it.voiceSetup.effectiveRecognition == SpeechStageLocation.DEVICE }
            }
            val input = (context.applicationContext as GoModeApplication).voiceAudioInput
            input.offer(SyntheticToneStream(600))
            try {
                moveToBackground()
                firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
                awaitShown(firmware, context.getString(R.string.glasses_notice_open_app))
                assertEquals(0, fixture.sessions.size)
            } finally {
                input.offer(null)
            }
        }

    // Stops the Activity and waits for the link notification of earlier tests to go: the background notice
    // reads the app's active notifications.
    private fun moveToBackground() {
        // ActivityScenario.moveToState(CREATED) took 46 s to stop the Activity here; Home stops it at once.
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressHome()
        composeRule.waitUntil(TIMEOUT_MS) {
            composeRule.runOnUiThread {
                !composeRule.activity.lifecycle.currentState.isAtLeast(
                    Lifecycle.State.STARTED,
                )
            }
        }
        val notifications = context.getSystemService(NotificationManager::class.java)
        composeRule.waitUntil(TIMEOUT_MS) {
            notifications.activeNotifications.none { it.id == GlassesService.NOTIFICATION_ID }
        }
    }

    @Test
    fun aDoubleTapWithoutAServiceAsksToAddOne() =
        withGoMode(service = false) { firmware, _ ->
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            awaitShown(firmware, context.getString(R.string.glasses_notice_add_service))
        }

    // The language typed just before the gesture replaces the voice session, so voice must start on the new one.
    // The address, valid though half-typed, must not move that voice to another server, and must be there again in
    // Settings, also after a call screen replaced the whole shell, as MainActivity does.
    @Test
    fun aDoubleTapInSettingsSavesTheLanguageKeepsTheAddressDraftAndStartsVoice() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName,
            Manifest.permission.RECORD_AUDIO,
        )
        withGoMode { firmware, fixture ->
            composeRule.onNodeWithContentDescription("Settings").performClick()
            val service =
                repository.settings.value.services
                    .single()
            composeRule.onNodeWithTag("gomode-edit-service-${service.id}").performScrollTo().performClick()
            composeRule.onNodeWithTag("gomode-voice-language").performScrollTo().performTextReplacement("fr-CA")
            composeRule.onNodeWithTag("gomode-service-url").performTextReplacement("https://new.example.co")
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            composeRule.waitUntil(TIMEOUT_MS) { fixture.setupMessages.isNotEmpty() }
            composeRule.onNodeWithTag("gomode-settings").assertDoesNotExist()
            assertEquals("fr-CA", repository.settings.value.voiceLanguageTag)
            assertEquals(listOf(service), repository.settings.value.services)
            assertEquals(
                "fr-CA",
                fixture.setupMessages
                    .single()
                    .getJSONObject("voice")
                    .getString("language"),
            )
            shellShown = false
            composeRule.waitForIdle()
            shellShown = true
            composeRule.onNodeWithContentDescription("Settings").performClick()
            composeRule
                .onNodeWithTag("gomode-service-url")
                .performScrollTo()
                .assertTextContains("https://new.example.co")
        }
    }

    @Test
    @DeniedMicrophonePermission
    fun aDoubleTapAsksToAllowTheMicrophoneWhileThePhonePromptsForIt() =
        withGoMode { firmware, fixture ->
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            awaitShown(firmware, context.getString(R.string.glasses_notice_allow_microphone))
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val device = UiDevice.getInstance(instrumentation)
            requireNotNull(
                device.awaitFreshObject(
                    instrumentation.uiAutomation,
                    By.res(Pattern.compile(".*:id/permission_deny.*_button")),
                    TIMEOUT_MS,
                ),
            ) { "Microphone permission prompt did not appear" }.click()
            assertEquals(0, fixture.sessions.size)
        }

    @Test
    fun aDoubleTapWhoseVoiceFailsToStartShowsTheError() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName,
            Manifest.permission.RECORD_AUDIO,
        )
        withGoMode(failSession = true) { firmware, _ ->
            firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
            awaitPhoneErrorOnGlasses(firmware)
        }
    }

    @Test
    @LocalEmulatorOnly
    fun aVoiceErrorFromThePhoneShowsOnTheGlasses() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName,
            Manifest.permission.RECORD_AUDIO,
        )
        withGoMode(failSession = true) { firmware, _ ->
            composeRule.onNode(hasTestTag("gomode-voice-connect") and isEnabled()).performClick()
            awaitPhoneErrorOnGlasses(firmware)
        }
    }

    @Test
    fun onFaceclawFirmwareALongPressWithoutVoiceSaysVoiceIsOff() =
        withGoMode(revision = "Faceclaw/45") { firmware, fixture ->
            firmware.systemInput(G2Side.RIGHT, G2InputEvent.LONG_PRESS, G2InputEvent.SOURCE_LEFT_TEMPLE)
            val notice = context.getString(R.string.glasses_notice_voice_off)
            composeRule.waitUntil(TIMEOUT_MS) { firmware.presented.lastOrNull()?.lines == listOf(notice) }
            assertEquals(0, fixture.sessions.size)
        }

    // Waits for the failed start in the phone's problem list, then for the glasses to draw the same text.
    private fun awaitPhoneErrorOnGlasses(firmware: FakeG2Firmware) {
        composeRule.waitUntil(TIMEOUT_MS) {
            composeRule.onAllNodesWithTag("gomode-voice-issue-message").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithTag("gomode-voice-issue").assertCountEquals(1)
        val error =
            composeRule
                .onNodeWithTag("gomode-voice-issue-message")
                .fetchSemanticsNode()
                .config[SemanticsProperties.Text]
                .joinToString("")
        val issues = (composeRule.activity.application as GoModeApplication).voiceIssues
        assertEquals(
            error,
            issues.state.value
                .message(VoiceIssueKey.CONNECTION)
                ?.english(),
        )
        awaitShown(firmware, error)
    }

    private fun awaitShown(
        firmware: FakeG2Firmware,
        notice: String,
    ) {
        composeRule.waitUntil(TIMEOUT_MS) { firmware.shownText() == notice }
    }

    // Connects fake Even G2 glasses on firmware that reports [revision], shows Go Mode with one hosted
    // service unless [service] is false, waits until it can start voice, and runs [body]. [failSession]
    // makes the gateway reject the call.
    private fun withGoMode(
        service: Boolean = true,
        failSession: Boolean = false,
        revision: String? = null,
        body: (FakeG2Firmware, ServerVoiceSwitchTest.HostedVoiceFixture) -> Unit,
    ) = runBlocking {
        // The app's problem list outlives each test. A problem an earlier test left, such as a session
        // that its sign-in change ended, would be the error the phone lists before this test's own.
        (context.applicationContext as GoModeApplication).voiceIssues.resolve(*VoiceIssueKey.entries.toTypedArray())
        MockWebServer().use { server ->
            val fixture = ServerVoiceSwitchTest.HostedVoiceFixture(bearer = false)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (failSession && request.requestUrl?.encodedPath == VOICE_SESSION) {
                            MockResponse().setResponseCode(503)
                        } else {
                            fixture.dispatch(request)
                        }
                }
            server.start()
            if (service) repository.addService("Local stack", server.url("/").toString())
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(mode = VoiceSetupMode.FOLLOW_GATEWAY))
            }
            repository.settings.first { it.services.isNotEmpty() == service && !it.voiceSetup.deviceSpeech }
            val firmware = FakeG2Firmware().apply { this.revision = revision }
            val glassesScope = MainScope()
            val glasses =
                GlassesOwner(
                    glassesScope,
                    context,
                    repository,
                    FakeHaloTransport(context),
                    fakeG2Scanner(),
                    firmware.connector,
                    (context.applicationContext as GoModeApplication).voiceIssues,
                )
            val models = uninstalledLocalModels()
            val shellOwner = ServiceShellOwner(context, repository, glasses::connectedExtensions)
            val app = context.applicationContext as GoModeApplication
            // The app's own GlassesVoiceOwner serves the app's glasses owner, not this one.
            val backgroundVoice =
                composeRule.runOnUiThread {
                    GlassesVoiceOwner(
                        context,
                        repository,
                        shellOwner,
                        glasses,
                        app.voiceIssues,
                        app.activityStarted,
                        lazy { app.voiceCallOwner },
                    )
                }
            try {
                composeRule.runOnUiThread { glasses.connect(GlassesDevice.EvenG2(PAIR)) }
                withTimeout(TIMEOUT_MS) { glasses.state.first { it.link is GlassesLink.Connected } }
                composeRule.setContent { GoModeTheme { if (shellShown) GoModeApp(shellOwner, models, glasses) } }
                if (service) {
                    composeRule.waitUntil(TIMEOUT_MS) {
                        composeRule
                            .onAllNodes(hasTestTag("gomode-voice-connect") and isEnabled())
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                } else {
                    composeRule.waitForIdle()
                }
                body(firmware, fixture)
            } finally {
                composeRule.runOnUiThread {
                    backgroundVoice.close()
                    glassesScope.cancel()
                    shellOwner.close()
                }
                models.close()
                fixture.close()
            }
        }
    }
}
