// Full-width bottom shell panel composable: settings, voice controls, status, and transcript display.
package com.fghbuild.gomode.voice

import android.content.res.Configuration
import android.content.res.Resources
import android.media.AudioDeviceInfo
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconToggleButton
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.text
import com.fghbuild.voicegateway.sdk.v3.TokenUsage
import com.fghbuild.voicegateway.sdk.v3.TurnState
import kotlinx.coroutines.launch

private const val PULSE_MIN_ALPHA = 0.5f
private const val PULSE_MAX_ALPHA = 1.0f
private const val PULSE_DURATION_MS = 1000
private const val SERVICE_RECONNECT_REASON_LIMIT = 200
private val WHITESPACE = Regex("\\s+")
private const val BAR_COUNT = 3
private const val BAR_MIN_HEIGHT = 4f
private const val BAR_MAX_HEIGHT = 20f
private const val BAR_CONTAINER_SIZE = 24
private const val DISABLED_CONTENT_ALPHA = 0.38f
private val TranscriptHeight = 220.dp

data class MicrophonePermissionRecovery(
    val onRequest: (() -> Unit)?,
)

/**
 * Why service feeds restarted: the failing service, if it has a name, and the transport error that
 * ended the last monitoring attempt. The monitor retries on its own, so this is explanatory only.
 */
data class ServiceReconnectDetail(
    val serviceLabel: String?,
    val reason: String,
)

/**
 * The shell's bottom voice panel. A session that starts shows the transcript, unless [glassesConnected]:
 * the glasses then show the conversation, and the transcript stays behind its toggle.
 */
@Composable
internal fun VoicePanel(
    voiceState: VoiceState,
    voiceEnabled: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSelectMicrophoneMode: (MicrophoneMode) -> Unit,
    onSelectDevice: (Int) -> Unit,
    onOpenSettings: () -> Unit,
    serviceReconnect: ServiceReconnectDetail?,
    onCycleApp: () -> Unit,
    canCycleApps: Boolean,
    issues: List<VoiceIssue>,
    onDismissIssues: () -> Unit,
    // Null hides the control, as above keyguard, where the settings cannot open.
    onOpenAppSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
    microphoneRecovery: MicrophonePermissionRecovery? = null,
    speechRecovery: (@Composable () -> Unit)? = null,
    showUsageStats: Boolean = false,
    glassesConnected: Boolean = false,
) {
    val contentInset =
        if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT) 8.dp else 24.dp
    val hasDiscussion =
        voiceState.transcript.isNotEmpty() ||
            voiceState.transcriptDraft != null ||
            voiceState.toolHistory.isNotEmpty() ||
            voiceState.usage != null
    val active = voiceState.connected || voiceState.listening || voiceState.speaking || voiceState.connectStatus != null
    var transcriptExpanded by rememberSaveable { mutableStateOf(active && !glassesConnected) }
    var wasActive by rememberSaveable { mutableStateOf(active) }
    val transcriptFocus = remember { FocusRequester() }
    val logFocus = remember { FocusRequester() }
    var logFocused by remember { mutableStateOf(false) }
    var focusAfterToggle by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (wasActive != active) {
            if (!active && logFocused) focusAfterToggle = true
            transcriptExpanded = active && !glassesConnected
            wasActive = active
        }
    }
    val transcriptToggle: @Composable () -> Unit = {
        if (hasDiscussion) {
            TranscriptToggle(transcriptExpanded, transcriptFocus) {
                focusAfterToggle = true
                transcriptExpanded = !transcriptExpanded
            }
        }
    }
    LaunchedEffect(transcriptExpanded) {
        if (focusAfterToggle) {
            if (hasDiscussion) {
                if (transcriptExpanded && (voiceState.transcript.isNotEmpty() || voiceState.transcriptDraft != null)) {
                    logFocus.requestFocus()
                } else {
                    transcriptFocus.requestFocus()
                }
            }
            focusAfterToggle = false
        }
    }

    val showUsage =
        voiceState.connected ||
            voiceState.usage != null ||
            (voiceState.transcript.isNotEmpty() || voiceState.transcriptDraft != null)
    val appControls: @Composable () -> Unit = {
        AppControls(onOpenSettings, onCycleApp, canCycleApps)
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        tonalElevation = 4.dp,
    ) {
        Column(modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            VoiceToolbar(
                voiceState,
                voiceEnabled,
                onConnect,
                onDisconnect,
                onSelectMicrophoneMode,
                onSelectDevice,
                appControls,
                serviceReconnect,
                contentInset,
                { if (!transcriptExpanded) transcriptToggle() },
            )
            microphoneRecovery?.let { recovery ->
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = contentInset).testTag("gomode-microphone-recovery"),
                ) {
                    Text(
                        if (recovery.onRequest == null) {
                            stringResource(R.string.voiceui_microphone_off_settings)
                        } else {
                            stringResource(R.string.voiceui_microphone_off_optional)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow {
                        recovery.onRequest?.let { request ->
                            TextButton(onClick = request) { Text(stringResource(R.string.voiceui_enable_microphone)) }
                        }
                        // Keep settings reachable even when denial predates this activity.
                        onOpenAppSettings?.let {
                            TextButton(onClick = it) { Text(stringResource(R.string.voiceui_open_app_settings)) }
                        }
                    }
                }
            }
            speechRecovery?.invoke()
            VoiceIssueList(issues, onDismissIssues, onOpenAppSettings, contentInset)
            voiceState.connectStatus?.let { ConnectingStatus(it, contentInset) }
            if (active || transcriptExpanded) {
                ConversationPanel(
                    voiceState,
                    showUsageStats,
                    contentInset,
                    transcriptExpanded,
                    logFocus,
                    logFocused,
                    { logFocused = it },
                    if (hasDiscussion && transcriptExpanded) transcriptToggle else null,
                )
            }
            if (showUsage && showUsageStats && (active || transcriptExpanded)) {
                UsagePanel(voiceState.usage)
            }
        }
    }
}

@Composable
private fun UsagePanel(usage: VoiceUsage?) {
    val style = MaterialTheme.typography.labelSmall
    val model =
        listOfNotNull(usage?.latest?.provider, usage?.latest?.model)
            .filter(String::isNotBlank)
            .joinToString(" · ")
    val totals = usage?.totals
    val tokensReported =
        totals != null &&
            listOfNotNull(
                totals.inputTokens,
                totals.outputTokens,
                totals.cachedTokens,
                totals.reasoningTokens,
            ).isNotEmpty()
    val reported = tokensReported || totals?.sessionSeconds != null
    val absent = stringResource(R.string.voiceui_usage_not_reported)
    Box(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .testTag("gomode-voice-usage")
            .heightIn(max = 180.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        VoiceTextFlow(
            text =
                androidx.compose.ui.text
                    .AnnotatedString(
                        if (reported) {
                            model
                        } else {
                            listOf(
                                model,
                                absent,
                            ).filter(String::isNotEmpty).joinToString(" · ")
                        },
                    ),
            style = style,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth(),
            metrics = {
                if (tokensReported) TokenMetrics(totals, absent)
                totals?.sessionSeconds?.let {
                    val time = formatSessionTime(it)
                    UsageMetric(stringResource(R.string.voiceui_usage_session_time, time), time, R.drawable.ic_schedule)
                }
                if (usage?.latest?.contextTokens != null || usage?.latest?.contextWindow != null) {
                    val context =
                        "${formatUsageCount(usage.latest.contextTokens, absent)} / " +
                            formatUsageCount(usage.latest.contextWindow, absent)
                    UsageMetric(
                        stringResource(R.string.voiceui_usage_context_tokens, context),
                        context,
                        R.drawable.ic_data_usage,
                    )
                }
            },
        )
    }
}

// Billed session time as minutes and seconds, such as 1:05.
internal fun formatSessionTime(seconds: Double): String {
    val whole = seconds.toLong().coerceAtLeast(0)
    return "%d:%02d".format(java.util.Locale.ROOT, whole / 60, whole % 60)
}

// [absent] stands for a count the gateway did not report.
private fun formatUsageCount(
    value: Long?,
    absent: String,
): String =
    value?.let {
        java.text.NumberFormat
            .getIntegerInstance()
            .format(it)
    } ?: absent

// Service updates resume on their own. The spinner reports the retry, and a tap reveals which
// service feed restarted and the reason it ended without asking for an action.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServiceReconnectIndicator(detail: ServiceReconnectDetail) {
    val scope = rememberCoroutineScope()
    val tooltip = rememberTooltipState(isPersistent = true)
    val reason = serviceReconnectReasonText(detail.reason)
    val title = stringResource(R.string.voiceui_service_reconnecting)
    val reasonLine = stringResource(R.string.voiceui_service_reconnect_reason, reason)

    // Its replacement centers the tooltip on the anchor; this one aligns their start edges.
    @Suppress("DEPRECATION")
    val positionProvider = TooltipDefaults.rememberRichTooltipPositionProvider()
    TooltipBox(
        positionProvider = positionProvider,
        tooltip = {
            RichTooltip(
                title = { Text(title) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            detail.serviceLabel?.let {
                                stringResource(
                                    R.string.voiceui_service_reconnect_loading_from,
                                    it,
                                )
                            }
                                ?: stringResource(R.string.voiceui_service_reconnect_loading),
                        )
                        Text(reasonLine)
                        Text(stringResource(R.string.voiceui_service_reconnect_automatic))
                    }
                },
            )
        },
        state = tooltip,
    ) {
        IconButton(
            onClick = { scope.launch { if (tooltip.isVisible) tooltip.dismiss() else tooltip.show() } },
            modifier =
                Modifier
                    .testTag("gomode-service-status")
                    .semantics {
                        contentDescription = title
                        // TalkBack states the cause on focus; the tooltip only repeats it.
                        stateDescription = reasonLine
                    },
        ) {
            CircularProgressIndicator(
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                strokeWidth = 2.dp,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

// Transport and deserialization messages can be long and can quote response payloads, so the
// reason is collapsed to one line and bounded before it reaches the panel or the accessibility tree.
internal fun serviceReconnectReasonText(reason: String): String {
    val collapsed = reason.replace(WHITESPACE, " ").trim()
    if (collapsed.length <= SERVICE_RECONNECT_REASON_LIMIT) return collapsed
    return collapsed.take(SERVICE_RECONNECT_REASON_LIMIT).trimEnd() + "…"
}

@Composable
private fun AppControls(
    onOpenSettings: () -> Unit,
    onCycleApp: () -> Unit,
    canCycleApps: Boolean,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SettingsButton(onOpenSettings)
        if (canCycleApps) {
            IconButton(
                onClick = onCycleApp,
                modifier = Modifier.testTag("gomode-next-app"),
            ) {
                Icon(
                    painterResource(R.drawable.ic_swap_horiz),
                    contentDescription = stringResource(R.string.voiceui_next_server),
                )
            }
        }
    }
}

@Composable
private fun SettingsButton(onOpenSettings: () -> Unit) {
    IconButton(
        onClick = onOpenSettings,
        modifier = Modifier.size(48.dp).testTag("gomode-web-open-settings"),
    ) {
        Box(Modifier.fillMaxSize().padding(start = 8.dp), contentAlignment = Alignment.CenterStart) {
            Icon(
                painterResource(R.drawable.ic_settings),
                contentDescription = stringResource(R.string.voiceui_settings),
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Composable
private fun VoiceToolbar(
    voiceState: VoiceState,
    voiceEnabled: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSelectMicrophoneMode: (MicrophoneMode) -> Unit,
    onSelectDevice: (Int) -> Unit,
    appControls: @Composable () -> Unit,
    serviceReconnect: ServiceReconnectDetail?,
    contentInset: Dp,
    transcriptControl: @Composable () -> Unit,
) {
    val active = voiceState.started
    Row(
        // The settings glyph starts 8dp inside its bounded 48dp touch target.
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(start = contentInset - 8.dp, end = contentInset, top = 4.dp, bottom = 4.dp)
                .testTag("gomode-voice-actions"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // The audio picker takes the width its neighbors leave, and collapses into a menu when that is too little.
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            appControls()
            if (voiceState.availableDevices.isNotEmpty()) {
                AudioDevicePicker(
                    devices = voiceState.availableDevices,
                    selectedDeviceId = voiceState.selectedDeviceId,
                    switching = voiceState.audioSwitching || voiceState.connectStatus != null,
                    onSelect = onSelectDevice,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (voiceState.connected) {
                MicrophoneModeButton(voiceState.microphoneMode, onSelectMicrophoneMode)
            }
        }
        if (voiceState.connected) MicLevelIndicator(micLevel = voiceState.micLevel)
        if (serviceReconnect != null) ServiceReconnectIndicator(serviceReconnect)
        transcriptControl()
        IconButton(
            onClick = if (active) onDisconnect else onConnect,
            enabled = active || voiceEnabled,
            modifier =
                Modifier.testTag(
                    if (active) {
                        "gomode-voice-disconnect"
                    } else if (voiceEnabled) {
                        "gomode-voice-connect"
                    } else {
                        "gomode-voice-disabled"
                    },
                ),
        ) {
            Icon(
                painterResource(if (active) R.drawable.ic_call_end else R.drawable.ic_mic),
                contentDescription =
                    stringResource(
                        when {
                            voiceState.connectStatus != null -> R.string.voiceui_cancel
                            voiceState.connected -> R.string.voiceui_end_voice
                            voiceEnabled -> R.string.voiceui_connect
                            else -> R.string.voiceui_voice_unavailable
                        },
                    ),
                tint = if (active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ConnectingStatus(
    status: VoiceConnectStatus,
    contentInset: Dp,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val alpha by infiniteTransition.animateFloat(
        initialValue = PULSE_MIN_ALPHA,
        targetValue = PULSE_MAX_ALPHA,
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = PULSE_DURATION_MS),
                repeatMode = RepeatMode.Reverse,
            ),
        label = "pulseAlpha",
    )
    Column(Modifier.fillMaxWidth().padding(horizontal = contentInset, vertical = 8.dp).alpha(alpha)) {
        Text(text = status.text.text(), style = MaterialTheme.typography.bodyMedium)
        // The gateway's own startup text, such as which models it loads, under the step it details.
        status.detail?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("gomode-voice-connect-detail"),
            )
        }
    }
}

private fun nextMicrophoneMode(mode: MicrophoneMode): MicrophoneMode =
    when (mode) {
        MicrophoneMode.LISTENING -> MicrophoneMode.MUTE_ONCE
        MicrophoneMode.MUTE_ONCE -> MicrophoneMode.MUTED
        MicrophoneMode.MUTED -> MicrophoneMode.LISTENING
    }

@StringRes
private fun microphoneModeLabel(mode: MicrophoneMode): Int =
    when (mode) {
        MicrophoneMode.LISTENING -> R.string.voiceui_microphone_listening
        MicrophoneMode.MUTE_ONCE -> R.string.voiceui_microphone_mute_once
        MicrophoneMode.MUTED -> R.string.voiceui_microphone_muted
    }

@StringRes
private fun microphoneModeHelp(mode: MicrophoneMode): Int? =
    when (mode) {
        MicrophoneMode.LISTENING -> null
        MicrophoneMode.MUTE_ONCE -> R.string.voiceui_microphone_mute_once_help
        MicrophoneMode.MUTED -> R.string.voiceui_microphone_muted_help
    }

@Composable
private fun MicrophoneModeButton(
    mode: MicrophoneMode,
    onSelect: (MicrophoneMode) -> Unit,
) {
    val description =
        stringResource(
            R.string.voiceui_microphone_mode_next,
            stringResource(microphoneModeLabel(nextMicrophoneMode(mode))),
        )
    val state =
        listOfNotNull(
            stringResource(microphoneModeLabel(mode)),
            microphoneModeHelp(mode)?.let { stringResource(it) },
        ).joinToString(". ")
    IconButton(
        onClick = { onSelect(nextMicrophoneMode(mode)) },
        modifier =
            Modifier.testTag("gomode-microphone-mode").semantics {
                contentDescription = description
                stateDescription = state
            },
    ) {
        Box(Modifier.size(32.dp)) {
            Icon(
                painterResource(if (mode == MicrophoneMode.LISTENING) R.drawable.ic_mic else R.drawable.ic_mic_off),
                contentDescription = null,
                modifier = Modifier.align(Alignment.Center),
            )
            if (mode == MicrophoneMode.MUTE_ONCE) {
                Icon(
                    painterResource(R.drawable.ic_schedule),
                    contentDescription = null,
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(14.dp)
                            .background(MaterialTheme.colorScheme.surface, CircleShape)
                            .testTag("gomode-microphone-clock"),
                )
            }
        }
    }
}

@Composable
private fun TranscriptToggle(
    expanded: Boolean,
    focusRequester: FocusRequester,
    onToggle: () -> Unit,
) {
    IconButton(
        onClick = onToggle,
        modifier = Modifier.size(48.dp).focusRequester(focusRequester).testTag("gomode-voice-transcript-toggle"),
    ) {
        Icon(
            painterResource(if (expanded) R.drawable.ic_close else R.drawable.ic_subtitles),
            contentDescription =
                stringResource(if (expanded) R.string.voiceui_hide_transcript else R.string.voiceui_show_transcript),
            modifier = Modifier.size(24.dp),
        )
    }
}

@Composable
private fun ConversationPanel(
    voiceState: VoiceState,
    showUsageStats: Boolean,
    contentInset: Dp,
    transcriptExpanded: Boolean,
    logFocus: FocusRequester,
    logFocused: Boolean,
    onLogFocusChanged: (Boolean) -> Unit,
    closeControl: (@Composable () -> Unit)?,
) {
    val focusColor = MaterialTheme.colorScheme.primary
    val showStatus =
        voiceState.connected &&
            voiceState.connectStatus == null &&
            voiceState.activeTool == null
    val showTranscript =
        transcriptExpanded && (voiceState.transcript.isNotEmpty() || voiceState.transcriptDraft != null)
    val transcriptDescription = stringResource(R.string.voiceui_transcript)
    if (!showStatus && voiceState.toolHistory.isEmpty() && !showTranscript && closeControl == null) return
    Column(
        modifier = Modifier.padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showStatus || voiceState.toolHistory.isNotEmpty() || closeControl != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = contentInset).testTag("gomode-voice-activity"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (showStatus) {
                    Text(
                        text = voiceStatusText(voiceState, LocalResources.current),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier =
                            Modifier
                                .then(
                                    if (voiceState.toolHistory.isEmpty()) Modifier.weight(1f) else Modifier,
                                ).semantics {
                                    liveRegion =
                                        LiveRegionMode.Polite
                                },
                    )
                }
                if (voiceState.toolHistory.isNotEmpty()) {
                    ToolHistory(voiceState.toolHistory, voiceState.activeTool, Modifier.weight(1f))
                }
                if (closeControl != null) {
                    if (!showStatus && voiceState.toolHistory.isEmpty()) Spacer(Modifier.weight(1f))
                    closeControl()
                }
            }
        }

        if (showTranscript) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = contentInset - 8.dp)
                        .padding(8.dp)
                        .testTag("gomode-voice-transcript-content"),
            ) {
                TranscriptLog(
                    entries = voiceState.transcript,
                    showUsageStats = showUsageStats,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                if (logFocused) {
                                    val stroke = 2.dp.toPx()
                                    drawRoundRect(
                                        color = focusColor,
                                        topLeft = Offset(-stroke, -stroke),
                                        size = Size(size.width + stroke * 2, size.height + stroke * 2),
                                        cornerRadius = CornerRadius(8.dp.toPx()),
                                        style = Stroke(stroke),
                                    )
                                }
                            }.onFocusChanged { onLogFocusChanged(it.isFocused) }
                            .semantics { contentDescription = transcriptDescription }
                            .focusRequester(logFocus)
                            .focusable()
                            .testTag("gomode-voice-transcript"),
                    draft = voiceState.transcriptDraft,
                )
            }
        }
    }
}

/**
 * AudioDevicePicker lists the routes voice can use: the phone's, and the glasses' microphone while worn glasses
 * offer one. Picking the glasses or a route sets the voice source's choice, which holds until the current or the
 * next call ends; while voice hears the glasses, no route shows as selected. Each route is a toggle when all of
 * them fit the width [modifier] allows; otherwise one button shows the selected route and opens a menu of them.
 */
@Composable
internal fun AudioDevicePicker(
    devices: List<AudioDevice>,
    selectedDeviceId: Int?,
    switching: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val input = (LocalContext.current.applicationContext as GoModeApplication).voiceAudioInput
    val glasses = input.offered.collectAsState().value != null
    val hearsGlasses = input.source.collectAsState().value is VoiceAudioSource.Stream
    val glassesName = stringResource(R.string.voiceui_glasses)
    val routes =
        buildList {
            devices.forEach { device ->
                add(
                    AudioRoute(
                        device.id.toString(),
                        audioDeviceIcon(device.type),
                        device.name,
                        selected = !hearsGlasses && device.id == selectedDeviceId,
                    ) {
                        // The automatic choice hears the Bluetooth device, and the glasses once it disconnects.
                        val automatic = device.bluetooth && input.bluetooth.value
                        input.choose(if (automatic) VoiceAudioChoice.AUTOMATIC else VoiceAudioChoice.PHONE)
                        onSelect(device.id)
                    },
                )
            }
            if (glasses) {
                add(
                    AudioRoute("glasses", R.drawable.ic_eyeglasses, glassesName, hearsGlasses) {
                        input.choose(VoiceAudioChoice.STREAM)
                    },
                )
            }
        }
    BoxWithConstraints(modifier) {
        if (maxWidth >= LocalMinimumInteractiveComponentSize.current * routes.size) {
            AudioToggles(routes, switching)
        } else {
            AudioMenu(routes, switching)
        }
    }
}

// AudioRoute is one route of AudioDevicePicker; [key] names its test tags.
private class AudioRoute(
    val key: String,
    @param:DrawableRes val icon: Int,
    val name: String,
    val selected: Boolean,
    val onClick: () -> Unit,
)

@Composable
private fun AudioToggles(
    routes: List<AudioRoute>,
    switching: Boolean,
) {
    val groupColor = MaterialTheme.colorScheme.surfaceContainerHighest
    Row(
        modifier =
            Modifier.drawBehind {
                val inset = 4.dp.toPx()
                val height = size.height - inset * 2
                drawRoundRect(
                    color = groupColor,
                    topLeft = Offset(0f, inset),
                    size = Size(size.width, height),
                    cornerRadius = CornerRadius(height / 2),
                )
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        routes.forEach { AudioToggle(it, switching) }
    }
}

// AudioMenu shows the selected route's icon; its menu names every route and checks the selected one.
@Composable
private fun AudioMenu(
    routes: List<AudioRoute>,
    switching: Boolean,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = routes.firstOrNull { it.selected }
    val menuDescription = stringResource(R.string.voiceui_audio)
    Box {
        // The chevron tells the button apart from the inline route toggles it replaces.
        Surface(
            onClick = { expanded = true },
            enabled = !switching,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier =
                Modifier.minimumInteractiveComponentSize().testTag("gomode-voice-audio-menu").semantics {
                    contentDescription = menuDescription
                    selected?.let { stateDescription = it.name }
                },
        ) {
            Row(
                Modifier
                    .height(40.dp)
                    .padding(start = 8.dp, end = 4.dp)
                    .alpha(if (switching) DISABLED_CONTENT_ALPHA else 1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(selected?.icon ?: R.drawable.ic_volume_up), contentDescription = null)
                Icon(
                    painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp).testTag("gomode-voice-audio-menu-chevron"),
                )
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.semantics { testTagsAsResourceId = true },
        ) {
            routes.forEach { route ->
                DropdownMenuItem(
                    text = { Text(route.name) },
                    onClick = {
                        expanded = false
                        route.onClick()
                    },
                    leadingIcon = { Icon(painterResource(route.icon), contentDescription = null) },
                    trailingIcon =
                        if (route.selected) {
                            { Icon(painterResource(R.drawable.ic_check), contentDescription = null) }
                        } else {
                            null
                        },
                    enabled = !switching,
                    modifier =
                        Modifier.testTag("gomode-voice-audio-${route.key}").semantics {
                            this.selected =
                                route.selected
                        },
                )
            }
        }
    }
}

// AudioToggle shows whether voice uses [route].
@Composable
private fun AudioToggle(
    route: AudioRoute,
    switching: Boolean,
) {
    val selected = route.selected
    OutlinedIconToggleButton(
        modifier = Modifier.testTag("gomode-voice-audio-${route.key}"),
        checked = selected,
        enabled = !switching,
        onCheckedChange = { route.onClick() },
        border =
            if (selected) {
                BorderStroke(
                    1.dp,
                    if (switching) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
                )
            } else {
                null
            },
        colors =
            IconButtonDefaults.outlinedIconToggleButtonColors(
                checkedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                checkedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                disabledContainerColor =
                    if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
            ),
    ) {
        Icon(
            painterResource(route.icon),
            contentDescription = route.name,
            modifier = Modifier.size(24.dp).testTag("gomode-voice-audio-icon-${route.key}"),
        )
    }
}

@DrawableRes
internal fun audioDeviceIcon(type: Int): Int =
    when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_BROADCAST,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID,
        -> R.drawable.ic_bluetooth

        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        -> R.drawable.ic_headphones

        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> R.drawable.ic_phone_in_talk

        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
        -> R.drawable.ic_speaker

        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        -> R.drawable.ic_usb

        else -> R.drawable.ic_volume_up
    }

/** Transcript heading for one entry, with its colon; reasoning is labelled separately from spoken text. */
@StringRes
internal fun transcriptLabel(entry: TranscriptEntry): Int =
    when {
        entry.kind == TranscriptKind.REASONING -> R.string.voiceui_transcript_reasoning
        entry.speaker == TranscriptSpeaker.USER -> R.string.voiceui_transcript_you
        else -> R.string.voiceui_transcript_assistant
    }

@Composable
internal fun TranscriptLog(
    entries: List<TranscriptEntry>,
    modifier: Modifier = Modifier,
    showUsageStats: Boolean = false,
    draft: com.fghbuild.voicegateway.sdk.v3.TranscriptDraft? = null,
) {
    val listState = rememberLazyListState()
    val endIndex = entries.size + (if (draft != null) 1 else 0)
    var followingTail by remember { mutableStateOf(true) }
    val manualScroll =
        remember(listState) {
            object : NestedScrollConnection {
                override fun onPreScroll(
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (source == NestedScrollSource.UserInput && available.y != 0f) followingTail = false
                    return Offset.Zero
                }
            }
        }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }.collect { (scrolling, forward) ->
            if (!scrolling && !forward) followingTail = true
        }
    }
    LaunchedEffect(listState, endIndex, followingTail, entries.isEmpty(), draft?.text) {
        if (followingTail && (entries.isNotEmpty() || draft != null)) {
            snapshotFlow {
                listState.layoutInfo.visibleItemsInfo
                    .lastOrNull()
                    ?.let { Triple(it.index, it.offset, it.size) }
            }.collect { listState.scrollToItem(endIndex) }
        }
    }
    LaunchedEffect(entries.isEmpty()) {
        if (entries.isEmpty()) followingTail = true
    }
    if (entries.isNotEmpty() || draft != null) {
        LazyColumn(
            state = listState,
            modifier = modifier.heightIn(max = TranscriptHeight).nestedScroll(manualScroll),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            itemsIndexed(entries) { _, entry -> TranscriptRow(entry, showUsageStats) }
            if (draft != null) {
                item {
                    Text(
                        text = "${stringResource(R.string.voiceui_transcript_you)} ${draft.text}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().testTag("gomode-voice-transcript-draft"),
                    )
                }
            }
            item { Spacer(Modifier.fillMaxWidth().height(1.dp).testTag("gomode-voice-transcript-end")) }
        }
    }
}

// The viewport is one text line high; standard scroll semantics expose both axes.
@Composable
private fun ToolHistory(
    entries: List<ToolInvocation>,
    activeTool: String?,
    modifier: Modifier = Modifier,
) {
    val vertical = rememberScrollState()
    val horizontal = rememberScrollState()
    var followingTail by remember { mutableStateOf(true) }
    var firstSequence by remember { mutableStateOf(entries.first().sequence) }
    val style = MaterialTheme.typography.bodySmall
    val rowHeight = with(LocalDensity.current) { style.lineHeight.toDp() }
    val rowPixels = with(LocalDensity.current) { rowHeight.roundToPx() }
    val historyDescription = stringResource(R.string.voiceui_tool_history)
    LaunchedEffect(vertical, rowPixels) {
        var previous = vertical.value
        snapshotFlow { vertical.value to vertical.isScrollInProgress }.collect { (value, scrolling) ->
            if (value != previous) {
                followingTail = value >= vertical.maxValue - 1
                previous = value
            }
            if (!scrolling && !followingTail) {
                val snapped = ((value + rowPixels / 2) / rowPixels) * rowPixels
                if (snapped != value) vertical.scrollTo(snapped)
                followingTail = vertical.value >= vertical.maxValue - 1
            }
        }
    }
    LaunchedEffect(entries, vertical.maxValue) {
        if (followingTail && vertical.maxValue != Int.MAX_VALUE) vertical.scrollTo(vertical.maxValue)
    }
    LaunchedEffect(entries) {
        val evicted = (entries.first().sequence - firstSequence).coerceAtLeast(0)
        firstSequence = entries.first().sequence
        if (followingTail) {
            horizontal.scrollTo(0)
        } else if (evicted > 0) {
            vertical.scrollTo((vertical.value - evicted * rowPixels).coerceAtLeast(0).toInt())
        }
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(
            painterResource(if (activeTool != null) R.drawable.ic_build else R.drawable.ic_history),
            contentDescription = activeTool?.let { stringResource(R.string.voice_activity_calling_tool, it) },
            modifier = Modifier.size(rowHeight).semantics { liveRegion = LiveRegionMode.Polite },
            tint =
                if (activeTool !=
                    null
                ) {
                    MaterialTheme.colorScheme.tertiary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
        )
        Column(
            Modifier
                .weight(1f)
                .height(rowHeight)
                .clipToBounds()
                .verticalScroll(vertical)
                .horizontalScroll(horizontal)
                .semantics { contentDescription = historyDescription }
                .testTag("gomode-voice-tool-history"),
        ) {
            entries.forEachIndexed { index, entry ->
                key(entry.sequence) {
                    Text(
                        entry.name,
                        style = style,
                        softWrap = false,
                        modifier = Modifier.height(rowHeight),
                        color =
                            if (index == entries.lastIndex &&
                                entry.name == activeTool
                            ) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                    )
                }
            }
        }
    }
}

@Composable
private fun TranscriptRow(
    entry: TranscriptEntry,
    showUsageStats: Boolean,
) {
    val reasoning = entry.kind == TranscriptKind.REASONING
    val labelColor =
        when {
            reasoning -> MaterialTheme.colorScheme.onSurfaceVariant
            entry.speaker == TranscriptSpeaker.USER -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.secondary
        }
    val label = stringResource(transcriptLabel(entry))
    val text =
        buildAnnotatedString {
            withStyle(SpanStyle(color = labelColor, fontWeight = FontWeight.SemiBold)) {
                append("$label ")
            }
            append(entry.shownText(LocalResources.current))
        }
    val counts =
        entry.responseUsage.takeIf {
            showUsageStats && !reasoning && entry.speaker == TranscriptSpeaker.ASSISTANT
        }
    val assistant = !reasoning && entry.speaker == TranscriptSpeaker.ASSISTANT
    val rowModifier =
        if (assistant) {
            Modifier
                .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(3.dp))
                .padding(horizontal = 3.dp, vertical = 1.dp)
        } else {
            Modifier
        }
    VoiceTextFlow(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = if (reasoning) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        modifier = rowModifier.fillMaxWidth(),
        metrics =
            if (counts != null) {
                { TokenMetrics(counts, stringResource(R.string.voiceui_usage_not_reported)) }
            } else {
                null
            },
    )
}

@Composable
private fun TokenMetrics(
    counts: TokenUsage,
    absent: String,
) {
    ResponseMetric(R.string.voiceui_usage_input_tokens, counts.inputTokens, absent, R.drawable.ic_arrow_upward)
    ResponseMetric(R.string.voiceui_usage_output_tokens, counts.outputTokens, absent, R.drawable.ic_arrow_downward)
    if (counts.cachedTokens != null || counts.reasoningTokens != null) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            counts.cachedTokens?.let {
                ResponseMetric(R.string.voiceui_usage_cached_tokens, it, absent, R.drawable.ic_cached)
            }
            counts.reasoningTokens?.let {
                ResponseMetric(R.string.voiceui_usage_reasoning_tokens, it, absent, R.drawable.ic_psychology)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ResponseMetric(
    @StringRes description: Int,
    value: Long?,
    absent: String,
    @DrawableRes iconRes: Int,
) {
    UsageMetric(
        stringResource(description, formatUsageCount(value, absent)),
        value?.let { formatUsageCount(it, absent) } ?: "—",
        iconRes,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UsageMetric(
    description: String,
    value: String,
    @DrawableRes iconRes: Int,
) {
    val style = MaterialTheme.typography.labelSmall
    val iconSize = with(LocalDensity.current) { style.fontSize.toDp() * 1.25f }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { RichTooltip { Text(description) } },
        state = rememberTooltipState(),
    ) {
        Row(
            modifier = Modifier.clearAndSetSemantics { contentDescription = description },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(iconSize),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                value,
                style = style.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MicLevelIndicator(micLevel: Float = 0f) {
    val durations = intArrayOf(80, 40, 120)
    Box(
        modifier = Modifier.size(BAR_CONTAINER_SIZE.dp).testTag("gomode-voice-level"),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(BAR_COUNT) { index ->
                val target = BAR_MIN_HEIGHT + micLevel * (BAR_MAX_HEIGHT - BAR_MIN_HEIGHT)
                val height by animateFloatAsState(
                    targetValue = target,
                    animationSpec = tween(durationMillis = durations[index]),
                    label = "bar$index",
                )
                Box(
                    modifier =
                        Modifier
                            .width(3.dp)
                            .height(height.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(MaterialTheme.colorScheme.primary),
                )
            }
        }
    }
}

/** What a connected voice session does now, as its status line says it. */
internal enum class VoiceActivity {
    CALLING_TOOL,
    SPEAKING,
    TRANSCRIBING,
    THINKING,
    MUTED,
    LISTENING,
}

/**
 * Tool execution outranks speech, speech outranks gateway work, and gateway work outranks muting
 * because a muted user still waits for the reply.
 */
internal fun voiceActivity(state: VoiceState): VoiceActivity =
    when {
        state.activeTool != null -> VoiceActivity.CALLING_TOOL
        state.speaking -> VoiceActivity.SPEAKING
        state.turnState == TurnState.Transcribing -> VoiceActivity.TRANSCRIBING
        state.turnState == TurnState.Thinking -> VoiceActivity.THINKING
        state.muted -> VoiceActivity.MUTED
        else -> VoiceActivity.LISTENING
    }

/** The status line of [state]'s [voiceActivity]. */
internal fun voiceStatusText(
    state: VoiceState,
    resources: Resources,
): String =
    when (voiceActivity(state)) {
        VoiceActivity.CALLING_TOOL -> resources.getString(R.string.voice_activity_calling_tool, state.activeTool)
        VoiceActivity.SPEAKING -> resources.getString(R.string.voice_activity_speaking)
        VoiceActivity.TRANSCRIBING -> resources.getString(R.string.voice_activity_transcribing)
        VoiceActivity.THINKING -> resources.getString(R.string.voice_activity_thinking)
        VoiceActivity.MUTED -> resources.getString(R.string.voice_activity_muted)
        VoiceActivity.LISTENING -> resources.getString(R.string.voice_activity_listening)
    }
