// Owns device speech and routes text turns to the selected local engine or voice gateway.
//
// SpeechRecognizer transcribes and TextToSpeech speaks. With the Remote LLM engine the session
// opens a WebSocket to the gateway text route, sends session.setup and user.message, synthesizes
// assistant.text.delta, and executes tool.call through the service catalog; the gateway sends no
// audio. The wire contract is voicegateway/api/v2/protocol.go. MicrophoneAudioSource owns capture
// and keeps recognizing during assistant playback, so recognized speech interrupts the reply. Mode
// and language changes are disabled while a session connects or stays active. A session whose setup
// has speech off (VoiceSetupPreference.speechOff) pins it when it starts: it speaks nothing, plays no
// thinking music or chimes, and a reply finishes when its text ends; the transcript and glasses show
// it.
package com.fghbuild.gomode.voice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.sdk.v1.ClientExtensions
import com.fghbuild.gomode.service.DefaultNetworkMonitor
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.service.isTransientHTTPStatus
import com.fghbuild.gomode.ui.web.FrontendVoiceTools
import com.fghbuild.mcp.sdk.v1.ToolDescriptor
import com.fghbuild.voicegateway.sdk.v2.AssistantTextDelta
import com.fghbuild.voicegateway.sdk.v2.ContextUpdate
import com.fghbuild.voicegateway.sdk.v2.Error
import com.fghbuild.voicegateway.sdk.v2.MessageEnvelope
import com.fghbuild.voicegateway.sdk.v2.MessageKind
import com.fghbuild.voicegateway.sdk.v2.SessionSetup
import com.fghbuild.voicegateway.sdk.v2.SessionStatus
import com.fghbuild.voicegateway.sdk.v2.SessionUsage
import com.fghbuild.voicegateway.sdk.v2.TokenUsage
import com.fghbuild.voicegateway.sdk.v2.ToolCall
import com.fghbuild.voicegateway.sdk.v2.ToolResult
import com.fghbuild.voicegateway.sdk.v2.TurnCancel
import com.fghbuild.voicegateway.sdk.v2.TurnState
import com.fghbuild.voicegateway.sdk.v2.TurnStatus
import com.fghbuild.voicegateway.sdk.v2.UserMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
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
private const val TEXT_SESSION_PATH = "/api/voicegateway/v2/voice/text"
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
 * DeviceVoiceSetupSource says who prepares each connection of a [DeviceVoiceSession]. Owners pick it
 * from the language model: gateway and local-model sessions share a conversation, keyword engines
 * prepare the selected service.
 */
internal sealed interface DeviceVoiceSetupSource {
    /** [conversation] prepares each connection from the ServiceCatalog, whose MCP clients declare the display. */
    class Shared(
        val conversation: VoiceConversation,
    ) : DeviceVoiceSetupSource

    /** [prepare] resolves the selected service for the connection's session ID. */
    class SelectedService(
        val prepare: suspend (sessionID: String) -> VoiceSetup,
    ) : DeviceVoiceSetupSource {
        /** Prepares the active service with an MCP client whose requests declare [glassesExtensions]. */
        constructor(
            settingsRepository: SettingsRepository,
            settingsClient: ServiceSettingsClient,
            bearerTokenFor: (String) -> String?,
            glassesExtensions: () -> ClientExtensions?,
        ) : this({ sessionID ->
            prepareVoiceSetup(
                settingsRepository,
                settingsClient,
                bearerTokenFor,
                VoiceSetupMcp.Service(glassesExtensions),
                sessionID = sessionID,
            )
        })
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
    private val settingsRepository: SettingsRepository,
    private val setupSource: DeviceVoiceSetupSource,
    private val frontendTools: FrontendVoiceTools = FrontendVoiceTools(),
    private val isAuthorityCurrent: () -> Boolean = { true },
    private val languageTag: String,
    override val issues: VoiceIssues,
    private val localModelOwner: LocalModelOwner = (appContext.applicationContext as GoModeApplication).localModelOwner,
    private val speech: DeviceSpeech =
        settingsRepository.settings.value.voiceSetup.let {
            AndroidDeviceSpeech(appContext, languageTag, it.deviceSpeechVoice, it.deviceSpeechRate)
        },
    private val thinkingEarcon: ThinkingEarcon = AndroidThinkingEarcon(appContext),
    private val callController: VoiceCallController = NoopVoiceCallController(),
    // Runs before switch_server changes the active server.
    private val beforeServerSwitch: suspend () -> Unit = {},
    private val startupTiming: () -> VoiceStartupTiming? = { null },
    private val webSocketFactory: (Request, WebSocketListener) -> WebSocket = { request, listener ->
        deviceWebSocketClient.newWebSocket(request, listener)
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val engineFactory: (VoiceLanguageModel) -> OnDeviceVoiceEngine = { engineType ->
        createOnDeviceEngine(appContext, engineType, ioDispatcher)
    },
) : VoiceSessionController {
    // A session joins the shared conversation at its first connect. Until then teardown must not finish
    // it: LocalModelOwner may already have begun it for a prepared local model.
    private var joinedConversation = false
    private val voiceConversation: VoiceConversation?
        get() = (setupSource as? DeviceVoiceSetupSource.Shared)?.conversation?.takeIf { joinedConversation }
    private val foreground = VoiceForegroundLease(appContext)
    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var toolWork = SupervisorJob()
    private val attemptGeneration = AtomicLong()
    private val pendingGatewayTools = mutableMapOf<Long, Int>()
    private var awaitingModelTurn = false

    // Inference drain ownership survives output cancellation and is transferred
    // synchronously when a replacement turn is queued behind the mutex.
    private var localInferenceOwner = 0L

    private var pendingUserUtterance: String? = null
    private var userSpeechActive = false
    private var listeningGeneration = 0L
    private val voiceModeChime =
        VoiceModeChime((appContext.applicationContext as GoModeApplication).voiceChimes.player())

    private val _state = MutableStateFlow(VoiceState())
    override val state: StateFlow<VoiceState> = _state.asStateFlow()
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

    // Pinned when a session starts; recovery keeps it.
    private var silent = false

    init {
        scope.launchThinkingAudio(state, thinkingEarcon) { !silent && it.needsThinkingAudio }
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
    private var otherEngine: OnDeviceVoiceEngine? = null
    private var preparedLocalModel: PreparedLocalModel? = null
    private val engine: OnDeviceVoiceEngine?
        get() = preparedLocalModel?.engine ?: otherEngine
    private var otherSetup: VoiceSetup? = null
    private val setup: VoiceSetup?
        get() = preparedLocalModel?.setup ?: otherSetup
    private val mcpClient: McpClient?
        get() = setup?.mcpClient
    private val sessionTools: List<ToolDescriptor>
        get() = setup?.tools.orEmpty()
    private var frontendToolNames: Set<String> = emptySet()
    private var conversationID = UUID.randomUUID().toString()

    // Track reply completion across gaps between streamed speech fragments.
    private var turnIdle = false
    private var ignoreNextRecognizedUtterance = false
    private val output =
        DeviceSpeechOutput(
            speech,
            onSpeaking = {
                thinkingEarcon.setThinking(false)
                _state.update { it.copy(speaking = true) }
                applyMicrophoneMode()
            },
            onDrained = ::onSpeechDrained,
            onError = ::setError,
        )
    private val localTurnGeneration = AtomicLong()
    private val localTurnLock = Mutex()
    private var suppressReply = false
    private var awaitingReply = false
    private var pendingCancellations = 0
    private var remoteTurnActive = false
    private val pendingNotifications =
        PendingVoiceContext { voiceConversation?.takeIf { it.isCurrent() } }

    init {
        scope.launch {
            launch { issues.followAudioRoute(callController.audioState) }
            callController.audioState.collect { audio ->
                _state.update {
                    it.withCallAudio(audio)
                }
            }
        }
        scope.launch {
            speech.microphoneRms.collect { rms ->
                _state.update {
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
        }
        val timing = startupTimingOwner
        thinkingEarcon.setThinking(false)
        _state.update {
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
        otherSetup = null
        if (!preserveTranscript) {
            pendingNotifications.clear()
            recoveryPolicy.reset()
            recoveryContext = ""
            pinnedVoice = null
            this.conversationID = conversationID ?: UUID.randomUUID().toString()
            clearTranscript()
            _state.update { it.copy(usage = null, toolHistory = emptyList()) }
        }
        if (!preserveTranscript && !frontendTools.isReady) {
            setError(FRONTEND_NOT_READY)
            return
        }
        if (!speech.isAvailable()) {
            setError("On-device speech recognition is not available")
            return
        }
        val engineType = settingsRepository.settings.value.voiceSetup.effectiveLanguageModel
        // The owner picked the source for the language model it saw; a mismatch means settings changed since.
        val shared = setupSource is DeviceVoiceSetupSource.Shared
        if ((engineType == VoiceLanguageModel.LOCAL_LLM && !shared) ||
            (engineType == VoiceLanguageModel.NEEDLE_WHISTLE && shared)
        ) {
            setError(VOICE_SETTINGS_CHANGED)
            return
        }
        joinedConversation = true
        try {
            if (engineType == VoiceLanguageModel.GATEWAY) {
                voiceConversation?.begin(preserveTranscript, this.conversationID)
                voiceConversation?.let { this.conversationID = it.sessionID }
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
                        this@DeviceVoiceSession.conversationID = checkNotNull(preparedLocalModel).lifetime.sessionID
                    }
                    timing?.enter(VoiceStartupStage.TOOLS)
                    val setup =
                        preparedLocalModel?.setup ?: try {
                            when (setupSource) {
                                is DeviceVoiceSetupSource.Shared -> {
                                    setupSource.conversation.prepare(pinnedVoice)
                                }

                                is DeviceVoiceSetupSource.SelectedService -> {
                                    setupSource.prepare(this@DeviceVoiceSession.conversationID)
                                }
                            }
                        } catch (e: VoiceSetupException) {
                            if (engineType != VoiceLanguageModel.NEEDLE_WHISTLE) {
                                if (ownsAttempt(attempt)) setError(e.message ?: "Voice setup failed")
                                return@launch
                            } else {
                                val selected = settingsRepository.settings.value
                                standaloneVoiceSetup().copy(
                                    serverName = initialVoiceCallerName(selected),
                                    serverID = selected.activeServiceId.takeIf { it.isNotEmpty() },
                                )
                            }
                        }
                    if (!ownsAttempt(attempt)) return@launch
                    if (!preserveTranscript &&
                        (!frontendTools.isReady || voiceConversation?.frontendReadyForConnection() == false)
                    ) {
                        setError(FRONTEND_NOT_READY)
                        return@launch
                    }
                    foreground.start(setup.serverName)
                    if (preparedLocalModel == null) otherSetup = setup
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
                        openLocalEngine(attempt, setup, engineType)
                    }
                } catch (e: VoiceMcpAuthChangedException) {
                    if (ownsAttempt(attempt)) {
                        Log.i(TAG, "Service authentication changed during voice setup", e)
                        endForConversationChange()
                    }
                } catch (e: TimeoutCancellationException) {
                    if (ownsAttempt(attempt)) timing?.noteTimeout()
                    throw e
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

    private suspend fun openLocalEngine(
        attempt: Long,
        setup: VoiceSetup,
        engineType: VoiceLanguageModel,
    ) {
        check(engineType != VoiceLanguageModel.LOCAL_LLM || preparedLocalModel != null)
        val localEngine = preparedLocalModel?.engine ?: withContext(ioDispatcher) { engineFactory(engineType) }
        if (preparedLocalModel == null) otherEngine = localEngine
        val context =
            EngineSessionContext(
                languageTag = languageTag,
                systemInstruction = setup.systemInstruction,
                serviceContextText = setup.serviceContextText,
                tools = sessionTools,
                mcpClient = mcpClient,
            )
        val modelDisplay = localEngine.modelName ?: localEngine.engineType.label
        setStatus("Loading $modelDisplay…")
        if (preparedLocalModel == null) {
            withContext(ioDispatcher) { localEngine.initialize(context) }
        }
        if (!ownsAttempt(attempt)) return
        // Changes since setup reach the model with its next turn.
        pendingNotifications.markContextChanged()
        frontendToolNames = frontendTools.declarations.map { it.name }.toSet()
        _state.update {
            it.copy(connectStatus = null, connected = true, failure = null)
        }
        issues.resolve(VoiceIssueKey.CONNECTION, VoiceIssueKey.GATEWAY)
        callController.activate()
        if (!silent) voiceModeChime.connected()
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
                        frontendToolNames = frontendTools.declarations.map { it.name }.toSet()
                        sendOn(
                            webSocket,
                            Json.encodeToString(
                                SessionSetup.serializer(),
                                gatewaySessionSetup(
                                    voiceToolDeclarations(sessionTools, frontendTools.declarations),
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
                            if (transient && (_state.value.connected || recoveryPolicy.recovering)) {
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

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    scope.launch {
                        if (ownsAttempt(attempt) && this@DeviceVoiceSession.webSocket === webSocket) {
                            if (code in setOf(1001, 1011, 1012, 1013, 1014) &&
                                (_state.value.connected || recoveryPolicy.recovering)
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
        _state.update {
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
                    recoveryContext = buildNetworkRecoveryContext(_state.value.transcript)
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
                    if (!_state.value.connected) {
                        val status = json.decodeFromString(SessionStatus.serializer(), text)
                        _state.update {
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
                    _state.update {
                        it.copy(connectStatus = null, connected = true, failure = null)
                    }
                    issues.resolve(VoiceIssueKey.CONNECTION, VoiceIssueKey.GATEWAY)
                    callController.activate()
                    if (!silent) voiceModeChime.connected()
                    if (recoveryContext.isNotEmpty()) {
                        send(json.encodeToString(ContextUpdate.serializer(), gatewayContextUpdate(recoveryContext)))
                        recoveryContext = ""
                    }
                    val announcing = pendingNotifications.announces()
                    flushPendingNotifications()
                    if (!ownsAttempt(attempt) || webSocket !== origin) return
                    if (!announcing) turnIdle = true
                    maybeStartListening()
                }

                MessageKind.SessionUsage -> {
                    val report = json.decodeFromString(SessionUsage.serializer(), text)
                    _state.update { it.withUsageReport(report) }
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
                        _state.update { it.copy(turnState = msg.state) }
                    }
                    if (msg.state == TurnState.Idle && !awaitingReply && pendingCancellations == 0) {
                        if (!pendingGatewayTools.containsKey(attempt)) awaitingModelTurn = false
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
                    _state.update {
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
        _state.update {
            it.withTranscriptChunk(TranscriptSpeaker.ASSISTANT, delta, responseID = responseID)
        }
        if (!silent) output.append(delta)
    }

    private fun appendToolDiagnostic(
        name: String,
        message: String,
    ) {
        val diagnostic = TranscriptEntry(TranscriptSpeaker.ASSISTANT, "[$name] $message", final = true)
        _state.update { state ->
            val reply =
                state.transcript.lastOrNull()?.takeIf {
                    it.speaker == TranscriptSpeaker.ASSISTANT && !it.final
                }
            // Keep the streamed reply at the tail so later deltas extend it and scrolling follows it.
            state.copy(
                transcript =
                    if (reply == null) {
                        state.transcript + diagnostic
                    } else {
                        state.transcript.dropLast(1) + diagnostic + reply
                    },
            )
        }
    }

    // Generation owns transcript boundaries; playback can finish between streamed fragments.
    private fun finalizeAssistantReply() {
        _state.update { state ->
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
        val attempt = attemptGeneration.get()
        _state.update { it.copy(speaking = false) }
        flushPendingNotifications()
        if (!ownsAttempt(attempt)) return
        finishReply()
    }

    // A playback gap between streamed fragments does not finish the reply.
    private fun finishReply() {
        if (!turnIdle || output.active || remoteTurnActive || pendingUserUtterance != null) return
        _state.update { it.copy(microphoneMode = it.microphoneMode.afterReply()) }
        maybeStartListening()
    }

    private fun reportAttemptError(
        attempt: Long,
        message: String,
    ) {
        if (attempt != attemptGeneration.get()) return
        setError(message)
    }

    private fun maybeStartListening() {
        if (!_state.value.connected || _state.value.muted) return
        if (_state.value.listening) return
        val attempt = attemptGeneration.get()
        val recognition = ++listeningGeneration

        fun currentRecognition() = ownsAttempt(attempt) && recognition == listeningGeneration && _state.value.listening
        _state.update { it.copy(listening = true) }
        speech.startListening(
            onResult = { text -> if (currentRecognition()) handleUserUtterance(attempt, text) },
            onPartial = { text ->
                if (currentRecognition()) {
                    if (text.isNotBlank()) {
                        userSpeechActive = true
                        if (!ignoreNextRecognizedUtterance) interruptReply()
                    }
                    if (!ignoreNextRecognizedUtterance && currentRecognition()) {
                        _state.update { it.withDeviceUserText(text, final = false) }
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
        if (attempt != attemptGeneration.get()) return
        userSpeechActive = false
        _state.update { it.copy(listening = false, transcript = it.transcript.withoutUserDraft()) }
        flushPendingNotifications()
        maybeStartListening()
    }

    private fun handleUserUtterance(
        attempt: Long,
        text: String,
    ) {
        if (attempt != attemptGeneration.get()) return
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
        _state.update {
            it
                .copy(
                    listening = false,
                    turnState = TurnState.Thinking,
                ).withDeviceUserText(text, final = true)
        }
        val currentEngine = engine
        if (currentEngine != null && currentEngine.engineType != VoiceLanguageModel.GATEWAY) {
            executeLocalTurn(attempt, text, currentEngine)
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
        _state.update { it.copy(speaking = false) }
    }

    private fun interruptReply() {
        val attempt = attemptGeneration.get()
        val remote = engine == null || engine?.engineType == VoiceLanguageModel.GATEWAY
        if (suppressReply && (!remote || !remoteTurnActive)) return
        val generating =
            if (remote) {
                remoteTurnActive || awaitingModelTurn || pendingGatewayTools.containsKey(attemptGeneration.get())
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
        _state.update { it.copy(turnState = TurnState.Idle, activeTool = null) }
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
        activeEngine: OnDeviceVoiceEngine,
        serviceUpdate: Boolean = false,
    ) {
        val turn = localTurnGeneration.incrementAndGet()
        val responseID =
            if (activeEngine.engineType == VoiceLanguageModel.LOCAL_LLM) UUID.randomUUID().toString() else null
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
                if (endIfConversationChanged(voiceConversation)) return@withLock
                awaitingModelTurn = true
                _state.update { it.copy(turnState = TurnState.Thinking) }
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
                                    _state.update {
                                        it.withUsageReport(
                                            SessionUsage(
                                                MessageKind.SessionUsage,
                                                sessionID = checkNotNull(responseID),
                                                provider = "LiteRT-LM",
                                                model = checkNotNull(activeEngine.modelName),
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
                        _state.update { it.copy(turnState = TurnState.Idle) }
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
        return coroutineScope {
            val invocation = currentCoroutineContext().job
            val cancellation = toolWork.invokeOnCompletion { invocation.cancel() }
            try {
                handleToolCallLocalOwned(msg, attempt, turn)
            } finally {
                cancellation.dispose()
            }
        }
    }

    private suspend fun handleToolCallLocalOwned(
        msg: ToolCall,
        attempt: Long,
        turn: Long,
    ): JsonElement {
        fun currentTurn() = ownsAttempt(attempt) && turn == localTurnGeneration.get()
        if (!currentTurn()) return errorJson("Turn was interrupted")
        if (endIfConversationChanged(voiceConversation)) return errorJson("Conversation authorization changed")
        val name = msg.name
        // Pin this call to its conversation before native/frontend dispatch can suspend.
        val sessionID = conversationID
        try {
            _state.update { it.withToolCall(name) }
            val serverResult =
                executeNativeVoiceTool(
                    name,
                    msg.args,
                    settingsRepository,
                    switchServer = ::switchServer,
                    onMute = ::muteNextUtterance,
                    onDisconnect = { disconnect("assistant hang_up tool") },
                )
            if (serverResult != null) {
                if (!currentTurn()) return errorJson("Turn was interrupted")
                _state.update { it.copy(activeTool = null) }
                return serverResult
            }
            val args = msg.args as? JsonObject ?: JsonObject(emptyMap())
            val conversation = voiceConversation
            if (conversation != null) {
                val result = conversation.execute(name, args, sessionID, languageTag) { currentTurn() }
                if (!currentTurn()) return errorJson("Turn was interrupted")
                _state.update { it.copy(activeTool = null).withUserContent(result?.userContent, result?.input) }
                return result?.structuredContent ?: errorJson("Unknown catalog tool")
            }
            val frontendResult =
                frontendTools.execute(name, args, sessionID) {
                    currentTurn()
                }
            if (frontendResult != null) {
                if (!currentTurn()) return errorJson("Turn was interrupted")
                _state.update { it.copy(activeTool = null) }
                return frontendResult
            }
            val client = mcpClient
            if (client == null) {
                _state.update { it.copy(activeTool = null) }
                return errorJson("No MCP client")
            }
            require(name !in frontendToolNames) { "Frontend voice tool is unavailable: $name" }
            val result = client.callTool(name, args, sessionID, locale = languageTag)
            if (!currentTurn()) return errorJson("Turn was interrupted")
            _state.update { it.copy(activeTool = null).withUserContent(result.userContent, result.input) }
            if (result.isError) {
                val errMsg = result.structuredContent["error"]?.jsonPrimitive?.content ?: "Tool error"
                Log.e(TAG, "Tool $name failed: $errMsg")
                appendToolDiagnostic(name, errMsg)
            }
            return result.structuredContent
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!currentTurn()) return errorJson("Turn was interrupted")
            if (endIfConversationChanged(voiceConversation)) return errorJson("Conversation authorization changed")
            _state.update { it.copy(activeTool = null) }
            val errMsg = e.message ?: "Unknown error"
            Log.e(TAG, "Tool $name threw: $errMsg", e)
            return errorJson(errMsg)
        }
    }

    private suspend fun handleToolCall(
        msg: ToolCall,
        attempt: Long,
        origin: WebSocket,
    ) {
        if (!ownsAttempt(attempt)) return
        coroutineScope {
            val invocation = currentCoroutineContext().job
            val cancellation = toolWork.invokeOnCompletion { invocation.cancel() }
            try {
                handleToolCallOwned(msg, attempt, origin)
            } finally {
                cancellation.dispose()
            }
        }
    }

    private suspend fun handleToolCallOwned(
        msg: ToolCall,
        attempt: Long,
        origin: WebSocket,
    ) {
        if (voiceConversation != null) awaitingModelTurn = true
        pendingGatewayTools[attempt] = (pendingGatewayTools[attempt] ?: 0) + 1
        try {
            dispatchToolCall(msg, attempt, origin)
        } finally {
            val pending = (pendingGatewayTools[attempt] ?: 1) - 1
            if (pending == 0) pendingGatewayTools.remove(attempt) else pendingGatewayTools[attempt] = pending
            if (voiceConversation != null && ownsAttempt(attempt)) flushAfterRemoteInterruption()
        }
    }

    private suspend fun dispatchToolCall(
        msg: ToolCall,
        attempt: Long,
        origin: WebSocket,
    ) {
        if (!ownsAttempt(attempt) || webSocket !== origin) return
        if (endIfConversationChanged(voiceConversation)) return
        val id = msg.id
        val name = msg.name
        // Pin this call to its conversation before native/frontend dispatch can suspend.
        val sessionID = conversationID
        try {
            _state.update { it.withToolCall(name) }
            val serverResult =
                executeNativeVoiceTool(
                    name,
                    msg.args,
                    settingsRepository,
                    switchServer = ::switchServer,
                    onMute = ::muteNextUtterance,
                    onDisconnect = { disconnect("assistant hang_up tool") },
                )
            if (serverResult != null) {
                if (!ownsAttempt(attempt) || webSocket !== origin) return
                _state.update { it.copy(activeTool = null) }
                sendToolResult(id, name, serverResult)
                return
            }
            val conversation = voiceConversation
            if (conversation != null) {
                val result =
                    conversation.execute(
                        name,
                        msg.args as? JsonObject ?: JsonObject(emptyMap()),
                        sessionID,
                        languageTag,
                    ) {
                        ownsAttempt(attempt) && webSocket === origin
                    }
                if (!ownsAttempt(attempt) || webSocket !== origin) return
                _state.update { it.copy(activeTool = null).withUserContent(result?.userContent, result?.input) }
                sendToolResult(id, name, result?.structuredContent ?: errorJson("Unknown catalog tool"))
                return
            }
            val frontendResult =
                frontendTools.execute(name, msg.args as? JsonObject ?: JsonObject(emptyMap()), sessionID) {
                    ownsAttempt(attempt) && webSocket === origin
                }
            if (frontendResult != null) {
                if (!ownsAttempt(attempt) || webSocket !== origin) return
                _state.update { it.copy(activeTool = null) }
                sendToolResult(id, name, frontendResult)
                return
            }
            val client = mcpClient
            if (client == null) {
                _state.update { it.copy(activeTool = null) }
                sendToolResult(id, name, errorJson("No MCP client"))
                return
            }
            val args = msg.args as? JsonObject ?: JsonObject(emptyMap())
            require(name !in frontendToolNames) { "Frontend voice tool is unavailable: $name" }
            val result = client.callTool(name, args, sessionID, locale = languageTag)
            if (!ownsAttempt(attempt) || webSocket !== origin) return
            _state.update { it.copy(activeTool = null).withUserContent(result.userContent, result.input) }
            if (result.isError) {
                val errMsg = result.structuredContent["error"]?.jsonPrimitive?.content ?: "Tool error"
                Log.e(TAG, "Tool $name failed: $errMsg")
                appendToolDiagnostic(name, errMsg)
            }
            sendToolResult(id, name, result.structuredContent)
        } catch (e: VoiceMcpAuthChangedException) {
            if (ownsAttempt(attempt) && webSocket === origin) {
                Log.i(TAG, "Service authentication changed before MCP tool call", e)
                endForConversationChange()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!ownsAttempt(attempt) || webSocket !== origin) return
            _state.update { it.copy(activeTool = null) }
            val errMsg = e.message ?: "Unknown error"
            Log.e(TAG, "Tool $name threw: $errMsg", e)
            sendToolResult(id, name, errorJson(errMsg))
        }
    }

    override fun disconnect(reason: String) {
        Log.i(TAG, "Voice ended: $reason")
        stopNetworkMonitoring()
        recoveryPolicy.reset()
        recoveryContext = ""
        pinnedVoice = null
        languageJob?.cancel()
        languageJob = null
        voiceConversation?.finish()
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
        voiceModeChime.disconnected { }
        callController.endLocal()
        foreground.stop()
        otherSetup = null
        // Preserve transcript so the user can review it after disconnecting. The failure stays
        // until the next attempt starts, whatever ends the session; its issue stays listed.
        issues.resolve(VoiceIssueKey.AUDIO_ROUTE, VoiceIssueKey.GATEWAY)
        _state.value =
            VoiceState(
                failure = _state.value.failure,
                usage = _state.value.usage,
                toolHistory = _state.value.toolHistory,
                transcript =
                    _state.value.transcript
                        .withoutUserDraft()
                        .map { it.copy(final = true) },
            ).withCallAudio(callController.audioState.value)
    }

    override fun setError(message: String) {
        stopNetworkMonitoring()
        issues.resolve(VoiceIssueKey.AUDIO_ROUTE, VoiceIssueKey.GATEWAY)
        issues.raise(VoiceIssueKey.CONNECTION, message)
        voiceConversation?.finish()
        thinkingEarcon.setThinking(false)
        invalidateAttempt()
        connectJob?.cancel()
        connectJob = null
        closeWebSocket()
        releaseEngine()
        speech.stopListening()
        suppressReply = true
        pendingNotifications.clear()
        callController.endLocal()
        foreground.stop()
        otherSetup = null
        Log.e(TAG, "setError: $message")
        _state.update {
            it.copy(
                connectStatus = null,
                connected = false,
                listening = false,
                speaking = false,
                turnState = TurnState.Idle,
                activeTool = null,
                failure = message,
                micLevel = 0f,
                transcript = it.transcript.withoutUserDraft(),
            )
        }
    }

    override fun setMicrophoneMode(mode: MicrophoneMode) {
        _state.update { it.copy(microphoneMode = mode) }
        applyMicrophoneMode()
    }

    private fun muteNextUtterance() {
        ignoreNextRecognizedUtterance = true
        setMicrophoneMode(MicrophoneMode.MUTE_ONCE)
    }

    private fun applyMicrophoneMode() {
        if (_state.value.muted) {
            speech.stopListening()
            _state.update { it.copy(listening = false, micLevel = 0f) }
        } else {
            maybeStartListening()
        }
    }

    override fun selectAudioDevice(deviceId: Int) {
        callController.selectAudioDevice(deviceId)
    }

    override fun clearTranscript() {
        _state.update { it.copy(transcript = emptyList(), userContent = null) }
    }

    override fun announce(text: String) {
        if (_state.value.failure != null) return
        if (!pendingNotifications.addAlert(text)) {
            setError("Too many pending service alerts. Reconnect voice.")
            return
        }
        flushPendingNotifications()
    }

    override fun contextChanged() {
        if (_state.value.failure != null) return
        pendingNotifications.markContextChanged()
        flushPendingNotifications()
    }

    override fun close() {
        disconnect("session closed")
        // close is terminal: no caller reconnects a closed session. A local turn this cancels still
        // drains its native inference (LocalLlmEngine.generateReply).
        scope.cancel()
        speech.close()
    }

    private fun flushPendingNotifications(allowResponse: Boolean = true) {
        if (userSpeechActive || output.active || awaitingModelTurn) return
        val attempt = attemptGeneration.get()
        if (endIfConversationChanged(voiceConversation)) return
        if (!_state.value.connected ||
            (voiceConversation != null && pendingGatewayTools.containsKey(attemptGeneration.get()))
        ) {
            return
        }
        voiceConversation?.takeModelRestart()?.let { handoff ->
            restartModelSession(attempt, handoff)
            return
        }
        val currentEngine = engine
        if (currentEngine != null && currentEngine.engineType != VoiceLanguageModel.GATEWAY) {
            // A local model takes context only with a turn, so quiet changes wait for the next one.
            if (pendingNotifications.announces()) {
                pendingNotifications.drain(announce = true)?.let {
                    executeLocalTurn(attempt, it.text, currentEngine, serviceUpdate = true)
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

    // Keyword engines have no shared conversation; a switch changes only the selected service.
    private suspend fun switchServer(
        id: String,
        handoff: String?,
    ) {
        beforeServerSwitch()
        val conversation = voiceConversation
        if (conversation != null) conversation.switchTo(id, handoff) else settingsRepository.switchService(id)
    }

    // A new model session declares the active server's tools; the call, transcript, and pending alerts
    // stay. The new session hears only [handoff].
    private fun restartModelSession(
        attempt: Long,
        handoff: String,
    ) {
        val conversation = checkNotNull(voiceConversation)
        val prepared = preparedLocalModel
        if (prepared == null) {
            Log.i(TAG, "Restarting the gateway session with the active server's tools")
            val queued = pendingUserUtterance
            recoveryContext = handoff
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
                            serviceContextText =
                                listOf(setup.serviceContextText, handoff)
                                    .filter { it.isNotEmpty() }
                                    .joinToString("\n\n"),
                            tools = setup.tools,
                            mcpClient = null,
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
            !pendingGatewayTools.containsKey(attemptGeneration.get())
        ) {
            awaitingModelTurn = false
        }
        flushPendingNotifications()
    }

    private fun setStatus(status: String) {
        Log.i(TAG, status)
        _state.update { it.copy(connectStatus = status, failure = null) }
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
        otherEngine?.close()
        otherEngine = null
    }

    private fun closeWebSocket() {
        val current = webSocket
        webSocket = null
        current?.close(1000, null)
    }

    private fun invalidateAttempt(): Long {
        val attempt = attemptGeneration.incrementAndGet()
        ignoreNextRecognizedUtterance = false
        toolWork.cancel()
        toolWork = SupervisorJob()
        pendingUserUtterance = null
        userSpeechActive = false
        output.stop()
        localTurnGeneration.incrementAndGet()
        return attempt
    }

    private fun ownsAttempt(attempt: Long): Boolean = attemptGeneration.get() == attempt && isAuthorityCurrent()
}
