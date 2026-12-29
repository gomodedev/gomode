// Exercises the gateway voice setup: discovery, each stage combination, the on-device constraint, and errors.
package com.fghbuild.gomode

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.fghbuild.gomode.data.GatewayVoiceSetup
import com.fghbuild.gomode.data.LocalLlmModel
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStage
import com.fghbuild.gomode.data.SpeechStageLocation.DEVICE
import com.fghbuild.gomode.data.SpeechStageLocation.GATEWAY
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.data.VoiceSetupPreference
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.settings.ServiceStatus
import com.fghbuild.gomode.ui.settings.SettingsScreen
import com.fghbuild.gomode.ui.settings.rememberSettingsEdits
import com.fghbuild.gomode.voice.GatewayVoiceChoices
import com.fghbuild.gomode.voice.VoiceIssue
import com.fghbuild.gomode.voice.VoiceIssueKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import com.fghbuild.gomode.sdk.v1.Settings as ServiceSettings

@RunWith(RobolectricTestRunner::class)
class VoiceChoicesSettingsTest {
    @get:Rule
    val composeRule = LoadTolerantComposeRule()

    // Publishes settings on the compose rule's test scheduler, whose current tasks its waits run. runTest only runs
    // the bodies' writes, which never wait for publication.
    private val settingsScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(composeRule.mainClock.scheduler))

    @After
    fun tearDown() {
        settingsScope.cancel()
    }

    // The service settings the shell fetched, which name the fixture as the voice gateway.
    private val manifest =
        Json.decodeFromString<ServiceSettings>(
            """
            {"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,
            "toolGroups":[],"voiceGateway":{"required":false,"url":"/"}}}
            """.trimIndent(),
        )

    // Two native audio models beside two composable language models with every stage ownership.
    private val catalog =
        """
        {"choices":[
        {"id":"live","label":"Gemini Live","transports":["webrtc"],"voices":[{"name":"Kore"},{"name":"Orus"}]},
        {"id":"mini","label":"Realtime Mini","transports":["webrtc"]},
        {"id":"llm","label":"Gateway LLM","transports":["text","webrtc"],"composable":true,"speechModes":[
        {"input":"client","output":"client"},{"input":"client","output":"gateway"},
        {"input":"gateway","output":"client"},{"input":"gateway","output":"gateway"}]},
        {"id":"other","label":"Other LLM","transports":["text","webrtc"],"composable":true,"speechModes":[
        {"input":"client","output":"client"},{"input":"client","output":"gateway"},
        {"input":"gateway","output":"client"},{"input":"gateway","output":"gateway"}]}],
        "defaults":[{"transport":"text","id":"llm"},{"transport":"webrtc","id":"live"}],
        "recognitionModels":[{"id":"whisper","label":"Whisper"},{"id":"parakeet","label":"Parakeet"}],
        "synthesisModels":[{"id":"kokoro","label":"Kokoro"},{"id":"piper","label":"Piper"}]}
        """.trimIndent()

    private val gatewayStages =
        VoiceSetupPreference(
            mode = VoiceSetupMode.SEPARATE_STAGES,
            recognition = GATEWAY,
            speech = SpeechOutput.GATEWAY,
        )

    @Test
    fun followingTheGatewayShowsTheResolvedSetupUntilAnExplicitPick() =
        runTest {
            gatewayFixture().use { server ->
                server.start()
                val base = server.url("/").toString().trimEnd('/')
                val store = MemoryPreferences()
                val repository = SettingsRepository(store, settingsScope)
                repository.addService("Choices fixture", base)
                composeRule.waitUntil { repository.settings.value.activeServiceURL == base }
                val active = mutableStateOf(false)
                server.respond(MockResponse().setResponseCode(503))
                show(repository, active = { active.value })
                waitForTag("gomode-voice-choices-retry")
                // The gateway's URL and version show even when its choices fail.
                composeRule.waitUntil {
                    composeRule.onAllNodes(hasText("$base · v0.7.1")).fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("gomode-voice-gateway").performScrollTo().assertTextEquals("$base · v0.7.1")
                // A followed setup is unknown without the catalog: neither option is selected or selectable.
                for (tag in listOf("gomode-voice-setup-all-in-one", "gomode-voice-setup-separate-stages")) {
                    composeRule.onNodeWithTag(tag).assertIsNotSelected().assertIsNotEnabled()
                }
                composeRule.onNodeWithTag("gomode-language-model").assertDoesNotExist()
                server.respond(MockResponse().setBody(catalog))
                composeRule.onNodeWithTag("gomode-voice-choices-retry").performScrollTo().performClick()
                waitForTag("gomode-voice-model")

                // The gateway's WebRTC default is a native audio model, so the setup shows as all-in-one.
                composeRule.onNodeWithTag("gomode-voice-setup-all-in-one").assertIsSelected()
                chosen("gomode-voice-model").assertTextContains("Gemini Live")
                composeRule.onNodeWithTag("gomode-recognition").assertDoesNotExist()
                composeRule.onNodeWithTag("gomode-device-speech-rate").assertDoesNotExist()
                assertEquals(VoiceSetupMode.FOLLOW_GATEWAY, repository.settings.value.voiceSetup.mode)

                // The speaking voice marks its current value and reports a failed save under itself.
                // Saving one pins the setup to the model it belongs to.
                val voice = composeRule.onNodeWithTag("gomode-speaking-voice")
                voice.performScrollTo().assertTextContains(english(R.string.settings_provider_default)).performClick()
                composeRule.onNodeWithTag("gomode-speaking-voice-default").assertIsSelected()
                composeRule.runOnIdle { store.beforeWrite = { throw IOException("Fixture write failure") } }
                composeRule.onNodeWithTag("gomode-speaking-voice-Kore").assertIsNotSelected().performClick()
                waitForTag("gomode-speaking-voice-save-error")
                voice.assertTextContains(english(R.string.settings_provider_default))
                assertEquals(VoiceSetupMode.FOLLOW_GATEWAY, repository.settings.value.voiceSetup.mode)
                composeRule.runOnIdle { store.beforeWrite = {} }
                voice.performClick()
                composeRule.onNodeWithTag("gomode-speaking-voice-Kore").performClick()
                composeRule.waitUntil {
                    repository.settings.value.speakingVoices[base]
                        ?.get("live") == "Kore"
                }
                assertEquals(VoiceSetupMode.ALL_IN_ONE, repository.settings.value.voiceSetup.mode)
                assertEquals(GatewayVoiceSetup(allInOneChoiceID = "live"), repository.settings.value.gateway(base))
                composeRule.onNodeWithTag("gomode-speaking-voice-save-error").assertDoesNotExist()
                voice.assertTextContains("Kore").performClick()
                composeRule.onNodeWithTag("gomode-speaking-voice-Kore").assertIsSelected().performClick()
                // After a save, reselecting the current voice closes the menu.
                composeRule.onNodeWithTag("gomode-speaking-voices").assertDoesNotExist()

                // All-in-one lists only native audio models.
                composeRule.onNodeWithTag("gomode-voice-model").performScrollTo()
                composeRule.onNodeWithTag("gomode-voice-choice-live").performScrollTo().assertIsSelected()
                composeRule.onNodeWithTag("gomode-voice-choice-llm").assertDoesNotExist()
                composeRule.onNodeWithTag("gomode-voice-choice-mini").performScrollTo().performClick()
                composeRule.waitUntil {
                    repository.settings.value.gateway(base) == GatewayVoiceSetup(allInOneChoiceID = "mini")
                }
                chosen("gomode-voice-model").assertTextContains("Realtime Mini")
                composeRule.onNodeWithTag("gomode-speaking-voice").assertDoesNotExist()

                composeRule.runOnIdle { active.value = true }
                composeRule.onNodeWithTag("gomode-voice-setup-all-in-one").assertIsSelected().assertIsNotEnabled()
                composeRule.onNodeWithTag("gomode-voice-setup-separate-stages").assertIsNotEnabled()
                composeRule.onNodeWithTag("gomode-voice-choice-mini").performScrollTo().assertIsNotEnabled()
                assertEquals(2, server.discoveryRequests)
            }
        }

    @Test
    fun separateStagesComposeEveryStageOwnerAndSwitchingRestoresTheOtherMode() =
        runTest {
            gatewayFixture().use { server ->
                server.start()
                val base = server.url("/").toString().trimEnd('/')
                val store = MemoryPreferences()
                val repository = SettingsRepository(store, settingsScope)
                repository.addService("Choices fixture", base)
                composeRule.waitUntil { repository.settings.value.activeServiceURL == base }
                server.respond(MockResponse().setBody(catalog))
                show(repository)
                waitForTag("gomode-voice-model")

                // Leaving a followed all-in-one setup keeps its model for a switch back.
                composeRule.onNodeWithTag("gomode-voice-setup-separate-stages").performClick()
                composeRule.waitUntil { repository.settings.value.voiceSetup.mode == VoiceSetupMode.SEPARATE_STAGES }
                assertEquals(
                    "live",
                    repository.settings.value
                        .gateway(base)
                        .allInOneChoiceID,
                )

                // Device recognition and speech: the gateway's text default runs the language model.
                chosen("gomode-recognition").assertTextContains(english(R.string.settings_local))
                chosen("gomode-language-model").assertTextContains("Gateway LLM")
                chosen("gomode-speech").assertTextContains(english(R.string.settings_local))
                stage("gomode-device-speech-rate").assertTextContains("1×")
                composeRule.onNodeWithTag("gomode-speaking-voice").assertDoesNotExist()

                // Gateway recognition with device speech.
                pick("gomode-recognition", "gomode-recognition-model-parakeet")
                composeRule.waitUntil { repository.settings.value.voiceSetup.recognition == GATEWAY }
                assertEquals(
                    "parakeet",
                    repository.settings.value
                        .gateway(base)
                        .recognitionModelID,
                )
                chosen("gomode-recognition").assertTextContains("Parakeet")
                stage("gomode-device-speech-rate").assertIsEnabled()

                // Gateway recognition and speech.
                pick("gomode-speech", "gomode-speech-model-piper")
                composeRule.waitUntil { repository.settings.value.voiceSetup.speech == SpeechOutput.GATEWAY }
                assertEquals(
                    "piper",
                    repository.settings.value
                        .gateway(base)
                        .synthesisModelID,
                )
                chosen("gomode-speech").assertTextContains("Piper")
                composeRule.onNodeWithTag("gomode-device-speech-rate").assertDoesNotExist()

                // Off speech plays nothing, so the speaking voice and speed pickers hide.
                pick("gomode-speech", "gomode-speech-off")
                composeRule.waitUntil { repository.settings.value.voiceSetup.speech == SpeechOutput.OFF }
                chosen("gomode-speech").assertTextContains(english(R.string.settings_speech_off))
                composeRule.onNodeWithTag("gomode-speaking-voice").assertDoesNotExist()
                composeRule.onNodeWithTag("gomode-device-speech-rate").assertDoesNotExist()
                pick("gomode-speech", "gomode-speech-model-piper")
                composeRule.waitUntil { repository.settings.value.voiceSetup.speech == SpeechOutput.GATEWAY }

                // Device recognition with gateway speech.
                composeRule.onNodeWithTag("gomode-recognition-model-parakeet").performScrollTo().assertIsSelected()
                // A held write keeps the pickers disabled while it saves, as a slow disk does.
                val saving = CompletableDeferred<Unit>()
                store.beforeWrite = { saving.await() }
                composeRule
                    .onNodeWithTag(
                        "gomode-recognition-device",
                    ).performScrollTo()
                    .assertIsNotSelected()
                    .performClick()
                composeRule.onNodeWithTag("gomode-recognition-model-parakeet").performScrollTo().assertIsNotEnabled()
                saving.complete(Unit)
                composeRule.waitUntil { repository.settings.value.voiceSetup.recognition == DEVICE }
                chosen("gomode-recognition").assertTextContains(english(R.string.settings_local))
                // After a save, reselecting the current stage keeps it.
                composeRule
                    .onNodeWithTag(
                        "gomode-recognition-device",
                    ).performScrollTo()
                    .assertIsSelected()
                    .performClick()
                composeRule.onNodeWithTag("gomode-recognition-device").performScrollTo().assertIsSelected()
                chosen("gomode-speech").assertTextContains("Piper")

                pick("gomode-language-model", "gomode-voice-choice-other")
                composeRule.waitUntil {
                    repository.settings.value
                        .gateway(base)
                        .separateStagesChoiceID == "other"
                }
                chosen("gomode-language-model").assertTextContains("Other LLM")
                val separate = repository.settings.value.voiceSetup

                composeRule.onNodeWithTag("gomode-voice-setup-all-in-one").performScrollTo().performClick()
                composeRule.waitUntil { repository.settings.value.voiceSetup.mode == VoiceSetupMode.ALL_IN_ONE }
                chosen("gomode-voice-model").assertTextContains("Gemini Live")
                composeRule.onNodeWithTag("gomode-language-model").assertDoesNotExist()

                composeRule.onNodeWithTag("gomode-voice-setup-separate-stages").performScrollTo().performClick()
                composeRule.waitUntil { repository.settings.value.voiceSetup.mode == VoiceSetupMode.SEPARATE_STAGES }
                assertEquals(separate, repository.settings.value.voiceSetup)
                chosen("gomode-recognition").assertTextContains(english(R.string.settings_local))
                chosen("gomode-language-model").assertTextContains("Other LLM")
                chosen("gomode-speech").assertTextContains("Piper")
                assertEquals(
                    GatewayVoiceSetup(
                        allInOneChoiceID = "live",
                        separateStagesChoiceID = "other",
                        recognitionModelID = "parakeet",
                        synthesisModelID = "piper",
                    ),
                    repository.settings.value.gateway(base),
                )
            }
        }

    @Test
    fun onDeviceLanguageModelsRequireDeviceStagesAndKeepGatewaySelections() =
        runTest {
            gatewayFixture().use { server ->
                server.start()
                val base = server.url("/").toString().trimEnd('/')
                val repository = SettingsRepository(MemoryPreferences(), settingsScope)
                repository.addService("Choices fixture", base)
                composeRule.waitUntil { repository.settings.value.activeServiceURL == base }
                repository.updateSpeechModel(base, SpeechStage.SYNTHESIS, "piper") {
                    it.copy(preference = gatewayStages)
                }
                server.respond(MockResponse().setBody(catalog))
                show(repository)
                waitForTag("gomode-recognition")
                chosen("gomode-recognition").assertTextContains("Whisper")
                chosen("gomode-speech").assertTextContains("Piper")
                composeRule.onNodeWithTag("gomode-model-download-status").assertDoesNotExist()

                composeRule.onNodeWithTag("gomode-voice-choice-llm").performScrollTo().assertIsSelected()
                composeRule.onNodeWithTag("gomode-voice-choice-live").assertDoesNotExist()
                composeRule
                    .onNodeWithTag(
                        "gomode-model-GEMMA_4_E4B",
                    ).performScrollTo()
                    .assertIsNotSelected()
                    .performClick()
                composeRule.waitUntil { repository.settings.value.localLlmModel == LocalLlmModel.GEMMA_4_E4B }
                val local = repository.settings.value.voiceSetup
                assertEquals(VoiceLanguageModel.LOCAL_LLM, local.languageModel)
                // The saved gateway stages stay for a later gateway language model.
                assertEquals(GATEWAY, local.recognition)
                assertEquals(SpeechOutput.GATEWAY, local.speech)

                chosen("gomode-language-model").assertTextContains("Gemma 4 E4B")
                stage("gomode-model-download-status").assertExists()
                chosen("gomode-recognition").assertTextContains(english(R.string.settings_local))
                composeRule.onNodeWithTag("gomode-recognition-device").performScrollTo().assertIsSelected()
                composeRule.onNodeWithTag("gomode-recognition-model-whisper").performScrollTo().assertIsNotEnabled()
                composeRule.onNodeWithTag("gomode-recognition-device").performScrollTo().performClick()
                chosen("gomode-speech").assertTextContains(english(R.string.settings_local))
                composeRule.onNodeWithTag("gomode-speech-model-piper").performScrollTo().assertIsNotEnabled()
                composeRule.onNodeWithTag("gomode-speech-device").performScrollTo().performClick()
                stage("gomode-device-speech-rate").assertIsEnabled()
                assertEquals(local, repository.settings.value.voiceSetup)

                pick("gomode-language-model", "gomode-voice-choice-llm")
                composeRule.waitUntil {
                    repository.settings.value.voiceSetup.languageModel == VoiceLanguageModel.GATEWAY
                }
                chosen("gomode-recognition").assertTextContains("Whisper")
                chosen("gomode-speech").assertTextContains("Piper")
            }
        }

    @Test
    fun aSynthesisModelWithoutVoicesOffersNoPicker() =
        runTest {
            gatewayFixture().use { server ->
                server.start()
                val base = server.url("/").toString().trimEnd('/')
                val repository = SettingsRepository(MemoryPreferences(), settingsScope)
                repository.addService("Choices fixture", base)
                composeRule.waitUntil { repository.settings.value.activeServiceURL == base }
                repository.updateSavedVoiceSetup(base) { it.copy(preference = gatewayStages) }
                repository.updateVoiceLanguageTag("fr-CA")
                val voiced =
                    catalog.replace(
                        """{"id":"kokoro","label":"Kokoro"}""",
                        """{"id":"kokoro","label":"Kokoro","voices":[{"name":"French","language":"fr"}]}""",
                    )
                server.respond(MockResponse().setBody(voiced))
                show(repository)
                waitForTag("gomode-speaking-voice")

                // A synthesis model without voices offers no picker.
                pick("gomode-speech", "gomode-speech-model-piper")
                composeRule.waitUntil {
                    composeRule.onAllNodes(hasTestTag("gomode-speaking-voice")).fetchSemanticsNodes().isEmpty()
                }
            }
        }

    @Test
    fun aWithdrawnFollowedChoiceShowsTheDefaultTheSessionUses() =
        runTest {
            gatewayFixture().use { server ->
                server.start()
                val base = server.url("/").toString().trimEnd('/')
                val repository = SettingsRepository(MemoryPreferences(), settingsScope)
                repository.addService("Choices fixture", base)
                composeRule.waitUntil { repository.settings.value.activeServiceURL == base }
                val withdrawn = GatewayVoiceSetup(followedChoiceID = "gone")
                repository.updateSavedVoiceSetup(base) { it.copy(gateway = withdrawn) }
                val gateway = GatewayVoiceChoices(base, catalogJson.decodeFromString(catalog))
                assertEquals("live", gateway.resolveSetup(repository.settings.value).choice.id)
                server.respond(MockResponse().setBody(catalog))
                show(repository)
                waitForTag("gomode-voice-model")

                // Settings shows the WebRTC default a session uses, without an error, and saves nothing.
                composeRule.onNodeWithTag("gomode-voice-setup-all-in-one").assertIsSelected()
                chosen("gomode-voice-model").assertTextContains("Gemini Live")
                composeRule.onNodeWithTag("gomode-voice-model-error").assertDoesNotExist()
                assertEquals("gone", gateway.savedSetup(repository.settings.value).followedChoiceID)
                pick("gomode-voice-model", "gomode-voice-choice-mini")
                composeRule.waitUntil { gateway.resolveSetup(repository.settings.value).choice.id == "mini" }
                assertEquals(VoiceSetupMode.ALL_IN_ONE, repository.settings.value.voiceSetup.mode)
            }
        }

    @Test
    fun errorsAppearUnderTheControlThatOwnsThem() =
        runTest {
            gatewayFixture().use { server ->
                server.start()
                val base = server.url("/").toString().trimEnd('/')
                val store = MemoryPreferences()
                val repository = SettingsRepository(store, settingsScope)
                repository.addService("Choices fixture", base)
                composeRule.waitUntil { repository.settings.value.activeServiceURL == base }
                // An on-device language model keeps its pickers when discovery fails.
                repository.updateSavedVoiceSetup(null) {
                    it.copy(preference = gatewayStages.withLanguageModel(VoiceLanguageModel.LOCAL_LLM))
                }
                server.respond(MockResponse().setResponseCode(503))
                val shown = mutableStateOf(true)
                show(repository, shown = { shown.value })
                waitForTag("gomode-voice-choices-retry")
                chosen("gomode-language-model").assertTextContains("Gemma 4 E2B")
                chosen("gomode-recognition").assertTextContains(english(R.string.settings_local))

                // A gateway language model needs the catalog, so the failure replaces the pickers.
                repository.updateSavedVoiceSetup(null) {
                    it.copy(preference = it.preference.withLanguageModel(VoiceLanguageModel.GATEWAY))
                }
                composeRule.waitUntil {
                    composeRule.onAllNodes(hasTestTag("gomode-language-model")).fetchSemanticsNodes().isEmpty()
                }
                server.respond(MockResponse().setBody(catalog))
                composeRule.onNodeWithTag("gomode-voice-choices-retry").performScrollTo().performClick()
                waitForTag("gomode-language-model")

                // Withdrawn selections show the defaults sessions use, without an error.
                // Settings publish on another dispatcher: wait for each save before the next pick.
                pick("gomode-speech", "gomode-speech-model-piper")
                awaitSelected("gomode-speech-model-piper")
                pick("gomode-language-model", "gomode-voice-choice-other")
                awaitSelected("gomode-voice-choice-other")
                repository.updateSpeechModel(base, SpeechStage.SYNTHESIS, "removed") { it }
                repository.updateVoiceChoice(base, "gone") { it }
                composeRule.waitUntil {
                    repository.settings.value.gatewayVoiceSetups.values.any {
                        it.synthesisModelID == "removed" && it.separateStagesChoiceID == "gone"
                    }
                }
                chosen("gomode-speech").assertTextContains("Kokoro")
                chosen("gomode-language-model").assertTextContains("Gateway LLM")
                listOf("gomode-speech-error", "gomode-language-model-error", "gomode-recognition-error").forEach {
                    composeRule.onNodeWithTag(it).assertDoesNotExist()
                }

                // A failed save stays under its control until a later save succeeds.
                composeRule.runOnIdle { store.beforeWrite = { throw IOException("Fixture write failure") } }
                pick("gomode-recognition", "gomode-recognition-model-parakeet")
                waitForTag("gomode-recognition-error")
                stage(
                    "gomode-recognition-error",
                ).assertTextContains(english(R.string.failed_save_recognition), substring = true)
                composeRule.onNodeWithTag("gomode-speech-error").assertDoesNotExist()
                // The voice panel lists the field's problem only while settings are closed.
                val issues = (RuntimeEnvironment.getApplication() as GoModeApplication).voiceIssues
                assertEquals(
                    listOf(VoiceIssueKey.SAVE_RECOGNITION),
                    issues.state.value.entries
                        .map { it.key },
                )
                assertEquals(emptyList<VoiceIssue>(), issues.state.value.listed)
                composeRule.runOnIdle { shown.value = false }
                composeRule.waitForIdle()
                assertEquals(
                    listOf(VoiceIssueKey.SAVE_RECOGNITION),
                    issues.state.value.listed
                        .map { it.key },
                )
                server.respond(MockResponse().setBody(catalog))
                composeRule.runOnIdle { shown.value = true }
                waitForTag("gomode-recognition-error")
                assertEquals(emptyList<VoiceIssue>(), issues.state.value.listed)
                composeRule.onNodeWithTag("gomode-voice-setup-all-in-one").performScrollTo().performClick()
                waitForTag("gomode-voice-setup-error")
                composeRule.onNodeWithTag("gomode-recognition-error").assertDoesNotExist()
                composeRule.runOnIdle { store.beforeWrite = {} }
                composeRule.onNodeWithTag("gomode-voice-setup-all-in-one").performClick()
                composeRule.waitUntil { repository.settings.value.voiceSetup.mode == VoiceSetupMode.ALL_IN_ONE }
                composeRule.onNodeWithTag("gomode-voice-setup-error").assertDoesNotExist()
            }
        }

    // A save failure belongs to the service it saved to; another service's settings never show it.
    @Test
    fun aSaveFailureResolvesWhenTheActiveServiceChanges() =
        runTest {
            gatewayFixture().use { server ->
                server.start()
                val base = server.url("/").toString().trimEnd('/')
                val store = MemoryPreferences()
                val repository = SettingsRepository(store, settingsScope)
                val other = repository.addService("Other fixture", "http://127.0.0.1:9")
                repository.addService("Choices fixture", base)
                composeRule.waitUntil { repository.settings.value.activeServiceURL == base }
                server.respond(MockResponse().setBody(catalog))
                val token = mutableStateOf<String?>("first")
                show(
                    repository,
                    bearerToken = { token.value },
                    serviceSettings = { settings -> manifest.takeIf { settings.activeServiceURL == base } },
                )
                waitForTag("gomode-voice-model")
                composeRule.runOnIdle { store.beforeWrite = { throw IOException("Fixture write failure") } }
                composeRule.onNodeWithTag("gomode-speaking-voice").performScrollTo().performClick()
                composeRule.onNodeWithTag("gomode-speaking-voice-Kore").performClick()
                waitForTag("gomode-speaking-voice-save-error")
                composeRule.onNodeWithTag("gomode-voice-setup-separate-stages").performScrollTo().performClick()
                waitForTag("gomode-voice-setup-error")
                val issues = (RuntimeEnvironment.getApplication() as GoModeApplication).voiceIssues
                assertEquals(
                    setOf(VoiceIssueKey.SAVE_SPEAKING_VOICE, VoiceIssueKey.SAVE_SETUP_MODE),
                    issues.state.value.entries
                        .map { it.key }
                        .toSet(),
                )
                composeRule.runOnIdle { store.beforeWrite = {} }
                // Saves do not use the token, so a rotated one keeps both failures at their controls.
                server.respond(MockResponse().setBody(catalog))
                composeRule.runOnIdle { token.value = "rotated" }
                composeRule.waitUntil { server.discoveryRequests >= 2 }
                waitForTag("gomode-speaking-voice-save-error")
                waitForTag("gomode-voice-setup-error")
                assertEquals(2, issues.state.value.entries.size)
                repository.switchService(other)
                // The other service lists no voices, so its settings never compose the speaking voice picker.
                composeRule.waitUntil {
                    issues.state.value.entries
                        .isEmpty()
                }
                composeRule.onNodeWithTag("gomode-voice-setup-error").assertDoesNotExist()
            }
        }

    // Until the shell has the service's settings, the section waits for them and asks the gateway nothing, unless
    // the service's card states a failure that waiting cannot clear.
    @Test
    fun choicesWaitForTheShellToReachTheService() =
        runTest {
            gatewayFixture().use { server ->
                server.start()
                val base = server.url("/").toString().trimEnd('/')
                val repository = SettingsRepository(MemoryPreferences(), settingsScope)
                val id = repository.addService("Choices fixture", base)
                composeRule.waitUntil { repository.settings.value.activeServiceURL == base }
                val cause = mutableStateOf(ErrorCause.NETWORK)
                show(
                    repository,
                    serviceSettings = { null },
                    serviceStatus = { mapOf(id to ServiceStatus(failure = ErrorDescription(cause.value))) },
                )
                waitForTag("gomode-voice-choices-awaiting-service")
                composeRule.onNodeWithTag("gomode-voice-choice-error").assertDoesNotExist()
                composeRule.runOnIdle { cause.value = ErrorCause.INCOMPATIBLE }
                waitForTag("gomode-voice-choices-unavailable")
                composeRule.onNodeWithTag("gomode-voice-choices-awaiting-service").assertDoesNotExist()
                assertEquals(0, server.discoveryRequests)
            }
        }

    @Test
    fun aServiceWithoutAGatewayOffersNoVoice() =
        runTest {
            val repository = SettingsRepository(MemoryPreferences(), settingsScope)
            repository.addService("Voiceless", "http://192.0.2.1:8765")
            composeRule.waitUntil {
                repository.settings.value.activeServiceURL
                    .isNotBlank()
            }
            val voiceless =
                Json.decodeFromString<ServiceSettings>(
                    """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,"toolGroups":[],""" +
                        """"voiceGateway":{"required":false}}}""",
                )
            show(repository, serviceSettings = { voiceless })
            waitForTag("gomode-voice-choice-error")
            composeRule
                .onNodeWithTag(
                    "gomode-voice-choice-error",
                ).assertTextEquals(englishFailure(R.string.failed_load_voice_choices, ErrorCause.NO_VOICE))
            composeRule.onNodeWithTag("gomode-voice-choices-retry").assertDoesNotExist()
            composeRule.onNodeWithTag("gomode-voice-choice-details").assertDoesNotExist()
        }

    // A catalog this version cannot use states that, with the validation error behind Details, and offers a retry
    // for once its owner updates it.
    @Test
    fun aGatewayFailureStatesItsCauseWithDetails() =
        runTest {
            gatewayFixture().use { server ->
                server.start()
                val base = server.url("/").toString().trimEnd('/')
                val repository = SettingsRepository(MemoryPreferences(), settingsScope)
                repository.addService("Choices fixture", base)
                composeRule.waitUntil { repository.settings.value.activeServiceURL == base }
                server.respond(
                    MockResponse().setBody("""{"choices":[],"defaults":[{"transport":"webrtc","id":"x"}]}"""),
                )
                show(repository)
                waitForTag("gomode-voice-choice-error")
                composeRule
                    .onNodeWithTag("gomode-voice-choice-error")
                    .assertTextEquals(
                        englishFailure(R.string.failed_load_voice_choices, ErrorCause.INCOMPATIBLE),
                    )
                composeRule.onNodeWithTag("gomode-voice-choices-retry").assertExists()
                composeRule.onNodeWithTag("gomode-voice-choice-details").performScrollTo().performClick()
                composeRule
                    .onNodeWithTag("gomode-voice-choice-details-text")
                    .assertTextEquals(english(R.string.voice_setup_invalid_choices))
            }
        }

    // Answers the gateway info route by path and queues every other response in order, as MockWebServer's own
    // queue does, so tests enqueue discovery alone.
    private class InfoDispatcher : Dispatcher() {
        val responses = LinkedBlockingQueue<MockResponse>()
        val discoveryRequests = AtomicInteger()
        private val shutdownResponse = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)

        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.path == "/api/voicegateway/v3/voice/info") {
                return MockResponse().setBody("""{"version":"v0.7.1"}""")
            }
            discoveryRequests.incrementAndGet()
            // A request that takes the shutdown response puts it back for the next waiting one.
            return responses.take().also { if (it === shutdownResponse) responses.add(it) }
        }

        // Releases every request still waiting for a response when the server stops.
        override fun shutdown() {
            responses.add(shutdownResponse)
        }
    }

    private fun gatewayFixture() = MockWebServer().apply { dispatcher = InfoDispatcher() }

    private fun MockWebServer.respond(response: MockResponse) = (dispatcher as InfoDispatcher).responses.add(response)

    private val MockWebServer.discoveryRequests get() = (dispatcher as InfoDispatcher).discoveryRequests.get()

    private fun show(
        repository: SettingsRepository,
        shown: () -> Boolean = { true },
        active: () -> Boolean = { false },
        bearerToken: () -> String? = { null },
        serviceSettings: (SettingsState) -> ServiceSettings? = { manifest },
        serviceStatus: () -> Map<String, ServiceStatus> = { emptyMap() },
    ) {
        composeRule.setContent {
            val settings by repository.settings.collectAsState()
            val edits = rememberSettingsEdits(repository)
            MaterialTheme {
                if (shown()) {
                    SettingsScreen(
                        settings,
                        repository,
                        active(),
                        {},
                        {},
                        edits = edits,
                        serviceSettings = serviceSettings(settings),
                        bearerToken = bearerToken(),
                        serviceStatus = serviceStatus(),
                    )
                }
            }
        }
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil { composeRule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun stage(tag: String): SemanticsNodeInteraction = composeRule.onNodeWithTag(tag).performScrollTo()

    private fun pick(
        field: String,
        item: String,
    ) {
        stage(field)
        composeRule.onNodeWithTag(item).performScrollTo().performClick()
    }

    private fun awaitSelected(tag: String) {
        composeRule.waitUntil {
            composeRule
                .onAllNodes(
                    hasTestTag(tag) and isSelected(),
                ).fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    /** The checked chip of the chip group tagged [field]. */
    private fun chosen(field: String): SemanticsNodeInteraction =
        composeRule.onNode(hasAnyAncestor(hasTestTag(field)) and isSelected()).performScrollTo()

    private fun SettingsState.gateway(base: String) = gatewayVoiceSetups[base] ?: GatewayVoiceSetup()
}

private val catalogJson = Json { ignoreUnknownKeys = true }
