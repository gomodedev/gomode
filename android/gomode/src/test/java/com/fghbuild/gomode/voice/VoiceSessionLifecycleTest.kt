// Tests voice startup failure attribution and rejection of callbacks from disconnected attempts.
package com.fghbuild.gomode.voice

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.RouteInfo
import android.net.Uri
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeakingVoiceOwner
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.english
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.ServerFailure
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.service.DefaultNetworkMonitor
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.testing.upgradeResponse
import com.fghbuild.gomode.ui.observeVoiceStartup
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellRegistry
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.completeFrontendPreparation
import com.fghbuild.voicegateway.sdk.v3.MessageKind
import com.fghbuild.voicegateway.sdk.v3.ToolCall
import com.fghbuild.voicegateway.sdk.v3.UserMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import org.webrtc.MediaConstraints
import org.webrtc.NativePeerConnectionFactory
import org.webrtc.PeerConnection
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class VoiceSessionLifecycleTest {
    private val cleanup = mutableListOf<() -> Unit>()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        cleanup.asReversed().forEach { it() }
        // Stops the chimes this test's sessions played, releasing their tracks.
        (RuntimeEnvironment.getApplication() as GoModeApplication).voiceChimes.close()
        Dispatchers.resetMain()
    }

    @Test
    fun failureStaysListedAfterDisconnectUntilDismissed() =
        runTest {
            val issues = VoiceIssues()
            val session = createCloudSession(settingsRepository(), issues = issues)
            try {
                session.setError(userText(R.string.voice_connection_failed))
                session.disconnect("test")
                assertEquals(userText(R.string.voice_connection_failed), session.state.value.failure)
                assertEquals(
                    userText(R.string.voice_connection_failed),
                    issues.state.value.message(VoiceIssueKey.CONNECTION),
                )
                issues.resolve(VoiceIssueKey.CONNECTION)
                assertEquals(emptyList<VoiceIssue>(), issues.state.value.entries)
            } finally {
                session.close()
            }
        }

    // A shell session resolves its own route and gateway keys when it starts and ends, never a voice call's.
    @Test
    fun aShellSessionThatStartsOrEndsKeepsACallsRouteProblem() =
        runTest {
            val shell = VoiceIssues()
            val call = VoiceIssues()
            val forwarding =
                CoroutineScope(
                    Dispatchers.Unconfined,
                ).launch { forwardCallIssues(MutableStateFlow(call), shell) }
            try {
                call.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
                val session = createCloudSession(settingsRepository(), issues = shell)
                session.disconnect("test")
                session.close()
                assertEquals(
                    userText(R.string.voice_audio_switch_failed),
                    shell.state.value.message(VoiceIssueKey.CALL_AUDIO_ROUTE),
                )
                call.resolve(VoiceIssueKey.AUDIO_ROUTE)
                assertNull(shell.state.value.message(VoiceIssueKey.CALL_AUDIO_ROUTE))
            } finally {
                forwarding.cancel()
            }
        }

    @Test
    fun offlineRecoveryReleasesTransportWithoutSpendingRetriesAndHangupCancelsIt() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val context = RuntimeEnvironment.getApplication()
            val session = createCloudSession(settingsRepository())
            val peer = RecordingPeerConnection()
            attachWaitingPeer(session, peer)
            VoiceSession::class.java.getDeclaredMethod("startNetworkMonitoring").apply {
                isAccessible = true
                invoke(session)
            }
            runCurrent()
            val observer = peerObserver(session, provider = false)
            val connectivity = shadowOf(context.getSystemService(ConnectivityManager::class.java))
            val callback = connectivity.networkCallbacks.single()
            val wifi = ShadowNetwork.newInstance(41)
            callback.onBlockedStatusChanged(wifi, false)
            callback.onLost(wifi)
            observer.onIceConnectionChange(PeerConnection.IceConnectionState.CONNECTED)
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            val policy =
                VoiceSession::class.java.getDeclaredField("recoveryPolicy").run {
                    isAccessible = true
                    get(session) as VoiceRecoveryPolicy
                }
            // No replacement attempt has spent backoff.
            assertEquals(VoiceRecoveryPolicy().retryDelayMs(), policy.retryDelayMs())
            assertTrue(peer.closed)
            assertTrue(peer.disposed)
            assertNull(session.state.value.failure)
            assertEquals(
                VoiceConnectStatus(userText(R.string.voice_status_waiting_for_network)),
                session.state.value.connectStatus,
            )
            session.disconnect("test")
            callback.onBlockedStatusChanged(ShadowNetwork.newInstance(42), false)
            runCurrent()
            // No replacement attempt has spent backoff.
            assertEquals(VoiceRecoveryPolicy().retryDelayMs(), policy.retryDelayMs())
            assertNull(session.state.value.connectStatus)
            assertTrue(connectivity.networkCallbacks.isEmpty())
            session.close()
        }

    // Media can connect after the recorder failed to start, and WebRTC may start the recorder on a second try. Only a
    // recorder that stays stopped leaves the call deaf.
    @Test
    fun aFailedRecorderStartsOverUnlessWebRtcStartsItAgain() {
        for (restarted in listOf(false, true)) recorderFailure(restarted)
    }

    private fun recorderFailure(restarted: Boolean) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val session = createCloudSession(settingsRepository())
            val peer = RecordingPeerConnection()
            attachWaitingPeer(session, peer)
            attachUndialedChannel(session)
            // The route is known before the call starts, so its arrival does not count as a network change.
            val monitor =
                VoiceSession::class.java.getDeclaredField("networkMonitor").run {
                    isAccessible = true
                    get(session) as DefaultNetworkMonitor
                }
            monitor.start()
            shadowOf(RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java))
                .networkCallbacks
                .single()
                .onBlockedStatusChanged(ShadowNetwork.newInstance(41), false)
            val observer = peerObserver(session, provider = false)
            val recorder =
                VoiceSession::class.java.getDeclaredField("recorderRecovery").run {
                    isAccessible = true
                    get(session)
                }
            (recorder as JavaAudioDeviceModule.AudioRecordErrorCallback)
                .onWebRtcAudioRecordInitError("AudioRecord.getMinBufferSize failed: -2")
            if (restarted) (recorder as JavaAudioDeviceModule.AudioRecordStateCallback).onWebRtcAudioRecordStart()
            runCurrent()
            observer.onIceConnectionChange(PeerConnection.IceConnectionState.CONNECTED)
            runCurrent()
            assertFalse(peer.closed)
            advanceTimeBy(VoiceRecoveryPolicy().retryDelayMs() + 1)
            runCurrent()
            assertEquals("restarted=$restarted", !restarted, peer.closed)
            session.disconnect("test")
            session.close()
        }

    // A ready session's gateway peer waits for the gateway's next plan; the gateway does not see a provider peer's
    // connection, so its failure starts a new session at once.
    @Test
    fun aFailedProviderPeerStartsOverAtOnce() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            for (provider in listOf(false, true)) {
                val session = createCloudSession(settingsRepository())
                attachWaitingPeer(session, RecordingPeerConnection())
                ConversationVoiceSession::class.java.getDeclaredField("voiceState").apply {
                    isAccessible = true
                    @Suppress("UNCHECKED_CAST") // Keep the controller's exposed state flow.
                    val state = get(session) as MutableStateFlow<VoiceState>
                    state.value = VoiceState(connected = true)
                }
                val observer = peerObserver(session, provider)
                observer.onIceConnectionChange(PeerConnection.IceConnectionState.FAILED)
                runCurrent()
                assertEquals(
                    "provider=$provider",
                    if (provider) VoiceConnectStatus(userText(R.string.state_reconnecting_progress)) else null,
                    session.state.value.connectStatus,
                )
                session.disconnect("test")
                session.close()
            }
        }

    @Test
    fun recoveryPolicyBacksOffUntilTheTimeBudgetElapses() {
        val policy = VoiceRecoveryPolicy()

        // A disconnected grace that heals before a replacement starts is not a loss.
        assertTrue(policy.schedule())
        policy.cancelPending()
        assertFalse(policy.beginScheduledRecovery())
        assertFalse(policy.recovering)

        val delays =
            List(5) {
                assertTrue(policy.schedule())
                assertTrue(policy.beginScheduledRecovery())
                policy.retryDelayMs()
            }
        assertEquals(listOf(1_500L, 2_250L, 3_375L, 5_062L, 7_593L), delays)
        repeat(5) {
            assertTrue(policy.schedule())
            assertTrue(policy.beginScheduledRecovery())
        }
        assertEquals(30_000L, policy.retryDelayMs())
        policy.cancelPending()
        assertTrue("a started replacement keeps the original loss time", policy.recovering)

        ShadowSystemClock.advanceBy(Duration.ofMillis(RECOVERY_BUDGET_MS - 1))
        assertTrue(policy.schedule())
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        assertFalse(policy.schedule())

        policy.reset()
        assertFalse(policy.recovering)
        assertEquals(1_000L, policy.retryDelayMs())
        assertTrue(policy.schedule())
    }

    @Test
    fun recoveryPolicyResetsOnlyAfterTheReplacementStaysReady() {
        val policy = VoiceRecoveryPolicy()
        assertTrue(policy.schedule())
        assertTrue(policy.beginScheduledRecovery())

        // A replacement that drops soon after it is ready keeps the loss time and backoff.
        policy.ready()
        ShadowSystemClock.advanceBy(Duration.ofMillis(RECOVERY_STABLE_MS - 1))
        assertTrue(policy.schedule())
        assertEquals(1_500L, policy.retryDelayMs())
        ShadowSystemClock.advanceBy(Duration.ofMillis(RECOVERY_BUDGET_MS - RECOVERY_STABLE_MS + 1))
        assertFalse(policy.schedule())

        // A replacement that stays ready ends the recovery.
        policy.ready()
        ShadowSystemClock.advanceBy(Duration.ofMillis(RECOVERY_STABLE_MS))
        assertTrue(policy.schedule())
        assertEquals(1_000L, policy.retryDelayMs())
    }

    @Test
    fun recoveryPolicyRestartsWhenTheNetworkReturns() {
        val policy = VoiceRecoveryPolicy()
        assertTrue(policy.schedule())
        assertTrue(policy.beginScheduledRecovery())
        ShadowSystemClock.advanceBy(Duration.ofMillis(RECOVERY_BUDGET_MS))
        policy.networkReturned()
        assertEquals(1_000L, policy.retryDelayMs())
        assertTrue(policy.schedule())
    }

    @Test
    fun toolResultDeliveryFailureStopsTheAttemptWithoutRepeatingTheAction() =
        runTest {
            for (failure in listOf("closed", "rejected")) {
                val settings = settingsRepository()
                val first = settings.addService("First", "https://first.example")
                val second = settings.addService("Second", "https://second.example")
                settings.settings.first { it.activeServiceId == second }
                val session = createCloudSession(settings)
                val channel = RecordingControl()
                attachAuthorizedChannel(session, channel)
                ConversationVoiceSession::class.java.getDeclaredField("voiceState").apply {
                    isAccessible = true
                    @Suppress("UNCHECKED_CAST") // Preserve the controller's exposed state flow.
                    val state = get(session) as MutableStateFlow<VoiceState>
                    state.value = VoiceState(connected = true)
                }
                when (failure) {
                    "closed" -> channel.close()
                    "rejected" -> channel.accepted = false
                }
                try {
                    invokeHandleServerMessage(
                        session,
                        """{"kind":"session.usage","sessionID":"one","provider":"test","model":"model","totals":{"inputTokens":123}}""",
                        channel,
                    )
                    invokeHandleServerMessage(session, """{"kind":"turn.status","state":"thinking"}""", channel)
                    val outcome =
                        runCatching {
                            invokeHandleServerMessage(
                                session,
                                """{"kind":"tool.call","id":"switch","name":"switch_server","args":{"server_id":"$first"}}""",
                                channel,
                            )
                        }
                    assertTrue(outcome.exceptionOrNull() is CancellationException)
                    assertEquals(first, settings.settings.first { it.activeServiceId == first }.activeServiceId)
                    assertEquals(VOICE_TOOL_RESULT_DELIVERY_ERROR, session.state.value.failure)
                    assertFalse(session.state.value.connected)
                    assertEquals(
                        123L,
                        session.state.value.usage
                            ?.totals
                            ?.inputTokens,
                    )
                    assertNull(session.state.value.activeTool)
                    assertEquals(com.fghbuild.voicegateway.sdk.v3.TurnState.Idle, session.state.value.turnState)
                    assertEquals(if (failure == "closed") 0 else 1, channel.sendAttempts)
                    assertTrue(channel.sent.isEmpty())
                    assertFalse(ShadowLog.getLogsForTag("GoModeVoiceSession").any { it.msg.contains("private result") })
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun rejectedContextDeliveryUsesTheExistingErrorState() =
        runTest {
            val settings = settingsRepository()
            val id = settings.addService("Home", "https://home.example")
            settings.settings.first { it.activeServiceId == id }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            attachAuthorizedChannel(session, channel)
            ConversationVoiceSession::class.java.getDeclaredField("voiceState").apply {
                isAccessible = true
                @Suppress("UNCHECKED_CAST") // Preserve the controller's exposed state flow.
                val state = get(session) as MutableStateFlow<VoiceState>
                state.value = VoiceState(connected = true)
            }
            channel.accepted = false
            try {
                session.announce("Private alert")
                assertEquals(VOICE_MESSAGE_DELIVERY_ERROR, session.state.value.failure)
                assertFalse(session.state.value.connected)
                session.announce("Late alert")
                assertEquals(1, channel.sendAttempts)
                assertEquals(VOICE_MESSAGE_DELIVERY_ERROR, session.state.value.failure)
            } finally {
                session.close()
            }
        }

    @Test
    fun disconnectCancelsPendingToolWorkBeforeItCanCommitToAnotherCall() =
        runTest {
            val store = MemoryPreferences()
            val settings = settingsRepository(store)
            val first = settings.addService("First", "https://first.example")
            val second = settings.addService("Second", "https://second.example")
            settings.settings.first { it.activeServiceId == second }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            attachAuthorizedChannel(session, channel)
            val entered = CompletableDeferred<Unit>()
            var canceled = false
            store.beforeWrite = {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    canceled = true
                }
            }
            val pending =
                async {
                    invokeHandleToolCall(
                        session,
                        ToolCall(
                            MessageKind.ToolCall,
                            "pending",
                            "switch_server",
                            Json.parseToJsonElement("""{"server_id":"$first"}"""),
                        ),
                        channel,
                    )
                }
            entered.await()
            session.disconnect("test")
            runCurrent()
            val generation =
                ConversationVoiceSession::class.java
                    .getDeclaredField("attemptGeneration")
                    .apply { isAccessible = true }
                    .get(session) as java.util.concurrent.atomic.AtomicLong
            assertEquals(1L, generation.get())
            assertTrue(pending.isCancelled)
            assertTrue(canceled)
            assertEquals(second, settings.settings.value.activeServiceId)
            assertTrue(channel.sent.isEmpty())
            store.beforeWrite = {}
            session.close()
        }

    @Test
    fun iceDeadlineRecordsNonterminalTimeoutBeforeRethrowingWithoutChangingControllerState() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            for (completeDescription in listOf(false, true)) {
                ShadowLog.clear()
                val timing = VoiceStartupTiming(VoiceStartupSource.MANUAL)
                timing.enter(VoiceStartupStage.TRANSPORT)
                val session = createCloudSession(settingsRepository())
                val peer = RecordingPeerConnection(completeDescription)
                attachWaitingPeer(session, peer)
                try {
                    var continuedToOffer = false
                    val outcome =
                        backgroundScope.async {
                            runCatching {
                                invokeIceWait(
                                    session,
                                    peer,
                                    timing,
                                )
                                continuedToOffer = true
                            }.exceptionOrNull()
                        }
                    runCurrent()
                    @Suppress("UNCHECKED_CAST") // Capture the pending candidate before the timeout clears it.
                    val candidate =
                        VoiceSession::class.java.getDeclaredField("usableICECandidateWaiter").run {
                            isAccessible = true
                            get(session) as CompletableDeferred<Unit>
                        }
                    advanceTimeBy(9_999)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(9_999))
                    runCurrent()
                    assertFalse(outcome.isCompleted)
                    advanceTimeBy(1)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(1))
                    runCurrent()
                    assertTrue(outcome.await() is TimeoutCancellationException)
                    peer.completeDescriptionLate()
                    candidate.complete(Unit)
                    runCurrent()
                    assertFalse("Late ICE completion must not resume offer signaling", continuedToOffer)
                    assertFalse(session.state.value.connected)
                    assertNull(session.state.value.failure)
                    assertEquals(
                        VoiceConnectStatus(userText(R.string.voice_status_connecting)),
                        session.state.value.connectStatus,
                    )
                    val records =
                        ShadowLog
                            .getLogsForTag(
                                "GoModeVoiceStartup",
                            ).map { it.msg }
                    assertFalse(records.any { it.contains("event=finished") })
                    assertEquals(1, records.count { it.contains("event=stage_timeout stage=TRANSPORT") })
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun undecodableMessageFailsTheSessionWithoutQuotingItsCredentials() =
        runTest {
            val syntaxError = """{"kind":"peer.plan","iceServers":[{"credential":"secret"}],}"""
            val typeError = """{"kind":"peer.plan","id":"p","remote":[],"iceServers":[{"credential":"secret"}]}"""
            for (message in listOf(syntaxError, typeError)) {
                val settings = settingsRepository()
                val service = settings.addService("Service", "https://service.example")
                settings.settings.first { it.activeServiceId == service }
                val session = createCloudSession(settings)
                val channel = RecordingControl()
                attachAuthorizedChannel(session, channel)
                try {
                    invokeHandleServerMessage(session, message, channel)
                    assertEquals(
                        voiceConnectionFailed(ErrorDescription(ErrorCause.INVALID_RESPONSE)),
                        session.state.value.failure,
                    )
                    assertFalse(ShadowLog.getLogs().any { "secret" in it.msg.orEmpty() })
                } finally {
                    session.close()
                }
            }
        }

    // peer.answer applies to the current plan's peer connection only; one it cannot apply ends the session.
    @Test
    fun peerAnswerAppliesToTheCurrentPlanOnly() =
        runTest {
            for (remoteFailure in listOf(null, "bad answer")) {
                val settings = settingsRepository()
                val service = settings.addService("Service", "https://service.example")
                settings.settings.first { it.activeServiceId == service }
                val session = createCloudSession(settings)
                val channel = RecordingControl()
                val peer = RecordingPeerConnection().also { it.remoteFailure = remoteFailure }
                attachAuthorizedChannel(session, channel)
                attachWaitingPeer(session, peer)
                try {
                    invokeHandleServerMessage(
                        session,
                        """{"kind":"peer.answer","planID":"old","sdp":"stale"}""",
                        channel,
                    )
                    assertEquals(emptyList<String>(), peer.remoteDescriptions)
                    invokeHandleServerMessage(
                        session,
                        """{"kind":"peer.answer","planID":"plan","sdp":"answer"}""",
                        channel,
                    )
                    assertEquals(listOf("ANSWER:answer"), peer.remoteDescriptions)
                    assertEquals(
                        remoteFailure?.let {
                            voiceConnectionFailed(
                                ErrorDescription(
                                    ErrorCause.UNEXPECTED,
                                    "IllegalStateException: Set remote answer failed: $it",
                                ),
                            )
                        },
                        session.state.value.failure,
                    )
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun canceledIceWorkRetainsCancellationInsteadOfBeingClassifiedAsTimeout() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val timing = VoiceStartupTiming(VoiceStartupSource.MANUAL)
            val session = createCloudSession(settingsRepository())
            val peer = RecordingPeerConnection()
            attachWaitingPeer(session, peer)
            try {
                val pending = backgroundScope.async { invokeIceWait(session, peer, timing) }
                runCurrent()
                pending.cancel()
                runCurrent()
                timing.finish(VoiceStartupOutcome.CANCELED)
                advanceTimeBy(10_000)
                runCurrent()
                val terminal =
                    ShadowLog
                        .getLogsForTag(
                            "GoModeVoiceStartup",
                        ).filter { it.msg.contains("event=finished") }
                assertEquals(1, terminal.size)
                assertTrue(terminal.toString(), terminal.single().msg.contains("outcome=CANCELED"))
                assertNull(session.state.value.failure)
            } finally {
                session.close()
            }
        }

    @Test
    fun setupTimeoutSealsTheActualFailureCauseForCallAndManualObservers() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            for (source in listOf(VoiceStartupSource.DIAL, VoiceStartupSource.MANUAL)) {
                ShadowLog.clear()
                val timing = VoiceStartupTiming(source)
                if (source == VoiceStartupSource.DIAL) timing.startDeadline(60_000)
                timing.enter(VoiceStartupStage.TRANSPORT)
                val session =
                    createCloudSession(
                        settingsRepository(),
                        startupTiming = { timing },
                    )
                val peer = RecordingPeerConnection()
                VoiceSession::class.java.getDeclaredField("peerConnection").apply {
                    isAccessible = true
                    set(session, peer)
                }
                ConversationVoiceSession::class.java.getDeclaredField("voiceState").apply {
                    isAccessible = true
                    @Suppress("UNCHECKED_CAST") // Keep the flow exposed by the controller's read-only state.
                    val current = get(session) as MutableStateFlow<VoiceState>
                    current.value =
                        VoiceState(connectStatus = VoiceConnectStatus(userText(R.string.voice_status_connecting)))
                }
                try {
                    val timeout =
                        VoiceSession::class.java
                            .getDeclaredMethod(
                                "startSetupTimeout",
                                ControlChannel::class.java,
                                VoiceStartupTiming::class.java,
                            ).apply { isAccessible = true }
                    val control = RecordingControl()
                    VoiceSession::class.java.getDeclaredField("channel").apply {
                        isAccessible = true
                        set(session, control.channel)
                    }
                    timeout.invoke(session, control.channel, timing)
                    observeVoiceStartup(backgroundScope, session, timing)
                    runCurrent()
                    advanceTimeBy(14_999)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(14_999))
                    runCurrent()
                    assertNull(session.state.value.failure)
                    advanceTimeBy(1)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(1))
                    runCurrent()
                    assertEquals(userText(R.string.voice_connection_timed_out), session.state.value.failure)
                    assertTrue(peer.closed && peer.disposed)
                    val terminal =
                        ShadowLog
                            .getLogsForTag(
                                "GoModeVoiceStartup",
                            ).filter { it.msg.contains("event=finished") }
                    assertEquals(1, terminal.size)
                    assertTrue(terminal.toString(), terminal.single().msg.contains("outcome=TIMED_OUT stage=TRANSPORT"))
                    timing.finish(VoiceStartupOutcome.CONNECTED)
                    assertEquals(
                        1,
                        ShadowLog.getLogsForTag("GoModeVoiceStartup").count { it.msg.contains("event=finished") },
                    )
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun changedOrUnavailableVoiceDuringDiscoveryStopsSetupBeforeMCP() =
        runTest {
            listOf("choice", "speaking voice", "recovery catalog").forEach { change ->
                val discoveryStarted = CountDownLatch(1)
                val releaseDiscovery = CountDownLatch(1)
                val server = MockWebServer()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/.well-known/gomode.json" -> {
                                    MockResponse().setBody(
                                        """
                                        {"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,
                                        "toolGroups":[{"name":"fixture","endpoint":"/mcp","protocolVersion":"2026-07-28",
                                        "authRequired":false}],"voiceGateway":{"required":false,"url":"/"}}}
                                        """.trimIndent(),
                                    )
                                }

                                "/api/voicegateway/v3/voice/choices" -> {
                                    discoveryStarted.countDown()
                                    releaseDiscovery.await(5, TimeUnit.SECONDS)
                                    MockResponse().setBody(
                                        """
                                        {"choices":[{"id":"live","label":"Gemini Live","transports":["webrtc"]}],
                                        "defaults":[{"transport":"webrtc","id":"live"}]}
                                        """.trimIndent(),
                                    )
                                }

                                else -> {
                                    MockResponse().setResponseCode(500)
                                }
                            }
                    }
                server.start()
                try {
                    val base = server.url("/").toString().trimEnd('/')
                    val repository = settingsRepository()
                    repository.addService("Fixture", base)
                    repository.settings.first { it.activeServiceURL == base }
                    val attempt =
                        async(Dispatchers.IO) {
                            runCatching {
                                prepareVoiceSetup(
                                    repository,
                                    ServiceSettingsClient(),
                                    { null },
                                    pinnedVoice =
                                        if (change == "recovery catalog") {
                                            GatewayVoiceSelection(
                                                base,
                                                "live",
                                                "Orus",
                                                SpeechStageLocation.GATEWAY,
                                                SpeechStageLocation.GATEWAY,
                                                recognitionModelID = null,
                                                synthesisModelID = null,
                                            )
                                        } else {
                                            null
                                        },
                                )
                            }
                        }
                    assertTrue(discoveryStarted.await(5, TimeUnit.SECONDS))
                    when (change) {
                        "speaking voice" -> {
                            repository.updateSpeakingVoice(base, SpeakingVoiceOwner.Choice("live"), "Kore") { it }
                            repository.settings.first { it.speakingVoices[base]?.get("live") == "Kore" }
                        }

                        "choice" -> {
                            repository.updateVoiceChoice(base, "remote") {
                                it.copy(
                                    preference =
                                        it.preference.copy(
                                            mode = VoiceSetupMode.SEPARATE_STAGES,
                                            recognition = SpeechStageLocation.DEVICE,
                                            speech = SpeechOutput.DEVICE,
                                        ),
                                )
                            }
                            repository.settings.first {
                                it.gatewayVoiceSetups[base]?.separateStagesChoiceID == "remote"
                            }
                        }
                    }
                    releaseDiscovery.countDown()
                    assertTrue(attempt.await().exceptionOrNull() is VoiceSetupException)
                    assertEquals("/.well-known/gomode.json", server.takeRequest(5, TimeUnit.SECONDS)?.path)
                    assertEquals("/api/voicegateway/v3/voice/choices", server.takeRequest(5, TimeUnit.SECONDS)?.path)
                    // The attempt has returned, so any request it made has reached the server.
                    assertEquals(2, server.requestCount)
                } finally {
                    releaseDiscovery.countDown()
                    server.shutdown()
                }
            }
        }

    @Test
    fun serviceToolsCannotTakeNativeVoiceToolNames() =
        runTest {
            val server = MockWebServer()
            var hostTool = "host_tool"
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.path == "/.well-known/gomode.json") {
                            return MockResponse().setBody(
                                """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,
                            "toolGroups":[{"name":"fixture","endpoint":"/mcp","protocolVersion":"2026-07-28",
                            "authRequired":false}],"voiceGateway":{"required":false,"url":"/"}}}""",
                            )
                        }
                        val rpc = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val result =
                            when (rpc.getValue("method").toString()) {
                                "\"server/discover\"" -> {
                                    """{"supportedVersions":["2026-07-28"],"capabilities":{"tools":{}},
                            "serverInfo":{"name":"fixture","version":"1"}}"""
                                }

                                "\"tools/list\"" -> {
                                    """{"tools":[{"name":"$hostTool","inputSchema":{"type":"object"}}]}"""
                                }

                                "\"resources/list\"" -> {
                                    """{"resources":[]}"""
                                }

                                else -> {
                                    error("Unexpected method: $rpc")
                                }
                            }
                        val fields = result.trim().removeSurrounding("{", "}")
                        return MockResponse().setBody(
                            """{"jsonrpc":"2.0","id":${rpc.getValue("id")},"result":{
                        "resultType":"complete","ttlMs":0,"cacheScope":"private",$fields}}""",
                        )
                    }
                }
            server.start()
            try {
                val url = server.url("/").toString()
                val settings = ServiceSettingsClient().fetch(url)
                val mcp = prepareServiceMcp(url, settings, { null }, { null })
                assertEquals(listOf("host_tool"), mcp.tools.map { it.name })
                val reserved = listOf("dismiss_notification", "hang_up", "mute", "read_notifications", "switch_server")
                for (name in reserved) {
                    hostTool = name
                    val error =
                        runCatching { prepareServiceMcp(url, settings, { null }, { null }) }.exceptionOrNull()
                    assertTrue(error is IllegalArgumentException)
                    assertTrue(error?.message.orEmpty().contains("reserved native voice tool"))
                }
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun linkPropertiesSummaryReportsFamiliesAndDefaultRoutesWithoutRawIps() {
        fun linkProperties(
            iface: String,
            cidrs: List<String>,
            routes: List<Triple<String, Int, String?>>,
        ): LinkProperties =
            LinkProperties().apply {
                interfaceName = iface
                cidrs.forEach { cidr ->
                    val address =
                        ReflectionHelpers.callConstructor(
                            LinkAddress::class.java,
                            ClassParameter.from(String::class.java, cidr),
                        )
                    ReflectionHelpers.callInstanceMethod<Boolean>(
                        this,
                        "addLinkAddress",
                        ClassParameter.from(LinkAddress::class.java, address),
                    )
                }
                routes.forEach { (dest, prefix, gateway) ->
                    val route =
                        ReflectionHelpers.callConstructor(
                            RouteInfo::class.java,
                            ClassParameter.from(IpPrefix::class.java, IpPrefix(InetAddress.getByName(dest), prefix)),
                            ClassParameter.from(InetAddress::class.java, gateway?.let(InetAddress::getByName)),
                            ClassParameter.from(String::class.java, iface),
                        )
                    addRoute(route)
                }
            }

        assertEquals("linkProperties=null", formatLinkPropertiesSummary(null))
        assertEquals(
            "iface=wlan0 ipv4Addrs=0 ipv6Addrs=0 defaultV4=false defaultV6=false",
            formatLinkPropertiesSummary(linkProperties("wlan0", emptyList(), emptyList())),
        )
        val ipv4Only =
            formatLinkPropertiesSummary(
                linkProperties(
                    iface = "wlan0",
                    cidrs = listOf("10.0.2.16/24"),
                    routes = listOf(Triple("0.0.0.0", 0, "10.0.2.2")),
                ),
            )
        assertEquals(
            "iface=wlan0 ipv4Addrs=1 ipv6Addrs=0 defaultV4=true defaultV6=false",
            ipv4Only,
        )
        assertFalse(ipv4Only.contains("10.0.2.16"))
        assertFalse(ipv4Only.contains("10.0.2.2"))
        // Includes a non-default IPv4 subnet route (10.0.2.0/24) to confirm only default routes count.
        val ipv6OnlyDefault =
            formatLinkPropertiesSummary(
                linkProperties(
                    iface = "wlan0",
                    cidrs = listOf("10.0.2.16/24", "fe80::1/64"),
                    routes = listOf(Triple("10.0.2.0", 24, null), Triple("::", 0, "fe80::2")),
                ),
            )
        assertEquals(
            "iface=wlan0 ipv4Addrs=1 ipv6Addrs=1 defaultV4=false defaultV6=true",
            ipv6OnlyDefault,
        )
        assertFalse(ipv6OnlyDefault.contains("10.0.2.16"))
        assertFalse(ipv6OnlyDefault.contains("fe80"))
        val dualStack =
            formatLinkPropertiesSummary(
                linkProperties(
                    iface = "rmnet0",
                    cidrs = listOf("192.0.2.10/24", "2001:db8::1/64"),
                    routes = listOf(Triple("0.0.0.0", 0, "192.0.2.1"), Triple("::", 0, "2001:db8::2")),
                ),
            )
        assertEquals(
            "iface=rmnet0 ipv4Addrs=1 ipv6Addrs=1 defaultV4=true defaultV6=true",
            dualStack,
        )
        assertFalse(dualStack.contains("192.0.2"))
        assertFalse(dualStack.contains("2001:db8"))
    }

    @Test
    fun selectingAnUnavailableAudioDeviceReportsFailure() =
        runTest {
            val settings = settingsRepository()
            val issues = VoiceIssues()
            val session = createCloudSession(settings, issues = issues)
            session.selectAudioDevice(Int.MAX_VALUE)
            assertTrue(
                issues.state.value
                    .message(VoiceIssueKey.AUDIO_ROUTE)
                    .english()
                    .contains("Audio device gone"),
            )
            assertTrue(session.state.value.selectedDeviceId != Int.MAX_VALUE)
            session.close()
        }

    @Test
    fun disconnectStopsPendingServiceDiscoveryBeforeMCP() =
        runTest {
            val server = MockWebServer()
            val discoveryStarted = CountDownLatch(1)
            val releaseDiscovery = CountDownLatch(1)
            server.dispatcher = delayedSettings(discoveryStarted, releaseDiscovery)
            server.start()
            try {
                val settings = settingsRepository()
                settings.addService(label = "old", url = server.url("/").toString())
                settings.settings.first { it.activeServiceURL.isNotBlank() }
                val session = createCloudSession(settings)

                session.connect()
                assertEquals(true, discoveryStarted.await(5, TimeUnit.SECONDS))
                assertEquals(
                    VoiceService::class.java.name,
                    shadowOf(RuntimeEnvironment.getApplication())
                        .nextStartedService.component
                        ?.className,
                )
                session.disconnect("test")
                releaseDiscovery.countDown()

                assertEquals("/.well-known/gomode.json", server.takeRequest(5, TimeUnit.SECONDS)?.path)
                assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS))
                assertNull(session.state.value.failure)
            } finally {
                releaseDiscovery.countDown()
                server.shutdown()
            }
        }

    @Test
    fun idleSessionLeavesAConversationAnotherOwnerBegan() =
        runTest {
            val settings = settingsRepository()
            settings.addService(label = "Work", url = "https://work.example")
            settings.settings.first { it.activeServiceURL.isNotBlank() }
            val session = createCloudSession(settings, beginConversation = true)
            val conversation =
                ConversationVoiceSession::class.java.getDeclaredField("conversation").run {
                    isAccessible = true
                    get(session) as VoiceConversation
                }
            try {
                assertTrue(conversation.isCurrent())
                session.announce("Build is waiting")
                session.contextChanged()
                session.disconnect("test")
                assertNull(session.state.value.failure)
                assertTrue("an idle session must not finish another owner's conversation", conversation.isCurrent())
                assertFalse(session.conversationChanged())
            } finally {
                session.close()
            }
        }

    @Test
    fun recoveryKeepsAdvertisedCallerNameDuringDiscovery() =
        runTest {
            val server = MockWebServer()
            val discoveryStarted = CountDownLatch(1)
            val releaseDiscovery = CountDownLatch(1)
            server.dispatcher = delayedSettings(discoveryStarted, releaseDiscovery)
            server.start()
            val application = RuntimeEnvironment.getApplication()
            val settings = settingsRepository()
            settings.addService(label = "Work", url = server.url("/").toString())
            settings.settings.first { it.activeServiceURL.isNotBlank() }
            val session = createCloudSession(settings, beginConversation = true)
            val call = VoiceForegroundLease(application)
            try {
                // The connected call has already published the discovered name.
                call.start(VoiceCaller("Example Server", "")) { error("Call refused") }
                val started = shadowOf(application).nextStartedService
                assertNotNull(started)
                Robolectric
                    .buildService(VoiceService::class.java)
                    .create()
                    .get()
                    .onStartCommand(started, 0, 1)

                session.connect(preserveTranscript = true)
                assertTrue(discoveryStarted.await(5, TimeUnit.SECONDS))
                assertNull(
                    "Recovery must not replace caller metadata with Work",
                    shadowOf(application).nextStartedService,
                )
            } finally {
                session.close()
                call.stop()
                releaseDiscovery.countDown()
                server.shutdown()
            }
        }

    // Recovery retries a gateway answer that may clear by itself and ends the call on one that will not, with the
    // gateway's code, message, and request ID for Details.
    @Test
    fun recoveryRetriesATransientGatewayStatusAndEndsOnAFinalOne() =
        runTest {
            for (status in listOf(503, 401)) {
                val server = MockWebServer()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/.well-known/gomode.json" -> {
                                    MockResponse().setBody(SETTINGS_JSON)
                                }

                                "/voice/api/voicegateway/v3/voice/choices" -> {
                                    MockResponse()
                                        .setResponseCode(status)
                                        .setHeader("X-Request-ID", "req-$status")
                                        .setBody("""{"error":{"code":"UNAUTHORIZED","message":"token expired"}}""")
                                }

                                else -> {
                                    MockResponse().setResponseCode(500)
                                }
                            }
                    }
                server.start()
                val settings = settingsRepository()
                settings.addService(label = "Work", url = server.url("/").toString())
                settings.settings.first { it.activeServiceURL.isNotBlank() }
                val session = createCloudSession(settings, beginConversation = true)
                try {
                    session.connect(preserveTranscript = true)
                    val reconnecting = VoiceConnectStatus(userText(R.string.state_reconnecting_progress))
                    val state =
                        awaitMain {
                            session.state.value.takeIf { it.failure != null || it.connectStatus == reconnecting }
                        }
                    if (status == 503) {
                        assertNull(state.failure)
                    } else {
                        val unauthorized = ServerFailure(401, "UNAUTHORIZED", "token expired", "req-401")
                        assertEquals(
                            voiceConnectionFailed(ErrorDescription(ErrorCause.UNAUTHORIZED, server = unauthorized)),
                            state.failure,
                        )
                    }
                } finally {
                    session.close()
                    server.shutdown()
                }
            }
        }

    // Runs the main looper until [value] returns non-null, as the gateway's answer arrives on an OkHttp thread.
    private fun <T : Any> awaitMain(value: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            value()?.let { return it }
            check(System.nanoTime() < deadline) { "Timed out waiting on the main looper" }
            Thread.sleep(10)
        }
    }

    @Test
    fun switchingServicesStopsOldDiscoveryBeforeMCP() =
        runTest {
            val oldServer = MockWebServer()
            val newServer = MockWebServer()
            val oldStarted = CountDownLatch(1)
            val newStarted = CountDownLatch(1)
            val releaseOld = CountDownLatch(1)
            val releaseNew = CountDownLatch(1)
            oldServer.dispatcher = delayedSettings(oldStarted, releaseOld)
            newServer.dispatcher = delayedSettings(newStarted, releaseNew)
            oldServer.start()
            newServer.start()
            try {
                val settings = settingsRepository()
                settings.addService(label = "old", url = oldServer.url("/").toString())
                settings.settings.first { it.activeServiceURL == oldServer.url("/").toString().trimEnd('/') }
                val session = createCloudSession(settings)
                session.connect()
                assertEquals(true, oldStarted.await(5, TimeUnit.SECONDS))

                settings.addService(label = "new", url = newServer.url("/").toString())
                settings.settings.first { it.activeServiceURL == newServer.url("/").toString().trimEnd('/') }
                session.connect()
                assertEquals(true, newStarted.await(5, TimeUnit.SECONDS))
                releaseOld.countDown()

                assertEquals("/.well-known/gomode.json", oldServer.takeRequest(5, TimeUnit.SECONDS)?.path)
                assertNull(oldServer.takeRequest(500, TimeUnit.MILLISECONDS))
                session.disconnect("test")
            } finally {
                releaseOld.countDown()
                releaseNew.countDown()
                oldServer.shutdown()
                newServer.shutdown()
            }
        }

    @Test
    fun muteToolSkipsOneDeviceRecognizedTurnOverWebRTC() =
        runTest {
            val settings = settingsRepository()
            val id = settings.addService("Home", "https://home.example")
            settings.settings.first { it.activeServiceId == id }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            val speech = DeviceVoiceSessionTest.FakeSpeech()
            attachAuthorizedChannel(session, channel)
            VoiceSession::class.java.getDeclaredField("deviceSpeech").apply {
                isAccessible = true
                set(session, speech)
            }
            VoiceSession::class.java.getDeclaredField("pinnedVoice").apply {
                isAccessible = true
                set(
                    session,
                    GatewayVoiceSelection(
                        "https://home.example",
                        "remote",
                        "",
                        SpeechStageLocation.DEVICE,
                        SpeechStageLocation.GATEWAY,
                        recognitionModelID = null,
                        synthesisModelID = null,
                    ),
                )
            }

            try {
                invokeHandleServerMessage(session, """{"kind":"session.ready"}""", channel)
                invokeHandleServerMessage(session, """{"kind":"turn.status","state":"thinking"}""", channel)
                invokeHandleServerMessage(
                    session,
                    """{"kind":"tool.call","id":"mute-call","name":"mute","args":{}}""",
                    channel,
                )
                invokeHandleServerMessage(session, """{"kind":"speech.started"}""", channel)
                invokeHandleServerMessage(session, """{"kind":"turn.status","state":"idle"}""", channel)
                assertFalse(session.state.value.listening)
                invokeHandleServerMessage(session, """{"kind":"speech.ended"}""", channel)
                assertTrue(session.state.value.listening)

                val before = channel.sent.toList()
                requireNotNull(speech.partialCallback)("Ignore")
                requireNotNull(speech.resultCallback)("Ignore this")
                assertEquals(before, channel.sent)
                assertTrue(
                    session.state.value.transcript
                        .isEmpty(),
                )

                requireNotNull(speech.resultCallback)("Continue")
                val user = Json.decodeFromString<UserMessage>(channel.sent.last())
                assertEquals("Continue", user.text)
            } finally {
                session.close()
            }
        }

    @Test
    fun liveDraftsReplaceAndOlderFinalsCannotEraseNewerInput() =
        runTest {
            val settings = settingsRepository()
            val id = settings.addService("Home", "https://home.example")
            settings.settings.first { it.activeServiceId == id }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            attachAuthorizedChannel(session, channel)
            try {
                invokeHandleServerMessage(session, """{"kind":"transcript.draft","id":"a","text":"Pear"}""", channel)
                invokeHandleServerMessage(session, """{"kind":"transcript.draft","id":"a","text":"Banana"}""", channel)
                assertEquals(
                    "Banana",
                    session.state.value.transcriptDraft
                        ?.text,
                )
                assertTrue(
                    session.state.value.transcript
                        .isEmpty(),
                )
                assertFalse(buildNetworkRecoveryContext(session.state.value.transcript).contains("Banana"))
                invokeHandleServerMessage(session, """{"kind":"transcript.draft","id":"b","text":"Next"}""", channel)
                invokeHandleServerMessage(
                    session,
                    """{"kind":"transcript.delta","speaker":"user","draft_id":"a","text":"Banana."}""",
                    channel,
                )
                invokeHandleServerMessage(session, """{"kind":"transcript.draft","id":"a","text":""}""", channel)
                assertEquals(
                    "Next",
                    session.state.value.transcriptDraft
                        ?.text,
                )
                assertEquals(
                    listOf(TranscriptEntry(TranscriptSpeaker.USER, "Banana.", final = true)),
                    session.state.value.transcript,
                )
                invokeHandleServerMessage(
                    session,
                    """{"kind":"transcript.delta","speaker":"user","draft_id":"b","text":"Next."}""",
                    channel,
                )
                assertEquals(null, session.state.value.transcriptDraft)
                invokeHandleServerMessage(session, """{"kind":"transcript.draft","id":"c","text":"Cancel"}""", channel)
                invokeHandleServerMessage(session, """{"kind":"transcript.draft","id":"c","text":""}""", channel)
                assertEquals(null, session.state.value.transcriptDraft)
                assertEquals(2, session.state.value.transcript.size)
            } finally {
                session.close()
            }
        }

    @Test
    fun reasoningReachesTheTranscriptOnlyWhenEnabled() =
        runTest {
            val settings = settingsRepository()
            val id = settings.addService("Home", "https://home.example")
            settings.settings.first { it.activeServiceId == id }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            attachAuthorizedChannel(session, channel)
            try {
                invokeHandleServerMessage(
                    session,
                    """{"kind":"reasoning.delta","text":"Weigh both dates. "}""",
                    channel,
                )
                assertTrue(
                    "Reasoning is hidden by default",
                    session.state.value.transcript
                        .isEmpty(),
                )

                settings.updateShowReasoning(true)
                settings.settings.first { it.showReasoning }
                invokeHandleServerMessage(
                    session,
                    """{"kind":"reasoning.delta","text":"Weigh both dates. "}""",
                    channel,
                )
                invokeHandleServerMessage(session, """{"kind":"reasoning.delta","text":"Compare them."}""", channel)
                invokeHandleServerMessage(
                    session,
                    """{"kind":"transcript.delta","speaker":"assistant","text":"The first date is earlier."}""",
                    channel,
                )
                assertEquals(
                    listOf(
                        TranscriptEntry(
                            TranscriptSpeaker.ASSISTANT,
                            "Weigh both dates. Compare them.",
                            kind = TranscriptKind.REASONING,
                        ),
                        TranscriptEntry(TranscriptSpeaker.ASSISTANT, "The first date is earlier."),
                    ),
                    session.state.value.transcript,
                )
                assertTrue("Reasoning is never sent back to the gateway", channel.sent.isEmpty())
            } finally {
                session.close()
            }
        }

    @Test
    fun nativeServerToolsRejectNonObjectArgumentsOnTheControlChannel() =
        runTest {
            val settings = settingsRepository()
            val id = settings.addService("Home", "https://home.example")
            settings.settings.first { it.activeServiceId == id }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            attachAuthorizedChannel(session, channel)
            try {
                for (payload in listOf("[]", "42", "null")) {
                    invokeHandleToolCall(
                        session,
                        ToolCall(MessageKind.ToolCall, payload, "switch_server", Json.parseToJsonElement(payload)),
                        channel,
                    )
                    val result =
                        Json
                            .parseToJsonElement(channel.sent.last())
                            .jsonObject
                            .getValue("result")
                            .jsonObject
                    assertTrue(result.getValue("error").toString().contains("JSON object"))
                }
                assertEquals(id, settings.settings.value.activeServiceId)
            } finally {
                session.close()
            }
        }

    @Test
    fun serverSwitchReturnsResultAndDisconnectedChannelCannotSwitchAgain() =
        runTest {
            val settings = settingsRepository()
            val first = settings.addService("First", "https://first.example")
            val second = settings.addService("Second", "https://second.example")
            settings.settings.first { it.activeServiceId == second }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            attachAuthorizedChannel(session, channel)
            try {
                invokeHandleToolCall(
                    session,
                    ToolCall(
                        MessageKind.ToolCall,
                        "switch",
                        "switch_server",
                        Json.parseToJsonElement("""{"server_id":"$first"}"""),
                    ),
                    channel,
                )
                settings.settings.first { it.activeServiceId == first }
                assertEquals(1, channel.sent.size)
                assertTrue(channel.sent.last().contains("switch"))
                assertNull(session.state.value.activeTool)
                session.disconnect("test")
                invokeHandleToolCall(
                    session,
                    ToolCall(
                        MessageKind.ToolCall,
                        "stale",
                        "switch_server",
                        Json.parseToJsonElement("""{"server_id":"$second"}"""),
                    ),
                    channel,
                )
                assertEquals(first, settings.settings.value.activeServiceId)
                assertEquals(1, channel.sent.size)
            } finally {
                session.close()
            }
        }

    @Test
    fun idleToolTurnWithoutSpeechFlushesFocusButIdleDuringPlaybackDoesNot() =
        runTest {
            val settings = settingsRepository()
            val first = settings.addService("First", "https://idle-first.example")
            val second = settings.addService("Second", "https://idle-second.example")
            settings.settings.first { it.activeServiceId == second }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            attachAuthorizedChannel(session, channel)
            ConversationVoiceSession::class.java.getDeclaredField("voiceState").apply {
                isAccessible = true
                set(session, MutableStateFlow(VoiceState(connected = true)))
            }
            try {
                invokeHandleToolCall(
                    session,
                    ToolCall(
                        MessageKind.ToolCall,
                        "switch-without-speech",
                        "switch_server",
                        Json.parseToJsonElement("""{"server_id":"$first"}"""),
                    ),
                    channel,
                )
                settings.settings.first { it.activeServiceId == first }
                session.announce("Focus is First")
                assertEquals(1, channel.sent.size) // The switch result precedes deferred focus metadata.
                invokeHandleServerMessage(session, """{"kind":"turn.status","state":"idle"}""", channel)
                assertEquals(2, channel.sent.size)
                assertTrue(channel.sent.last().contains("Focus is First"))

                invokeHandleServerMessage(session, """{"kind":"speech.started"}""", channel)
                session.announce("Participant context during playback")
                invokeHandleServerMessage(session, """{"kind":"turn.status","state":"idle"}""", channel)
                assertEquals(2, channel.sent.size)
                invokeHandleServerMessage(session, """{"kind":"speech.ended"}""", channel)
                assertEquals(3, channel.sent.size)
                assertTrue(channel.sent.last().contains("Participant context during playback"))

                invokeHandleServerMessage(session, """{"kind":"turn.status","state":"thinking"}""", channel)
                session.announce("Alert during microphone turn")
                assertEquals(3, channel.sent.size)
                invokeHandleServerMessage(session, """{"kind":"turn.status","state":"idle"}""", channel)
                assertEquals(4, channel.sent.size)
                assertTrue(channel.sent.last().contains("Alert during microphone turn"))
            } finally {
                session.close()
            }
        }

    @Test
    fun microphoneModesGateTheRtpTrackAcrossRepliesAndInterruption() =
        runTest {
            val settings = settingsRepository()
            val id = settings.addService("Home", "https://home.example")
            settings.settings.first { it.activeServiceId == id }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            val track = RecordingAudioTrack()
            attachAuthorizedChannel(session, channel)
            val trackField = VoiceSession::class.java.getDeclaredField("localAudioTrack").apply { isAccessible = true }
            trackField.set(session, track)
            try {
                // The microphone transmits nothing until session.ready.
                session.setMicrophoneMode(MicrophoneMode.LISTENING)
                assertFalse(track.microphoneEnabled)
                invokeHandleServerMessage(session, """{"kind":"session.ready"}""", channel)
                assertTrue(track.microphoneEnabled)
                invokeHandleServerMessage(session, """{"kind":"speech.started"}""", channel)
                assertTrue(track.microphoneEnabled)
                session.setMicrophoneMode(MicrophoneMode.MUTE_ONCE)
                assertFalse(track.microphoneEnabled)
                invokeHandleServerMessage(session, """{"kind":"speech.ended"}""", channel)
                assertTrue(track.microphoneEnabled)
                assertEquals(MicrophoneMode.LISTENING, session.state.value.microphoneMode)
                invokeHandleServerMessage(session, """{"kind":"speech.started"}""", channel)
                assertTrue(track.microphoneEnabled)
                session.setMicrophoneMode(MicrophoneMode.MUTE_ONCE)
                assertFalse(track.microphoneEnabled)
                invokeHandleServerMessage(session, """{"kind":"interrupted"}""", channel)
                assertTrue(track.microphoneEnabled)
                assertEquals(MicrophoneMode.LISTENING, session.state.value.microphoneMode)
                for (end in listOf(
                    """{"kind":"speech.ended"}""",
                    """{"kind":"interrupted"}""",
                    """{"kind":"turn.status","state":"idle"}""",
                )) {
                    session.setMicrophoneMode(MicrophoneMode.MUTE_ONCE)
                    assertFalse(track.microphoneEnabled)
                    invokeHandleServerMessage(session, end, channel)
                    assertTrue(track.microphoneEnabled)
                    assertEquals(MicrophoneMode.LISTENING, session.state.value.microphoneMode)
                }
                session.setMicrophoneMode(MicrophoneMode.MUTED)
                assertFalse(track.microphoneEnabled)
                invokeHandleServerMessage(session, """{"kind":"speech.started"}""", channel)
                invokeHandleServerMessage(session, """{"kind":"speech.ended"}""", channel)
                invokeHandleServerMessage(session, """{"kind":"interrupted"}""", channel)
                assertFalse(track.microphoneEnabled)
                session.setMicrophoneMode(MicrophoneMode.LISTENING)
                assertTrue(track.microphoneEnabled)
            } finally {
                trackField.set(session, null)
                session.close()
            }
        }

    // A reply that plays while voice starts hearing a stream goes silent: it no longer shows as speaking, nor plays,
    // and plays again once voice hears the phone.
    @Test
    fun hearingAStreamSilencesTheGatewayReplyLive() =
        runTest {
            val input = (RuntimeEnvironment.getApplication() as GoModeApplication).voiceAudioInput
            val stream =
                object : VoiceAudioSource.Stream {
                    override fun open(
                        sink: PcmSink,
                        onEnd: () -> Unit,
                    ) = AutoCloseable {}
                }
            val settings = settingsRepository()
            val id = settings.addService("Home", "https://home.example")
            settings.settings.first { it.activeServiceId == id }
            val session = createCloudSession(settings)
            val channel = RecordingControl()
            attachAuthorizedChannel(session, channel)
            val track = RecordingAudioTrack()
            val trackField = VoiceSession::class.java.getDeclaredField("remoteAudioTrack").apply { isAccessible = true }
            trackField.set(session, track)
            val heard = mutableListOf<Pair<Boolean, Boolean>>()

            suspend fun hear(step: suspend () -> Unit) {
                step()
                shadowOf(Looper.getMainLooper()).idle()
                heard += session.state.value.speaking to track.microphoneEnabled
            }
            try {
                hear { invokeHandleServerMessage(session, """{"kind":"speech.started"}""", channel) }
                hear { input.offer(stream) }
                hear { input.choose(VoiceAudioChoice.PHONE) }
                hear { input.choose(VoiceAudioChoice.AUTOMATIC) }
                hear { invokeHandleServerMessage(session, """{"kind":"speech.ended"}""", channel) }
                hear { input.choose(VoiceAudioChoice.PHONE) }
                assertEquals(
                    listOf(true to true, false to false, true to true, false to false, false to false, false to true),
                    heard,
                )
                // A call that ends mid-reply leaves nothing to resume, even while the gateway ends the session.
                invokeHandleServerMessage(session, """{"kind":"speech.started"}""", channel)
                channel.ready()
                session.disconnect("test")
                assertEquals("""{"kind":"session.close"}""", channel.sent.last())
                hear { input.offer(stream) }
                hear { input.offer(null) }
                assertEquals(false to false, heard.last())
            } finally {
                input.choose(VoiceAudioChoice.AUTOMATIC)
                input.offer(null)
                trackField.set(session, null)
                session.close()
            }
        }

    // Nothing plays while voice hears a stream, so a stopped player costs the conversation only once voice needs it.
    @Test
    fun aFailedPlayerStartsOverOnlyOnceTheReplyPlays() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val input = (RuntimeEnvironment.getApplication() as GoModeApplication).voiceAudioInput
            val stream =
                object : VoiceAudioSource.Stream {
                    override fun open(
                        sink: PcmSink,
                        onEnd: () -> Unit,
                    ) = AutoCloseable {}
                }
            val session = createCloudSession(settingsRepository())
            try {
                val peer = RecordingPeerConnection()
                attachWaitingPeer(session, peer)
                attachUndialedChannel(session)
                input.offer(stream)
                runCurrent()
                val player =
                    VoiceSession::class.java.getDeclaredField("playerRecovery").run {
                        isAccessible = true
                        get(session) as JavaAudioDeviceModule.AudioTrackErrorCallback
                    }
                player.onWebRtcAudioTrackInitError("Initialization of audio track failed.")
                advanceTimeBy(60_000)
                runCurrent()
                assertFalse("An unheard reply must not cost the conversation", peer.closed)
                input.offer(null)
                advanceTimeBy(VoiceRecoveryPolicy().retryDelayMs() + 1)
                runCurrent()
                assertTrue("The reply must play again", peer.closed)
            } finally {
                input.offer(null)
                session.disconnect("test")
                session.close()
            }
        }

    private fun attachUndialedChannel(session: VoiceSession) {
        VoiceSession::class.java.getDeclaredField("channel").apply {
            isAccessible = true
            val events = IgnoredControlEvents
            set(session, ControlChannel(CoroutineScope(Dispatchers.Main), { error("not dialed") }, events))
        }
    }

    private class RecordingAudioTrack : org.webrtc.AudioTrack(1L) {
        var microphoneEnabled = true

        override fun setEnabled(enable: Boolean): Boolean {
            microphoneEnabled = enable
            return true
        }
    }

    private class RecordingPeerConnection(
        private val completeDescription: Boolean = true,
    ) : PeerConnection(NativePeerConnectionFactory { 1L }) {
        var closed = false
        var disposed = false
        var remoteFailure: String? = null
        val remoteDescriptions = mutableListOf<String>()
        private var descriptionObserver: SdpObserver? = null
        private var local: SessionDescription? = null

        override fun setLocalDescription(
            observer: SdpObserver,
            description: SessionDescription,
        ) {
            descriptionObserver = observer
            local = description
            if (completeDescription) observer.onSetSuccess()
        }

        override fun setRemoteDescription(
            observer: SdpObserver,
            description: SessionDescription,
        ) {
            remoteDescriptions += "${description.type}:${description.description}"
            remoteFailure?.let(observer::onSetFailure) ?: observer.onSetSuccess()
        }

        override fun createAnswer(
            observer: SdpObserver,
            constraints: MediaConstraints,
        ) {
            observer.onCreateSuccess(SessionDescription(SessionDescription.Type.ANSWER, "renegotiated-answer"))
        }

        override fun getLocalDescription(): SessionDescription? = local

        fun completeDescriptionLate() {
            descriptionObserver?.onSetSuccess()
        }

        override fun iceGatheringState(): IceGatheringState = IceGatheringState.GATHERING

        override fun close() {
            closed = true
        }

        override fun dispose() {
            disposed = true
        }
    }

    // The observer of the waiting peer's plan, "plan" of attempt 0, which relays no channel; its control channel is
    // never dialed.
    private fun peerObserver(
        session: VoiceSession,
        provider: Boolean,
    ): PeerConnection.Observer {
        val relayClass = Class.forName(VoiceSession::class.java.name + "\$PlanRelay")
        val origin = ControlChannel(CoroutineScope(Dispatchers.Main), { error("not dialed") }, IgnoredControlEvents)
        val relay =
            relayClass.declaredConstructors.single().run {
                isAccessible = true
                newInstance(0L, "plan", origin, emptyList<String>())
            }
        return VoiceSession::class.java
            .getDeclaredMethod(
                "createPeerConnectionObserver",
                Long::class.javaPrimitiveType,
                String::class.java,
                Boolean::class.javaPrimitiveType,
                relayClass,
            ).run {
                isAccessible = true
                invoke(session, 0L, "plan", provider, relay) as PeerConnection.Observer
            }
    }

    private fun attachWaitingPeer(
        session: VoiceSession,
        peer: PeerConnection,
    ) {
        VoiceSession::class.java.getDeclaredField("peerConnection").apply {
            isAccessible = true
            set(session, peer)
        }
        VoiceSession::class.java.getDeclaredField("planID").apply {
            isAccessible = true
            set(session, "plan")
        }
        ConversationVoiceSession::class.java.getDeclaredField("voiceState").apply {
            isAccessible = true
            @Suppress("UNCHECKED_CAST") // Keep the controller's exposed state flow.
            val state = get(session) as MutableStateFlow<VoiceState>
            state.value = VoiceState(connectStatus = VoiceConnectStatus(userText(R.string.voice_status_connecting)))
        }
    }

    private suspend fun invokeIceWait(
        session: VoiceSession,
        peer: PeerConnection,
        timing: VoiceStartupTiming,
    ): Unit =
        suspendCoroutine { continuation ->
            val method =
                VoiceSession::class.java
                    .getDeclaredMethod(
                        "setLocalDescriptionAndWaitForICE",
                        PeerConnection::class.java,
                        SessionDescription::class.java,
                        VoiceStartupTiming::class.java,
                        Continuation::class.java,
                    ).apply { isAccessible = true }
            try {
                val result =
                    method.invoke(
                        session,
                        peer,
                        SessionDescription(SessionDescription.Type.OFFER, "offer"),
                        timing,
                        continuation,
                    )
                if (result !== COROUTINE_SUSPENDED) continuation.resume(Unit)
            } catch (error: InvocationTargetException) {
                continuation.resumeWithException(requireNotNull(error.cause))
            }
        }

    private fun attachAuthorizedChannel(
        session: VoiceSession,
        channel: RecordingControl,
    ) {
        ConversationVoiceSession::class.java.getDeclaredField("conversation").apply {
            isAccessible = true
            (get(session) as VoiceConversation).begin(false)
        }
        ConversationVoiceSession::class.java.getDeclaredMethod("finishJoining").apply {
            isAccessible = true
            invoke(session)
        }
        VoiceSession::class.java.getDeclaredField("channel").apply {
            isAccessible = true
            set(session, channel.channel)
        }
    }

    private suspend fun invokeHandleServerMessage(
        session: VoiceSession,
        text: String,
        channel: RecordingControl,
    ): Unit =
        suspendCoroutine { continuation ->
            val method =
                VoiceSession::class.java
                    .getDeclaredMethod(
                        "handleServerMessage",
                        String::class.java,
                        Long::class.javaPrimitiveType,
                        ControlChannel::class.java,
                        Continuation::class.java,
                    ).apply { isAccessible = true }
            try {
                val result = method.invoke(session, text, 0L, channel.channel, continuation)
                if (result !== COROUTINE_SUSPENDED) continuation.resume(Unit)
            } catch (e: InvocationTargetException) {
                continuation.resumeWithException(e.targetException)
            }
        }

    // Settings publish in the test's background scope, in the test's time; they have once this returns.
    private fun TestScope.settingsRepository(store: DataStore<Preferences> = MemoryPreferences()) =
        SettingsRepository(store, backgroundScope).also { runCurrent() }

    private fun createCloudSession(
        settings: SettingsRepository,
        beginConversation: Boolean = false,
        startupTiming: () -> VoiceStartupTiming? = { null },
        issues: VoiceIssues = VoiceIssues(),
    ): VoiceSession {
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val registry = ServiceShellRegistry()
        val catalog = ServiceCatalog(scope, uses = MutableStateFlow(1), glassesExtensions = { null })
        cleanup += { scope.cancel() }
        cleanup += registry::close
        cleanup += catalog::close
        val owner =
            VoiceConversation(settings, ServiceSettingsClient(), catalog, PhoneNotifications()) {
                registry
                    .reconcile(
                        settings.settings.value.services
                            .map { ServiceShellKey(it.id, it.url) }
                            .toSet(),
                    ).also { entries ->
                        entries.values.forEach { entry ->
                            if (!entry.bearerStore.authReady.value) {
                                entry.bearerStore.onNavigation(entry.key.url)
                                entry.bearerStore.receive(
                                    Uri.parse(entry.key.url),
                                    true,
                                    entry.key.url,
                                    """{"authChanged":true,"nativeAccess":true}""",
                                )
                                entry.updateLoad(WebShellLoadState.Ready)
                                completeFrontendPreparation(entry)
                            }
                        }
                    }
            }
        if (beginConversation) owner.begin(recovery = false)
        return VoiceSession(
            RuntimeEnvironment.getApplication(),
            settings,
            conversation = owner,
            languageTag = "en-US",
            issues = issues,
            startupTiming = startupTiming,
        )
    }

    private suspend fun invokeHandleToolCall(
        session: VoiceSession,
        toolCall: ToolCall,
        channel: RecordingControl,
    ): Unit =
        suspendCoroutine { continuation ->
            val method =
                VoiceSession::class.java
                    .getDeclaredMethod(
                        "handleToolCall",
                        ToolCall::class.java,
                        Long::class.javaPrimitiveType,
                        ControlChannel::class.java,
                        Continuation::class.java,
                    ).apply { isAccessible = true }
            try {
                val result = method.invoke(session, toolCall, 0L, channel.channel, continuation)
                if (result !== COROUTINE_SUSPENDED) continuation.resume(Unit)
            } catch (e: InvocationTargetException) {
                continuation.resumeWithException(e.targetException)
            }
        }

    // A control channel on an open connection that records what the session sends.
    private class RecordingControl {
        val sent = mutableListOf<String>()
        var accepted = true
        var sendAttempts = 0
        val channel: ControlChannel
        private val socket: WebSocket
        private lateinit var listener: WebSocketListener

        init {
            socket =
                object : WebSocket {
                    override fun request(): Request = Request.Builder().url("https://gateway.example").build()

                    override fun queueSize(): Long = 0

                    override fun send(text: String): Boolean {
                        sendAttempts++
                        if (!accepted) return false
                        sent += text
                        return true
                    }

                    override fun send(bytes: ByteString): Boolean = false

                    override fun close(
                        code: Int,
                        reason: String?,
                    ): Boolean = true

                    override fun cancel() = Unit
                }
            channel =
                ControlChannel(CoroutineScope(Dispatchers.Main), {
                    listener = it
                    socket
                }, IgnoredControlEvents)
            channel.start()
            listener.onOpen(socket, upgradeResponse())
        }

        // Lets the channel end its session with session.close.
        fun ready() {
            listener.onMessage(socket, """{"kind":"session.ready","resumeToken":"t1"}""")
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun close() = channel.close()
    }

    private object IgnoredControlEvents : ControlEvents {
        override fun open(control: ControlChannel) = Unit

        override suspend fun message(
            control: ControlChannel,
            text: String,
        ) = Unit

        override fun resuming(control: ControlChannel) = Unit

        override fun resumed(control: ControlChannel) = Unit

        override fun ended(
            control: ControlChannel,
            end: ControlEnd,
            code: Int,
            failure: Throwable?,
            response: Response?,
        ) = Unit
    }

    private fun delayedSettings(
        started: CountDownLatch,
        release: CountDownLatch,
    ): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/.well-known/gomode.json") {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setBody(SETTINGS_JSON)
                }
                return MockResponse().setResponseCode(500)
            }
        }

    private companion object {
        const val SETTINGS_JSON = """
            {
              "service": "test-service",
              "serviceVersion": "1",
              "apiVersion": 1,
              "webShell": {
                "bridgeVersion": 3,
                "toolGroups": [{
                  "name": "service",
                  "endpoint": "/mcp",
                  "protocolVersion": "2026-07-28",
                  "authRequired": false
                }],
                "voiceGateway": {"required": false, "url": "/voice", "authRequired": false}
              }
            }
        """
    }
}
