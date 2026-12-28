// Root Compose surface coordinating service shells, permissions, timed voice startup, and recovery.
package com.fghbuild.gomode.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.causeText
import com.fghbuild.gomode.errors.describeServiceFailure
import com.fghbuild.gomode.errors.describeStorageError
import com.fghbuild.gomode.errors.details
import com.fghbuild.gomode.errors.recovers
import com.fghbuild.gomode.errors.retry
import com.fghbuild.gomode.errors.text
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.glasses.GlassesAction
import com.fghbuild.gomode.glasses.GlassesLink
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.glasses.followCallOnGlasses
import com.fghbuild.gomode.glasses.toggleMute
import com.fghbuild.gomode.service.CatalogNotification
import com.fghbuild.gomode.service.CatalogService
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceMonitorState
import com.fghbuild.gomode.service.ServiceNotificationDestination
import com.fghbuild.gomode.service.ServiceNotificationPublisher
import com.fghbuild.gomode.service.ServiceReadiness
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.service.ServiceSettingsException
import com.fghbuild.gomode.service.alertLine
import com.fghbuild.gomode.service.compatibilityError
import com.fghbuild.gomode.service.serverSection
import com.fghbuild.gomode.ui.glasses.GlassesInputsScreen
import com.fghbuild.gomode.ui.glasses.GlassesScreen
import com.fghbuild.gomode.ui.settings.ServiceStatus
import com.fghbuild.gomode.ui.settings.SettingsEdits
import com.fghbuild.gomode.ui.settings.SettingsScreen
import com.fghbuild.gomode.ui.settings.rememberSettingsEdits
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.gomode.ui.web.ServiceShellState
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.WebShellScreen
import com.fghbuild.gomode.voice.DeviceVoiceSession
import com.fghbuild.gomode.voice.LocalModelOwner
import com.fghbuild.gomode.voice.LocalModelSelection
import com.fghbuild.gomode.voice.LocalModelState
import com.fghbuild.gomode.voice.MicrophonePermissionRecovery
import com.fghbuild.gomode.voice.ServiceReconnectDetail
import com.fghbuild.gomode.voice.SpeechLanguageRecovery
import com.fghbuild.gomode.voice.TelecomCallController
import com.fghbuild.gomode.voice.VoiceCallStatus
import com.fghbuild.gomode.voice.VoiceConnectStatus
import com.fghbuild.gomode.voice.VoiceConversation
import com.fghbuild.gomode.voice.VoiceIssueKey
import com.fghbuild.gomode.voice.VoiceIssuesState
import com.fghbuild.gomode.voice.VoicePanel
import com.fghbuild.gomode.voice.VoiceService
import com.fghbuild.gomode.voice.VoiceSession
import com.fghbuild.gomode.voice.VoiceSessionController
import com.fghbuild.gomode.voice.VoiceStartupOutcome
import com.fghbuild.gomode.voice.VoiceStartupSource
import com.fghbuild.gomode.voice.VoiceStartupStage
import com.fghbuild.gomode.voice.VoiceStartupTiming
import com.fghbuild.gomode.voice.VoiceState
import com.fghbuild.gomode.voice.endForSignInChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import java.io.IOException
import com.fghbuild.gomode.sdk.v1.Settings as ServiceSettings

// How long a request for voice waits for the shell to resume, then to load, before reporting why voice cannot
// start; as long as a voice call's startup.
private const val VOICE_READY_TIMEOUT_MS = 60_000L

private enum class NativeScreen {
    Settings,
    Glasses,
    GlassesInputs,
}

internal class PendingMicrophoneVoiceStart(
    private val page: ServiceShellSession,
    private val session: VoiceSessionController,
    val timing: VoiceStartupTiming,
) {
    private val identity = page.bearerStore.identityEpoch.value
    private val document = page.frontendPreparation.document

    fun connectIfCurrent(
        currentPage: ServiceShellSession,
        currentSession: VoiceSessionController,
    ): Boolean {
        if (currentPage !== page ||
            currentSession !== session ||
            page.bearerStore.identityEpoch.value != identity ||
            page.frontendPreparation.document != document
        ) {
            timing.finish(VoiceStartupOutcome.SUPERSEDED)
            return false
        }
        if (page.key.url.isNotBlank() && !page.isFrontendReady) {
            timing.finish(VoiceStartupOutcome.CANCELED)
            return false
        }
        timing.enter(VoiceStartupStage.TRANSPORT)
        session.connect()
        return true
    }
}

// Start observing only after connect(), because idle is expected while permission
// is pending. The captured record seals independently of later UI/session owners.
internal fun observeVoiceStartup(
    scope: CoroutineScope,
    session: VoiceSessionController,
    timing: VoiceStartupTiming,
) {
    scope.launch {
        try {
            val result = session.state.first { it.connected || it.failure != null || it.connectStatus == null }
            timing.finish(
                when {
                    result.connected -> VoiceStartupOutcome.CONNECTED
                    result.failure != null -> VoiceStartupOutcome.FAILED
                    else -> VoiceStartupOutcome.CANCELED
                },
            )
        } catch (error: CancellationException) {
            timing.finish(VoiceStartupOutcome.CANCELED)
            throw error
        }
    }
}

internal sealed interface ServiceBootstrapState {
    /** The failure the voice settings fetch ended with, or null while it is in flight or once it succeeded. */
    val failure: ErrorDescription?

    // A transient failure retries with backoff; other failures wait for a page load, network change, or user retry.
    data class Unvalidated(
        override val failure: ErrorDescription? = null,
        val transient: Boolean = false,
    ) : ServiceBootstrapState

    data class Ready(
        val settings: ServiceSettings,
    ) : ServiceBootstrapState {
        override val failure: ErrorDescription? get() = null
    }

    data class Error(
        override val failure: ErrorDescription,
    ) : ServiceBootstrapState
}

@Composable
internal fun GoModeApp(
    shellOwner: ServiceShellOwner,
    localModelOwner: LocalModelOwner,
    glassesOwner: GlassesOwner,
    notificationDestination: ServiceNotificationDestination? = null,
    onNotificationHandled: (ServiceNotificationDestination) -> Unit = {},
    showWhenLocked: Boolean = false,
    modelDownloadRequested: Boolean = false,
    onModelDownloadHandled: () -> Unit = {},
    talkRequested: Boolean = false,
    onTalkHandled: () -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val keyguard = context.getSystemService(KeyguardManager::class.java)
    val keyguardLocked = rememberKeyguardLocked()
    val settingsRepository = shellOwner.settingsRepository
    shellOwner.start()
    val shellSnapshot by shellOwner.state.collectAsStateWithLifecycle()
    val voiceCallOwner = (context.applicationContext as GoModeApplication).voiceCallOwner
    val voiceIssues = (context.applicationContext as GoModeApplication).voiceIssues
    val voiceCallState by voiceCallOwner.state.collectAsStateWithLifecycle()
    val voiceCallSession by voiceCallOwner.session.collectAsStateWithLifecycle()
    val voiceCallBusy = voiceCallState.status.busy
    LaunchedEffect(glassesOwner) { glassesOwner.start() }
    val glassesState by glassesOwner.state.collectAsStateWithLifecycle()

    val settings = shellSnapshot.settings
    // TODO: Preserve uncommitted service URL drafts when a call or notification opens another screen.
    val settingsEdits = rememberSettingsEdits(settingsRepository, settings)
    val settingsClient = remember { ServiceSettingsClient() }
    var activeNativeScreen by remember { mutableStateOf<NativeScreen?>(null) }
    LaunchedEffect(voiceCallState.identity, voiceCallState.status) {
        // A warm shell can still be showing Settings when the native call returns to it.
        if (voiceCallBusy) activeNativeScreen = null
    }
    LaunchedEffect(keyguardLocked) {
        if (keyguardLocked) activeNativeScreen = null
    }
    LaunchedEffect(modelDownloadRequested, keyguardLocked, voiceCallBusy) {
        if (modelDownloadRequested && !keyguardLocked && !voiceCallBusy) {
            activeNativeScreen = NativeScreen.Settings
            onModelDownloadHandled()
        }
    }
    val activeURL = settings.activeServiceURL
    val serviceKeys = settings.services.map { ServiceShellKey(it.id, it.url) }
    val activeKey = ServiceShellKey(settings.activeServiceId, activeURL)
    val serviceSessions = shellSnapshot.entries
    val serviceSession = serviceSessions.getValue(activeKey)
    LaunchedEffect(notificationDestination, settings.loadState, activeKey) {
        val destination = notificationDestination ?: return@LaunchedEffect
        if (settings.loadState != SettingsLoadState.Ready) return@LaunchedEffect
        val entry = serviceSessions[destination.source]
        if (entry != null) {
            activeNativeScreen = null
            if (activeKey != destination.source) {
                settingsRepository.switchService(entry.key.serviceID)
                return@LaunchedEffect
            }
            entry.navigate(destination.url)
        }
        onNotificationHandled(destination)
    }

    var prepareAllPages by remember { mutableStateOf(false) }
    val bearerStore = serviceSession.bearerStore
    val authReady by key(bearerStore) { bearerStore.authReady.collectAsStateWithLifecycle() }
    val frontendReady by key(serviceSession) { serviceSession.frontendPreparation.ready.collectAsStateWithLifecycle() }
    val shellState by key(serviceSession) { serviceSession.state.collectAsStateWithLifecycle() }
    val bootstrapState = shellState.bootstrap
    val webLoadState = shellState.load

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val serviceCatalog = shellOwner.catalog
    val catalogState by serviceCatalog.state.collectAsStateWithLifecycle()
    val currentEntries by rememberUpdatedState(serviceSessions)
    val voiceConversation =
        remember(settingsRepository, settingsClient, serviceCatalog) {
            VoiceConversation(
                settingsRepository,
                settingsClient,
                serviceCatalog,
                (context.applicationContext as GoModeApplication).phoneNotifications,
            ) { currentEntries }
        }
    val gatewayState by key(voiceConversation) { voiceConversation.state.collectAsStateWithLifecycle() }
    val languageModel = settings.voiceSetup.effectiveLanguageModel
    val beforeVoiceServerSwitch: suspend () -> Unit =
        remember(settingsEdits) {
            {
                if (!settingsEdits.save(voiceEnabled = false, commitURL = true)) {
                    throw IOException("Unable to save settings")
                }
                activeNativeScreen = null
            }
        }
    val deviceSpeech = settings.voiceSetup.deviceSpeech
    val localSelection =
        remember(
            voiceConversation,
            languageModel,
            settings.localLlmModel,
            settings.voiceLanguageTag,
            // The prefilled conversation pins its tool declarations.
            settings.serverTools,
        ) {
            if (languageModel == VoiceLanguageModel.LOCAL_LLM) {
                LocalModelSelection(
                    languageTag = settings.voiceLanguageTag,
                    model = settings.localLlmModel,
                    prepareSetup = { withContext(Dispatchers.Main) { voiceConversation.prepareLocal() } },
                    isCurrent = {
                        val current = settingsRepository.settings.value
                        current.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.LOCAL_LLM &&
                            current.voiceLanguageTag == settings.voiceLanguageTag &&
                            current.localLlmModel == settings.localLlmModel &&
                            current.serverTools == settings.serverTools
                    },
                )
            } else {
                null
            }
        }
    DisposableEffect(localModelOwner, localSelection, voiceCallBusy) {
        if (!voiceCallBusy) localModelOwner.select(localSelection)
        onDispose { if (!voiceCallBusy) localModelOwner.clearSelection(localSelection) }
    }
    val localModelState by key(localModelOwner) { localModelOwner.state.collectAsStateWithLifecycle() }
    val voiceCallController =
        remember(context.applicationContext) {
            TelecomCallController(context.applicationContext, onTelecomEnded = {})
        }
    DisposableEffect(voiceCallController) {
        onDispose { voiceCallController.close() }
    }
    var manualStartup by remember { mutableStateOf<VoiceStartupTiming?>(null) }
    val manualVoiceSession: VoiceSessionController =
        remember(
            settingsRepository,
            voiceConversation,
            beforeVoiceServerSwitch,
            deviceSpeech,
            settings.voiceLanguageTag,
            settings.voiceSetup.deviceSpeechVoice,
            settings.voiceSetup.deviceSpeechRate,
            voiceCallController,
            languageModel,
            settings.localLlmModel,
        ) {
            if (deviceSpeech) {
                DeviceVoiceSession(
                    context.applicationContext,
                    settingsRepository,
                    voiceConversation,
                    languageTag = settings.voiceLanguageTag,
                    issues = voiceIssues,
                    localModelOwner = localModelOwner,
                    callController = voiceCallController,
                    beforeServerSwitch = beforeVoiceServerSwitch,
                    startupTiming = { manualStartup },
                )
            } else {
                VoiceSession(
                    context.applicationContext,
                    settingsRepository,
                    conversation = voiceConversation,
                    languageTag = settings.voiceLanguageTag,
                    issues = voiceIssues,
                    callController = voiceCallController,
                    beforeServerSwitch = beforeVoiceServerSwitch,
                    startupTiming = { manualStartup },
                )
            }
        }
    // VoiceCallOwner feeds the glasses from its own session, including while this shell shows it.
    LaunchedEffect(manualVoiceSession, glassesOwner) {
        followCallOnGlasses(
            flowOf(manualVoiceSession),
            glassesOwner,
            settingsRepository.settings.map { it.showTranscriptOnGlasses },
        )
    }
    DisposableEffect(manualVoiceSession) {
        voiceCallOwner.registerManualSession(manualVoiceSession)
        onDispose {
            manualStartup?.finish(VoiceStartupOutcome.CANCELED)
            voiceCallOwner.unregisterManualSession(manualVoiceSession)
            manualVoiceSession.close()
        }
    }
    val voiceSession = voiceCallSession ?: manualVoiceSession
    val deviceVoiceSession = voiceSession as? DeviceVoiceSession
    val speechLanguageState =
        deviceVoiceSession?.let { session ->
            key(session) { session.speechLanguageState.collectAsStateWithLifecycle().value }
        }
    DisposableEffect(voiceSession) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: Intent?,
                ) {
                    if (intent?.action == VoiceService.ACTION_HANG_UP) {
                        voiceSession.disconnect("notification hang-up")
                    }
                }
            }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(VoiceService.ACTION_HANG_UP),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { context.unregisterReceiver(receiver) }
    }
    val controllerState by key(voiceSession) { voiceSession.state.collectAsStateWithLifecycle() }
    val voiceState =
        when {
            voiceCallBusy && voiceCallSession == null -> {
                controllerState.copy(
                    connectStatus = VoiceConnectStatus(userText(R.string.voice_status_connecting_voice)),
                )
            }

            else -> {
                controllerState
            }
        }
    val voiceIssuesState by voiceIssues.state.collectAsStateWithLifecycle()
    // Above keyguard, only Go Mode's own messages show; provider text, a voice call's included, waits for the unlock.
    val shownIssues = voiceIssuesState.listed.filter { !keyguardLocked || it.key.fixedMessage }
    LaunchedEffect(voiceState.connected) { shellOwner.setVoiceConnected(voiceState.connected) }
    val selectAudioDevice = rememberVoiceAudioSelection(voiceSession, settingsRepository)
    var knownAudioDevices by remember(voiceSession) { mutableStateOf(emptySet<Int>()) }
    LaunchedEffect(voiceSession, voiceState.availableDevices) {
        val previousIds = knownAudioDevices
        val id = preferredVoiceAudioDevice(voiceSession.state, settingsRepository.settings, previousIds)
        knownAudioDevices = voiceState.availableDevices.map { it.id }.toSet()
        if (id != null) voiceSession.selectAudioDevice(id)
        val bluetooth =
            voiceState.availableDevices.firstOrNull {
                it.bluetooth && it.id !in previousIds && (id == null || it.id == id)
            }
        if (bluetooth != null &&
            awaitVoiceAudioSelection(voiceSession.state, voiceSession.issues.state, bluetooth.id)
        ) {
            settingsRepository.updateVoiceAudioDeviceType(bluetooth.type)
        }
    }
    val serviceMonitorState = catalogState[activeKey]?.monitoring ?: ServiceMonitorState()
    var connectAfterMicPermission by remember { mutableStateOf<PendingMicrophoneVoiceStart?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            connectAfterMicPermission?.timing?.finish(VoiceStartupOutcome.CANCELED)
            connectAfterMicPermission = null
        }
    }
    val activity = LocalActivity.current
    var microphoneDenied by rememberSaveable { mutableStateOf(false) }
    var microphoneNeedsSettings by rememberSaveable { mutableStateOf(false) }
    var microphoneHadExplicitDenial by rememberSaveable { mutableStateOf(false) }
    var microphoneWasGranted by rememberSaveable {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val granted =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        if (granted) {
            microphoneDenied = false
            microphoneNeedsSettings = false
            microphoneHadExplicitDenial = false
        } else if (microphoneWasGranted) {
            voiceSession.disconnect("microphone permission revoked")
            microphoneDenied = true
            microphoneNeedsSettings = microphoneHadExplicitDenial &&
                activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
        }
        microphoneWasGranted = granted
    }
    val micPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            val rationale =
                activity != null &&
                    ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
            microphoneWasGranted = granted
            microphoneDenied = !granted
            // A dismissed first prompt also returns false without a rationale. Only a
            // previously observed explicit denial proves that prompting has stopped.
            microphoneNeedsSettings = !granted && microphoneHadExplicitDenial && !rationale
            if (!granted && rationale) microphoneHadExplicitDenial = true
            if (granted) {
                microphoneHadExplicitDenial = false
                if (!voiceCallBusy &&
                    (localSelection != null || bearerStore.authReady.value) &&
                    (activeURL.isBlank() || serviceSession.isFrontendReady)
                ) {
                    val pending = connectAfterMicPermission
                    connectAfterMicPermission = null
                    if (pending?.connectIfCurrent(serviceSession, manualVoiceSession) == true) {
                        observeVoiceStartup(scope, manualVoiceSession, pending.timing)
                    }
                }
            }
            connectAfterMicPermission?.timing?.finish(VoiceStartupOutcome.CANCELED)
            connectAfterMicPermission = null
        }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow
        .collectAsStateWithLifecycle()
    RequestLocalNetworkAccess(
        hasService = settings.services.isNotEmpty(),
        canAsk = lifecycleState.isAtLeast(Lifecycle.State.RESUMED) && !keyguardLocked && !voiceCallBusy,
    )
    val localNetworkSuspects by shellOwner.localNetworkSuspects.collectAsStateWithLifecycle()
    val networkAvailable = shellOwner.network.collectAsStateWithLifecycle().value != null
    val openAppSettings: (() -> Unit)? =
        if (keyguardLocked) {
            null
        } else {
            {
                if (!keyguard.isKeyguardLocked) {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
                    )
                }
            }
        }
    val shellRecovery =
        shellRecoveryState(
            state = shellState,
            networkAvailable = networkAvailable,
            localNetworkHint = activeKey in localNetworkSuspects,
        ).takeIf { activeNativeScreen == null && activeURL.isNotBlank() }
    val voiceSessionActive = voiceState.active
    LaunchedEffect(voiceConversation, gatewayState, catalogState, activeKey, voiceState.connected) {
        if (!voiceCallBusy && gatewayState != null) {
            if (voiceSession.conversationChanged()) {
                voiceSession.endForSignInChange()
                if (localSelection != null) localModelOwner.restartConversation()
            } else if (voiceSessionActive) {
                voiceSession.contextChanged()
            }
        }
    }
    ServiceNotifications(
        serviceCatalog = serviceCatalog,
        activeKey = activeKey,
        serviceVisible =
            activeNativeScreen == null &&
                activeURL.isNotBlank() &&
                shellRecovery == null &&
                (notificationDestination == null || notificationDestination.source == activeKey),
        configuredServices = serviceKeys.toSet().takeIf { settings.loadState == SettingsLoadState.Ready },
        voiceSessionActive = !voiceCallBusy && voiceSessionActive,
        onVoiceNotification = { event ->
            val notification = event.notification
            val line = alertLine(notification.title, notification.text, notification.itemId)
            voiceSession.announce(serverSection(event.label, event.source.serviceID, line))
        },
    )
    val configuredVoiceAvailable =
        (bootstrapState as? ServiceBootstrapState.Ready)
            ?.settings
            ?.webShell
            ?.voiceGateway
            ?.url
            ?.isNotBlank() == true
    val frontendVoiceAvailable =
        activeURL.isBlank() ||
            (frontendReady && authReady && webLoadState == WebShellLoadState.Ready)
    val voiceAvailable =
        voiceCallBusy ||
            voiceSessionActive ||
            (
                frontendVoiceAvailable &&
                    (
                        (localSelection != null && localModelState == LocalModelState.Ready) ||
                            (authReady && configuredVoiceAvailable && shellRecovery == null)
                    )
            )
    val connectVoice = {
        manualStartup?.finish(VoiceStartupOutcome.SUPERSEDED)
        connectAfterMicPermission = null
        val timing = VoiceStartupTiming(VoiceStartupSource.MANUAL)
        manualStartup = timing
        activeNativeScreen = null
        voiceCallOwner.cancel()
        (context.applicationContext as GoModeApplication).glassesVoiceOwner.end("on-screen voice")
        prepareAllPages = true
        // Manual starts are enabled only after these prerequisites.
        // Record checkpoints without adding a second preparation wait.
        timing.enter(VoiceStartupStage.PAGE)
        timing.enter(VoiceStartupStage.SIGN_IN)
        timing.enter(VoiceStartupStage.TOOLS)
        timing.enter(VoiceStartupStage.FRONTEND)
        if ((localSelection != null || bearerStore.authReady.value) &&
            (activeURL.isBlank() || serviceSession.isFrontendReady)
        ) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                timing.enter(VoiceStartupStage.TRANSPORT)
                manualVoiceSession.connect()
                observeVoiceStartup(scope, manualVoiceSession, timing)
            } else {
                timing.enter(VoiceStartupStage.MICROPHONE)
                connectAfterMicPermission =
                    PendingMicrophoneVoiceStart(serviceSession, manualVoiceSession, timing)
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        } else {
            timing.finish(VoiceStartupOutcome.FAILED)
        }
    }
    // Reads the voice call's live state: a glasses gesture can end voice while this shell is stopped and its
    // composed state is stale.
    val disconnectVoice = { reason: String ->
        connectAfterMicPermission?.timing?.finish(VoiceStartupOutcome.CANCELED)
        connectAfterMicPermission = null
        if (voiceCallOwner.state.value.status != VoiceCallStatus.IDLE) {
            voiceCallOwner.cancel()
        } else {
            manualStartup?.finish(VoiceStartupOutcome.CANCELED)
            manualVoiceSession.disconnect(reason)
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val addServiceNotice = stringResource(R.string.glasses_notice_add_service)
    val voiceUnavailableNotice = stringResource(R.string.glasses_notice_voice_unavailable)
    val allowMicrophoneNotice = stringResource(R.string.glasses_notice_allow_microphone)
    val voiceOffNotice = stringResource(R.string.glasses_notice_voice_off)
    // Starts voice, or says on the glasses why it cannot. Leaving Settings discards its drafts, so the callers
    // save them first; see startVoiceWhenReady.
    val startVoice = {
        when {
            activeURL.isBlank() -> {
                glassesOwner.notify(addServiceNotice)
            }

            !voiceAvailable -> {
                glassesOwner.notify(voiceUnavailableNotice)
            }

            else -> {
                connectVoice()
                if (connectAfterMicPermission != null) glassesOwner.notify(allowMicrophoneNotice)
            }
        }
    }
    // Whether startVoice can act on what this composition shows: start voice, or report why it cannot. A loaded
    // service without a gateway has no voice to wait for unless a selected local model can still become ready:
    // one that awaits its download or failed to load cannot.
    val localModelCannotBecomeReady =
        localModelState == LocalModelState.AwaitingDownload || localModelState is LocalModelState.Failed
    val noVoiceRoute =
        bootstrapState is ServiceBootstrapState.Ready &&
            !configuredVoiceAvailable &&
            (localSelection == null || localModelCannotBecomeReady)
    val voiceStartReady =
        settings.loadState == SettingsLoadState.Ready &&
            activeNativeScreen != NativeScreen.Settings &&
            (activeURL.isBlank() || voiceAvailable || shellRecovery != null || noVoiceRoute)
    val currentVoiceStartReady by rememberUpdatedState(voiceStartReady)
    val currentSettings by rememberUpdatedState(settings)
    val currentStartVoice by rememberUpdatedState(startVoice)
    val currentVoiceSession by rememberUpdatedState(manualVoiceSession)
    // Closes Settings as its Back does, then starts voice. A saved language replaces the voice session and a
    // saved address replaces the page, so it waits, at most VOICE_READY_TIMEOUT_MS, for the shell to show the
    // saved settings. Opening Settings again meanwhile withdraws the request; another request changes nothing.
    var voiceStartPending by remember { mutableStateOf(false) }
    val startVoiceWhenReady: suspend () -> Unit = start@{
        if (voiceStartPending) return@start
        voiceStartPending = true
        try {
            if (activeNativeScreen == NativeScreen.Settings) {
                if (!settingsEdits.save(voiceEnabled = true, commitURL = true)) {
                    glassesOwner.notify(
                        (settingsEdits.error ?: userText(R.string.settings_failed_save)).resolve(resources),
                    )
                    return@start
                }
                activeNativeScreen = null
            }
            withTimeoutOrNull(VOICE_READY_TIMEOUT_MS) {
                snapshotFlow {
                    activeNativeScreen == NativeScreen.Settings ||
                        (currentVoiceStartReady && currentSettings == settingsRepository.settings.value)
                }.first { it }
            }
            if (activeNativeScreen != NativeScreen.Settings &&
                !currentVoiceSession.state.value.started &&
                !voiceCallOwner.state.value.status.busy
            ) {
                currentStartVoice()
            }
        } finally {
            voiceStartPending = false
        }
    }
    // The glasses' voice gesture. GlassesVoiceOwner takes it first while no Activity is started.
    val requestVoice: () -> Unit = {
        if (voiceStartPending || activeNativeScreen == NativeScreen.Settings) {
            scope.launch { startVoiceWhenReady() }
        } else {
            startVoice()
        }
    }
    val toggleVoice = {
        // VoiceCallOwner takes the action that ends its call first, also while this shell is stopped.
        if (manualVoiceSession.state.value.started) disconnectVoice("glasses gesture") else requestVoice()
    }
    // VoiceCallOwner takes a mute of its call first.
    val glassesAction = { action: GlassesAction ->
        when (action) {
            GlassesAction.TOGGLE_MUTE -> {
                if (manualVoiceSession.state.value.started) {
                    toggleMute(manualVoiceSession, glassesOwner, context)
                } else {
                    glassesOwner.notify(voiceOffNotice)
                }
            }

            GlassesAction.START_VOICE -> {
                if (!manualVoiceSession.state.value.started) requestVoice()
            }

            GlassesAction.TOGGLE_VOICE -> {
                toggleVoice()
            }
        }
    }
    val currentGlassesAction by rememberUpdatedState(glassesAction)
    LaunchedEffect(glassesOwner) { glassesOwner.actions.collect { currentGlassesAction(it) } }
    // The glasses notification's Talk opens this shell to start voice; see GlassesService. It never ends a
    // session that is already starting.
    LaunchedEffect(talkRequested) {
        if (!talkRequested) return@LaunchedEffect
        withTimeoutOrNull(VOICE_READY_TIMEOUT_MS) {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        }
        startVoiceWhenReady()
        onTalkHandled()
    }
    val density = LocalDensity.current
    val keyboardOpen = WindowInsets.ime.getBottom(density) > 0

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar {
                    Text(
                        text = data.visuals.message,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
    ) { padding ->
        // Apply the IME inset once to the shell. Keep hosted content and native
        // recovery/error controls above the keyboard without duplicate footer insets.
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .imePadding(),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                GoModeContent(
                    settings = settings,
                    settingsRepository = settingsRepository,
                    settingsEdits = settingsEdits,
                    glassesOwner = glassesOwner,
                    activeURL = activeURL,
                    serviceSession = serviceSession,
                    onSetNativeScreen = { if (!keyguard.isKeyguardLocked) activeNativeScreen = it },
                    activeNativeScreen = activeNativeScreen.takeUnless { keyguardLocked },
                    voiceConnected = voiceState.connected,
                    showWhenLocked = showWhenLocked,
                    voiceSessionActive = voiceSessionActive,
                    serviceSessions = serviceSessions.values.toList(),
                    prepareAllPages = prepareAllPages,
                    catalogState = catalogState,
                    onRetryService = serviceCatalog::retry,
                    onAuthInvalidated = {
                        if (!voiceCallBusy && manualVoiceSession.conversationChanged()) {
                            manualVoiceSession.endForSignInChange()
                            if (localSelection != null) localModelOwner.restartConversation()
                        }
                    },
                    localNetworkSuspects = localNetworkSuspects,
                    networkAvailable = networkAvailable,
                    // A page whose load failure the card states hides behind it, so WebView's error page never
                    // shows; so does one that reconnects while the card shows the local network hint.
                    hideActivePage =
                        shellRecovery?.pageFailed == true ||
                            (shellRecovery?.localNetworkHint == true && webLoadState.mayBeLocalNetworkBlock()),
                    // A stated failure is not progress, so no spinner turns behind it.
                    showPageLoading = shellRecovery?.failure == null,
                )
            }
            val cycleApp: () -> Unit = {
                scope.launch {
                    try {
                        if (!settingsEdits.save(!voiceSessionActive, commitURL = true)) {
                            snackbarHostState.showSnackbar(
                                (settingsEdits.error ?: userText(R.string.settings_failed_save)).resolve(resources),
                            )
                            return@launch
                        }
                        activeNativeScreen = null
                        settingsRepository.cycleService()
                    } catch (e: IOException) {
                        snackbarHostState.showSnackbar(
                            UserText
                                .Failure(
                                    R.string.shell_failed_switch_server,
                                    e.describeStorageError(),
                                ).resolve(resources),
                        )
                    }
                }
            }
            shellRecovery?.let { recovery ->
                ShellRecoveryStrip(
                    recovery = recovery,
                    serviceID = serviceSession.key.serviceID,
                    voiceSessionActive = voiceSessionActive,
                    onRetry = {
                        when (recovery.retryTarget) {
                            ShellRecoveryRetryTarget.BOOTSTRAP -> serviceSession.reloadBootstrap()
                            ShellRecoveryRetryTarget.WEB -> serviceSession.reloadWeb()
                            null -> Unit
                        }
                    },
                    onOpenSettings = { if (!keyguard.isKeyguardLocked) activeNativeScreen = NativeScreen.Settings },
                    // The card replaces the voice panel, so it carries the panel's server switch: a service that
                    // cannot load must not trap the user on it.
                    onCycleApp = cycleApp.takeIf { settings.services.size > 1 },
                    onOpenAppSettings = openAppSettings,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            (localModelState as? LocalModelState.Failed)?.let { failure ->
                Column(Modifier.fillMaxWidth().padding(12.dp).testTag("gomode-local-model-error")) {
                    Text(failure.message.text())
                    FilledTonalIconButton(onClick = localModelOwner::retry) {
                        Icon(
                            painterResource(R.drawable.ic_refresh),
                            contentDescription = stringResource(R.string.shell_retry_local_model),
                        )
                    }
                }
            }
            // Settings owns the full screen; elsewhere, keep failures visible even with the keyboard open.
            if (activeURL.isNotBlank() &&
                activeNativeScreen != NativeScreen.Settings &&
                (shownIssues.isNotEmpty() || (!keyboardOpen && (shellRecovery == null || voiceSessionActive)))
            ) {
                VoicePanel(
                    speechRecovery = {
                        if (deviceVoiceSession != null && speechLanguageState != null) {
                            SpeechLanguageRecovery(
                                state = speechLanguageState,
                                languageTag = settings.voiceLanguageTag,
                                active = voiceSessionActive,
                                onDownload = {
                                    if (!keyguard.isKeyguardLocked) deviceVoiceSession.downloadSpeechLanguage()
                                },
                                onCheck = deviceVoiceSession::checkSpeechLanguage,
                                onSettings = {
                                    if (!keyguard.isKeyguardLocked) activeNativeScreen = NativeScreen.Settings
                                },
                            )
                        }
                    },
                    microphoneRecovery =
                        if (microphoneDenied) {
                            MicrophonePermissionRecovery(
                                onRequest =
                                    if (microphoneNeedsSettings) {
                                        null
                                    } else {
                                        {
                                            if (!keyguard.isKeyguardLocked) {
                                                connectAfterMicPermission?.timing?.finish(VoiceStartupOutcome.CANCELED)
                                                connectAfterMicPermission = null
                                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                            }
                                        }
                                    },
                            )
                        } else {
                            null
                        },
                    showUsageStats = settings.showUsageStats,
                    glassesConnected = glassesState.link is GlassesLink.Connected,
                    voiceState = voiceState,
                    voiceEnabled = voiceAvailable,
                    onConnect = connectVoice,
                    onDisconnect = { disconnectVoice("user hang-up") },
                    onSelectMicrophoneMode = { voiceSession.setMicrophoneMode(it) },
                    onSelectDevice = selectAudioDevice,
                    onOpenSettings = { if (!keyguard.isKeyguardLocked) activeNativeScreen = NativeScreen.Settings },
                    onCycleApp = cycleApp,
                    canCycleApps = settings.services.size > 1,
                    issues = shownIssues,
                    onOpenAppSettings = openAppSettings,
                    onDismissIssues = {
                        val keys = shownIssues.map { it.key }
                        voiceCallOwner.dismissIssues(keys)
                        if (voiceCallState.status == VoiceCallStatus.FAILED) voiceCallOwner.cancel()
                        voiceIssues.resolve(*keys.toTypedArray())
                    },
                    serviceReconnect =
                        serviceMonitorState.retryReason?.let {
                            ServiceReconnectDetail(
                                serviceLabel = catalogState[activeKey]?.label,
                                reason = it.causeText(resources),
                            )
                        },
                )
            }
        }
    }
}

// Both native call controls and the hosted shell persist only confirmed route selections.
@Composable
internal fun rememberVoiceAudioSelection(
    session: VoiceSessionController?,
    settingsRepository: SettingsRepository,
): (Int) -> Unit {
    val scope = rememberCoroutineScope()
    var selectionJob by remember(session) { mutableStateOf<Job?>(null) }
    DisposableEffect(session) {
        onDispose { selectionJob?.cancel() }
    }
    return select@{ id ->
        val current = session ?: return@select
        val device =
            current.state.value.availableDevices
                .firstOrNull { it.id == id } ?: return@select
        selectionJob?.cancel()
        current.selectAudioDevice(id)
        selectionJob =
            scope.launch {
                if (awaitVoiceAudioSelection(current.state, current.issues.state, id)) {
                    settingsRepository.updateVoiceAudioDeviceType(device.type)
                }
            }
    }
}

// Save only confirmed user choices. A failed request leaves both the saved preference and route problem intact.
internal suspend fun awaitVoiceAudioSelection(
    states: StateFlow<VoiceState>,
    issues: StateFlow<VoiceIssuesState>,
    deviceId: Int,
): Boolean {
    val (state, routeFailed) =
        combine(states, issues) { state, issues ->
            state to (issues.message(VoiceIssueKey.AUDIO_ROUTE) != null)
        }.first { (state, routeFailed) ->
            !state.audioSwitching &&
                (
                    state.selectedDeviceId == deviceId ||
                        routeFailed ||
                        state.availableDevices.none { device -> device.id == deviceId }
                )
        }
    return state.selectedDeviceId == deviceId && !routeFailed
}

// Restore a saved output type against the currently available pre-call or live endpoints.
internal suspend fun preferredVoiceAudioDevice(
    states: StateFlow<VoiceState>,
    settings: StateFlow<SettingsState>,
    previousIds: Set<Int>,
): Int? {
    val loadedSettings = settings.first { it.loadState == SettingsLoadState.Ready }
    // A list change can arrive while Telecom rejects route requests. Wait once; do not retry routing errors.
    val state = states.first { !it.audioSwitching }
    val preferred =
        state.availableDevices.firstOrNull { it.bluetooth && it.id !in previousIds }
            ?: state.availableDevices.firstOrNull { it.type == loadedSettings.voiceAudioDeviceType }
    return preferred?.id?.takeIf { it != state.selectedDeviceId }
}

internal suspend fun fetchBootstrapState(
    activeURL: String,
    settingsClient: ServiceSettingsClient,
): ServiceBootstrapState =
    try {
        val serviceSettings = settingsClient.fetch(activeURL)
        val compatibilityError = serviceSettings.compatibilityError()
        if (compatibilityError == null) {
            ServiceBootstrapState.Ready(serviceSettings)
        } else {
            ServiceBootstrapState.Error(ErrorDescription(ErrorCause.INCOMPATIBLE, compatibilityError))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: SerializationException) {
        ServiceBootstrapState.Unvalidated(e.describeServiceFailure())
    } catch (e: IllegalArgumentException) {
        ServiceBootstrapState.Error(ErrorDescription(ErrorCause.INVALID_ADDRESS, e.message))
    } catch (e: ServiceSettingsException) {
        ServiceBootstrapState.Unvalidated(e.describeServiceFailure(), transient = e.isTransient)
    } catch (e: IOException) {
        ServiceBootstrapState.Unvalidated(e.describeServiceFailure(), transient = true)
    }

@Composable
private fun GoModeContent(
    settings: SettingsState,
    settingsRepository: SettingsRepository,
    settingsEdits: SettingsEdits,
    glassesOwner: GlassesOwner,
    activeURL: String,
    serviceSession: ServiceShellSession,
    activeNativeScreen: NativeScreen?,
    onSetNativeScreen: (NativeScreen?) -> Unit,
    voiceConnected: Boolean,
    showWhenLocked: Boolean,
    voiceSessionActive: Boolean,
    serviceSessions: List<ServiceShellSession>,
    prepareAllPages: Boolean,
    catalogState: Map<ServiceShellKey, CatalogService>,
    onRetryService: (ServiceShellKey) -> Unit,
    onAuthInvalidated: () -> Unit,
    // The services whose failure gets the local network hint; see ServiceShellOwner.localNetworkSuspects.
    localNetworkSuspects: Set<ServiceShellKey>,
    networkAvailable: Boolean,
    // The recovery card names a possible local network block; the page's own error would hide that cause.
    hideActivePage: Boolean,
    showPageLoading: Boolean,
) {
    val entryStates =
        serviceSessions.associateWith { entry ->
            key(entry) { entry.state.collectAsStateWithLifecycle().value }
        }
    val authReadiness =
        serviceSessions.associateWith { entry ->
            key(entry.bearerStore) {
                entry.bearerStore.authReady
                    .collectAsStateWithLifecycle()
                    .value
            }
        }
    // The card and the shell's recovery card read one classification: the page's or voice settings' failure,
    // else the catalog's.
    val failures =
        entryStates.mapValues { (entry, state) ->
            (state.failure ?: catalogState[entry.key]?.error)?.onNetwork(networkAvailable)
        }
    val retryTargets =
        serviceSessions.associateWith { entry ->
            serviceRetryTarget(
                entryStates.getValue(entry),
                failures[entry],
                authReadiness.getValue(entry),
                catalogState[entry.key]?.readiness,
            )
        }
    val serviceStatus =
        entryStates.entries.associate { (entry, state) ->
            val failure = failures[entry]
            entry.key.serviceID to
                ServiceStatus(
                    readiness = catalogState[entry.key]?.readiness?.label,
                    failure = failure,
                    localNetworkHint = failure != null && entry.key in localNetworkSuspects,
                    retryLabel = retryTargets[entry]?.label,
                    needsAttention = state.attentionRequired,
                )
        }
    val bearerStore = serviceSession.bearerStore
    when {
        activeNativeScreen == NativeScreen.Glasses -> {
            GlassesScreen(
                owner = glassesOwner,
                onNavigateBack = { onSetNativeScreen(NativeScreen.Settings) },
                onOpenInputs = { onSetNativeScreen(NativeScreen.GlassesInputs) },
            )
        }

        activeNativeScreen == NativeScreen.GlassesInputs -> {
            GlassesInputsScreen(
                owner = glassesOwner,
                onNavigateBack = { onSetNativeScreen(NativeScreen.Glasses) },
            )
        }

        activeURL.isBlank() || activeNativeScreen == NativeScreen.Settings -> {
            SettingsScreen(
                settings = settings,
                settingsRepository = settingsRepository,
                edits = settingsEdits,
                serviceSettings = (entryStates[serviceSession]?.bootstrap as? ServiceBootstrapState.Ready)?.settings,
                voiceSessionActive = voiceSessionActive,
                serviceStatus = serviceStatus,
                onRetryService = { id ->
                    serviceSessions.firstOrNull { it.key.serviceID == id }?.let { entry ->
                        when (retryTargets[entry]) {
                            ServiceRetryTarget.BOOTSTRAP -> entry.reloadBootstrap()
                            ServiceRetryTarget.CATALOG -> onRetryService(entry.key)
                            ServiceRetryTarget.PAGE -> entry.reloadWeb()
                            null -> Unit
                        }
                    }
                },
                onDone = { onSetNativeScreen(null) },
                onOpenGlasses = { onSetNativeScreen(NativeScreen.Glasses) },
                bearerTokenFor = bearerStore::tokenFor,
                bearerToken = key(bearerStore) { bearerStore.token.collectAsStateWithLifecycle().value },
                authEpoch = key(bearerStore) { bearerStore.authEpoch.collectAsStateWithLifecycle().value },
            )
        }
    }
    serviceSessions.forEach { entry ->
        key(entry) {
            val entryState by entry.state.collectAsStateWithLifecycle()
            val selected = entry === serviceSession && activeNativeScreen == null && activeURL.isNotBlank()
            // Voice preparation leaves a discarded page alone: its declarations and cookie access serve
            // the call, and a frontend tool call rebuilds it.
            LaunchedEffect(entry, selected, prepareAllPages) {
                if (selected || (prepareAllPages && entry.state.value.load != WebShellLoadState.Discarded)) {
                    entry.requestPage()
                }
            }
            if ((entryState.pageRequested || selected) &&
                entry.key.url.isNotBlank() &&
                entryState.bootstrap !is ServiceBootstrapState.Error
            ) {
                key(entryState.webViewGeneration) {
                    WebShellScreen(
                        voiceConnected = voiceConnected,
                        showWhenLocked = showWhenLocked,
                        visible = selected && !hideActivePage,
                        showLoading = showPageLoading,
                        reloadToken = entryState.webReloadToken,
                        serviceSession = entry,
                        onSharedAuthInvalidated = onAuthInvalidated,
                        onAuthInvalidated = onAuthInvalidated,
                    )
                }
            }
        }
    }
}

internal enum class ServiceRetryTarget(
    @param:StringRes val label: Int,
) {
    BOOTSTRAP(R.string.shell_retry_settings),
    CATALOG(R.string.shell_retry_connection),
    PAGE(R.string.shell_reload_page),
}

/** No retry shows for a [failure] whose cause a retry cannot clear. */
internal fun serviceRetryTarget(
    state: ServiceShellState,
    failure: ErrorDescription?,
    authReady: Boolean,
    readiness: ServiceReadiness?,
): ServiceRetryTarget? =
    when {
        failure?.cause?.retry == false -> null

        state.bootstrap !is ServiceBootstrapState.Ready -> ServiceRetryTarget.BOOTSTRAP

        // A page never loaded or discarded loads when its server is selected, so Settings offers no button for it.
        !state.pageRequested && state.load != WebShellLoadState.Ready -> null

        state.load != WebShellLoadState.Ready || !authReady -> ServiceRetryTarget.PAGE

        readiness != null && readiness != ServiceReadiness.READY -> ServiceRetryTarget.CATALOG

        else -> null
    }

internal enum class ShellRecoveryRetryTarget {
    BOOTSTRAP,
    WEB,
}

/**
 * The shell's recovery card: a [summary] that states the cause of a [failure] or the progress of a reconnect,
 * the raw [detail] behind Details, and a [retryTarget] only where a retry can succeed. A [localNetworkHint]
 * names missing local network access as a possible cause on its own line, which opens Android's settings for
 * the app.
 */
internal data class ShellRecoveryState(
    val summary: UserText,
    val failure: ErrorDescription?,
    val retryTarget: ShellRecoveryRetryTarget?,
    val pageFailed: Boolean = false,
    val localNetworkHint: Boolean = false,
)

/**
 * The failure that [state] shows, which the service's card in Settings states too, then a page that reconnects.
 * A failure's retry reloads what failed: the page when its load failed ([ShellRecoveryState.pageFailed]), else
 * the voice settings.
 * [localNetworkHint] marks a service in ServiceShellOwner.localNetworkSuspects.
 */
internal fun shellRecoveryState(
    state: ServiceShellState,
    networkAvailable: Boolean,
    localNetworkHint: Boolean,
): ShellRecoveryState? {
    val failure = state.failure?.onNetwork(networkAvailable)
    return when {
        failure != null -> {
            val pageFailed = state.load is WebShellLoadState.Failed
            val target = if (pageFailed) ShellRecoveryRetryTarget.WEB else ShellRecoveryRetryTarget.BOOTSTRAP
            ShellRecoveryState(
                summary = failure.serviceText(),
                failure = failure,
                retryTarget = target.takeIf { failure.cause.retry },
                pageFailed = pageFailed,
                // The suspects follow the state asynchronously, so the shown failure must still qualify.
                localNetworkHint = localNetworkHint && state.mayBeLocalNetworkBlock(),
            )
        }

        state.load is WebShellLoadState.Reconnecting -> {
            ShellRecoveryState(
                summary = userText(R.string.shell_reconnecting),
                failure = null,
                retryTarget = null,
            )
        }

        else -> {
            null
        }
    }
}

@Composable
internal fun ShellRecoveryStrip(
    recovery: ShellRecoveryState,
    serviceID: String,
    voiceSessionActive: Boolean,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    // Null when there is no other service to switch to.
    onCycleApp: (() -> Unit)?,
    // Null leaves the hint as plain text, as above keyguard, where Android's settings cannot open.
    onOpenAppSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Surface(modifier = modifier.testTag("gomode-shell-recovery"), tonalElevation = 4.dp) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                recovery.summary.text(),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.testTag("gomode-shell-recovery-cause"),
            )
            if (recovery.localNetworkHint) {
                LocalNetworkHint(onOpenAppSettings, Modifier.testTag("gomode-shell-local-network-hint"))
            }
            Text(
                stringResource(
                    when {
                        voiceSessionActive -> R.string.shell_voice_remains_connected
                        recovery.failure?.cause?.recovers == false -> R.string.shell_voice_unavailable
                        else -> R.string.shell_voice_unavailable_until_reconnect
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            recovery.failure?.let {
                FailureDetails(
                    it.details(),
                    listOf(it.cause, serviceID),
                    tag = "gomode-shell-details",
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                recovery.retryTarget?.let {
                    FilledTonalIconButton(onClick = onRetry, modifier = Modifier.testTag("gomode-shell-retry")) {
                        Icon(
                            painterResource(R.drawable.ic_refresh),
                            contentDescription = stringResource(R.string.shell_retry_service),
                        )
                    }
                }
                IconButton(onClick = onOpenSettings, modifier = Modifier.testTag("gomode-shell-open-settings")) {
                    Icon(
                        painterResource(R.drawable.ic_settings),
                        contentDescription = stringResource(R.string.shell_settings),
                    )
                }
                onCycleApp?.let {
                    IconButton(onClick = it, modifier = Modifier.testTag("gomode-shell-next-app")) {
                        Icon(
                            painterResource(R.drawable.ic_swap_horiz),
                            contentDescription = stringResource(R.string.shell_next_server),
                        )
                    }
                }
            }
        }
    }
}

// One delivery gate also covers alerts queued while Android requests permission.
@Composable
internal fun ServiceNotifications(
    serviceCatalog: ServiceCatalog,
    activeKey: ServiceShellKey,
    serviceVisible: Boolean,
    voiceSessionActive: Boolean,
    configuredServices: Set<ServiceShellKey>?,
    onVoiceNotification: (CatalogNotification) -> Unit,
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val notificationPublisher = remember(context) { ServiceNotificationPublisher(context.applicationContext) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        // New intents arrive before resume, even when Compose still shows the prior service.
        val pendingSource = activity?.intent?.let(ServiceNotificationPublisher::destination)?.source
        if (serviceVisible && (pendingSource == null || pendingSource == activeKey)) {
            notificationPublisher.dismissService(activeKey)
        }
    }
    LaunchedEffect(activeKey, serviceVisible) {
        if (serviceVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            notificationPublisher.dismissService(activeKey)
        }
    }
    LaunchedEffect(serviceCatalog, configuredServices) {
        val configured = configuredServices ?: return@LaunchedEffect
        serviceCatalog.state.collect { services ->
            notificationPublisher.reconcile(configured.associateWith { services[it] })
        }
    }

    val suppressNotification by rememberUpdatedState<(CatalogNotification) -> Boolean> { notification ->
        val selectedService = notification.source == activeKey
        // Read lifecycle at delivery time, including after the permission dialog closes.
        (serviceVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && selectedService) ||
            voiceSessionActive
    }
    var notificationPermissionPending by remember { mutableStateOf(false) }
    var pendingNotifications by remember { mutableStateOf(emptyList<CatalogNotification>()) }
    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            // Recheck visibility and voice state for alerts queued before the permission prompt.
            if (granted) {
                pendingNotifications
                    .mapNotNull(serviceCatalog::notificationForDelivery)
                    .filterNot(suppressNotification)
                    .forEach { notificationPublisher.publish(it.source, it.label, it.notification) }
            }
            pendingNotifications = emptyList()
            notificationPermissionPending = false
        }
    val keyguardLocked = rememberKeyguardLocked()
    val lifecycleState by lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    LaunchedEffect(keyguardLocked, lifecycleState, pendingNotifications, notificationPermissionPending) {
        if (!keyguardLocked &&
            pendingNotifications.isNotEmpty() &&
            !notificationPermissionPending &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        ) {
            notificationPermissionPending = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val deliverVoiceNotification by rememberUpdatedState(onVoiceNotification)
    val voiceReceivesNotifications by rememberUpdatedState(voiceSessionActive)
    LaunchedEffect(serviceCatalog) {
        serviceCatalog.notifications.collect { event ->
            val notification = serviceCatalog.notificationForDelivery(event) ?: return@collect
            if (voiceReceivesNotifications) {
                deliverVoiceNotification(notification)
            } else if (!suppressNotification(notification)) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPublisher.publish(notification.source, notification.label, notification.notification)
                } else {
                    pendingNotifications = (pendingNotifications + notification).takeLast(64)
                }
            }
        }
    }
}

// A visible service can remain resumed over keyguard; observe unlock independently of resume events.
@Composable
private fun rememberKeyguardLocked(): Boolean {
    val keyguard = LocalContext.current.getSystemService(KeyguardManager::class.java)
    var locked by remember(keyguard) { mutableStateOf(keyguard.isKeyguardLocked) }
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(keyguard) {
        val job =
            scope.launch {
                while (isActive) {
                    locked = keyguard.isKeyguardLocked
                    delay(250)
                }
            }
        onPauseOrDispose { job.cancel() }
    }
    return locked
}
