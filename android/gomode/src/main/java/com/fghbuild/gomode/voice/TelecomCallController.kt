// Android Telecom self-managed call controller.
//
// Every voice session registers as an AndroidX Core-Telecom self-managed audio call, so a car or
// headset hang-up requests a Telecom disconnect. Go Mode keeps its voice overlay and never becomes
// the default dialer; Android provides Bluetooth HFP, automotive, audio-route, and call-concurrency
// integration. MediaSession and SCO broadcasts report media buttons and routing, not call control,
// so SCO teardown ends voice only when Telecom does not own the call.
//
// The controller registers capabilities during app setup, never during a call, and declares
// MANAGE_OWN_CALLS. It adds an outgoing audio-only call with non-sensitive display metadata and an
// app-owned URI scheme when voice starts, sets it active once the voice data channel is ready, and
// ends it on a Telecom or overlay hang-up. A rejected or unavailable Telecom call is a voice setup
// error. One teardown owner serves the overlay and Telecom, so duplicate or late callbacks are
// harmless. A user hang-up is a local disconnect; a WebRTC or server failure is a remote or error
// disconnect, and recovery runs only while the call is active. There is no hold: when Telecom
// yields to a cellular or VoIP call, voice ends with an error naming it. The foreground service posts a
// Notification.CallStyle.
//
// Audio routing uses Core-Telecom's live endpoints during a call. When AOSP Telecom drops initial
// endpoint callbacks on call setup, the controller falls back to Core-Telecom's
// AudioManager-backed starting endpoints until live Telecom endpoints arrive.
//
// Unit tests use a fake adapter at the Telecom boundary. HFP implementations vary and an emulator
// cannot validate them; on a Bluetooth headset and the target car, verify that a hang-up ends
// WebRTC, microphone, foreground call state, and overlay; that ending voice from the overlay clears
// the remote call UI; that endpoint switches work during voice; and that a cellular call ends
// voice. Capture GoModeVoiceSession, Telecom, and Bluetooth logs for failures.
package com.fghbuild.gomode.voice

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.ParcelUuid
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.userText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors

private const val TAG = "GoModeTelecom"

/**
 * TelecomCallController registers Go Mode voice sessions with Android Telecom
 * as audio-only self-managed calls. A car or headset hang-up arrives through the
 * callback passed to [start]; Go Mode never infers hang-up from SCO teardown.
 */
internal class TelecomCallController(
    private val context: Context,
    private val onTelecomEnded: () -> Unit,
) : VoiceCallController {
    private val callsManager = CallsManager(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var controlScope: CallControlScope? = null
    private var addCallJob: Job? = null
    private var startingEndpointsJob: Job? = null
    private var disconnectJob: Job? = null
    private var endpointUpdatesJob: Job? = null
    private var endedByTelecom = false
    private val _audioState = MutableStateFlow(CallAudioState())
    override val audioState = _audioState.asStateFlow()
    private val endpointIds = mutableMapOf<ParcelUuid, Int>()
    private var endpoints: List<CallEndpointCompat> = emptyList()
    private val liveCurrentEndpoint = MutableStateFlow<CallEndpointCompat?>(null)
    private var startingEndpoints: List<CallEndpointCompat> = emptyList()
    private var preferredEndpoint: CallEndpointCompat? = null

    // Identifies the live call so callbacks from a released call are ignored.
    private var callGeneration = 0L
    private var activeCall = 0L
    private var activeServerID: String? = null
    private var disconnectCallback: ((UserText?) -> Unit)? = null
    override val isStarted: Boolean get() = activeCall != 0L

    // Android's audio mode and communication device during a call, which the route hold follows and the
    // log records. Telecom's endpoint callbacks report its intent: in a Pixel 11 Pro car call on Android
    // 17, the current endpoint was the car 2 s before AudioManager moved the communication device off
    // the earpiece, while the redirected cellular call's session still applied MODE_IN_CALL.
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val callAudioRoute = (context.applicationContext as GoModeApplication).callAudioRoute
    private var routeWatchStart = 0L
    private val audioMode = MutableStateFlow<Int?>(null)
    private val communicationDevice = MutableStateFlow<Int?>(null)
    private var routeSettleJob: Job? = null
    private val modeListener =
        AudioManager.OnModeChangedListener { mode ->
            audioMode.value = mode
            Log.i(TAG, "Audio mode $mode at ${SystemClock.elapsedRealtime() - routeWatchStart} ms")
        }
    private val deviceListener =
        AudioManager.OnCommunicationDeviceChangedListener { device ->
            communicationDevice.value = device?.type
            Log.i(TAG, "Communication device ${device?.type} at ${SystemClock.elapsedRealtime() - routeWatchStart} ms")
        }
    private val audioExecutor = Executors.newSingleThreadExecutor()

    init {
        // Registration belongs to app setup, before any call exists.
        if (isSupported()) {
            callsManager.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE)
            startingEndpointsJob =
                scope.launch {
                    callsManager
                        .getAvailableStartingCallEndpoints()
                        .catch { error ->
                            Log.w(TAG, "Could not list audio devices", error)
                            _audioState.update { it.copy(error = userText(R.string.voice_audio_devices_failed)) }
                        }.collect { available ->
                            startingEndpoints = available.sortedBy(::endpointId)
                            if (activeCall == 0L) {
                                publishIdleAudio()
                            } else if (endpoints.isEmpty()) {
                                // AOSP Telecom can route focus before binding the transactional callback,
                                // dropping the initial endpoint callbacks for the call. Keep AudioManager's
                                // starting endpoints visible until live Telecom endpoints arrive.
                                publishActiveCallAudio()
                            }
                        }
                }
        }
    }

    override fun isSupported(): Boolean = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELECOM)

    override suspend fun start(
        serverName: String,
        serverID: String?,
        onTelecomDisconnect: (error: UserText?) -> Unit,
    ): Boolean {
        if (!isSupported()) return false
        if (activeCall != 0L) {
            // A car dial registers its call while its page and MCP tools prepare. Its voice controller
            // adopts that same call once Telecom accepted it, rather than making a second one.
            if (activeServerID != serverID || controlScope == null) return false
            disconnectCallback = onTelecomDisconnect
            return true
        }
        val startingEndpoint = startingEndpoints.firstOrNull { endpointId(it) == _audioState.value.selectedDeviceId }
        release()
        val generation = ++callGeneration
        activeCall = generation
        startRouteWatch()
        activeServerID = serverID
        disconnectCallback = onTelecomDisconnect
        val ready = CompletableDeferred<Boolean>()
        // Dispatched, though a cold car dial then queues addCall behind the call screen's creation, about
        // 0.3 s on a Pixel 11 Pro with Android 17. Undispatched, the call sometimes reached Telecom before it
        // unbound the dialer from the cancelled attempt; the dialer stayed bound for the whole call, and
        // its call screen covered Go Mode's on a sleeping phone, which stopped the page.
        val adding =
            scope.launch {
                try {
                    callsManager.addCall(
                        callAttributes =
                            CallAttributesCompat(
                                displayName = serverName,
                                address =
                                    voiceCallAddress(
                                        serverID,
                                        (context.applicationContext as GoModeApplication)
                                            .settingsRepository.settings.value.carCallerSlots,
                                    ),
                                direction = CallAttributesCompat.DIRECTION_OUTGOING,
                                callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                                // Voice disconnects when Telecom yields; it never holds.
                                callCapabilities = 0,
                                // TODO(hardware): On a Pixel 8 Pro on Android 17, every voice call started
                                // on this endpoint, the speaker after a pick, then moved to the earpiece about
                                // 150 ms later, with no pick in between. Telecom's system log then shows
                                // CallAudioRouteController "No cached route for new foreground call" and
                                // "getPreferredAudioRouteFromDefault: Audio routing defaulting to available
                                // non-BT route", then CallSession "onCallEndpointChanged" from SPEAKER to
                                // EARPIECE in Go Mode's process. Confirmed on that phone only; whether other
                                // Android 17 devices override the preferred starting endpoint is unknown.
                                // Follow-up: when the first live endpoint differs
                                // from startingEndpoint within the call's first second and the user picked
                                // nothing, request startingEndpoint again through requestEndpointChange, and
                                // check on that phone that a speaker pick survives the next call's start.
                                preferredStartingCallEndpoint = startingEndpoint,
                            ),
                        onAnswer = {},
                        onDisconnect = { cause ->
                            // Telecom forwards the call's prior cause, not why it hung up, so every
                            // disconnect request counts as a hang-up (Call.disconnect in AOSP Telecom).
                            Log.i(TAG, "Telecom disconnected the voice call: $cause")
                            if (activeCall == generation) {
                                endedByTelecom = true
                                val callback = disconnectCallback
                                onTelecomEnded()
                                callback?.invoke(null)
                            }
                        },
                        onSetActive = {},
                        onSetInactive = {
                            // TODO: Support Telecom hold and resume once the gateway can pause
                            // and preserve the conversation across those callbacks.
                            // Telecom yields to a cellular or VoIP call; voice disconnects.
                            Log.i(TAG, "Telecom set the voice call inactive")
                            if (activeCall == generation) {
                                val callback = disconnectCallback
                                onTelecomEnded()
                                callback?.invoke(VOICE_CALL_PREEMPTED_ERROR)
                            }
                        },
                        block = {
                            if (activeCall == generation) {
                                controlScope = this
                                endpointUpdatesJob =
                                    launch {
                                        // Collect available and current endpoints independently so a
                                        // one-sided late callback still updates audioState after an
                                        // initial drop.
                                        launch {
                                            availableEndpoints.collect { available ->
                                                if (activeCall != generation) return@collect
                                                endpoints = available.sortedBy(::endpointId)
                                                publishActiveCallAudio()
                                            }
                                        }
                                        launch {
                                            currentCallEndpoint.collect { current ->
                                                if (activeCall != generation) return@collect
                                                liveCurrentEndpoint.value = current
                                                publishActiveCallAudio()
                                            }
                                        }
                                    }
                            } else {
                                // The session ended while the call was still being added;
                                // end the orphaned call now that a control scope exists.
                                launch {
                                    disconnect(DisconnectCause(DisconnectCause.LOCAL)).logFailure("disconnect")
                                }
                            }
                            ready.complete(true)
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Telecom addCall failed", e)
                }
            }
        // Also answers a start whose job was cancelled before it ran.
        adding.invokeOnCompletion { ready.complete(false) }
        addCallJob = adding
        return ready.await()
    }

    override fun activate(onActive: () -> Unit) {
        val control = controlScope ?: return onActive()
        scope.launch {
            control.setActive().logFailure("setActive")
            onActive()
        }
    }

    private fun endpointId(endpoint: CallEndpointCompat): Int =
        endpointIds.getOrPut(endpoint.identifier) { endpointIds.size + 1 }

    override fun selectAudioDevice(deviceId: Int) {
        if (_audioState.value.switching) return
        val available = if (activeCall == 0L) startingEndpoints else activeCallEndpoints()
        val endpoint = available.firstOrNull { endpointId(it) == deviceId }
        if (endpoint == null) {
            _audioState.update { it.copy(error = userText(R.string.voice_audio_device_gone)) }
            return
        }
        if (activeCall == 0L) {
            preferredEndpoint = endpoint
            publishIdleAudio()
            return
        }
        val control = controlScope ?: return
        val generation = activeCall
        _audioState.update { it.copy(error = null, switching = true) }
        scope.launch {
            val result = control.requestEndpointChange(endpoint)
            if (activeCall != generation) return@launch
            if (result is CallControlResult.Error) {
                Log.w(TAG, "Audio device switch failed: ${result.errorCode}")
                _audioState.update { it.copy(error = userText(R.string.voice_audio_switch_failed)) }
            } else if (liveCurrentEndpoint.value == null) {
                preferredEndpoint = endpoint
                publishActiveCallAudio()
            }
            _audioState.update { it.copy(switching = false) }
            // The currentCallEndpoint flow confirms the actual route when Telecom delivers endpoint updates.
        }
    }

    override fun endLocal(onEnded: () -> Unit) {
        // Mark the call terminal so later callbacks from it are ignored.
        val wasActive = activeCall
        val control = controlScope
        activeCall = 0L
        controlScope = null
        stopRouteWatch()
        endpoints = emptyList()
        liveCurrentEndpoint.value = null
        publishIdleAudio()
        // A Telecom-initiated hang-up already ends the call; a second disconnect fails.
        if (endedByTelecom) {
            endpointUpdatesJob?.cancel()
            return onEnded()
        }
        // A call still being added has no control yet; addCall's block disconnects it.
        if (wasActive == 0L || control == null) return onEnded()
        val updates = endpointUpdatesJob
        // close() cancels the scope only after this job, so onEnded runs.
        disconnectJob =
            scope.launch {
                try {
                    control.disconnect(DisconnectCause(DisconnectCause.LOCAL)).logFailure("disconnect")
                } finally {
                    // Core-Telecom 1.0.1 leaves endpoint channels open after disconnect.
                    updates?.cancel()
                    onEnded()
                }
            }
    }

    // AudioManager calls block while Android's audio service does, which in car calls lasted seconds,
    // so they run on audioExecutor and never delay addCall.
    // Holds the call audio route from the call's start until its audio, MODE_IN_COMMUNICATION on the
    // device of Telecom's current endpoint, is applied, or for CALL_AUDIO_SETTLE_MS, or until the call ends.
    private fun startRouteWatch() {
        routeWatchStart = SystemClock.elapsedRealtime()
        callAudioRoute.hold(this)
        routeSettleJob =
            scope.launch {
                val settled =
                    withTimeoutOrNull(CALL_AUDIO_SETTLE_MS) {
                        combine(audioMode, communicationDevice, liveCurrentEndpoint) { mode, device, endpoint ->
                            mode == AudioManager.MODE_IN_COMMUNICATION &&
                                device != null &&
                                endpoint != null &&
                                endpointPlaysOn(endpoint.type, device)
                        }.first { it }
                    }
                val elapsed = SystemClock.elapsedRealtime() - routeWatchStart
                Log.i(
                    TAG,
                    if (settled ==
                        null
                    ) {
                        "Call audio did not reach its route in $elapsed ms"
                    } else {
                        "Call audio reached its route at $elapsed ms"
                    },
                )
                // Cancellation releases in stopRouteWatch, synchronously, before a restart can hold again.
                callAudioRoute.release(this@TelecomCallController)
            }
        audioExecutor.execute {
            audioManager.addOnModeChangedListener(audioExecutor, modeListener)
            audioManager.addOnCommunicationDeviceChangedListener(audioExecutor, deviceListener)
            val mode = audioManager.mode
            val device = audioManager.communicationDevice?.type
            audioMode.value = mode
            communicationDevice.value = device
            Log.i(TAG, "Call audio starts: mode $mode, communication device $device")
        }
    }

    private fun stopRouteWatch() {
        val settle = routeSettleJob ?: return
        settle.cancel()
        routeSettleJob = null
        callAudioRoute.release(this)
        audioMode.value = null
        communicationDevice.value = null
        audioExecutor.execute {
            audioManager.removeOnModeChangedListener(modeListener)
            audioManager.removeOnCommunicationDeviceChangedListener(deviceListener)
        }
    }

    private fun release() {
        stopRouteWatch()
        activeCall = 0L
        endpointUpdatesJob?.cancel()
        endpointUpdatesJob = null
        activeServerID = null
        disconnectCallback = null
        addCallJob?.cancel()
        addCallJob = null
        controlScope = null
        endedByTelecom = false
        endpoints = emptyList()
        liveCurrentEndpoint.value = null
        publishIdleAudio()
    }

    private fun publishIdleAudio() {
        val selected = selectedStartingEndpoint(startingEndpoints)
        preferredEndpoint = selected
        _audioState.value =
            CallAudioState(
                devices = audioDevices(startingEndpoints),
                selectedDeviceId = selected?.let(::endpointId),
            )
    }

    private fun activeCallEndpoints(): List<CallEndpointCompat> {
        val base = endpoints.ifEmpty { startingEndpoints }
        val current = liveCurrentEndpoint.value
        return if (current != null && base.none { it.identifier == current.identifier }) {
            (base + current).sortedBy(::endpointId)
        } else {
            base
        }
    }

    private fun publishActiveCallAudio() {
        val visible = activeCallEndpoints()
        val selected = liveCurrentEndpoint.value ?: selectedStartingEndpoint(visible)
        preferredEndpoint = selected
        _audioState.update {
            it.copy(
                devices = audioDevices(visible),
                selectedDeviceId = selected?.let(::endpointId),
            )
        }
    }

    private fun selectedStartingEndpoint(candidates: List<CallEndpointCompat>): CallEndpointCompat? =
        candidates.firstOrNull { it.identifier == preferredEndpoint?.identifier }
            ?: candidates.firstOrNull { it.type == CallEndpointCompat.TYPE_BLUETOOTH }
            ?: candidates.firstOrNull { it.type == CallEndpointCompat.TYPE_SPEAKER }
            ?: candidates.firstOrNull()

    private fun audioDevices(source: List<CallEndpointCompat>): List<AudioDevice> =
        source.map {
            AudioDevice(
                endpointId(it),
                it.audioDeviceType(),
                it.name.toString(),
            )
        }

    // Audio choices clear after asynchronous call and observer cleanup completes.
    fun close() {
        if (!scope.isActive) return
        startingEndpointsJob?.cancel()
        startingEndpointsJob = null
        endLocal()
        val call = addCallJob
        val disconnect = disconnectJob
        val updates = endpointUpdatesJob
        scope.launch {
            try {
                disconnect?.join()
                updates?.cancelAndJoin()
                // A pending addCall also owns disconnecting a call that arrives after disposal.
                call?.join()
            } finally {
                release()
                scope.cancel()
                audioExecutor.shutdown()
                _audioState.value = CallAudioState()
            }
        }
    }
}

private fun CallControlResult.logFailure(operation: String) {
    if (this is CallControlResult.Error) {
        Log.w(TAG, "Telecom $operation failed: errorCode=$errorCode")
    }
}

// Whether a communication device of AudioDeviceInfo [deviceType] plays Telecom endpoint [endpointType].
private fun endpointPlaysOn(
    endpointType: Int,
    deviceType: Int,
): Boolean =
    when (endpointType) {
        CallEndpointCompat.TYPE_BLUETOOTH -> {
            deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET
        }

        CallEndpointCompat.TYPE_EARPIECE -> {
            deviceType == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        }

        CallEndpointCompat.TYPE_SPEAKER -> {
            deviceType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        }

        CallEndpointCompat.TYPE_WIRED_HEADSET -> {
            deviceType == AudioDeviceInfo.TYPE_WIRED_HEADSET || deviceType == AudioDeviceInfo.TYPE_USB_HEADSET
        }

        else -> {
            true
        }
    }

private fun CallEndpointCompat.audioDeviceType(): Int =
    when (type) {
        CallEndpointCompat.TYPE_BLUETOOTH -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        CallEndpointCompat.TYPE_EARPIECE -> AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        CallEndpointCompat.TYPE_SPEAKER -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        CallEndpointCompat.TYPE_WIRED_HEADSET -> AudioDeviceInfo.TYPE_WIRED_HEADSET
        else -> AudioDeviceInfo.TYPE_UNKNOWN
    }
