// Owns device speech and routes text turns to the selected local engine or voice gateway.
//
// SpeechRecognizer transcribes and TextToSpeech speaks. With the Remote LLM engine the session
// opens a WebSocket to the gateway text route, sends session.setup and user.message, synthesizes
// assistant.text.delta, and executes tool.call through the service catalog; the gateway sends no
// audio. The wire contract is voicegateway/api/v3/protocol.go. MicrophoneAudioSource owns capture
// and keeps recognizing during assistant playback, so recognized speech interrupts the reply. Mode
// and language changes are disabled while a session connects or stays active. A session whose setup
// has speech off (VoiceSetupPreference.speechOff) pins it when it starts: it speaks nothing and plays no
// thinking music, only the connection chimes, and a reply finishes when its text ends; the transcript
// and glasses show it. While voice hears a stream such as the glasses' microphone (VoiceAudioSource.kt),
// the output and thinking music are silent as well; a switch to the stream stops what plays, and a
// switch away lets the rest of the reply speak.
package com.fghbuild.gomode.voice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.service.DefaultNetworkMonitor
import com.fghbuild.gomode.service.isTransientHTTPStatus
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import com.fghbuild.voicegateway.sdk.v3.AssistantTextDelta
import com.fghbuild.voicegateway.sdk.v3.ContextUpdate
import com.fghbuild.voicegateway.sdk.v3.Error
import com.fghbuild.voicegateway.sdk.v3.MessageEnvelope
import com.fghbuild.voicegateway.sdk.v3.MessageKind
import com.fghbuild.voicegateway.sdk.v3.SessionSetup
import com.fghbuild.voicegateway.sdk.v3.SessionStatus
import com.fghbuild.voicegateway.sdk.v3.SessionUsage
import com.fghbuild.voicegateway.sdk.v3.TokenUsage
import com.fghbuild.voicegateway.sdk.v3.ToolCall
import com.fghbuild.voicegateway.sdk.v3.ToolCancel
import com.fghbuild.voicegateway.sdk.v3.ToolResult
import com.fghbuild.voicegateway.sdk.v3.TurnCancel
import com.fghbuild.voicegateway.sdk.v3.TurnState
import com.fghbuild.voicegateway.sdk.v3.TurnStatus
import com.fghbuild.voicegateway.sdk.v3.UserMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "GoModeDeviceVoice"
private const val TEXT_SESSION_PATH = "/api/voicegateway/v3/voice/text"
private const val RECOVERY_READINESS_TIMEOUT_MS = 15_000L

private val deviceWebSocketClient: OkHttpClient by lazy {
    OkHttpClient
        .Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()
}

/** textSessionWebSocketURL maps a gateway base URL to the text session WebSocket URL. */
internal fun textSessionWebSocketURL(
    gatewayEndpointURL: String,
    choiceID: String?,
): String {
    val httpURL =
        (gatewayEndpointURL.trimEnd('/') + TEXT_SESSION_PATH)
            .toHttpUrl()
            .newBuilder()
            .apply { choiceID?.let { addQueryParameter("choiceID", it) } }
            .build()
            .toString()
    return when {
        httpURL.startsWith("https://") -> "wss://" + httpURL.removePrefix("https://")
        httpURL.startsWith("http://") -> "ws://" + httpURL.removePrefix("http://")
        else -> error("Unsupported voice gateway URL: $gatewayEndpointURL")
    }
}

/**
 * DeviceVoiceSession owns Android speech recognition, synthesis, and turn orchestration.
 * [VoiceLanguageModel.GATEWAY] sends recognized text to the gateway over WebSocket;
 * [VoiceLanguageModel.LOCAL_LLM] runs inference on the phone. Tool calls use the same session routing.
 *
 * Microphone capture and recognition stay active during generation and playback.
 * A nonblank recognition hypothesis cancels playback and the current reply.
 */
internal class DeviceVoiceSession(
    private val appContext: Context,
    settingsRepository: SettingsRepository,
    // Prepares each gateway connection from the ServiceCatalog, whose MCP clients declare the display.
    conversation: VoiceConversation,
    languageTag: String,
    issues: VoiceIssues,
    private val localModelOwner: LocalModelOwner = (appContext.applicationContext as GoModeApplication).localModelOwner,
    private val speech: DeviceSpeech =
        settingsRepository.settings.value.voiceSetup.let {
            AndroidDeviceSpeech(appContext, languageTag, it.deviceSpeechVoice, it.deviceSpeechRate)
        },
    private val thinkingEarcon: ThinkingEarcon = AndroidThinkingEarcon(appContext),
    // Unit tests pass one that records the chimes on the test thread.
    chimePlayer: VoiceChimePlayer = (appContext.applicationContext as GoModeApplication).voiceChimes,
    callController: VoiceCallController = NoopVoiceCallController(),
    beforeServerSwitch: suspend () -> Unit = {},
    private val startupTiming: () -> VoiceStartupTiming? = { null },
    // Tests replace the gateway transport: they deliver its frames on the test thread through the listener,
    // read the frames sent, and refuse or throw on a send, which a socket to a local server does not do on
    // demand.
    // TODO: Production never varies this factory. Moving DeviceVoiceSessionTest's gateway cases and
    // VoiceRecordingReplayTest to a MockWebServer WebSocket would deliver frames on OkHttp threads and need
    // the cross-thread waits that commit a6357f08 removed, so it was left out of the session-core refactor.
    // Remove the parameter, or narrow it to an internal transport interface, once the tests have a signal
    // for frames that real threads deliver; then delete the RuntimeException catch in sendOn, which only the
    // throwing fakes reach, since OkHttp's WebSocket.send returns false instead of throwing.
    private val webSocketFactory: (Request, WebSocketListener) -> WebSocket = { request, listener ->
        deviceWebSocketClient.newWebSocket(request, listener)
    },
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
    private val foreground = VoiceForegroundLease(appContext)
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var awaitingModelTurn = false

    // Inference drain ownership survives output cancellation and is transferred
    // synchronously when a replacement turn is queued behind the mutex.
    private var localInferenceOwner = 0L

    private var pendingUserUtterance: String? = null
    private var userSpeechActive = false
    private var listeningGeneration = 0L
    private val voiceModeChime = VoiceModeChime(chimePlayer)

    val speechLanguageState = speech.languageState
    private var languageJob: Job? = null

    fun checkSpeechLanguage() {
        if (state.value.connected || state.value.connectStatus != null || languageJob?.isActive == true) return
        languageJob = scope.launch { speech.checkLanguage() }
    }

    fun downloadSpeechLanguage() {
        if (state.value.connected || state.value.connectStatus != null || languageJob?.isActive == true) return
        languageJob = scope.launch { speech.downloadLanguage() }
    }

    // Speech off, pinned when a session starts; recovery keeps it.
    private var silent = false

    // The source the recognizer hears; output stays silent while it is a stream.
    override val audioInput = (appContext.applicationContext as GoModeApplication).voiceAudioInput

    init {
        scope.launchThinkingAudio(state, audioInput.source, thinkingEarcon) { !silent && it.needsThinkingAudio }
    }

    private var connectJob: Job? = null
    private val networkMonitor = DefaultNetworkMonitor(appContext)
    private var networkJob: Job? = null
    private var reconnectJob: Job? = null
    private var readinessJob: Job? = null
    private val recoveryPolicy = VoiceRecoveryPolicy()
    private var recoveryContext = ""
    private var pinnedVoice: GatewayVoiceSelection? = null

    // Recovery keeps its captured request instead of acquiring a newer UI owner.
    private var startupTimingOwner: VoiceStartupTiming? = null
    private var webSocket: WebSocket? = null
    private var preparedLocalModel: PreparedLocalModel? = null
    private var gatewaySetup: VoiceSetup? = null
    private val setup: VoiceSetup?
        get() = preparedLocalModel?.setup ?: gatewaySetup
    private val sessionTools: List<ToolDescriptor>
        get() = setup?.tools.orEmpty()

    // Track reply completion across gaps between streamed speech fragments.
    private var turnIdle = false
    private var ignoreNextRecognizedUtterance = false
    private val output =
        DeviceSpeechOutput(
            speech,
            onSpeaking = {
                thinkingEarcon.setThinking(false)
                voiceState.update { it.copy(speaking = true) }
                applyMicrophoneMode()
            },
            onDrained = ::onSpeechDrained,
            onError = ::setError,
        )

    init {
        // A stream has no echo cancellation, so the output stays silent while voice hears one.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            audioInput.source.collect { output.silence(it is VoiceAudioSource.Stream) }
        }
    }

    private val localTurnGeneration = AtomicLong()
    private val localTurnLock = Mutex()
    private var suppressReply = false
    private var awaitingReply = false
    private var pendingCancellations = 0
    private var remoteTurnActive = false

    init {
        scope.launch {
            launch { issues.followAudioRoute(callController.audioState) }
            callController.audioState.collect { audio ->
                voiceState.update {
                    it.withCallAudio(audio)
                }
            }
        }
        scope.launch {
            speech.microphoneRms.collect { rms ->
                voiceState.update {
                    val level =
                        if (it.connected && !it.muted) microphoneLevelFromRms(rms) else 0f
                    it.copy(micLevel = level)
                }
            }
        }
    }

    override fun connect(
        preserveTranscript: Boolean,
        conversationID: String?,
    ) {
        if (!preserveTranscript) {
            startupTimingOwner = startupTiming()
            silent = settingsRepository.settings.value.voiceSetup.speechOff
            voiceModeChime.started()
        }
        val timing = startupTimingOwner
        thinkingEarcon.setThinking(false)
        voiceState.update {
            it.copy(turnState = TurnState.Idle, connected = false, listening = false, speaking = false, micLevel = 0f)
        }
        val attempt = invalidateAttempt()
        cancelReadinessTimeout()
        reconnectJob?.cancel()
        reconnectJob = null
        awaitingModelTurn = false
        connectJob?.cancel()
        connectJob = null
        languageJob?.cancel()
        languageJob = null
        closeWebSocket()
        releaseEngine()
        speech.stopListening()
        turnIdle = false
        suppressReply = false
        awaitingReply = false
        pendingCancellations = 0
        remoteTurnActive = false
        gatewaySetup = null
        if (!preserveTranscript) {
            pendingNotifications.clear()
            recoveryPolicy.reset()
            recoveryContext = ""
            pinnedVoice = null
            this.conversationID = conversationID ?: UUID.randomUUID().toString()
            clearTranscript()
            voiceState.update { it.copy(usage = null, toolHistory = emptyList()) }
        }
        if (!speech.isAvailable()) {
            setError("On-device speech recognition is not available")
            return
        }
        val engineType = settingsRepository.settings.value.voiceSetup.effectiveLanguageModel
        startJoining()
        try {
            if (engineType == VoiceLanguageModel.GATEWAY) {
                conversation.begin(preserveTranscript, this.conversationID)
                finishJoining()
                this.conversationID = conversation.sessionID
            }
        } catch (e: VoiceSetupException) {
            setError(e.message ?: "Gateway conversation is unavailable")
            return
        }
        setStatus("Checking speech language…")
        connectJob =
            scope.launch {
                try {
                    timing?.enter(VoiceStartupStage.SPEECH_LANGUAGE)
                    val language = speech.checkLanguage()
                    if (!ownsAttempt(attempt)) return@launch
                    if (language != SpeechLanguageState.Ready && language !is SpeechLanguageState.Unverified) {
                        timing?.finish(VoiceStartupOutcome.FAILED)
                        disconnect("speech language $language")
                        return@launch
                    }
                    setStatus("Connecting…")
                    if (engineType != VoiceLanguageModel.LOCAL_LLM) {
                        foreground.start(initialVoiceCallerName(settingsRepository.settings.value))
                    }
                    if (engineType == VoiceLanguageModel.LOCAL_LLM) {
                        setStatus("Preparing local model…")
                        timing?.enter(VoiceStartupStage.MODEL)
                        preparedLocalModel = localModelOwner.acquire()
                        finishJoining()
                        // An account change during the load leaves its prepared conversation stale.
                        if (endIfConversationChanged()) return@launch
                        this@DeviceVoiceSession.conversationID = checkNotNull(preparedLocalModel).lifetime.sessionID
                    }
                    timing?.enter(VoiceStartupStage.TOOLS)
                    val setup =
                        preparedLocalModel?.setup ?: try {
                            conversation.prepare(pinnedVoice)
                        } catch (e: VoiceSetupException) {
                            if (ownsAttempt(attempt)) setError(e.message ?: "Voice setup failed")
                            return@launch
                        }
                    if (!ownsAttempt(attempt)) return@launch
                    if (!preserveTranscript && !conversation.frontendReadyForConnection()) {
                        setError(FRONTEND_NOT_READY)
                        return@launch
                    }
                    foreground.start(setup.serverName)
                    if (preparedLocalModel == null) gatewaySetup = setup
                    if (!callController.isStarted &&
                        callController.isSupported() &&
                        !callController.start(setup.serverName, setup.serverID) { error ->
                            if (error == null) disconnect("Telecom hang-up") else setError(error)
                        }
                    ) {
                        setError("Could not start the voice call")
                        return@launch
                    }
                    timing?.enter(VoiceStartupStage.TRANSPORT)
                    if (engineType == VoiceLanguageModel.GATEWAY) {
                        pinnedVoice = setup.voice
                        startNetworkMonitoring()
                        if (preserveTranscript) startReadinessTimeout(attempt)
                        openWebSocket(attempt, setup, timing)
                    } else {
                        openLocalEngine(attempt, checkNotNull(preparedLocalModel).engine)
                    }
                } catch (e: VoiceMcpAuthChangedException) {
                    if (ownsAttempt(attempt)) {
                        Log.i(TAG, "Service authentication changed during voice setup", e)
                        endForConversationChange()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    if (ownsAttempt(attempt)) {
                        if (preserveTranscript && engineType == VoiceLanguageModel.GATEWAY && networkJob != null) {
                            scheduleReconnect("Network connection failed")
                        } else {
                            timing?.finishFailure(e)
                            setError("connection: ${describeFailure(e)}")
                        }
                    }
                } catch (e: Exception) {
                    if (ownsAttempt(attempt)) {
                        timing?.finishFailure(e)
                        setError("connection: ${describeFailure(e)}")
                    }
                }
            }
    }

    // LocalModelOwner initialized the engine with the prepared setup.
    private fun openLocalEngine(
        attempt: Long,
        engine: LocalLlmEngine,
    ) {
        setStatus("Loading ${engine.modelName}…")
        if (!ownsAttempt(attempt)) return
        // Changes since setup reach the model with its next turn.
        pendingNotifications.markContextChanged()
        voiceState.update {
            it.copy(connectStatus = null, connected = true, failure = null)
        }
        issues.resolve(VoiceIssueKey.CONNECTION, VoiceIssueKey.GATEWAY)
        // The chime waits for the active call's route; played at once, it went unheard.
        callController.activate { if (ownsAttempt(attempt)) voiceModeChime.connected() }
        val announcing = pendingNotifications.announces()
        flushPendingNotifications()
        if (!ownsAttempt(attempt)) return
        if (!announcing) {
            turnIdle = true
        }
        maybeStartListening()
    }

    private fun openWebSocket(
        attempt: Long,
        setup: VoiceSetup,
        timing: VoiceStartupTiming?,
    ) {
        val request =
            Request
                .Builder()
                .url(textSessionWebSocketURL(setup.gatewayEndpointURL, setup.voice?.choiceID))
                .apply { webSocketHeaders(setup).forEach { (name, value) -> header(name, value) } }
                .build()
        val listener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    scope.launch {
                        if (!ownsAttempt(attempt)) {
                            webSocket.close(1000, null)
                            return@launch
                        }
                        this@DeviceVoiceSession.webSocket = webSocket
                        setStatus("Waiting for server…")
                        sendOn(
                            webSocket,
                            Json.encodeToString(
                                SessionSetup.serializer(),
                                gatewaySessionSetup(
                                    voiceToolDeclarations(sessionTools),
                                    setup.systemInstruction,
                                    setup.serviceContextText,
                                    languageTag,
                                    this@DeviceVoiceSession.conversationID,
                                    includeReasoning = settingsRepository.settings.value.showReasoning,
                                ),
                            ),
                            VOICE_MESSAGE_DELIVERY_ERROR,
                        )
                    }
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    scope.launch {
                        if (ownsAttempt(attempt) && this@DeviceVoiceSession.webSocket === webSocket) {
                            handleServerMessage(text, attempt, webSocket)
                        }
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    scope.launch {
                        // A pre-open failure arrives before onOpen assigned the socket,
                        // so accept any socket while this attempt owns none.
                        val current = this@DeviceVoiceSession.webSocket
                        if (ownsAttempt(attempt) && (current == null || current === webSocket)) {
                            val transient =
                                if (response == null) t is IOException else isTransientHTTPStatus(response.code)
                            if (transient && (voiceState.value.connected || recoveryPolicy.recovering)) {
                                scheduleReconnect("Network connection lost")
                                return@launch
                            }
                            timing?.finishFailure(t)
                            val message =
                                response?.let { gatewayHTTPError(it.code, it.request.url.encodedPath) }
                                    ?: if (t is java.io.IOException) gatewayNetworkError(t).message else t.message
                            setError(message ?: "Voice connection failed")
                        }
                    }
                }

                // OkHttp delivers the gateway's close frame only to onClosing; it calls onClosed once both
                // sides sent one, which for a gateway close needs this answer. The session's own close and
                // cancel drop the socket first, so their callbacks fail the identity check and onClosed
                // has nothing left to handle.
                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    webSocket.close(1000, null)
                    scope.launch {
                        if (ownsAttempt(attempt) && this@DeviceVoiceSession.webSocket === webSocket) {
                            // Answered above: a cancel from the reconnect would cut the answer off.
                            this@DeviceVoiceSession.webSocket = null
                            if (code in setOf(1001, 1011, 1012, 1013, 1014) &&
                                (voiceState.value.connected || recoveryPolicy.recovering)
                            ) {
                                scheduleReconnect("Voice gateway restarting")
                            } else {
                                disconnect("gateway closed the WebSocket: $code $reason")
                            }
                        }
                    }
                }
            }
        val socket = webSocketFactory(request, listener)
        if (ownsAttempt(attempt)) {
            webSocket = socket
        }
    }

    private fun webSocketHeaders(setup: VoiceSetup): Map<String, String> =
        buildMap {
            putAll(setup.gatewayHeaders)
            setup.service?.let { service ->
                put("X-Service-Kind", service.kind)
                put("X-Service-Instance", service.instanceID)
                put("X-Service-Origin", service.baseURL)
                put("Authorization", "Bearer ${service.token}")
            }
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
                        scheduleReconnect(if (network == null) "Waiting for network" else "Network changed")
                    }
                }
            }
    }

    private fun stopNetworkMonitoring() {
        cancelReadinessTimeout()
        networkJob?.cancel()
        networkJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        networkMonitor.close()
    }

    private fun scheduleReconnect(reason: String) {
        if (reconnectJob != null) return
        if (!recoveryPolicy.schedule()) {
            setError(RECOVERY_EXHAUSTED_ERROR)
            return
        }
        val attempt = invalidateAttempt()
        cancelReadinessTimeout()
        connectJob?.cancel()
        connectJob = null
        val abandoned = webSocket
        webSocket = null
        abandoned?.cancel()
        speech.stopListening()
        thinkingEarcon.setThinking(false)
        voiceState.update {
            it.copy(
                connected = false,
                listening = false,
                speaking = false,
                activeTool = null,
                turnState = TurnState.Idle,
                micLevel = 0f,
            )
        }
        setStatus("$reason; reconnecting…")
        reconnectJob =
            scope.launch {
                delay(recoveryPolicy.retryDelayMs())
                if (networkMonitor.network.value == null) {
                    networkMonitor.network.filterNotNull().first()
                    recoveryPolicy.networkReturned()
                }
                reconnectJob = null
                if (ownsAttempt(attempt) && recoveryPolicy.beginScheduledRecovery()) {
                    recoveryContext = buildNetworkRecoveryContext(voiceState.value.transcript)
                    connect(preserveTranscript = true)
                }
            }
    }

    private fun cancelReadinessTimeout() {
        readinessJob?.cancel()
        readinessJob = null
    }

    private fun startReadinessTimeout(attempt: Long) {
        cancelReadinessTimeout()
        // Fresh starts have a UI-owned startup budget. Recovery reuses a completed
        // startup lease, so this transport owns its replacement readiness deadline.
        readinessJob =
            scope.launch {
                delay(RECOVERY_READINESS_TIMEOUT_MS)
                readinessJob = null
                if (ownsAttempt(attempt)) scheduleReconnect("Voice gateway did not respond")
            }
    }

    // Error boundary: malformed messages must not crash.
    private suspend fun handleServerMessage(
        text: String,
        attempt: Long,
        origin: WebSocket,
    ) {
        if (!ownsAttempt(attempt) || webSocket !== origin) return
        try {
            val env = json.decodeFromString(MessageEnvelope.serializer(), text)
            when (env.kind) {
                MessageKind.SessionStatus -> {
                    if (!voiceState.value.connected) {
                        val status = json.decodeFromString(SessionStatus.serializer(), text)
                        voiceState.update {
                            it.copy(
                                connectStatus = status.message,
                                startupProgressAtMillis = SystemClock.elapsedRealtime(),
                            )
                        }
                    }
                }

                MessageKind.SessionReady -> {
                    Log.i(TAG, "session.ready received")
                    cancelReadinessTimeout()
                    recoveryPolicy.ready()
                    voiceState.update {
                        it.copy(connectStatus = null, connected = true, failure = null)
                    }
                    issues.resolve(VoiceIssueKey.CONNECTION, VoiceIssueKey.GATEWAY)
                    // The chime waits for the active call's route; played at once, it went unheard.
                    callController.activate { if (ownsAttempt(attempt)) voiceModeChime.connected() }
                    val context = joinedConversation?.withSwitchContext(recoveryContext) ?: recoveryContext
                    recoveryContext = ""
                    if (context.isNotEmpty()) {
                        send(json.encodeToString(ContextUpdate.serializer(), gatewayContextUpdate(context)))
                    }
                    val announcing = pendingNotifications.announces()
                    flushPendingNotifications()
                    if (!ownsAttempt(attempt) || webSocket !== origin) return
                    if (!announcing) turnIdle = true
                    maybeStartListening()
                }

                MessageKind.SessionUsage -> {
                    val report = json.decodeFromString(SessionUsage.serializer(), text)
                    voiceState.update { it.withUsageReport(report) }
                }

                MessageKind.AssistantTextDelta -> {
                    val msg = json.decodeFromString(AssistantTextDelta.serializer(), text)
                    handleAssistantText(msg.text, msg.responseID)
                }

                MessageKind.TurnStatus -> {
                    val msg = json.decodeFromString(TurnStatus.serializer(), text)
                    if (msg.state == TurnState.Thinking &&
                        pendingCancellations == 0 &&
                        (!suppressReply || awaitingReply)
                    ) {
                        suppressReply = false
                        awaitingReply = false
                        remoteTurnActive = true
                        turnIdle = false
                    }
                    if (!suppressReply) {
                        if (msg.state != TurnState.Thinking) thinkingEarcon.setThinking(false)
                        voiceState.update { it.copy(turnState = msg.state) }
                    }
                    if (msg.state == TurnState.Idle && !awaitingReply && pendingCancellations == 0) {
                        if (!gatewayToolPending(attempt)) awaitingModelTurn = false
                        flushPendingNotifications()
                        if (!ownsAttempt(attempt) || webSocket !== origin) return
                        finalizeAssistantReply()
                        if (!suppressReply) output.finish()
                        remoteTurnActive = false
                        turnIdle = true
                        finishReply()
                    }
                }

                MessageKind.ToolCall -> {
                    val msg = json.decodeFromString(ToolCall.serializer(), text)
                    if (suppressReply) {
                        // Retire calls in flight at cancellation without starting side
                        // effects or leaving the gateway waiting for their results.
                        sendToolResult(msg.id, msg.name, errorJson("Turn was interrupted"))
                    } else {
                        handleToolCall(msg, attempt, origin)
                    }
                }

                MessageKind.ToolCancel -> {
                    cancelGatewayTool(json.decodeFromString(ToolCancel.serializer(), text).id)
                }

                MessageKind.Interrupted -> {
                    if (pendingCancellations > 0) {
                        pendingCancellations--
                    } else {
                        remoteTurnActive = false
                        awaitingReply = false
                    }
                    finalizeAssistantReply()
                    stopPlayback()
                    turnIdle = !remoteTurnActive
                    flushAfterRemoteInterruption()
                    if (!ownsAttempt(attempt) || webSocket !== origin) return
                    voiceState.update {
                        it.copy(
                            speaking = false,
                            activeTool = null,
                            turnState = if (turnIdle && pendingUserUtterance == null) TurnState.Idle else it.turnState,
                        )
                    }
                    finishReply()
                }

                MessageKind.Error -> {
                    val msg = json.decodeFromString(Error.serializer(), text)
                    if (msg.recoverable) {
                        Log.w(TAG, "Recoverable gateway error: ${msg.message}")
                        issues.raise(VoiceIssueKey.GATEWAY, msg.message)
                    } else {
                        setError(msg.message)
                    }
                }

                else -> {
                    Log.w(TAG, "Unrecognized server message: ${env.kind}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (ownsAttempt(attempt) && webSocket === origin) {
                setError(e.message ?: "Failed to process server message")
            }
        }
    }

    private fun handleAssistantText(
        delta: String,
        responseID: String?,
    ) {
        if (delta.isEmpty() || suppressReply) return
        turnIdle = false
        voiceState.update {
            it.withTranscriptChunk(TranscriptSpeaker.ASSISTANT, delta, responseID = responseID)
        }
        if (!silent) output.append(delta)
    }

    // Generation owns transcript boundaries; playback can finish between streamed fragments.
    private fun finalizeAssistantReply() {
        voiceState.update { state ->
            val last = state.transcript.lastOrNull()
            if (last?.speaker != TranscriptSpeaker.ASSISTANT || last.final) {
                state
            } else {
                state.copy(transcript = state.transcript.dropLast(1) + last.copy(final = true))
            }
        }
    }

    // Every attempt change stops the output, so a drained callback belongs to the current attempt.
    private fun onSpeechDrained() {
        val attempt = currentAttempt
        voiceState.update { it.copy(speaking = false) }
        flushPendingNotifications()
        if (!ownsAttempt(attempt)) return
        finishReply()
    }

    // A playback gap between streamed fragments does not finish the reply.
    private fun finishReply() {
        if (!turnIdle || output.active || remoteTurnActive || pendingUserUtterance != null) return
        voiceState.update { it.copy(microphoneMode = it.microphoneMode.afterReply()) }
        maybeStartListening()
    }

    private fun reportAttemptError(
        attempt: Long,
        message: String,
    ) {
        if (attempt != currentAttempt) return
        setError(message)
    }

    private fun maybeStartListening() {
        if (!voiceState.value.connected || voiceState.value.muted) return
        if (voiceState.value.listening) return
        val attempt = currentAttempt
        val recognition = ++listeningGeneration

        fun currentRecognition() =
            ownsAttempt(attempt) && recognition == listeningGeneration && voiceState.value.listening
        voiceState.update { it.copy(listening = true) }
        speech.startListening(
            onResult = { text -> if (currentRecognition()) handleUserUtterance(attempt, text) },
            onPartial = { text ->
                if (currentRecognition()) {
                    if (text.isNotBlank()) {
                        userSpeechActive = true
                        if (!ignoreNextRecognizedUtterance) interruptReply()
                    }
                    if (!ignoreNextRecognizedUtterance && currentRecognition()) {
                        voiceState.update { it.withDeviceUserText(text, final = false) }
                    }
                }
            },
            onIdle = { if (currentRecognition()) handleListeningIdle(attempt) },
            onError = { message ->
                if (currentRecognition()) {
                    when (speech.languageState.value) {
                        SpeechLanguageState.Missing, SpeechLanguageState.Unsupported -> {
                            disconnect("speech language ${speech.languageState.value}")
                        }

                        else -> {
                            reportAttemptError(attempt, message)
                        }
                    }
                }
            },
        )
    }

    private fun handleListeningIdle(attempt: Long) {
        if (attempt != currentAttempt) return
        userSpeechActive = false
        voiceState.update { it.copy(listening = false, transcript = it.transcript.withoutUserDraft()) }
        flushPendingNotifications()
        maybeStartListening()
    }

    private fun handleUserUtterance(
        attempt: Long,
        text: String,
    ) {
        if (attempt != currentAttempt) return
        if (ignoreNextRecognizedUtterance) {
            ignoreNextRecognizedUtterance = false
            handleListeningIdle(attempt)
            return
        }
        userSpeechActive = true
        interruptReply()
        userSpeechActive = false
        if (!ownsAttempt(attempt)) return
        turnIdle = false
        output.clear()
        voiceState.update {
            it
                .copy(
                    listening = false,
                    turnState = TurnState.Thinking,
                ).withDeviceUserText(text, final = true)
        }
        val local = preparedLocalModel
        if (local != null) {
            executeLocalTurn(attempt, text, local.engine)
        } else if (pendingNotifications.isNotEmpty() && awaitingModelTurn) {
            // Keep the replacement behind canceled model/tool work so its focus
            // update reaches the gateway before the next user message.
            pendingUserUtterance = text
        } else {
            flushPendingNotifications(allowResponse = false)
            if (ownsAttempt(attempt)) {
                awaitingReply = true
                sendUserMessage(text)
            } else {
                // The flush restarted the model session; the new one takes this utterance once ready.
                pendingUserUtterance = text
            }
        }
        maybeStartListening()
    }

    private fun stopPlayback() {
        output.stop()
        voiceState.update { it.copy(speaking = false) }
    }

    private fun interruptReply() {
        val attempt = currentAttempt
        val remote = preparedLocalModel == null
        if (suppressReply && (!remote || !remoteTurnActive)) return
        val generating =
            if (remote) {
                remoteTurnActive || awaitingModelTurn || gatewayToolPending()
            } else {
                !turnIdle
            }
        val activeReply = generating || output.active
        suppressReply = true
        awaitingReply = false
        remoteTurnActive = false
        turnIdle = true
        localTurnGeneration.incrementAndGet()
        finalizeAssistantReply()
        output.clear()
        voiceState.update { it.copy(turnState = TurnState.Idle, activeTool = null) }
        if (!activeReply) return
        stopPlayback()
        // Playback may be the last owner holding context after generation finishes.
        // Active model turns and tools keep their existing notification guards.
        flushPendingNotifications()
        if (!ownsAttempt(attempt)) return
        if (remote) {
            pendingCancellations++
            send(json.encodeToString(TurnCancel.serializer(), TurnCancel(MessageKind.TurnCancel, "user speech")))
        }
    }

    private fun executeLocalTurn(
        attempt: Long,
        text: String,
        activeEngine: LocalLlmEngine,
        serviceUpdate: Boolean = false,
    ) {
        val turn = localTurnGeneration.incrementAndGet()
        val responseID = UUID.randomUUID().toString()
        localInferenceOwner = turn
        suppressReply = false
        awaitingModelTurn = true
        turnIdle = false
        scope.launch {
            localTurnLock.withLock {
                fun currentTurn() = ownsAttempt(attempt) && turn == localTurnGeneration.get()
                if (!currentTurn()) {
                    if (ownsAttempt(attempt) && localInferenceOwner == turn) {
                        awaitingModelTurn = false
                        flushPendingNotifications()
                    }
                    return@withLock
                }
                if (endIfConversationChanged()) return@withLock
                awaitingModelTurn = true
                voiceState.update { it.copy(turnState = TurnState.Thinking) }
                // Engine callbacks arrive in order; join the last Main delivery before
                // tools or completion so finalization cannot overtake a queued text delta.
                var lastDelta: Job? = null
                try {
                    // The diff is taken as the turn starts, so it holds each changed section once.
                    // Alerts that do not fit stay pending and get their own turn after this one.
                    val context =
                        if (serviceUpdate) null else pendingNotifications.drain(announce = false)?.text
                    activeEngine.processTurn(
                        input = UserTurnInput(text = text, serviceUpdate = serviceUpdate, context = context),
                        onDelta = { delta ->
                            lastDelta =
                                scope.launch {
                                    if (currentTurn()) handleAssistantText(delta, responseID)
                                }
                        },
                        onUsage = { usage ->
                            // Measured work survives a failed or interrupted turn. The attempt
                            // check still prevents delivery into a replacement conversation.
                            withContext(NonCancellable + Dispatchers.Main) {
                                lastDelta?.join()
                                if (ownsAttempt(attempt)) {
                                    val counts =
                                        TokenUsage(
                                            inputTokens = usage.inputTokens,
                                            outputTokens = usage.outputTokens,
                                        )
                                    voiceState.update {
                                        it.withUsageReport(
                                            SessionUsage(
                                                MessageKind.SessionUsage,
                                                sessionID = responseID,
                                                provider = "LiteRT-LM",
                                                model = activeEngine.modelName,
                                                totals = counts,
                                                responseID = responseID,
                                                responseUsage = counts,
                                                contextTokens = usage.contextTokens,
                                                contextWindow = usage.contextWindow,
                                            ),
                                        )
                                    }
                                }
                            }
                        },
                        onToolCall = { toolCall ->
                            lastDelta?.join()
                            withContext(Dispatchers.Main) {
                                if (currentTurn()) {
                                    handleToolCallLocal(toolCall, attempt, turn)
                                } else {
                                    errorJson("Turn was interrupted")
                                }
                            }
                        },
                    )
                    lastDelta?.join()
                    if (currentTurn()) {
                        awaitingModelTurn = false
                        thinkingEarcon.setThinking(false)
                        finalizeAssistantReply()
                        output.finish()
                        turnIdle = true
                        voiceState.update { it.copy(turnState = TurnState.Idle) }
                        finishReply()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (currentTurn()) {
                        setError("llm: ${describeFailure(e)}")
                    }
                } finally {
                    if (ownsAttempt(attempt) && localInferenceOwner == turn) {
                        awaitingModelTurn = false
                        flushPendingNotifications()
                    }
                }
            }
        }
    }

    private suspend fun handleToolCallLocal(
        msg: ToolCall,
        attempt: Long,
        turn: Long,
    ): JsonElement {
        if (!ownsAttempt(attempt)) return errorJson("Voice session ended.")
        val outcome = asToolWork { runTool(msg) { ownsAttempt(attempt) && turn == localTurnGeneration.get() } }
        return when (outcome) {
            is ToolOutcome.Result -> outcome.result
            is ToolOutcome.Failed -> errorJson(outcome.message)
            ToolOutcome.Stale -> errorJson("Turn was interrupted")
            ToolOutcome.Ended -> errorJson("Conversation authorization changed")
        }
    }

    private suspend fun handleToolCall(
        msg: ToolCall,
        attempt: Long,
        origin: WebSocket,
    ) = runGatewayTool(attempt, msg.id, { cancelled ->
        // A cancelled call starts no reply, so a turn that already ended no longer awaits one.
        if (cancelled && turnIdle && !gatewayToolPending()) awaitingModelTurn = false
        flushAfterRemoteInterruption()
    }) {
        awaitingModelTurn = true
        when (val outcome = runTool(msg) { ownsAttempt(attempt) && webSocket === origin }) {
            is ToolOutcome.Result -> sendToolResult(msg.id, msg.name, outcome.result)
            is ToolOutcome.Failed -> sendToolResult(msg.id, msg.name, errorJson(outcome.message))
            ToolOutcome.Stale, ToolOutcome.Ended -> Unit
        }
    }

    override fun stopAfterDisconnect() {
        stopNetworkMonitoring()
        recoveryPolicy.reset()
        recoveryContext = ""
        pinnedVoice = null
        languageJob?.cancel()
        languageJob = null
        thinkingEarcon.setThinking(false)
        invalidateAttempt()
        connectJob?.cancel()
        connectJob = null
        closeWebSocket()
        releaseEngine()
        speech.stopListening()
        pendingNotifications.clear()
        turnIdle = false
        suppressReply = false
        awaitingReply = false
        pendingCancellations = 0
        remoteTurnActive = false
        voiceModeChime.ending()
        callController.endLocal { voiceModeChime.ended() }
        foreground.stop()
        gatewaySetup = null
        voiceState.update { it.copy(transcript = it.transcript.withoutUserDraft()) }
    }

    override fun stopAfterFailure() {
        stopNetworkMonitoring()
        thinkingEarcon.setThinking(false)
        invalidateAttempt()
        connectJob?.cancel()
        connectJob = null
        closeWebSocket()
        releaseEngine()
        speech.stopListening()
        suppressReply = true
        pendingNotifications.clear()
        voiceModeChime.ending()
        callController.endLocal { voiceModeChime.ended() }
        foreground.stop()
        gatewaySetup = null
        voiceState.update { it.copy(micLevel = 0f, transcript = it.transcript.withoutUserDraft()) }
    }

    override fun setMicrophoneMode(mode: MicrophoneMode) {
        voiceState.update { it.copy(microphoneMode = mode) }
        applyMicrophoneMode()
    }

    override fun muteNextUtterance() {
        ignoreNextRecognizedUtterance = true
        setMicrophoneMode(MicrophoneMode.MUTE_ONCE)
    }

    private fun applyMicrophoneMode() {
        if (voiceState.value.muted) {
            speech.stopListening()
            voiceState.update { it.copy(listening = false, micLevel = 0f) }
        } else {
            maybeStartListening()
        }
    }

    override fun selectAudioDevice(deviceId: Int) {
        callController.selectAudioDevice(deviceId)
    }

    override fun clearTranscript() {
        voiceState.update { it.copy(transcript = emptyList(), userContent = null) }
    }

    override fun close() {
        disconnect("session closed")
        // close is terminal: no caller reconnects a closed session. A local turn this cancels still
        // drains its native inference (LocalLlmEngine.generateReply).
        scope.cancel()
        speech.close()
    }

    override fun contextUpdateBlocked() =
        userSpeechActive || output.active || awaitingModelTurn || !voiceState.value.connected || gatewayToolPending()

    override fun deliverPendingContext(allowResponse: Boolean) {
        val attempt = currentAttempt
        val local = preparedLocalModel
        if (local != null) {
            // A local model takes context only with a turn, so quiet changes wait for the next one.
            if (pendingNotifications.announces()) {
                pendingNotifications.drain(announce = true)?.let {
                    executeLocalTurn(attempt, it.text, local.engine, serviceUpdate = true)
                }
            }
        } else {
            // Alerts past the limit wait for the next flush, once this update's turn ends.
            pendingNotifications.drain(announce = true)?.let { update ->
                // A queued user utterance already requests the next response. Deliver
                // its service alerts as context before that request, without a competing turn.
                sendContextUpdate(update.text, update.generate && allowResponse && pendingUserUtterance == null)
            }
        }
        if (!ownsAttempt(attempt)) return
        pendingUserUtterance?.let { text ->
            pendingUserUtterance = null
            userSpeechActive = false
            awaitingReply = true
            sendUserMessage(text)
        }
    }

    // A new model session declares the active server's tools; the call, transcript, and pending alerts
    // stay. The new session hears only the handoff, once its tools are declared.
    override fun restartModelSession() {
        val attempt = currentAttempt
        val conversation = checkNotNull(joinedConversation)
        val prepared = preparedLocalModel
        if (prepared == null) {
            Log.i(TAG, "Restarting the gateway session with the active server's tools")
            val queued = pendingUserUtterance
            connect(preserveTranscript = true)
            pendingUserUtterance = queued
            return
        }
        Log.i(TAG, "Restarting the local conversation with the active server's tools")
        // Blocks flushes and turns until the replaced conversation is ready.
        awaitingModelTurn = true
        scope.launch {
            localTurnLock.withLock {
                if (!ownsAttempt(attempt) || preparedLocalModel !== prepared) return@withLock
                try {
                    val setup = conversation.restartLocal(prepared.setup)
                    val context =
                        EngineSessionContext(
                            languageTag = languageTag,
                            systemInstruction = setup.systemInstruction,
                            serviceContextText = conversation.withSwitchContext(setup.serviceContextText),
                            tools = setup.tools,
                        )
                    prepared.engine.resetConversation(context)
                    if (!ownsAttempt(attempt)) return@withLock
                    preparedLocalModel = prepared.copy(setup = setup)
                } catch (e: VoiceSetupException) {
                    if (ownsAttempt(attempt)) endForConversationChange()
                    return@withLock
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (ownsAttempt(attempt)) setError("connection: ${describeFailure(e)}")
                    return@withLock
                }
                awaitingModelTurn = false
            }
            if (ownsAttempt(attempt)) flushPendingNotifications()
        }
    }

    private fun flushAfterRemoteInterruption() {
        if (suppressReply &&
            !remoteTurnActive &&
            !awaitingReply &&
            pendingCancellations == 0 &&
            !gatewayToolPending()
        ) {
            awaitingModelTurn = false
        }
        flushPendingNotifications()
    }

    private fun setStatus(status: String) {
        Log.i(TAG, status)
        voiceState.update { it.copy(connectStatus = status, failure = null) }
    }

    private fun send(text: String) {
        val socket = webSocket
        if (socket != null) {
            sendOn(socket, text, VOICE_MESSAGE_DELIVERY_ERROR)
        }
    }

    // Transport boundary: terminate visibly without replaying a failed send.
    private fun sendOn(
        webSocket: WebSocket,
        text: String,
        failureMessage: String,
    ) {
        if (this.webSocket !== webSocket) return
        val accepted =
            try {
                webSocket.send(text)
            } catch (e: RuntimeException) {
                Log.w(TAG, "WebSocket send failed: ${e.javaClass.simpleName}")
                false
            }
        if (!accepted) {
            Log.w(TAG, "Voice message delivery failed: bytes=${text.toByteArray(Charsets.UTF_8).size}")
            setError(failureMessage)
        }
    }

    private fun sendUserMessage(text: String) {
        awaitingModelTurn = true
        remoteTurnActive = true
        turnIdle = false
        send(json.encodeToString(UserMessage.serializer(), gatewayUserMessage(text)))
    }

    private fun sendContextUpdate(
        text: String,
        generate: Boolean,
    ) {
        if (generate) {
            remoteTurnActive = true
            turnIdle = false
            awaitingReply = true
            awaitingModelTurn = true
        }
        send(json.encodeToString(ContextUpdate.serializer(), gatewayContextUpdate(text, generate)))
    }

    private fun sendToolResult(
        id: String,
        name: String,
        result: JsonElement,
    ) {
        val socket = webSocket ?: return
        sendOn(
            socket,
            json.encodeToString(ToolResult.serializer(), gatewayToolResult(id, name, result)),
            VOICE_TOOL_RESULT_DELIVERY_ERROR,
        )
    }

    private fun releaseEngine() {
        preparedLocalModel?.let(localModelOwner::release)
        preparedLocalModel = null
    }

    private fun closeWebSocket() {
        val current = webSocket
        webSocket = null
        current?.close(1000, null)
    }

    private fun invalidateAttempt(): Long {
        val attempt = nextAttempt()
        ignoreNextRecognizedUtterance = false
        pendingUserUtterance = null
        userSpeechActive = false
        output.stop()
        localTurnGeneration.incrementAndGet()
        return attempt
    }

    // An attempt also ends once the conversation's owner withdraws authority, as a car call does when its
    // page stops being ready.
    override fun ownsAttempt(attempt: Long): Boolean = super.ownsAttempt(attempt) && conversation.hasAuthority()
}
