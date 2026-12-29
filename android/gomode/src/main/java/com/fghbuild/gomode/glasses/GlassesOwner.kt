// Owns the one pair of glasses across Activities: scanning, the saved device, auto-connect, reconnection, frames, input.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.fghbuild.eveng2.G2ArmConnector
import com.fghbuild.eveng2.G2Glasses
import com.fghbuild.eveng2.G2PairScanner
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeDeviceError
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.sdk.v1.ClientExtensions
import com.fghbuild.gomode.sdk.v1.Display
import com.fghbuild.gomode.sdk.v1.InputDevice
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.ble.HaloConnection
import com.fghbuild.halo.ble.HaloDeviceType
import com.fghbuild.halo.ble.HaloScannedDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The log tag of the glasses link, its foreground service, and its companion association. */
internal const val GLASSES_LOG_TAG = "GoModeGlasses"

internal const val RECONNECT_INITIAL_DELAY_MS = 2_000L
internal const val RECONNECT_MAX_DELAY_MS = 60_000L

// Actions a slow collector may lag behind; a person gestures far slower than one is handled.
private const val ACTION_BUFFER = 8

private const val MINUTE_MS = 60_000L

/** How many of the latest [GlassesOwner.inputs] it keeps. */
internal const val GLASSES_INPUT_HISTORY = 20

/** The glasses connection as the glasses screen and the link notification show it. */
internal sealed interface GlassesLink {
    /** The state in a word or two, as a screen reader says it, such as "Reconnecting". */
    @get:StringRes
    val label: Int
        get() =
            when (this) {
                Disconnected -> R.string.glasses_link_disconnected
                Connecting -> R.string.glasses_link_connecting
                is Connected -> R.string.glasses_link_connected
                is Reconnecting -> R.string.glasses_link_reconnecting
            }

    /** What the user can do about the link, or null when [label] says it all. */
    @get:StringRes
    val guidance: Int?
        get() =
            when (this) {
                Disconnected, is Connected -> {
                    null
                }

                Connecting -> {
                    R.string.glasses_link_waiting
                }

                is Reconnecting -> {
                    when (problem) {
                        GlassesProblem.UNREACHABLE -> R.string.glasses_link_unreachable
                        GlassesProblem.UNRESPONSIVE -> R.string.glasses_link_unresponsive
                    }
                }
            }

    data object Disconnected : GlassesLink

    data object Connecting : GlassesLink

    /**
     * The glasses are up and show [display], one screen of which shows what [screenFit] fits.
     * [input] declares their inputs and identifiable sources for MCP.
     */
    data class Connected(
        val display: Display,
        val screenFit: ScreenFit,
        val input: InputDevice?,
    ) : GlassesLink {
        // The voiceImage built last, for the status text it measured.
        private var builtVoiceImage: GlassesVoiceImage? = null

        /**
         * The voice image's layout on [display], or null when it draws no images. It is built once per
         * language of [resources], whose "Listening…" sizes its status row, for the owner, which draws it,
         * and the transcript, which fits the conversation to it; both run on the main thread, as its paints
         * measure for one thread at a time.
         */
        fun voiceImage(resources: Resources): GlassesVoiceImage? {
            if (!display.drawsImages) return null
            val listening = resources.getString(R.string.voice_activity_listening)
            return builtVoiceImage?.takeIf { it.listening == listening }
                ?: GlassesVoiceImage(display, listening).also { builtVoiceImage = it }
        }
    }

    /** The connection ended or failed with [problem]; the owner tries again on its own. */
    data class Reconnecting(
        val problem: GlassesProblem,
    ) : GlassesLink
}

/** Why the glasses are not connected, in terms the user can act on. */
internal enum class GlassesProblem {
    // No connection came up, or the radio link dropped: off, out of range, or asleep.
    UNREACHABLE,

    // Connected glasses did not take the app or the text.
    UNRESPONSIVE,
}

/** Glasses a scan found; [rssi] is null for an Even G2 pair, whose arms each have their own. */
internal data class ScannedGlasses(
    val device: GlassesDevice,
    val name: String,
    val rssi: Int?,
)

internal data class GlassesState(
    val link: GlassesLink = GlassesLink.Disconnected,
    val scanning: Boolean = false,
    val devices: List<ScannedGlasses> = emptyList(),
    val saved: GlassesDevice? = null,
    val autoConnect: Boolean = false,
    // A failure that stopped scanning or prevented a connection attempt.
    val error: UserText? = null,
    // Whether GlassesOwner.toggleLogo keeps the Go Mode logo up on the glasses.
    val logoPinned: Boolean = false,
    // The connected glasses' GlassesDisplay.batteries; empty without a connection.
    val batteries: List<GlassesBattery> = emptyList(),
    // Whether Android has no companion association for the saved glasses while no request for one runs:
    // it was refused, or removed, as when a reinstall restored the settings without it.
    val unassociated: Boolean = false,
    // Android's companion consent dialog, until the glasses screen launches it; see GlassesOwner.associate.
    val consent: IntentSender? = null,
)

/**
 * The application owns one so the glasses stay connected across Activity replacement. One pair, a
 * Halo or an Even G2, is saved and connected at a time; connecting to another replaces it. A
 * connection to the saved glasses lasts until [disconnect], [forget], the end of [parentScope], or
 * a permanent failure. This is the only reconnection policy for either model: each attempt is one
 * session of the model's SDK. Auto-connect starts that connection when [start] first sees the saved
 * settings, and when [updateAutoConnect] turns it on while no connection runs. Every connection
 * shows the latest [show] frame, a [showNotification] phone notification over it, or a [notify] notice
 * over both, reports its [actions] and swipes, keeps its battery readings in [state] for every screen
 * that shows them, and offers its [microphone] and [sensing], if it has them, and recognizes nods and
 * shakes during input inspection or active voice. Swipes, nods, and shakes are its [wearerInputs].
 * While that frame is blank, a connection first plays a short greeting that confirms it on the
 * glasses. A voice session that [trackVoice] follows plays it again when it starts while none runs, and
 * keeps the logo up while sessions connect, then fades it out; when the last such session ends, the logo
 * collapses like a picture tube switching off. Content that is not blank, or a notice, ends either
 * animation, except that the voice screen of a session without words yet shows around the greeting on
 * glasses with room for both; a notification only draws over it. Each problem
 * that the voiceIssues list gains becomes a notice (see showVoiceIssues). Callers hold BLUETOOTH_SCAN
 * before [startScan] and BLUETOOTH_CONNECT before [connect]; the owner checks BLUETOOTH_CONNECT again
 * before connecting on its own.
 *
 * The first attempt of a [connect] is direct, so a pair just scanned or chosen connects at once or
 * fails within the SDK's deadline. Every later attempt is a background connection: one pending GATT
 * client per radio link that Android's controller connects when the glasses next advertise, with no
 * deadline and no repeated attempts while they stay off or away. Each attempt follows a delay that
 * doubles from [RECONNECT_INITIAL_DELAY_MS] to [RECONNECT_MAX_DELAY_MS] and resets after each
 * successful connection: glasses that connect and then fail, such as an Even G2 that does not accept
 * AUTH, are not reconnected in a tight loop. A background attempt waits for Bluetooth to be on and
 * ends when Bluetooth turns off, since the stack's restart may forget pending connections; the next
 * attempt arms again once Bluetooth is back. Cancelling an attempt, by [disconnect], [forget],
 * [connect] to other glasses, or the end of [parentScope], releases its pending GATT clients.
 *
 * Halo scans and connects through [halo], Even G2 through [g2Scanner] and [g2Connector], reading its
 * font table and decoding its microphone on [ioDispatcher]; the link logic depends on [GlassesDisplay]
 * alone. A scan looks for both models at once.
 *
 * The owner's coroutines, including a connected Even G2's heartbeat, run on the main thread as
 * children of [parentScope], the application's: cancelling it ends the owner and its connection.
 * The application holds the process for each link with [holdProcessWhileLinked], so the link
 * outlives the app's screens.
 *
 * [associate] asks Android for a companion association with glasses the user connects, or with connected
 * glasses that lack one, through [GlassesCompanion]. Once [start]ed, the owner keeps only the saved
 * glasses' association, so [forget] and connecting other glasses remove the previous one. With it, Android
 * binds [GlassesCompanionService] when the saved glasses come back, after the process died or the phone
 * restarted, and that service calls [appeared], which [start]s the owner: auto-connect then connects them,
 * and the link's [holdProcessWhileLinked] may start its foreground service from the background. Without an
 * association, the link comes back only when Go Mode opens. The owner stays the only reconnection policy:
 * an appearance never ends or replaces a link, and does nothing with auto-connect off.
 */
internal class GlassesOwner(
    parentScope: CoroutineScope,
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val halo: HaloConnection,
    private val g2Scanner: G2PairScanner,
    g2Connector: G2ArmConnector,
    voiceIssues: VoiceIssues,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * The wall clock in milliseconds since the epoch: the voice image's time, when its minute turns, when
     * each input arrived, and which phone notifications are recent enough to show.
     */
    val clock: () -> Long = System::currentTimeMillis,
) {
    private val appContext = context.applicationContext

    /** Resolves the text that the glasses show in the phone's current locale. */
    val resources: Resources get() = appContext.resources

    // TODO(hardware): move off the main thread the work that skips 40 to 50 frames as a voice
    // call starts with Even G2 glasses linked; this scope's link coroutines share that thread.
    // Identify it from a Perfetto trace (sched, gfx, view, am) across a call start on a phone.
    private val scope =
        parentScope.coroutineContext.let { parent ->
            CoroutineScope(parent + SupervisorJob(parent[Job]) + Dispatchers.Main.immediate)
        }
    private val g2 = G2Glasses(g2Connector, scope, decoding = ioDispatcher, log = { Log.i(GLASSES_LOG_TAG, it) })
    private val companion = GlassesCompanion(appContext)

    // Halo devices a scan found by address; connecting prefers them to a device made from the address.
    private val scanned = mutableMapOf<String, BluetoothDevice>()
    private val frame = MutableStateFlow<GlassesFrame>(GlassesFrame.Text(""))
    private val notice = MutableStateFlow<Notice?>(null)

    // The phone notification that [showNotification] shows, below [notice], until [endNotification].
    private val notification = MutableStateFlow<ShownNotification?>(null)

    // Takes [notice] down its reading time after the glasses first draw it.
    private var noticeJob: Job? = null

    // The animation frame over [frame], set by the connection that plays it.
    private val animation = MutableStateFlow<PlayedFrame?>(null)
    private var animationJob: Job? = null

    // Requests to play an animation, from [toggleLogo] and voice, which only a connection collects.
    private val animationRequests =
        MutableSharedFlow<AnimationRequest>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val mutableActions = MutableSharedFlow<GlassesAction>(extraBufferCapacity = ACTION_BUFFER)
    private val mutableWearerInputs = MutableSharedFlow<WearerInput>(extraBufferCapacity = ACTION_BUFFER)
    private var scanJob: Job? = null
    private var linkJob: Job? = null

    // The current associate request; Android's answers to any other one are dropped.
    private var associateJob: Job? = null
    private var started = false

    // Whether the Bluetooth adapter is on, from now on while collected.
    private val bluetoothOn: Flow<Boolean> =
        callbackFlow {
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        context: Context,
                        intent: Intent,
                    ) {
                        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                        trySend(state == BluetoothAdapter.STATE_ON)
                    }
                }
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            trySend(appContext.getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true)
            awaitClose { appContext.unregisterReceiver(receiver) }
        }.distinctUntilChanged()

    private val mutableInputs = MutableStateFlow<List<GlassesInput>>(emptyList())

    /**
     * The latest [GLASSES_INPUT_HISTORY] [GlassesDisplay.events] of every connection, newest first,
     * so the wearer sees what the glasses report for each gesture.
     */
    val inputs: StateFlow<List<GlassesInput>> = mutableInputs.asStateFlow()

    // Open inspectInputs handles; main thread only.
    private val inspections = MutableStateFlow(0)

    // A manual or call voice observer can be replaced independently of the others.
    // Each observer's VoicePhase, for observers whose session is not off.
    private val activeVoiceObservers = MutableStateFlow(emptyMap<Any, VoicePhase>())

    private val mutableState = MutableStateFlow(GlassesState())
    val state: StateFlow<GlassesState> = mutableState.asStateFlow()

    /**
     * Whether the wearer can start voice from outside the app: a service is active to talk to, and no
     * voice session that [trackVoice] follows is starting or running. The link notification
     * offers its Talk action while this holds; see [GlassesService].
     */
    val talkAvailable: StateFlow<Boolean> =
        combine(settingsRepository.settings, activeVoiceObservers) { settings, voice ->
            settings.activeServiceURL.isNotBlank() && voice.isEmpty()
        }.stateIn(scope, SharingStarted.Eagerly, false)

    // Owners of calls that start or run before their session exists; main thread only.
    private val voiceClaims = mutableSetOf<Any>()

    /**
     * Whether a voice session starts or runs: one that [trackVoice] follows, or a call that
     * [claimVoice] holds before its session exists. Main thread only.
     */
    val voiceActive: Boolean get() = activeVoiceObservers.value.isNotEmpty() || voiceClaims.isNotEmpty()

    /** Whether a voice session that [trackVoice] follows starts or runs. */
    val voiceRuns: Flow<Boolean> = activeVoiceObservers.map { it.isNotEmpty() }.distinctUntilChanged()

    /** Holds [voiceActive] for [owner]'s call while [claimed]. Main thread only. */
    fun claimVoice(
        owner: Any,
        claimed: Boolean,
    ) {
        if (claimed) voiceClaims += owner else voiceClaims -= owner
    }

    private val mutableMicrophone = MutableStateFlow<GlassesMicrophone?>(null)

    /** The connected glasses' microphone, or null while no connected glasses have one. */
    val microphone: StateFlow<GlassesMicrophone?> = mutableMicrophone.asStateFlow()

    private val mutableSensing = MutableStateFlow<GlassesSensing?>(null)

    /** The connected glasses' sensors, or null while no connected glasses report any. */
    val sensing: StateFlow<GlassesSensing?> = mutableSensing.asStateFlow()

    // The connected glasses' buzzer, while they have one and do not report being off the head.
    @Volatile private var buzzer: GlassesBuzzer? = null

    /**
     * Plays [tones] on the connected glasses' buzzer, as a chime, and returns whether it did: glasses without a
     * buzzer, or off the head, where the wearer would not hear it, play nothing.
     */
    fun chime(tones: List<GlassesTone>): Boolean {
        val connected = buzzer ?: return false
        connected.play(tones)
        return true
    }

    /**
     * The client capability extensions that MCP requests declare for the connected glasses: their
     * display, and their inputs when they produce any. Null without a connection; any thread may read it.
     */
    val connectedExtensions: ClientExtensions?
        get() =
            (state.value.link as? GlassesLink.Connected)?.let { link ->
                ClientExtensions(display = link.display, input = link.input)
            }

    /** The connected glasses' display and [GlassesDisplay.screenFit], or null without a connection. */
    val screen: Flow<GlassesLink.Connected?> =
        state.map { it.link as? GlassesLink.Connected }.distinctUntilChanged()

    fun start() {
        if (started) return
        started = true
        scope.launch {
            // Android's associations follow the saved glasses once the settings load, before state shows them.
            var synced = false
            var associated: GlassesDevice? = null
            settingsRepository.settings.collect { settings ->
                val sync = settings.loadState == SettingsLoadState.Ready && (!synced || associated != settings.glasses)
                if (sync) {
                    companion.keepOnly(settings.glasses)
                    synced = true
                    associated = settings.glasses
                }
                mutableState.update { it.copy(saved = settings.glasses, autoConnect = settings.glassesAutoConnect) }
                if (sync) updateUnassociated()
            }
        }
        scope.launch {
            val settings = settingsRepository.settings.first { it.loadState == SettingsLoadState.Ready }
            val saved = settings.glasses
            val skipped =
                when {
                    saved == null -> "no saved glasses"
                    !settings.glassesAutoConnect -> "auto-connect is off"
                    !hasConnectPermission() -> "no Nearby devices permission"
                    linkRuns -> "a link runs"
                    else -> null
                }
            Log.i(
                GLASSES_LOG_TAG,
                skipped?.let { "Auto-connect skipped: $it" } ?: "Auto-connect connects the saved glasses",
            )
            saved?.takeIf { skipped == null }?.let(::connect)
        }
    }

    /**
     * Asks Android to associate [device], which the user just [connect]ed or which is
     * [GlassesState.unassociated], unless it already is. The association lets Android wake Go Mode when the
     * glasses come back, and lets them open the call screen over another app. The request waits for the link
     * to connect, since Android's dialog finds the glasses at once only then (see [GlassesCompanion]). The
     * dialog waits in [GlassesState.consent] for the glasses screen to launch it and call [consentLaunched].
     * A refusal or failure leaves the glasses [GlassesState.unassociated] and the connection as it is. The
     * next request, [disconnect], and [forget] end the request: Android's later answers to it change nothing.
     */
    fun associate(device: GlassesDevice) {
        endAssociation()
        // Lazy, so that associateJob holds the request before its body runs, which Main.immediate would
        // otherwise do before launch returns.
        val next =
            scope.launch(start = CoroutineStart.LAZY) {
                val request = currentCoroutineContext().job
                val link = state.map { it.link }.first { it is GlassesLink.Connected || it == GlassesLink.Disconnected }
                if (link == GlassesLink.Disconnected || !companion.missing(device)) {
                    endAssociation()
                    return@launch
                }
                companion.associate(
                    device,
                    launchConsent = { consent ->
                        if (associateJob === request) mutableState.update { it.copy(consent = consent) }
                    },
                    onEnd = { if (associateJob === request) endAssociation() },
                )
            }
        associateJob = next
        updateUnassociated()
        next.start()
    }

    /**
     * Reads whether the saved glasses are [GlassesState.unassociated] from Android, which holds the only record
     * and reports no removal. The owner reads it when the saved glasses or the request changes; the glasses
     * screen does when it resumes, since the user can remove the association in Android's settings.
     */
    fun updateUnassociated() {
        mutableState.update {
            it.copy(unassociated = associateJob == null && it.saved != null && companion.missing(it.saved))
        }
    }

    // Ends the current associate request and withdraws its consent dialog if the screen has not launched it.
    private fun endAssociation() {
        associateJob?.cancel()
        associateJob = null
        mutableState.update { it.copy(consent = null) }
        updateUnassociated()
    }

    /** The glasses screen launched [GlassesState.consent]. */
    fun consentLaunched() {
        mutableState.update { it.copy(consent = null) }
    }

    /**
     * Android reports that the glasses of the companion association [associationId] appeared; see
     * [GlassesCompanionService]. Starts the owner when they are the saved glasses and auto-connect is on.
     */
    fun appeared(associationId: Int) {
        scope.launch {
            val saved = settingsRepository.settings.first { it.loadState == SettingsLoadState.Ready }.glasses
            val ours = saved != null && companion.matches(associationId, saved)
            val outcome = if (ours) "the saved glasses" else "ignored, not the saved glasses"
            Log.i(GLASSES_LOG_TAG, "Companion association $associationId appeared: $outcome")
            if (ours) start()
        }
    }

    /**
     * Each action of the connected glasses that every [takeActionsFirst] handler leaves; see
     * [GlassesDisplay.actions], while nobody [inspectInputs]. While nothing collects them, as when
     * no Activity collects them and no handler took the action, it instead shows a notice that says
     * why it cannot act: a voice start or toggle asks to open Go Mode, since Android lets a visible app
     * start the microphone where a gesture alone cannot, or to add a service when none is active.
     */
    val actions: SharedFlow<GlassesAction> = mutableActions.asSharedFlow()

    /**
     * The wearer's inputs on the connected glasses while nobody [inspectInputs]: each swipe, see
     * [GlassesDisplay.swipes], and each nod (yes) and shake (no) while voice is active. [inputs] also
     * lists these gestures. An input that nothing collects, as when no held content shows, is lost.
     */
    val wearerInputs: SharedFlow<WearerInput> = mutableWearerInputs.asSharedFlow()

    /**
     * Until [phase] completes or the observer is cancelled, follows one voice session's phase: the
     * connection's shared detector recognizes and forwards head gestures while it runs, and the glasses
     * show the greeting, the Go Mode logo, when it starts while no other session runs, and the farewell
     * when it ends while no other session runs. The greeting's logo stays up, an arc orbiting its ring,
     * while any followed session is in VoicePhase.CONNECTING, unless content, a notice, or the farewell
     * ends it. Main thread only.
     */
    suspend fun trackVoice(phase: Flow<VoicePhase>) {
        val observer = Any()
        try {
            phase.distinctUntilChanged().collect { current ->
                activeVoiceObservers.update {
                    if (current ==
                        VoicePhase.OFF
                    ) {
                        it - observer
                    } else {
                        it + (observer to current)
                    }
                }
            }
        } finally {
            activeVoiceObservers.update { it - observer }
        }
    }

    // Glasses off the head make no gestures, so their motion sensors stay off; unknown wear counts as worn.
    private suspend fun recognizeHeadGestures(glasses: GlassesSensing) {
        combine(activeVoiceObservers, inspections, glasses.worn) { voice, count, worn ->
            (voice.isNotEmpty() || count > 0) && worn != false
        }.distinctUntilChanged()
            .collectLatest { enabled -> if (enabled) detectHeadGestures(glasses) }
    }

    // The motion reader leaves the light sensor to the diagnostic panel, which can poll it on demand.
    private suspend fun detectHeadGestures(glasses: GlassesSensing) {
        Log.i(GLASSES_LOG_TAG, "Head gestures: motion sensors on")
        val detector = HeadGestureDetector { Log.i(GLASSES_LOG_TAG, it) }
        try {
            glasses.motion.collect { sensors ->
                val followed = activeVoiceObservers.value.isNotEmpty()
                val inspecting = inspections.value > 0
                if (!followed && !inspecting) return@collect
                // TODO(hardware): Adjusting the frames and taking them off can both produce false nods.
                // On Faceclaw/45, the wearer observed about four seconds before removal reports not worn,
                // which then stops this collection. Temporarily log each pitch and heading reading alongside
                // gesture and wear events to find a way to reject handling while keeping deliberate nods
                // responsive.
                val pitch = sensors.acceleration?.let(::pitchDegrees)
                val answer = detector.accept(SystemClock.elapsedRealtime(), pitch, sensors.heading) ?: return@collect
                if (followed && !inspecting) {
                    mutableWearerInputs.tryEmit(headInput(answer))
                }
                record(GlassesEvent(answer.gesture))
            }
        } finally {
            Log.i(GLASSES_LOG_TAG, "Head gestures: motion sensors off")
        }
    }

    // Each owner's handler in the order they took actions; main thread only, like every action.
    private val firstActionHandlers = LinkedHashMap<Any, (GlassesAction) -> Boolean>()

    /**
     * Until the returned handle closes, recognizes head gestures even without voice and shows the
     * latest [inputs] on the glasses. Gestures act only when all inspection handles are closed.
     * Handles nest; closing one twice releases it once. Main thread only.
     */
    fun inspectInputs(): AutoCloseable {
        inspections.update { it + 1 }
        var open = true
        return AutoCloseable {
            if (open) {
                open = false
                inspections.update { it - 1 }
            }
        }
    }

    /**
     * Offers each action to [owner]'s [handler] before [actions]; it returns whether it acted on the action.
     * Work that outlives every Activity, such as a voice call or voice started from the glasses, ends
     * through it. Handlers see each action in the order their owners took them, until one acts. Null
     * removes [owner]'s handler.
     */
    fun takeActionsFirst(
        owner: Any,
        handler: ((GlassesAction) -> Boolean)?,
    ) {
        if (handler == null) firstActionHandlers.remove(owner) else firstActionHandlers[owner] = handler
    }

    /**
     * Shows [frame] on the glasses now and after every reconnection, as [GlassesDisplay.showText] or
     * [GlassesImageDisplay.showImage]; a text with a status line draws as the voice image on glasses
     * that draw images, as GlassesVoiceImage.kt says. An image or text that is not blank ends the logo
     * animation that plays, except that a [GlassesFrame.Text.status] line under blank text shows around the
     * greeting where the voice image has room for both. It ends a [notify] notice unless it only reports state: a status
     * line under blank text, or under the [GlassesFrame.Text.source] the frame before it showed. So a status
     * line that changes, such as Listening… to Thinking…, leaves a notice up even where it cuts the content
     * differently or draws another icon, and new words end it.
     */
    fun show(frame: GlassesFrame) {
        val before = this.frame.value as? GlassesFrame.Text
        this.frame.value = frame
        if (frame is GlassesFrame.Text && frame.shownText.isBlank()) return
        val statusOnly =
            frame is GlassesFrame.Text &&
                frame.status != null &&
                (frame.text.isBlank() || frame.source == before?.source)
        if (!statusOnly) endNotice()
        if (animation.value?.shownWith(frame) != true) endAnimation()
    }

    /**
     * Shows [message] over the [show] frame on the connected glasses: feedback for a gesture's action, or
     * a voice error. It stays for its reading time, [glassesPageMillis], counted from when the glasses
     * draw it, since a busy link can delay the drawing by seconds; it ends sooner when [show] sends
     * content, as [show] describes, at the next notice, or when the connection ends. Without a
     * connection it shows nothing.
     */
    fun notify(message: String) {
        Log.i(GLASSES_LOG_TAG, "Glasses notice: $message")
        endNotice()
        if (state.value.link !is GlassesLink.Connected) return
        endAnimation()
        notice.value = Notice(message)
    }

    /**
     * Shows each of [frames], one phone notification's latest frame, over the [show] frame and the logo
     * animation on the glasses, below a notice and input inspection, and returns [GLASSES_NOTIFICATION_MS]
     * after the glasses first draw any of them; a new frame does not restart that time. When the call
     * returns or its caller cancels it to show another, the last frame stays up until the next call's
     * first frame replaces it or [endNotification] takes it down, so consecutive notifications never flash
     * the [show] frame between them. Never logs [frames]: see PhoneNotifications. Main thread only; one
     * caller, showPhoneNotifications.
     */
    suspend fun showNotification(frames: Flow<GlassesFrame>) =
        coroutineScope {
            val drawn = CompletableDeferred<Unit>()
            val updates = launch { frames.collect { notification.value = ShownNotification(it, drawn) } }
            drawn.await()
            delay(GLASSES_NOTIFICATION_MS)
            updates.cancel()
        }

    /** Takes down the phone notification that [showNotification] left up. Main thread only. */
    fun endNotification() {
        notification.value = null
    }

    private val mutablePinned = MutableStateFlow<GlassesPin?>(null)

    /**
     * The live phone notification that the voice screen keeps above its conversation, or null; its one
     * writer, showPhoneNotifications, sets it only while a voice session runs, and voice transcripts read it.
     */
    val pinned: StateFlow<GlassesPin?> = mutablePinned.asStateFlow()

    /** Makes [pin] the [pinned] row. Main thread only; one caller, showPhoneNotifications. */
    fun pin(pin: GlassesPin?) {
        mutablePinned.value = pin
    }

    // Starts [drawn]'s reading time once, if it is still the notice.
    private fun noticeDrawn(drawn: Notice) {
        if (notice.value !== drawn || noticeJob != null) return
        noticeJob =
            scope.launch {
                delay(glassesPageMillis(drawn.message))
                if (notice.value === drawn) notice.value = null
            }
    }

    /**
     * On the connected glasses, plays the connection greeting again and keeps its last frame, the logo,
     * up without a deadline; the next call takes it down. Content from [show] or a [notify] notice also
     * ends it. Does nothing without a connection.
     */
    fun toggleLogo() {
        if (state.value.logoPinned) {
            endAnimation()
        } else if (state.value.link is GlassesLink.Connected) {
            endNotice()
            mutableState.update { it.copy(logoPinned = true) }
            animationRequests.tryEmit(AnimationRequest(LogoAnimation.GREETING))
        }
    }

    private fun endAnimation() {
        mutableState.update { it.copy(logoPinned = false) }
        animationJob?.cancel()
    }

    private fun endNotice() {
        noticeJob?.cancel()
        noticeJob = null
        notice.value = null
    }

    private fun record(event: GlassesEvent) {
        Log.i(GLASSES_LOG_TAG, "Glasses input: $event")
        val shown = GlassesInput(clock(), event)
        mutableInputs.update { (listOf(shown) + it).take(GLASSES_INPUT_HISTORY) }
    }

    private fun act(action: GlassesAction) {
        when {
            inspections.value > 0 -> {}

            firstActionHandlers.values.toList().any { it(action) } -> {}

            mutableActions.subscriptionCount.value == 0 -> {
                val notice =
                    when (action) {
                        GlassesAction.TOGGLE_MUTE -> {
                            R.string.glasses_notice_voice_off
                        }

                        GlassesAction.START_VOICE, GlassesAction.TOGGLE_VOICE -> {
                            if (settingsRepository.settings.value.activeServiceURL
                                    .isBlank()
                            ) {
                                R.string.glasses_notice_add_service
                            } else {
                                R.string.glasses_notice_open_app
                            }
                        }
                    }
                notify(appContext.getString(notice))
            }

            else -> {
                mutableActions.tryEmit(action)
            }
        }
    }

    fun startScan() {
        if (scanJob?.isActive == true) return
        scanned.clear()
        mutableState.update { it.copy(scanning = true, devices = emptyList(), error = null) }
        val halos =
            halo
                .scan()
                .filter { it.type == HaloDeviceType.HALO }
                .map { result -> result.toItem().also { scanned[result.device.address] = result.device } }
        val g2Pairs =
            g2Scanner
                .pairs()
                .map { ScannedGlasses(GlassesDevice.EvenG2(it), "Even G2 ${it.id}", null) }
        scanJob =
            scope.launch {
                merge(halos, g2Pairs)
                    .catch { error ->
                        val failure = UserText.Failure(R.string.glasses_failed_scan, error.describeDeviceError())
                        mutableState.update { it.copy(scanning = false, error = failure) }
                    }.collect { item ->
                        val key = item.device.key()
                        mutableState.update { current ->
                            current.copy(
                                devices =
                                    (current.devices.filterNot { it.device.key() == key } + item)
                                        .sortedWith(compareBy({ it.name }, { it.device.key() })),
                            )
                        }
                    }
            }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        mutableState.update { it.copy(scanning = false) }
    }

    /**
     * Saves [device], a scan result or the saved glasses, in place of the saved glasses and keeps it
     * connected, disconnecting the glasses connected before.
     */
    fun connect(device: GlassesDevice) {
        if (!hasConnectPermission()) {
            mutableState.update { it.copy(error = userText(R.string.glasses_error_nearby_devices)) }
            return
        }
        val open: suspend (background: Boolean) -> GlassesDisplay =
            when (device) {
                is GlassesDevice.Halo -> {
                    val bluetooth =
                        scanned[device.address]
                            ?: appContext
                                .getSystemService(BluetoothManager::class.java)
                                .adapter
                                ?.getRemoteDevice(device.address)
                    if (bluetooth == null) {
                        mutableState.update { it.copy(error = userText(R.string.glasses_error_no_bluetooth)) }
                        return
                    }
                    { background -> HaloGlasses.connect(appContext, halo, bluetooth, background) }
                }

                is GlassesDevice.EvenG2 -> {
                    { background -> EvenG2Glasses.connect(g2, device.pair, background, scope, ioDispatcher) }
                }
            }
        stopScan()
        mutableState.update { it.copy(link = GlassesLink.Connecting, error = null) }
        replaceLink(open)
        scope.launch { settingsRepository.updateGlasses(device) }
    }

    /** Stops the connection and its reconnection, clearing the display when the glasses are reachable. */
    fun disconnect() {
        endAssociation()
        replaceLink(null)
        mutableState.update { it.copy(link = GlassesLink.Disconnected) }
    }

    fun forget() {
        disconnect()
        scope.launch { settingsRepository.updateGlasses(null) }
    }

    /**
     * Saves [enabled]. Turning auto-connect on also connects to the saved glasses unless a connection
     * runs; like [connect], it reports a missing BLUETOOTH_CONNECT as the error.
     */
    fun updateAutoConnect(enabled: Boolean) {
        scope.launch { settingsRepository.updateGlassesAutoConnect(enabled) }
        val saved = settingsRepository.settings.value.glasses
        if (enabled && saved != null && !linkRuns) connect(saved)
    }

    // Whether a connection to glasses is connecting, connected, or waiting to reconnect.
    private val linkRuns: Boolean get() = linkJob?.isActive == true

    // The previous link finishes clearing and closing its glasses before the next one connects.
    // A pinned logo survives automatic reconnection, not a deliberate new link or disconnection. The
    // batteries go at once, before the previous link has finished.
    private fun replaceLink(connect: (suspend (background: Boolean) -> GlassesDisplay)?) {
        mutableState.update { it.copy(logoPinned = false, batteries = emptyList()) }
        val previous = linkJob
        previous?.cancel()
        // A stopped link stays in linkJob, so a connection after disconnect() also waits for its
        // glasses to close.
        linkJob =
            connect?.let {
                scope.launch {
                    previous?.join()
                    keepConnected(it)
                }
            } ?: previous
    }

    // Runs until cancelled, or until a permanent failure leaves the glasses disconnected.
    private suspend fun keepConnected(connect: suspend (background: Boolean) -> GlassesDisplay) {
        var retryDelayMs = RECONNECT_INITIAL_DELAY_MS
        var background = false
        while (true) {
            // A retry keeps showing why the previous attempt ended until this one connects.
            mutableState.update {
                if (it.link is GlassesLink.Reconnecting) {
                    it
                } else {
                    it.copy(
                        link = GlassesLink.Connecting,
                    )
                }
            }
            val ending =
                try {
                    val glasses = if (background) connectInBackground(connect) else connect(false)
                    retryDelayMs = RECONNECT_INITIAL_DELAY_MS
                    showUntilClosed(glasses)
                } catch (e: GlassesException) {
                    Log.w(GLASSES_LOG_TAG, "Glasses connection failed: ${e.message}")
                    e
                }
            if (ending.permanent) {
                currentCoroutineContext().ensureActive()
                val failure = ending.userMessage ?: UserText.Failure(R.string.glasses_failed_connect, null)
                mutableState.update { it.copy(link = GlassesLink.Disconnected, error = failure) }
                return
            }
            // A disconnect or a switch to other glasses cancels this link; it must not report a retry.
            currentCoroutineContext().ensureActive()
            mutableState.update { it.copy(link = GlassesLink.Reconnecting(ending.problem)) }
            delay(retryDelayMs)
            retryDelayMs = (retryDelayMs * 2).coerceAtMost(RECONNECT_MAX_DELAY_MS)
            background = true
        }
    }

    // A background attempt, armed while Bluetooth is on and abandoned when it turns off.
    // TODO(hardware): Hypothesis, unverified on a phone: turning Bluetooth off drops a pending
    // background connection without a callback, since AOSP's BluetoothGatt has no adapter-state
    // handling and the stack forgets its clients when it stops. Hence the re-arm here. On a phone,
    // arm a background connection, toggle Bluetooth, and check whether it still connects when the
    // glasses return; if it does, this watch only costs a re-arm.
    private suspend fun connectInBackground(connect: suspend (background: Boolean) -> GlassesDisplay): GlassesDisplay {
        bluetoothOn.first { it }
        return coroutineScope {
            val off =
                launch {
                    bluetoothOn.first { !it }
                    throw GlassesException("Bluetooth turned off")
                }
            try {
                connect(true)
            } finally {
                off.cancel()
            }
        }
    }

    // Reports the link connected, then shows each frame, reports each action, and keeps the state's
    // batteries, the microphone, and the sensors until the connection ends, and returns why it ended:
    // the glasses' close cause once they report one. Cancellation clears the display, best effort, and
    // every exit empties the batteries, drops the microphone, the sensors, and the buzzer, and closes
    // the glasses.
    private suspend fun showUntilClosed(glasses: GlassesDisplay): GlassesException =
        try {
            mutableMicrophone.value = glasses as? GlassesMicrophone
            mutableSensing.value = glasses as? GlassesSensing
            buzzer = glasses as? GlassesBuzzer
            // Connected last, so whoever sees it finds the glasses' microphone, sensors, and buzzer.
            val link = GlassesLink.Connected(glasses.description, glasses.screenFit, glasses.input)
            mutableState.update { it.copy(link = link) }
            coroutineScope {
                if (state.value.logoPinned || frame.value.let { it is GlassesFrame.Text && it.shownText.isBlank() }) {
                    animationJob = launch { play(glasses, link, LogoAnimation.GREETING) }
                }
                val animations =
                    launch {
                        animationRequests.collect {
                            animationJob?.cancel()
                            animationJob = launch { play(glasses, link, it.animation, it.hold) }
                        }
                    }
                val drawing = launch { drawFrames(glasses, link) }
                val acting =
                    launch {
                        launch { glasses.actions.collect(::act) }
                        glasses.swipes.collect { if (inspections.value == 0) mutableWearerInputs.tryEmit(it) }
                    }
                val listening = launch { glasses.events.collect(::record) }
                val recognizing = (glasses as? GlassesSensing)?.let { launch { recognizeHeadGestures(it) } }
                val wearing = launch { whileWorn(glasses as? GlassesBuzzer).collect { buzzer = it } }
                val metering =
                    launch {
                        glasses.batteries.collect { batteries ->
                            mutableState.update { it.copy(batteries = batteries) }
                        }
                    }
                val cause = glasses.closeCause.filterNotNull().first()
                drawing.cancel()
                acting.cancel()
                listening.cancel()
                recognizing?.cancel()
                wearing.cancel()
                metering.cancel()
                animations.cancel()
                Log.w(GLASSES_LOG_TAG, "Glasses connection ended: ${cause.message}")
                cause.asGlassesException()
            }
        } catch (e: GlassesException) {
            Log.w(GLASSES_LOG_TAG, "Glasses stopped responding: ${e.message}")
            glasses.closeCause.value?.asGlassesException() ?: e
        } finally {
            endNotice()
            mutableState.update { it.copy(batteries = emptyList()) }
            mutableMicrophone.value = null
            mutableSensing.value = null
            buzzer = null
            withContext(NonCancellable) { glasses.close() }
        }

    // Plays [played] on [glasses], connected as [link], over the frame, then yields to it, unless the logo
    // is pinned. The greeting fades out on glasses that draw images. With [hold], it holds the logo while a
    // followed voice session connects, playing the waiting loop past GREETING_HOLD_MS, and only
    // READY_HOLD_MS once none does.
    private suspend fun play(
        glasses: GlassesDisplay,
        link: GlassesLink.Connected,
        played: LogoAnimation,
        hold: Boolean = false,
    ) {
        val images = glasses is GlassesImageDisplay
        val width = glasses.description.width
        val height = glasses.description.height
        val animate = ValueAnimator.areAnimatorsEnabled()
        val greeting = resources.getString(R.string.glasses_greeting)
        val steps =
            when (played) {
                LogoAnimation.GREETING -> greetingSteps(images, width, height, animate, greeting)
                LogoAnimation.FAREWELL -> farewellSteps(images, width, height, animate)
            }
        val logo = (steps.lastOrNull()?.frame as? GlassesFrame.Image)?.image
        val withVoice =
            played == LogoAnimation.GREETING &&
                !state.value.logoPinned &&
                logo != null &&
                link.voiceImage(resources)?.hasRoomFor(logo) == true

        suspend fun show(
            frame: GlassesFrame,
            durationMs: Long,
        ) {
            animation.value = PlayedFrame(frame, withVoice)
            delay(durationMs)
        }
        try {
            for (step in steps.dropLast(1)) show(step.frame, step.durationMs)
            steps.lastOrNull()?.let { last ->
                if (hold) {
                    show(last.frame, READY_HOLD_MS)
                    val ready = withTimeoutOrNull(last.durationMs - READY_HOLD_MS) { voiceConnected() }
                    if (ready == null) {
                        coroutineScope {
                            val loop = if (animate) waitingSteps(images, width, height, greeting) else emptyList()
                            val waiting =
                                launch { while (loop.isNotEmpty()) loop.forEach { show(it.frame, it.durationMs) } }
                            voiceConnected()
                            waiting.cancel()
                        }
                    }
                } else {
                    show(last.frame, last.durationMs)
                }
            }
            // A pinned logo stays until toggleLogo, content, a notice, or the connection's end cancels it.
            if (state.value.logoPinned) awaitCancellation()
            val shown = animation.value?.image
            if (played == LogoAnimation.GREETING && animate && shown != null) {
                logoFadeSteps(shown).forEach { show(it.frame, it.durationMs) }
            }
        } finally {
            animation.value = null
        }
    }

    // Returns once no followed voice session connects.
    private suspend fun voiceConnected() {
        activeVoiceObservers.first { VoicePhase.CONNECTING !in it.values }
    }

    // Draws on [glasses], connected as [link], what the connection shows: input inspection, a notice, a
    // phone notification, or the animation or frame, in that order, until cancelled. The phone keeps what
    // it last sent and sends nothing for output that equals it, the same text or the same pixels, since a
    // frame that changes in ways the glasses do not show, such as its source, would otherwise send a whole
    // image again. The voice image shows the time, so while the glasses show it, and only then, a ticker
    // draws it again as each minute starts, or at once when one started during the send; a blank display or
    // any other screen wakes nothing.
    private suspend fun drawFrames(
        glasses: GlassesDisplay,
        link: GlassesLink.Connected,
    ) = coroutineScope {
        val images = glasses as? GlassesImageDisplay
        // Image glasses with the layout of their voice image.
        val voice = images?.let { display -> link.voiceImage(resources)?.let { display to it } }
        // Counts the redraws of the voice image that a new minute called for.
        val ticks = MutableStateFlow(0L)
        // The minute that the voice image on the glasses shows, counted from the epoch, or null without one.
        val voiceMinute = MutableStateFlow<Long?>(null)
        launch {
            voiceMinute.collectLatest { minute ->
                if (minute == null) return@collectLatest
                // Sending an image takes long enough for the minute to turn before the glasses show it.
                if (clock() / MINUTE_MS != minute) ticks.update { it + 1 }
                while (true) {
                    delay(MINUTE_MS - clock() % MINUTE_MS)
                    ticks.update { it + 1 }
                }
            }
        }
        var sent: GlassesFrame? = null

        suspend fun send(
            output: GlassesFrame,
            show: suspend () -> Unit,
        ) {
            if (output.showsAs(sent)) return
            show()
            sent = output
        }

        // The inputs inspection shows, if any, and the minutes counted.
        val aside =
            combine(inspections, mutableInputs, ticks) { count, inputs, tick ->
                Pair(inputs.takeIf { count > 0 }, tick)
            }
        combine(frame, animation, notice, notification, aside) { frame, animation, notice, phone, (inputs, tick) ->
            when {
                inputs != null -> Drawn(GlassesFrame.Text(inspectionText(inputs, glasses.screenFit, resources)))
                notice != null -> Drawn(GlassesFrame.Text(notice.message), notice)
                phone != null -> Drawn(phone.frame, notification = phone)
                animation?.shownWith(frame) == true -> drawnWithTick(frame, tick).copy(logo = animation.image)
                else -> drawnWithTick(animation?.frame ?: frame, tick)
            }
        }.distinctUntilChanged()
            .collect { drawn ->
                val shown = drawn.frame
                var drawnMinute: Long? = null
                when (shown) {
                    is GlassesFrame.Text -> {
                        val status = shown.status
                        if (status != null && voice != null) {
                            val (display, layout) = voice
                            val now = clock()
                            val time = glassesClock(now)
                            val image =
                                layout.draw(
                                    appContext.resources,
                                    shown.text,
                                    status,
                                    time,
                                    shown.pin,
                                    shown.widget,
                                    drawn.logo,
                                )
                            send(GlassesFrame.Image(image)) { display.showImage(image) }
                            drawnMinute = now / MINUTE_MS
                        } else {
                            send(GlassesFrame.Text(shown.shownText)) { glasses.showText(shown.shownText) }
                        }
                    }

                    is GlassesFrame.Image -> {
                        // An image shown before the switch to glasses without images clears them.
                        if (images != null) {
                            send(shown) { images.showImage(shown.image) }
                        } else {
                            send(GlassesFrame.Text("")) { glasses.showText("") }
                        }
                    }
                }
                voiceMinute.value = drawnMinute
                drawn.notice?.let(::noticeDrawn)
                drawn.notification?.drawn?.complete(Unit)
            }
    }

    private fun hasConnectPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    // Plays [played] over the frame, below a notice, holding the greeting's logo while voice connects; a
    // pinned logo stays as it is.
    private fun animateVoice(played: LogoAnimation) {
        if (state.value.logoPinned || state.value.link !is GlassesLink.Connected) return
        animationRequests.tryEmit(AnimationRequest(played, hold = played == LogoAnimation.GREETING))
    }

    // Last, so every property notify reads exists: the glasses draw each problem the shell's voice list gains.
    init {
        scope.launch { showVoiceIssues(voiceIssues.state, { resources }, ::notify) }
        scope.launch {
            activeVoiceObservers
                .map { it.isNotEmpty() }
                .distinctUntilChanged()
                // The first value is the idle start, not a session's end.
                .drop(1)
                .collect { voice -> animateVoice(if (voice) LogoAnimation.GREETING else LogoAnimation.FAREWELL) }
        }
    }
}

// One request to play [animation]; with [hold], its last frame stays while a followed voice session connects.
private data class AnimationRequest(
    val animation: LogoAnimation,
    val hold: Boolean = false,
)

/**
 * A voice session's phase as [GlassesOwner.trackVoice] follows it: [CONNECTING] until the session first
 * listens or its transcript has words, then [READY] until it ends; voicePhases derives it.
 */
internal enum class VoicePhase {
    OFF,
    CONNECTING,
    READY,
}

// One [GlassesOwner.notify] call; identity tells a repeated message apart, so each one restarts its time.
private class Notice(
    val message: String,
)

// One frame of a [GlassesOwner.showNotification] call; [drawn], shared by the call's frames, completes
// when the glasses first draw one. Identity tells frames apart, so each one draws.
private class ShownNotification(
    val frame: GlassesFrame,
    val drawn: CompletableDeferred<Unit>,
)

// A frame of a logo animation; [withVoice] when the voice screen has room to show around it.
private class PlayedFrame(
    val frame: GlassesFrame,
    private val withVoice: Boolean,
) {
    val image: Bitmap? get() = (frame as? GlassesFrame.Image)?.image

    // Whether [other] shows around the logo rather than ends it: a voice status without a conversation.
    fun shownWith(other: GlassesFrame): Boolean =
        withVoice && other is GlassesFrame.Text && other.status != null && other.text.isBlank()
}

// A frame the connection draws, the notice or phone notification it shows, if any, and for the voice
// image, which shows the time, the redraws that new minutes called for, so each one draws it again, and
// the [logo] at its centre, if any.
private data class Drawn(
    val frame: GlassesFrame,
    val notice: Notice? = null,
    val notification: ShownNotification? = null,
    val tick: Long? = null,
    val logo: Bitmap? = null,
)

// [frame], with [tick] when it draws as the voice image.
private fun drawnWithTick(
    frame: GlassesFrame,
    tick: Long,
): Drawn = Drawn(frame, tick = tick.takeIf { frame is GlassesFrame.Text && frame.status != null })

// Whether the glasses show this output as they show [other]: the same text, or an image of the same pixels.
private fun GlassesFrame.showsAs(other: GlassesFrame?): Boolean =
    when (this) {
        is GlassesFrame.Text -> this == other
        is GlassesFrame.Image -> other is GlassesFrame.Image && image.sameAs(other.image)
    }

// A transport's own close cause, such as a dropped Halo link, is a retryable loss of reach.
private fun Exception.asGlassesException(): GlassesException =
    this as? GlassesException ?: GlassesException(message ?: "Disconnected", this)

// Identifies scan results of the same glasses across reports.
private fun GlassesDevice.key(): String =
    when (this) {
        is GlassesDevice.Halo -> "halo/$address"
        is GlassesDevice.EvenG2 -> "even-g2/${pair.id}"
    }

// HaloConnection.scan reports only devices whose name it read, so the name is available here.
@SuppressLint("MissingPermission") // Scanning requires BLUETOOTH_CONNECT for names, which the scan already read.
private fun HaloScannedDevice.toItem(): ScannedGlasses =
    ScannedGlasses(GlassesDevice.Halo(device.address), name = device.name ?: "Halo", rssi = rssi)
