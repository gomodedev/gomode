// Compose tests for the voice setup without a gateway, language, display toggles, and the active-session guard.
package com.fghbuild.gomode

import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertAll
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.fghbuild.gomode.data.LocalLlmModel
import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.settings.ServiceStatus
import com.fghbuild.gomode.ui.settings.SettingsScreen
import com.fghbuild.gomode.ui.settings.rememberSettingsEdits
import com.fghbuild.gomode.ui.theme.GoModeTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowTextToSpeech
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
// The stock test emulator's display: layout assertions measure against its width.
@Config(qualifiers = "w411dp-h914dp-280dpi")
class VoiceSettingsTest {
    @get:Rule
    val composeRule = LoadTolerantComposeRule()

    // Publishes settings on the compose rule's test scheduler, whose current tasks its waits run.
    private val settingsScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(composeRule.mainClock.scheduler))

    @After
    fun tearDown() {
        settingsScope.cancel()
    }

    // A call, a notification, and the lock all remove the screen without the user leaving it.
    @Test
    fun anInterruptedAddressIsThereAgainAndSavesOnlyWhenTheUserLeaves() {
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        val id = runBlocking { repository.addService("Home", "https://home.example.net") }
        val shown = mutableStateOf(true)
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            val edits = rememberSettingsEdits(repository)
            GoModeTheme {
                if (shown.value) {
                    SettingsScreen(
                        settings = settings,
                        settingsRepository = repository,
                        voiceSessionActive = false,
                        onDone = { shown.value = false },
                        onOpenGlasses = {},
                        edits = edits,
                        serviceSettings = null,
                    )
                }
            }
        }
        val savedURL = {
            repository.settings.value.services
                .single()
                .url
        }
        composeRule.onNodeWithTag("gomode-edit-service-$id").performScrollTo().performClick()
        // A valid address that is still being typed.
        composeRule.onNodeWithTag("gomode-service-url").performTextReplacement("https://new.example.co")
        shown.value = false
        composeRule.waitForIdle()
        shown.value = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("gomode-service-url").assertTextContains("https://new.example.co")
        assertEquals("https://home.example.net", savedURL())

        composeRule.onNodeWithTag("gomode-settings-back").performClick()
        composeRule.waitUntil { !shown.value }
        assertEquals("https://new.example.co", savedURL())
        shown.value = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("gomode-service-url").assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun serviceURLsUseTheFullWidthAndRetryStaysBesideStatusAtLargerTextSizes() {
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        val readyID: String
        val loadingID: String
        val longURL = "https://development.long-service-name.example.net"
        runBlocking {
            readyID = repository.addService("Quick", "https://quick.example.net")
            loadingID = repository.addService("Documents", longURL)
            repository.switchService(readyID)
            // Keep gateway discovery out of this controlled layout fixture.
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.withLanguageModel(VoiceLanguageModel.LOCAL_LLM))
            }
        }
        val fontScale = mutableStateOf(1f)
        val serviceError = mutableStateOf<ErrorDescription?>(null)
        var retried: String? = null
        val failure =
            ErrorDescription(ErrorCause.NETWORK, "failed to connect to /192.0.2.1 (port 8765) after 10000ms")
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale.value)) {
                GoModeTheme {
                    Box(Modifier.width(360.dp)) {
                        SettingsScreen(
                            settings = settings,
                            settingsRepository = repository,
                            voiceSessionActive = false,
                            onDone = {},
                            onOpenGlasses = {},
                            edits = rememberSettingsEdits(repository),
                            serviceSettings = null,
                            serviceStatus =
                                mapOf(
                                    readyID to ServiceStatus(readiness = R.string.service_readiness_ready),
                                    loadingID to
                                        ServiceStatus(
                                            readiness = R.string.service_readiness_loading_page,
                                            failure = serviceError.value,
                                            retryLabel = R.string.shell_reload_page,
                                        ),
                                ),
                            onRetryService = { retried = it },
                        )
                    }
                }
            }
        }
        for (scale in listOf(1f, 1.5f)) {
            composeRule.runOnIdle { fontScale.value = scale }
            val retry = composeRule.onNodeWithTag("gomode-retry-$loadingID")
            retry.performScrollTo().assertContentDescriptionEquals(english(R.string.shell_reload_page))
            val url = composeRule.onNodeWithText(longURL, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val screen = composeRule.onNodeWithTag("gomode-settings").fetchSemanticsNode().boundsInRoot
            assertTrue("Service actions must not narrow the URL", url.width > screen.width * 0.8f)
            val status =
                composeRule
                    .onNodeWithTag("gomode-service-status-$loadingID", useUnmergedTree = true)
                    .fetchSemanticsNode()
                    .boundsInRoot
            val button = retry.fetchSemanticsNode().boundsInRoot
            assertTrue("Reload must share the status row", button.top < status.bottom && status.top < button.bottom)
            retry.performClick()
            composeRule.runOnIdle { assertEquals(loadingID, retried) }
        }
        // A failure replaces the readiness on the one status line, which keeps Retry beside it.
        composeRule.runOnIdle { serviceError.value = failure }
        composeRule.onNodeWithTag("gomode-retry-$loadingID").performScrollTo().assertIsEnabled()
        composeRule
            .onNodeWithTag("gomode-service-status-$loadingID", useUnmergedTree = true)
            .assertTextEquals(englishFailure(R.string.failed_open_service, ErrorCause.NETWORK))
        composeRule.onAllNodesWithText(english(R.string.service_readiness_loading_page)).assertCountEquals(0)
    }

    // The card states the cause once, its local network hint opens Android's settings for the app, and Details
    // discloses the raw error.
    @Test
    fun aServiceCardShowsTheHintAndDetailsUnderItsCause() {
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        val id = runBlocking { repository.addService("Printer", "http://printer.local:8765") }
        val detail = "failed to connect to printer.local/192.168.1.5 (port 8765) after 10000ms"
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            GoModeTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = false,
                    onDone = {},
                    onOpenGlasses = {},
                    serviceStatus =
                        mapOf(
                            id to
                                ServiceStatus(
                                    readiness = R.string.service_readiness_reconnecting,
                                    failure = ErrorDescription(ErrorCause.NETWORK, detail),
                                    localNetworkHint = true,
                                    retryLabel = R.string.shell_retry_connection,
                                ),
                        ),
                )
            }
        }
        composeRule
            .onNodeWithTag("gomode-service-status-$id", useUnmergedTree = true)
            .assertTextEquals(englishFailure(R.string.failed_open_service, ErrorCause.NETWORK))
        composeRule.onAllNodesWithText(english(R.string.service_readiness_reconnecting)).assertCountEquals(0)
        composeRule.onNodeWithTag("gomode-service-details-$id-text").assertDoesNotExist()
        composeRule.onNodeWithTag("gomode-service-details-$id").performScrollTo().performClick()
        composeRule.onNodeWithTag("gomode-service-details-$id-text").assertTextEquals(detail)
        composeRule.onNodeWithTag("gomode-service-local-network-hint-$id").performScrollTo().performClick()
        val started = shadowOf(composeRule.activity).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, started.action)
    }

    // Settings is the way off a broken service while its recovery card hides the voice bar's switch.
    @Test
    fun aServiceCardSelectsTheActiveService() {
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        val first: String
        val second: String
        runBlocking {
            first = repository.addService("Broken", "https://broken.example.net")
            second = repository.addService("Working", "https://working.example.net")
            repository.switchService(first)
        }
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            GoModeTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = false,
                    onDone = {},
                    onOpenGlasses = {},
                )
            }
        }
        composeRule.onNodeWithTag("gomode-select-service-$first").assertIsSelected()
        composeRule.onNodeWithTag("gomode-select-service-$second").assertIsNotSelected().performClick()
        composeRule.waitUntil { repository.settings.value.activeServiceId == second }
        composeRule.onNodeWithTag("gomode-select-service-$second").assertIsSelected()
        composeRule.onNodeWithTag("gomode-select-service-$first").assertIsNotSelected()
    }

    @Test
    fun lockScreenServiceTogglePersistsAndCannotChangeDuringCalls() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        composeRule.runOnUiThread { composeRule.activity.enableEdgeToEdge() }
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            GoModeTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = active.value,
                    onDone = {},
                    onOpenGlasses = {},
                )
            }
        }
        val toggle = composeRule.onNodeWithTag("gomode-show-service-on-lock-screen")
        toggle.performScrollTo().assertIsOff()
        toggle.performClick()
        composeRule.waitUntil { repository.settings.value.showServiceOnLockScreen }
        toggle.performScrollTo().assertIsOn()
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil { reopened.settings.value.showServiceOnLockScreen }
        composeRule.runOnIdle { active.value = true }
        toggle.performScrollTo().assertIsNotEnabled()
        composeRule.runOnIdle { active.value = false }
        toggle.performClick()
        composeRule.waitUntil { !repository.settings.value.showServiceOnLockScreen }
        toggle.assertIsOff()
    }

    @Test
    fun reasoningTogglePersistsAndStaysAvailableDuringCalls() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        composeRule.runOnUiThread { composeRule.activity.enableEdgeToEdge() }
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            GoModeTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = active.value,
                    onDone = {},
                    onOpenGlasses = {},
                )
            }
        }
        val toggle = composeRule.onNodeWithTag("gomode-show-reasoning")
        toggle.performScrollTo().assertIsOff()
        toggle.performClick()
        composeRule.waitUntil { repository.settings.value.showReasoning }
        toggle.performScrollTo().assertIsOn()
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil { reopened.settings.value.showReasoning }
        composeRule.runOnIdle { active.value = true }
        // Display-only: it stays available while a call runs.
        toggle.performScrollTo().assertIsEnabled()
    }

    @Test
    fun serverToolsChoicePersistsAndOnlyAppliesToConversationalModels() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            GoModeTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = active.value,
                    onDone = {},
                    onOpenGlasses = {},
                )
            }
        }
        composeRule.onNodeWithTag("gomode-server-tools-discover").performScrollTo().assertIsSelected()
        composeRule.onNodeWithTag("gomode-server-tools-hint").assertDoesNotExist()
        composeRule.onNodeWithTag("gomode-server-tools-declare").performClick()
        composeRule.waitUntil { repository.settings.value.serverTools == ServerTools.DECLARE }
        composeRule.onNodeWithTag("gomode-server-tools-declare").assertIsSelected()
        composeRule.onNodeWithTag("gomode-server-tools-hint").assertTextContains("restarts", substring = true)
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil { reopened.settings.value.serverTools == ServerTools.DECLARE }
        composeRule.runOnIdle { active.value = true }
        composeRule.onNodeWithTag("gomode-server-tools-discover").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun usageTogglePersistsAndStaysAvailableDuringCalls() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        composeRule.runOnUiThread { composeRule.activity.enableEdgeToEdge() }
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            GoModeTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = active.value,
                    onDone = {},
                    onOpenGlasses = {},
                )
            }
        }
        val toggle = composeRule.onNodeWithTag("gomode-show-usage-stats")
        toggle.performScrollTo().assertIsOff()
        toggle.performClick()
        composeRule.waitUntil { repository.settings.value.showUsageStats }
        toggle.performScrollTo().assertIsOn()
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil { reopened.settings.value.showUsageStats }
        composeRule.runOnIdle { active.value = true }
        // Display-only: it stays available while a call runs.
        toggle.performScrollTo().assertIsEnabled()
    }

    @Test
    fun glassesTranscriptToggleStartsOnPersistsAndStaysAvailableDuringCalls() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            GoModeTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = active.value,
                    onDone = {},
                    onOpenGlasses = {},
                )
            }
        }
        val toggle = composeRule.onNodeWithTag("gomode-show-transcript-on-glasses")
        toggle.performScrollTo().assertIsOn()
        // Turning it off mid-call clears the glasses; the choice stays available while a call runs.
        composeRule.runOnIdle { active.value = true }
        toggle.performScrollTo().assertIsEnabled().performClick()
        composeRule.waitUntil { !repository.settings.value.showTranscriptOnGlasses }
        toggle.performScrollTo().assertIsOff()
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil { reopened.settings.value.loadState == SettingsLoadState.Ready }
        assertFalse(reopened.settings.value.showTranscriptOnGlasses)
    }

    @Test
    fun glassesNotificationsToggleStartsOnPersistsAndStaysAvailableDuringCalls() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            GoModeTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = active.value,
                    onDone = {},
                    onOpenGlasses = {},
                )
            }
        }
        val toggle = composeRule.onNodeWithTag("gomode-show-notifications-on-glasses")
        toggle.performScrollTo().assertIsOn()
        composeRule.runOnIdle { active.value = true }
        toggle.performScrollTo().assertIsEnabled().performClick()
        composeRule.waitUntil { !repository.settings.value.showNotificationsOnGlasses }
        toggle.performScrollTo().assertIsOff()
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil { reopened.settings.value.loadState == SettingsLoadState.Ready }
        assertFalse(reopened.settings.value.showNotificationsOnGlasses)
    }

    @Test
    fun withoutAServiceASavedAllInOneSetupAsksForAService() {
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        runBlocking {
            repository.updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(mode = VoiceSetupMode.ALL_IN_ONE))
            }
        }
        showSettings(repository) { false }
        composeRule.onNodeWithTag("gomode-voice-setup-all-in-one").performScrollTo().assertIsSelected()
        composeRule
            .onNodeWithTag(
                "gomode-all-in-one-no-service",
            ).assertTextContains(english(R.string.settings_all_in_one_no_service))
        composeRule.onNodeWithTag("gomode-voice-setup-separate-stages").assertIsEnabled()
    }

    @Test
    fun withoutAServiceTheFollowedSetupShowsDeviceStagesAndLocksDuringASession() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        showSettings(repository) { active.value }
        // Without a gateway, the followed setup shows the device stages its first edit saves.
        val allInOne = composeRule.onNodeWithTag("gomode-voice-setup-all-in-one")
        val separate = composeRule.onNodeWithTag("gomode-voice-setup-separate-stages")
        allInOne.performScrollTo().assertIsNotSelected().assertIsNotEnabled()
        separate.assertIsSelected().assertIsEnabled()
        chosen("gomode-recognition").assertTextContains(english(R.string.settings_local))
        // No service lists no gateway model to fall back to, so no language model is checked.
        composeRule
            .onAllNodes(
                hasAnyAncestor(hasTestTag("gomode-language-model")) and isSelected(),
            ).assertCountEquals(0)
        chosen("gomode-speech").assertTextContains(english(R.string.settings_local))
        composeRule.onNodeWithTag("gomode-device-speech-rate").performScrollTo().assertTextContains("1×")
        assertEquals(VoiceSetupMode.FOLLOW_GATEWAY, repository.settings.value.voiceSetup.mode)
        composeRule.onNodeWithTag("gomode-speech-device").performScrollTo().assertIsSelected()
        composeRule.onNodeWithTag("gomode-speech-device").performScrollTo().performClick()
        assertEquals(VoiceSetupMode.FOLLOW_GATEWAY, repository.settings.value.voiceSetup.mode)
        composeRule.onNodeWithTag("gomode-model-GEMMA_4_E2B").performScrollTo().performClick()
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil {
            reopened.settings.value.voiceSetup.let {
                it.mode == VoiceSetupMode.SEPARATE_STAGES &&
                    it.deviceSpeech &&
                    it.languageModel == VoiceLanguageModel.LOCAL_LLM
            }
        }
        separate.performScrollTo().assertIsSelected()

        composeRule.runOnIdle { active.value = true }
        separate.performScrollTo().assertIsSelected().assertIsNotEnabled()
        for (tag in listOf("gomode-recognition", "gomode-language-model", "gomode-speech")) {
            composeRule.onNodeWithTag(tag).performScrollTo()
            composeRule.onAllNodes(hasAnyAncestor(hasTestTag(tag)) and hasClickAction()).assertAll(isNotEnabled())
        }
    }

    @Test
    fun deviceSpeakingSpeedPersistsAndLocksDuringASession() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        showSettings(repository) { active.value }
        composeRule
            .onNodeWithTag("gomode-device-speech-rate")
            .performScrollTo()
            .assertTextContains("1×")
            .performClick()
        composeRule.onNodeWithTag("gomode-device-speech-rate-1.0").assertIsSelected()
        // A held write keeps the picker disabled while it saves, as a slow disk does.
        val saving = CompletableDeferred<Unit>()
        store.beforeWrite = { saving.await() }
        composeRule.onNodeWithTag("gomode-device-speech-rate-1.25").assertIsNotSelected().performClick()
        composeRule.onNodeWithTag("gomode-device-speech-rate").assertIsNotEnabled()
        saving.complete(Unit)
        composeRule.waitUntil { repository.settings.value.voiceSetup.deviceSpeechRate == 1.25f }
        composeRule.onNodeWithTag("gomode-device-speech-rate").assertTextContains("1.25×")
        // After a save, reselecting the current speed closes the menu without saving.
        composeRule.onNodeWithTag("gomode-device-speech-rate").performScrollTo().performClick()
        composeRule.onNodeWithTag("gomode-device-speech-rate-1.25").assertIsSelected().performClick()
        composeRule.onNodeWithTag("gomode-device-speech-rates").assertDoesNotExist()
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil { reopened.settings.value.voiceSetup.deviceSpeechRate == 1.25f }

        composeRule.runOnIdle { active.value = true }
        composeRule.onNodeWithTag("gomode-device-speech-rate").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun localSpeakingVoiceListsTheLanguageVoicesAfterTheDefaultAndPersists() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        val us = Voice("en-us-x-one", Locale.US, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
        val gb = Voice("en-gb-x-two", Locale.UK, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
        val french = Voice("fr-fr-x-three", Locale.FRANCE, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
        val missing =
            Voice(
                "en-us-x-missing",
                Locale.US,
                Voice.QUALITY_HIGH,
                Voice.LATENCY_NORMAL,
                false,
                setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED),
            )
        listOf(us, gb, french, missing).forEach(ShadowTextToSpeech::addVoice)
        showSettings(repository) { active.value }
        val picker = composeRule.onNodeWithTag("gomode-device-speaking-voice")
        // The picker waits for the engine's voices.
        picker.performScrollTo().assertTextContains(english(R.string.settings_local_default)).assertIsNotEnabled()
        initializeTextToSpeech()
        composeRule.waitUntil { runCatching { picker.assertIsEnabled() }.isSuccess }
        // Speaking voice sits between Speech and Speaking speed, as on web.
        val tops =
            listOf("gomode-speech", "gomode-device-speaking-voice", "gomode-device-speech-rate").map {
                composeRule
                    .onNodeWithTag(it)
                    .fetchSemanticsNode()
                    .positionInRoot.y
            }
        assertEquals(tops.sorted(), tops)

        picker.performClick()
        val items =
            composeRule
                .onAllNodes(hasAnyAncestor(hasTestTag("gomode-device-speaking-voices")) and hasClickAction())
                .fetchSemanticsNodes()
                .map { it.config[SemanticsProperties.TestTag] }
        assertEquals(
            listOf(
                "gomode-device-speaking-voice-default",
                "gomode-device-speaking-voice-en-gb-x-two",
                "gomode-device-speaking-voice-en-us-x-one",
            ),
            items,
        )
        composeRule.onNodeWithTag("gomode-device-speaking-voice-default").assertIsSelected()
        composeRule
            .onNodeWithTag("gomode-device-speaking-voice-en-us-x-one")
            .assertTextContains("en-us-x-one (en-US)")
            .performClick()
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil { reopened.settings.value.voiceSetup.deviceSpeechVoice == "en-us-x-one" }
        picker.assertTextContains("en-us-x-one (en-US)").performClick()
        composeRule.onNodeWithTag("gomode-device-speaking-voice-en-us-x-one").assertIsSelected()
        composeRule.onNodeWithTag("gomode-device-speaking-voice-default").assertIsNotSelected()
        composeRule.onNodeWithTag("gomode-device-speaking-voice-en-us-x-one").performClick()

        // A voice outside the voice language shows as the default speech uses; the saved name stays.
        runBlocking { repository.updateVoiceLanguageTag("fr-CA") }
        picker.performScrollTo().assertTextContains(english(R.string.settings_local_default)).performClick()
        assertEquals("en-us-x-one", repository.settings.value.voiceSetup.deviceSpeechVoice)
        composeRule.onNodeWithTag("gomode-device-speaking-voice-default").assertIsSelected()
        composeRule.onNodeWithTag("gomode-device-speaking-voice-fr-fr-x-three").assertIsNotSelected().performClick()
        composeRule.waitUntil { repository.settings.value.voiceSetup.deviceSpeechVoice == "fr-fr-x-three" }

        composeRule.runOnIdle { active.value = true }
        picker.performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun withoutAServiceTheGatewayLanguageModelAsksForAServiceOrALocalModel() {
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        showSettings(repository) { false }
        val hint = composeRule.onNodeWithTag("gomode-language-model-hint")
        hint.performScrollTo().assertTextContains(english(R.string.settings_language_model_hint))
        composeRule
            .onNodeWithTag("gomode-language-model")
            .assertContentDescriptionEquals(
                "${english(R.string.settings_language_model)}. ${english(R.string.settings_language_model_hint)}",
            )
        composeRule.onNodeWithTag("gomode-model-GEMMA_4_E2B").performScrollTo().performClick()
        composeRule.waitUntil {
            repository.settings.value.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.LOCAL_LLM
        }
        hint.assertDoesNotExist()
    }

    @Test
    fun hintsAndDisplaySwitchLabelsAlignWithFieldLabelsAndTheLastSettingClearsTheNavigationBar() {
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        showSettings(repository) { false }
        val navigationBar = 48
        composeRule.runOnUiThread {
            val content = composeRule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            val insets =
                WindowInsetsCompat
                    .Builder()
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navigationBar))
                    .build()
            ViewCompat.dispatchApplyWindowInsets(content, insets)
        }
        val field =
            composeRule
                .onNodeWithText(
                    english(R.string.settings_voice_language),
                    useUnmergedTree = true,
                ).performScrollTo()
                .fetchSemanticsNode()
        val reasoning =
            composeRule
                .onNodeWithText(english(R.string.settings_show_reasoning), useUnmergedTree = true)
                .performScrollTo()
                .fetchSemanticsNode()
        assertEquals(field.positionInRoot.x, reasoning.positionInRoot.x, 0.5f)
        composeRule
            .onNodeWithTag(
                "gomode-voice-language",
            ).assertContentDescriptionEquals(english(R.string.settings_voice_language))
        val screen = composeRule.onNodeWithTag("gomode-settings")
        screen.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, Float.MAX_VALUE) }
        val credits = composeRule.onNodeWithTag("gomode-credits").fetchSemanticsNode()
        val creditsBottom = credits.positionInRoot.y + credits.size.height
        val screenBottom = screen.fetchSemanticsNode().boundsInRoot.bottom
        assertTrue(
            "Credits end at $creditsBottom, inside the navigation bar above $screenBottom",
            creditsBottom <= screenBottom - navigationBar,
        )
    }

    private fun initializeTextToSpeech() {
        composeRule.waitUntil { ShadowTextToSpeech.getLastTextToSpeechInstance() != null }
        composeRule.runOnUiThread {
            val engine = checkNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance())
            shadowOf(engine).onInitListener.onInit(TextToSpeech.SUCCESS)
        }
    }

    @Test
    fun languageCannotChangeDuringAnActiveSession() {
        val active = mutableStateOf(true)
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            MaterialTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = active.value,
                    onDone = {},
                    onOpenGlasses = {},
                )
            }
        }
        composeRule.onNodeWithTag("gomode-voice-language").performScrollTo().assertIsNotEnabled()
        composeRule.runOnIdle { active.value = false }
        composeRule
            .onNodeWithTag("gomode-voice-language")
            .performScrollTo()
            .assertIsEnabled()
            .performTextReplacement("fr-CA")
        composeRule.waitUntil { repository.settings.value.voiceLanguageTag == "fr-CA" }
        composeRule.runOnIdle { active.value = true }
        composeRule.onNodeWithTag("gomode-voice-language").assertIsNotEnabled()
    }

    @Test
    fun servicesCannotBeAddedOrDeletedDuringASession() {
        val active = mutableStateOf(false)
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        val id = runBlocking { repository.addService("Quick", "https://quick.example.net") }
        showSettings(repository) { active.value }
        val add = composeRule.onNodeWithTag("gomode-add-service")
        val delete = composeRule.onNodeWithTag("gomode-delete-service-$id")

        // A session that starts while deletion asks for confirmation closes the dialog.
        delete.performClick()
        composeRule.onNodeWithTag("gomode-confirm-delete-service").assertExists()
        composeRule.runOnIdle { active.value = true }
        composeRule.onNodeWithTag("gomode-confirm-delete-service").assertDoesNotExist()
        add.assertIsNotEnabled()
        delete.assertIsNotEnabled()
        composeRule.onNodeWithText(english(R.string.settings_end_session_to_edit_services)).assertExists()

        // A draft opened before the session cannot be created until it ends.
        composeRule.runOnIdle { active.value = false }
        add.performClick()
        composeRule.onNodeWithTag("gomode-service-url").performTextReplacement("https://second.example.net")
        val create = composeRule.onNodeWithTag("gomode-create-service")
        create.assertIsEnabled()
        composeRule.runOnIdle { active.value = true }
        create.assertIsNotEnabled()
        composeRule.runOnIdle { active.value = false }
        create.performClick()
        composeRule.waitUntil { repository.settings.value.services.size == 2 }
    }

    @Test
    fun anAddressWithAnInvalidPortCannotBeCreated() {
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        showSettings(repository) { false }
        // Without a service, Settings opens with the new service editor.
        composeRule.onNodeWithTag("gomode-service-url").performTextReplacement("http://10.0.2.2:99999")
        composeRule.onNodeWithText(english(R.string.settings_invalid_service_url)).assertExists()
        composeRule.onNodeWithTag("gomode-create-service").assertIsNotEnabled()
    }

    @Test
    fun backFlushesLanguageWithoutWaitingForAutosave() =
        backFlushesLanguage { composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() } }

    @Test
    fun backArrowFlushesLanguageWithoutWaitingForAutosave() =
        backFlushesLanguage { composeRule.onNodeWithTag("gomode-settings-back").performClick() }

    @Test
    fun backArrowIsAbsentWithoutAService() {
        val repository = SettingsRepository(MemoryPreferences(), settingsScope)
        showSettings(repository) { false }
        composeRule.onNodeWithTag("gomode-settings-back").assertDoesNotExist()
    }

    private fun backFlushesLanguage(back: () -> Unit) {
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        val id = runBlocking { repository.addService("Service", "https://example.test") }
        composeRule.waitUntil { repository.settings.value.activeServiceId == id }
        var closed = false
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            MaterialTheme {
                SettingsScreen(
                    settings,
                    repository,
                    false,
                    { closed = true },
                    {},
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                )
            }
        }
        composeRule.onNodeWithTag("gomode-voice-language").performScrollTo().performTextReplacement("fr-CA")
        back()
        composeRule.waitUntil { closed }
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil { reopened.settings.value.voiceLanguageTag == "fr-CA" }
    }

    @Test
    fun onDeviceLanguageModelsSaveSelectionAndDisableDuringAnActiveSession() {
        val active = mutableStateOf(false)
        val store = MemoryPreferences()
        val repository = SettingsRepository(store, settingsScope)
        showSettings(repository) { active.value }
        val languageModel = composeRule.onNodeWithTag("gomode-language-model")

        languageModel.performScrollTo()
        composeRule.onNode(hasText(english(R.string.settings_local)) and isHeading()).assertExists()
        for (model in LocalLlmModel.entries) {
            composeRule
                .onNodeWithTag("gomode-model-${model.name}")
                .performScrollTo()
                .assertTextContains(model.label)
                .performClick()
            composeRule.waitUntil {
                repository.settings.value.let {
                    it.localLlmModel == model && it.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.LOCAL_LLM
                }
            }
            chosen("gomode-language-model").assertTextContains(model.label)
            composeRule.onNodeWithTag("gomode-model-download-status").performScrollTo().assertExists()
        }
        composeRule.onNodeWithTag("gomode-model-LFM_3_1_7B_32K").performScrollTo().assertIsSelected()
        composeRule
            .onNodeWithTag("gomode-model-GEMMA_4_E2B")
            .performScrollTo()
            .assertIsNotSelected()
            .performClick()
        composeRule.waitUntil { repository.settings.value.localLlmModel == LocalLlmModel.GEMMA_4_E2B }
        val reopened = SettingsRepository(store, settingsScope)
        composeRule.waitUntil {
            reopened.settings.value.let {
                it.localLlmModel == LocalLlmModel.GEMMA_4_E2B &&
                    it.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.LOCAL_LLM
            }
        }

        composeRule.runOnIdle { active.value = true }
        composeRule.onNodeWithTag("gomode-model-GEMMA_4_E2B").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("gomode-model-download").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun chipsReadAsRadioButtons() {
        showSettings(SettingsRepository(MemoryPreferences(), settingsScope)) { false }
        composeRule
            .onNodeWithTag("gomode-speech-device")
            .performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
    }

    @Test
    @Config(qualifiers = "w1000dp-h700dp")
    fun wideSettingsPlaceTheStagesSideBySide() {
        showSettings(SettingsRepository(MemoryPreferences(), settingsScope)) { false }
        val recognition = composeRule.onNodeWithTag("gomode-recognition").getBoundsInRoot()
        val speech = composeRule.onNodeWithTag("gomode-speech").getBoundsInRoot()
        assertEquals(recognition.top, speech.top)
        assertTrue(speech.left > recognition.right)
    }

    @Test
    fun narrowSettingsStackTheStages() {
        showSettings(SettingsRepository(MemoryPreferences(), settingsScope)) { false }
        val recognition = composeRule.onNodeWithTag("gomode-recognition").getBoundsInRoot()
        val speech = composeRule.onNodeWithTag("gomode-speech").getBoundsInRoot()
        assertEquals(recognition.left, speech.left)
        assertTrue(speech.top > recognition.bottom)
    }

    /** The checked chip of the chip group tagged [field]. */
    private fun chosen(field: String): SemanticsNodeInteraction =
        composeRule.onNode(hasAnyAncestor(hasTestTag(field)) and isSelected()).performScrollTo()

    private fun showSettings(
        repository: SettingsRepository,
        active: () -> Boolean,
    ) {
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            MaterialTheme {
                SettingsScreen(
                    settings = settings,
                    settingsRepository = repository,
                    edits = rememberSettingsEdits(repository),
                    serviceSettings = null,
                    voiceSessionActive = active(),
                    onDone = {},
                    onOpenGlasses = {},
                )
            }
        }
    }
}
