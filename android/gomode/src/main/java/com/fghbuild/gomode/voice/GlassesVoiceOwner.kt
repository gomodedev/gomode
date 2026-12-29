// Starts voice from the glasses' voice gesture while no Go Mode Activity is started, including on a locked phone.
//
// Android refuses to create a microphone foreground service while the app is in the background; only a visible
// Activity, a notification interaction, a system component, or the default assistant may
// (https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start).
// Measured on API 35 and 37 emulators, PIN-locked with the screen off, with GlassesService holding a fake
// Even G2 link and no Activity, outside instrumentation, which grants the microphone capability:
// - VoiceService.startForeground throws SecurityException "Starting FGS with type microphone", which VoiceService
//   reports as a refusal. These sessions never start it: GlassesService, a connectedDevice service, already holds
//   the process.
// - A Core-Telecom self-managed call starts and goes active, and then grants the microphone: Telecom runs a
//   phoneCall foreground service for the app with the microphone and camera types (dumpsys activity services:
//   PHONE_CALL, types=0x000000D4), the process gains the microphone capability (-CMNFUA), and the phone
//   AudioRecord is no longer silenced (dumpsys audio "silenced:false"), on API 35, December 2026.
// - A WebRTC gateway session without a Telecom call works: the phone AudioRecord opens silenced, see the
//   RtcStreamCapture.kt header, the gateway receives the selected stream, and the reply plays.
// - Device speech fails: RecognitionService refuses a caller without RECORD_AUDIO access even when the audio
//   comes from EXTRA_AUDIO_SOURCE (error 9).
// On a Pixel 8 Pro with Android 17, Android grants no while-in-use access to a GlassesService that a companion
// wake starts from the background, though Go Mode holds the glasses companion role: "Foreground service started
// from background can not have location/camera/microphone access". So a microphone service started that way is
// presumably refused too; nobody has tried it on a phone.
// On a Pixel 11 Pro with Android 17, locked, with a car's Bluetooth connected and Even G2 glasses linked,
// December 2026:
// - A self-managed Telecom call that the wake word registered in the background was active in about 230 ms.
//   Telecom's VoipCallMonitor started a VOIP foreground service delegation, the car's Bluetooth in-call service
//   received the call, and audio moved to the car (communication device BLUETOOTH_SCO, mode IN_COMMUNICATION)
//   in 0.9 to 1.4 s. Unlike on the API 35 emulator, the microphone stayed silenced: audioserver logged
//   "App op 27 missing, silencing record", and a 1 s AudioRecord read peaked at 0.
// - VoipCallMonitor stops that delegation unless a CallStyle notification follows the call within 5 s
//   ("startMonitoringNotification ... stopFGSDelegation").
// - A full-screen CATEGORY_CALL CallStyle notification, posted from that background wake, woke the phone from
//   its screensaver and opened an Activity above the lock screen, a background start that SystemUI allowed.
//   The next AudioRecord peaked at 31702, and Telecom kept its delegation.
// - Through VoiceCallOwner's call screen, "Hey Even" reached a connected session in 1.5 to 1.8 s, the reply
//   played on the car, and both the car's hang-up and the glasses' double tap ended the call.
// - Unlocked with another app in front, SystemUI showed that notification as a heads-up only, no Activity
//   opened, and the call expired.
//
// So the gesture starts one of two kinds of voice. While voice hears the glasses' microphone, which it does
// unless a Bluetooth headset is connected (GlassesVoiceMicrophone.kt), this owner runs a background session
// with gateway recognition only. It ends when voice stops hearing the glasses, so it never captures the phone
// microphone, which Android would unsilence once an Activity starts, and it registers no Telecom call, which
// unsilenced the microphone on the API 35 emulator. Like any session that starts hearing the glasses, it plays
// nothing (VoiceAudioSource.kt). It shows nothing on the phone: as in voice calls, hosted pages load in their
// retained WebViews without pixels and stay behind the lock screen. The glasses show the transcript and take
// nods, shakes, mute, and the gesture that ends the call. A session that the shell starts on screen replaces
// it. While voice hears the phone because a Bluetooth voice device, such as a headset or a car, is connected,
// VoiceCallOwner starts voice in a call instead, as for a dial: the call screen gains the microphone,
// and the reply plays on the headset. Its full-screen call notification opens that screen over a locked or
// dreaming phone, and this owner launches it over another app on an unlocked one. Android allows that launch
// from the background only while Go Mode has a companion association (GlassesCompanion.kt) and targets API 37
// or lower. Otherwise it drops the launch without an exception, the heads-up waits for a tap, and the glasses
// show a notice once the request expires. The call notification is not a CallStyle one; VoiceService's CallStyle
// notification, posted when the call screen starts the session's foreground, is what keeps Telecom's
// delegation, so the call screen must start within Telecom's 5 s window.
// Every other case keeps a notice on the glasses: no active service; voice hearing the phone without a
// Bluetooth device, as with glasses that have no microphone or are off the head; and a call that
// VoiceCallOwner refuses.
package com.fghbuild.gomode.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.annotation.StringRes
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.glasses.GLASSES_LOG_TAG
import com.fghbuild.gomode.glasses.GlassesAction
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.glasses.GlassesService
import com.fghbuild.gomode.glasses.actOnCall
import com.fghbuild.gomode.glasses.followCallOnGlasses
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.gomode.ui.web.VoiceOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient

private const val STARTUP_TIMEOUT_MS = 60_000L

/**
 * The notice for a voice gesture that [GlassesVoiceOwner] cannot start a background session for while a service
 * is active, or null when it can: for device recognition, a voice that does not hear the glasses ([heard]
 * false), or no microphone permission, the notice that points at the link notification's Talk or at Go Mode,
 * which can start voice.
 */
@StringRes
internal fun glassesVoiceRefusal(
    context: Context,
    settings: SettingsState,
    heard: Boolean,
): Int? {
    val canStart =
        settings.voiceSetup.effectiveRecognition == SpeechStageLocation.GATEWAY &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    return if (canStart && heard) null else GlassesService.backgroundVoiceNotice(context, true)
}

/**
 * Owns the voice session that the glasses' voice gesture starts while no Activity of this process is started,
 * as [activityStarted] reports, and voice hears the glasses; while voice hears the phone because a Bluetooth
 * voice device is connected, it asks [calls] for a call instead. See the file header. The gesture, or a mute,
 * acts on a running session first. While an Activity is started, or another voice session or a call runs, it
 * leaves the gesture to the shell.
 * Main thread only.
 */
internal class GlassesVoiceOwner(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val pages: ServiceShellOwner,
    private val glasses: GlassesOwner,
    // The shell's list: the glasses show what it gains, and the shell lists it once Go Mode opens.
    private val issues: VoiceIssues,
    private val activityStarted: StateFlow<Boolean>,
    // Built at the first gesture that needs a call.
    private val calls: Lazy<VoiceCallOwner>,
    // Unit tests pass a client that answers in test time.
    private val gatewayHTTPClient: OkHttpClient = voiceGatewayHTTPClient,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // The source VoiceSession hears.
    private val audioInput = (context.applicationContext as GoModeApplication).voiceAudioInput
    private var attempt: Job? = null
    private val mutableSession = MutableStateFlow<VoiceSessionController?>(null)

    /** The running session, from its creation until it ends. */
    val session: StateFlow<VoiceSessionController?> = mutableSession.asStateFlow()

    init {
        glasses.takeActionsFirst(this, ::act)
        scope.launch {
            followCallOnGlasses(
                session,
                glasses,
                settingsRepository.settings.map { it.showTranscriptOnGlasses },
            )
        }
    }

    /** Whether a session starts or runs. */
    val busy: Boolean get() = attempt != null

    private fun act(action: GlassesAction): Boolean {
        if (busy) {
            actOnCall(action, session.value, glasses, context) { end("glasses gesture") }
            return true
        }
        if (action == GlassesAction.TOGGLE_MUTE || activityStarted.value || glasses.voiceActive) return false
        val settings = settingsRepository.settings.value
        val server = settings.services.firstOrNull { it.id == settings.activeServiceId }
        if (server == null) {
            glasses.notify(context.getString(R.string.glasses_notice_add_service))
            return true
        }
        val heard = audioInput.source.value is VoiceAudioSource.Stream
        val refusal = glassesVoiceRefusal(context, settings, heard)
        when {
            refusal == null -> start(settings)
            !heard && audioInput.bluetooth.value && requestCall(server) -> Unit
            else -> glasses.notify(context.getString(refusal))
        }
        return true
    }

    // Asks for a call to [server] and opens its call screen; returns whether VoiceCallOwner accepted it.
    private fun requestCall(server: ServiceInstance): Boolean {
        val identity = calls.value.request(server, VoiceCallOrigin.GLASSES)
        Log.i(GLASSES_LOG_TAG, "Glasses voice asks for a call: ${if (identity != null) "accepted" else "refused"}")
        if (identity == null) return false
        // TODO: before raising targetSdk to 38, replace this launch. Android's RESTRICT_COMPANION_BAL (change
        // 525133623, BackgroundActivityStartController) then ends the companion exemption that allows it, and
        // glasses calls over another app expire again. Check with "Hey Even", a headset, and another app in front.
        context.startActivity(callScreenIntent(context, identity))
        return true
    }

    private fun start(settings: SettingsState) {
        Log.i(GLASSES_LOG_TAG, "Glasses voice starts in the background")
        // The gesture's note plays now; preparing the page can take seconds before the session starts.
        val chimes = (context.applicationContext as GoModeApplication).voiceChimes
        val startChime = chimes.startRequested()
        // Published before it runs: on the main thread, an attempt that fails before it suspends ends inline.
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job]
                var conversation: VoiceConversation? = null
                var contextUpdates: Job? = null

                // Set once the page is prepared: a later failure is the voice gateway's.
                var prepared = false

                try {
                    val voice =
                        withTimeout(STARTUP_TIMEOUT_MS) {
                            val page =
                                pages.prepareCall(settings) {
                                    Log.i(GLASSES_LOG_TAG, "Glasses voice preparation: $it")
                                }
                            prepared = true
                            val identity = page.bearerStore.identityEpoch.value
                            val current =
                                VoiceConversation(
                                    settingsRepository,
                                    ServiceSettingsClient(),
                                    pages.catalog,
                                    (context.applicationContext as GoModeApplication).phoneNotifications,
                                    // Model callbacks check it off the main thread.
                                    { self?.isActive == true && page.bearerStore.identityEpoch.value == identity },
                                    gatewayHTTPClient = gatewayHTTPClient,
                                ) { pages.entries }
                            conversation = current
                            val voice =
                                VoiceSession(
                                    context,
                                    settingsRepository,
                                    current,
                                    settings.voiceLanguageTag,
                                    issues,
                                    foreground = LinkHoldsProcess,
                                )
                            mutableSession.value = voice
                            contextUpdates =
                                scope.launch {
                                    current.followContext(voice, settingsRepository.settings, pages.catalog.state)
                                }
                            voice.connect()
                            voice.state.first { it.connected || !it.started }
                            voice
                        }
                    if (!voice.state.value.connected) {
                        // The session lists its own failure; the glasses add only the hint that it may be the
                        // missing grant.
                        if (voice.state.value.failure != MICROPHONE_REFUSED &&
                            pages.voiceStartMayBeLocalNetworkBlock(settings, gateway = true)
                        ) {
                            glasses.notify(context.getString(R.string.glasses_notice_voice_unavailable_local_network))
                        }
                        return@launch
                    }
                    Log.i(GLASSES_LOG_TAG, "Glasses voice connected")
                    pages.setVoiceConnected(VoiceOwner.GLASSES, true)
                    // Ends when the session ends, or when voice stops hearing the glasses.
                    combine(voice.state, audioInput.source) { state, source ->
                        !state.started || source !is VoiceAudioSource.Stream
                    }.first { it }
                } catch (error: TimeoutCancellationException) {
                    Log.w(GLASSES_LOG_TAG, "Glasses voice setup timed out", error)
                    glasses.notify(failureNotice(settings, gateway = prepared))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // The log keeps the provider detail.
                    Log.w(GLASSES_LOG_TAG, "Glasses voice could not start", error)
                    glasses.notify(failureNotice(settings, gateway = prepared))
                } finally {
                    contextUpdates?.cancel()
                    conversation?.finish()
                    mutableSession.value?.close()
                    mutableSession.value = null
                    chimes.startAbandoned(startChime)
                    pages.setVoiceConnected(VoiceOwner.GLASSES, false)
                    if (attempt === self) attempt = null
                    Log.i(GLASSES_LOG_TAG, "Glasses voice ended")
                }
            }
        attempt = job
        job.start()
    }

    // The notice for a start that failed, which names no provider detail. Only a resumed shell can ask for local
    // network access, so the glasses say where to allow it without claiming it as the cause.
    private suspend fun failureNotice(
        settings: SettingsState,
        gateway: Boolean,
    ): String =
        context.getString(
            if (pages.voiceStartMayBeLocalNetworkBlock(settings, gateway)) {
                R.string.glasses_notice_voice_unavailable_local_network
            } else {
                R.string.glasses_notice_voice_unavailable
            },
        )

    /** Ends the session, if one starts or runs; [reason] names the caller in the log. */
    fun end(reason: String) {
        val current = attempt ?: return
        Log.i(GLASSES_LOG_TAG, "Glasses voice ends: $reason")
        attempt = null
        current.cancel()
    }

    override fun close() {
        end("closed")
        glasses.takeActionsFirst(this, null)
        scope.cancel()
    }
}

// GlassesService already holds the process for the link the gesture came from.
private object LinkHoldsProcess : VoiceForeground {
    override fun start(
        serverName: String,
        onRefused: () -> Unit,
    ) = Unit

    override fun stop() = Unit
}
