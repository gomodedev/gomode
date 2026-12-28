// Manages Go Mode voice gateway sessions via WebRTC, service MCP tools, and Android audio routing.
//
// The pinned setup decides who owns each speech stage, following web/src/VoiceSession.ts. Gateway
// recognition streams the selected voice audio source (VoiceAudioSource.kt) over RTP; device
// recognition sends user.message from SpeechRecognizer and offers no microphone track, because the
// gateway rejects microphone audio for client recognition. Gateway speech plays the remote RTP
// track; device speech mutes it and speaks assistant.text.delta through DeviceSpeechOutput, with
// thinking music while the gateway thinks. Gateway recognition below 48 kHz gets a peer.answer whose
// Opus maxplaybackrate caps the encoder at that rate from the first packet. With either device
// stage, a client turn is idle once the gateway reports idle
// and device playback drained; device recognition listens only while the assistant speaks or the
// turn is idle. A recognized hypothesis during assistant output sends turn.cancel; output of the
// cancelled turn is dropped until the gateway acknowledges with interrupted and the next user turn
// starts thinking. Tool calls still receive results. Device speech survives WebRTC recovery.
//
// The session runs on a control WebSocket (ControlChannel.kt). The gateway answers session.setup
// with peer.plan; each plan replaces the peer connection, whose offer goes in peer.offer once ICE
// gathered a usable candidate, and whose answer comes in peer.answer. session.ready follows once
// media connects, and only then does the microphone track transmit. A network change resumes the
// control WebSocket and keeps the conversation. A peer whose ICE fails after session.ready waits
// PEER_RECOVERY_MS for the gateway's next plan, then starts a new session; before session.ready, or
// when the plan's remote is the provider, whose connection the gateway does not see, it starts one
// at once. A recorder or player that the session uses and that stays stopped also starts a new
// session, whose peer opens both again.
//
// A session whose setup has speech off (VoiceSetupPreference.speechOff) pins it when it starts, so
// a later settings change waits for the next session. It owns speech as device speech does, so the
// gateway sends text alone and the remote track stays muted, but it creates no DeviceSpeechOutput,
// plays no thinking music, only the connection chimes, and a client turn is idle as soon as the
// gateway is idle. The transcript and glasses show the replies. With nothing playing, device
// recognition listens again once the turn is idle; gateway recognition still cancels a turn the user
// talks over.
//
// While voice hears a stream (VoiceAudioSource.kt), which has no echo cancellation, nothing plays
// either, whatever the setup: followHearing silences device speech and thinking music, and turns off
// gateway speech's remote track, so a gateway reply neither shows as speaking nor ducks the
// microphone. A switch back to the phone path restores them mid-conversation. The gateway still
// synthesizes and streams the muted replies, and the phone still receives and decodes them: session.setup
// fixes speech.output for a gateway session, and changing it would cost a reconnect per switch. That cost
// is accepted, unmeasured.
package com.fghbuild.gomode.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.res.Resources
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeError
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.service.DefaultNetworkMonitor
import com.fghbuild.gomode.service.isTransientHTTPStatus
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import com.fghbuild.voicegateway.sdk.v3.AssistantTextDelta
import com.fghbuild.voicegateway.sdk.v3.ContextUpdate
import com.fghbuild.voicegateway.sdk.v3.Error
import com.fghbuild.voicegateway.sdk.v3.MessageEnvelope
import com.fghbuild.voicegateway.sdk.v3.MessageKind
import com.fghbuild.voicegateway.sdk.v3.PeerAnswer
import com.fghbuild.voicegateway.sdk.v3.PeerData
import com.fghbuild.voicegateway.sdk.v3.PeerDataChannel
import com.fghbuild.voicegateway.sdk.v3.PeerOffer
import com.fghbuild.voicegateway.sdk.v3.PeerOutput
import com.fghbuild.voicegateway.sdk.v3.PeerPlan
import com.fghbuild.voicegateway.sdk.v3.PeerPlayback
import com.fghbuild.voicegateway.sdk.v3.PeerRemote
import com.fghbuild.voicegateway.sdk.v3.ReasoningDelta
import com.fghbuild.voicegateway.sdk.v3.SessionSetup
import com.fghbuild.voicegateway.sdk.v3.SessionStatus
import com.fghbuild.voicegateway.sdk.v3.SessionUsage
import com.fghbuild.voicegateway.sdk.v3.Speaker
import com.fghbuild.voicegateway.sdk.v3.SpeechConfig
import com.fghbuild.voicegateway.sdk.v3.TokenUsage
import com.fghbuild.voicegateway.sdk.v3.ToolCall
import com.fghbuild.voicegateway.sdk.v3.ToolCancel
import com.fghbuild.voicegateway.sdk.v3.ToolDeclaration
import com.fghbuild.voicegateway.sdk.v3.ToolResult
import com.fghbuild.voicegateway.sdk.v3.TranscriptDelta
import com.fghbuild.voicegateway.sdk.v3.TranscriptDraft
import com.fghbuild.voicegateway.sdk.v3.TurnCancel
import com.fghbuild.voicegateway.sdk.v3.TurnState
import com.fghbuild.voicegateway.sdk.v3.TurnStatus
import com.fghbuild.voicegateway.sdk.v3.UserMessage
import com.fghbuild.voicegateway.sdk.v3.VoiceConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Response
import org.webrtc.IceCandidate
import org.webrtc.Logging
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import kotlin.math.pow

private const val TAG = "GoModeVoiceSession"
private const val MIC_LEVEL_POLL_MS = 100L
private const val SETUP_TIMEOUT_MS = 15_000L
private const val ICE_GATHERING_TIMEOUT_MS = 10_000L
private const val ICE_DISCONNECTED_GRACE_MS = 5_000L

// How long a ready session's failed peer waits for the gateway's next peer.plan before starting over.
private const val PEER_RECOVERY_MS = 20_000L

// A Wi-Fi to cellular handover can take minutes. DNS, sockets, ICE gathering, and gateway answers
// fail repeatedly until the new route settles, so recovery is bounded by time, not attempts.
internal const val RECOVERY_BUDGET_MS = 5 * 60_000L
internal const val RECOVERY_STABLE_MS = 30_000L
private const val RECOVERY_INITIAL_DELAY_MS = 1_000L
private const val RECOVERY_BACKOFF_FACTOR = 1.5
private const val RECOVERY_MAX_DELAY_MS = 30_000L

/** Conservative data-channel/model-safe bound for a recovery context update. */
internal const val MAX_RECOVERY_CONTEXT_CHARS = 8_000
private val sdpWhitespaceRegex = Regex("\\s+")

private val emptyObjectSchema = JsonObject(mapOf("type" to JsonPrimitive("object")))

// Output of a turn the user cancelled; dropped until the next user turn starts thinking.
private val cancelledTurnOutput =
    setOf(
        MessageKind.AssistantTextDelta,
        MessageKind.ReasoningDelta,
        MessageKind.TranscriptDelta,
        MessageKind.TurnStatus,
        MessageKind.SpeechStarted,
        MessageKind.SpeechEnded,
    )

/** Progress of a device-recognized barge-in through the gateway. */
private enum class ClientCancellation {
    NONE,
    PENDING,
    ACKNOWLEDGED,
}

private fun normalizedToolSchema(schema: JsonElement?): JsonObject =
    (schema as? JsonObject)?.takeUnless { it.isEmpty() } ?: emptyObjectSchema

/**
 * Declares prepared catalog and native tools with normalized schemas. Only a tool that declares
 * readOnlyHint is declared readOnly and async: the gateway may cancel it, and the model may call it
 * again. That is a read-only MCP tool in Declare all, or query_service_tool, which dispatches only
 * those, in Discover on demand. Native, frontend, and the other catalog tools carry no annotations, so
 * they stay sync.
 */
internal fun voiceToolDeclarations(tools: List<ToolDescriptor>): List<ToolDeclaration> =
    tools.map { tool ->
        ToolDeclaration(
            name = tool.name,
            description = tool.description.orEmpty(),
            parameters = normalizedToolSchema(tool.inputSchema),
            readOnly = true.takeIf { tool.annotations?.readOnlyHint == true },
            async = true.takeIf { tool.annotations?.readOnlyHint == true },
        )
    }

// Gathering completed with no IPv4 UDP candidate the gateway can reach.
private class NoUsableICECandidateException :
    IllegalStateException("WebRTC ICE gathering completed without a usable candidate")

internal fun isUsableICECandidate(candidate: String): Boolean {
    val fields = candidate.trim().split(sdpWhitespaceRegex)
    return fields.size >= 8 && fields[2] == "udp" && isUsableIPv4(fields[4])
}

// Summarizes a gathered candidate for logs without its address or port.
internal fun describeICECandidate(candidate: String): String {
    val fields = candidate.trim().split(sdpWhitespaceRegex)
    if (fields.size < 8) return "malformed usable=false"
    val address = fields[4]
    val family =
        when {
            address.endsWith(".local") -> "mdns"
            address.startsWith("169.254.") -> "ipv4-link-local"
            isUsableIPv4(address) -> "ipv4"
            address.contains(':') -> "ipv6"
            else -> "other"
        }
    return "${fields[2]} ${fields[7]} $family usable=${isUsableICECandidate(candidate)}"
}

/** Returns the configuration that [plan] asks for. Its TURN credentials are secret: do not log it. */
internal fun rtcConfiguration(plan: PeerPlan): PeerConnection.RTCConfiguration {
    // TODO: Verify turns: servers against Android's trust store, through the SSLCertificateVerifier of
    // PeerConnectionDependencies. libwebrtc trusts only its bundled roots, which lack Certum's (stream-webrtc-android
    // 1.3.10), so TURN over TLS to a server under that root fails its handshake, and a relay-only plan has no path on
    // a network that blocks UDP. The verifier gets the leaf certificate alone: its intermediates must come from
    // elsewhere.
    val servers =
        plan.iceServers.orEmpty().map {
            PeerConnection.IceServer
                .builder(it.urls)
                .setUsername(it.username.orEmpty())
                .setPassword(it.credential.orEmpty())
                .createIceServer()
        }
    return PeerConnection.RTCConfiguration(servers).apply {
        if (plan.relayOnly == true) {
            iceTransportsType = PeerConnection.IceTransportsType.RELAY
            // One transport carries audio and data: otherwise each allocates its own relay, and an offer sent on the
            // first relay candidate lacks the other's.
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
    }
}

/** Returns how to create [planned]; a negotiated channel opens with the connection, without a remote message. */
internal fun dataChannelInit(planned: PeerDataChannel): org.webrtc.DataChannel.Init =
    org.webrtc.DataChannel.Init().apply {
        planned.negotiatedID?.let {
            negotiated = true
            id = it
        }
        ordered = planned.unordered != true
        planned.maxRetransmits?.let { maxRetransmits = it }
    }

private fun isUsableIPv4(address: String): Boolean {
    if (address.startsWith("169.254.")) return false
    val octets = address.split(".")
    return octets.size == 4 && octets.all { octet -> octet.toIntOrNull()?.let { it in 0..255 } == true }
}

/** Tracks pending and completed network recovery attempts independently from WebRTC callbacks. */
internal fun recoveryDelayMs(state: PeerConnection.IceConnectionState): Long =
    when (state) {
        PeerConnection.IceConnectionState.FAILED -> 0L
        PeerConnection.IceConnectionState.DISCONNECTED -> ICE_DISCONNECTED_GRACE_MS
        else -> error("ICE state $state does not require recovery")
    }

// Recovery lasts from the first loss until a replacement session stays ready for
// RECOVERY_STABLE_MS or RECOVERY_BUDGET_MS has passed. A session that drops sooner continues the
// same recovery, so a gateway that accepts and then drops sessions cannot reconnect forever. A
// self-healed loss that never started a replacement does not consume the budget. Waiting offline
// sends no request, so recovery restarts when the network returns.
internal class VoiceRecoveryPolicy {
    private var pending = false
    private var lostAtMillis: Long? = null
    private var readyAtMillis: Long? = null
    private var attempts = 0

    val recovering: Boolean get() = lostAtMillis != null

    fun schedule(): Boolean {
        val now = SystemClock.elapsedRealtime()
        readyAtMillis?.let { if (now - it >= RECOVERY_STABLE_MS) reset() }
        readyAtMillis = null
        val lostAt = lostAtMillis ?: now.also { lostAtMillis = it }
        if (now - lostAt >= RECOVERY_BUDGET_MS) return false
        pending = true
        return true
    }

    // Spacing after a failed replacement; grows by RECOVERY_BACKOFF_FACTOR up to RECOVERY_MAX_DELAY_MS.
    fun retryDelayMs(): Long =
        (RECOVERY_INITIAL_DELAY_MS * RECOVERY_BACKOFF_FACTOR.pow(attempts)).toLong().coerceAtMost(RECOVERY_MAX_DELAY_MS)

    fun ready() {
        readyAtMillis = SystemClock.elapsedRealtime()
    }

    fun networkReturned() {
        lostAtMillis = SystemClock.elapsedRealtime()
        attempts = 0
    }

    fun cancelPending() {
        pending = false
        if (attempts == 0) lostAtMillis = null
    }

    fun beginScheduledRecovery(): Boolean {
        if (!pending) return false
        pending = false
        attempts++
        return true
    }

    fun reset() {
        pending = false
        lostAtMillis = null
        readyAtMillis = null
        attempts = 0
    }
}

internal class VoiceSession(
    private val appContext: Context,
    settingsRepository: SettingsRepository,
    conversation: VoiceConversation,
    languageTag: String,
    issues: VoiceIssues,
    callController: VoiceCallController = NoopVoiceCallController(),
    beforeServerSwitch: suspend () -> Unit = {},
    private val startupTiming: () -> VoiceStartupTiming? = { null },
    private val thinkingEarcon: ThinkingEarcon = AndroidThinkingEarcon(appContext),
    private val createDeviceSpeech: () -> DeviceSpeech = {
        settingsRepository.settings.value.voiceSetup.let {
            AndroidDeviceSpeech(appContext, languageTag, it.deviceSpeechVoice, it.deviceSpeechRate)
        }
    },
    // The microphone foreground service by default; a session started from the background has another holder.
    private val foreground: VoiceForeground = VoiceForegroundLease(appContext),
) : ConversationVoiceSession(
        settingsRepository,
        conversation,
        languageTag,
        issues,
        callController,
        (appContext.applicationContext as GoModeApplication).phoneNotifications,
        beforeServerSwitch,
        TAG,
    ) {
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

    private var peerConnection: PeerConnection? = null
    private var channel: ControlChannel? = null

    // The control channel of the ended conversation while the gateway reports its final usage. planID,
    // peerConnection and the relayed channels then belong to it.
    private var endingChannel: ControlChannel? = null

    // The current peer.plan; peerConnection belongs to it.
    private var planID: String? = null

    // The data channels a provider plan lists or its remote opens, and its playback reports and peer.output state.
    private val planDataChannels = mutableListOf<org.webrtc.DataChannel>()

    // The current plan's open relayed channels that the client created, by label, and the gateway's peer.data held
    // while no channel with its label is open, in order; held messages outlive a replacement plan.
    private val relayChannels = mutableMapOf<String, org.webrtc.DataChannel>()
    private val heldPeerData = mutableListOf<PeerData>()
    private var playbackJob: Job? = null
    private var outputMuted = false

    // Whether the current plan's remote is the provider, whose playback reports need the receiver's level counters.
    private var providerPlan = false
    private var peerRecoveryJob: Job? = null
    private var pinnedVoice: GatewayVoiceSelection? = null
    private var pcFactory: PeerConnectionFactory? = null

    // The factory's audio device module, kept to mute provider output after the receiver measures it.
    private var audioDeviceModule: AudioDeviceModule? = null
    private val recorderRecovery = RecorderRecovery()
    private val playerRecovery = PlayerRecovery()
    private var rtcAudioSource: org.webrtc.AudioSource? = null
    private var localAudioTrack: org.webrtc.AudioTrack? = null
    private var micLevelJob: Job? = null
    private var setupTimeoutJob: Job? = null
    private var reconnectJob: Job? = null
    private var connectJob: Job? = null
    private val networkMonitor = DefaultNetworkMonitor(appContext)
    private var networkJob: Job? = null

    // Recovery keeps its captured request instead of acquiring a newer UI owner.
    private var startupTimingOwner: VoiceStartupTiming? = null
    private var awaitingGatewayTurn = false
    private val recoveryPolicy = VoiceRecoveryPolicy()
    private val voiceModeChime =
        VoiceModeChime((appContext.applicationContext as GoModeApplication).voiceChimes)
    override val audioInput = (appContext.applicationContext as GoModeApplication).voiceAudioInput

    private fun hearsStream(): Boolean = audioInput.source.value is VoiceAudioSource.Stream

    private var streamCaptureJob: Job? = null
    private var disconnectAudioAttempt: Long? = null
    private var recoveryContext = ""

    /** True while Telecom owns the call; SCO teardown is then not a hang-up. */
    private var telecomCallActive = false

    // Telecom reports hang-ups for a call it holds, including one that an owner such as a car dial
    // registered before this session adopts it; Bluetooth audio teardowns then are not hang-ups.
    private val telecomOwnsCall get() = telecomCallActive || callController.isStarted
    private val microphoneMeter = RtcMicrophoneLevel()

    @Volatile
    private var usableICECandidateWaiter: CompletableDeferred<Unit>? = null
    private var sessionTools: List<ToolDescriptor> = emptyList()
    private var deviceCallback: AudioDeviceCallback? = null
    private var scoReceiver: BroadcastReceiver? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** True while the model is speaking — injected text is queued and sent after the turn ends. */
    private var speakerActive = false

    private var lastIceGatheringState: String? = null

    // Device speech stages of the pinned setup. A fresh conversation creates them; recovery keeps them.
    private var deviceSpeech: DeviceSpeech? = null
    private var speechOutput: DeviceSpeechOutput? = null
    private var deviceMicrophoneJob: Job? = null
    private var remoteAudioTrack: org.webrtc.AudioTrack? = null
    private var clientTurnIdle = false
    private var userSpeechActive = false
    private var ignoreNextRecognizedUtterance = false
    private var clientCancellation = ClientCancellation.NONE
    private var listeningGeneration = 0L
    private val clientRecognition: Boolean get() = pinnedVoice?.recognition == SpeechStageLocation.DEVICE
    private val clientSpeech: Boolean get() = pinnedVoice?.speech == SpeechStageLocation.DEVICE
    private val clientStages: Boolean get() = clientRecognition || clientSpeech
    private val silent: Boolean get() = pinnedVoice?.silent == true

    // Whether the remote RTP track carries the speech that plays: gateway speech while voice hears no stream.
    private val gatewayPlays: Boolean get() = !clientSpeech && !hearsStream()

    // Whether the remote RTP track plays: gateway speech that peer.output does not mute.
    private val remotePlays: Boolean get() = gatewayPlays && !outputMuted

    // Whether the gateway reports that its speech plays, heard or not.
    private var gatewaySpeaking = false

    init {
        scope.launchThinkingAudio(state, audioInput.source, thinkingEarcon) {
            clientSpeech && !silent && it.needsThinkingAudio
        }
        // A stream has no echo cancellation, so nothing plays while voice hears one.
        scope.launch {
            audioInput.source
                .map { it is VoiceAudioSource.Stream }
                .distinctUntilChanged()
                .collect { followHearing() }
        }
        if (callController.isSupported()) {
            scope.launch {
                launch { issues.followAudioRoute(callController.audioState) }
                callController.audioState.collect { audio ->
                    voiceState.update {
                        it.withCallAudio(audio)
                    }
                }
            }
        }
    }

    override fun stopAfterFailure() {
        stopNetworkMonitoring()
        val attempt = invalidateAttempt()
        awaitingGatewayTurn = false
        val deferAudioRelease = deferDisconnectAudio(attempt)
        reconnectJob?.cancel()
        reconnectJob = null
        setupTimeoutJob?.cancel()
        setupTimeoutJob = null
        usableICECandidateWaiter?.cancel()
        usableICECandidateWaiter = null
        endTransport()
        releaseDeviceSpeech()
        sessionTools = emptyList()
        if (!deferAudioRelease) finishDisconnectAudio(attempt)
        callController.endLocal { voiceModeChime.ended(::finishPendingDisconnectAudio) }
        telecomCallActive = false
        foreground.stop()
    }

    private fun setStatus(status: UserText) {
        Log.i(TAG, "connect status $status")
        voiceState.update { it.copy(connectStatus = VoiceConnectStatus(status), failure = null) }
    }

    private fun invalidateAttempt(): Long {
        val attempt = nextAttempt()
        ignoreNextRecognizedUtterance = false
        connectJob?.cancel()
        connectJob = null
        return attempt
    }

    /** Connect through the configured service voice gateway's control WebSocket; the UI shows every failure. */
    override fun connect(
        preserveTranscript: Boolean,
        conversationID: String?,
    ) {
        if (!preserveTranscript) {
            startupTimingOwner = startupTiming()
            voiceModeChime.started()
        }
        val timing = startupTimingOwner
        val attempt = invalidateAttempt()
        awaitingGatewayTurn = false
        reconnectJob?.cancel()
        reconnectJob = null
        usableICECandidateWaiter?.cancel()
        usableICECandidateWaiter = null
        disconnectAudioAttempt = null
        releaseTransport()
        clearCommunicationDevice()
        abandonAudioFocus()
        sessionTools = emptyList()
        lastIceGatheringState = "new"
        resetClientTurn()
        if (!preserveTranscript) {
            releaseDeviceSpeech()
            this.conversationID = conversationID ?: UUID.randomUUID().toString()
            pinnedVoice = null
            pendingNotifications.clear()
            recoveryPolicy.reset()
            recoveryContext = ""
            clearTranscript()
            voiceState.update { it.copy(usage = null, toolHistory = emptyList()) }
        }
        startJoining()
        try {
            conversation.begin(preserveTranscript, this.conversationID)
            finishJoining()
            this.conversationID = conversation.sessionID
        } catch (e: VoiceSetupException) {
            setError(e.text)
            return
        }
        // A recovery connect keeps the self-managed call, and Telecom owns call
        // audio focus for it. Holding our own request would turn Telecom's
        // transient gain into a focus loss that tears the session down.
        if (!telecomOwnsCall) {
            requestAudioFocus()
        }
        if (!preserveTranscript) {
            foreground.start(
                initialVoiceCallerName(settingsRepository.settings.value),
                microphoneRefused(attempt),
            )
        }
        refreshAvailableDevices()
        registerDeviceCallback()
        registerScoReceiver()
        setStatus(userText(R.string.voice_status_setting_up_webrtc))
        startNetworkMonitoring()

        connectJob =
            scope.launch {
                try {
                    timing?.enter(VoiceStartupStage.TOOLS)
                    val setup =
                        try {
                            conversation.prepare(pinnedVoice)
                        } catch (e: VoiceSetupException) {
                            if (ownsAttempt(attempt)) setError(e.text)
                            return@launch
                        }
                    if (!ownsAttempt(attempt)) return@launch
                    if (!preserveTranscript && !conversation.frontendReadyForConnection()) {
                        setError(FRONTEND_NOT_READY)
                        return@launch
                    }
                    foreground.start(setup.serverName, microphoneRefused(attempt))
                    val voice = requireNotNull(setup.voice)
                    pinnedVoice = voice
                    if (!prepareDeviceSpeech(attempt)) return@launch
                    sessionTools = setup.tools
                    // Recovery keeps the Telecom call; only a fresh connect starts one.
                    if (!telecomCallActive &&
                        callController.isSupported() &&
                        !callController.start(setup.serverName, setup.serverID) { error ->
                            if (error == null) disconnect("Telecom hang-up") else setError(error)
                        }
                    ) {
                        setError(userText(R.string.voice_call_start_failed))
                        return@launch
                    }
                    telecomCallActive = callController.isSupported()
                    timing?.enter(VoiceStartupStage.TRANSPORT)
                    if (telecomCallActive) {
                        // The self-managed call owns call audio from here on.
                        abandonAudioFocus()
                    }

                    // Initialize WebRTC factory.
                    if (pcFactory == null) {
                        PeerConnectionFactory.initialize(
                            PeerConnectionFactory.InitializationOptions
                                .builder(appContext)
                                .setEnableInternalTracer(false)
                                .createInitializationOptions(),
                        )
                        // Native logs name each enumerated network and candidate gathering error.
                        val debuggable = appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
                        Logging.enableLogToDebugOutput(
                            if (debuggable) Logging.Severity.LS_INFO else Logging.Severity.LS_WARNING,
                        )
                        // The factory builds this same module when given none; holding it lets provider output mute.
                        val adm =
                            JavaAudioDeviceModule
                                .builder(appContext)
                                .setAudioRecordErrorCallback(recorderRecovery)
                                .setAudioRecordStateCallback(recorderRecovery)
                                .setAudioTrackErrorCallback(playerRecovery)
                                .setAudioTrackStateCallback(playerRecovery)
                                .createAudioDeviceModule()
                        audioDeviceModule = adm
                        pcFactory =
                            PeerConnectionFactory
                                .builder()
                                .setAudioDeviceModule(adm)
                                .setAudioProcessingFactory(RtcMicrophoneProcessing.acquire(state))
                                .createPeerConnectionFactory()
                    }
                    openControl(attempt, setup, voice, timing, preserveTranscript)
                } catch (e: VoiceMcpAuthChangedException) {
                    if (ownsAttempt(attempt)) {
                        Log.i(TAG, "Service authentication changed during voice setup", e)
                        endForConversationChange()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    if (ownsAttempt(attempt)) {
                        if (preserveTranscript && (e as? GatewayConnectionException)?.transient != false) {
                            retryRecovery("Network connection failed")
                        } else {
                            timing?.finishFailure(e)
                            setError(voiceConnectionFailed(e.describeError()))
                        }
                    }
                } catch (e: Exception) {
                    if (ownsAttempt(attempt)) {
                        timing?.finishFailure(e)
                        setError(voiceConnectionFailed(e.describeError()))
                    }
                }
            }
    }

    // Opens the session's control WebSocket and sends session.setup once it opens.
    private fun openControl(
        attempt: Long,
        setup: VoiceSetup,
        voice: GatewayVoiceSelection,
        timing: VoiceStartupTiming?,
        preserveTranscript: Boolean,
    ) {
        val request = controlSessionRequest(setup.gatewayEndpointURL, "webrtc", voice.choiceID, setup.controlHeaders())
        val events =
            object : ControlEvents {
                override fun open(control: ControlChannel) {
                    if (!ownsAttempt(attempt) || channel !== control) return
                    if (!preserveTranscript && !conversation.frontendReadyForConnection()) {
                        setError(FRONTEND_NOT_READY)
                        return
                    }
                    setStatus(userText(R.string.voice_status_waiting_for_server))
                    sendSetupMessage(setup.systemInstruction, setup.serviceContextText, voice)
                }

                override suspend fun message(
                    control: ControlChannel,
                    text: String,
                ) {
                    if (control === endingChannel) {
                        handleLastMessage(text)
                    } else if (ownsAttempt(attempt) && channel === control) {
                        handleServerMessage(text, attempt, control)
                    }
                }

                override fun resuming(control: ControlChannel) {
                    if (ownsAttempt(attempt) &&
                        channel === control
                    ) {
                        setStatus(userText(R.string.voice_status_reconnecting))
                    }
                }

                override fun resumed(control: ControlChannel) {
                    if (!ownsAttempt(attempt) || channel !== control || !voiceState.value.connected) return
                    voiceState.update { it.copy(connectStatus = null) }
                }

                override fun ended(
                    control: ControlChannel,
                    end: ControlEnd,
                    code: Int,
                    failure: Throwable?,
                    response: Response?,
                ) {
                    if (control === endingChannel) {
                        releaseTransport()
                        return
                    }
                    if (!ownsAttempt(attempt) || channel !== control) return
                    channel = null
                    if (end == ControlEnd.CLOSED) {
                        disconnect("gateway closed the session")
                        return
                    }
                    val retryable = response?.let { isTransientHTTPStatus(it.code) } ?: (code in RETRYABLE_CLOSE_CODES)
                    if (retryable && (voiceState.value.connected || recoveryPolicy.recovering)) {
                        retryRecovery("Network connection lost")
                        return
                    }
                    failure?.let { timing?.finishFailure(it) }
                    setError(controlEndError(code, failure, response))
                }
            }
        val control =
            ControlChannel(scope, { listener -> controlWebSocketClient.newWebSocket(request, listener) }, events)
        channel = control
        startSetupTimeout(control, timing)
        control.start()
    }

    // Builds the peer connection that a peer.plan describes and offers it once ICE gathered a usable
    // candidate. A later plan replaces the peer connection.
    private suspend fun applyPeerPlan(
        plan: PeerPlan,
        attempt: Long,
        origin: ControlChannel,
    ) {
        if (plan.remote != PeerRemote.Gateway && plan.remote != PeerRemote.Provider) {
            Log.w(TAG, "Unsupported voice media plan: ${plan.remote}")
            setError(voiceConnectionFailed(ErrorDescription(ErrorCause.INVALID_RESPONSE)))
            return
        }
        // connect() creates the factory before it opens the control channel; only close() clears it.
        val factory = checkNotNull(pcFactory)
        releasePeer()
        planID = plan.id
        providerPlan = plan.remote == PeerRemote.Provider
        lastIceGatheringState = "new"
        val relay =
            PlanRelay(
                attempt,
                plan.id,
                origin,
                plan.dataChannels
                    .orEmpty()
                    .filter { it.relay == true }
                    .map { it.label },
            )
        val pc =
            factory.createPeerConnection(
                rtcConfiguration(plan),
                createPeerConnectionObserver(attempt, plan.id, providerPlan, relay),
            ) ?: run {
                setError(voiceConnectionFailed(ErrorDescription(ErrorCause.UNEXPECTED)))
                return
            }
        peerConnection = pc
        // The gateway requires an m=audio line in the SDP offer. Device recognition only receives;
        // gateway recognition sends the microphone over RTP.
        if (clientRecognition) {
            pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
            )
        } else {
            addMicrophoneTrack(factory, pc, attempt)
        }
        // A provider plan lists the channels its offer must carry; the client relays those it marks relayed, and the
        // remote end owns the others.
        for (planned in plan.dataChannels.orEmpty()) {
            val dc = checkNotNull(pc.createDataChannel(planned.label, dataChannelInit(planned)))
            planDataChannels += dc
            if (planned.label in relay.labels) dc.registerObserver(relayObserver(relay, dc, own = true))
        }
        if (providerPlan) startPlaybackReports(attempt, pc, plan.id)
        try {
            val offer = checkNotNull(awaitSdp("Create offer") { pc.createOffer(it, MediaConstraints()) })
            setLocalDescriptionAndWaitForICE(pc, offer, startupTimingOwner)
        } catch (e: TimeoutCancellationException) {
            // ICE gathering on a route that is still settling.
            if (ownsAttempt(attempt) && peerConnection === pc) {
                Log.w(TAG, "No usable ICE candidate: $lastIceGatheringState (${activeNetworkSummary()})", e)
                retryRecovery("Network connection failed")
            }
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: NoUsableICECandidateException) {
            // A fresh start retries too, bounded by recovery.
            // On the stock API 35 emulator, init.ranchu.rc runs
            // `/vendor/bin/dhcpclient -i wlan0 --no-gateway`, which leaves 10.0.2.x/24 on wlan0
            // without an IPv4 default route when NetworkStack DhcpClient stalls; libwebrtc then
            // gathers a UDP host candidate at 0.0.0.x on wlan0 and discards it at
            // basic_port_allocator.cc:1017 ("Discarding candidate because it doesn't match filter"),
            // leaving only IPv6 host candidates (seen in CI run 45672104557).
            // TODO: Investigate why real-device users also reported "voice fails, restarting works".
            // The real-device cause is still unconfirmed (a transient missing IPv4 route during
            // gathering is only a hypothesis). Keep this bounded retry and inspect libwebrtc
            // candidate/network logs when reproduced.
            if (ownsAttempt(attempt) && peerConnection === pc) {
                Log.w(TAG, "No usable ICE candidate after gathering (${activeNetworkSummary()})", e)
                retryRecovery("Network connection failed")
            }
            return
        } catch (e: IllegalStateException) {
            if (ownsAttempt(attempt) && peerConnection === pc) {
                // WebRTC names the SDP step that failed; Details keep it.
                setError(voiceConnectionFailed(e.describeError()), e.message)
            }
            return
        }
        if (!ownsAttempt(attempt) || channel !== origin || peerConnection !== pc) return
        val sdp = pc.localDescription?.description ?: error("WebRTC local offer SDP unavailable after ICE gathering")
        sendOn(
            origin,
            json.encodeToString(PeerOffer.serializer(), PeerOffer(MessageKind.PeerOffer, plan.id, sdp)),
            VOICE_MESSAGE_DELIVERY_ERROR,
        )
    }

    // The relayed channels of one plan, which send what they receive to the gateway over origin.
    private class PlanRelay(
        val attempt: Long,
        val plan: String,
        val origin: ControlChannel,
        val labels: List<String>,
    )

    // Relays what dc, a channel of relay's plan, receives as peer.data while the plan is current. The client's own
    // channel also flushes the held peer.data for its label once it opens. Callbacks run on WebRTC's signaling
    // thread, so they copy what they need and hand it to the session's scope, which keeps their order.
    private fun relayObserver(
        relay: PlanRelay,
        dc: org.webrtc.DataChannel,
        own: Boolean,
    ) = object : org.webrtc.DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit

        override fun onStateChange() {
            if (!own) return
            scope.launch {
                if (!ownsAttempt(relay.attempt) || planID != relay.plan) return@launch
                if (dc.state() != org.webrtc.DataChannel.State.OPEN) return@launch
                val label = dc.label()
                relayChannels[label] = dc
                val held = heldPeerData.filter { it.label == label }
                heldPeerData.removeAll { it.label == label }
                held.forEach { writeText(dc, it.data) }
            }
        }

        override fun onMessage(buffer: org.webrtc.DataChannel.Buffer) {
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            val binary = buffer.binary
            scope.launch {
                if (planID != relay.plan) return@launch
                val msg =
                    if (binary) {
                        PeerData(MessageKind.PeerData, dc.label(), Base64.getEncoder().encodeToString(bytes), true)
                    } else {
                        PeerData(MessageKind.PeerData, dc.label(), bytes.toString(Charsets.UTF_8))
                    }
                val text = json.encodeToString(PeerData.serializer(), msg)
                if (relay.origin === endingChannel) {
                    relay.origin.send(text)
                } else {
                    sendOn(relay.origin, text, VOICE_MESSAGE_DELIVERY_ERROR)
                }
            }
        }
    }

    // Writes the gateway's peer.data on the current plan's open channel with its label, or holds it until one opens:
    // a provider that moves the media closes the channel before the replacement plan arrives.
    private fun writePeerData(msg: PeerData) {
        val dc = relayChannels[msg.label]
        if (dc?.state() == org.webrtc.DataChannel.State.OPEN) writeText(dc, msg.data) else heldPeerData += msg
    }

    private fun writeText(
        dc: org.webrtc.DataChannel,
        text: String,
    ) {
        if (!dc.send(org.webrtc.DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))) {
            Log.w(TAG, "Relayed message on ${dc.label()} not sent")
        }
    }

    // Applies the gateway's answer to the current plan's offer; an answer to a replaced plan has no
    // peer connection left.
    private suspend fun acceptPeerAnswer(answer: PeerAnswer) {
        val pc = peerConnection ?: return
        if (answer.planID != planID) return
        awaitSdp("Set remote answer") {
            pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer.sdp))
        }
    }

    private fun addMicrophoneTrack(
        factory: PeerConnectionFactory,
        pc: PeerConnection,
        attempt: Long,
    ) {
        val audioConstraints =
            MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            }
        val audioSrc = factory.createAudioSource(audioConstraints)
        rtcAudioSource = audioSrc
        val micTrack = factory.createAudioTrack("mic-audio", audioSrc)
        micTrack.setEnabled(microphoneOpen())
        localAudioTrack = micTrack
        pc.addTrack(micTrack)
        updateStreamCapture()
        startMicLevelMonitoring(attempt)
    }

    // The microphone transmits once the session is ready, and while not muted.
    private fun microphoneOpen(): Boolean = voiceState.value.connected && !voiceState.value.muted

    // An enabled microphone track transmits the selected stream, and stops reading it while closed.
    private fun updateStreamCapture() {
        val previous = streamCaptureJob
        if (localAudioTrack == null || !microphoneOpen()) {
            previous?.cancel()
            return
        }
        if (previous?.isActive == true) return
        streamCaptureJob =
            scope.launch {
                // The previous reader closes its stream before this one opens it.
                previous?.join()
                audioInput.source.collectLatest { source ->
                    when (source) {
                        VoiceAudioSource.PhoneMicrophone -> {
                            // WebRTC's audio device module captures the phone microphone itself.
                        }

                        is VoiceAudioSource.Stream -> {
                            val capture = RtcStreamCapture()
                            RtcMicrophoneProcessing.transmit(capture)
                            try {
                                audioInput.read(source, capture)
                            } finally {
                                RtcMicrophoneProcessing.finish(capture)
                            }
                        }
                    }
                }
            }
    }

    private fun createPeerConnectionObserver(
        attempt: Long,
        plan: String,
        provider: Boolean,
        relay: PlanRelay,
    ) = object : PeerConnection.Observer {
        private val network = networkMonitor.network.value

        private fun current() = ownsAttempt(attempt) && planID == plan

        override fun onIceCandidate(candidate: IceCandidate) {
            if (!current()) return
            Log.i(TAG, "ICE candidate: ${describeICECandidate(candidate.sdp)}")
            if (isUsableICECandidate(candidate.sdp)) {
                usableICECandidateWaiter?.complete(Unit)
            }
        }

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            scope.launch {
                if (!current()) return@launch
                Log.d(TAG, "ICE state: $state")
                when (state) {
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.DISCONNECTED,
                    -> {
                        if (!voiceState.value.connected || provider) {
                            // Before session.ready no conversation is at stake, and the gateway does not see a
                            // provider remote's connection, so it sends no new plan when it fails: start over.
                            scheduleReconnect("WebRTC ICE $state", recoveryDelayMs(state))
                        } else if (peerRecoveryJob == null) {
                            // The gateway sends a new plan when its end of the peer fails; without one, start over.
                            peerRecoveryJob =
                                scope.launch {
                                    delay(PEER_RECOVERY_MS)
                                    peerRecoveryJob = null
                                    if (current()) scheduleReconnect("WebRTC ICE $state", 0L)
                                }
                        }
                    }

                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED,
                    -> {
                        peerRecoveryJob?.cancel()
                        peerRecoveryJob = null
                        if (network != null && networkMonitor.network.value == network) {
                            recoveryPolicy.cancelPending()
                            reconnectJob?.cancel()
                            reconnectJob = null
                        }
                    }

                    else -> {}
                }
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (!current()) return
            Log.i(TAG, "ICE gathering: $state")
            lastIceGatheringState = state.name.lowercase()
            // Candidates arrive on this thread before COMPLETE, so an open waiter has no usable one.
            if (state == PeerConnection.IceGatheringState.COMPLETE) {
                usableICECandidateWaiter?.completeExceptionally(NoUsableICECandidateException())
            }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

        override fun onAddStream(stream: MediaStream) = Unit

        override fun onRemoveStream(stream: MediaStream) = Unit

        // The remote end may open its own channel with a relayed label, as Gemini does for its events. The observer
        // registers at once, so no message arrives before it.
        override fun onDataChannel(dc: org.webrtc.DataChannel) {
            val relayed = dc.label() in relay.labels
            if (relayed) dc.registerObserver(relayObserver(relay, dc, own = false))
            scope.launch {
                if (current()) planDataChannels += dc else dc.dispose()
            }
        }

        override fun onRenegotiationNeeded() = Unit

        override fun onAddTrack(
            receiver: RtpReceiver,
            streams: Array<out MediaStream>,
        ) {
            scope.launch {
                if (!current()) return@launch
                val track = receiver.track()
                if (track is org.webrtc.AudioTrack) {
                    remoteAudioTrack = track
                    // Device speech owns output, or nothing plays; gateway audio then stays silent.
                    playRemoteAudio(remotePlays)
                    Log.i(TAG, "WebRTC remote audio plays=$remotePlays")
                }
            }
        }
    }

    private fun startMicLevelMonitoring(attempt: Long) {
        micLevelJob?.cancel()
        microphoneMeter.clear()
        micLevelJob =
            scope.launch {
                while (true) {
                    val pc = peerConnection ?: break
                    if (voiceState.value.muted) {
                        microphoneMeter.clear()
                        voiceState.update { it.copy(micLevel = 0f) }
                    } else {
                        val result = CompletableDeferred<org.webrtc.RTCStatsReport>()
                        pc.getStats { report -> result.complete(report) }
                        val report = result.await()
                        if (ownsAttempt(attempt) && peerConnection === pc && !voiceState.value.muted) {
                            voiceState.update { it.copy(micLevel = microphoneMeter.read(report)) }
                        }
                    }
                    delay(MIC_LEVEL_POLL_MS)
                }
            }
    }

    // Reports the remote audio's playout to the gateway, which derives the provider's speech events from it.
    private fun startPlaybackReports(
        attempt: Long,
        pc: PeerConnection,
        plan: String,
    ) {
        playbackJob?.cancel()
        playbackJob =
            scope.launch {
                while (true) {
                    delay(PEER_PLAYBACK_INTERVAL_MS)
                    val result = CompletableDeferred<org.webrtc.RTCStatsReport>()
                    pc.getStats { report -> result.complete(report) }
                    val report = result.await()
                    if (!ownsAttempt(attempt) || peerConnection !== pc) break
                    val playback = peerPlayback(report, plan, audible = remoteAudioTrack != null && remotePlays)
                    playback?.let {
                        channel?.sendIfConnected(json.encodeToString(PeerPlayback.serializer(), it))
                    }
                }
            }
    }

    // Applies the gateway's peer.output to the current plan's remote audio.
    private fun applyPeerOutput(output: PeerOutput) {
        if (output.planID != planID) return
        outputMuted = output.muted
        Log.i(TAG, "WebRTC remote audio muted=$outputMuted by the gateway")
        playRemoteAudio(remotePlays)
    }

    // Plays or silences the remote audio track. A disabled track gets zero gain before libwebrtc measures its level
    // (AudioRtpReceiver::Reconfigure, ChannelReceive::GetAudioFrameWithInfo), which would zero the energy that
    // peer.playback reports; AudioTrack.setVolume applies the same gain. A provider plan therefore keeps its track
    // enabled and mutes the audio device module, whose WebRtcAudioTrack writes zeros after the mixer pulled and
    // measured the audio (stream-webrtc-android 1.3.10). Only the current plan's remote track plays through it.
    private fun playRemoteAudio(plays: Boolean) {
        val track = remoteAudioTrack ?: return
        if (providerPlan) {
            audioDeviceModule?.setSpeakerMute(!plays)
        } else {
            track.setEnabled(plays)
        }
    }

    private fun stopMicLevelMonitoring() {
        micLevelJob?.cancel()
        micLevelJob = null
        microphoneMeter.clear()
        voiceState.update { it.copy(micLevel = 0f) }
    }

    private fun startNetworkMonitoring() {
        if (networkJob != null) return
        networkMonitor.start()
        networkJob =
            scope.launch {
                var previous = networkMonitor.network.value
                networkMonitor.network.collect { network ->
                    if (network != previous) {
                        previous = network
                        // A ready session moves to a new control WebSocket and keeps its conversation; the
                        // gateway replans media that the change broke.
                        if (network != null && channel?.reconnect() == true) return@collect
                        scheduleReconnect(
                            if (network == null) "Waiting for network" else "Network changed",
                            if (network == null) ICE_DISCONNECTED_GRACE_MS else 0L,
                        )
                    }
                }
            }
    }

    private fun stopNetworkMonitoring() {
        networkJob?.cancel()
        networkJob = null
        networkMonitor.close()
    }

    // Starts the session over, whose new peer connection opens the recorder and player again, when one fails and
    // stays stopped, as when Android's audio server restarts while the call starts. The call would otherwise stay
    // connected but deaf or silent. WebRTC may try a failed start again within the same peer connection, so the
    // recovery waits first, and a start cancels it. WebRTC calls back on its own threads.
    private abstract inner class AudioRecovery(
        private val exhausted: UserText,
    ) {
        private var stopped = false
        private var pending: Job? = null

        /** Whether the session uses this audio; unused audio may stay stopped until it does. */
        protected open fun needed(): Boolean = true

        fun abandon() {
            stopped = false
            pending?.cancel()
            pending = null
        }

        fun recoverIfNeeded() {
            // An ended session keeps its peer connection until the final usage arrives.
            if (!stopped || !needed() || pending != null || channel == null || peerConnection == null) return
            pending =
                scope.launch {
                    // Past RECOVERY_STABLE_MS, a session without audio would count as recovered.
                    delay(recoveryPolicy.retryDelayMs().coerceAtMost(RECOVERY_STABLE_MS / 2))
                    pending = null
                    if (channel != null && needed()) scheduleReconnect("Audio stayed stopped", 0L, exhausted)
                }
        }

        protected fun started() {
            scope.launch { abandon() }
        }

        protected fun failed(message: String) {
            scope.launch {
                Log.w(TAG, "Audio failed: $message")
                stopped = true
                recoverIfNeeded()
            }
        }
    }

    private inner class RecorderRecovery :
        AudioRecovery(userText(R.string.voice_microphone_capture_failed)),
        JavaAudioDeviceModule.AudioRecordErrorCallback,
        JavaAudioDeviceModule.AudioRecordStateCallback {
        override fun onWebRtcAudioRecordInitError(message: String) = failed(message)

        override fun onWebRtcAudioRecordStartError(
            code: JavaAudioDeviceModule.AudioRecordStartErrorCode,
            message: String,
        ) = failed(message)

        override fun onWebRtcAudioRecordError(message: String) = failed(message)

        override fun onWebRtcAudioRecordStart() = started()

        override fun onWebRtcAudioRecordStop() = Unit
    }

    private inner class PlayerRecovery :
        AudioRecovery(userText(R.string.voice_playback_failed)),
        JavaAudioDeviceModule.AudioTrackErrorCallback,
        JavaAudioDeviceModule.AudioTrackStateCallback {
        // The player also measures a provider's speech for peer.playback, heard or not; see playRemoteAudio.
        override fun needed(): Boolean = gatewayPlays || providerPlan

        override fun onWebRtcAudioTrackInitError(message: String) = failed(message)

        override fun onWebRtcAudioTrackStartError(
            code: JavaAudioDeviceModule.AudioTrackStartErrorCode,
            message: String,
        ) = failed(message)

        override fun onWebRtcAudioTrackError(message: String) = failed(message)

        override fun onWebRtcAudioTrackStart() = started()

        override fun onWebRtcAudioTrackStop() = Unit
    }

    private fun scheduleReconnect(
        reason: String,
        delayMs: Long,
        exhausted: UserText = RECOVERY_EXHAUSTED_ERROR,
    ) {
        val attempt = currentAttempt
        if (reconnectJob != null) {
            if (delayMs != 0L) return
            reconnectJob?.cancel()
        }
        if (!recoveryPolicy.schedule()) {
            setError(exhausted)
            return
        }
        Log.i(TAG, "$reason; reconnecting")
        val offline = networkJob != null && networkMonitor.network.value == null
        setStatus(
            userText(if (offline) R.string.voice_status_waiting_for_network else R.string.voice_status_reconnecting),
        )
        reconnectJob =
            scope.launch(start = CoroutineStart.LAZY) {
                delay(delayMs)
                if (!ownsAttempt(attempt)) return@launch
                val recoveryAttempt = invalidateAttempt()
                setupTimeoutJob?.cancel()
                setupTimeoutJob = null
                releaseTransport()
                resetClientTurn()
                voiceState.update {
                    it.copy(connected = false, listening = false, speaking = false, activeTool = null, micLevel = 0f)
                }
                if (networkMonitor.network.value == null) {
                    networkMonitor.network.filterNotNull().first()
                    recoveryPolicy.networkReturned()
                }
                reconnectJob = null
                if (ownsAttempt(recoveryAttempt) && recoveryPolicy.beginScheduledRecovery()) {
                    reconnect(buildNetworkRecoveryContext(voiceState.value.transcript))
                }
            }
        reconnectJob?.start()
    }

    private fun retryRecovery(reason: String) = scheduleReconnect(reason, recoveryPolicy.retryDelayMs())

    private fun activeNetworkSummary(): String {
        val connectivity = appContext.getSystemService(ConnectivityManager::class.java) ?: return "connectivity=null"
        val network = connectivity.activeNetwork ?: return "activeNetwork=none"
        return formatLinkPropertiesSummary(connectivity.getLinkProperties(network))
    }

    private fun startSetupTimeout(
        control: ControlChannel,
        timing: VoiceStartupTiming?,
    ) {
        setupTimeoutJob?.cancel()
        val startedAt = SystemClock.elapsedRealtime()
        voiceState.update { it.copy(startupProgressAtMillis = null) }
        setupTimeoutJob =
            scope.launch {
                do {
                    val lastProgress = voiceState.value.startupProgressAtMillis ?: startedAt
                    val remaining = SETUP_TIMEOUT_MS - (SystemClock.elapsedRealtime() - lastProgress)
                    if (remaining > 0) delay(remaining)
                } while (
                    SystemClock.elapsedRealtime() - (voiceState.value.startupProgressAtMillis ?: startedAt) <
                    SETUP_TIMEOUT_MS
                )
                val latest = voiceState.value
                if (channel !== control || latest.connected || latest.failure != null) return@launch
                if (recoveryPolicy.recovering) {
                    retryRecovery("Voice gateway did not respond")
                    return@launch
                }
                timing?.finish(VoiceStartupOutcome.TIMED_OUT)
                setError(userText(R.string.voice_connection_timed_out))
            }
    }

    private suspend fun setLocalDescriptionAndWaitForICE(
        pc: PeerConnection,
        desc: SessionDescription,
        timing: VoiceStartupTiming?,
    ) {
        val candidate = CompletableDeferred<Unit>()
        usableICECandidateWaiter = candidate
        try {
            setLocalDescription(pc, desc)
            waitForUsableICECandidate(pc, candidate)
        } catch (error: TimeoutCancellationException) {
            if (peerConnection === pc) timing?.noteTimeout()
            throw error
        } finally {
            if (usableICECandidateWaiter === candidate) {
                usableICECandidateWaiter = null
            }
        }
    }

    private suspend fun setLocalDescription(
        pc: PeerConnection,
        desc: SessionDescription,
    ) {
        awaitSdp("Set local description") { pc.setLocalDescription(it, desc) }
    }

    // awaitSdp runs one libwebrtc SDP operation and returns the description it created, or null
    // for a set operation.
    private suspend fun awaitSdp(
        operation: String,
        start: (SdpObserver) -> Unit,
    ): SessionDescription? {
        val result = CompletableDeferred<Result<SessionDescription?>>()
        start(
            object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription) {
                    result.complete(Result.success(p0))
                }

                override fun onSetSuccess() {
                    result.complete(Result.success(null))
                }

                override fun onCreateFailure(p0: String) {
                    result.complete(Result.failure(IllegalStateException("$operation failed: $p0")))
                }

                override fun onSetFailure(p0: String) {
                    result.complete(Result.failure(IllegalStateException("$operation failed: $p0")))
                }
            },
        )
        return withTimeout(ICE_GATHERING_TIMEOUT_MS) { result.await() }.getOrThrow()
    }

    // waitForUsableICECandidate does not wait for every configured STUN server.
    // A slow or unreachable STUN request must not delay LAN or Tailscale signaling.
    private suspend fun waitForUsableICECandidate(
        pc: PeerConnection,
        candidate: CompletableDeferred<Unit>,
    ) {
        // The peer connection observer fails the waiter when gathering completes without one.
        withTimeout(ICE_GATHERING_TIMEOUT_MS) {
            candidate.await()
        }
        if (peerConnection !== pc) {
            throw CancellationException("WebRTC peer connection changed before a usable ICE candidate was gathered")
        }
    }

    override fun setMicrophoneMode(mode: MicrophoneMode) {
        voiceState.update { it.copy(microphoneMode = mode) }
        applyMicrophoneMode()
    }

    private fun applyMicrophoneMode() {
        val muted = voiceState.value.muted
        localAudioTrack?.setEnabled(microphoneOpen())
        updateStreamCapture()
        if (muted) voiceState.update { it.copy(micLevel = 0f) }
        if (!clientRecognition) return
        if (muted) stopClientListening() else startClientListening()
    }

    override fun selectAudioDevice(deviceId: Int) {
        if (callController.isSupported()) {
            callController.selectAudioDevice(deviceId)
        } else {
            applyCommunicationDevice(deviceId)
        }
    }

    // Ends the gateway session. Media stops at once. The control channel, and the peer connection whose data
    // channels a provider may answer on, stay until the gateway reported the final usage and closed the session.
    private fun endTransport() {
        if (endingChannel != null) return
        val current = channel
        if (current == null || !current.end()) {
            releaseTransport()
            return
        }
        channel = null
        endingChannel = current
        releaseSessionAudio()
        peerRecoveryJob?.cancel()
        peerRecoveryJob = null
        playbackJob?.cancel()
        playbackJob = null
        remoteAudioTrack?.setEnabled(false)
        // A later change of audio source must not play it again.
        remoteAudioTrack = null
        // libwebrtc records while a connection sends a track, even a disabled one.
        peerConnection?.senders?.forEach { it.setTrack(null, true) }
        releaseMicrophoneTrack()
    }

    // Drops the gateway session, and its final usage: the control WebSocket closes with status 1000.
    private fun releaseTransport() {
        releaseSessionAudio()
        channel?.close()
        channel = null
        endingChannel?.close()
        endingChannel = null
        releasePeer()
        heldPeerData.clear()
    }

    private fun releaseSessionAudio() {
        gatewaySpeaking = false
        unregisterDeviceCallback()
        unregisterScoReceiver()
    }

    private fun releasePeer() {
        peerRecoveryJob?.cancel()
        peerRecoveryJob = null
        recorderRecovery.abandon()
        playerRecovery.abandon()
        planID = null
        if (providerPlan) audioDeviceModule?.setSpeakerMute(false)
        providerPlan = false
        remoteAudioTrack = null
        outputMuted = false
        playbackJob?.cancel()
        playbackJob = null
        closePeerConnection()
        relayChannels.clear()
        planDataChannels.forEach { it.dispose() }
        planDataChannels.clear()
        releaseMicrophoneTrack()
    }

    private fun releaseMicrophoneTrack() {
        stopMicLevelMonitoring()
        localAudioTrack?.dispose()
        localAudioTrack = null
        updateStreamCapture()
        rtcAudioSource?.dispose()
        rtcAudioSource = null
    }

    private fun closePeerConnection() {
        val pc = peerConnection
        peerConnection = null
        pc?.close()
        pc?.dispose()
    }

    override fun stopAfterDisconnect() {
        stopNetworkMonitoring()
        pinnedVoice = null
        val attempt = invalidateAttempt()
        awaitingGatewayTurn = false
        val deferAudioRelease = deferDisconnectAudio(attempt)
        reconnectJob?.cancel()
        reconnectJob = null
        recoveryPolicy.reset()
        recoveryContext = ""
        usableICECandidateWaiter?.cancel()
        usableICECandidateWaiter = null
        setupTimeoutJob?.cancel()
        setupTimeoutJob = null
        endTransport()
        releaseDeviceSpeech()
        if (!deferAudioRelease) finishDisconnectAudio(attempt)
        callController.endLocal { voiceModeChime.ended(::finishPendingDisconnectAudio) }
        telecomCallActive = false
        foreground.stop()
        sessionTools = emptyList()
    }

    private fun finishDisconnectAudio(attempt: Long) {
        if (!ownsAttempt(attempt)) return
        clearCommunicationDevice()
        abandonAudioFocus()
    }

    // Plays the end command's note; audio focus then waits for the end's completion note.
    private fun deferDisconnectAudio(attempt: Long): Boolean {
        val chimeAlreadyPlaying = disconnectAudioAttempt != null
        disconnectAudioAttempt = attempt
        return voiceModeChime.ending() || chimeAlreadyPlaying
    }

    private fun finishPendingDisconnectAudio() {
        val attempt = disconnectAudioAttempt ?: return
        disconnectAudioAttempt = null
        finishDisconnectAudio(attempt)
    }

    override fun clearTranscript() {
        voiceState.update { it.copy(transcript = emptyList(), transcriptDraft = null, userContent = null) }
    }

    override fun close() {
        disconnect("session closed")
        releaseTransport()
        // close is terminal: no caller reconnects a closed session.
        scope.cancel()
        pcFactory?.dispose()
        pcFactory = null
        audioDeviceModule?.release()
        audioDeviceModule = null
        RtcMicrophoneProcessing.release(state)
    }

    /** Send a message on the control WebSocket. */
    private fun send(text: String) {
        val current = channel
        if (current != null) {
            sendOn(current, text, VOICE_MESSAGE_DELIVERY_ERROR)
        }
    }

    // Transport boundary: terminate visibly when the gateway cannot be reached.
    private fun sendOn(
        origin: ControlChannel,
        text: String,
        failureMessage: UserText,
    ) {
        if (channel !== origin) return
        if (!origin.send(text)) {
            Log.w(TAG, "Voice message delivery failed: bytes=${text.toByteArray(Charsets.UTF_8).size}")
            setError(failureMessage)
        }
    }

    private fun sendClientContent(
        text: String,
        generate: Boolean,
    ) {
        if (generate) {
            awaitingGatewayTurn = true
            if (clientStages) {
                speakerActive = true
                clientTurnIdle = false
            }
        }
        send(json.encodeToString(ContextUpdate.serializer(), gatewayContextUpdate(text, generate)))
    }

    override fun contextUpdateBlocked(): Boolean =
        userSpeechActive ||
            speakerActive ||
            awaitingGatewayTurn ||
            voiceState.value.turnState != TurnState.Idle ||
            !voiceState.value.connected ||
            gatewayToolPending()

    override fun deliverPendingContext(allowResponse: Boolean) {
        // Alerts past the limit wait for the next flush, once this update's turn ends.
        val update = pendingNotifications.drain(announce = true) ?: return
        sendClientContent(update.text, update.generate && allowResponse)
    }

    // The new gateway session declares the active server's tools and hears the handoff once ready.
    override fun restartModelSession() {
        Log.i(TAG, "Restarting the gateway session with the active server's tools")
        reconnect("")
    }

    // Starts a new gateway session on the same call and transcript; pending alerts stay. The session
    // hears [context] once ready.
    private fun reconnect(context: String) {
        speakerActive = false
        voiceState.update {
            it.copy(
                connected = false,
                listening = false,
                speaking = false,
                activeTool = null,
                micLevel = 0f,
                turnState = TurnState.Idle,
                transcriptDraft = null,
            )
        }
        recoveryContext = context
        connect(preserveTranscript = true)
    }

    private fun sendSetupMessage(
        systemInstruction: String,
        serviceContextText: String,
        voice: GatewayVoiceSelection,
    ) {
        val setup =
            gatewaySessionSetup(
                voiceToolDeclarations(sessionTools),
                systemInstruction,
                serviceContextText,
                languageTag,
                conversationID,
                settingsRepository.settings.value.showReasoning,
                voice,
            )
        Log.i(TAG, "sending setup message")
        // Omit default-null fields such as an unselected voice.
        send(Json.encodeToString(SessionSetup.serializer(), setup))
    }

    // Handles a message of the ended session: its final usage, which may need the relayed channels.
    private fun handleLastMessage(text: String) {
        try {
            when (json.decodeFromString(MessageEnvelope.serializer(), text).kind) {
                MessageKind.SessionUsage -> {
                    val report = json.decodeFromString(SessionUsage.serializer(), text)
                    voiceState.update { it.withUsageReport(report) }
                }

                MessageKind.PeerData -> {
                    writePeerData(json.decodeFromString(PeerData.serializer(), text))
                }

                else -> {}
            }
        } catch (e: SerializationException) {
            Log.w(TAG, "Invalid voice gateway message after the end of the session", e)
        }
    }

    // Error boundary: malformed messages must not crash.
    private suspend fun handleServerMessage(
        text: String,
        attempt: Long,
        originChannel: ControlChannel,
    ) {
        if (!ownsAttempt(attempt) || channel !== originChannel) return
        try {
            val env = json.decodeFromString(MessageEnvelope.serializer(), text)
            if (clientCancellation != ClientCancellation.NONE && dropCancelledTurnMessage(env.kind, text, attempt)) {
                return
            }
            when (env.kind) {
                MessageKind.SessionStatus -> {
                    if (!voiceState.value.connected) {
                        val status = json.decodeFromString(SessionStatus.serializer(), text)
                        voiceState.update {
                            it.copy(
                                connectStatus =
                                    VoiceConnectStatus(
                                        userText(R.string.voice_status_waiting_for_server),
                                        status.message.trim().ifEmpty { null },
                                    ),
                                startupProgressAtMillis = SystemClock.elapsedRealtime(),
                            )
                        }
                    }
                }

                MessageKind.SessionReady -> {
                    Log.i(TAG, "session.ready received")
                    if (reconnectJob == null) recoveryPolicy.ready()
                    setupTimeoutJob?.cancel()
                    setupTimeoutJob = null
                    voiceState.update {
                        it.copy(
                            connectStatus = null,
                            connected = true,
                            // Device recognition reports its own listening.
                            listening = !clientRecognition,
                            failure = null,
                        )
                    }
                    issues.resolve(VoiceIssueKey.CONNECTION, VoiceIssueKey.GATEWAY)
                    localAudioTrack?.setEnabled(microphoneOpen())
                    updateStreamCapture()
                    // The chime waits for the active call's route; played at once, it went unheard.
                    callController.activate { if (ownsAttempt(attempt)) voiceModeChime.connected() }
                    val context = joinedConversation?.withSwitchContext(recoveryContext) ?: recoveryContext
                    recoveryContext = ""
                    if (context.isNotEmpty()) {
                        send(json.encodeToString(ContextUpdate.serializer(), gatewayContextUpdate(context)))
                    }
                    clientTurnIdle = true
                    flushPendingNotifications()
                    if (clientStages && ownsAttempt(attempt) && channel === originChannel) drainClientTurn()
                }

                MessageKind.PeerPlan -> {
                    applyPeerPlan(json.decodeFromString(PeerPlan.serializer(), text), attempt, originChannel)
                }

                MessageKind.PeerAnswer -> {
                    acceptPeerAnswer(json.decodeFromString(PeerAnswer.serializer(), text))
                }

                MessageKind.PeerOutput -> {
                    applyPeerOutput(json.decodeFromString(PeerOutput.serializer(), text))
                }

                MessageKind.PeerData -> {
                    writePeerData(json.decodeFromString(PeerData.serializer(), text))
                }

                MessageKind.SessionUsage -> {
                    val report = json.decodeFromString(SessionUsage.serializer(), text)
                    voiceState.update { it.withUsageReport(report) }
                }

                MessageKind.TranscriptDelta -> {
                    val delta = json.decodeFromString(TranscriptDelta.serializer(), text)
                    // Device recognition already owns the user's hypotheses and final text.
                    if (!clientRecognition || delta.speaker != Speaker.User) handleTranscriptDelta(delta)
                }

                MessageKind.TranscriptDraft -> {
                    if (!clientRecognition) {
                        val draft = json.decodeFromString(TranscriptDraft.serializer(), text)
                        voiceState.update { it.withTranscriptDraft(draft) }
                    }
                }

                MessageKind.AssistantTextDelta -> {
                    val delta = json.decodeFromString(AssistantTextDelta.serializer(), text)
                    // Gateway speech reports its words as transcript deltas.
                    if (clientSpeech) handleAssistantText(delta)
                }

                MessageKind.ReasoningDelta -> {
                    handleReasoningDelta(json.decodeFromString(ReasoningDelta.serializer(), text))
                }

                MessageKind.UserSpeechStarted -> {
                    voiceState.update { it.withUserTurnStart() }
                }

                MessageKind.SpeechStarted -> {
                    gatewaySpeaking = true
                    // Unheard, the reply neither shows as speaking nor ducks the microphone; see followHearing.
                    if (!hearsStream()) {
                        speakerActive = true
                        voiceState.update { it.copy(speaking = true) }
                        applyMicrophoneMode()
                    }
                }

                MessageKind.SpeechEnded -> {
                    gatewaySpeaking = false
                    if (!gatewayToolPending(attempt)) awaitingGatewayTurn = false
                    speakerActive = false
                    flushPendingNotifications()
                    voiceState.update {
                        it.copy(
                            speaking = false,
                            microphoneMode = it.microphoneMode.afterReply(),
                            transcript = it.transcript.map { e -> e.copy(final = true) },
                        )
                    }
                    applyMicrophoneMode()
                }

                MessageKind.Interrupted -> {
                    gatewaySpeaking = false
                    if (!gatewayToolPending(attempt)) awaitingGatewayTurn = false
                    if (clientSpeech) {
                        speechOutput?.stop()
                        voiceState.update { it.copy(speaking = false, activeTool = null, turnState = TurnState.Idle) }
                        finishClientTurn()
                        return
                    }
                    speakerActive = false
                    voiceState.update {
                        it.copy(
                            speaking = false,
                            microphoneMode = it.microphoneMode.afterReply(),
                            activeTool = null,
                            turnState = TurnState.Idle,
                        )
                    }
                    flushPendingNotifications()
                    applyMicrophoneMode()
                    if (clientRecognition) {
                        clientTurnIdle = true
                        drainClientTurn()
                    }
                }

                MessageKind.TurnStatus -> {
                    val msg = json.decodeFromString(TurnStatus.serializer(), text)
                    voiceState.update { it.copy(turnState = msg.state) }
                    if (msg.state == TurnState.Idle && !gatewayToolPending(attempt)) {
                        awaitingGatewayTurn = false
                    }
                    if (clientStages) {
                        handleClientTurnStatus(msg.state)
                    } else if (msg.state == TurnState.Idle && !gatewayToolPending(attempt)) {
                        if (!speakerActive) {
                            voiceState.update {
                                if (it.microphoneMode == MicrophoneMode.MUTE_ONCE) {
                                    it.copy(microphoneMode = MicrophoneMode.LISTENING)
                                } else {
                                    it
                                }
                            }
                            applyMicrophoneMode()
                        }
                        flushPendingNotifications()
                    }
                }

                MessageKind.ToolCall -> {
                    handleToolCall(json.decodeFromString(ToolCall.serializer(), text), attempt, originChannel)
                }

                MessageKind.ToolCancel -> {
                    cancelGatewayTool(json.decodeFromString(ToolCancel.serializer(), text).id)
                }

                MessageKind.Error -> {
                    val msg = json.decodeFromString(Error.serializer(), text)
                    if (msg.recoverable) {
                        Log.w(TAG, "Recoverable gateway error: ${msg.message}")
                        issues.raise(
                            VoiceIssueKey.GATEWAY,
                            userText(R.string.voice_gateway_reported),
                            detail = msg.message,
                        )
                    } else {
                        setError(userText(R.string.voice_gateway_reported), msg.message)
                    }
                }

                else -> {
                    Log.w(TAG, "Unrecognized server message: ${env.kind}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SerializationException) {
            // The exception quotes the message, whose TURN credentials must not reach the log or UI.
            if (ownsAttempt(attempt) &&
                channel === originChannel
            ) {
                setError(voiceConnectionFailed(ErrorDescription(ErrorCause.INVALID_RESPONSE)))
            }
        } catch (e: Exception) {
            if (ownsAttempt(attempt) && channel === originChannel) {
                setError(voiceConnectionFailed(e.describeError()))
            }
        }
    }

    private fun handleReasoningDelta(msg: ReasoningDelta) {
        // Reasoning is display-only: it is never spoken or replayed as context.
        if (!settingsRepository.settings.value.showReasoning) return
        voiceState.update {
            it.withTranscriptChunk(TranscriptSpeaker.ASSISTANT, msg.text, TranscriptKind.REASONING, msg.responseID)
        }
    }

    private fun handleTranscriptDelta(msg: TranscriptDelta) {
        if (msg.speaker == Speaker.User && !msg.draft_id.isNullOrEmpty()) {
            voiceState.update { it.withCommittedTranscript(msg) }
            return
        }
        val speaker =
            when (msg.speaker) {
                Speaker.User -> TranscriptSpeaker.USER
                Speaker.Assistant -> TranscriptSpeaker.ASSISTANT
                else -> return
            }
        voiceState.update { it.withTranscriptChunk(speaker, msg.text, responseID = msg.responseID) }
    }

    // -----------------------------------------------------------------------
    // Device speech stages
    // -----------------------------------------------------------------------

    /**
     * Creates the pinned setup's device stages once per conversation; false after reporting a failure.
     * Speech that is off needs neither TextToSpeech nor its output.
     */
    private suspend fun prepareDeviceSpeech(attempt: Long): Boolean {
        if (!(clientRecognition || (clientSpeech && !silent)) || deviceSpeech != null) return true
        val speech = createDeviceSpeech()
        deviceSpeech = speech
        if (!silent) {
            speechOutput =
                DeviceSpeechOutput(
                    speech,
                    onSpeaking = {
                        thinkingEarcon.setThinking(false)
                        voiceState.update { it.copy(speaking = true) }
                        applyMicrophoneMode()
                    },
                    onDrained = {
                        voiceState.update { it.copy(speaking = false) }
                        applyMicrophoneMode()
                        drainClientTurn()
                    },
                    onError = ::setError,
                ).apply { silence(hearsStream()) }
        }
        if (!clientRecognition) return true
        deviceMicrophoneJob =
            scope.launch {
                speech.microphoneRms.collect { rms ->
                    voiceState.update {
                        it.copy(micLevel = if (it.connected && !it.muted) microphoneLevelFromRms(rms) else 0f)
                    }
                }
            }
        if (!speech.isAvailable()) {
            setError(userText(R.string.voice_device_recognition_unavailable))
            return false
        }
        val language = speech.checkLanguage()
        if (!ownsAttempt(attempt)) return false
        if (language != SpeechLanguageState.Ready && language !is SpeechLanguageState.Unverified) {
            setError(userText(R.string.voice_speech_language_missing, languageTag))
            return false
        }
        return true
    }

    private fun releaseDeviceSpeech() {
        resetClientTurn()
        deviceMicrophoneJob?.cancel()
        deviceMicrophoneJob = null
        speechOutput = null
        deviceSpeech?.close()
        deviceSpeech = null
    }

    /** Ends device listening and playback when the transport that carried the turn goes away. */
    private fun resetClientTurn() {
        stopClientListening()
        speechOutput?.stop()
        thinkingEarcon.setThinking(false)
        clientTurnIdle = false
        userSpeechActive = false
        clientCancellation = ClientCancellation.NONE
        if (clientSpeech) voiceState.update { it.copy(speaking = false) }
    }

    private fun startClientListening() {
        val speech = deviceSpeech ?: return
        val current = voiceState.value
        if (!clientRecognition || !current.connected || current.muted || current.listening) return
        // Recognition stays off while the gateway thinks and nothing plays.
        if (!current.speaking && !clientTurnIdle) return
        thinkingEarcon.setThinking(false)
        val attempt = currentAttempt
        val recognition = ++listeningGeneration

        fun currentRecognition() =
            ownsAttempt(attempt) && recognition == listeningGeneration && voiceState.value.listening
        voiceState.update { it.copy(listening = true) }
        speech.startListening(
            onResult = { text -> if (currentRecognition()) submitUserUtterance(text) },
            onPartial = { text -> if (currentRecognition()) reviseUserUtterance(text) },
            onIdle = { if (currentRecognition()) finishListening() },
            onError = { message -> if (currentRecognition()) setError(message) },
        )
    }

    private fun stopClientListening() {
        listeningGeneration++
        deviceSpeech?.stopListening()
        if (clientRecognition) voiceState.update { it.copy(listening = false) }
    }

    private fun reviseUserUtterance(text: String) {
        if (text.isNotBlank()) {
            userSpeechActive = true
            if (speakerActive && !ignoreNextRecognizedUtterance) interruptClientTurn()
        }
        if (!ignoreNextRecognizedUtterance) voiceState.update { it.withDeviceUserText(text, final = false) }
    }

    private fun finishListening() {
        userSpeechActive = false
        voiceState.update { it.copy(listening = false, transcript = it.transcript.withoutUserDraft()) }
        flushPendingNotifications()
        startClientListening()
    }

    private fun submitUserUtterance(text: String) {
        if (ignoreNextRecognizedUtterance) {
            ignoreNextRecognizedUtterance = false
            finishListening()
            return
        }
        if (speakerActive) interruptClientTurn()
        userSpeechActive = false
        voiceState.update { it.copy(listening = false).withDeviceUserText(text, final = true) }
        flushPendingNotifications(allowResponse = false)
        clientTurnIdle = false
        speakerActive = true
        send(json.encodeToString(UserMessage.serializer(), gatewayUserMessage(text)))
    }

    private fun interruptClientTurn() {
        if (clientCancellation != ClientCancellation.NONE) return
        clientCancellation = ClientCancellation.PENDING
        clientTurnIdle = true
        speakerActive = false
        gatewaySpeaking = false
        speechOutput?.stop()
        if (!clientSpeech) playRemoteAudio(false)
        voiceState.update {
            it.copy(
                speaking = false,
                activeTool = null,
                turnState = TurnState.Idle,
                transcript = it.transcript.withFinalTurnText(clientRecognition),
            )
        }
        send(json.encodeToString(TurnCancel.serializer(), TurnCancel(MessageKind.TurnCancel, "user speech")))
    }

    // Returns true when [kind] belongs to the cancelled turn. Tool calls still need results.
    private fun dropCancelledTurnMessage(
        kind: MessageKind,
        text: String,
        attempt: Long,
    ): Boolean {
        if (kind == MessageKind.Interrupted) {
            clientCancellation = ClientCancellation.ACKNOWLEDGED
            if (!gatewayToolPending(attempt)) awaitingGatewayTurn = false
            drainClientTurn()
            return true
        }
        if (kind == MessageKind.TurnStatus) {
            val state = json.decodeFromString(TurnStatus.serializer(), text).state
            val nextTurn = clientCancellation == ClientCancellation.ACKNOWLEDGED && !clientTurnIdle
            if (nextTurn && state == TurnState.Thinking) {
                clientCancellation = ClientCancellation.NONE
                return false
            }
            if (state == TurnState.Idle && !gatewayToolPending(attempt)) {
                awaitingGatewayTurn = false
                flushPendingNotifications()
            }
        }
        return kind in cancelledTurnOutput
    }

    private fun handleAssistantText(delta: AssistantTextDelta) {
        if (delta.text.isEmpty()) return
        clientTurnIdle = false
        speakerActive = true
        voiceState.update {
            it.withTranscriptChunk(TranscriptSpeaker.ASSISTANT, delta.text, responseID = delta.responseID)
        }
        speechOutput?.append(delta.text)
    }

    private fun handleClientTurnStatus(state: TurnState) {
        if (state == TurnState.Idle) {
            if (clientSpeech) {
                finishClientTurn()
            } else {
                clientTurnIdle = true
                drainClientTurn()
            }
            return
        }
        clientTurnIdle = false
        speakerActive = true
        if (remotePlays) playRemoteAudio(true)
        if (!voiceState.value.speaking) stopClientListening()
    }

    // Generation owns transcript boundaries, independently of queued playback.
    private fun finishClientTurn() {
        voiceState.update { it.copy(transcript = it.transcript.withFinalTurnText(clientRecognition)) }
        clientTurnIdle = true
        speechOutput?.finish()
        drainClientTurn()
    }

    /**
     * Silences the output while voice hears a stream and restores it when voice stops: device speech drops what it
     * would say, and gateway speech's track turns off, unless a cancelled turn keeps it off until the next one. A
     * gateway reply that plays shows as speaking and ducks the microphone; an unheard one does neither.
     */
    private fun followHearing() {
        speechOutput?.silence(hearsStream())
        playerRecovery.recoverIfNeeded()
        if (clientSpeech) return
        if (clientCancellation == ClientCancellation.NONE) {
            if (remoteAudioTrack != null) {
                playRemoteAudio(remotePlays)
                Log.i(TAG, "WebRTC remote audio plays=$remotePlays as voice hears the source")
            }
        }
        val speaking = gatewaySpeaking && gatewayPlays
        if (speaking == voiceState.value.speaking) return
        if (speaking) speakerActive = true
        voiceState.update { it.copy(speaking = speaking) }
        applyMicrophoneMode()
    }

    private fun drainClientTurn() {
        val current = voiceState.value
        if (!current.connected || !clientTurnIdle || current.speaking) return
        speakerActive = false
        voiceState.update { it.copy(microphoneMode = it.microphoneMode.afterReply()) }
        flushPendingNotifications()
        applyMicrophoneMode()
    }

    private suspend fun handleToolCall(
        msg: ToolCall,
        attempt: Long,
        originChannel: ControlChannel,
    ) = runGatewayTool(attempt, msg.id, { cancelled ->
        // A cancelled call starts no reply, so a turn that already ended no longer awaits one.
        if (cancelled && voiceState.value.turnState == TurnState.Idle && !gatewayToolPending(attempt)) {
            awaitingGatewayTurn = false
        }
        flushPendingNotifications()
    }) {
        awaitingGatewayTurn = true
        dispatchToolCall(msg, attempt, originChannel)
    }

    private suspend fun dispatchToolCall(
        msg: ToolCall,
        attempt: Long,
        originChannel: ControlChannel,
    ) {
        val id = msg.id
        val name = msg.name
        val result =
            when (val outcome = runTool(msg) { ownsAttempt(attempt) && channel === originChannel }) {
                is ToolOutcome.Result -> {
                    gatewayToolResult(
                        id,
                        name,
                        outcome.result,
                        ignoreNextMicrophoneTurn =
                            true.takeIf { outcome.native && name == MUTE_TOOL_NAME && !clientRecognition },
                    )
                }

                is ToolOutcome.Failed -> {
                    val entry =
                        TranscriptEntry(
                            TranscriptSpeaker.ASSISTANT,
                            "[$name] ${outcome.message}",
                            final = true,
                            display =
                                userText(
                                    R.string.voiceui_tool_failed_entry,
                                    name,
                                    UserText.Failure(R.string.voiceui_tool_call_failed, outcome.error),
                                ),
                        )
                    voiceState.update { it.copy(transcript = it.transcript + entry) }
                    gatewayToolResult(id, name, errorJson(outcome.message))
                }

                ToolOutcome.Stale, ToolOutcome.Ended -> {
                    return
                }
            }
        sendToolResult(result, attempt, originChannel)
    }

    override fun muteNextUtterance() {
        ignoreNextRecognizedUtterance = clientRecognition
        setMicrophoneMode(MicrophoneMode.MUTE_ONCE)
    }

    private fun sendToolResult(
        result: ToolResult,
        attempt: Long,
        originChannel: ControlChannel,
    ) {
        if (!ownsAttempt(attempt) || channel !== originChannel) return
        sendOn(
            originChannel,
            json.encodeToString(ToolResult.serializer(), result),
            VOICE_TOOL_RESULT_DELIVERY_ERROR,
        )
    }

    // -----------------------------------------------------------------------
    // Audio device management (transport-agnostic)
    // -----------------------------------------------------------------------

    /** Populate available devices list and auto-select the best device. */
    private fun refreshAvailableDevices() {
        if (callController.isSupported()) return
        val devices =
            audioManager.availableCommunicationDevices.map { info ->
                AudioDevice(id = info.id, type = info.type, name = audioDeviceTypeName(appContext.resources, info.type))
            }
        val currentSelected = voiceState.value.selectedDeviceId
        val autoSelect =
            if (currentSelected != null && devices.any { it.id == currentSelected }) {
                currentSelected
            } else {
                // Priority: BT SCO > USB headset/device > wired headphones > built-in speaker.
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }?.id
                    ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }?.id
                    ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_DEVICE }?.id
                    ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES }?.id
                    ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }?.id
                    ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.id
            }
        voiceState.update { it.copy(availableDevices = devices) }
        if (autoSelect != null) {
            applyCommunicationDevice(autoSelect)
        }
    }

    private fun applyCommunicationDevice(deviceId: Int) {
        val info =
            audioManager.availableCommunicationDevices.firstOrNull { it.id == deviceId }
        if (info == null) {
            refreshAvailableDevices()
            issues.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_device_gone))
            return
        }
        if (audioManager.setCommunicationDevice(info)) {
            voiceState.update { it.copy(selectedDeviceId = deviceId) }
            issues.resolve(VoiceIssueKey.AUDIO_ROUTE)
        } else {
            issues.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
        }
    }

    private fun registerDeviceCallback() {
        val cb =
            object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    refreshAvailableDevices()
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    val selectedId = voiceState.value.selectedDeviceId
                    val lostBt =
                        selectedId != null &&
                            removedDevices?.any {
                                it.id == selectedId && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            } == true
                    if (lostBt && !telecomOwnsCall) {
                        Log.i(TAG, "Selected Bluetooth device removed, disconnecting")
                        setError(VOICE_BLUETOOTH_LOST_ERROR)
                    } else {
                        refreshAvailableDevices()
                    }
                }
            }
        deviceCallback = cb
        audioManager.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
    }

    private fun unregisterDeviceCallback() {
        deviceCallback?.let { audioManager.unregisterAudioDeviceCallback(it) }
        deviceCallback = null
    }

    /** Listen for SCO audio link teardown — fired when the car's HFP hang-up disconnects
     *  the audio channel without removing the BT device from the system.
     *  ACTION_SCO_AUDIO_STATE_UPDATED and SCO_AUDIO_STATE_* were deprecated in API 37,
     *  but remain needed for HFP hang-up detection when Telecom does not own the call. */
    @Suppress("DEPRECATION")
    private fun registerScoReceiver() {
        var scoWasConnected = false
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    if (intent.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                    val state =
                        intent.getIntExtra(
                            AudioManager.EXTRA_SCO_AUDIO_STATE,
                            AudioManager.SCO_AUDIO_STATE_ERROR,
                        )
                    if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                        scoWasConnected = true
                        return
                    }
                    if (state != AudioManager.SCO_AUDIO_STATE_DISCONNECTED) return
                    // Ignore spurious disconnects fired during HFP negotiation before SCO is up.
                    if (!scoWasConnected) return
                    val selectedId = voiceState.value.selectedDeviceId ?: return
                    val isBtSco =
                        voiceState.value.availableDevices.any {
                            it.id == selectedId && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        }
                    if (isBtSco && !telecomOwnsCall) {
                        disconnect("Bluetooth SCO hang-up")
                    }
                }
            }
        scoReceiver = receiver
        appContext.registerReceiver(
            receiver,
            IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
        )
    }

    private fun unregisterScoReceiver() {
        scoReceiver?.let { appContext.unregisterReceiver(it) }
        scoReceiver = null
    }

    private fun clearCommunicationDevice() {
        if (audioFocusRequest != null || telecomCallActive) audioManager.clearCommunicationDevice()
    }

    /** Request exclusive audio focus so music/podcasts pause while the voice session is active. */
    private fun requestAudioFocus() {
        val request = voiceAudioFocusRequest { setError(VOICE_AUDIO_FOCUS_LOST_ERROR) }
        audioFocusRequest = request
        audioManager.requestAudioFocus(request)
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        audioFocusRequest = null
    }

    companion object {
        fun resolveServiceURL(
            baseURL: String,
            advertisedURL: String,
        ): String =
            com.fghbuild.gomode.service
                .resolveServiceURL(baseURL, advertisedURL)
    }
}

enum class TranscriptSpeaker { USER, ASSISTANT }

enum class TranscriptKind { TRANSCRIPT, REASONING }

data class TranscriptEntry(
    val speaker: TranscriptSpeaker,
    val text: String,
    val final: Boolean = false,
    val kind: TranscriptKind = TranscriptKind.TRANSCRIPT,
    val responseID: String? = null,
    val responseUsage: TokenUsage? = null,
    /** What the transcript shows in place of [text], in the user's language; [text] stays English for the model. */
    val display: UserText? = null,
)

/** The entry as the transcript shows it in [resources]' language. */
internal fun TranscriptEntry.shownText(resources: Resources): String = display?.resolve(resources) ?: text

data class AudioDevice(
    val id: Int,
    val type: Int,
    val name: String,
) {
    /** Whether voice reaches the wearer through Bluetooth on this device. */
    val bluetooth: Boolean get() = isBluetoothVoiceDevice(type)
}

/** Whether an [AudioDeviceInfo] of [type] is a Bluetooth headset or speaker that voice can route to. */
internal fun isBluetoothVoiceDevice(type: Int): Boolean =
    type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
        type == AudioDeviceInfo.TYPE_BLE_SPEAKER

enum class MicrophoneMode {
    LISTENING,
    MUTE_ONCE,
    MUTED,
    ;

    fun afterReply(): MicrophoneMode = if (this == MUTE_ONCE) LISTENING else this
}

/** An admitted invocation; sequence distinguishes repeated names within one conversation. */
data class ToolInvocation(
    val sequence: Long,
    val name: String,
)

/** The connection step in progress; [detail] is the voice gateway's own startup text, shown under it. */
data class VoiceConnectStatus(
    val text: UserText,
    val detail: String? = null,
)

data class VoiceState(
    val usage: VoiceUsage? = null,
    val connectStatus: VoiceConnectStatus? = null,
    /** Latest gateway startup heartbeat, on the elapsed-realtime clock. */
    val startupProgressAtMillis: Long? = null,
    val connected: Boolean = false,
    val listening: Boolean = false,
    val speaking: Boolean = false,
    val microphoneMode: MicrophoneMode = MicrophoneMode.LISTENING,
    val activeTool: String? = null,
    /** Latest 32 admitted tool names, in invocation order across reconnects. */
    val toolHistory: List<ToolInvocation> = emptyList(),
    /** Gateway work before assistant output; idle when the gateway does not report any. */
    val turnState: TurnState = TurnState.Idle,
    /**
     * Why the last attempt ended, set by setError and cleared when the next attempt starts or the
     * session becomes ready. Startup timing and car calls read it as the attempt's outcome. No screen
     * shows it: the session raises the same text as the CONNECTION issue, which the list owns.
     */
    val failure: UserText? = null,
    /** Conversation transcript log; each entry is one speaker turn. */
    val transcript: List<TranscriptEntry> = emptyList(),
    /** Ephemeral gateway hypothesis; excluded from transcript history and recovery. */
    val transcriptDraft: TranscriptDraft? = null,
    /** The user content of the newest tool result that had some; see [withUserContent]. */
    val userContent: HeldUserContent? = null,
    /**
     * The user turns started in this session, counted when the session learns of them in order with
     * the tool results: device recognition's first words of an utterance, or the gateway's
     * user.speech.started. A gateway's user transcript does not count: a realtime provider
     * transcribes user audio apart from its replies, so the line of the speech that called a tool
     * can arrive after the tool's result.
     */
    val userTurnStarts: Int = 0,
    /** RMS mic input level, normalized 0..1. */
    val micLevel: Float = 0f,
    /** Available audio input/output devices. */
    val availableDevices: List<AudioDevice> = emptyList(),
    /** Currently selected audio device ID, or null for system default. */
    val selectedDeviceId: Int? = null,
    val audioSwitching: Boolean = false,
) {
    val muted: Boolean
        get() = microphoneMode != MicrophoneMode.LISTENING

    /** active is true from connection start until voice ends. */
    val active: Boolean
        get() = connected || connectStatus != null || listening || speaking

    /** started is true while connecting or connected: the voice button, or a glasses voice toggle, then ends voice. */
    val started: Boolean
        get() = connected || connectStatus != null
}

/**
 * A tool result's [content] that arrived after the user's [userTurnStarts]th turn started, see
 * [VoiceState.userTurnStarts], and where the wearer's inputs on it go, when its server takes [input].
 */
data class HeldUserContent(
    val content: List<UserContent>,
    val userTurnStarts: Int,
    val input: ServerInput?,
)

/**
 * The user content that the glasses show instead of the transcript: [VoiceState.userContent] while
 * the user has started no turn since it arrived, else null. The transcript resumes once the user's
 * next turn starts, as [VoiceState.userTurnStarts] counts it.
 */
internal val VoiceState.heldUserContent: HeldUserContent?
    get() = userContent?.takeIf { it.userTurnStarts == userTurnStarts }

/**
 * Holds [content], when a tool result has some, with its [input], in place of earlier user content.
 */
internal fun VoiceState.withUserContent(
    content: List<UserContent>?,
    input: ServerInput?,
): VoiceState =
    if (content.isNullOrEmpty()) this else copy(userContent = HeldUserContent(content, userTurnStarts, input))

/** Counts the start of a user turn; see [VoiceState.userTurnStarts]. */
internal fun VoiceState.withUserTurnStart(): VoiceState = copy(userTurnStarts = userTurnStarts + 1)

/**
 * [replaceUserDraft] for device recognition, which starts a user turn with the first words of an
 * utterance: the transcript then holds no live hypothesis.
 */
internal fun VoiceState.withDeviceUserText(
    text: String,
    final: Boolean,
): VoiceState {
    val drafting = transcript.lastOrNull()?.let { it.speaker == TranscriptSpeaker.USER && !it.final } == true
    val next = copy(transcript = transcript.replaceUserDraft(text, final))
    return if (text.isNotBlank() && !drafting) next.withUserTurnStart() else next
}

/** Replace only the current ephemeral hypothesis; stale clears cannot erase newer input. */
internal fun VoiceState.withTranscriptDraft(draft: TranscriptDraft): VoiceState {
    if (draft.id.isEmpty() || draft.text.length > 65536) return this
    if (draft.text.isEmpty()) {
        return if (transcriptDraft?.id == draft.id) copy(transcriptDraft = null) else this
    }
    return copy(transcriptDraft = draft)
}

/** Commit a complete user turn and remove its matching hypothesis in one state update. */
internal fun VoiceState.withCommittedTranscript(message: TranscriptDelta): VoiceState {
    val committed =
        if (message.text.isEmpty()) {
            emptyList()
        } else {
            listOf(TranscriptEntry(TranscriptSpeaker.USER, message.text, final = true))
        }
    return copy(
        transcriptDraft = if (transcriptDraft?.id == message.draft_id) null else transcriptDraft,
        transcript = transcript + committed,
    )
}

/** Ends a turn's entries; [keepUserDraft] keeps device recognition's live hypothesis revisable. */
internal fun List<TranscriptEntry>.withFinalTurnText(keepUserDraft: Boolean): List<TranscriptEntry> {
    val draft = if (keepUserDraft && withoutUserDraft().size < size) last() else null
    return map { if (it === draft) it else it.copy(final = true) }
}

/** Replay the newest finalized transcript lines that fit, oldest first, as `speaker: text`. */
internal fun buildNetworkRecoveryContext(transcript: List<TranscriptEntry>): String {
    val lines = ArrayDeque<String>()
    var remaining = MAX_RECOVERY_CONTEXT_CHARS
    for (entry in transcript.asReversed()) {
        if (!entry.final || entry.text.isBlank()) continue
        val line = "${entry.speaker.name.lowercase()}: ${entry.text.trim()}"
        if (line.length + 1 > remaining) break
        lines.addFirst(line)
        remaining -= line.length + 1
    }
    return lines.joinToString("\n")
}

/**
 * Builds session.setup; a WebRTC session names its pinned [voice] setup, a text session sends none. [conversationID] is the client-owned conversation identity that every gateway
 * session of one conversation sends, so the gateway's activity logs of those sessions can be joined.
 */
internal fun gatewaySessionSetup(
    tools: List<ToolDeclaration>,
    systemInstruction: String,
    serviceContextText: String,
    languageTag: String,
    conversationID: String,
    includeReasoning: Boolean = false,
    voice: GatewayVoiceSelection? = null,
) = SessionSetup(
    kind = MessageKind.SessionSetup,
    includeReasoning = includeReasoning.takeIf { it },
    voice =
        VoiceConfig(
            name = voice?.voiceName?.takeIf { it.isNotEmpty() },
            language = languageTag,
        ),
    tools = tools,
    context =
        com.fghbuild.voicegateway.sdk.v3.Context(
            systemInstruction = systemInstruction.takeIf { it.isNotEmpty() },
            text = serviceContextText.takeIf { it.isNotEmpty() },
        ),
    speech = voice?.let { SpeechConfig(wireLocation(it.recognition), wireLocation(it.speech)) },
    recognitionModelID = voice?.recognitionModelID,
    synthesisModelID = voice?.synthesisModelID,
    conversationID = conversationID,
)

internal fun gatewayContextUpdate(
    text: String,
    generate: Boolean = false,
) = ContextUpdate(
    generate = true.takeIf { generate },
    kind = MessageKind.ContextUpdate,
    context =
        com.fghbuild.voicegateway.sdk.v3
            .Context(text = text),
)

internal fun gatewayUserMessage(text: String) =
    UserMessage(
        kind = MessageKind.UserMessage,
        text = text,
    )

internal fun gatewayToolResult(
    id: String,
    name: String,
    result: JsonElement,
    ignoreNextMicrophoneTurn: Boolean? = null,
) = ToolResult(
    kind = MessageKind.ToolResult,
    id = id,
    name = name,
    result = result,
    ignoreNextMicrophoneTurn = ignoreNextMicrophoneTurn,
)

/**
 * Append a transcription chunk to the log.
 * If the last entry is from the same speaker and not yet finalized, concatenate the new
 * chunk onto it (the API streams one word/phrase at a time per message).
 * Otherwise start a new entry.
 */
internal fun List<TranscriptEntry>.appendChunk(
    speaker: TranscriptSpeaker,
    text: String,
    kind: TranscriptKind,
    responseID: String?,
    responseUsage: TokenUsage?,
): List<TranscriptEntry> {
    val id = responseID.takeIf { speaker == TranscriptSpeaker.ASSISTANT }
    val index =
        if (id != null) {
            indexOfFirst {
                it.speaker == speaker && it.kind == kind && it.responseID == id
            }
        } else {
            lastIndex
        }
    val previous = getOrNull(index)
    val counts = responseUsage.takeIf { kind == TranscriptKind.TRANSCRIPT && id != null }
    return if (previous != null &&
        previous.speaker == speaker &&
        previous.kind == kind &&
        previous.responseID == id &&
        (id != null || !previous.final)
    ) {
        mapIndexed { i, entry ->
            if (i == index) {
                entry.copy(
                    text = entry.text + text,
                    responseUsage = counts ?: entry.responseUsage,
                )
            } else {
                entry
            }
        }
    } else {
        this + TranscriptEntry(speaker, text, kind = kind, responseID = id, responseUsage = counts)
    }
}

internal class VoiceMcpAuthChangedException : IllegalStateException("Hosted service authentication changed")

// Pins MCP requests to the voice session's original credentials and rejects account switches.
internal class VoiceMcpCredentials(
    private val cookie: String?,
    private val bearer: String?,
    private val currentCookie: () -> String?,
    private val currentBearer: () -> String?,
) {
    fun isCurrent(): Boolean = currentCookie() == cookie && currentBearer() == bearer

    fun cookieForRequest(): String? {
        if (!isCurrent()) throw VoiceMcpAuthChangedException()
        return cookie
    }

    fun bearerForRequest(): String? = bearer
}

internal fun errorJson(message: String): JsonElement = JsonObject(mapOf("error" to JsonPrimitive(message)))

/** Audio focus outcomes for a live voice session. */
internal enum class VoiceAudioFocusOutcome {
    KEEP,
    DISCONNECT,
}

/**
 * voiceAudioFocusOutcome maps an audio focus change to the session action.
 *
 * Only a permanent loss ends the session. A transient loss means another party
 * holds audio for a moment, which a self-managed Telecom call does while it
 * starts, so the session must survive it.
 */
internal fun voiceAudioFocusOutcome(change: Int): VoiceAudioFocusOutcome =
    when (change) {
        AudioManager.AUDIOFOCUS_LOSS -> VoiceAudioFocusOutcome.DISCONNECT
        else -> VoiceAudioFocusOutcome.KEEP
    }

/** voiceAudioFocusRequest builds the session's audio focus request. */
internal fun voiceAudioFocusRequest(onDisconnect: () -> Unit): AudioFocusRequest =
    AudioFocusRequest
        .Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        ).setOnAudioFocusChangeListener { change ->
            when (voiceAudioFocusOutcome(change)) {
                VoiceAudioFocusOutcome.DISCONNECT -> {
                    Log.i(TAG, "Audio focus lost (change=$change), disconnecting")
                    onDisconnect()
                }

                VoiceAudioFocusOutcome.KEEP -> {
                    if (change != AudioManager.AUDIOFOCUS_GAIN) {
                        Log.i(TAG, "Audio focus held elsewhere (change=$change), keeping the session")
                    }
                }
            }
        }.build()

// The picker's name for a communication device of [type]; Bluetooth, A2DP, and USB are not translated.
private fun audioDeviceTypeName(
    resources: Resources,
    type: Int,
): String =
    when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT A2DP"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> resources.getString(R.string.voiceui_device_earpiece)
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> resources.getString(R.string.voiceui_device_speaker)
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> resources.getString(R.string.voiceui_device_builtin_microphone)
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
        AudioDeviceInfo.TYPE_USB_HEADSET -> resources.getString(R.string.voiceui_device_usb_headset)
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> resources.getString(R.string.voiceui_device_wired_headset)
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> resources.getString(R.string.voiceui_device_wired_headphones)
        else -> resources.getString(R.string.voiceui_device_other, type)
    }

/** Record an admitted tool invocation without retaining its arguments or result. */
internal fun VoiceState.withToolCall(name: String): VoiceState =
    copy(
        activeTool = name,
        toolHistory =
            (
                toolHistory +
                    ToolInvocation((toolHistory.lastOrNull()?.sequence ?: 0) + 1, name)
            ).takeLast(32),
    )

/** Summarize active link address families and default-route presence without logging user IPs. */
internal fun formatLinkPropertiesSummary(link: LinkProperties?): String {
    if (link == null) return "linkProperties=null"
    val v4Addrs = link.linkAddresses.count { it.address is Inet4Address }
    val v6Addrs = link.linkAddresses.count { it.address is Inet6Address }
    val defaultV4 = link.routes.any { it.isDefaultRoute && it.destination.address is Inet4Address }
    val defaultV6 = link.routes.any { it.isDefaultRoute && it.destination.address is Inet6Address }
    return "iface=${link.interfaceName} ipv4Addrs=$v4Addrs ipv6Addrs=$v6Addrs " +
        "defaultV4=$defaultV4 defaultV6=$defaultV6"
}
