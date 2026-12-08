// Unit tests for Go Mode service-instance settings.
package com.fghbuild.gomode.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Side
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.testing.MemoryPreferences
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.IOException

// Robolectric records the warning that names an unreadable key.
@RunWith(RobolectricTestRunner::class)
class SettingsRepositoryTest {
    @Test
    fun `notification apps start empty and persist each selection`() =
        runBlocking {
            val store = MemoryPreferences()
            val repository = SettingsRepository(store)
            val ready: (SettingsState) -> Boolean = { it.loadState == SettingsLoadState.Ready }
            assertEquals(emptySet<String>(), repository.awaitSettings("no apps", ready).notificationApps)
            repository.updateNotificationApp("com.example.chat", selected = true)
            repository.updateNotificationApp("com.example.mail", selected = true)
            repository.updateNotificationApp("com.example.chat", selected = false)
            assertEquals(
                setOf("com.example.mail"),
                SettingsRepository(store).awaitSettings("restored apps", ready).notificationApps,
            )
        }

    @Test
    fun `lock screen service access requires a persisted opt in`() =
        runBlocking {
            val store = MemoryPreferences()
            val repository = SettingsRepository(store)
            assertFalse(
                repository
                    .awaitSettings("existing installation") {
                        it.loadState == SettingsLoadState.Ready
                    }.showServiceOnLockScreen,
            )
            repository.updateShowServiceOnLockScreen(true)
            assertTrue(
                SettingsRepository(store)
                    .awaitSettings("restored opt in") {
                        it.loadState == SettingsLoadState.Ready
                    }.showServiceOnLockScreen,
            )
            repository.updateShowServiceOnLockScreen(false)
            assertFalse(
                SettingsRepository(store)
                    .awaitSettings("restored opt out") {
                        it.loadState == SettingsLoadState.Ready
                    }.showServiceOnLockScreen,
            )
        }

    @Test
    fun `reasoning display requires a persisted opt in`() =
        runBlocking {
            val store = MemoryPreferences()
            val repository = SettingsRepository(store)
            assertFalse(
                repository
                    .awaitSettings("default reasoning display") {
                        it.loadState == SettingsLoadState.Ready
                    }.showReasoning,
            )
            repository.updateShowReasoning(true)
            assertTrue(
                SettingsRepository(store)
                    .awaitSettings("restored reasoning display") {
                        it.loadState == SettingsLoadState.Ready
                    }.showReasoning,
            )
        }

    @Test
    fun `existing services receive persisted slots that survive reorder and rename`() =
        runBlocking {
            val store = MemoryPreferences()
            store.edit {
                it[stringPreferencesKey("SERVICES")] =
                    """[{"id":"home","label":"Home","url":"https://home.example"},{"id":"work","url":"https://work.example"}]"""
            }
            val repository = SettingsRepository(store)
            val initial = repository.awaitSettings("initial slot migration") { it.loadState == SettingsLoadState.Ready }
            assertEquals(mapOf("home" to 1, "work" to 2), initial.carCallerSlots)
            repository.updateService("home", "Renamed", "https://new.example")
            store.edit {
                it[stringPreferencesKey("SERVICES")] =
                    """[{"id":"work","url":"https://work.example"},{"id":"home","label":"Renamed","url":"https://new.example"}]"""
            }
            val restored =
                SettingsRepository(store).awaitSettings("restored slot migration") {
                    it.loadState == SettingsLoadState.Ready
                }
            assertEquals(initial.carCallerSlots, restored.carCallerSlots)
            assertEquals(listOf("work", "home"), restored.services.map { it.id })
        }

    @Test
    fun `retired assignments are not recycled for a new server`() =
        runBlocking {
            val store = MemoryPreferences()
            store.edit { it[stringPreferencesKey("CAR_CALLER_SLOTS")] = """{"removed":1}""" }
            val repository = SettingsRepository(store)
            val id = repository.addService("New", "https://new.example")
            val state = repository.awaitSettings("new server allocation") { id in it.carCallerSlots }
            assertEquals(mapOf("removed" to 1, id to 2), state.carCallerSlots)
        }

    @Test
    fun `full registry keeps services usable without allocating or recycling a fixed number`() =
        runBlocking {
            val store = MemoryPreferences()
            val retired = (1..99).joinToString(",", prefix = "{", postfix = "}") { "\"retired-$it\":$it" }
            store.edit { it[stringPreferencesKey("CAR_CALLER_SLOTS")] = retired }
            val repository = SettingsRepository(store)
            val id = repository.addService("New", "https://new.example")
            val state =
                repository.awaitSettings("server with exhausted registry") {
                    it.activeServiceId == id
                }
            assertEquals(99, state.carCallerSlots.size)
            assertFalse(id in state.carCallerSlots)
            assertEquals("https://new.example", state.activeServiceURL)
        }

    @Test
    fun `aliases are unique ignoring case and blank aliases share the default`() =
        runBlocking {
            val repository = SettingsRepository(MemoryPreferences())
            val home = repository.addService(" Home ", "https://home.example")
            val blank = repository.addService("", "https://blank.example")
            val state = repository.awaitSettings("both services") { it.services.size == 2 }
            assertEquals(listOf("Home", "Service"), state.services.map { it.label })
            assertTrue(runCatching { repository.addService("home", "https://other.example") }.isFailure)
            assertTrue(runCatching { repository.addService(" ", "https://other.example") }.isFailure)
            assertTrue(runCatching { repository.updateService(blank, "HOME", "https://blank.example") }.isFailure)
            repository.updateService(home, "home", "https://home.example")
            assertEquals(
                listOf("home", "Service"),
                repository.awaitSettings("case-only rename") { it.services.first().label == "home" }.services.map {
                    it.label
                },
            )
        }

    @Test
    fun `service URLs are unique after normalization`() =
        runBlocking {
            val repository = SettingsRepository(MemoryPreferences())
            repository.addService("Home", "https://home.example")
            val work = repository.addService("Work", "https://home.example/work")
            repository.awaitSettings("both services") { it.services.size == 2 }
            assertTrue(runCatching { repository.addService("Other", " https://home.example/ ") }.isFailure)
            assertTrue(runCatching { repository.updateService(work, "Work", "https://home.example/") }.isFailure)
            repository.updateService(work, "Work", "https://home.example/work/")
        }

    @Test
    fun `removing the active service activates the first remaining one and keeps its car slot reserved`() =
        runBlocking {
            val repository = SettingsRepository(MemoryPreferences())
            val first = repository.addService("First", "https://first.example")
            val second = repository.addService("Second", "https://second.example")
            val slots = repository.awaitSettings("second active") { it.activeServiceId == second }.carCallerSlots
            repository.removeService(second)
            val state = repository.awaitSettings("second removed") { it.services.size == 1 }
            assertEquals(first, state.activeServiceId)
            assertEquals("https://first.example", state.activeServiceURL)
            assertEquals(slots, state.carCallerSlots)
            repository.removeService(first)
            val empty = repository.awaitSettings("all removed") { it.services.isEmpty() }
            assertEquals("", empty.activeServiceURL)
            assertTrue(runCatching { repository.removeService(first) }.isFailure)
        }

    @Test
    fun `unreadable car slots assign no server a contact and are never rewritten`() =
        runBlocking {
            val store = MemoryPreferences()
            val duplicate = """{"home":1,"work":1}"""
            store.edit { it[stringPreferencesKey("CAR_CALLER_SLOTS")] = duplicate }
            val repository = SettingsRepository(store)
            repository.awaitSettings("invalid car slots") { it.loadState == SettingsLoadState.Ready }
            val id = repository.addService("New", "https://new.example")
            val state = repository.awaitSettings("new server") { it.activeServiceId == id }
            assertEquals(emptyMap<String, Int>(), state.carCallerSlots)
            assertEquals(duplicate, store.data.first()[stringPreferencesKey("CAR_CALLER_SLOTS")])
        }

    // Deadlock guard around inherently-async DataStore reads. StateFlow makes these waits
    // eventually correct, so this only fires on a real hang; keep generous headroom so a
    // cold first read on a saturated CI runner does not flake.
    private val settleTimeoutMs = 10_000L

    private val loaded: (SettingsState) -> Boolean = { it.loadState != SettingsLoadState.Loading }

    private fun createRepo(): SettingsRepository = SettingsRepository(MemoryPreferences())

    // Awaits the first settings state matching [predicate]. On timeout, surfaces what we were
    // waiting for and the last observed StateFlow value so a CI flake is diagnosable.
    private suspend fun SettingsRepository.awaitSettings(
        waitingFor: String,
        predicate: (SettingsState) -> Boolean = { true },
    ): SettingsState =
        try {
            withTimeout(settleTimeoutMs) { settings.first(predicate) }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError(
                "Timed out after ${settleTimeoutMs}ms awaiting $waitingFor; last state = ${settings.value}",
                e,
            )
        }

    private fun preference(transform: (VoiceSetupPreference) -> VoiceSetupPreference) =
        { saved: SavedVoiceSetup -> saved.copy(preference = transform(saved.preference)) }

    @Test
    fun `gateway selections survive recreation, stay per gateway, and keep the other mode's choice`() =
        runBlocking {
            val store = MemoryPreferences()
            val repository = SettingsRepository(store)
            val allInOne = { setup: VoiceSetupPreference -> setup.copy(mode = VoiceSetupMode.ALL_IN_ONE) }
            val device = preference { VoiceSetupPreference(mode = VoiceSetupMode.SEPARATE_STAGES) }
            repository.updateVoiceChoice("https://first.example/", "live", preference(allInOne))
            repository.updateVoiceChoice("https://first.example/", "remote", device)
            repository.updateVoiceChoice("https://second.example", "local", device)
            repository.updateSpeechModel("https://first.example", SpeechStage.RECOGNITION, "whisper") { it }
            val restored =
                SettingsRepository(store).awaitSettings("gateway selections restored") {
                    it.gatewayVoiceSetups.size == 2 &&
                        it.gatewayVoiceSetups["https://first.example"]?.recognitionModelID != null
                }
            assertEquals(
                GatewayVoiceSetup(
                    allInOneChoiceID = "live",
                    separateStagesChoiceID = "remote",
                    recognitionModelID = "whisper",
                ),
                restored.gatewayVoiceSetups["https://first.example"],
            )
            assertEquals(
                GatewayVoiceSetup(separateStagesChoiceID = "local"),
                restored.gatewayVoiceSetups["https://second.example"],
            )
            assertEquals(VoiceSetupPreference(mode = VoiceSetupMode.SEPARATE_STAGES), restored.voiceSetup)
            // The first write already matched ALL_IN_ONE; wait until this instance observes the later writes so
            // the next wait can only match the switch below.
            repository.awaitSettings("gateway selections observed") {
                it.voiceSetup.mode == VoiceSetupMode.SEPARATE_STAGES &&
                    it.gatewayVoiceSetups["https://first.example"]?.recognitionModelID != null
            }
            repository.updateSavedVoiceSetup(null, preference(allInOne))
            val switched =
                repository.awaitSettings("all-in-one restored") { it.voiceSetup.mode == VoiceSetupMode.ALL_IN_ONE }
            assertEquals("remote", switched.gatewayVoiceSetups["https://first.example"]?.separateStagesChoiceID)
            assertEquals("live", switched.gatewayVoiceSetups["https://first.example"]?.allInOneChoiceID)
        }

    @Test
    fun `the followed choice keeps its own field beside an explicit all-in-one choice`() =
        runBlocking {
            val store = MemoryPreferences()
            // A followed language model saved under the field's former name.
            store.edit {
                it[stringPreferencesKey("VOICE_SETUP")] = """{"mode":"follow-gateway"}"""
                it[stringPreferencesKey("GATEWAY_VOICE_SETUPS")] =
                    """{"https://first.example":{"allInOneChoiceID":"llm","recognitionModelID":"whisper"}}"""
            }
            val repository = SettingsRepository(store)
            val followed = repository.awaitSettings("followed choice") { it.gatewayVoiceSetups.isNotEmpty() }
            assertEquals(VoiceSetupMode.FOLLOW_GATEWAY, followed.voiceSetup.mode)
            assertEquals(
                GatewayVoiceSetup(followedChoiceID = "llm", recognitionModelID = "whisper"),
                followed.gatewayVoiceSetups["https://first.example"],
            )
            repository.updateVoiceChoice("https://first.example", "live") {
                it.copy(preference = it.preference.copy(mode = VoiceSetupMode.ALL_IN_ONE))
            }
            val restored =
                SettingsRepository(store).awaitSettings("explicit all-in-one") {
                    it.voiceSetup.mode == VoiceSetupMode.ALL_IN_ONE
                }
            assertEquals(
                GatewayVoiceSetup(followedChoiceID = "llm", allInOneChoiceID = "live", recognitionModelID = "whisper"),
                restored.gatewayVoiceSetups["https://first.example"],
            )
            val encoded = store.data.first()[stringPreferencesKey("GATEWAY_VOICE_SETUPS")].orEmpty()
            assertFalse(encoded, encoded.contains("allInOneChoiceID"))
        }

    @Test
    fun `one write saves the setup, a gateway's selections, and the local model`() =
        runBlocking {
            val store = MemoryPreferences()
            val repository = SettingsRepository(store)
            repository.updateSavedVoiceSetup("https://first.example/") {
                it.copy(
                    preference = it.preference.withLanguageModel(VoiceLanguageModel.LOCAL_LLM),
                    gateway = it.gateway.withChoice(VoiceSetupMode.SEPARATE_STAGES, "remote"),
                    localLlmModel = LocalLlmModel.LFM_3_1_7B_32K,
                )
            }
            val restored = SettingsRepository(store).awaitSettings("saved") { it.gatewayVoiceSetups.isNotEmpty() }
            assertEquals(VoiceLanguageModel.LOCAL_LLM, restored.voiceSetup.effectiveLanguageModel)
            assertEquals(LocalLlmModel.LFM_3_1_7B_32K, restored.localLlmModel)
            assertEquals(
                GatewayVoiceSetup(separateStagesChoiceID = "remote"),
                restored.gatewayVoiceSetups["https://first.example"],
            )
            // A write without a gateway cannot change gateway selections.
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    repository.updateSavedVoiceSetup(null) {
                        it.copy(gateway = it.gateway.withChoice(VoiceSetupMode.ALL_IN_ONE, "live"))
                    }
                }
            }
            assertEquals(
                restored.gatewayVoiceSetups,
                SettingsRepository(store)
                    .awaitSettings("unchanged") { it.loadState == SettingsLoadState.Ready }
                    .gatewayVoiceSetups,
            )
        }

    @Test
    fun `an unreadable key reads as its default and the rest load as saved`() =
        runBlocking {
            data class Row(
                val key: String,
                val unreadable: String,
                val expected: (SettingsState) -> SettingsState,
            )
            val rows =
                listOf(
                    Row("SERVICES", """[{"label":"Home"}]""") {
                        it.copy(services = emptyList(), activeServiceId = "", activeServiceURL = "")
                    },
                    Row("CAR_CALLER_SLOTS", """{"home":1,"work":1}""") { it.copy(carCallerSlots = emptyMap()) },
                    Row("EVEN_G2_PAIR", """{"id":"S110L"}""") { it.copy(glasses = null) },
                    Row("SPEAKING_VOICES", "invalid JSON") { it.copy(speakingVoices = emptyMap()) },
                    Row("SYNTHESIS_VOICES", """{"https://gw.example":"French"}""") {
                        it.copy(synthesisVoices = emptyMap())
                    },
                    // A language model a release removed.
                    Row("VOICE_SETUP", """{"mode":"separate-stages","languageModel":"needle-whistle"}""") {
                        it.copy(voiceSetup = VoiceSetupPreference())
                    },
                    Row("VOICE_SETUP", """{"deviceSpeechRate":3.0}""") { it.copy(voiceSetup = VoiceSetupPreference()) },
                    Row("GATEWAY_VOICE_SETUPS", """{"https://gw.example":{"nativeChoiceID":""}}""") {
                        it.copy(gatewayVoiceSetups = emptyMap())
                    },
                )
            for (row in rows) {
                ShadowLog.clear()
                val store = MemoryPreferences()
                store.edit { prefs ->
                    saveValidSettings(prefs)
                    prefs[stringPreferencesKey(row.key)] = row.unreadable
                }
                val state = SettingsRepository(store).awaitSettings(row.key, loaded)
                assertEquals(row.key, row.expected(validSettings), state)
                assertTrue(row.key, ShadowLog.getLogsForTag("GoModeSettings").any { row.key in it.msg })
            }
            // The former voice choices are read only before GATEWAY_VOICE_SETUPS exists.
            val store = MemoryPreferences()
            store.edit { prefs ->
                saveValidSettings(prefs)
                prefs.remove(stringPreferencesKey("GATEWAY_VOICE_SETUPS"))
                prefs[stringPreferencesKey("VOICE_CHOICES")] = "invalid JSON"
            }
            val state =
                SettingsRepository(store).awaitSettings("VOICE_CHOICES", loaded)
            assertEquals(validSettings.copy(gatewayVoiceSetups = emptyMap()), state)
        }

    @Test
    fun `a store that cannot be read fails the load`() =
        runBlocking {
            val unreadable =
                object : DataStore<Preferences> {
                    override val data = flow<Preferences> { throw IOException("Corrupt store") }

                    override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                        throw IOException("Corrupt store")
                }
            val state =
                SettingsRepository(unreadable).awaitSettings("failure", loaded)
            assertTrue(state.loadState is SettingsLoadState.Failed)
        }

    @Test
    fun `the next voice setup write replaces a removed language model`() =
        runBlocking {
            val store = MemoryPreferences()
            store.edit { prefs ->
                saveValidSettings(prefs)
                prefs[stringPreferencesKey("VOICE_SETUP")] =
                    """{"mode":"separate-stages","languageModel":"needle-whistle"}"""
            }
            val repository = SettingsRepository(store)
            repository.awaitSettings("default setup") { it.loadState == SettingsLoadState.Ready }
            repository.updateSavedVoiceSetup(null) { saved ->
                saved.copy(preference = saved.preference.withLanguageModel(VoiceLanguageModel.GATEWAY))
            }
            val restored =
                SettingsRepository(store).awaitSettings("rewritten", loaded)
            assertEquals(
                validSettings.copy(voiceSetup = VoiceSetupPreference(mode = VoiceSetupMode.SEPARATE_STAGES)),
                restored,
            )
        }

    private val evenG2Pair =
        G2Pair(
            "S110L",
            G2Arm(G2Side.LEFT, "00:11:22:33:55:01", "Even G2_7_L_335501"),
            G2Arm(G2Side.RIGHT, "00:11:22:33:55:02", "Even G2_7_R_335502"),
        )

    // What saveValidSettings loads as.
    private val validSettings =
        SettingsState(
            activeServiceURL = "https://home.example",
            glasses = GlassesDevice.EvenG2(evenG2Pair),
            services = listOf(ServiceInstance(id = "home", label = "Home", url = "https://home.example")),
            activeServiceId = "home",
            voiceSetup =
                VoiceSetupPreference(
                    mode = VoiceSetupMode.SEPARATE_STAGES,
                    languageModel = VoiceLanguageModel.LOCAL_LLM,
                ),
            gatewayVoiceSetups = mapOf("https://gw.example" to GatewayVoiceSetup(separateStagesChoiceID = "remote")),
            speakingVoices = mapOf("https://gw.example" to mapOf("live" to "Kore")),
            synthesisVoices = mapOf("https://gw.example" to mapOf("kokoro" to "French")),
            carCallerSlots = mapOf("home" to 1),
            loadState = SettingsLoadState.Ready,
        )

    // Saves a readable value for each JSON key.
    private fun saveValidSettings(prefs: MutablePreferences) {
        prefs[stringPreferencesKey("SERVICES")] = """[{"id":"home","label":"Home","url":"https://home.example"}]"""
        prefs[stringPreferencesKey("CAR_CALLER_SLOTS")] = """{"home":1}"""
        prefs[stringPreferencesKey("GLASSES_KIND")] = "EVEN_G2"
        prefs[stringPreferencesKey("EVEN_G2_PAIR")] =
            """{"id":"S110L","left":{"address":"00:11:22:33:55:01","name":"Even G2_7_L_335501"},""" +
            """"right":{"address":"00:11:22:33:55:02","name":"Even G2_7_R_335502"}}"""
        prefs[stringPreferencesKey("SPEAKING_VOICES")] = """{"https://gw.example":{"live":"Kore"}}"""
        prefs[stringPreferencesKey("SYNTHESIS_VOICES")] = """{"https://gw.example":{"kokoro":"French"}}"""
        prefs[stringPreferencesKey("VOICE_SETUP")] = """{"mode":"separate-stages","languageModel":"local-llm"}"""
        prefs[stringPreferencesKey("GATEWAY_VOICE_SETUPS")] =
            """{"https://gw.example":{"separateStagesChoiceID":"remote"}}"""
    }

    @Test
    fun `device speaking speed survives recreation`() =
        runBlocking {
            val store = MemoryPreferences()
            SettingsRepository(store).updateSavedVoiceSetup(null) {
                it.copy(preference = it.preference.copy(deviceSpeechRate = 1.75f))
            }
            val restored =
                SettingsRepository(store).awaitSettings("speed restored") { it.voiceSetup.deviceSpeechRate == 1.75f }
            assertEquals(SettingsLoadState.Ready, restored.loadState)
            assertTrue(runCatching { VoiceSetupPreference(deviceSpeechRate = 3f) }.isFailure)
        }

    @Test
    fun `former voice mode and engine migrate to the voice setup`() =
        runBlocking {
            data class Row(
                val mode: String?,
                val engine: String?,
                val expected: VoiceSetupPreference,
            )
            val device = VoiceSetupPreference(mode = VoiceSetupMode.SEPARATE_STAGES)
            val rows =
                listOf(
                    // Cloud follows the gateway: the catalog decides all-in-one or separate gateway stages.
                    Row(null, null, VoiceSetupPreference()),
                    Row("CLOUD", null, VoiceSetupPreference()),
                    Row("CLOUD", "LOCAL_LLM", VoiceSetupPreference(languageModel = VoiceLanguageModel.LOCAL_LLM)),
                    Row("DEVICE", null, device),
                    Row("DEVICE", "REMOTE_GATEWAY", device),
                    Row("DEVICE", "LOCAL_LLM", device.copy(languageModel = VoiceLanguageModel.LOCAL_LLM)),
                )
            for (row in rows) {
                val store = MemoryPreferences()
                store.edit { prefs ->
                    row.mode?.let { prefs[stringPreferencesKey("VOICE_MODE")] = it }
                    row.engine?.let { prefs[stringPreferencesKey("ON_DEVICE_VOICE_ENGINE")] = it }
                    prefs[stringPreferencesKey("VOICE_CHOICES")] =
                        """{"https://first.example":{"webrtc":"live","text":"remote"}}"""
                }
                val state = SettingsRepository(store).awaitSettings("$row") { it.loadState == SettingsLoadState.Ready }
                assertEquals("$row", row.expected, state.voiceSetup)
                assertEquals(
                    "$row",
                    GatewayVoiceSetup(followedChoiceID = "live", separateStagesChoiceID = "remote"),
                    state.gatewayVoiceSetups["https://first.example"],
                )
                assertEquals(
                    "$row",
                    row.expected.mode == VoiceSetupMode.SEPARATE_STAGES,
                    state.voiceSetup.deviceSpeech,
                )
            }
        }

    @Test
    fun `the first voice setup write replaces the former keys`() =
        runBlocking {
            val store = MemoryPreferences()
            store.edit { prefs ->
                prefs[stringPreferencesKey("VOICE_MODE")] = "DEVICE"
                prefs[stringPreferencesKey("ON_DEVICE_VOICE_ENGINE")] = "LOCAL_LLM"
                prefs[stringPreferencesKey("VOICE_CHOICES")] = """{"https://first.example":{"text":"remote"}}"""
            }
            val repository = SettingsRepository(store)
            repository.awaitSettings("migrated") { it.loadState == SettingsLoadState.Ready }
            repository.updateSpeechModel("https://second.example", SpeechStage.SYNTHESIS, "kokoro") { it }
            val prefs = store.data.first()
            for (key in listOf("VOICE_MODE", "ON_DEVICE_VOICE_ENGINE", "VOICE_CHOICES")) {
                assertNull(key, prefs[stringPreferencesKey(key)])
            }
            val restored =
                SettingsRepository(store).awaitSettings("rewritten") { it.loadState == SettingsLoadState.Ready }
            assertEquals(VoiceLanguageModel.LOCAL_LLM, restored.voiceSetup.effectiveLanguageModel)
            assertEquals("remote", restored.gatewayVoiceSetups["https://first.example"]?.separateStagesChoiceID)
            assertEquals("kokoro", restored.gatewayVoiceSetups["https://second.example"]?.synthesisModelID)
        }

    @Test
    fun `speaking voices restore by gateway and choice with existing preferences intact`() =
        runBlocking {
            val store = MemoryPreferences()
            store.edit { it[stringPreferencesKey("VOICE_CHOICES")] = """{"https://first.example":{"webrtc":"live"}}""" }
            val repository = SettingsRepository(store)
            repository.awaitSettings("existing preferences") { it.loadState == SettingsLoadState.Ready }
            assertTrue(
                repository.settings.value.speakingVoices
                    .isEmpty(),
            )
            repository.updateSpeakingVoice("https://first.example/", SpeakingVoiceOwner.Choice("live"), "Kore") { it }
            repository.updateSpeakingVoice("https://first.example", SpeakingVoiceOwner.Choice("other"), "Orus") { it }
            repository.updateSpeakingVoice("https://second.example", SpeakingVoiceOwner.Choice("live"), "Puck") { it }
            val restored = SettingsRepository(store).awaitSettings("restored voices") { it.speakingVoices.size == 2 }
            assertEquals("Kore", restored.speakingVoices["https://first.example"]?.get("live"))
            assertEquals("Orus", restored.speakingVoices["https://first.example"]?.get("other"))
            assertEquals("Puck", restored.speakingVoices["https://second.example"]?.get("live"))
            assertEquals("live", restored.gatewayVoiceSetups["https://first.example"]?.followedChoiceID)
            repository.updateSpeakingVoice("https://first.example", SpeakingVoiceOwner.Choice("live"), "") { it }
            val providerDefault =
                SettingsRepository(store).awaitSettings("provider default") {
                    it.speakingVoices["https://first.example"]?.get("live") == ""
                }
            assertEquals("", providerDefault.speakingVoices["https://first.example"]?.get("live"))
            // A synthesis model's voice has its own namespace, even when its ID matches a choice's.
            repository.updateSpeakingVoice(
                "https://first.example",
                SpeakingVoiceOwner.SynthesisModel("live"),
                "French",
            ) {
                it
            }
            val synthesis =
                SettingsRepository(store).awaitSettings("synthesis voice") {
                    it.synthesisVoices["https://first.example"]?.get("live") == "French"
                }
            assertEquals("", synthesis.speakingVoices["https://first.example"]?.get("live"))
        }

    @Test
    fun `legacy single family choice is discarded instead of failing the settings load`() =
        runBlocking {
            val store = MemoryPreferences()
            store.edit { it[stringPreferencesKey("VOICE_CHOICES")] = """{"https://first.example":"live"}""" }
            val repository = SettingsRepository(store)
            repository.awaitSettings("legacy choices") { it.loadState == SettingsLoadState.Ready }
            assertTrue(
                repository.settings.value.gatewayVoiceSetups
                    .isEmpty(),
            )
        }

    @Test
    fun `initial settings have no active service`() =
        runBlocking {
            val repo = createRepo()
            val state = repo.awaitSettings("any initial state")

            assertTrue(state.services.isEmpty())
            assertEquals("", state.activeServiceURL)
            assertEquals("", state.activeServiceId)
            assertNull(state.glasses)
            assertFalse(state.glassesAutoConnect)
        }

    @Test
    fun `Gemma choice defaults to E2B and persists across repository recreation`() =
        runBlocking {
            val store = MemoryPreferences()
            val repo = SettingsRepository(store)
            assertEquals(LocalLlmModel.GEMMA_4_E2B, repo.settings.value.localLlmModel)
            repo.updateSavedVoiceSetup(null) { it.copy(localLlmModel = LocalLlmModel.GEMMA_4_E4B) }
            repo.awaitSettings("E4B selected") { it.localLlmModel == LocalLlmModel.GEMMA_4_E4B }
            val restored = SettingsRepository(store)
            restored.awaitSettings("E4B restored") { it.localLlmModel == LocalLlmModel.GEMMA_4_E4B }
            restored.updateSavedVoiceSetup(null) { it.copy(localLlmModel = LocalLlmModel.LFM_3_1_7B_64K) }
            val lfmRestored = SettingsRepository(store)
            lfmRestored.awaitSettings("LFM restored") { it.localLlmModel == LocalLlmModel.LFM_3_1_7B_64K }
            lfmRestored.updateSavedVoiceSetup(null) { it.copy(localLlmModel = LocalLlmModel.LFM_3_1_7B_32K) }
            SettingsRepository(store).awaitSettings("32K selection restored") {
                it.localLlmModel == LocalLlmModel.LFM_3_1_7B_32K
            }
            for (saved in listOf("LFM_2_5_1_2B", "LFM_2_5_2_6B", "LFM_3_1_7B")) {
                store.edit { it[stringPreferencesKey("LOCAL_LLM_MODEL")] = saved }
                SettingsRepository(store).awaitSettings("removed LFM selection migrates") {
                    it.localLlmModel ==
                        LocalLlmModel.LFM_3_1_7B_64K
                }
            }
            store.edit { it[stringPreferencesKey("LOCAL_LLM_MODEL")] = "unknown" }
            assertEquals(
                LocalLlmModel.GEMMA_4_E2B,
                lfmRestored
                    .awaitSettings("invalid model defaults") { it.localLlmModel == LocalLlmModel.GEMMA_4_E2B }
                    .localLlmModel,
            )
        }

    @Test
    fun `audio output choice defaults to automatic and survives repository recreation`() =
        runBlocking {
            val store = MemoryPreferences()
            val repo = SettingsRepository(store)
            assertNull(repo.awaitSettings("default output").voiceAudioDeviceType)
            // Android's stable speaker and earpiece type values, not a session's transient device IDs.
            repo.updateVoiceAudioDeviceType(2)
            repo.awaitSettings("speaker saved") { it.voiceAudioDeviceType == 2 }
            val restored = SettingsRepository(store)
            restored.awaitSettings("speaker restored") { it.voiceAudioDeviceType == 2 }
            restored.updateVoiceAudioDeviceType(1)
            val reopened = SettingsRepository(store).awaitSettings("earpiece restored") { it.voiceAudioDeviceType == 1 }
            assertEquals(1, reopened.voiceAudioDeviceType)
        }

    @Test
    fun `addService creates active web service`() =
        runBlocking {
            val repo = createRepo()
            val id = repo.addService(label = "Local", url = "http://localhost:2242/")
            val state = repo.awaitSettings("activeServiceURL non-blank") { it.activeServiceURL.isNotBlank() }

            assertEquals(id, state.activeServiceId)
            assertEquals("Local", state.services.single().label)
            assertEquals("web", state.services.single().kind)
            assertEquals("http://localhost:2242", state.activeServiceURL)
        }

    @Test
    fun `updateService edits existing service without switching active service`() =
        runBlocking {
            val repo = createRepo()
            val firstId = repo.addService(label = "Local", url = "http://localhost:2242")
            val secondId = repo.addService(label = "Remote", url = "https://remote.example.com")
            repo.updateService(id = firstId, label = "Home", url = "https://example.com/")
            val state =
                repo.awaitSettings("first service updated") {
                    it.services.firstOrNull()?.url == "https://example.com"
                }

            assertEquals(secondId, state.activeServiceId)
            assertEquals("https://remote.example.com", state.activeServiceURL)
            assertEquals(listOf(firstId, secondId), state.services.map { it.id })
            assertEquals("Home", state.services.first().label)
        }

    @Test
    fun `switchService rejects unknown service id`() =
        runBlocking {
            val repo = createRepo()
            val id = repo.addService(label = "Local", url = "http://localhost:2242")
            assertTrue(runCatching { repo.switchService("missing") }.exceptionOrNull() is IllegalArgumentException)
            val state = repo.awaitSettings("activeServiceId == $id") { it.activeServiceId == id }

            assertEquals(id, state.activeServiceId)
        }

    @Test
    fun `cycling uses saved order and persisted selection without waiting for UI updates`() =
        runBlocking {
            val repo = createRepo()
            repo.cycleService()
            assertTrue(repo.awaitSettings("empty services").services.isEmpty())
            val first = repo.addService("First", "https://first.example")
            repo.cycleService()
            repo.awaitSettings("single service unchanged") { it.activeServiceId == first }
            val second = repo.addService("Second", "https://second.example")
            val third = repo.addService("Third", "https://third.example")
            repo.cycleService()
            // The earlier single-service state also selects first, so wait for the full catalog.
            val wrapped =
                repo.awaitSettings("last service wraps to first with all three services") {
                    it.activeServiceId == first && it.services.size == 3
                }
            assertEquals(listOf(first, second, third), wrapped.services.map { it.id })
            repo.cycleService()
            repo.cycleService()
            assertEquals(
                third,
                repo.awaitSettings("rapid cycles reach third") { it.activeServiceId == third }.activeServiceId,
            )
        }

    @Test
    fun `a Halo address saved before Even G2 support reads as saved Halo glasses`() =
        runBlocking {
            val store = MemoryPreferences()
            store.edit {
                it[stringPreferencesKey("HALO_ADDRESS")] = "AA:BB:CC:DD:EE:FF"
                it[booleanPreferencesKey("HALO_AUTO_CONNECT")] = true
            }
            val state = SettingsRepository(store).awaitSettings("saved Halo") { it.glasses != null }

            assertEquals(GlassesDevice.Halo("AA:BB:CC:DD:EE:FF"), state.glasses)
            assertTrue(state.glassesAutoConnect)
        }

    @Test
    fun `saved glasses of one kind replace the other and survive a restart`() =
        runBlocking {
            val store = MemoryPreferences()
            val repo = SettingsRepository(store)
            val pair =
                G2Pair(
                    "S110L",
                    G2Arm(G2Side.LEFT, "00:11:22:33:55:01", "Even G2_7_L_335501"),
                    G2Arm(G2Side.RIGHT, "00:11:22:33:55:02", "Even G2_7_R_335502"),
                )
            repo.updateGlasses(GlassesDevice.Halo("AA:BB:CC:DD:EE:FF"))
            repo.updateGlasses(GlassesDevice.EvenG2(pair))
            repo.awaitSettings("Even G2 saved") { it.glasses is GlassesDevice.EvenG2 }

            assertEquals(
                GlassesDevice.EvenG2(pair),
                SettingsRepository(store).awaitSettings("restored Even G2") { it.glasses != null }.glasses,
            )
            // An older version, which reads only the Halo address, finds no glasses.
            assertNull(store.data.first()[stringPreferencesKey("HALO_ADDRESS")])

            repo.updateGlasses(GlassesDevice.Halo("AA:BB:CC:DD:EE:00"))
            assertEquals(
                GlassesDevice.Halo("AA:BB:CC:DD:EE:00"),
                SettingsRepository(store).awaitSettings("restored Halo") { it.glasses is GlassesDevice.Halo }.glasses,
            )
            assertNull(store.data.first()[stringPreferencesKey("EVEN_G2_PAIR")])

            repo.updateGlasses(null)
            assertNull(
                SettingsRepository(
                    store,
                ).awaitSettings("forgotten") { it.loadState == SettingsLoadState.Ready }.glasses,
            )
        }

    @Test
    fun `glasses of a kind this version does not know read as none`() =
        runBlocking {
            val store = MemoryPreferences()
            store.edit {
                it[stringPreferencesKey("GLASSES_KIND")] = "FUTURE"
                it[stringPreferencesKey("HALO_ADDRESS")] = "AA:BB:CC:DD:EE:FF"
            }
            val state = SettingsRepository(store).awaitSettings("loaded") { it.loadState == SettingsLoadState.Ready }
            assertNull(state.glasses)
        }

    @Test
    fun `updateGlassesAutoConnect toggles flag`() =
        runBlocking {
            val repo = createRepo()
            repo.updateGlassesAutoConnect(true)
            val state = repo.awaitSettings("glassesAutoConnect == true") { it.glassesAutoConnect }

            assertTrue(state.glassesAutoConnect)
        }

    @Test
    fun `normalizeURL trims whitespace and trailing slash`() {
        assertEquals("http://localhost:2242", SettingsRepository.normalizeURL(" http://localhost:2242/ "))
    }

    @Test
    fun `voice language defaults to US English and survives repository recreation`() =
        runBlocking {
            val store = MemoryPreferences()
            val repo = SettingsRepository(store)
            assertEquals("en-US", repo.awaitSettings("default language").voiceLanguageTag)
            repo.updateVoiceLanguageTag(" fr-ca ")
            assertEquals(
                "fr-CA",
                repo.awaitSettings("saved language") { it.voiceLanguageTag == "fr-CA" }.voiceLanguageTag,
            )
            val reopened = SettingsRepository(store)
            assertEquals(
                "fr-CA",
                reopened.awaitSettings("reopened language") { it.voiceLanguageTag == "fr-CA" }.voiceLanguageTag,
            )
        }

    @Test
    fun `voice language rejects invalid and unspecified tags`() {
        listOf("", "und", "en_US").forEach { tag ->
            assertTrue(runCatching { SettingsRepository.normalizeVoiceLanguageTag(tag) }.isFailure)
        }
    }

    @Test
    fun `voice setup defaults to following the gateway and persists on-device language models`() =
        runBlocking {
            val store = MemoryPreferences()
            val repo = SettingsRepository(store)
            val initial = repo.awaitSettings("default voice setup")
            assertEquals(VoiceSetupMode.FOLLOW_GATEWAY, initial.voiceSetup.mode)
            assertEquals(SpeechStageLocation.GATEWAY, initial.voiceSetup.effectiveSpeech)
            assertEquals(VoiceLanguageModel.GATEWAY, initial.voiceSetup.effectiveLanguageModel)

            repo.updateSavedVoiceSetup(
                null,
            ) { it.copy(preference = it.preference.withLanguageModel(VoiceLanguageModel.LOCAL_LLM)) }
            val reopened =
                SettingsRepository(store).awaitSettings("reopened local llm") {
                    it.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.LOCAL_LLM
                }
            assertTrue(reopened.voiceSetup.deviceSpeech)

            // Gateway stages with an on-device language model still run both stages on the device.
            repo.updateSavedVoiceSetup(null) {
                it.copy(
                    preference =
                        it.preference.copy(
                            recognition = SpeechStageLocation.GATEWAY,
                            speech = SpeechOutput.GATEWAY,
                        ),
                )
            }
            val gatewayStages =
                repo.awaitSettings("local llm with gateway stages") {
                    it.voiceSetup.speech == SpeechOutput.GATEWAY
                }
            assertEquals(VoiceLanguageModel.LOCAL_LLM, gatewayStages.voiceSetup.effectiveLanguageModel)
            assertTrue(gatewayStages.voiceSetup.deviceSpeech)

            // All-in-one keeps the separate-stages selections for a later switch back.
            repo.updateSavedVoiceSetup(
                null,
            ) { it.copy(preference = it.preference.copy(mode = VoiceSetupMode.ALL_IN_ONE)) }
            val allInOne = repo.awaitSettings("all-in-one") { it.voiceSetup.mode == VoiceSetupMode.ALL_IN_ONE }
            assertEquals(VoiceLanguageModel.GATEWAY, allInOne.voiceSetup.effectiveLanguageModel)
            assertFalse(allInOne.voiceSetup.deviceSpeech)
            assertEquals(VoiceLanguageModel.LOCAL_LLM, allInOne.voiceSetup.languageModel)

            // A serialized setup without a mode follows the gateway.
            val stored = MemoryPreferences()
            stored.edit { it[stringPreferencesKey("VOICE_SETUP")] = """{"languageModel":"local-llm"}""" }
            val modeless =
                SettingsRepository(stored).awaitSettings("modeless") {
                    it.loadState ==
                        SettingsLoadState.Ready
                }
            assertEquals(
                VoiceSetupPreference(languageModel = VoiceLanguageModel.LOCAL_LLM),
                modeless.voiceSetup,
            )
            assertEquals(VoiceSetupMode.FOLLOW_GATEWAY, modeless.voiceSetup.mode)
        }

    @Test
    fun `local llm model matches labels file names and aliases`() {
        assertEquals(LocalLlmModel.GEMMA_4_E2B, LocalLlmModel.fromRawName("Gemma 4 E2B"))
        assertEquals(LocalLlmModel.GEMMA_4_E2B, LocalLlmModel.fromRawName("gemma-4-E2B-it.litertlm"))
        assertEquals(LocalLlmModel.GEMMA_4_E2B, LocalLlmModel.fromRawName("gemma-4-E2B-it"))
        assertEquals(LocalLlmModel.GEMMA_4_E4B, LocalLlmModel.fromRawName("Gemma 4 E4B"))
        assertEquals(LocalLlmModel.GEMMA_4_E4B, LocalLlmModel.fromRawName("gemma-4-E4B-it.litertlm"))
        assertEquals(LocalLlmModel.GEMMA_4_E4B, LocalLlmModel.fromRawName("gemma-4-E4B-it"))
        assertEquals(LocalLlmModel.LFM_3_1_7B_64K, LocalLlmModel.fromRawName("LFM3 1.7B"))
        assertEquals(
            LocalLlmModel.LFM_3_1_7B_64K,
            LocalLlmModel.fromRawName("LFM3-1.7B_int8_64k_fp16.litertlm"),
        )
        assertEquals(
            LocalLlmModel.LFM_3_1_7B_64K,
            LocalLlmModel.fromRawName("LFM3-1.7B_int8_64k_fp16"),
        )
        assertEquals(LocalLlmModel.LFM_3_1_7B_64K, LocalLlmModel.fromRawName("LFM3-1.7B"))
        assertEquals(LocalLlmModel.LFM_3_1_7B_64K, LocalLlmModel.fromRawName("LFM3 1.7B · 64K"))
        assertEquals(LocalLlmModel.LFM_3_1_7B_32K, LocalLlmModel.fromRawName("LFM3 1.7B · 32K"))
        assertEquals(LocalLlmModel.LFM_3_1_7B_32K, LocalLlmModel.fromRawName("LFM3-1.7B_int8_32k_fp16.litertlm"))
        assertNull(LocalLlmModel.fromRawName("unknown-model"))
        assertNull(LocalLlmModel.fromRawName("lfm"))
        assertNull(LocalLlmModel.fromRawName("lfm2.5-1.2b"))
        assertNull(LocalLlmModel.fromRawName("gemma-4-e2b"))
    }
}
