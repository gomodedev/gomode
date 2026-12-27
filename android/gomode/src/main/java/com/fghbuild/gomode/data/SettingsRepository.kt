// Persisted Go Mode service-instance settings backed by DataStore preferences.
//
// The voice setup has two parts. VOICE_SETUP is device-wide: the setup mode, where recognition and
// speech run, the language model kind, and the device speech speed. These pick the session (WebRTC,
// text, or an on-device engine) before any gateway is discovered; car dials and on-device engines
// need no loaded service. GATEWAY_VOICE_SETUPS holds, per normalized gateway URL, one choice per
// mode and the recognition and synthesis model IDs, so a mode switch restores the other mode's
// selection. LOCAL_LLM_MODEL names the local model variant. SPEAKING_VOICES stays keyed by gateway
// and choice, and SYNTHESIS_VOICES by gateway and synthesis model. SavedVoiceSetup edits the three
// voice setup keys in one write. The separate-stages speech selection may be OFF: nothing plays,
// and the transcript and glasses show the replies; VoiceSession.kt documents the session it pins.
//
// The FOLLOW_GATEWAY mode runs gateway recognition and speech with the followed choice, or the
// gateway's WebRTC default. GatewayVoiceChoices resolves it to all-in-one for a native audio choice
// and to separate gateway stages otherwise, the way web/src/VoiceSession.ts derives a missing saved
// setup. Fresh installations and migrated cloud voice use it, because whether a saved cloud choice
// is a native audio model or a composable language model is known only from the gateway catalog.
// A serialized setup without a mode decodes to it. The followed choice has its own field, so an
// explicit all-in-one choice never replaces a followed language model; its serialized name is
// followedChoiceID, and saved setups that name it allInOneChoiceID still decode to it.
// The first read rewrites the former VOICE_MODE, ON_DEVICE_VOICE_ENGINE, and VOICE_CHOICES keys to
// VOICE_SETUP and GATEWAY_VOICE_SETUPS, and the former LFM names in LOCAL_LLM_MODEL to
// LFM_3_1_7B_64K, in one write. When that write fails, the former keys still read as follows while
// VOICE_SETUP is absent, and the first voice setup write replaces them:
//
// | Former value | Voice setup |
// | --- | --- |
// | CLOUD | Follow the gateway; per gateway, the saved WebRTC choice as the followed choice |
// | DEVICE + REMOTE_GATEWAY | Separate stages, device recognition and speech, the saved text choice |
// | DEVICE + LOCAL_LLM | Separate stages, device recognition and speech, the saved local model |
//
// The former engine also becomes the separate-stages language model for cloud voice, so choosing
// device speech later restores it.
//
// Saved glasses: GLASSES_KIND names the kind, HALO or EVEN_G2; without it, as before Even G2,
// HALO_ADDRESS is a Halo's. EVEN_G2_PAIR holds a pair's ID and both arms as JSON (version 1).
// One write replaces the kind and its keys and removes the other kind's. HALO_AUTO_CONNECT
// keeps its name and applies to either kind.
//
// NOTIFICATION_BLOCKED_APPS, a string set of package names, empty by default, lists the apps whose notifications Go
// Mode does not capture; it captures every other app's while it has notification access. SHOW_NOTIFICATIONS_ON_GLASSES,
// on by default, shows each new one on connected glasses.
//
// A JSON value that no longer decodes, such as an enum value a release removed, or that breaks its
// invariants, reads as that key's default and logs the key name; other keys load as saved, and the
// next write of that setting replaces it. The JSON keys are SERVICES, CAR_CALLER_SLOTS,
// EVEN_G2_PAIR, SPEAKING_VOICES, SYNTHESIS_VOICES, VOICE_SETUP, GATEWAY_VOICE_SETUPS, and the
// former VOICE_CHOICES. Only a store that cannot be read at all fails the load.
package com.fghbuild.gomode.data

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Side
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeStorageError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.IOException
import java.util.Locale
import java.util.UUID

@Serializable
data class ServiceInstance(
    val id: String,
    val label: String = "",
    val kind: String = "web",
    val url: String = "",
)

/** VoiceSetupMode selects the gateway's choice, one native audio model, or independently chosen stages. */
@Serializable
enum class VoiceSetupMode {
    /** FOLLOW_GATEWAY runs the followed gateway-speech choice, or the default, with gateway recognition and speech. */
    @SerialName("follow-gateway")
    FOLLOW_GATEWAY,

    /** ALL_IN_ONE runs recognition, reasoning, and speech in one gateway native audio model. */
    @SerialName("all-in-one")
    ALL_IN_ONE,

    /** SEPARATE_STAGES selects recognition, the language model, and speech independently. */
    @SerialName("separate-stages")
    SEPARATE_STAGES,
}

/** SpeechStageLocation names where a recognition or speech stage runs. */
@Serializable
enum class SpeechStageLocation {
    @SerialName("device")
    DEVICE,

    @SerialName("gateway")
    GATEWAY,
}

/**
 * SpeechOutput is the separate-stages speech selection: where speech runs, or OFF for no sound at
 * all. OFF owns the stage as device speech does, so the gateway sends only text, and then speaks
 * nothing.
 */
@Serializable
enum class SpeechOutput {
    @SerialName("device")
    DEVICE,

    @SerialName("gateway")
    GATEWAY,

    @SerialName("off")
    OFF,
    ;

    /** Who owns the speech stage. */
    val location: SpeechStageLocation
        get() = if (this == GATEWAY) SpeechStageLocation.GATEWAY else SpeechStageLocation.DEVICE

    companion object {
        /** The speech that [location] owns and plays. */
        fun at(location: SpeechStageLocation) = if (location == SpeechStageLocation.GATEWAY) GATEWAY else DEVICE
    }
}

/** VoiceLanguageModel selects where the language model of separate stages runs. */
@Serializable
enum class VoiceLanguageModel {
    /** GATEWAY runs a gateway choice. */
    @SerialName("gateway")
    GATEWAY,

    /** LOCAL_LLM runs a compact conversational model locally on device. */
    @SerialName("local-llm")
    LOCAL_LLM,
}

/** Device speech speeds as multiples of the voice's normal rate; web/src/VoiceSession.ts BROWSER_SPEECH_RATES. */
val DEVICE_SPEECH_RATES: List<Float> = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

/**
 * VoiceSetupPreference is the device-wide voice setup.
 *
 * [recognition], [speech], and [languageModel] are the separate-stages selections; other modes
 * keep them for a later switch back. [deviceSpeechVoice] and [deviceSpeechRate] apply whenever the
 * device speaks; an empty [deviceSpeechVoice] uses the engine's default voice for the voice language.
 */
@Serializable
data class VoiceSetupPreference(
    val mode: VoiceSetupMode = VoiceSetupMode.FOLLOW_GATEWAY,
    val recognition: SpeechStageLocation = SpeechStageLocation.DEVICE,
    val speech: SpeechOutput = SpeechOutput.DEVICE,
    val languageModel: VoiceLanguageModel = VoiceLanguageModel.GATEWAY,
    /** The Android TextToSpeech voice name, or empty for the engine's default. */
    val deviceSpeechVoice: String = "",
    val deviceSpeechRate: Float = 1f,
) {
    init {
        require(deviceSpeechRate in DEVICE_SPEECH_RATES) { "Choose an available speaking speed" }
    }

    /** The language model sessions run: only separate stages run one on the device. */
    val effectiveLanguageModel: VoiceLanguageModel
        get() =
            when (mode) {
                VoiceSetupMode.FOLLOW_GATEWAY, VoiceSetupMode.ALL_IN_ONE -> VoiceLanguageModel.GATEWAY
                VoiceSetupMode.SEPARATE_STAGES -> languageModel
            }

    /** Where recognition runs; on-device language models require device recognition and speech. */
    val effectiveRecognition: SpeechStageLocation
        get() = effectiveLocation(recognition)

    /** Where speech runs; on-device language models require device recognition and speech. */
    val effectiveSpeech: SpeechStageLocation
        get() = effectiveLocation(speech.location)

    /** Separate stages play no sound; other modes always speak through the gateway. */
    val speechOff: Boolean
        get() = mode == VoiceSetupMode.SEPARATE_STAGES && speech == SpeechOutput.OFF

    /** Separate stages that play no sound, keeping the other selections. */
    fun withSpeechOff(): VoiceSetupPreference = copy(mode = VoiceSetupMode.SEPARATE_STAGES, speech = SpeechOutput.OFF)

    /** Separate stages with [model] as the language model, keeping the other selections. */
    fun withLanguageModel(model: VoiceLanguageModel): VoiceSetupPreference =
        copy(mode = VoiceSetupMode.SEPARATE_STAGES, languageModel = model)

    /** Separate stages with [stage] at [location], keeping the other selections. */
    fun withStage(
        stage: SpeechStage,
        location: SpeechStageLocation,
    ): VoiceSetupPreference =
        when (stage) {
            SpeechStage.RECOGNITION -> {
                copy(mode = VoiceSetupMode.SEPARATE_STAGES, recognition = location)
            }

            SpeechStage.SYNTHESIS -> {
                copy(mode = VoiceSetupMode.SEPARATE_STAGES, speech = SpeechOutput.at(location))
            }
        }

    /** Where [stage] runs; on-device language models require device recognition and speech. */
    fun effectiveLocation(stage: SpeechStage): SpeechStageLocation =
        when (stage) {
            SpeechStage.RECOGNITION -> effectiveRecognition
            SpeechStage.SYNTHESIS -> effectiveSpeech
        }

    /** Both stages run on the device, so turns travel as text or stay on the device. */
    val deviceSpeech: Boolean
        get() = effectiveRecognition == SpeechStageLocation.DEVICE && effectiveSpeech == SpeechStageLocation.DEVICE

    private fun effectiveLocation(location: SpeechStageLocation): SpeechStageLocation =
        when (mode) {
            VoiceSetupMode.FOLLOW_GATEWAY, VoiceSetupMode.ALL_IN_ONE -> {
                SpeechStageLocation.GATEWAY
            }

            VoiceSetupMode.SEPARATE_STAGES -> {
                if (languageModel == VoiceLanguageModel.GATEWAY) location else SpeechStageLocation.DEVICE
            }
        }
}

/** GatewayVoiceSetup remembers one gateway's selections for each setup mode. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class GatewayVoiceSetup(
    /** The choice following the gateway runs, of either kind. */
    @SerialName("followedChoiceID") @JsonNames("allInOneChoiceID") val followedChoiceID: String? = null,
    /** The native audio choice of the all-in-one mode. */
    @SerialName("nativeChoiceID") val allInOneChoiceID: String? = null,
    @SerialName("separateStagesChoiceID") val separateStagesChoiceID: String? = null,
    @SerialName("recognitionModelID") val recognitionModelID: String? = null,
    @SerialName("synthesisModelID") val synthesisModelID: String? = null,
) {
    fun choiceID(mode: VoiceSetupMode): String? =
        when (mode) {
            VoiceSetupMode.FOLLOW_GATEWAY -> followedChoiceID
            VoiceSetupMode.ALL_IN_ONE -> allInOneChoiceID
            VoiceSetupMode.SEPARATE_STAGES -> separateStagesChoiceID
        }

    /** Saves [choiceID] as the choice of [mode]. */
    fun withChoice(
        mode: VoiceSetupMode,
        choiceID: String,
    ): GatewayVoiceSetup =
        when (mode) {
            VoiceSetupMode.FOLLOW_GATEWAY -> copy(followedChoiceID = choiceID)
            VoiceSetupMode.ALL_IN_ONE -> copy(allInOneChoiceID = choiceID)
            VoiceSetupMode.SEPARATE_STAGES -> copy(separateStagesChoiceID = choiceID)
        }

    fun modelID(stage: SpeechStage): String? =
        when (stage) {
            SpeechStage.RECOGNITION -> recognitionModelID
            SpeechStage.SYNTHESIS -> synthesisModelID
        }

    fun withModel(
        stage: SpeechStage,
        modelID: String,
    ): GatewayVoiceSetup =
        when (stage) {
            SpeechStage.RECOGNITION -> copy(recognitionModelID = modelID)
            SpeechStage.SYNTHESIS -> copy(synthesisModelID = modelID)
        }
}

/**
 * SavedVoiceSetup is what one voice setup write edits: the device-wide setup, one gateway's
 * selections, and the local model variant.
 */
data class SavedVoiceSetup(
    val preference: VoiceSetupPreference,
    /** Empty when the write names no gateway; such a write cannot change it. */
    val gateway: GatewayVoiceSetup,
    val localLlmModel: LocalLlmModel,
)

/** SpeechStage names a gateway speech model slot. */
enum class SpeechStage {
    RECOGNITION,
    SYNTHESIS,
}

// SERVER_TOOLS picks how gateway and local-model conversations reach the active server's tools.
// Unknown or absent values read as DISCOVER.
enum class ServerTools {
    // Declares the active server's MCP and frontend tools by name. A switch restarts the model session.
    DECLARE,

    // Declares stable catalog tools; the model discovers the active server's schemas on demand.
    DISCOVER,
}

// Each variant owns a separate installed weight file.
enum class LocalLlmModel(
    val label: String,
    val fileName: String,
    // Includes instructions, tool schemas, history, reasoning, and output.
    // LFM3 must match its exported cache shape; a smaller runtime limit does not shrink the graph.
    val maxNumTokens: Int,
    val topK: Int,
    val topP: Double,
    val temperature: Double,
) {
    GEMMA_4_E2B(
        label = "Gemma 4 E2B",
        fileName = "gemma-4-E2B-it.litertlm",
        maxNumTokens = 10_240,
        topK = 64,
        topP = 0.95,
        temperature = 1.0,
    ),
    GEMMA_4_E4B(
        label = "Gemma 4 E4B",
        fileName = "gemma-4-E4B-it.litertlm",
        maxNumTokens = 10_240,
        topK = 64,
        topP = 0.95,
        temperature = 1.0,
    ),
    LFM_3_1_7B_64K(
        label = "LFM3 1.7B · 64K",
        fileName = "LFM3-1.7B_int8_64k_fp16.litertlm",
        maxNumTokens = 65_536,
        topK = 50,
        topP = 1.0,
        temperature = 0.1,
    ),
    LFM_3_1_7B_32K(
        label = "LFM3 1.7B · 32K",
        fileName = "LFM3-1.7B_int8_32k_fp16.litertlm",
        maxNumTokens = 32_768,
        topK = 50,
        topP = 1.0,
        temperature = 0.1,
    ),
    ;

    val isLfm3: Boolean get() = this == LFM_3_1_7B_64K || this == LFM_3_1_7B_32K

    private fun matches(raw: String): Boolean {
        val clean = raw.removeSuffix(".litertlm")
        val fileStem = fileName.removeSuffix(".litertlm")
        val lfm3Alias = clean.equals("LFM3 1.7B", ignoreCase = true) || clean.equals("LFM3-1.7B", ignoreCase = true)
        return (this == LFM_3_1_7B_64K && lfm3Alias) ||
            clean.equals(label, ignoreCase = true) ||
            clean.equals(fileStem, ignoreCase = true)
    }

    companion object {
        fun fromRawName(raw: String): LocalLlmModel? = entries.firstOrNull { it.matches(raw) }
    }
}

const val DEFAULT_VOICE_LANGUAGE_TAG = "en-US"

internal const val MAX_CAR_CALLER_SLOT = 99

sealed interface SettingsLoadState {
    data object Loading : SettingsLoadState

    data object Ready : SettingsLoadState

    data class Failed(
        val message: UserText,
    ) : SettingsLoadState
}

/**
 * What a saved gateway speaking voice belongs to: a choice, or the synthesis model that a composable
 * choice speaks through.
 */
sealed interface SpeakingVoiceOwner {
    val id: String

    data class Choice(
        override val id: String,
    ) : SpeakingVoiceOwner

    data class SynthesisModel(
        override val id: String,
    ) : SpeakingVoiceOwner
}

data class SettingsState(
    val activeServiceURL: String = "",
    val glasses: GlassesDevice? = null,
    val glassesAutoConnect: Boolean = false,
    val services: List<ServiceInstance> = emptyList(),
    val activeServiceId: String = "",
    val voiceSetup: VoiceSetupPreference = VoiceSetupPreference(),
    val voiceLanguageTag: String = DEFAULT_VOICE_LANGUAGE_TAG,
    val showReasoning: Boolean = false,
    val serverTools: ServerTools = ServerTools.DISCOVER,
    val showUsageStats: Boolean = false,
    val showTranscriptOnGlasses: Boolean = true,
    val showNotificationsOnGlasses: Boolean = true,
    val localLlmModel: LocalLlmModel = LocalLlmModel.GEMMA_4_E2B,
    val voiceAudioDeviceType: Int? = null,
    /** Saved selections per normalized gateway URL. */
    val gatewayVoiceSetups: Map<String, GatewayVoiceSetup> = emptyMap(),
    val speakingVoices: Map<String, Map<String, String>> = emptyMap(),
    /** Saved voices per normalized gateway URL and synthesis model ID. */
    val synthesisVoices: Map<String, Map<String, String>> = emptyMap(),
    val carCallerSlots: Map<String, Int> = emptyMap(),
    val showServiceOnLockScreen: Boolean = false,
    /** Package names whose notifications Go Mode does not capture. */
    val notificationBlockedApps: Set<String> = emptySet(),
    val loadState: SettingsLoadState = SettingsLoadState.Loading,
)

/**
 * Reads and writes the settings in [dataStore]. [scope] publishes [settings] from the moment of
 * construction until it is cancelled; it runs the store's reads and their decoding, so the default
 * runs them on IO for the life of the process. Unit tests pass a scope that publishes in test time
 * or within each write, so no test waits on another thread for settings.
 */
class SettingsRepository(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val json = Json { ignoreUnknownKeys = true }

    private object Keys {
        val SERVICES = stringPreferencesKey("SERVICES")
        val CAR_CALLER_SLOTS = stringPreferencesKey("CAR_CALLER_SLOTS")
        val SHOW_SERVICE_ON_LOCK_SCREEN = booleanPreferencesKey("SHOW_SERVICE_ON_LOCK_SCREEN")
        val ACTIVE_SERVICE_ID = stringPreferencesKey("ACTIVE_SERVICE_ID")
        val GLASSES_KIND = stringPreferencesKey("GLASSES_KIND")
        val HALO_ADDRESS = stringPreferencesKey("HALO_ADDRESS")
        val EVEN_G2_PAIR = stringPreferencesKey("EVEN_G2_PAIR")
        val HALO_AUTO_CONNECT = booleanPreferencesKey("HALO_AUTO_CONNECT")
        val SPEAKING_VOICES = stringPreferencesKey("SPEAKING_VOICES")
        val SYNTHESIS_VOICES = stringPreferencesKey("SYNTHESIS_VOICES")
        val VOICE_SETUP = stringPreferencesKey("VOICE_SETUP")
        val GATEWAY_VOICE_SETUPS = stringPreferencesKey("GATEWAY_VOICE_SETUPS")
        val VOICE_LANGUAGE_TAG = stringPreferencesKey("VOICE_LANGUAGE_TAG")
        val SHOW_REASONING = booleanPreferencesKey("SHOW_REASONING")
        val SERVER_TOOLS = stringPreferencesKey("SERVER_TOOLS")
        val SHOW_USAGE_STATS = booleanPreferencesKey("SHOW_USAGE_STATS")
        val SHOW_TRANSCRIPT_ON_GLASSES = booleanPreferencesKey("SHOW_TRANSCRIPT_ON_GLASSES")
        val SHOW_NOTIFICATIONS_ON_GLASSES = booleanPreferencesKey("SHOW_NOTIFICATIONS_ON_GLASSES")
        val LOCAL_LLM_MODEL = stringPreferencesKey("LOCAL_LLM_MODEL")
        val VOICE_AUDIO_DEVICE_TYPE = intPreferencesKey("VOICE_AUDIO_DEVICE_TYPE")
        val NOTIFICATION_BLOCKED_APPS = stringSetPreferencesKey("NOTIFICATION_BLOCKED_APPS")

        // TODO: delete VOICE_CHOICES, VOICE_MODE, and ON_DEVICE_VOICE_ENGINE once the first release tag that
        // writes VOICE_SETUP and GATEWAY_VOICE_SETUPS is more than 90 days old.
        val LEGACY_VOICE_CHOICES = stringPreferencesKey("VOICE_CHOICES")
        val LEGACY_VOICE_MODE = stringPreferencesKey("VOICE_MODE")
        val LEGACY_ON_DEVICE_VOICE_ENGINE = stringPreferencesKey("ON_DEVICE_VOICE_ENGINE")
    }

    val settings: StateFlow<SettingsState> =
        dataStore.data
            // Persist assignments before publishing Ready, including for existing installations.
            .onStart {
                rewriteLegacySettings()
                dataStore.edit(::assignCarCallerSlots)
            }.map { prefs ->
                val services = decodeServices(prefs)
                val activeId = prefs[Keys.ACTIVE_SERVICE_ID] ?: services.firstOrNull()?.id ?: ""
                val active = services.firstOrNull { it.id == activeId } ?: services.firstOrNull()
                SettingsState(
                    activeServiceURL = active?.url ?: "",
                    loadState = SettingsLoadState.Ready,
                    voiceSetup = decodeVoiceSetup(prefs),
                    gatewayVoiceSetups = decodeGatewayVoiceSetups(prefs),
                    speakingVoices = decodeVoices(prefs, Keys.SPEAKING_VOICES),
                    synthesisVoices = decodeVoices(prefs, Keys.SYNTHESIS_VOICES),
                    carCallerSlots = decodeCarCallerSlots(prefs),
                    showServiceOnLockScreen = prefs[Keys.SHOW_SERVICE_ON_LOCK_SCREEN] ?: false,
                    glasses = decodeGlasses(prefs),
                    glassesAutoConnect = prefs[Keys.HALO_AUTO_CONNECT] ?: false,
                    services = services,
                    activeServiceId = active?.id ?: "",
                    voiceAudioDeviceType = prefs[Keys.VOICE_AUDIO_DEVICE_TYPE],
                    voiceLanguageTag = prefs[Keys.VOICE_LANGUAGE_TAG] ?: DEFAULT_VOICE_LANGUAGE_TAG,
                    showReasoning = prefs[Keys.SHOW_REASONING] ?: false,
                    serverTools =
                        ServerTools.entries.firstOrNull { it.name == prefs[Keys.SERVER_TOOLS] } ?: ServerTools.DISCOVER,
                    showUsageStats = prefs[Keys.SHOW_USAGE_STATS] ?: false,
                    showTranscriptOnGlasses = prefs[Keys.SHOW_TRANSCRIPT_ON_GLASSES] ?: true,
                    showNotificationsOnGlasses = prefs[Keys.SHOW_NOTIFICATIONS_ON_GLASSES] ?: true,
                    localLlmModel = decodeLocalLlmModel(prefs),
                    notificationBlockedApps = prefs[Keys.NOTIFICATION_BLOCKED_APPS] ?: emptySet(),
                )
            }.catch {
                emit(
                    SettingsState(
                        loadState =
                            SettingsLoadState.Failed(
                                UserText.Failure(R.string.failed_read_settings, it.describeStorageError()),
                            ),
                    ),
                )
            }.stateIn(scope, SharingStarted.Eagerly, SettingsState())

    suspend fun addService(
        label: String,
        url: String,
    ): String {
        val normalizedURL = normalizeURL(url)
        val id = UUID.randomUUID().toString()
        dataStore.edit { prefs ->
            val services = decodeServices(prefs)
            val service =
                ServiceInstance(
                    id = id,
                    label = serviceLabel(label),
                    url = normalizedURL,
                )
            require(!aliasTaken(services, id, service.label)) { "Another service is named ${service.label}" }
            require(!urlTaken(services, id, normalizedURL)) { "Another service uses $normalizedURL" }
            prefs[Keys.SERVICES] = json.encodeToString(services + service)
            assignCarCallerSlots(prefs)
            prefs[Keys.ACTIVE_SERVICE_ID] = id
        }
        return id
    }

    suspend fun updateService(
        id: String,
        label: String,
        url: String,
    ) {
        val normalizedURL = normalizeURL(url)
        dataStore.edit { prefs ->
            val services = decodeServices(prefs)
            require(services.any { it.id == id }) { "Unknown service ID: $id" }
            val alias = serviceLabel(label)
            require(!aliasTaken(services, id, alias)) { "Another service is named $alias" }
            require(!urlTaken(services, id, normalizedURL)) { "Another service uses $normalizedURL" }
            prefs[Keys.SERVICES] =
                json.encodeToString(
                    services.map { service ->
                        if (service.id == id) {
                            service.copy(label = alias, url = normalizedURL)
                        } else {
                            service
                        }
                    },
                )
        }
    }

    // Voice choices stay keyed by gateway, which other services can share.
    suspend fun removeService(id: String) {
        dataStore.edit { prefs ->
            val services = decodeServices(prefs)
            require(services.any { it.id == id }) { "Unknown service ID: $id" }
            prefs[Keys.SERVICES] = json.encodeToString(services.filter { it.id != id })
            assignCarCallerSlots(prefs)
            if (prefs[Keys.ACTIVE_SERVICE_ID] == id) prefs.remove(Keys.ACTIVE_SERVICE_ID)
        }
    }

    suspend fun switchService(id: String) {
        dataStore.edit { prefs ->
            val services = decodeServices(prefs)
            require(services.any { it.id == id }) { "Unknown service ID: $id" }
            prefs[Keys.ACTIVE_SERVICE_ID] = id
        }
    }

    suspend fun cycleService() {
        dataStore.edit { prefs ->
            val services = decodeServices(prefs)
            if (services.size < 2) return@edit
            val currentId = prefs[Keys.ACTIVE_SERVICE_ID] ?: services.first().id
            val currentIndex = services.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
            prefs[Keys.ACTIVE_SERVICE_ID] = services[(currentIndex + 1) % services.size].id
        }
    }

    /** Saves [glasses] in place of the saved glasses of either kind; null forgets them. */
    suspend fun updateGlasses(glasses: GlassesDevice?) {
        dataStore.edit { prefs ->
            prefs.remove(Keys.GLASSES_KIND)
            prefs.remove(Keys.HALO_ADDRESS)
            prefs.remove(Keys.EVEN_G2_PAIR)
            when (glasses) {
                null -> {}

                is GlassesDevice.Halo -> {
                    prefs[Keys.GLASSES_KIND] = GLASSES_KIND_HALO
                    prefs[Keys.HALO_ADDRESS] = glasses.address
                }

                is GlassesDevice.EvenG2 -> {
                    val pair = glasses.pair
                    prefs[Keys.GLASSES_KIND] = GLASSES_KIND_EVEN_G2
                    prefs[Keys.EVEN_G2_PAIR] =
                        json.encodeToString(
                            SavedG2Pair(pair.id, SavedG2Arm(pair.left), SavedG2Arm(pair.right)),
                        )
                }
            }
        }
    }

    suspend fun updateGlassesAutoConnect(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.HALO_AUTO_CONNECT] = enabled
        }
    }

    /** Edits the voice setup and, when [gatewayURL] is set, that gateway's selections, in one write. */
    suspend fun updateSavedVoiceSetup(
        gatewayURL: String?,
        transform: (SavedVoiceSetup) -> SavedVoiceSetup,
    ) {
        val gateway = gatewayURL?.let(::normalizeURL)
        require(gateway == null || gateway.isNotEmpty()) { "Voice gateway is unknown" }
        dataStore.edit { prefs -> editSavedVoiceSetup(prefs, gateway, transform) }
    }

    /** Saves [choiceID] as the choice of the setup mode [transform] yields, in one write. */
    suspend fun updateVoiceChoice(
        gatewayURL: String,
        choiceID: String,
        transform: (SavedVoiceSetup) -> SavedVoiceSetup,
    ) {
        require(choiceID.isNotBlank()) { "Select a voice choice" }
        updateSavedVoiceSetup(gatewayURL) { saved ->
            transform(saved).let { it.copy(gateway = it.gateway.withChoice(it.preference.mode, choiceID)) }
        }
    }

    /** Saves one stage's gateway model for composable language models with the setup [transform] yields. */
    suspend fun updateSpeechModel(
        gatewayURL: String,
        stage: SpeechStage,
        modelID: String,
        transform: (SavedVoiceSetup) -> SavedVoiceSetup,
    ) {
        require(modelID.isNotBlank()) { "Select a speech model" }
        updateSavedVoiceSetup(gatewayURL) { saved ->
            transform(saved).let { it.copy(gateway = it.gateway.withModel(stage, modelID)) }
        }
    }

    suspend fun updateShowServiceOnLockScreen(enabled: Boolean) {
        dataStore.edit { it[Keys.SHOW_SERVICE_ON_LOCK_SCREEN] = enabled }
    }

    suspend fun updateVoiceLanguageTag(tag: String) {
        val normalized = normalizeVoiceLanguageTag(tag)
        dataStore.edit { prefs -> prefs[Keys.VOICE_LANGUAGE_TAG] = normalized }
    }

    suspend fun updateShowReasoning(enabled: Boolean) {
        dataStore.edit { it[Keys.SHOW_REASONING] = enabled }
    }

    suspend fun updateServerTools(mode: ServerTools) {
        dataStore.edit { it[Keys.SERVER_TOOLS] = mode.name }
    }

    suspend fun updateShowUsageStats(enabled: Boolean) {
        dataStore.edit { it[Keys.SHOW_USAGE_STATS] = enabled }
    }

    suspend fun updateShowTranscriptOnGlasses(enabled: Boolean) {
        dataStore.edit { it[Keys.SHOW_TRANSCRIPT_ON_GLASSES] = enabled }
    }

    suspend fun updateShowNotificationsOnGlasses(enabled: Boolean) {
        dataStore.edit { it[Keys.SHOW_NOTIFICATIONS_ON_GLASSES] = enabled }
    }

    /** Adds [packageName] to the apps whose notifications Go Mode does not capture, or removes it. */
    suspend fun updateNotificationBlockedApp(
        packageName: String,
        blocked: Boolean,
    ) {
        dataStore.edit { prefs ->
            val apps = prefs[Keys.NOTIFICATION_BLOCKED_APPS] ?: emptySet()
            prefs[Keys.NOTIFICATION_BLOCKED_APPS] = if (blocked) apps + packageName else apps - packageName
        }
    }

    suspend fun updateVoiceAudioDeviceType(type: Int) {
        dataStore.edit { prefs -> prefs[Keys.VOICE_AUDIO_DEVICE_TYPE] = type }
    }

    /** Saves [voiceName] for [owner] with the voice setup [transform] yields, in one write. */
    suspend fun updateSpeakingVoice(
        gatewayURL: String,
        owner: SpeakingVoiceOwner,
        voiceName: String,
        transform: (SavedVoiceSetup) -> SavedVoiceSetup,
    ) {
        require(owner.id.isNotBlank() && (voiceName.isEmpty() || voiceName.isNotBlank())) { "Select a speaking voice" }
        val gateway = normalizeURL(gatewayURL)
        require(gateway.isNotEmpty()) { "Voice gateway is unknown" }
        val key =
            when (owner) {
                is SpeakingVoiceOwner.Choice -> Keys.SPEAKING_VOICES
                is SpeakingVoiceOwner.SynthesisModel -> Keys.SYNTHESIS_VOICES
            }
        dataStore.edit { prefs ->
            editSavedVoiceSetup(prefs, gateway, transform)
            val saved = decodeVoices(prefs, key)
            val owners = saved[gateway].orEmpty() + (owner.id to voiceName)
            prefs[key] = json.encodeToString(saved + (gateway to owners))
        }
    }

    // Rewrites the former keys and names to the current ones in one edit, so they do not outlast
    // their readers on an installation that never saves settings. A failed rewrite keeps them
    // readable through the decoders below and only logs.
    private suspend fun rewriteLegacySettings() {
        try {
            dataStore.edit { prefs ->
                // TODO: delete VOICE_CHOICES, VOICE_MODE, and ON_DEVICE_VOICE_ENGINE once the first release tag
                // that writes VOICE_SETUP and GATEWAY_VOICE_SETUPS is more than 90 days old.
                if (Keys.LEGACY_VOICE_MODE in prefs ||
                    Keys.LEGACY_ON_DEVICE_VOICE_ENGINE in prefs ||
                    Keys.LEGACY_VOICE_CHOICES in prefs
                ) {
                    writeVoiceSetup(prefs, decodeVoiceSetup(prefs), decodeGatewayVoiceSetups(prefs))
                }
                // TODO: delete the former LOCAL_LLM_MODEL names once the first release tag that writes
                // LFM_3_1_7B_64K is more than 90 days old.
                if (prefs[Keys.LOCAL_LLM_MODEL] in LEGACY_LFM_3_MODEL_NAMES) {
                    prefs[Keys.LOCAL_LLM_MODEL] = LocalLlmModel.LFM_3_1_7B_64K.name
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Unable to rewrite former settings; reading them as saved", e)
        }
    }

    private fun decodeVoices(
        prefs: Preferences,
        key: Preferences.Key<String>,
    ): Map<String, Map<String, String>> =
        decodeOrNull(prefs, key) { json.decodeFromString<Map<String, Map<String, String>>>(it) } ?: emptyMap()

    // Null when [key] is absent or unreadable; serialization errors are IllegalArgumentExceptions,
    // like failed invariants.
    private fun <T> decodeOrNull(
        prefs: Preferences,
        key: Preferences.Key<String>,
        decode: (String) -> T,
    ): T? {
        val encoded = prefs[key] ?: return null
        return try {
            decode(encoded)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Unreadable saved setting ${key.name}; using its default", e)
            null
        }
    }

    // Each saved server keeps its slot; a removed server frees its slot for the next new one, and
    // the car's next contact sync picks up the change. Exhaustion only disables fixed-server
    // contacts; services and the generic Go Mode shortcut remain available.
    private fun assignCarCallerSlots(prefs: MutablePreferences) {
        val servers = decodeServices(prefs)
        val ids = servers.mapTo(HashSet()) { it.id }
        val slots = decodeCarCallerSlots(prefs).filterKeys { it in ids }.toMutableMap()
        val used = slots.values.toMutableSet()
        for (server in servers) {
            if (server.id.isBlank() || server.id in slots) continue
            val slot = (1..MAX_CAR_CALLER_SLOT).firstOrNull { it !in used } ?: break
            slots[server.id] = slot
            used.add(slot)
        }
        prefs[Keys.CAR_CALLER_SLOTS] = json.encodeToString(slots)
    }

    private fun decodeCarCallerSlots(prefs: Preferences): Map<String, Int> =
        decodeOrNull(prefs, Keys.CAR_CALLER_SLOTS) { encoded ->
            val slots = json.decodeFromString<Map<String, Int>>(encoded)
            require(
                slots.keys.none(String::isBlank) &&
                    slots.values.all { it in 1..MAX_CAR_CALLER_SLOT } &&
                    slots.values.toSet().size == slots.size,
            ) { "Invalid saved car contact assignments" }
            slots
        } ?: emptyMap()

    private fun editSavedVoiceSetup(
        prefs: MutablePreferences,
        gateway: String?,
        transform: (SavedVoiceSetup) -> SavedVoiceSetup,
    ) {
        val gateways = decodeGatewayVoiceSetups(prefs)
        val saved =
            SavedVoiceSetup(
                decodeVoiceSetup(prefs),
                gateway?.let { gateways[it] } ?: GatewayVoiceSetup(),
                decodeLocalLlmModel(prefs),
            )
        val edited = transform(saved)
        require(gateway != null || edited.gateway == saved.gateway) { "Voice gateway is unknown" }
        writeVoiceSetup(
            prefs,
            edited.preference,
            if (gateway == null) gateways else gateways + (gateway to edited.gateway),
        )
        if (edited.localLlmModel != saved.localLlmModel) prefs[Keys.LOCAL_LLM_MODEL] = edited.localLlmModel.name
    }

    // Both voice setup keys are written together, so neither falls back to the former keys alone.
    private fun writeVoiceSetup(
        prefs: MutablePreferences,
        setup: VoiceSetupPreference,
        gateways: Map<String, GatewayVoiceSetup>,
    ) {
        prefs[Keys.VOICE_SETUP] = json.encodeToString(setup)
        prefs[Keys.GATEWAY_VOICE_SETUPS] = json.encodeToString(gateways)
        prefs.remove(Keys.LEGACY_VOICE_MODE)
        prefs.remove(Keys.LEGACY_ON_DEVICE_VOICE_ENGINE)
        prefs.remove(Keys.LEGACY_VOICE_CHOICES)
    }

    private fun decodeVoiceSetup(prefs: Preferences): VoiceSetupPreference =
        if (Keys.VOICE_SETUP in prefs) {
            decodeOrNull(prefs, Keys.VOICE_SETUP) { json.decodeFromString<VoiceSetupPreference>(it) }
                ?: VoiceSetupPreference()
        } else {
            legacyVoiceSetup(prefs[Keys.LEGACY_VOICE_MODE], prefs[Keys.LEGACY_ON_DEVICE_VOICE_ENGINE])
        }

    private fun decodeGatewayVoiceSetups(prefs: Preferences): Map<String, GatewayVoiceSetup> {
        if (Keys.GATEWAY_VOICE_SETUPS !in prefs) return legacyGatewayVoiceSetups(prefs)
        return decodeOrNull(prefs, Keys.GATEWAY_VOICE_SETUPS) { encoded ->
            val setups = json.decodeFromString<Map<String, GatewayVoiceSetup>>(encoded)
            require(
                setups.keys.none(String::isBlank) &&
                    setups.values.all { setup ->
                        listOf(
                            setup.followedChoiceID,
                            setup.allInOneChoiceID,
                            setup.separateStagesChoiceID,
                            setup.recognitionModelID,
                            setup.synthesisModelID,
                        ).all { it == null || it.isNotBlank() }
                    },
            ) { "Invalid saved voice setup" }
            setups
        } ?: emptyMap()
    }

    // The former WebRTC family was cloud voice and the text family was device speech.
    //
    // TODO: delete VOICE_CHOICES once the first release tag that writes GATEWAY_VOICE_SETUPS is more than 90
    // days old.
    private fun legacyGatewayVoiceSetups(prefs: Preferences): Map<String, GatewayVoiceSetup> =
        decodeOrNull(prefs, Keys.LEGACY_VOICE_CHOICES) { encoded ->
            val parsed = json.parseToJsonElement(encoded)
            // A build with one selection per gateway stored plain strings. It
            // cannot be mapped to a family, so each family uses its advertised default.
            if (parsed is JsonObject && parsed.values.all { it is JsonPrimitive }) {
                emptyMap()
            } else {
                json.decodeFromJsonElement<Map<String, Map<String, String>>>(parsed).mapValues { (_, families) ->
                    GatewayVoiceSetup(
                        followedChoiceID = families["webrtc"]?.takeIf(String::isNotBlank),
                        separateStagesChoiceID = families["text"]?.takeIf(String::isNotBlank),
                    )
                }
            }
        } ?: emptyMap()

    private fun decodeLocalLlmModel(prefs: Preferences): LocalLlmModel =
        when (val saved = prefs[Keys.LOCAL_LLM_MODEL]) {
            in LEGACY_LFM_3_MODEL_NAMES -> LocalLlmModel.LFM_3_1_7B_64K
            else -> LocalLlmModel.entries.firstOrNull { it.name == saved }
        } ?: LocalLlmModel.GEMMA_4_E2B

    // Glasses of a kind a newer version saved read as none.
    private fun decodeGlasses(prefs: Preferences): GlassesDevice? =
        when (prefs[Keys.GLASSES_KIND] ?: GLASSES_KIND_HALO) {
            GLASSES_KIND_HALO -> {
                prefs[Keys.HALO_ADDRESS]?.takeIf(String::isNotBlank)?.let(GlassesDevice::Halo)
            }

            GLASSES_KIND_EVEN_G2 -> {
                decodeOrNull(prefs, Keys.EVEN_G2_PAIR) { encoded ->
                    val saved = json.decodeFromString<SavedG2Pair>(encoded)
                    GlassesDevice.EvenG2(
                        G2Pair(saved.id, saved.left.arm(G2Side.LEFT), saved.right.arm(G2Side.RIGHT)),
                    )
                }
            }

            else -> {
                null
            }
        }

    private fun decodeServices(prefs: Preferences): List<ServiceInstance> =
        decodeOrNull(prefs, Keys.SERVICES) { json.decodeFromString<List<ServiceInstance>>(it) } ?: emptyList()

    companion object {
        private const val TAG = "GoModeSettings"
        private const val DEFAULT_SERVICE_LABEL = "Service"
        private const val GLASSES_KIND_HALO = "HALO"
        private const val GLASSES_KIND_EVEN_G2 = "EVEN_G2"

        /**
         * Former LOCAL_LLM_MODEL names that read as LFM_3_1_7B_64K.
         *
         * TODO: delete the former LOCAL_LLM_MODEL names once the first release tag that writes LFM_3_1_7B_64K is
         * more than 90 days old.
         */
        private val LEGACY_LFM_3_MODEL_NAMES = setOf("LFM_2_5_1_2B", "LFM_2_5_2_6B", "LFM_3_1_7B")

        /**
         * Maps the former voice mode and on-device engine values onto the voice setup.
         *
         * TODO: delete VOICE_MODE and ON_DEVICE_VOICE_ENGINE once the first release tag that writes VOICE_SETUP is
         * more than 90 days old.
         */
        internal fun legacyVoiceSetup(
            mode: String?,
            engine: String?,
        ): VoiceSetupPreference {
            val languageModel =
                when (engine) {
                    "LOCAL_LLM" -> VoiceLanguageModel.LOCAL_LLM
                    else -> VoiceLanguageModel.GATEWAY
                }
            return VoiceSetupPreference(
                mode = if (mode == "DEVICE") VoiceSetupMode.SEPARATE_STAGES else VoiceSetupMode.FOLLOW_GATEWAY,
                languageModel = languageModel,
            )
        }

        fun normalizeURL(url: String): String = url.trim().trimEnd('/')

        /** serviceLabel returns the alias saved for an entered [label]. */
        fun serviceLabel(label: String): String = label.trim().ifEmpty { DEFAULT_SERVICE_LABEL }

        /**
         * aliasTaken reports whether a service other than [id] already uses [label].
         *
         * Voice server selection and car contacts present services by alias, so aliases are
         * unique regardless of case.
         */
        fun aliasTaken(
            services: List<ServiceInstance>,
            id: String?,
            label: String,
        ): Boolean {
            val alias = serviceLabel(label)
            return services.any { it.id != id && it.label.equals(alias, ignoreCase = true) }
        }

        /** urlTaken reports whether a service other than [id] already uses [url] once normalized. */
        fun urlTaken(
            services: List<ServiceInstance>,
            id: String?,
            url: String,
        ): Boolean {
            val normalized = normalizeURL(url)
            return services.any { it.id != id && it.url == normalized }
        }

        fun normalizeVoiceLanguageTag(tag: String): String {
            val locale = Locale.Builder().setLanguageTag(tag.trim()).build()
            require(
                locale.language.isNotEmpty() && locale.language != "und",
            ) { "Specify a language tag, such as en-US" }
            return locale.toLanguageTag()
        }
    }
}

// EVEN_G2_PAIR, version 1: the pair's ID and each arm's address and advertised name.
@Serializable
private data class SavedG2Pair(
    val id: String,
    val left: SavedG2Arm,
    val right: SavedG2Arm,
)

@Serializable
private data class SavedG2Arm(
    val address: String,
    val name: String,
) {
    constructor(arm: G2Arm) : this(arm.address, arm.name)

    fun arm(side: G2Side): G2Arm = G2Arm(side, address, name)
}
