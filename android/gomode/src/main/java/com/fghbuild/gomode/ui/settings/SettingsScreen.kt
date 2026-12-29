// Autosaved native service and voice settings with explicit service creation and Back navigation.
package com.fghbuild.gomode.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.ServerTools
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeDeviceError
import com.fghbuild.gomode.errors.text
import com.fghbuild.gomode.ui.glasses.label
import com.fghbuild.gomode.voice.AndroidThinkingEarcon
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import com.fghbuild.gomode.sdk.v1.Settings as ServiceSettings

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class, FlowPreview::class)
@Composable
internal fun SettingsScreen(
    settings: SettingsState,
    settingsRepository: SettingsRepository,
    voiceSessionActive: Boolean,
    onDone: () -> Unit,
    onOpenGlasses: () -> Unit,
    edits: SettingsEdits,
    // The active service's settings once the shell fetched them; see VoiceSetupSetting.
    serviceSettings: ServiceSettings?,
    bearerTokenFor: (String) -> String? = { null },
    bearerToken: String? = null,
    authEpoch: Long = 0,
    serviceStatus: Map<String, ServiceStatus> = emptyMap(),
    onRetryService: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val active by rememberUpdatedState(voiceSessionActive)
    val currentSettings by rememberUpdatedState(settings)
    val finish: (suspend () -> Unit) -> Unit = { action ->
        edits.finish(!active, action)
    }
    val leave: (() -> Unit) -> Unit = { action ->
        finish {
            edits.discardDrafts()
            action()
        }
    }
    // Voice field problems show at their controls here, and in the voice panel once this screen closes.
    val voiceIssues = rememberVoiceIssues()
    DisposableEffect(voiceIssues) {
        val hide = voiceIssues.showSettings()
        onDispose { hide() }
    }
    LaunchedEffect(edits) {
        snapshotFlow { listOf(edits.service, edits.language, active, currentSettings.loadState) }
            .debounce(1000)
            .collect { edits.save(!active, commitURL = false) }
    }
    val canGoBack = settings.activeServiceURL.isNotBlank()
    BackHandler(enabled = canGoBack) { leave(onDone) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    if (canGoBack) {
                        IconButton(
                            onClick = { leave(onDone) },
                            modifier = Modifier.testTag("gomode-settings-back"),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_arrow_back),
                                contentDescription = stringResource(R.string.settings_back),
                            )
                        }
                    }
                },
            )
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    // The last setting scrolls clear of the navigation bar; the root shell applies the IME inset.
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(20.dp)
                    .semantics { testTagsAsResourceId = true }
                    .testTag("gomode-settings"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ServicesSetting(
                settings = settings,
                edits = edits,
                voiceSessionActive = voiceSessionActive,
                status = serviceStatus,
                finish = finish,
                commitURL = { scope.launch { edits.save(!active, commitURL = true) } },
                onRetry = onRetryService,
                onAdded = {
                    edits.discardDrafts()
                    onDone()
                },
            )
            edits.error?.let {
                Text(
                    it.text(),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            HorizontalDivider()
            (settings.loadState as? SettingsLoadState.Failed)?.message?.let {
                Text(it.text())
            }
            SettingsGrid {
                SectionHeading(stringResource(R.string.settings_section_voice))
                if (voiceSessionActive) {
                    Text(stringResource(R.string.settings_end_session_to_change), modifier = Modifier.fullSpan())
                }
                VoiceSetupSetting(
                    settings,
                    settingsRepository,
                    !voiceSessionActive,
                    bearerTokenFor,
                    bearerToken,
                    authEpoch,
                    serviceSettings,
                    serviceStatus[settings.activeServiceId]?.failure?.cause,
                    languageSetting = {
                        VoiceLanguageSetting(
                            edits,
                            enabled = !voiceSessionActive && settings.loadState == SettingsLoadState.Ready,
                        )
                    },
                ) {
                    ServerToolsSetting(
                        settings.serverTools,
                        enabled = !voiceSessionActive && settings.loadState == SettingsLoadState.Ready,
                    ) { mode -> scope.launch { edits.setServerTools(mode) } }
                }
            }
            HorizontalDivider()
            SettingsGrid {
                SectionHeading(stringResource(R.string.settings_section_display))
                // Display preferences stay available during calls.
                SwitchRow(
                    stringResource(R.string.settings_show_reasoning),
                    checked = settings.showReasoning,
                    enabled = settings.loadState == SettingsLoadState.Ready,
                    tag = "gomode-show-reasoning",
                ) { value -> scope.launch { edits.setShowReasoning(value) } }
                SwitchRow(
                    stringResource(R.string.settings_show_usage_stats),
                    checked = settings.showUsageStats,
                    enabled = settings.loadState == SettingsLoadState.Ready,
                    tag = "gomode-show-usage-stats",
                ) { value -> scope.launch { edits.setShowUsageStats(value) } }
                SwitchRow(
                    stringResource(R.string.settings_show_transcript_on_glasses),
                    checked = settings.showTranscriptOnGlasses,
                    enabled = settings.loadState == SettingsLoadState.Ready,
                    tag = "gomode-show-transcript-on-glasses",
                ) { value -> scope.launch { edits.setShowTranscriptOnGlasses(value) } }
                SwitchRow(
                    stringResource(R.string.settings_show_notifications_on_glasses),
                    checked = settings.showNotificationsOnGlasses,
                    enabled = settings.loadState == SettingsLoadState.Ready,
                    tag = "gomode-show-notifications-on-glasses",
                ) { value -> scope.launch { edits.setShowNotificationsOnGlasses(value) } }
            }
            HorizontalDivider()
            DialSetting(settings, enabled = !voiceSessionActive)
            ListItem(
                modifier =
                    Modifier.testTag("gomode-show-service-on-lock-screen").toggleable(
                        value = settings.showServiceOnLockScreen,
                        enabled = !voiceSessionActive && settings.loadState == SettingsLoadState.Ready,
                        role = Role.Switch,
                        onValueChange = { value -> scope.launch { edits.setShowServiceOnLockScreen(value) } },
                    ),
                supportingContent = {
                    Text(stringResource(R.string.settings_lock_screen_warning))
                },
                trailingContent = {
                    Switch(
                        checked = settings.showServiceOnLockScreen,
                        onCheckedChange = null,
                        enabled = !voiceSessionActive && settings.loadState == SettingsLoadState.Ready,
                    )
                },
            ) {
                Text(stringResource(R.string.settings_show_service_on_lock_screen))
            }
            CarContactsSetting(settings, enabled = !voiceSessionActive)
            HorizontalDivider()
            NotificationsSetting(settings) { app, blocked ->
                scope.launch { edits.setNotificationAppBlocked(app, blocked) }
            }
            HorizontalDivider()
            Text(stringResource(R.string.settings_glasses), style = MaterialTheme.typography.titleMedium)
            ListItem(
                supportingContent = {
                    Text(settings.glasses?.label() ?: stringResource(R.string.settings_no_device_selected))
                },
                leadingContent = { Icon(painterResource(R.drawable.ic_bluetooth), contentDescription = null) },
                trailingContent = {
                    IconButton(
                        onClick = { leave(onOpenGlasses) },
                        modifier = Modifier.testTag("gomode-manage-glasses"),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_settings),
                            contentDescription = stringResource(R.string.settings_manage_glasses),
                        )
                    }
                },
            ) {
                Text(stringResource(R.string.settings_device))
            }
            HorizontalDivider()
            CreditsSetting(voiceSessionActive)
        }
    }
}

@Composable
private fun CreditsSetting(voiceSessionActive: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val expandedState =
        stringResource(if (expanded) R.string.error_details_expanded else R.string.error_details_collapsed)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(
            onClick = { expanded = !expanded },
            modifier =
                Modifier.fillMaxWidth().testTag("gomode-credits").semantics {
                    stateDescription = expandedState
                },
        ) {
            Text(
                stringResource(R.string.settings_credits),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Start,
            )
            Icon(
                painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
                contentDescription = null,
            )
        }
        if (expanded) {
            ThinkingMusicPreview(enabled = !voiceSessionActive)
            Text(stringResource(R.string.settings_music_composer), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.settings_music_arranger), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ThinkingMusicPreview(enabled: Boolean) {
    val context = LocalContext.current.applicationContext
    var playing by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<ErrorDescription?>(null) }
    val player =
        remember(context) {
            AndroidThinkingEarcon(context, preview = true) { active, error ->
                playing = active
                failure = error?.describeDeviceError()
            }
        }
    DisposableEffect(player) {
        onDispose { player.setThinking(false) }
    }
    LaunchedEffect(enabled) {
        if (!enabled) player.setThinking(false)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { player.setThinking(false) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.settings_thinking_music),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        OutlinedIconButton(
            onClick = { player.setThinking(!playing) },
            enabled = enabled,
            modifier = Modifier.testTag("gomode-thinking-music-preview"),
        ) {
            Icon(
                painterResource(if (playing) R.drawable.ic_stop else R.drawable.ic_play_arrow),
                contentDescription =
                    stringResource(
                        if (playing) R.string.settings_stop_thinking_music else R.string.settings_play_thinking_music,
                    ),
            )
        }
    }
    failure?.let {
        Text(
            UserText.Failure(R.string.settings_failed_play_thinking_music, it).text(),
            color = MaterialTheme.colorScheme.error,
        )
    }
}

/** A switch row whose label starts at the field-label inset; the whole row toggles. A [heading] titles its section. */
@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    tag: String,
    heading: Boolean = false,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .testTag(tag)
                .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
    ) {
        val style = if (heading) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge
        Text(label, style = style, modifier = Modifier.weight(1f).semantics { if (heading) heading() })
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.fullSpan().semantics { heading() },
    )
}

@Composable
private fun ServerToolsSetting(
    selected: ServerTools,
    enabled: Boolean,
    onSelect: (ServerTools) -> Unit,
) {
    SettingsChips(
        label = stringResource(R.string.settings_server_tools),
        enabled = enabled,
        tag = "gomode-server-tools",
        error = null,
        errorTag = "gomode-server-tools-error",
        hint = stringResource(R.string.settings_server_tools_hint).takeIf { selected == ServerTools.DECLARE },
    ) {
        Item(
            stringResource(R.string.settings_server_tools_discover),
            selected = selected == ServerTools.DISCOVER,
            tag = "gomode-server-tools-discover",
        ) { onSelect(ServerTools.DISCOVER) }
        Item(
            stringResource(R.string.settings_server_tools_declare),
            selected = selected == ServerTools.DECLARE,
            tag = "gomode-server-tools-declare",
        ) { onSelect(ServerTools.DECLARE) }
    }
}

// A tag such as "zh-Hans-CN" fits; the bound follows the field's text size, so enlarged text does not clip.
private const val VOICE_LANGUAGE_CHARACTERS = 8

@Composable
private fun VoiceLanguageSetting(
    edits: SettingsEdits,
    enabled: Boolean,
) {
    val maxWidth =
        with(LocalDensity.current) {
            MaterialTheme.typography.bodyLarge.fontSize
                .toDp()
        } *
            VOICE_LANGUAGE_CHARACTERS
    val voiceLanguage = stringResource(R.string.settings_voice_language)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(voiceLanguage, style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(
            value = edits.language,
            onValueChange = { edits.language = it },
            modifier =
                Modifier
                    .widthIn(max = maxWidth)
                    .fillMaxWidth()
                    // The label renders outside the field; its semantics carry it.
                    .semantics { contentDescription = voiceLanguage }
                    .testTag("gomode-voice-language"),
            singleLine = true,
            placeholder = { Text(stringResource(R.string.settings_voice_language_example)) },
            isError = edits.normalizedLanguage == null,
            enabled = enabled,
        )
    }
}
