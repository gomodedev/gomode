// Native voice setup: all-in-one or separate stages in pipeline order, with per-control errors.
//
// A segmented control selects All-in-one, one gateway native audio model, or Separate stages:
// Recognition, Language model, and Speech pickers. Recognition and Speech offer Local, then the
// gateway's models for a composable language model, or the language model's own gateway speech
// otherwise. Speech also offers Off, last: no sound plays, and the transcript and glasses show the
// replies; it needs no speaking voice or speed, so those pickers hide. The Language model lists gateway choices, then a "Local" group with the
// local model variants. An on-device language model requires device
// recognition and speech: those pickers show Local and disable gateway options while the saved
// gateway selections stay, and the model's download, storage, and diagnostics follow the Language
// model picker. The voice language follows the Model or Speech picker, before the speech details it
// filters: the speaking voice for gateway speech, the speaking voice and speed for device speech.
// All-in-one has no device stage, so the gateway is
// required. Without a service, a gateway language model cannot run, so a line under the Language
// model picker says to add a service or choose a local model.
//
// Following the gateway shows the explicit setup it resolves to with the loaded catalog. Every
// edit, the speaking voice and speed included, saves that explicit setup with the edit, so the
// first pick ends following and a later gateway default no longer changes the setup or detaches a
// speaking voice from its model. A selection the gateway withdrew, followed or explicit, shows the
// default the session uses instead; the next edit saves what is shown. Until the catalog loads, a
// followed setup selects neither option and both are disabled, so no pick skips that resolution.
// Without a service, a followed setup shows as separate stages on the device, which its first edit
// saves.
//
// Choice discovery shows progress or its failure in place of pickers that need the gateway; an on-device
// language model keeps its pickers and shows it below the Language model. A failure states its cause, with
// Details and a retry where one can succeed. Discovery starts from the service settings that the shell fetched;
// until the shell has them, the section says so and the service's card above states any failure.
// A failed save shows under the control that made it until the next successful save; the voice panel
// lists it once settings close (see VoiceIssues).
package com.fghbuild.gomode.ui.settings

import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GatewayVoiceSetup
import com.fghbuild.gomode.data.LocalLlmModel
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
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeServiceFailure
import com.fghbuild.gomode.errors.describeStorageError
import com.fghbuild.gomode.errors.details
import com.fghbuild.gomode.errors.recovers
import com.fghbuild.gomode.errors.retry
import com.fghbuild.gomode.errors.text
import com.fghbuild.gomode.ui.FailureDetails
import com.fghbuild.gomode.voice.GatewayVoiceChoices
import com.fghbuild.gomode.voice.ResolvedVoiceSetup
import com.fghbuild.gomode.voice.VoiceIssueKey
import com.fghbuild.gomode.voice.VoiceIssueOrigin
import com.fghbuild.gomode.voice.VoiceIssuesState
import com.fghbuild.gomode.voice.VoiceSetupException
import com.fghbuild.gomode.voice.VoiceSetupKind
import com.fghbuild.gomode.voice.discoverVoiceChoices
import com.fghbuild.gomode.voice.fetchVoiceGatewayVersion
import com.fghbuild.gomode.voice.voiceGatewayURL
import com.fghbuild.voicegateway.sdk.v3.VoiceChoice
import com.fghbuild.voicegateway.sdk.v3.VoiceTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import com.fghbuild.gomode.sdk.v1.Settings as ServiceSettings

private const val TAG = "GoModeVoiceSetup"

private sealed interface ChoiceDiscovery {
    /** No service is active, so no gateway offers choices. */
    data object Unavailable : ChoiceDiscovery

    /** The shell has not fetched the active service's settings yet. */
    data object AwaitingService : ChoiceDiscovery

    data object Loading : ChoiceDiscovery

    data class Ready(
        val choices: GatewayVoiceChoices,
    ) : ChoiceDiscovery

    /** [invalid] words why the gateway's catalog failed validation; Details shows it in the current locale. */
    data class Failed(
        val failure: ErrorDescription,
        val invalid: UserText? = null,
    ) : ChoiceDiscovery
}

/** The setup controls that own a save failure, each a settings field of the voice issue list. */
private enum class SetupControl(
    /** The sentence naming the failed save; the failure's cause follows it. */
    @param:StringRes val saveFailed: Int,
    val key: VoiceIssueKey,
) {
    SETUP(R.string.failed_save_voice_setup, VoiceIssueKey.SAVE_SETUP_MODE),
    RECOGNITION(R.string.failed_save_recognition, VoiceIssueKey.SAVE_RECOGNITION),
    MODEL(R.string.failed_save_language_model, VoiceIssueKey.SAVE_LANGUAGE_MODEL),
    SPEECH(R.string.failed_save_speech, VoiceIssueKey.SAVE_SPEECH),
}

/**
 * The explicit setup [saved] runs: the catalog resolves a followed setup, and without a service only
 * device stages can run. A followed setup with a service stays unresolved until its catalog loads.
 */
private fun explicitSetup(
    saved: SavedVoiceSetup,
    choices: GatewayVoiceChoices?,
    noService: Boolean,
): SavedVoiceSetup {
    val preference = saved.preference
    return when {
        choices != null -> {
            choices.explicit(saved)
        }

        noService && preference.mode == VoiceSetupMode.FOLLOW_GATEWAY -> {
            saved.copy(
                preference =
                    preference.copy(
                        mode = VoiceSetupMode.SEPARATE_STAGES,
                        recognition = SpeechStageLocation.DEVICE,
                        speech = SpeechOutput.DEVICE,
                    ),
            )
        }

        else -> {
            saved
        }
    }
}

/** What the setup pickers show and how they save; [shown] is the explicit form of the saved setup. */
private class SetupEditor(
    val repository: SettingsRepository,
    val settings: SettingsState,
    val choices: GatewayVoiceChoices?,
    val noService: Boolean,
    val shown: SavedVoiceSetup,
    /** Set when a gateway language model's setup resolves against the loaded catalog. */
    val resolution: Result<ResolvedVoiceSetup>?,
    /** The gateway choice the setup runs, even when the gateway lists no model for one of its stages. */
    val choice: VoiceChoice?,
    val enabled: Boolean,
    private val issues: VoiceIssuesState,
    /** The voice issue origin of this setup's save failures: the service and sign-in they belong to. */
    val origin: VoiceIssueOrigin.Setup,
    val save: (SetupControl, suspend () -> Unit) -> Unit,
) {
    fun failure(control: SetupControl): UserText? = issues.message(control.key, origin)

    /** The resolution failure that belongs to [stage], or to the model when null. */
    fun resolutionError(stage: SpeechStage?): UserText? =
        (resolution?.exceptionOrNull() as? VoiceSetupException)?.takeIf { it.stage == stage }?.text

    fun explicit(saved: SavedVoiceSetup): SavedVoiceSetup = explicitSetup(saved, choices, noService)

    /** Saves [transform] applied to the explicit setup, with the loaded gateway's selections. */
    fun edit(
        control: SetupControl,
        transform: (SavedVoiceSetup) -> SavedVoiceSetup,
    ) = save(control) { saveExplicit(transform) }

    /** Saves [transform] applied to the explicit setup; the caller reports a failure. */
    suspend fun saveExplicit(transform: (SavedVoiceSetup) -> SavedVoiceSetup) =
        repository.updateSavedVoiceSetup(choices?.gatewayURL) { transform(explicit(it)) }

    /** Saves the speaking voice of [owner] with the explicit setup, which keeps running the same choice. */
    suspend fun saveSpeakingVoice(
        choices: GatewayVoiceChoices,
        owner: SpeakingVoiceOwner,
        voiceName: String,
    ) = repository.updateSpeakingVoice(choices.gatewayURL, owner, voiceName, ::explicit)
}

@Composable
internal fun VoiceSetupSetting(
    settings: SettingsState,
    repository: SettingsRepository,
    enabled: Boolean,
    bearerTokenFor: (String) -> String?,
    bearerToken: String?,
    authEpoch: Long,
    // The active service's settings once the shell fetched them; discovery waits for them.
    serviceSettings: ServiceSettings?,
    // The cause the active service's card states, if any.
    serviceFailure: ErrorCause?,
    languageSetting: @Composable () -> Unit,
    // The remaining voice settings, so the gateway's identity ends the section.
    otherSettings: @Composable () -> Unit,
) {
    val identity = listOf(settings.activeServiceId, settings.activeServiceURL, bearerToken, authEpoch, serviceSettings)
    val noService = settings.activeServiceURL.isBlank()
    var discovery by remember(identity) {
        mutableStateOf(
            when {
                noService -> ChoiceDiscovery.Unavailable
                serviceSettings == null -> ChoiceDiscovery.AwaitingService
                else -> ChoiceDiscovery.Loading
            },
        )
    }
    var retry by remember(identity) { mutableStateOf(0) }
    // Known once the service's discovery document loads, so a gateway whose choices fail still shows.
    var gatewayURL by remember(identity) { mutableStateOf<String?>(null) }
    var gatewayVersion by remember(identity) { mutableStateOf<String?>(null) }
    val issues = rememberVoiceIssues()
    val issueState by issues.state.collectAsStateWithLifecycle()
    // A save failure belongs to the service and sign-in it saved to.
    val origin = VoiceIssueOrigin.Setup(settings.activeServiceId, settings.activeServiceURL, authEpoch)
    LaunchedEffect(issues, origin) {
        SetupControl.entries.forEach { issues.resolveStale(it.key, origin) }
        // The speaking voice picker composes only while the gateway lists voices, so its setup resolves it.
        issues.resolveIf(VoiceIssueKey.SAVE_SPEAKING_VOICE) { it?.setup != origin }
    }
    var saving by remember(identity) { mutableStateOf(false) }
    val tokenProvider by rememberUpdatedState(bearerTokenFor)
    val scope = rememberCoroutineScope()
    LaunchedEffect(identity, retry) {
        val service = serviceSettings ?: return@LaunchedEffect
        discovery = ChoiceDiscovery.Loading
        val url = voiceGatewayURL(settings.activeServiceURL, service)
        gatewayURL = url
        if (url == null) {
            discovery = ChoiceDiscovery.Failed(ErrorDescription(ErrorCause.NO_VOICE))
            return@LaunchedEffect
        }
        try {
            // The version loads beside the choices, so either one failing leaves the other.
            launch {
                gatewayVersion =
                    try {
                        fetchVoiceGatewayVersion(settings.activeServiceURL, url, bearerTokenFor = tokenProvider)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // An older gateway has no info route; the URL then shows alone.
                        null
                    }
            }
            val choices = discoverVoiceChoices(settings.activeServiceURL, service, bearerTokenFor = tokenProvider)
            coroutineContext.ensureActive()
            discovery = ChoiceDiscovery.Ready(choices)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A catalog that fails validation is one this version cannot use.
            discovery =
                if (e is VoiceSetupException) {
                    ChoiceDiscovery.Failed(ErrorDescription(ErrorCause.INCOMPATIBLE), e.text)
                } else {
                    ChoiceDiscovery.Failed(e.describeServiceFailure())
                }
            Log.w(TAG, "Voice choices failed", e)
        }
    }
    val choices = (discovery as? ChoiceDiscovery.Ready)?.choices
    val saved =
        SavedVoiceSetup(
            settings.voiceSetup,
            choices?.savedSetup(settings) ?: GatewayVoiceSetup(),
            settings.localLlmModel,
        )
    val shown = explicitSetup(saved, choices, noService)
    val mode = shown.preference.mode.takeUnless { it == VoiceSetupMode.FOLLOW_GATEWAY }
    val resolution =
        if (choices != null &&
            mode != null &&
            shown.preference.effectiveLanguageModel == VoiceLanguageModel.GATEWAY
        ) {
            try {
                Result.success(choices.resolveSetup(shown.preference, shown.gateway))
            } catch (e: VoiceSetupException) {
                Result.failure(e)
            }
        } else {
            null
        }
    val choice =
        resolution?.let {
            try {
                choices?.resolveChoice(shown.preference, shown.gateway)
            } catch (_: VoiceSetupException) {
                null
            }
        }
    val editor =
        SetupEditor(
            repository = repository,
            settings = settings,
            choices = choices,
            noService = noService,
            shown = shown,
            resolution = resolution,
            choice = choice,
            enabled = enabled && !saving && settings.loadState == SettingsLoadState.Ready,
            issues = issueState,
            origin = origin,
            save = { control, write ->
                scope.launch {
                    saving = true
                    // The setup controls share one failure at a time.
                    val others = SetupControl.entries.filter { it != control }.map { it.key }
                    try {
                        write()
                        issues.resolve(control.key, *others.toTypedArray())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Display failed persistence under the control that made it.
                        issues.resolve(*others.toTypedArray())
                        issues.raise(
                            control.key,
                            UserText.Failure(control.saveFailed, e.describeStorageError()),
                            origin,
                        )
                    } finally {
                        saving = false
                    }
                }
            },
        )
    val status: @Composable () -> Unit = {
        DiscoveryStatus(discovery, settings.activeServiceId, serviceFailure, enabled) { retry += 1 }
    }
    SetupSegments(
        mode,
        allInOneAvailable = choices?.setupChoices(VoiceSetupKind.ALL_IN_ONE).orEmpty().isNotEmpty(),
        // An unresolved followed setup has no explicit setup for a pick to save.
        enabled = editor.enabled && mode != null,
        error = editor.failure(SetupControl.SETUP)?.text(),
    ) { target -> editor.edit(SetupControl.SETUP) { it.copy(preference = it.preference.copy(mode = target)) } }
    when (mode) {
        null -> {
            status()
            languageSetting()
        }

        VoiceSetupMode.ALL_IN_ONE -> {
            when {
                choices != null -> {
                    AllInOneSetting(editor, choices, languageSetting)
                }

                // All-in-one runs on a gateway; Separate stages stays available for local speech.
                noService -> {
                    Text(
                        stringResource(R.string.settings_all_in_one_no_service),
                        modifier = Modifier.testTag("gomode-all-in-one-no-service"),
                    )
                    languageSetting()
                }

                else -> {
                    status()
                    languageSetting()
                }
            }
        }

        else -> {
            val onDevice = shown.preference.languageModel != VoiceLanguageModel.GATEWAY
            if (choices == null && !onDevice && !noService) {
                status()
                languageSetting()
            } else {
                SeparateStagesSetting(
                    editor,
                    downloadsEnabled = enabled,
                    status = if (onDevice) status else null,
                    languageSetting = languageSetting,
                )
            }
        }
    }
    otherSettings()
    gatewayURL?.let { VoiceGatewayIdentity(it, gatewayVersion) }
}

/** The gateway's URL and, once its info loads, its build version; selectable for support reports. */
@Composable
private fun VoiceGatewayIdentity(
    url: String,
    version: String?,
) {
    Column(Modifier.fullSpan(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.settings_voice_gateway), style = MaterialTheme.typography.labelLarge)
        SelectionContainer {
            Text(
                listOfNotNull(url, version).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("gomode-voice-gateway"),
            )
        }
    }
}

@Composable
private fun SetupSegments(
    mode: VoiceSetupMode?,
    allInOneAvailable: Boolean,
    enabled: Boolean,
    error: String?,
    onSelect: (VoiceSetupMode) -> Unit,
) {
    val options =
        listOf(
            VoiceSetupMode.ALL_IN_ONE to R.string.settings_all_in_one,
            VoiceSetupMode.SEPARATE_STAGES to R.string.settings_separate_stages,
        )
    // Bounded like a field, as on the web, when the grid spans a wide screen.
    Column(Modifier.fullSpan().widthIn(max = 448.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // A label that wraps at large text sizes keeps both segments the same height.
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            options.forEachIndexed { index, (option, label) ->
                SegmentedButton(
                    selected = mode == option,
                    onClick = { if (mode != option) onSelect(option) },
                    shape = SegmentedButtonDefaults.itemShape(index, options.size),
                    // All-in-one needs a gateway native audio model; on-device stages need none.
                    enabled = enabled && (option != VoiceSetupMode.ALL_IN_ONE || allInOneAvailable || mode == option),
                    label = { Text(stringResource(label)) },
                    modifier =
                        Modifier.fillMaxHeight().testTag(
                            if (option == VoiceSetupMode.ALL_IN_ONE) {
                                "gomode-voice-setup-all-in-one"
                            } else {
                                "gomode-voice-setup-separate-stages"
                            },
                        ),
                )
            }
        }
        error?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("gomode-voice-setup-error"),
            )
        }
    }
}

@Composable
private fun DiscoveryStatus(
    discovery: ChoiceDiscovery,
    serviceID: String?,
    serviceFailure: ErrorCause?,
    enabled: Boolean,
    onRetry: () -> Unit,
) {
    when (discovery) {
        ChoiceDiscovery.Loading -> {
            Text(
                stringResource(R.string.settings_choices_loading),
                modifier = Modifier.fullSpan().testTag("gomode-voice-choices-loading"),
            )
        }

        // Waiting promises nothing while the card states a failure that only a change elsewhere clears.
        ChoiceDiscovery.AwaitingService -> {
            if (serviceFailure?.recovers == false) {
                Text(
                    stringResource(R.string.settings_choices_unavailable),
                    modifier = Modifier.fullSpan().testTag("gomode-voice-choices-unavailable"),
                )
            } else {
                Text(
                    stringResource(R.string.settings_choices_awaiting_service),
                    modifier = Modifier.fullSpan().testTag("gomode-voice-choices-awaiting-service"),
                )
            }
        }

        is ChoiceDiscovery.Failed -> {
            val failure = discovery.failure
            Column(Modifier.fullSpan()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        UserText.Failure(R.string.failed_load_voice_choices, failure).text(),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f, fill = false).testTag("gomode-voice-choice-error"),
                    )
                    if (failure.cause.retry) {
                        IconButton(
                            onClick = onRetry,
                            enabled = enabled,
                            modifier = Modifier.testTag("gomode-voice-choices-retry"),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_refresh),
                                contentDescription = stringResource(R.string.settings_choices_retry),
                            )
                        }
                    }
                }
                FailureDetails(
                    failure.details() ?: discovery.invalid?.text(),
                    listOf(failure.cause, serviceID),
                    tag = "gomode-voice-choice-details",
                )
            }
        }

        // Without a gateway, or with its choices, nothing is pending.
        ChoiceDiscovery.Unavailable, is ChoiceDiscovery.Ready -> {}
    }
}

@Composable
private fun AllInOneSetting(
    editor: SetupEditor,
    choices: GatewayVoiceChoices,
    languageSetting: @Composable () -> Unit,
) {
    val listed = choices.setupChoices(VoiceSetupKind.ALL_IN_ONE)
    val resolved = editor.resolution?.getOrNull()
    val selectedID = editor.choice?.id
    SettingsChips(
        label = stringResource(R.string.settings_model),
        enabled = editor.enabled,
        tag = "gomode-voice-model",
        error =
            (editor.failure(SetupControl.MODEL) ?: (editor.resolution?.exceptionOrNull() as? VoiceSetupException)?.text)
                ?.text(),
        errorTag = "gomode-voice-model-error",
    ) {
        listed.forEach { choice ->
            Item(choice.label, selected = choice.id == selectedID, tag = "gomode-voice-choice-${choice.id}") {
                editor.save(SetupControl.MODEL) {
                    editor.repository.updateVoiceChoice(choices.gatewayURL, choice.id) { saved ->
                        editor.explicit(saved).let {
                            it.copy(preference = it.preference.copy(mode = VoiceSetupMode.ALL_IN_ONE))
                        }
                    }
                }
            }
        }
    }
    languageSetting()
    resolved?.let { setup ->
        SpeakingVoiceSetting(choices, setup, editor.settings, editor.enabled, editor.origin) { owner, name ->
            editor.saveSpeakingVoice(choices, owner, name)
        }
    }
}

@Composable
private fun SeparateStagesSetting(
    editor: SetupEditor,
    downloadsEnabled: Boolean,
    status: (@Composable () -> Unit)?,
    languageSetting: @Composable () -> Unit,
) {
    val shown = editor.shown
    StagePicker(editor, SpeechStage.RECOGNITION)
    LanguageModelPicker(editor)
    status?.invoke()
    if (shown.preference.languageModel == VoiceLanguageModel.LOCAL_LLM) {
        // One grid cell beside the Language model.
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ModelDownloadSetting(shown.localLlmModel, enabled = downloadsEnabled)
        }
    }
    StagePicker(editor, SpeechStage.SYNTHESIS)
    languageSetting()
    if (shown.preference.effectiveSpeech == SpeechStageLocation.GATEWAY) {
        val choices = editor.choices
        val setup = editor.resolution?.getOrNull()
        if (choices != null && setup != null) {
            SpeakingVoiceSetting(choices, setup, editor.settings, editor.enabled, editor.origin) { owner, name ->
                editor.saveSpeakingVoice(choices, owner, name)
            }
        }
    } else if (!shown.preference.speechOff) {
        DeviceSpeakingVoiceSetting(
            shown.preference.deviceSpeechVoice,
            editor.settings.voiceLanguageTag,
            editor.enabled,
        ) { name ->
            editor.saveExplicit { it.copy(preference = it.preference.copy(deviceSpeechVoice = name)) }
        }
        DeviceSpeechRateSetting(shown.preference.deviceSpeechRate, editor.enabled) { rate ->
            editor.saveExplicit { it.copy(preference = it.preference.copy(deviceSpeechRate = rate)) }
        }
    }
}

@Composable
private fun LanguageModelPicker(editor: SetupEditor) {
    val shown = editor.shown
    val languageModel = shown.preference.languageModel
    val choices = editor.choices
    val listed = choices?.setupChoices(VoiceSetupKind.SEPARATE_STAGES).orEmpty()
    val gatewayID = editor.choice?.id ?: shown.gateway.separateStagesChoiceID
    SettingsChips(
        label = stringResource(R.string.settings_language_model),
        enabled = editor.enabled,
        tag = "gomode-language-model",
        error = (editor.failure(SetupControl.MODEL) ?: editor.resolutionError(null))?.text(),
        errorTag = "gomode-language-model-error",
        hint =
            stringResource(R.string.settings_language_model_hint).takeIf {
                editor.noService && languageModel == VoiceLanguageModel.GATEWAY
            },
    ) {
        if (choices != null) {
            listed.forEach { choice ->
                Item(
                    choice.label,
                    selected = languageModel == VoiceLanguageModel.GATEWAY && choice.id == gatewayID,
                    tag = "gomode-voice-choice-${choice.id}",
                ) {
                    editor.save(SetupControl.MODEL) {
                        editor.repository.updateVoiceChoice(choices.gatewayURL, choice.id) { saved ->
                            editor.explicit(saved).let {
                                it.copy(preference = it.preference.withLanguageModel(VoiceLanguageModel.GATEWAY))
                            }
                        }
                    }
                }
            }
        }
        Header(stringResource(R.string.settings_local))
        LocalLlmModel.entries.forEach { model ->
            Item(
                model.label,
                selected = languageModel == VoiceLanguageModel.LOCAL_LLM && shown.localLlmModel == model,
                tag = "gomode-model-${model.name}",
            ) {
                editor.edit(SetupControl.MODEL) {
                    it.copy(
                        preference = it.preference.withLanguageModel(VoiceLanguageModel.LOCAL_LLM),
                        localLlmModel = model,
                    )
                }
            }
        }
    }
}

/** A gateway recognition or synthesis model offered as a stage chip. */
private data class StageModel(
    val id: String,
    val label: String,
)

@Composable
private fun StagePicker(
    editor: SetupEditor,
    stage: SpeechStage,
) {
    val preference = editor.shown.preference
    val choices = editor.choices
    val onDevice = preference.languageModel != VoiceLanguageModel.GATEWAY
    val location = preference.effectiveLocation(stage)
    val resolved = editor.resolution?.getOrNull()
    val languageModel =
        editor.choice ?: choices?.setupChoices(VoiceSetupKind.SEPARATE_STAGES)?.firstOrNull {
            it.id == editor.shown.gateway.separateStagesChoiceID
        }
    val catalogModels =
        when (stage) {
            SpeechStage.RECOGNITION -> choices?.catalog?.recognitionModels?.map { StageModel(it.id, it.label) }
            SpeechStage.SYNTHESIS -> choices?.catalog?.synthesisModels?.map { StageModel(it.id, it.label) }
        }.orEmpty()
    // Only a composable language model takes gateway speech models; another runs its own gateway speech.
    val fixed = languageModel?.takeIf { it.composable != true }
    val models = if (fixed == null) catalogModels else emptyList()
    val ownSpeech = fixed?.takeIf { VoiceTransport.WebRTC in it.transports }
    val modelID =
        when (stage) {
            SpeechStage.RECOGNITION -> resolved?.recognitionModelID
            SpeechStage.SYNTHESIS -> resolved?.synthesisModelID
        } ?: (models.firstOrNull { it.id == editor.shown.gateway.modelID(stage) } ?: models.firstOrNull())?.id
    val (label, key, control) =
        when (stage) {
            SpeechStage.RECOGNITION -> Triple(R.string.settings_recognition, "recognition", SetupControl.RECOGNITION)
            SpeechStage.SYNTHESIS -> Triple(R.string.settings_speech, "speech", SetupControl.SPEECH)
        }
    val gateway = location == SpeechStageLocation.GATEWAY
    val off = stage == SpeechStage.SYNTHESIS && preference.speechOff
    SettingsChips(
        label = stringResource(label),
        enabled = editor.enabled,
        tag = "gomode-$key",
        error = (editor.failure(control) ?: editor.resolutionError(stage))?.text(),
        errorTag = "gomode-$key-error",
    ) {
        Item(stringResource(R.string.settings_local), selected = !gateway && !off, tag = "gomode-$key-device") {
            editor.edit(control) { it.copy(preference = it.preference.withStage(stage, SpeechStageLocation.DEVICE)) }
        }
        ownSpeech?.let { choice ->
            Item(choice.label, selected = gateway, tag = "gomode-$key-gateway", enabled = !onDevice) {
                editor.edit(control) {
                    it.copy(preference = it.preference.withStage(stage, SpeechStageLocation.GATEWAY))
                }
            }
        }
        if (choices != null) {
            models.forEach { model ->
                Item(
                    model.label,
                    selected = gateway && model.id == modelID,
                    tag = "gomode-$key-model-${model.id}",
                    enabled = !onDevice,
                ) {
                    editor.save(control) {
                        editor.repository.updateSpeechModel(choices.gatewayURL, stage, model.id) { saved ->
                            editor.explicit(saved).let {
                                it.copy(preference = it.preference.withStage(stage, SpeechStageLocation.GATEWAY))
                            }
                        }
                    }
                }
            }
        }
        if (stage == SpeechStage.SYNTHESIS) {
            Item(stringResource(R.string.settings_speech_off), selected = off, tag = "gomode-$key-off") {
                editor.edit(control) { it.copy(preference = it.preference.withSpeechOff()) }
            }
        }
    }
}
