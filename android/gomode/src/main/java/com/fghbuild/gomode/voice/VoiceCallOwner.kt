// Owns call requests from dials and the glasses, native startup, live voice context, and call lifetime across
// Activity replacement.
//
// New voice calls wait for the selected page, native authentication, MCP catalog readiness, and
// frontend preparation, all inside the 60-second startup deadline. The accepted identity stays
// pinned across the MCP and frontend waits. A frontend wait that times out reports only
// FRONTEND_NOT_READY; cancellation and timeout release call and microphone foreground ownership,
// and late readiness cannot restart the attempt.
//
// Launch requests have bounded lifetimes and a single owner, so duplicate delivery, teardown, role
// loss, and process replacement cannot start stale voice. Missing prerequisites require explicit
// recovery after unlocking rather than a delayed automatic microphone start. Arbitrary external
// Activity intents never gain the authority to start microphone capture or select a server.
//
// Android's background microphone restrictions require eligible foreground ownership. MainActivity,
// launched while Telecom's redirection binding is active, can show native call controls over a
// secure keyguard and start a microphone foreground service. Android grants that service only while the
// window is visible, not while the locked screen sleeps (VoiceService.kt), so a refusal asks again at the
// call screen's next resume. Voice calls load their resolved service once the microphone request
// exists, including while locked, while Telecom accepts the replacement call; voice starts once both
// are done. Unless
// lock-screen service access is enabled, hosted pixels stay behind keyguard and the native call
// surface shows status, the live transcript, audio routes, and hang-up. Unlocking attaches the same
// page to the ordinary shell without reconnecting voice; relocking protects hosted content again.
// Lock-screen service access shows the interactive service above keyguard only during voice calls,
// and ending the call removes that window grant. Native permissions, media capture, file pickers,
// and external sign-in still require unlocking.
//
// The glasses' voice gesture also requests a call while no Activity is started and voice hears the phone
// because a Bluetooth voice device, such as a headset or a car, is connected (GlassesVoiceOwner.kt). Its
// request takes the same path from the full-screen call notification on; it needs the microphone permission
// and Telecom, but neither the redirection role nor DialRedirectionService, which only a dial passes
// through. When its call screen does not open in time, the glasses say how to start voice from the phone.
package com.fghbuild.gomode.voice

import android.Manifest
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.glasses.actOnCall
import com.fghbuild.gomode.glasses.followCallOnGlasses
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.ui.web.ServiceCallStage
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.gomode.ui.web.VoiceOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private const val STARTUP_TIMEOUT_MS = 60_000L

/** What requested a call, which decides its [VoiceCallOwner] eligibility and its startup log's source. */
internal enum class VoiceCallOrigin(
    val startupSource: VoiceStartupSource,
) {
    // A system dial that DialRedirectionService redirected.
    DIAL(VoiceStartupSource.DIAL),

    // The glasses' voice gesture or wake word while voice hears a connected Bluetooth voice device.
    GLASSES(VoiceStartupSource.GLASSES),
}

internal enum class VoiceCallStatus {
    IDLE,
    WAITING,
    CONNECTING,
    PREPARING,
    CONNECTED,
    FAILED,
    ;

    /** Whether a voice call is starting or running. */
    val busy: Boolean get() = this != IDLE && this != FAILED
}

// Fixed messages are safe above keyguard; provider errors stay in diagnostic logs.
internal enum class VoiceCallFailure(
    @get:StringRes val message: Int,
) {
    CALL(R.string.call_screen_failed_call),
    FRONTEND(R.string.call_screen_failed_frontend),
    MICROPHONE(R.string.call_screen_failed_microphone),
    MICROPHONE_ACCESS(R.string.call_screen_failed_microphone_access),
    SERVICE(R.string.call_screen_failed_service),
    SETTINGS(R.string.call_screen_failed_settings),
    SIGN_IN(R.string.call_screen_failed_sign_in),
    SPEECH_LANGUAGE(R.string.call_screen_failed_speech_language),
    TOOLS(R.string.call_screen_failed_tools),
    VOICE(R.string.call_screen_failed_voice),
}

/** [localNetworkHint] marks a [failure] that happened while local network access was missing. */
internal data class VoiceCallState(
    val identity: String? = null,
    val serverName: String = "",
    val status: VoiceCallStatus = VoiceCallStatus.IDLE,
    val failure: VoiceCallFailure = VoiceCallFailure.VOICE,
    val localNetworkHint: Boolean = false,
)

/** The fixed text of [VoiceCallState.failure]; its local network hint shows on its own line. */
internal fun VoiceCallState.failureMessage(context: Context): String = context.getString(failure.message)

// How long a request waits for its call screen to start the call. The replacement Telecom call exists
// meanwhile, so the car shows a silent connected call until it ends.
internal const val CALL_REQUEST_MS = 5_000L

// How long after a dial the call screen may return from under another screen. A cold dialer process took
// 2.4 s to open its own on a CI emulator. Android allows an app without a visible window to start an
// Activity for 10 s after it created or finished one, and not once the user went home since (AOSP
// BackgroundLaunchProcessController). A dial that reuses an open MainActivity renews neither, so Android can then
// block the return and leave the dialer's screen in front; the call's notification still opens Go Mode.
internal const val DIAL_COVER_MS = 8_000L

private class VoiceCallRequest(
    val server: ServiceInstance,
    val origin: VoiceCallOrigin,
    val identity: String,
    // The replacement Telecom call, registered with the request; see VoiceCallOwner.request.
    val call: TelecomCallController,
    // Whether Telecom accepted [call].
    val registered: Deferred<Boolean>,
) {
    val expiresAt = SystemClock.elapsedRealtime() + CALL_REQUEST_MS
    var activity: Any? = null
    var starting = false
}

private class VoiceCallAttempt(
    val server: ServiceInstance,
    origin: VoiceCallOrigin,
) {
    val timing = VoiceStartupTiming(origin.startupSource)
    var failure = VoiceCallFailure.CALL
    val authority = AtomicBoolean(true)
    var selection: SettingsState? = null
    var page: com.fghbuild.gomode.ui.web.ServiceShellSession? = null
    var pageIdentityEpoch: Long? = null

    // Android refused this attempt's microphone foreground; the call screen's next resume asks again.
    var foregroundRefused = false
}

// Mutable owner state is main-thread-only. Captured authority uses an atomic cancellation token
// plus StateFlow snapshots so model callbacks can check it from their IO dispatcher.
// Intent extras carry only a nonce: the authority and server identity remain in this process.
internal class VoiceCallOwner(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    // The model, page, and glasses owners are built at first use, after construction returns:
    // DialRedirectionService builds this owner within Telecom's redirection deadline, and on a
    // cold start, building them there took most of the time an answer has.
    private val lazyLocalModelOwner: Lazy<LocalModelOwner>,
    private val lazyPages: Lazy<ServiceShellOwner>,
    private val lazyGlasses: Lazy<GlassesOwner>,
    // The shell's list, which gets only this owner's fixed messages.
    private val shellIssues: VoiceIssues,
    // Unit tests pass clients that answer in test time.
    private val settingsClient: ServiceSettingsClient = ServiceSettingsClient(),
    private val gatewayHTTPClient: OkHttpClient = voiceGatewayHTTPClient,
) : AutoCloseable {
    private val localModelOwner by lazyLocalModelOwner
    private val pages by lazyPages
    private val glasses by lazyGlasses
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(VoiceCallState())
    val state = mutableState.asStateFlow()
    private var request: VoiceCallRequest? = null

    // Until when the latest dial's call screen may return to the front; see returnsToFront.
    private var returnsUntil = 0L
    private var attempt: VoiceCallAttempt? = null
    private var conversation: VoiceConversation? = null
    private var startup: Job? = null
    private var lifetime: Job? = null
    private var contextUpdates: Job? = null
    private val chimes get() = (context.applicationContext as GoModeApplication).voiceChimes

    // The current attempt's start note, until its session takes it over or the attempt finishes.
    private var startChime: VoiceChimes.StartRequest? = null
    private val mutableSession = MutableStateFlow<VoiceSessionController?>(null)
    val session = mutableSession.asStateFlow()
    private var modelSelection: LocalModelSelection? = null
    private val foreground = VoiceForegroundLease(context)
    private val callScreen = CallScreenAlert(context)
    private val manualSessions = mutableSetOf<VoiceSessionController>()
    private val hangupReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) {
                if (intent?.action != VoiceService.ACTION_HANG_UP) return
                Log.i("GoModeCall", "Call ends: notification hang-up")
                cancel()
            }
        }

    init {
        ContextCompat.registerReceiver(
            context,
            hangupReceiver,
            IntentFilter(VoiceService.ACTION_HANG_UP),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Dispatched rather than immediate, so that constructing this owner does not build the glasses
        // owner; glasses actions and the states below also reach the main thread only after it returns.
        scope.launch(Dispatchers.Main) { followGlasses() }
        // The shell lists the call session's problems under the CALL_ keys, which nothing else writes.
        scope.launch { forwardCallIssues(session.map { it?.issues }, shellIssues) }
        // The shell lists, and the glasses draw, the fixed failure that the call screen shows, never the
        // provider's error, which only the call session's own list holds.
        scope.launch {
            mutableState
                .distinctUntilChangedBy { it.identity to (it.status == VoiceCallStatus.FAILED) }
                .collect {
                    if (it.status == VoiceCallStatus.FAILED) {
                        shellIssues.raise(
                            VoiceIssueKey.CALL,
                            userText(it.failure.message),
                            localNetworkHint = it.localNetworkHint,
                        )
                    } else {
                        shellIssues.resolve(VoiceIssueKey.CALL)
                    }
                }
        }
    }

    // Routes the connected glasses to the call; returns only when cancelled.
    private suspend fun followGlasses() =
        coroutineScope {
            // While a call starts or runs, also one that no Activity hosts any more, the glasses' voice
            // action ends it and their mute action toggles its microphone; a mute before the call's session
            // exists does nothing. GoModeApp's shell handles every action outside a call.
            glasses.takeActionsFirst(this@VoiceCallOwner) { action ->
                if (!mutableState.value.status.busy) return@takeActionsFirst false
                actOnCall(action, session.value, glasses, context) { this@VoiceCallOwner.cancel() }
                true
            }
            // Other owners of the voice gesture leave it to a call that starts, before its session exists.
            launch {
                mutableState.map { it.status.busy }.distinctUntilChanged().collect {
                    glasses.claimVoice(
                        this@VoiceCallOwner,
                        it,
                    )
                }
            }
            // Like the native call surface, the glasses show the call's transcript while the phone is locked.
            followCallOnGlasses(
                session,
                glasses,
                settingsRepository.settings.map { it.showTranscriptOnGlasses },
            )
        }

    val isBusy: Boolean get() = request != null

    fun registerManualSession(next: VoiceSessionController) {
        manualSessions.add(next)
    }

    fun unregisterManualSession(expected: VoiceSessionController) {
        manualSessions.remove(expected)
    }

    /**
     * Accepts a call to [server] from [origin] and registers its replacement Telecom call right after the
     * caller's main-thread turn, not once the call screen resumes. DialRedirectionService cancels
     * the cellular attempt in that turn: Telecom refuses a self-managed call while the attempt is still
     * connecting (CallException 5 in dial-fixture). On a Pixel 11 Pro with Android 17, Telecom
     * opened an audio session for the attempt before redirecting it, and 50-390 ms after the
     * cancellation that session asked the car for call audio. Bluetooth refused it while it knew no
     * call, the car reported a failed Bluetooth connection, and Android's audio calls blocked for up to
     * 3.5 s, delaying voice and moving audio between the car and the phone; a call registered within
     * about 100 ms of the cancellation was known in time. A full-screen call notification opens the
     * call screen, also over a locked or dreaming phone. Returns null, and starts nothing, while a call
     * or a manual session runs or when [origin] is not eligible. A dial that lacks only microphone access gets a
     * failed call instead, so that its call screen says why: Android can withdraw the access long after the user
     * turned dialing on, and the cancelled dial would otherwise just end.
     */
    fun request(
        server: ServiceInstance,
        origin: VoiceCallOrigin,
    ): String? {
        val manualActive = manualSessions.any { it.state.value.started }
        if (request != null || manualActive || !routed(origin)) return null
        val identity = UUID.randomUUID().toString()
        returnsUntil = if (origin == VoiceCallOrigin.DIAL) SystemClock.elapsedRealtime() + DIAL_COVER_MS else 0
        if (!microphoneGranted()) {
            if (origin != VoiceCallOrigin.DIAL) return null
            Log.w("GoModeCall", "Dial refused: no microphone access")
            val failure = VoiceCallFailure.MICROPHONE_ACCESS
            callScreen.show(identity, server, failure.message)
            mutableState.value = VoiceCallState(identity, server.label, VoiceCallStatus.FAILED, failure)
            return identity
        }
        val ended = {
            if (request?.identity == identity) {
                Log.i("GoModeCall", "Call ends: Telecom ended the call")
                cancel(identity)
            }
        }
        val call = TelecomCallController(context, ended)
        // Dispatched, so it runs after the caller cancels the cellular attempt in this main-thread turn.
        val registered = scope.async(Dispatchers.Main) { call.start(server.label, server.id) {} }
        val next = VoiceCallRequest(server, origin, identity, call, registered)
        request = next
        callScreen.show(next.identity, server, R.string.call_screen_connecting)
        mutableState.value = VoiceCallState(next.identity, server.label, VoiceCallStatus.WAITING)
        lifetime =
            scope.launch {
                val audioInput = (context.applicationContext as GoModeApplication).voiceAudioInput
                var handsFree = false
                while (request === next) {
                    // The call's session ends voice for this too, but misses a loss before it exists.
                    val hadHandsFree = handsFree
                    handsFree = audioInput.bluetooth.value || audioInput.offered.value != null
                    val voice = session.value?.state?.value
                    val selected = attempt?.selection
                    val changed = selected != null && !settingsCurrent(selected)
                    val ended =
                        mutableState.value.status == VoiceCallStatus.CONNECTED &&
                            voice?.connected == false &&
                            voice.connectStatus == null
                    val page = attempt?.page
                    val pageRevoked =
                        attempt?.pageIdentityEpoch?.let { epoch ->
                            page == null || page.bearerStore.identityEpoch.value != epoch
                        } == true
                    val expired = !next.starting && SystemClock.elapsedRealtime() >= next.expiresAt
                    val reason =
                        when {
                            !eligible(origin) -> "$origin eligibility lost"
                            changed -> "voice settings changed"
                            ended -> "voice ended: ${voice.failure ?: "no failure"}"
                            hadHandsFree && !handsFree && !audioInput.phoneChosen -> "last hands-free device lost"
                            pageRevoked -> "service identity changed"
                            session.value?.conversationChanged() == true -> "conversation changed"
                            expired -> "request expired"
                            else -> null
                        }
                    if (reason != null) {
                        Log.i("GoModeCall", "Call ends: $reason")
                        // CoroutineScope.cancel(String) would cancel only this watcher.
                        this@VoiceCallOwner.cancel(next.identity)
                        if (expired && next.origin == VoiceCallOrigin.GLASSES) {
                            glasses.notify(context.getString(R.string.glasses_notice_open_app))
                        }
                        break
                    }
                    delay(250)
                }
            }
        return next.identity
    }

    /**
     * Gives the call [identity] its call screen, [activity], and returns whether that screen has a call to show:
     * one that starts or runs, or one that failed and was not dismissed.
     */
    fun attach(
        identity: String?,
        activity: Any,
    ): Boolean {
        val shown = mutableState.value
        val current = request ?: return shown.status == VoiceCallStatus.FAILED && shown.identity == identity
        if (current.identity != identity ||
            !eligible(current.origin) ||
            (!current.starting && SystemClock.elapsedRealtime() >= current.expiresAt)
        ) {
            return false
        }
        current.activity = activity
        return true
    }

    fun detach(
        identity: String?,
        activity: Any,
        changingConfigurations: Boolean,
    ) {
        val current = request ?: return
        if (current.identity != identity || current.activity !== activity) return
        current.activity = null
        if (changingConfigurations) return
        Log.i("GoModeCall", "Call ends: call screen destroyed")
        cancel(current.identity)
    }

    // Once the service is selected, the ordinary shell can prepare its page, before or after Telecom
    // accepts the call. Closing that screen must not cancel the call, which the request's Telecom
    // callback ends.
    fun releaseToShell(
        identity: String?,
        activity: Any,
    ): Boolean {
        val current = request ?: return false
        if (current.identity != identity ||
            current.activity !== activity ||
            mutableState.value.status !in setOf(VoiceCallStatus.PREPARING, VoiceCallStatus.CONNECTED) ||
            !eligible(current.origin)
        ) {
            return false
        }
        current.activity = null
        return true
    }

    /**
     * Whether the call screen, which another screen just covered without the user leaving it, returns to
     * the front. Android opens the dialer's call screen for the attempt that redirection cancels. A dialer
     * whose process was not running opens it after Go Mode's, for a call that already ended, and can leave
     * it blank above the running voice call, or above the reason why the call failed. Holds once for each
     * request, shortly after the dial, so Go Mode never contends for the screen, and never while a phone call
     * rings. A glasses call cancels no dial, so no dialer covers it.
     */
    fun returnsToFront(): Boolean {
        if (mutableState.value.status == VoiceCallStatus.IDLE ||
            SystemClock.elapsedRealtime() >= returnsUntil ||
            context.getSystemService(AudioManager::class.java).mode == AudioManager.MODE_RINGTONE
        ) {
            return false
        }
        returnsUntil = 0
        return true
    }

    /** Starts the call [identity], whose call screen, [activity], is resumed, or only shows why it failed. */
    fun start(
        identity: String?,
        activity: Any,
    ) {
        val current = request
        if (current == null) {
            if (identity == mutableState.value.identity) callScreen.dismiss()
            return
        }
        if (current.identity != identity || current.activity !== activity) return
        if (current.starting) {
            retryForeground(current)
            return
        }
        if (!eligible(current.origin) || SystemClock.elapsedRealtime() >= current.expiresAt) {
            cancel(current.identity)
            return
        }
        current.starting = true
        callScreen.dismiss()
        beginAttempt(current, VoiceCallAttempt(current.server, current.origin))
    }

    private fun beginAttempt(
        current: VoiceCallRequest,
        next: VoiceCallAttempt,
    ) {
        if (request !== current || !eligible(current.origin)) {
            next.timing.finish(VoiceStartupOutcome.CANCELED)
            return
        }
        // Invalidate source callbacks before its teardown can report an old hang-up.
        attempt?.timing?.finish(VoiceStartupOutcome.SUPERSEDED)
        attempt?.authority?.set(false)
        attempt = next
        // The dial's note plays now; the call and the page are prepared before the session starts.
        startChime = chimes.startRequested()
        mutableState.value = mutableState.value.copy(status = VoiceCallStatus.CONNECTING)
        next.timing.enter(VoiceStartupStage.MICROPHONE)
        takeForeground(current, next)
        // The session takes over this foreground lease once its transport is ready.
        session.value?.close()
        mutableSession.value = null
        localModelOwner.clearSelection(modelSelection)
        modelSelection = null
        startup?.cancel()
        mutableState.value = VoiceCallState(current.identity, next.server.label, VoiceCallStatus.CONNECTING)
        startup =
            scope.launch {
                try {
                    next.timing.startDeadline(STARTUP_TIMEOUT_MS)
                    val voice = withTimeout(STARTUP_TIMEOUT_MS) { prepareConnection(current, next) }
                    finishConnection(current, next, voice)
                } catch (error: TimeoutCancellationException) {
                    next.timing.finish(VoiceStartupOutcome.TIMED_OUT)
                    Log.w("GoModeCall", "Voice setup timed out", error)
                    if (next.page?.isFrontendReady == false) next.failure = VoiceCallFailure.FRONTEND
                    fail(current, next)
                } catch (error: CancellationException) {
                    next.timing.finish(VoiceStartupOutcome.CANCELED)
                    throw error
                } catch (error: Exception) {
                    // This boundary maps setup failures to a native, non-sensitive call status.
                    Log.w("GoModeCall", "Voice setup failed", error)
                    next.timing.finishFailure(error)
                    fail(current, next)
                }
            }
    }

    // Begins foreground ownership while the native Activity is resumed. When the screen sleeps before
    // Android decides, it refuses; each later resume of the call screen asks again until the session,
    // which takes over this lease once its transport is ready, asks with its own.
    private fun takeForeground(
        current: VoiceCallRequest,
        next: VoiceCallAttempt,
    ) {
        next.foregroundRefused = false
        foreground.start(VoiceCaller(next.server.label, next.server.url)) {
            if (request === current && attempt === next) {
                Log.w("GoModeCall", "Microphone foreground refused; asking again when the call screen resumes")
                next.foregroundRefused = true
            }
        }
    }

    private fun retryForeground(current: VoiceCallRequest) {
        val next = attempt ?: return
        if (next.foregroundRefused && mutableSession.value == null && eligible(current.origin)) {
            takeForeground(current, next)
        }
    }

    private suspend fun prepareConnection(
        current: VoiceCallRequest,
        next: VoiceCallAttempt,
    ): VoiceSessionController {
        checkCurrent(current, next)
        val call = current.call
        next.failure = VoiceCallFailure.SETTINGS
        next.timing.enter(VoiceStartupStage.SETTINGS)
        // Service selection shares the startup deadline. The replacement call can cancel it.
        if (settingsRepository.settings.value.activeServiceId != next.server.id) {
            settingsRepository.switchService(next.server.id)
        }
        // Telecom took about 0.75 s to accept the call on a Pixel 11 Pro with Android 17, so the
        // service loads meanwhile. The request's Telecom callback owns hang-up from the dial on.
        val (settings, page) =
            coroutineScope {
                launch {
                    if (!current.registered.await()) {
                        next.failure = VoiceCallFailure.CALL
                        throw IllegalStateException("Could not establish replacement call")
                    }
                }
                val settings = settingsRepository.settings.first { it.activeServiceId == next.server.id }
                next.selection = settings
                checkCurrent(current, next)
                mutableState.value = mutableState.value.copy(status = VoiceCallStatus.PREPARING)
                val page =
                    pages.prepareCall(settings) { stage ->
                        next.timing.enter(
                            when (stage) {
                                ServiceCallStage.PAGE -> VoiceStartupStage.PAGE
                                ServiceCallStage.SIGN_IN -> VoiceStartupStage.SIGN_IN
                                ServiceCallStage.TOOLS -> VoiceStartupStage.TOOLS
                                ServiceCallStage.FRONTEND -> VoiceStartupStage.FRONTEND
                            },
                        )
                        Log.i("GoModeCall", "Call preparation: $stage")
                        next.failure =
                            when (stage) {
                                ServiceCallStage.PAGE -> VoiceCallFailure.SERVICE
                                ServiceCallStage.SIGN_IN -> VoiceCallFailure.SIGN_IN
                                ServiceCallStage.TOOLS -> VoiceCallFailure.TOOLS
                                ServiceCallStage.FRONTEND -> VoiceCallFailure.FRONTEND
                            }
                    }
                next.timing.enter(VoiceStartupStage.CALL)
                next.failure = VoiceCallFailure.CALL
                settings to page
            }
        checkCurrent(current, next)
        next.page = page
        val authorityEpoch = page.bearerStore.identityEpoch.value
        next.pageIdentityEpoch = authorityEpoch
        val authorityCurrent = {
            next.authority.get() &&
                settingsCurrent(settings) &&
                page.bearerStore.identityEpoch.value == authorityEpoch &&
                (state.value.status == VoiceCallStatus.CONNECTED || page.isFrontendReady) &&
                // Main-thread dispatch checks eligibility synchronously; IO deltas use the
                // lifetime watcher's cached decision without Binder work on every token.
                (!Looper.getMainLooper().isCurrentThread || eligible(current.origin))
        }
        next.failure = VoiceCallFailure.VOICE
        val voiceConversation =
            VoiceConversation(
                settingsRepository,
                settingsClient,
                pages.catalog,
                (context.applicationContext as GoModeApplication).phoneNotifications,
                authorityCurrent,
                gatewayHTTPClient = gatewayHTTPClient,
            ) { pages.entries }
        conversation = voiceConversation
        if (settings.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.LOCAL_LLM) {
            val selection =
                LocalModelSelection(
                    languageTag = settings.voiceLanguageTag,
                    model = settings.localLlmModel,
                    prepareSetup = { withContext(Dispatchers.Main) { voiceConversation.prepareLocal() } },
                    isCurrent = {
                        authorityCurrent()
                    },
                )
            modelSelection = selection
            localModelOwner.select(selection)
        }
        val voice =
            if (!settings.voiceSetup.deviceSpeech) {
                VoiceSession(
                    context,
                    settingsRepository,
                    conversation = voiceConversation,
                    languageTag = settings.voiceLanguageTag,
                    issues = VoiceIssues(),
                    callController = call,
                    startupTiming = { next.timing },
                )
            } else {
                DeviceVoiceSession(
                    context,
                    settingsRepository,
                    voiceConversation,
                    languageTag = settings.voiceLanguageTag,
                    issues = VoiceIssues(),
                    localModelOwner = localModelOwner,
                    callController = call,
                    startupTiming = { next.timing },
                )
            }
        mutableSession.value = voice
        contextUpdates =
            scope.launch {
                voiceConversation.followContext(
                    voice,
                    settingsRepository.settings,
                    pages.catalog.state,
                )
            }
        checkCurrent(current, next)
        Log.i("GoModeCall", "Starting prepared voice transport")
        next.timing.enter(VoiceStartupStage.TRANSPORT)
        voice.connect()
        return voice
    }

    private suspend fun finishConnection(
        current: VoiceCallRequest,
        next: VoiceCallAttempt,
        voice: VoiceSessionController,
    ) {
        val connected = next.timing.awaitConnection(voice.state, STARTUP_TIMEOUT_MS)
        if (!connected.connected) {
            Log.w("GoModeCall", "Voice session did not connect: ${connected.failure}")
            if (connected.failure == FRONTEND_NOT_READY) next.failure = VoiceCallFailure.FRONTEND
            if (connected.failure == MICROPHONE_REFUSED) next.failure = VoiceCallFailure.MICROPHONE
            val language = (voice as? DeviceVoiceSession)?.speechLanguageState?.value
            if (language == SpeechLanguageState.Missing ||
                language == SpeechLanguageState.Pending ||
                language == SpeechLanguageState.Unsupported ||
                language is SpeechLanguageState.Failed
            ) {
                next.failure = VoiceCallFailure.SPEECH_LANGUAGE
            }
            fail(current, next)
            return
        }
        checkCurrent(current, next)
        pages.setVoiceConnected(VoiceOwner.CALL, true)
        mutableState.value = mutableState.value.copy(status = VoiceCallStatus.CONNECTED)
        next.timing.finish(VoiceStartupOutcome.CONNECTED)
    }

    // The shared conversation permits focus changes.
    private fun settingsCurrent(captured: SettingsState): Boolean {
        val current = settingsRepository.settings.value
        return runCatching {
            ensureVoiceSettingsCurrent(
                captured,
                current.copy(
                    activeServiceId = captured.activeServiceId,
                    activeServiceURL = captured.activeServiceURL,
                ),
            )
            check(current.services == captured.services)
            check(current.voiceLanguageTag == captured.voiceLanguageTag)
            check(current.localLlmModel == captured.localLlmModel)
        }.isSuccess
    }

    private fun checkCurrent(
        current: VoiceCallRequest,
        next: VoiceCallAttempt,
    ) {
        check(request === current && attempt === next && eligible(current.origin)) {
            "Call request is no longer current"
        }
        check(
            settingsRepository.settings.value.services
                .any { it == next.server },
        ) { "Saved server changed" }
    }

    // A dial needs the redirection role and the enabled service that redirected it, which imply Telecom;
    // the glasses' gesture needs Telecom itself. Both need the microphone.
    private fun eligible(origin: VoiceCallOrigin): Boolean = microphoneGranted() && routed(origin)

    private fun microphoneGranted(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // Whether the phone and the user's settings let calls come from [origin].
    private fun routed(origin: VoiceCallOrigin): Boolean =
        when (origin) {
            VoiceCallOrigin.DIAL -> {
                context.packageManager.getComponentEnabledSetting(
                    ComponentName(context, DialRedirectionService::class.java),
                ) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED &&
                    context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_CALL_REDIRECTION)
            }

            VoiceCallOrigin.GLASSES -> {
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELECOM)
            }
        }

    private suspend fun fail(
        current: VoiceCallRequest,
        expected: VoiceCallAttempt,
    ) {
        if (request !== current || attempt !== expected) return
        val server = expected.server
        val failure = expected.failure
        Log.w("GoModeCall", "Call startup failed: $failure")
        // Startup cannot ask above keyguard, so a page or gateway failure while access is missing says where to
        // allow it; a call, microphone, settings, or speech language failure never does.
        val hint =
            when (failure) {
                VoiceCallFailure.SERVICE,
                VoiceCallFailure.SIGN_IN,
                VoiceCallFailure.TOOLS,
                VoiceCallFailure.FRONTEND,
                -> {
                    pages.voiceStartMayBeLocalNetworkBlock(expected.selection, gateway = false)
                }

                VoiceCallFailure.VOICE -> {
                    pages.voiceStartMayBeLocalNetworkBlock(expected.selection, gateway = true)
                }

                VoiceCallFailure.CALL,
                VoiceCallFailure.MICROPHONE,
                VoiceCallFailure.MICROPHONE_ACCESS,
                VoiceCallFailure.SETTINGS,
                VoiceCallFailure.SPEECH_LANGUAGE,
                -> {
                    false
                }
            }
        // The hint may resolve the host, during which a new request can replace this one.
        if (request !== current || attempt !== expected) return
        finish(VoiceCallState(current.identity, server.label, VoiceCallStatus.FAILED, failure, hint))
    }

    /** Ends the display of a dial that failed for want of the microphone, which the user has now allowed. */
    fun microphoneAllowed() {
        if (mutableState.value.failure == VoiceCallFailure.MICROPHONE_ACCESS) cancel()
    }

    /** Resolves the dismissed [keys] in the call session's own list, which the shell's CALL_ keys follow. */
    fun dismissIssues(keys: Collection<VoiceIssueKey>) {
        val call = session.value?.issues ?: return
        call.resolve(*keys.mapNotNull(::callSessionKey).toTypedArray())
    }

    fun cancel(identity: String? = mutableState.value.identity) {
        val current = request
        if (current == null) {
            if (identity == mutableState.value.identity) {
                callScreen.dismiss()
                mutableState.value = VoiceCallState()
            }
            return
        }
        if (identity != current.identity) return
        finish(VoiceCallState())
    }

    private fun finish(finalState: VoiceCallState) {
        val finished = request
        val failed = finalState.status == VoiceCallStatus.FAILED
        attempt?.timing?.finish(if (failed) VoiceStartupOutcome.FAILED else VoiceStartupOutcome.CANCELED)
        attempt?.authority?.set(false)
        request = null
        attempt = null
        contextUpdates?.cancel()
        contextUpdates = null
        conversation?.finish()
        conversation = null
        startup?.cancel()
        startup = null
        lifetime?.cancel()
        lifetime = null
        // A request that never started holds no model selection or page; building their owners here
        // would cost the redirection answer that cancels such a request.
        if (lazyLocalModelOwner.isInitialized()) localModelOwner.clearSelection(modelSelection)
        modelSelection = null
        session.value?.close()
        mutableSession.value = null
        startChime?.let(chimes::startAbandoned)
        startChime = null
        finished?.call?.close()
        callScreen.dismiss()
        foreground.stop()
        if (lazyPages.isInitialized()) pages.setVoiceConnected(VoiceOwner.CALL, false)
        // IDLE finishes the native Activity immediately. A failed startup must
        // publish FAILED directly so its failure cause remains visible.
        mutableState.value = finalState
    }

    override fun close() {
        cancel()
        if (lazyGlasses.isInitialized()) {
            glasses.takeActionsFirst(this, null)
            glasses.claimVoice(this, false)
        }
        context.unregisterReceiver(hangupReceiver)
        scope.cancel()
    }
}

/** The call session's keys and the shell keys that [forwardCallIssues] lists them under. */
private val CALL_SESSION_KEYS =
    mapOf(
        VoiceIssueKey.AUDIO_ROUTE to VoiceIssueKey.CALL_AUDIO_ROUTE,
        VoiceIssueKey.CONNECTION to VoiceIssueKey.CALL_CONNECTION,
        VoiceIssueKey.GATEWAY to VoiceIssueKey.CALL_GATEWAY,
        VoiceIssueKey.SERVER_NOT_READY to VoiceIssueKey.CALL_SERVER_NOT_READY,
    )

/**
 * Lists each problem of the current call session's list in [shell] under its CALL_ key, as a new
 * occurrence for each raise, and resolves it when the session resolves it or ends. Returns only when
 * cancelled.
 */
internal suspend fun forwardCallIssues(
    sessions: Flow<VoiceIssues?>,
    shell: VoiceIssues,
) {
    sessions.collectLatest { call ->
        shell.resolve(*CALL_SESSION_KEYS.values.toTypedArray())
        if (call == null) return@collectLatest
        val forwarded = mutableMapOf<VoiceIssueKey, Long>()
        call.state.collect { state ->
            CALL_SESSION_KEYS.forEach { (own, shellKey) ->
                val entry = state.entries.firstOrNull { it.key == own }
                if (entry == null) {
                    if (forwarded.remove(own) != null) shell.resolve(shellKey)
                } else if (forwarded[own] != entry.id) {
                    forwarded[own] = entry.id
                    shell.raise(shellKey, entry.message)
                }
            }
        }
    }
}

/** The call session's key for the shell key [shellKey], or null for a key the session does not write. */
private fun callSessionKey(shellKey: VoiceIssueKey): VoiceIssueKey? =
    CALL_SESSION_KEYS.entries.firstOrNull { it.value == shellKey }?.key
