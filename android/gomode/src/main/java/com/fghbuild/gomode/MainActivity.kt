// Hosts the ordinary shell, authorized voice calls, the glasses notification's Talk, and notification navigation.
package com.fghbuild.gomode

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.errors.text
import com.fghbuild.gomode.glasses.GlassesService
import com.fghbuild.gomode.service.ServiceNotificationDestination
import com.fghbuild.gomode.service.ServiceNotificationPublisher
import com.fghbuild.gomode.ui.GoModeApp
import com.fghbuild.gomode.ui.LocalNetworkHint
import com.fghbuild.gomode.ui.rememberVoiceAudioSelection
import com.fghbuild.gomode.ui.theme.GoModeTheme
import com.fghbuild.gomode.voice.AudioDevicePicker
import com.fghbuild.gomode.voice.TranscriptLog
import com.fghbuild.gomode.voice.VoiceCallState
import com.fghbuild.gomode.voice.VoiceCallStatus
import com.fghbuild.gomode.voice.VoiceIssueKey
import com.fghbuild.gomode.voice.VoiceState
import com.fghbuild.gomode.voice.failureMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var notificationDestination by mutableStateOf<ServiceNotificationDestination?>(null)
    private var modelDownloadRequested by mutableStateOf(false)

    // Set by the glasses notification's Talk until the shell handles it: it starts voice, or reports why it
    // cannot. See GlassesService.isTalkRequest.
    private var talkRequested by mutableStateOf(false)
    private val voiceCallOwner get() = (application as GoModeApplication).voiceCallOwner
    private val callAttachment = Any()
    private var callRequest: String? = null
    private var lockedCall by mutableStateOf(false)
    private var startingCall by mutableStateOf(false)
    private var showServiceOnLockScreen by mutableStateOf(false)
    private var userLeft = false

    // Whether the display was on since the last resume. A call screen can resume, and be covered, before the
    // display that it turns on is on.
    private var displayWasOn = false

    // Whether the display went off, by the power button or its timeout, while this screen was in front.
    private var sleptInFront = false
    private val displayOn get() = getSystemService(PowerManager::class.java).isInteractive

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A restored screen repeats nothing: showIntent can have moved it above a picker, off its task's root.
        if (savedInstanceState == null && repeatsShownTask()) {
            finish()
            return
        }
        enableEdgeToEdge()
        attachCallRequest(
            intent.getStringExtra(EXTRA_CALL_REQUEST) ?: savedInstanceState?.getString(EXTRA_CALL_REQUEST),
        )
        if (savedInstanceState?.getBoolean("notificationHandled") != true) {
            notificationDestination = ServiceNotificationPublisher.destination(intent)
        }
        if (savedInstanceState?.getBoolean("modelDownloadHandled") != true) {
            modelDownloadRequested = intent.getBooleanExtra(EXTRA_MODEL_DOWNLOAD, false)
        }
        talkRequested =
            savedInstanceState?.let(GlassesService::restoreTalkRequest) ?: GlassesService.isTalkRequest(intent)
        val shellOwner = (application as GoModeApplication).serviceShellOwner
        setContent {
            GoModeTheme {
                when {
                    lockedCall && !showServiceOnLockScreen -> {
                        val state by voiceCallOwner.state.collectAsStateWithLifecycle()
                        val session by voiceCallOwner.session.collectAsStateWithLifecycle()
                        val voiceState = session?.state?.collectAsStateWithLifecycle()?.value ?: VoiceState()
                        // The call's own list: its route problems are Go Mode's fixed text.
                        val issues =
                            session
                                ?.issues
                                ?.state
                                ?.collectAsStateWithLifecycle()
                                ?.value
                        LockedCall(
                            state = state,
                            voiceState = voiceState,
                            audioProblem = issues?.message(VoiceIssueKey.AUDIO_ROUTE)?.text(),
                            onSelectDevice = rememberVoiceAudioSelection(session, shellOwner.settingsRepository),
                            onEnd = { voiceCallOwner.cancel(state.identity) },
                        )
                    }

                    startingCall -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }

                    else -> {
                        GoModeApp(
                            shellOwner = shellOwner,
                            showWhenLocked = showServiceOnLockScreen,
                            notificationDestination = notificationDestination,
                            onNotificationHandled = { handled ->
                                if (notificationDestination == handled) {
                                    notificationDestination = null
                                    setIntent(Intent(this, MainActivity::class.java))
                                }
                            },
                            localModelOwner = (application as GoModeApplication).localModelOwner,
                            glassesOwner = (application as GoModeApplication).glassesOwner,
                            modelDownloadRequested = modelDownloadRequested,
                            onModelDownloadHandled = { modelDownloadRequested = false },
                            talkRequested = talkRequested,
                            onTalkHandled = { talkRequested = false },
                        )
                    }
                }
                SideEffect { window.decorView.visibility = View.VISIBLE }
            }
        }
        lifecycleScope.launch {
            // Revoke the window grant even while this Activity is paused or the display is asleep.
            combine(voiceCallOwner.state, shellOwner.settingsRepository.settings) { _, _ -> Unit }
                .collect { updateCallSurface() }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                // Keyguard dismissal can settle after resume or its unlock broadcast.
                while (isActive) {
                    if (displayOn) displayWasOn = true
                    updateCallSurface()
                    delay(250)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        attachCallRequest(intent.getStringExtra(EXTRA_CALL_REQUEST))
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) startCall()
        notificationDestination = ServiceNotificationPublisher.destination(intent)
        modelDownloadRequested = intent.getBooleanExtra(EXTRA_MODEL_DOWNLOAD, false)
        if (GlassesService.isTalkRequest(intent)) talkRequested = true
    }

    // Keep the current screen and its edits when Android changes appearance.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        theme.rebase()
        window.setBackgroundDrawableResource(R.color.gomode_paper)
        enableEdgeToEdge()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("notificationHandled", notificationDestination == null)
        outState.putBoolean("modelDownloadHandled", !modelDownloadRequested)
        GlassesService.saveTalkRequest(outState, talkRequested)
        outState.putString(EXTRA_CALL_REQUEST, callRequest)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        userLeft = false
        displayWasOn = displayOn
        startCall()
    }

    override fun onPause() {
        super.onPause()
        sleptInFront = displayWasOn && !displayOn
    }

    // Android skips this when an Activity starts with FLAG_ACTIVITY_NO_USER_ACTION, as call screens do. It
    // does call this when it pauses a screen that it just started with the display off, which no user left.
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        userLeft = displayOn
    }

    override fun onStop() {
        super.onStop()
        val covered = !userLeft && !sleptInFront && !isFinishing && !isChangingConfigurations
        if (!covered || !voiceCallOwner.returnsToFront()) return
        Log.i("GoModeCall", "Another screen covered the voice call; returning to the front")
        startActivity(showIntent(this))
    }

    override fun onDestroy() {
        voiceCallOwner.detach(callRequest, callAttachment, isChangingConfigurations)
        super.onDestroy()
    }

    // When something other than the launcher icon started the task, such as a notification, Android answers the
    // icon with a second screen on top of it. Both screens would act on one glasses gesture and start two calls.
    // Closing the new one shows the task as the user left it, with any file picker still open.
    private fun repeatsShownTask() =
        !isTaskRoot && intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)

    private fun attachCallRequest(identity: String?) {
        // MainActivity is exported. The nonce only attaches authority already granted
        // by call redirection in this process; arbitrary intents cannot start voice.
        intent.removeExtra(EXTRA_CALL_REQUEST)
        if (!voiceCallOwner.attach(identity, callAttachment)) return
        callRequest = identity
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val hideHostedContent = locked && !lockedCall
        lockedCall = locked
        val settings = (application as GoModeApplication).settingsRepository.settings.value
        showServiceOnLockScreen = settings.loadState == SettingsLoadState.Ready && settings.showServiceOnLockScreen
        startingCall = true
        // A warm shell may still contain hosted pixels until Compose applies its
        // locked surface. Hide those before making this window eligible above keyguard.
        if (hideHostedContent) window.decorView.visibility = View.INVISIBLE
        setShowWhenLocked(lockedCall || showServiceOnLockScreen)
        setTurnScreenOn(lockedCall)
    }

    private fun startCall() {
        callRequest?.let { voiceCallOwner.start(it, callAttachment) }
        updateCallSurface()
    }

    private fun updateCallSurface() {
        val state = voiceCallOwner.state.value
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val wasAboveKeyguard = lockedCall || showServiceOnLockScreen
        val wasShowingService = showServiceOnLockScreen
        if (lockedCall && !locked) {
            lockedCall = false
            setTurnScreenOn(false)
        }
        val settings = (application as GoModeApplication).settingsRepository.settings.value
        showServiceOnLockScreen = voiceCallOwner.isBusy &&
            settings.loadState == SettingsLoadState.Ready &&
            settings.showServiceOnLockScreen
        if (locked && wasShowingService && !showServiceOnLockScreen) window.decorView.visibility = View.INVISIBLE
        if (state.status == VoiceCallStatus.IDLE) {
            lockedCall = false
            setTurnScreenOn(false)
        }
        updateCallStartup(state)
        val aboveKeyguard = lockedCall || showServiceOnLockScreen
        if (wasAboveKeyguard != aboveKeyguard) {
            if (locked && !aboveKeyguard) window.decorView.visibility = View.INVISIBLE
            setShowWhenLocked(aboveKeyguard)
        }
    }

    private fun updateCallStartup(state: VoiceCallState) {
        val identity = callRequest ?: return
        if (state.identity != identity ||
            state.status == VoiceCallStatus.IDLE ||
            state.status == VoiceCallStatus.FAILED
        ) {
            startingCall = false
            // A call refused at the dial has failed before this screen shows; startCall then still removes its
            // notification, which brings this screen above a screensaver.
            val shown = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (state.identity == identity && state.status == VoiceCallStatus.FAILED && (lockedCall || !shown)) return
            lockedCall = false
            setTurnScreenOn(false)
            callRequest = null
        } else if ((!lockedCall || showServiceOnLockScreen) &&
            voiceCallOwner.releaseToShell(identity, callAttachment)
        ) {
            callRequest = null
            startingCall = false
        }
    }

    companion object {
        internal const val EXTRA_CALL_REQUEST = "call_request"
        internal const val EXTRA_MODEL_DOWNLOAD = "model_download"

        /** Shows the screen that is already open, even under another app's screen in its task, or opens one. */
        internal fun showIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
    }
}

// Keep hosted content behind keyguard while exposing the current call and its audio controls.
@Composable
internal fun LockedCall(
    state: VoiceCallState,
    voiceState: VoiceState,
    audioProblem: String?,
    onSelectDevice: (Int) -> Unit,
    onEnd: () -> Unit,
) {
    val failed = state.status == VoiceCallStatus.FAILED
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), contentAlignment = Alignment.Center) {
            ElevatedCard(Modifier.widthIn(max = 360.dp).fillMaxWidth().semantics { testTagsAsResourceId = true }) {
                Column(
                    Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.labelLarge)
                    Text(
                        state.serverName,
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        when (state.status) {
                            VoiceCallStatus.CONNECTED -> stringResource(R.string.call_screen_connected)
                            VoiceCallStatus.FAILED -> state.failureMessage(LocalContext.current)
                            else -> stringResource(R.string.state_connecting_voice)
                        },
                        modifier = Modifier.testTag("call_screen_status"),
                        textAlign = TextAlign.Center,
                    )
                    // Above keyguard Android's settings cannot open, so the hint is plain text.
                    if (failed && state.localNetworkHint) {
                        LocalNetworkHint(onOpenAppSettings = null)
                    }
                    if (voiceState.availableDevices.isNotEmpty() ||
                        voiceState.transcript.isNotEmpty() ||
                        audioProblem != null
                    ) {
                        Column(
                            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (voiceState.availableDevices.isNotEmpty()) {
                                Text(stringResource(R.string.label_audio), style = MaterialTheme.typography.labelLarge)
                                AudioDevicePicker(
                                    devices = voiceState.availableDevices,
                                    selectedDeviceId = voiceState.selectedDeviceId,
                                    switching = voiceState.audioSwitching,
                                    onSelect = onSelectDevice,
                                )
                            }
                            audioProblem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            if (voiceState.transcript.isNotEmpty() || voiceState.transcriptDraft != null) {
                                Text(
                                    stringResource(R.string.label_transcript),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                TranscriptLog(
                                    entries = voiceState.transcript,
                                    draft = voiceState.transcriptDraft,
                                    modifier = Modifier.fillMaxWidth().testTag("gomode-voice-transcript"),
                                )
                            }
                        }
                    }
                    Button(
                        onClick = onEnd,
                        modifier = Modifier.fillMaxWidth().testTag("call_screen_end"),
                        colors =
                            if (failed) {
                                ButtonDefaults.buttonColors()
                            } else {
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                )
                            },
                    ) {
                        Icon(
                            painterResource(if (failed) R.drawable.ic_close else R.drawable.ic_call_end),
                            contentDescription = null,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                        Text(stringResource(if (failed) R.string.call_screen_dismiss else R.string.action_end_voice))
                    }
                }
            }
        }
    }
}
