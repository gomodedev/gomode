// Discovers gateway voice choices, explains gateway HTTP failures, and resolves the saved setup.
//
// Resolution follows web/src/VoiceSession.ts (setupChoices, compatibleChoices, choiceSupportsSpeech,
// transportFor, resolveSpeechModel, and _applySetup). All-in-one lists native audio choices; separate
// stages list composable choices, or text choices when the gateway offers no composable one. The
// transport is text only when the device owns both recognition and speech; otherwise it is WebRTC.
// A choice supports the stage owners its speechModes list, or, without them, client speech over
// text and gateway speech over WebRTC. A saved choice that this mode does not list, including one
// the gateway withdrew, falls back to the transport's advertised default, then the first compatible
// choice; a listed choice without the selected stage owners blocks connecting until the user picks
// another. Composable choices resolve each gateway stage's model: the saved one while listed,
// otherwise the first listed. Fallbacks are not saved: settings show them, and the next edit saves
// them. SettingsRepository documents the mode that follows the gateway's choice; explicit shows it
// as the setup it resolves to, which settings save on the first explicit edit.
//
// Connecting pins the resolved choice, stage owners, speech models, speaking voice, and whether
// speech is off per session; recovery keeps them and fails when the gateway withdrew one. Speaking voices are saved
// per gateway and choice when the gateway owns speech and the choice advertises voices. A composable
// choice speaks through its synthesis model instead and saves the selection per gateway and model.
// Settings offer the voices without a language and those of the voice language. The provider
// default applies until then and when the gateway no longer offers the saved voice.
// External gateway metadata requests carry no hosted-service credentials; embedded gateways use
// the service credentials.
package com.fghbuild.gomode.voice

import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GatewayVoiceSetup
import com.fghbuild.gomode.data.SavedVoiceSetup
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.SpeakingVoiceOwner
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStage
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.data.VoiceSetupPreference
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.sdk.v1.Settings
import com.fghbuild.gomode.service.credentialedHTTPClient
import com.fghbuild.gomode.service.isTransientHTTPStatus
import com.fghbuild.gomode.service.resolveServiceURL
import com.fghbuild.gomode.service.serviceOrigin
import com.fghbuild.voicegateway.sdk.v3.ApiClient
import com.fghbuild.voicegateway.sdk.v3.PeerRemote
import com.fghbuild.voicegateway.sdk.v3.SpeechConfig
import com.fghbuild.voicegateway.sdk.v3.SpeechLocation
import com.fghbuild.voicegateway.sdk.v3.Voice
import com.fghbuild.voicegateway.sdk.v3.VoiceChoice
import com.fghbuild.voicegateway.sdk.v3.VoiceChoicesResp
import com.fghbuild.voicegateway.sdk.v3.VoiceTransport
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale

// The web client classifies the same statuses in gatewayHTTPFailure in web/src/VoiceSession.ts and
// words them in describeError in web/src/Errors.ts.
internal fun gatewayHTTPError(status: Int): String? =
    when (status) {
        401 -> {
            "Voice authorization failed (HTTP 401)."
        }

        403 -> {
            "Voice access denied (HTTP 403)."
        }

        404 -> {
            "Voice gateway not found (HTTP 404)."
        }

        408, 504 -> {
            "Voice connection timed out (HTTP $status)."
        }

        429 -> {
            "Voice gateway busy (HTTP 429)."
        }

        in 500..599 -> {
            "Voice gateway unavailable (HTTP $status)."
        }

        else -> {
            null
        }
    }

// Transient failures are worth retrying while recovering an established conversation. [httpStatus] is set when the
// gateway answered, and null when the request got no answer.
internal class GatewayConnectionException(
    message: String,
    val transient: Boolean,
    cause: Throwable? = null,
    val httpStatus: Int? = null,
    /** The answer's raw Retry-After header. */
    val retryAfter: String? = null,
) : IOException(message, cause)

internal fun gatewayNetworkError(error: IOException): GatewayConnectionException =
    GatewayConnectionException(
        if (error is SocketTimeoutException) {
            "Voice connection timed out."
        } else {
            "Voice gateway unreachable."
        },
        transient = true,
        error,
    )

// Apply only to gateway requests; service discovery and token failures retain
// their own context. Classify status before the generated SDK decodes the body.
internal val voiceGatewayHTTPClient =
    credentialedHTTPClient
        .newBuilder()
        .addInterceptor { chain ->
            val response =
                try {
                    chain.proceed(chain.request())
                } catch (error: IOException) {
                    throw gatewayNetworkError(error)
                }
            val message = gatewayHTTPError(response.code)
            if (message != null) {
                response.close()
                throw GatewayConnectionException(
                    message,
                    isTransientHTTPStatus(response.code),
                    httpStatus = response.code,
                    retryAfter = response.header("Retry-After"),
                )
            }
            response
        }.build()

/** VoiceSetupKind names the choices a resolved setup lists: native audio models or language models. */
internal enum class VoiceSetupKind {
    ALL_IN_ONE,
    SEPARATE_STAGES,
}

/** One gateway's resolved setup: the choice, the stage owners, and composable speech models. */
internal data class ResolvedVoiceSetup(
    val recognition: SpeechStageLocation,
    val speech: SpeechStageLocation,
    val choice: VoiceChoice,
    /** Set only for a composable choice with gateway recognition. */
    val recognitionModelID: String?,
    /** Set only for a composable choice with gateway speech. */
    val synthesisModelID: String?,
) {
    val transport: VoiceTransport get() = transportFor(recognition, speech)
}

internal data class GatewayVoiceChoices(
    val gatewayURL: String,
    val catalog: VoiceChoicesResp,
) {
    init {
        validateVoiceChoices(catalog)
    }

    private val choices: List<VoiceChoice> get() = catalog.choices

    /** Native audio models for all-in-one, or independently selectable language models. */
    fun setupChoices(kind: VoiceSetupKind): List<VoiceChoice> {
        val composable = choices.any { it.composable == true }
        return choices.filter {
            when (kind) {
                VoiceSetupKind.ALL_IN_ONE -> {
                    nativeVoiceChoice(it)
                }

                VoiceSetupKind.SEPARATE_STAGES -> {
                    it.composable == true || (!composable && VoiceTransport.Text in it.transports)
                }
            }
        }
    }

    /** The choices of [kind] that serve the given stage owners. */
    fun compatibleChoices(
        kind: VoiceSetupKind,
        recognition: SpeechStageLocation,
        speech: SpeechStageLocation,
    ): List<VoiceChoice> {
        val transport = transportFor(recognition, speech)
        val composable = choices.any { it.composable == true }
        return setupChoices(kind).filter {
            (!composable || it.composable == true || VoiceTransport.Text !in it.transports) &&
                transport in it.transports &&
                choiceSupportsSpeech(it, recognition, speech)
        }
    }

    /**
     * The speaking voices gateway speech offers with [choice] and [synthesisModelID] in a
     * [languageTag] session, or null when [speech] runs on the device.
     */
    fun speakingVoices(
        choice: VoiceChoice,
        speech: SpeechStageLocation,
        synthesisModelID: String?,
        languageTag: String,
    ): SpeakingVoices? {
        if (speech != SpeechStageLocation.GATEWAY) return null
        if (choice.composable != true) {
            return SpeakingVoices.of(SpeakingVoiceOwner.Choice(choice.id), sessionVoices(choice.voices, languageTag))
        }
        val model = catalog.synthesisModels.orEmpty().firstOrNull { it.id == synthesisModelID } ?: return null
        return SpeakingVoices.of(SpeakingVoiceOwner.SynthesisModel(model.id), sessionVoices(model.voices, languageTag))
    }

    /** The speaking voices of [setup] in the saved voice language. */
    fun speakingVoices(
        settings: SettingsState,
        setup: ResolvedVoiceSetup,
    ): SpeakingVoices? = speakingVoices(setup.choice, setup.speech, setup.synthesisModelID, settings.voiceLanguageTag)

    /** The saved speaking voice while [voices] offers it; empty selects the provider default. */
    fun speakingVoice(
        settings: SettingsState,
        voices: SpeakingVoices?,
    ): String {
        val owner = voices?.owner ?: return ""
        val saved =
            when (owner) {
                is SpeakingVoiceOwner.Choice -> settings.speakingVoices
                is SpeakingVoiceOwner.SynthesisModel -> settings.synthesisVoices
            }[gatewayURL]?.get(owner.id).orEmpty()
        return saved.takeIf { it in voices.names }.orEmpty()
    }

    /** Resolves the session selection, or checks that a pinned one is still available. */
    fun resolve(
        settings: SettingsState,
        pinned: GatewayVoiceSelection?,
    ): GatewayVoiceSelection {
        if (pinned == null) {
            val setup = resolveSetup(settings)
            return GatewayVoiceSelection(
                gatewayURL = gatewayURL,
                choiceID = setup.choice.id,
                voiceName = speakingVoice(settings, speakingVoices(settings, setup)),
                recognition = setup.recognition,
                speech = setup.speech,
                recognitionModelID = setup.recognitionModelID,
                synthesisModelID = setup.synthesisModelID,
                silent = settings.voiceSetup.speechOff,
            )
        }
        requireLoadedVoiceSettings(settings)
        if (gatewayURL != pinned.gatewayURL) {
            throw VoiceSetupException(userText(R.string.voice_setup_choice_changed))
        }
        val choice =
            choices.firstOrNull {
                it.id == pinned.choiceID &&
                    pinned.transport in it.transports &&
                    choiceSupportsSpeech(it, pinned.recognition, pinned.speech)
            } ?: throw VoiceSetupException(userText(R.string.voice_setup_session_choice_unavailable))
        val removedModel =
            listOf(
                catalog.recognitionModels.orEmpty().map { it.id } to pinned.recognitionModelID,
                catalog.synthesisModels.orEmpty().map { it.id } to pinned.synthesisModelID,
            ).any { (ids, id) -> id != null && id !in ids }
        if (removedModel) {
            throw VoiceSetupException(userText(R.string.voice_setup_session_model_unavailable))
        }
        val voices =
            speakingVoices(choice, pinned.speech, pinned.synthesisModelID, settings.voiceLanguageTag)?.names.orEmpty()
        if (pinned.voiceName.isNotEmpty() && pinned.voiceName !in voices) {
            throw VoiceSetupException(userText(R.string.voice_setup_session_voice_unavailable))
        }
        return pinned
    }

    /** Applies the saved setup to this catalog with the same rules as the web's _applySetup. */
    fun resolveSetup(settings: SettingsState): ResolvedVoiceSetup {
        requireLoadedVoiceSettings(settings)
        return resolveSetup(settings.voiceSetup, savedSetup(settings))
    }

    /** This gateway's selections in [settings]. */
    fun savedSetup(settings: SettingsState): GatewayVoiceSetup =
        settings.gatewayVoiceSetups[SettingsRepository.normalizeURL(gatewayURL)] ?: GatewayVoiceSetup()

    /** Resolves [preference] with this gateway's [saved] selections. */
    fun resolveSetup(
        preference: VoiceSetupPreference,
        saved: GatewayVoiceSetup,
    ): ResolvedVoiceSetup {
        val choice = resolveChoice(preference, saved)
        val recognition = preference.effectiveRecognition
        val speech = preference.effectiveSpeech
        val composable = choice.composable == true
        return ResolvedVoiceSetup(
            recognition = recognition,
            speech = speech,
            choice = choice,
            recognitionModelID =
                if (composable && recognition == SpeechStageLocation.GATEWAY) {
                    resolveSpeechModel(
                        catalog.recognitionModels.orEmpty().map { it.id },
                        saved,
                        SpeechStage.RECOGNITION,
                    )
                } else {
                    null
                },
            synthesisModelID =
                if (composable && speech == SpeechStageLocation.GATEWAY) {
                    resolveSpeechModel(catalog.synthesisModels.orEmpty().map { it.id }, saved, SpeechStage.SYNTHESIS)
                } else {
                    null
                },
        )
    }

    /** The choice [preference] runs with this gateway's [saved] selections, before its speech models. */
    fun resolveChoice(
        preference: VoiceSetupPreference,
        saved: GatewayVoiceSetup,
    ): VoiceChoice {
        check(preference.effectiveLanguageModel == VoiceLanguageModel.GATEWAY) {
            "The language model runs on this device"
        }
        val savedID = saved.choiceID(preference.mode)
        val kind =
            when (preference.mode) {
                VoiceSetupMode.FOLLOW_GATEWAY -> followedKind(saved)
                VoiceSetupMode.ALL_IN_ONE -> VoiceSetupKind.ALL_IN_ONE
                VoiceSetupMode.SEPARATE_STAGES -> VoiceSetupKind.SEPARATE_STAGES
            }
        val recognition = preference.effectiveRecognition
        val speech = preference.effectiveSpeech
        val listed = setupChoices(kind)
        val compatible = compatibleChoices(kind, recognition, speech)
        val advertised = defaultChoiceID(transportFor(recognition, speech))
        // A saved choice this mode does not list, such as a withdrawn one, falls back to the default.
        val choice =
            listed.firstOrNull { it.id == savedID }
                ?: compatible.firstOrNull { it.id == advertised }
                ?: compatible.firstOrNull()
                ?: throw VoiceSetupException(userText(R.string.voice_setup_no_setup_model))
        if (choice !in compatible) {
            throw VoiceSetupException(userText(R.string.voice_setup_model_unsupports_speech))
        }
        return choice
    }

    /**
     * The explicit setup that runs the same session as [saved]: following the gateway becomes
     * all-in-one with the followed native audio choice, or separate gateway stages with the
     * followed language model. A followed choice that does not resolve becomes the explicit choice,
     * so the explicit setup fails the way the followed one does. Other setups are already explicit.
     */
    fun explicit(saved: SavedVoiceSetup): SavedVoiceSetup {
        val preference = saved.preference
        if (preference.mode != VoiceSetupMode.FOLLOW_GATEWAY) return saved
        // An unresolvable followed choice moves to the explicit mode, whose resolution reports the same failure.
        val choiceID =
            try {
                resolveChoice(preference, saved.gateway).id
            } catch (_: VoiceSetupException) {
                saved.gateway.followedChoiceID
            }
        val explicit =
            when (followedKind(saved.gateway)) {
                VoiceSetupKind.ALL_IN_ONE -> {
                    preference.copy(mode = VoiceSetupMode.ALL_IN_ONE)
                }

                VoiceSetupKind.SEPARATE_STAGES -> {
                    preference.copy(
                        mode = VoiceSetupMode.SEPARATE_STAGES,
                        recognition = SpeechStageLocation.GATEWAY,
                        speech = SpeechOutput.GATEWAY,
                        languageModel = VoiceLanguageModel.GATEWAY,
                    )
                }
            }
        return saved.copy(
            preference = explicit,
            gateway = choiceID?.let { saved.gateway.withChoice(explicit.mode, it) } ?: saved.gateway,
        )
    }

    // The followed choice, or the default when the gateway withdrew it, selects the kind it belongs
    // to; without language models, all-in-one applies.
    private fun followedKind(saved: GatewayVoiceSetup): VoiceSetupKind {
        val candidate =
            choices.firstOrNull { it.id == saved.followedChoiceID }
                ?: choices.firstOrNull { it.id == defaultChoiceID(VoiceTransport.WebRTC) }
        return if ((candidate != null && nativeVoiceChoice(candidate)) ||
            setupChoices(VoiceSetupKind.SEPARATE_STAGES).isEmpty()
        ) {
            VoiceSetupKind.ALL_IN_ONE
        } else {
            VoiceSetupKind.SEPARATE_STAGES
        }
    }

    private fun defaultChoiceID(transport: VoiceTransport): String? =
        catalog.defaults
            .firstOrNull { it.transport == transport }
            ?.id
}

/** Native audio models are indivisible and offer no text transport. */
internal fun nativeVoiceChoice(choice: VoiceChoice): Boolean =
    choice.composable != true && VoiceTransport.Text !in choice.transports

/** Text carries turns only when the device owns both recognition and speech. */
internal fun transportFor(
    recognition: SpeechStageLocation,
    speech: SpeechStageLocation,
): VoiceTransport =
    if (recognition == SpeechStageLocation.DEVICE && speech == SpeechStageLocation.DEVICE) {
        VoiceTransport.Text
    } else {
        VoiceTransport.WebRTC
    }

internal fun choiceSupportsSpeech(
    choice: VoiceChoice,
    recognition: SpeechStageLocation,
    speech: SpeechStageLocation,
): Boolean {
    val modes =
        choice.speechModes ?: choice.transports.mapNotNull {
            when (it) {
                VoiceTransport.Text -> SpeechConfig(SpeechLocation.Client, SpeechLocation.Client)
                VoiceTransport.WebRTC -> SpeechConfig(SpeechLocation.Gateway, SpeechLocation.Gateway)
                is VoiceTransport.Other -> null
            }
        }
    return modes.any { it.input == wireLocation(recognition) && it.output == wireLocation(speech) }
}

internal fun wireLocation(location: SpeechStageLocation): SpeechLocation =
    when (location) {
        SpeechStageLocation.DEVICE -> SpeechLocation.Client
        SpeechStageLocation.GATEWAY -> SpeechLocation.Gateway
    }

/** The names of [voices] a [languageTag] session offers: those without a language or of its base language. */
internal fun sessionVoices(
    voices: List<Voice>?,
    languageTag: String,
): List<Voice> {
    val language = baseLanguage(languageTag)
    return voices.orEmpty().filter { voice ->
        voice.language.let { it.isNullOrEmpty() || baseLanguage(it) == language }
    }
}

/**
 * The ISO 639 base language of a BCP 47 tag, or empty for an invalid one. Runtimes on OpenJDK before
 * 17 report deprecated codes, such as "in" for "id"; mapping the catalog code and the session tag
 * alike keeps them comparable there too.
 */
private fun baseLanguage(tag: String): String = Locale.forLanguageTag(tag).language

/** The saved model while listed; otherwise the first listed model. */
internal fun resolveSpeechModel(
    modelIDs: List<String>,
    saved: GatewayVoiceSetup,
    stage: SpeechStage,
): String {
    val missing =
        if (stage == SpeechStage.RECOGNITION) {
            R.string.voice_setup_no_recognition_models
        } else {
            R.string.voice_setup_no_speech_models
        }
    return (modelIDs.firstOrNull { it == saved.modelID(stage) } ?: modelIDs.firstOrNull())
        ?: throw VoiceSetupException(userText(missing), stage)
}

internal fun usesGatewayVoice(settings: SettingsState): Boolean =
    settings.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.GATEWAY

/** The service's voice gateway URL resolved against [serviceURL], or null when it advertises none. */
internal fun voiceGatewayURL(
    serviceURL: String,
    serviceSettings: Settings,
): String? =
    serviceSettings.webShell.voiceGateway.url
        ?.takeUnless { it.isBlank() }
        ?.let { resolveServiceURL(serviceURL, it) }

internal suspend fun discoverVoiceChoices(
    serviceURL: String,
    serviceSettings: Settings,
    // Unit tests pass one that answers in test time.
    httpClient: OkHttpClient = voiceGatewayHTTPClient,
    bearerTokenFor: (String) -> String?,
): GatewayVoiceChoices {
    val gatewayURL =
        voiceGatewayURL(serviceURL, serviceSettings)
            ?: throw VoiceSetupException(userText(R.string.error_no_voice))
    val headers = gatewayMetadataHeaders(serviceURL, gatewayURL, bearerTokenFor)
    val catalog = ApiClient(gatewayURL, httpClient = httpClient).voiceChoices(headers)
    return GatewayVoiceChoices(gatewayURL, supportedVoiceChoices(catalog))
}

/** Drops the choices whose media peer this client cannot open, and the defaults that name them. */
internal fun supportedVoiceChoices(catalog: VoiceChoicesResp): VoiceChoicesResp {
    val choices = catalog.choices.filter { it.media == null || it.media in supportedPeerRemotes }
    if (choices.size == catalog.choices.size) return catalog
    val ids = choices.map { it.id }.toSet()
    return catalog.copy(choices = choices, defaults = catalog.defaults.filter { it.id in ids })
}

private val supportedPeerRemotes = setOf(PeerRemote.Gateway, PeerRemote.Provider)

/** The gateway's build version, or null when it reports none; a gateway without the info route throws. */
internal suspend fun fetchVoiceGatewayVersion(
    serviceURL: String,
    gatewayURL: String,
    // Unit tests pass one that answers in test time.
    httpClient: OkHttpClient = voiceGatewayHTTPClient,
    bearerTokenFor: (String) -> String?,
): String? =
    ApiClient(gatewayURL, httpClient = httpClient)
        .voiceGatewayInfo(gatewayMetadataHeaders(serviceURL, gatewayURL, bearerTokenFor))
        .version
        ?.takeUnless { it.isBlank() }

// External gateway metadata is public: never forward service credentials to it.
private fun gatewayMetadataHeaders(
    serviceURL: String,
    gatewayURL: String,
    bearerTokenFor: (String) -> String?,
): Map<String, String> =
    if (serviceOrigin(serviceURL) == serviceOrigin(gatewayURL)) {
        serviceAuthHeaders(gatewayURL, bearerTokenFor)
    } else {
        emptyMap()
    }

/** Rejects a catalog whose ids, defaults, models, speaking voices, or speech modes are inconsistent. */
private fun validateVoiceChoices(catalog: VoiceChoicesResp) {
    // Each family advertises one default that must name a choice offering it.
    val invalidDefaults =
        catalog.defaults.any { advertised ->
            advertised.id.isBlank() ||
                catalog.choices.none {
                    advertised.transport in it.transports &&
                        it.id == advertised.id
                }
        } ||
            catalog.defaults
                .map { it.transport }
                .toSet()
                .size != catalog.defaults.size
    val models =
        listOf(
            catalog.recognitionModels.orEmpty().map { it.id to it.label },
            catalog.synthesisModels.orEmpty().map { it.id to it.label },
        )
    val invalidModels =
        models.any { stage ->
            stage.any { (id, label) -> id.isBlank() || label.isBlank() } ||
                stage.map { it.first }.toSet().size != stage.size
        }
    // Defaults are either one language-free voice or at most one voice per language.
    val invalidVoices =
        (catalog.choices.map { it.voices } + catalog.synthesisModels.orEmpty().map { it.voices }).any {
            val voices = it.orEmpty()
            val defaults = voices.filter { voice -> voice.default == true }.map { voice -> voice.language.orEmpty() }
            voices.any { voice -> voice.name.isBlank() || voice.language?.let(::baseLanguage)?.isEmpty() == true } ||
                voices.map { voice -> voice.name }.toSet().size != voices.size ||
                defaults.map(::baseLanguage).toSet().size != defaults.size ||
                ("" in defaults && defaults.size > 1)
        }
    val invalidSpeechModes =
        catalog.choices.any { choice ->
            val modes = choice.speechModes ?: return@any false
            modes.isEmpty() ||
                modes.any { mode ->
                    listOf(
                        mode.input,
                        mode.output,
                    ).any { it !is SpeechLocation.Client && it !is SpeechLocation.Gateway }
                }
        }
    if (catalog.choices.any { it.id.isBlank() || it.label.isBlank() } ||
        catalog.choices
            .map { it.id }
            .toSet()
            .size != catalog.choices.size ||
        invalidDefaults ||
        invalidModels ||
        invalidVoices ||
        invalidSpeechModes
    ) {
        throw VoiceSetupException(userText(R.string.voice_setup_invalid_choices))
    }
}

internal fun requireLoadedVoiceSettings(settings: SettingsState) {
    when (val state = settings.loadState) {
        SettingsLoadState.Loading -> throw VoiceSetupException(userText(R.string.voice_setup_settings_loading))
        SettingsLoadState.Ready -> Unit
        is SettingsLoadState.Failed -> throw VoiceSetupException(state.message)
    }
}

/** The speaking voices gateway speech offers, and the owner that saves the selection. */
internal data class SpeakingVoices(
    val owner: SpeakingVoiceOwner,
    val names: List<String>,
    /** The voice the gateway speaks with when the session names none, or empty when the provider picks. */
    val defaultName: String,
) {
    companion object {
        fun of(
            owner: SpeakingVoiceOwner,
            voices: List<Voice>,
        ) = SpeakingVoices(owner, voices.map { it.name }, voices.firstOrNull { it.default == true }?.name.orEmpty())
    }
}

/** The setup a session pins; recovery reconnects with the same choice, voice, stage owners, and models. */
internal data class GatewayVoiceSelection(
    val gatewayURL: String,
    val choiceID: String,
    /** Empty uses the provider default; only gateway speech names a voice. */
    val voiceName: String,
    val recognition: SpeechStageLocation,
    val speech: SpeechStageLocation,
    /** Set only for a composable choice with gateway recognition. */
    val recognitionModelID: String?,
    /** Set only for a composable choice with gateway speech. */
    val synthesisModelID: String?,
    /** Speech is off: [speech] is the device's, and nothing plays. */
    val silent: Boolean = false,
) {
    val transport: VoiceTransport get() = transportFor(recognition, speech)
}
