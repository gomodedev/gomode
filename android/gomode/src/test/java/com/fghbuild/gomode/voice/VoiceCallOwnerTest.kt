// Tests bounded dial authority, duplicate suppression, Activity replacement, role revocation, and startup deadlines.
package com.fghbuild.gomode.voice

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.role.RoleManager
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import android.os.Process
import android.telecom.DisconnectCause
import android.telecom.TelecomManager
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2GattConnector
import com.fghbuild.eveng2.G2InputEvent
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Scanner
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.SpeechOutput
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceLanguageModel
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.english
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.glasses.GlassesAction
import com.fghbuild.gomode.glasses.GlassesLink
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.notifications.NotificationId
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.service.credentialedHTTPClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.ServiceBootstrapState
import com.fghbuild.gomode.ui.web.HostedWebViewCompat
import com.fghbuild.gomode.ui.web.HostedWebViewFeatures
import com.fghbuild.gomode.ui.web.ServiceCallStage
import com.fghbuild.gomode.ui.web.ServiceShellKey
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.gomode.ui.web.ServiceShellSession
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.ui.web.completeFrontendPreparation
import com.fghbuild.halo.ble.HaloConnection
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowRoleManager
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowSystemClock
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.TimeUnit

// Connecting a local call takes 7 rounds of engine and Main work; more means a handoff loops.
private const val MAX_HANDOFF_ROUNDS = 10

private val G2_PAIR =
    G2Pair(
        "7",
        G2Arm(G2Side.LEFT, "00:11:22:33:55:01", "Even G2_7_L_335501"),
        G2Arm(G2Side.RIGHT, "00:11:22:33:55:02", "Even G2_7_R_335502"),
    )

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class VoiceCallOwnerTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private lateinit var model: LocalModelOwner
    private lateinit var pages: ServiceShellOwner
    private lateinit var owner: VoiceCallOwner
    private val glassesScope = CoroutineScope(SupervisorJob())
    private lateinit var glasses: GlassesOwner
    private lateinit var repository: SettingsRepository

    // Publishes settings on the test Main dispatcher, whose scheduler runTest adopts: in the test's time.
    private lateinit var settingsScope: CoroutineScope
    private val shellIssues = VoiceIssues()
    private val server = ServiceInstance("saved-server", "Saved server", url = "https://example.test")
    private lateinit var http: DiscoveryOnlyHttp

    @Before
    fun setUp() {
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        settingsScope = CoroutineScope(SupervisorJob() + main)
        http = DiscoveryOnlyHttp(main.scheduler)
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, DialRedirectionService::class.java),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        ShadowRoleManager.addRoleHolder(RoleManager.ROLE_CALL_REDIRECTION, context.packageName, Process.myUserHandle())
        model = uninstalledLocalModels()
        repository = SettingsRepository(MemoryPreferences(), settingsScope)
        pages = ServiceShellOwner(context, repository, glassesExtensions = { null }, http.settingsClient)
        glasses =
            GlassesOwner(
                glassesScope,
                context,
                repository,
                HaloConnection(context),
                G2Scanner(context),
                G2GattConnector(context),
                VoiceIssues(),
            )
        owner = newCallOwner(lazyOf(model), lazyOf(glasses), shellIssues)
    }

    @After
    fun tearDown() {
        owner.close()
        glassesScope.cancel()
        pages.close()
        model.close()
        settingsScope.cancel()
        (context as GoModeApplication).voiceChimes.close()
        Dispatchers.resetMain()
    }

    @Test
    fun acceptingDialDoesNotActivateServicePagesBeforeNativeStartup() =
        runTest {
            val id = repository.addService("Saved server", "https://example.test")
            val saved =
                repository.settings
                    .first { it.activeServiceId == id }
                    .services
                    .single { it.id == id }
            val identity = owner.request(saved, VoiceCallOrigin.DIAL)
            assertTrue(owner.attach(identity, Any()))
            runCurrent()
            assertTrue(pages.entries.isEmpty())
            // Before its session exists, the call holds the glasses' voice from GlassesVoiceOwner.
            assertTrue(glasses.voiceActive)
            owner.cancel(identity)
            runCurrent()
            assertFalse(glasses.voiceActive)
        }

    // DialRedirectionService builds the owner, requests, and may cancel, all before it answers Telecom.
    @Test
    fun aRequestAndItsCancellationBuildNoModelPageOrGlassesOwnerBeforeTheMainThreadReturns() =
        runTest {
            val built = mutableListOf<String>()
            val answering =
                VoiceCallOwner(
                    context,
                    repository,
                    lazy { model.also { built += "model" } },
                    lazy { pages.also { built += "pages" } },
                    lazy { glasses.also { built += "glasses" } },
                    VoiceIssues(),
                    http.settingsClient,
                    http.gatewayClient,
                )
            try {
                val identity = answering.request(server, VoiceCallOrigin.DIAL)
                assertNotNull(identity)
                answering.cancel(identity)
                assertEquals(emptyList<String>(), built)
                // The glasses follow the call once the main thread runs its next task.
                runCurrent()
                assertEquals(listOf("glasses"), built)
            } finally {
                answering.close()
            }
        }

    @Test
    fun servicePageSnapshotsFollowOneRepositoryAcrossSelectionAndURLReplacement() =
        runTest {
            val first = repository.addService("First", "http://127.0.0.1:2")
            val second = repository.addService("Second", "http://127.0.0.1:3")
            repository.settings.first { it.activeServiceId == second }
            pages.start()
            val initial = pages.state.first { it.settings.activeServiceId == second }
            val oldKey = ServiceShellKey(first, "http://127.0.0.1:2")
            val entry = initial.entries.getValue(oldKey)
            val generation = entry.openPage()
            repository.switchService(first)
            val selected = pages.state.first { it.settings.activeServiceId == first }
            assertTrue(selected.entries.getValue(oldKey) === entry)
            repository.updateService(first, "Renamed", "http://127.0.0.1:1")
            val replaced = pages.state.first { it.settings.activeServiceURL == "http://127.0.0.1:1" }
            assertFalse(oldKey in replaced.entries)
            assertFalse(entry.isCurrentPage(generation))
            // A later UI attachment can only start the same collector, never replay its old snapshot.
            pages.start()
            assertTrue(pages.state.value === replaced)
            assertTrue(initial.entries.getValue(oldKey) === entry)
        }

    @Test
    fun startupFailureReleasesAuthorityWithoutPublishingAnIdleSurface() =
        runTest {
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, false)
            val savedID = repository.addService("Saved server", "https://example.test")
            val saved =
                repository.settings
                    .first { it.services.any { service -> service.id == savedID } }
                    .services
                    .single { it.id == savedID }
            val statuses = mutableListOf<VoiceCallStatus>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                owner.state.collect { statuses += it.status }
            }
            val identity = owner.request(saved, VoiceCallOrigin.DIAL)
            val activity = Any()
            assertTrue(owner.attach(identity, activity))
            statuses.clear()
            owner.start(identity, activity)
            runCurrent()
            assertEquals(VoiceCallStatus.FAILED, owner.state.value.status)
            assertEquals(VoiceCallFailure.CALL, owner.state.value.failure)
            assertFalse("Idle would finish the native failure surface: $statuses", VoiceCallStatus.IDLE in statuses)
            assertFalse(owner.isBusy)
            assertNull(owner.session.value)
            // The shell lists the fixed message, never the session's own, until the failure is dismissed.
            assertEquals(
                listOf(VoiceIssueKey.CALL to context.getString(VoiceCallFailure.CALL.message)),
                shellIssues.state.value.entries
                    .map { it.key to it.message.english() },
            )
            owner.cancel(identity)
            runCurrent()
            assertEquals(emptyList<VoiceIssue>(), shellIssues.state.value.entries)
        }

    @Test
    fun pagePreparationDistinguishesLoadingFromWaitingForSignIn() =
        runTest {
            val id = repository.addService("Saved server", "")
            val selected = repository.settings.first { it.activeServiceId == id }
            val stages = mutableListOf<ServiceCallStage>()
            backgroundScope.launch { pages.prepareCall(selected) { stages += it } }
            runCurrent()
            assertEquals(listOf(ServiceCallStage.PAGE), stages)
            val page = pages.entries.getValue(ServiceShellKey(id, ""))
            page.updateLoad(WebShellLoadState.Ready)
            runCurrent()
            // A loaded page without a settled identity must report sign-in, not a page failure.
            assertFalse(page.bearerStore.authReady.value)
            assertEquals(listOf(ServiceCallStage.PAGE, ServiceCallStage.SIGN_IN), stages)
        }

    @Test
    fun duplicateDialsAndForgedActivityTokensDoNotGainAnotherLaunch() =
        runTest {
            val identity = owner.request(server, VoiceCallOrigin.DIAL)
            assertNotNull(identity)
            assertNull(owner.request(server, VoiceCallOrigin.DIAL))
            assertFalse(owner.attach("external-intent-token", Any()))
            assertTrue(owner.attach(identity, Any()))
            owner.cancel(identity)
        }

    @Test
    fun shellCannotConsumeAuthorityBeforeTheNativeActivityStartsVoice() =
        runTest {
            val identity = owner.request(server, VoiceCallOrigin.DIAL)
            val activity = Any()
            assertTrue(owner.attach(identity, activity))
            assertFalse(owner.releaseToShell("forged", activity))
            assertFalse(owner.releaseToShell(identity, Any()))
            assertFalse(owner.releaseToShell(identity, activity))
            assertTrue(owner.isBusy)
            owner.detach(identity, activity, changingConfigurations = false)
            assertFalse(owner.isBusy)
        }

    @Test
    fun roleLossWatcherRevokesPendingAuthorityInsteadOfCancelingOnlyItsOwnJob() =
        runTest {
            val identity = owner.request(server, VoiceCallOrigin.DIAL)
            testScheduler.runCurrent()
            ShadowRoleManager.removeRoleHolder(
                RoleManager.ROLE_CALL_REDIRECTION,
                context.packageName,
                Process.myUserHandle(),
            )
            testScheduler.advanceTimeBy(251)
            testScheduler.runCurrent()
            assertFalse(owner.isBusy)
            assertFalse(owner.attach(identity, Any()))
        }

    @Test
    fun oldActivityDisposalCannotCancelItsReplacement() =
        runTest {
            val identity = owner.request(server, VoiceCallOrigin.DIAL)
            val oldActivity = Any()
            val newActivity = Any()
            assertTrue(owner.attach(identity, oldActivity))
            assertTrue(owner.attach(identity, newActivity))
            owner.detach(identity, oldActivity, changingConfigurations = false)
            assertTrue(owner.isBusy)
            owner.detach(identity, newActivity, changingConfigurations = false)
            assertFalse(owner.isBusy)
        }

    // A request registers its call before the call screen exists, and a full-screen notification opens
    // that screen; a hang-up meanwhile ends the request and the notification.
    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun aHangUpBeforeTheCallScreenStartsEndsTheRegisteredCallAndItsScreenNotification() =
        runTest {
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            val manager = context.getSystemService(NotificationManager::class.java)
            val glasses = Notification.Builder(context, "glasses").setSmallIcon(R.drawable.ic_notification).build()
            manager.notify(NotificationId.GLASSES, glasses)
            val notifications = shadowOf(manager)
            val identity = checkNotNull(owner.request(server, VoiceCallOrigin.DIAL))
            val telecom =
                Shadow.extract<ShadowTransactionalTelecomManager>(context.getSystemService(TelecomManager::class.java))
            val screen = notifications.allNotifications.single { it.fullScreenIntent != null }
            assertEquals(Notification.CATEGORY_CALL, screen.category)
            awaitMain { telecom.controlCallbacks.isNotEmpty() }

            telecom.controlCallbacks.single().onDisconnect(DisconnectCause(DisconnectCause.REMOTE)) {}
            awaitMain { !owner.isBusy }
            // The glasses' notification stays through the call.
            assertEquals(listOf(glasses), notifications.allNotifications)
            assertFalse(owner.attach(identity, Any()))
        }

    @Test
    fun expiredAndRevokedAttachedRequestsCannotStartVoiceLater() =
        runTest {
            val expired = owner.request(server, VoiceCallOrigin.DIAL)
            val activity = Any()
            assertTrue(owner.attach(expired, activity))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
            owner.start(expired, activity)
            assertFalse(owner.isBusy)
            assertFalse(owner.attach(expired, Any()))
            val revoked = owner.request(server, VoiceCallOrigin.DIAL)
            assertTrue(owner.attach(revoked, activity))
            ShadowRoleManager.removeRoleHolder(
                RoleManager.ROLE_CALL_REDIRECTION,
                context.packageName,
                Process.myUserHandle(),
            )
            owner.start(revoked, activity)
            assertFalse(owner.isBusy)
            assertFalse(owner.attach(revoked, Any()))
        }

    // The call has no session yet, whose own check covers the rest of the call.
    @Test
    fun losingTheLastHandsFreeDeviceBeforeVoiceStartsEndsTheCall() =
        runTest {
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            val input = (context as GoModeApplication).voiceAudioInput
            input.bluetoothConnected(true)
            try {
                assertNotNull(owner.request(server, VoiceCallOrigin.DIAL))
                advanceTimeBy(1_000)
                assertTrue(owner.isBusy)
                input.bluetoothConnected(false)
                advanceTimeBy(1_000)
                assertFalse(owner.isBusy)
                assertEquals(VoiceCallStatus.IDLE, owner.state.value.status)
            } finally {
                input.bluetoothConnected(false)
                owner.cancel()
            }
        }

    // A dialer that starts late covers the call screen; a ringing phone or the user's later choice keeps the screen.
    @Test
    fun aCoveredCallScreenReturnsOnceShortlyAfterTheDialUnlessThePhoneRings() =
        runTest {
            val audio = context.getSystemService(AudioManager::class.java)
            assertFalse("No voice call runs", owner.returnsToFront())
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            val glasses = owner.request(server, VoiceCallOrigin.GLASSES)
            assertNotNull(glasses)
            assertFalse("A glasses call cancels no dial", owner.returnsToFront())
            owner.cancel(glasses)
            val first = owner.request(server, VoiceCallOrigin.DIAL)
            audio.mode = AudioManager.MODE_RINGTONE
            assertFalse("A phone call rings", owner.returnsToFront())
            audio.mode = AudioManager.MODE_NORMAL
            assertTrue(owner.returnsToFront())
            assertFalse("The screen already returned", owner.returnsToFront())
            owner.cancel(first)
            val second = owner.request(server, VoiceCallOrigin.DIAL)
            assertNotNull(second)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(9))
            assertFalse("The dial is too old", owner.returnsToFront())
        }

    @Test
    fun replacingAnActivityCannotHideItsStillActiveManualController() =
        runTest {
            val idle =
                VoiceSession(
                    context,
                    repository,
                    conversation =
                        VoiceConversation(
                            repository,
                            http.settingsClient,
                            ServiceCatalog(
                                CoroutineScope(SupervisorJob() + Dispatchers.Main),
                                uses = MutableStateFlow(1),
                                glassesExtensions = { null },
                            ),
                            PhoneNotifications(),
                        ) { emptyMap() },
                    languageTag = "en-US",
                    issues = VoiceIssues(),
                )
            val active =
                object : VoiceSessionController by idle {
                    override val state = MutableStateFlow(VoiceState(connected = true))
                }
            try {
                owner.registerManualSession(active)
                owner.registerManualSession(idle)
                owner.unregisterManualSession(idle)
                assertNull(owner.request(server, VoiceCallOrigin.DIAL))
                owner.unregisterManualSession(active)
                assertNotNull(owner.request(server, VoiceCallOrigin.DIAL))
                owner.cancel()
            } finally {
                idle.close()
            }
        }

    // The glasses' gesture reaches this owner without Telecom's redirection, so it needs neither its role nor its
    // service, only Telecom and the microphone; a dial still needs both.
    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun aGlassesRequestNeedsTelecomButNoRedirectionRole() =
        runTest {
            ShadowRoleManager.removeRoleHolder(
                RoleManager.ROLE_CALL_REDIRECTION,
                context.packageName,
                Process.myUserHandle(),
            )
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, DialRedirectionService::class.java),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, false)
            assertNull(owner.request(server, VoiceCallOrigin.GLASSES))
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            val identity = owner.request(server, VoiceCallOrigin.GLASSES)
            assertNotNull(identity)
            val activity = Any()
            assertTrue(owner.attach(identity, activity))
            // The watcher keeps it past its first check.
            testScheduler.advanceTimeBy(251)
            testScheduler.runCurrent()
            assertTrue(owner.isBusy)
            owner.cancel(identity)
            assertFalse(owner.isBusy)
        }

    @Test
    fun aDialWithoutTheRedirectionRoleIsRefused() =
        runTest {
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            ShadowRoleManager.removeRoleHolder(
                RoleManager.ROLE_CALL_REDIRECTION,
                context.packageName,
                Process.myUserHandle(),
            )
            assertNull(owner.request(server, VoiceCallOrigin.DIAL))
            assertFalse(owner.isBusy)
        }

    @Test
    fun aDialWithoutMicrophoneAccessStartsNoCallAndItsScreenSaysWhy() =
        runTest {
            shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
            val screen = Any()
            val identity = checkNotNull(owner.request(server, VoiceCallOrigin.DIAL))
            assertFalse(owner.isBusy)
            val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
            val alert = notifications.allNotifications.single { it.fullScreenIntent != null }
            assertEquals(
                context.getString(R.string.call_screen_failed_microphone_access),
                alert.extras.getString(Notification.EXTRA_TEXT),
            )
            assertTrue(owner.attach(identity, screen))
            owner.start(identity, screen)
            assertTrue("The shown reason kept its alert", notifications.allNotifications.isEmpty())
            assertTrue("A late dialer kept the reason covered", owner.returnsToFront())
            assertEquals(
                VoiceCallState(
                    identity,
                    server.label,
                    VoiceCallStatus.FAILED,
                    VoiceCallFailure.MICROPHONE_ACCESS,
                ),
                owner.state.value,
            )

            owner.microphoneAllowed()
            assertFalse("A dismissed failure kept its screen", owner.attach(identity, screen))
            assertNull("Another origin reports the refusal itself", owner.request(server, VoiceCallOrigin.GLASSES))
        }

    @Test
    @Config(
        shadows = [ShadowTransactionalTelecomManager::class, HostedWebViewFeatures::class, HostedWebViewCompat::class],
    )
    fun frontendTimeoutKeepsItsSafeCauseAndReleasesCallAndMicrophoneOwnership() =
        runTest {
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            var identity: String? = null
            try {
                val id = repository.addService("Saved server", http.url)
                val settings = repository.settings.first { it.activeServiceId == id }
                pages.start()
                val key = ServiceShellKey(id, settings.activeServiceURL)
                val page =
                    pages.state
                        .first { key in it.entries }
                        .entries
                        .getValue(key)
                // A signed-in, loaded page whose frontend never reports preparation.
                page.bearerStore.onNavigation(key.url)
                assertTrue(page.bearerStore.receive(Uri.parse(key.url), true, key.url, """{"bearerToken":"fixture"}"""))
                page.updateLoad(WebShellLoadState.Ready)
                identity = owner.request(settings.services.single { it.id == id }, VoiceCallOrigin.DIAL)
                val activity = Any()
                assertTrue(owner.attach(identity, activity))
                owner.start(identity, activity)
                runCurrent()
                assertTrue(
                    "Startup never waited on the frontend: ${startupRecords()}",
                    startupRecords().any { "event=stage_started stage=FRONTEND" in it },
                )
                assertEquals(VoiceCallStatus.PREPARING, owner.state.value.status)
                val voiceService = Robolectric.buildService(VoiceService::class.java).create().get()
                voiceService.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
                val telecom =
                    Shadow.extract<ShadowTransactionalTelecomManager>(
                        context.getSystemService(TelecomManager::class.java),
                    )
                assertFalse(telecom.controlRequests.contains("disconnect"))

                // Startup diagnostics read Android's clock; the deadline uses coroutine time.
                ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals(VoiceCallStatus.FAILED, owner.state.value.status)
                assertEquals(VoiceCallFailure.FRONTEND, owner.state.value.failure)
                val terminal = startupRecords().single { "event=finished" in it }
                assertTrue(terminal, "outcome=TIMED_OUT stage=FRONTEND" in terminal && "remaining_ms=0" in terminal)
                assertTrue("The replacement call stayed active", telecom.controlRequests.contains("disconnect"))
                assertEquals(VoiceService::class.java.name, shadowOf(context).nextStoppedService?.component?.className)
                assertFalse(owner.isBusy)

                // A frontend that becomes ready after the deadline cannot start the abandoned attempt.
                completeFrontendPreparation(page)
                runCurrent()
                assertNull(owner.session.value)
                assertEquals(VoiceCallFailure.FRONTEND, owner.state.value.failure)
                assertEquals("startup stopped before voice discovery", emptyList<String>(), http.otherPaths)
            } finally {
                // A live request keeps polling its role, which runTest's cleanup would advance forever.
                owner.cancel(identity)
            }
        }

    @Test
    @Config(
        shadows = [ShadowTransactionalTelecomManager::class, HostedWebViewFeatures::class, HostedWebViewCompat::class],
    )
    fun theServicePreparesWhileTelecomStillAcceptsTheReplacementCall() =
        runTest {
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            val telecom =
                Shadow.extract<ShadowTransactionalTelecomManager>(context.getSystemService(TelecomManager::class.java))
            telecom.holdCalls = true
            var identity: String? = null
            try {
                val id = repository.addService("Saved server", http.url)
                val settings = repository.settings.first { it.activeServiceId == id }
                pages.start()
                val key = ServiceShellKey(id, settings.activeServiceURL)
                val page =
                    pages.state
                        .first { key in it.entries }
                        .entries
                        .getValue(key)
                page.bearerStore.onNavigation(key.url)
                assertTrue(page.bearerStore.receive(Uri.parse(key.url), true, key.url, """{"bearerToken":"fixture"}"""))
                page.updateLoad(WebShellLoadState.Ready)
                identity = owner.request(settings.services.single { it.id == id }, VoiceCallOrigin.DIAL)
                val activity = Any()
                assertTrue(owner.attach(identity, activity))
                owner.start(identity, activity)
                awaitMain { startupRecords().any { "event=stage_started stage=FRONTEND" in it } }
                assertFalse(
                    "Startup waited on Telecom before the service: ${startupRecords()}",
                    startupRecords().any { "stage=CALL" in it },
                )
                assertEquals(VoiceCallStatus.PREPARING, owner.state.value.status)
                // A refusal while the service prepares fails the dial as the call, not as its stage.
                telecom.releaseHeldCalls(accept = false)
                awaitMain { owner.state.value.status == VoiceCallStatus.FAILED }
                assertEquals(VoiceCallFailure.CALL, owner.state.value.failure)
                // Missing local network access does not explain a refused call.
                assertFalse(owner.state.value.localNetworkHint)
            } finally {
                telecom.releaseHeldCalls()
                owner.cancel(identity)
            }
        }

    // A page failure that is not a network error gets no hint, even without access. Robolectric cannot load the
    // page, so the call fails at once.
    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun aCallWhosePageFailsWithoutANetworkErrorCarriesNoHint() =
        runTest {
            val failed = failPublicCall()
            assertEquals(VoiceCallFailure.SERVICE, failed.failure)
            assertFalse(failed.localNetworkHint)
            assertEquals(
                listOf(Triple(VoiceIssueKey.CALL, context.getString(VoiceCallFailure.SERVICE.message), false)),
                shellIssues.state.value.entries
                    .map { Triple(it.key, it.message.english(), it.localNetworkHint) },
            )
        }

    // A prompt cannot show above keyguard, so a gateway that cannot connect while access is missing names it, with
    // the settings in the shell's row.
    @Test
    @Config(
        shadows = [ShadowTransactionalTelecomManager::class, HostedWebViewFeatures::class, HostedWebViewCompat::class],
    )
    fun aCallWhoseGatewayCannotConnectWithoutLocalNetworkAccessCarriesTheHint() =
        runTest {
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            val gateway =
                TestHttp(testScheduler) { throw SocketTimeoutException("connect timed out") }
                    .client(voiceGatewayHTTPClient)
            owner.close()
            owner = newCallOwner(lazyOf(model), lazyOf(glasses), shellIssues, gateway)
            var identity: String? = null
            try {
                val page = readyPage()
                identity =
                    owner.request(
                        repository.settings.value.services
                            .single(),
                        VoiceCallOrigin.DIAL,
                    )
                val activity = Any()
                assertTrue(owner.attach(identity, activity))
                owner.start(identity, activity)
                awaitMain { startupRecords().any { "event=stage_started stage=FRONTEND" in it } }
                completeFrontendPreparation(page)
                awaitMain { owner.state.value.status == VoiceCallStatus.FAILED }
                assertEquals(VoiceCallFailure.VOICE, owner.state.value.failure)
                assertTrue(owner.state.value.localNetworkHint)
                val message = context.getString(VoiceCallFailure.VOICE.message)
                assertEquals(
                    listOf(Triple(VoiceIssueKey.CALL, message, true)),
                    shellIssues.state.value.entries
                        .map { Triple(it.key, it.message.english(), it.localNetworkHint) },
                )
            } finally {
                owner.cancel(identity)
            }
        }

    @Test
    @Config(shadows = [ShadowTransactionalTelecomManager::class])
    fun aCallThatFailsWithLocalNetworkAccessCarriesNoHint() =
        runTest {
            shadowOf(context).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
            assertFalse(failPublicCall().localNetworkHint)
            assertEquals(
                listOf(Triple(VoiceIssueKey.CALL, context.getString(VoiceCallFailure.SERVICE.message), false)),
                shellIssues.state.value.entries
                    .map { Triple(it.key, it.message.english(), it.localNetworkHint) },
            )
        }

    // The panel's X resolves a voice call's problem in the call's own list, which the shell list follows.
    @Test
    @Config(
        shadows = [ShadowTransactionalTelecomManager::class, HostedWebViewFeatures::class, HostedWebViewCompat::class],
    )
    fun dismissingACallsProblemResolvesItInTheCallsList() =
        runTest {
            shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
            var identity: String? = null
            try {
                val id = repository.addService("Saved server", http.url)
                val settings = repository.settings.first { it.activeServiceId == id }
                pages.start()
                val key = ServiceShellKey(id, settings.activeServiceURL)
                val page =
                    pages.state
                        .first { key in it.entries }
                        .entries
                        .getValue(key)
                page.bearerStore.onNavigation(key.url)
                assertTrue(page.bearerStore.receive(Uri.parse(key.url), true, key.url, """{"bearerToken":"fixture"}"""))
                page.updateLoad(WebShellLoadState.Ready)
                identity = owner.request(settings.services.single { it.id == id }, VoiceCallOrigin.DIAL)
                val activity = Any()
                assertTrue(owner.attach(identity, activity))
                owner.start(identity, activity)
                runCurrent()
                assertTrue(
                    "Startup never waited on the frontend: ${startupRecords()}",
                    startupRecords().any { "event=stage_started stage=FRONTEND" in it },
                )
                completeFrontendPreparation(page)
                runCurrent()
                assertNotEquals(VoiceCallStatus.FAILED, owner.state.value.status)
                val call = checkNotNull(owner.session.value).issues
                call.raise(VoiceIssueKey.GATEWAY, gatewayReported("provider detail"))
                runCurrent()
                assertEquals(
                    gatewayReported("provider detail"),
                    shellIssues.state.value.entries
                        .single { it.key == VoiceIssueKey.CALL_GATEWAY }
                        .message,
                )

                owner.dismissIssues(listOf(VoiceIssueKey.CALL_GATEWAY))
                runCurrent()
                assertNull(call.state.value.message(VoiceIssueKey.GATEWAY))
                assertNull(shellIssues.state.value.message(VoiceIssueKey.CALL_GATEWAY))
            } finally {
                owner.cancel(identity)
            }
        }

    // A voice call's local VoiceConversation begins only once LocalModelOwner's worker prepares it. A shell
    // load still in progress holds that worker, so the call's session connects before its conversation begins.
    // The glasses' call takes that path without the redirection role or its service, which a dial needs.
    @Test
    @Config(
        shadows = [ShadowTransactionalTelecomManager::class, HostedWebViewFeatures::class, HostedWebViewCompat::class],
    )
    fun aLocalGlassesCallWaitingForTheShellsModelLoadConnectsOnceTheLoadEndsWithoutTheRedirectionRole() =
        runTest {
            ShadowRoleManager.removeRoleHolder(
                RoleManager.ROLE_CALL_REDIRECTION,
                context.packageName,
                Process.myUserHandle(),
            )
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, DialRedirectionService::class.java),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
            whileALocalCallWaitsForTheShellsModelLoad(VoiceCallOrigin.GLASSES) { callOwner, _, loading ->
                // The shell's load ends; the call's preparation begins its conversation and loads the model.
                // Engine loads and Main hand work to each other, so each round runs what the other queued.
                repeat(MAX_HANDOFF_ROUNDS) {
                    if (callOwner.state.value.status == VoiceCallStatus.CONNECTED) return@repeat
                    check(callOwner.isBusy) { "The call ended while it connected: ${callOwner.state.value}" }
                    loading.advanceUntilIdle()
                    runCurrent()
                }
                assertEquals(VoiceCallStatus.CONNECTED, callOwner.state.value.status)
                advanceTimeBy(1_000)
                runCurrent()
                assertEquals(VoiceCallStatus.CONNECTED, callOwner.state.value.status)
                assertTrue(startupRecords().any { "source=GLASSES event=finished outcome=CONNECTED" in it })
            }
        }

    // Losing the conversation's authority hangs up a call whose session has not begun its conversation yet.
    @Test
    @Config(
        shadows = [ShadowTransactionalTelecomManager::class, HostedWebViewFeatures::class, HostedWebViewCompat::class],
    )
    fun aLocalCallWaitingForTheShellsModelLoadHangsUpWhenItsPageStopsBeingReady() =
        runTest {
            whileALocalCallWaitsForTheShellsModelLoad(VoiceCallOrigin.DIAL) { callOwner, page, _ ->
                page.updateLoad(WebShellLoadState.Loading)
                // The watcher polls every 250 ms.
                advanceTimeBy(1_000)
                runCurrent()
                assertFalse("The call kept waiting: ${callOwner.state.value}", callOwner.isBusy)
            }
        }

    // Starts a local call from [origin] whose session waits while the shell's model load holds the model worker,
    // then runs [then] with the call, its page, the scheduler that runs engine loads, and Main.
    private suspend fun TestScope.whileALocalCallWaitsForTheShellsModelLoad(
        origin: VoiceCallOrigin,
        then: suspend (VoiceCallOwner, ServiceShellSession, TestCoroutineScheduler) -> Unit,
    ) {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        // Engines load on their own scheduler, so a load stays in progress until the test runs it.
        val loading = TestCoroutineScheduler()
        val localModel =
            LocalModelOwner(
                localModelInstallation(ModelDownloadState.Ready(1, true, removalError = null)),
                StandardTestDispatcher(testScheduler),
            ) { LocalLlmEngine(context, { _, _ -> IdleRunner() }, StandardTestDispatcher(loading)) }
        val callOwner = newCallOwner(lazyOf(localModel), lazyOf(glasses), VoiceIssues())
        var identity: String? = null
        try {
            val id = repository.addService("Saved server", http.url)
            repository.updateSavedVoiceSetup(null) {
                it.copy(
                    preference =
                        it.preference.copy(
                            mode = VoiceSetupMode.SEPARATE_STAGES,
                            recognition = SpeechStageLocation.DEVICE,
                            speech = SpeechOutput.DEVICE,
                            languageModel = VoiceLanguageModel.LOCAL_LLM,
                        ),
                )
            }
            val settings =
                repository.settings.first {
                    it.activeServiceId == id && it.voiceSetup.effectiveLanguageModel == VoiceLanguageModel.LOCAL_LLM
                }
            // The shell's idle preparation starts loading the model.
            val shell =
                VoiceConversation(
                    repository,
                    http.settingsClient,
                    pages.catalog,
                    PhoneNotifications(),
                ) {
                    pages.entries
                }
            localModel.select(
                LocalModelSelection(
                    settings.voiceLanguageTag,
                    shell::prepareLocal,
                    { true },
                    settings.localLlmModel,
                ),
            )
            runCurrent()
            assertEquals(LocalModelState.Preparing, localModel.state.value)
            pages.start()
            val key = ServiceShellKey(id, settings.activeServiceURL)
            val page =
                pages.state
                    .first { key in it.entries }
                    .entries
                    .getValue(key)
            page.bearerStore.onNavigation(key.url)
            assertTrue(page.bearerStore.receive(Uri.parse(key.url), true, key.url, """{"bearerToken":"fixture"}"""))
            page.updateLoad(WebShellLoadState.Ready)
            identity = callOwner.request(settings.services.single { it.id == id }, origin)
            val activity = Any()
            assertTrue(callOwner.attach(identity, activity))
            callOwner.start(identity, activity)
            runCurrent()
            assertTrue(
                "Startup never waited on the frontend: ${startupRecords()}",
                startupRecords().any { "event=stage_started stage=FRONTEND" in it },
            )
            completeFrontendPreparation(page)
            runCurrent()
            assertNotEquals(VoiceCallStatus.FAILED, callOwner.state.value.status)
            assertNotNull("The call never built its session", callOwner.session.value)
            // The call's watcher polls every 250 ms while the shell's load holds the model worker. The speech
            // language check, which no recognizer answers, gives up after 10 s and lets voice continue.
            advanceTimeBy(11_000)
            runCurrent()
            assertTrue("The call ended while it connected: ${callOwner.state.value}", callOwner.isBusy)
            assertEquals(VoiceCallStatus.PREPARING, callOwner.state.value.status)
            then(callOwner, page, loading)
        } finally {
            callOwner.cancel(identity)
            callOwner.close()
            localModel.close()
            runCurrent()
            loading.advanceUntilIdle()
            runCurrent()
        }
    }

    // A mute before the call's session exists acts on nothing: the shell would say voice is off.
    @Test
    fun aMuteWhileACallWaitsForItsSessionActsOnNothing() =
        runTest {
            shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
            val firmware = FakeG2Firmware().apply { revision = "Faceclaw/45" }
            val fakeGlasses =
                GlassesOwner(
                    backgroundScope,
                    context,
                    repository,
                    FakeHaloTransport(context),
                    G2Scanner(context),
                    firmware.connector,
                    VoiceIssues(),
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            val callOwner =
                VoiceCallOwner(context, repository, lazyOf(model), lazyOf(pages), lazyOf(fakeGlasses), VoiceIssues())
            try {
                val shell = mutableListOf<GlassesAction>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    fakeGlasses.actions.collect { shell += it }
                }
                fakeGlasses.connect(GlassesDevice.EvenG2(G2_PAIR))
                fakeGlasses.state.first { it.link is GlassesLink.Connected }
                val identity = callOwner.request(server, VoiceCallOrigin.DIAL)
                assertEquals(VoiceCallStatus.WAITING, callOwner.state.value.status)
                firmware.systemInput(G2Side.RIGHT, G2InputEvent.LONG_PRESS, G2InputEvent.SOURCE_RIGHT_TEMPLE)
                runCurrent()
                assertEquals(emptyList<GlassesAction>(), shell)
                assertNull(callOwner.session.value)

                // Without a call, the shell gets it.
                callOwner.cancel(identity)
                firmware.systemInput(G2Side.RIGHT, G2InputEvent.LONG_PRESS, G2InputEvent.SOURCE_RIGHT_TEMPLE)
                runCurrent()
                assertEquals(listOf(GlassesAction.TOGGLE_MUTE), shell)
            } finally {
                callOwner.close()
            }
        }

    // The wake word starts voice and never ends it: heard during a call, it acts on nothing.
    @Test
    fun theWakeWordDuringACallKeepsIt() =
        runTest {
            shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
            val firmware = FakeG2Firmware().apply { revision = "Faceclaw/45" }
            val fakeGlasses =
                GlassesOwner(
                    backgroundScope,
                    context,
                    repository,
                    FakeHaloTransport(context),
                    G2Scanner(context),
                    firmware.connector,
                    VoiceIssues(),
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                )
            val callOwner =
                VoiceCallOwner(context, repository, lazyOf(model), lazyOf(pages), lazyOf(fakeGlasses), VoiceIssues())
            try {
                val shell = mutableListOf<GlassesAction>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    fakeGlasses.actions.collect { shell += it }
                }
                fakeGlasses.connect(GlassesDevice.EvenG2(G2_PAIR))
                fakeGlasses.state.first { it.link is GlassesLink.Connected }
                val identity = callOwner.request(server, VoiceCallOrigin.DIAL)
                firmware.sayWakeWord()
                runCurrent()
                assertEquals(emptyList<GlassesAction>(), shell)
                assertEquals(VoiceCallStatus.WAITING, callOwner.state.value.status)

                // Without a call, the shell gets it.
                callOwner.cancel(identity)
                firmware.sayWakeWord()
                runCurrent()
                assertEquals(listOf(GlassesAction.START_VOICE), shell)
            } finally {
                callOwner.close()
            }
        }

    // The shell's sessions write AUDIO_ROUTE and GATEWAY; only the voice call writes its CALL_ keys.
    @Test
    fun aCallsProblemsStayListedUntilTheCallResolvesThem() =
        runTest {
            val call = VoiceIssues()
            val sessions = MutableStateFlow<VoiceIssues?>(call)
            val shell = VoiceIssues()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { forwardCallIssues(sessions, shell) }
            call.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
            call.raise(VoiceIssueKey.GATEWAY, gatewayReported("provider detail"))
            // A shell session that starts or ends resolves its own keys.
            shell.resolve(VoiceIssueKey.AUDIO_ROUTE, VoiceIssueKey.GATEWAY, VoiceIssueKey.CONNECTION)
            assertEquals(
                listOf(
                    VoiceIssueKey.CALL_AUDIO_ROUTE to userText(R.string.voice_audio_switch_failed),
                    VoiceIssueKey.CALL_GATEWAY to gatewayReported("provider detail"),
                ),
                shell.state.value.entries
                    .map { it.key to it.message },
            )
            // The call resolving its own entry resolves the shell's.
            call.resolve(VoiceIssueKey.GATEWAY)
            assertEquals(
                listOf(VoiceIssueKey.CALL_AUDIO_ROUTE),
                shell.state.value.entries
                    .map { it.key },
            )
            call.resolve(VoiceIssueKey.AUDIO_ROUTE)
            assertEquals(emptyList<VoiceIssue>(), shell.state.value.entries)
            // Each raise is a new occurrence, and an ended call takes its problems with it.
            call.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
            val first =
                shell.state.value.entries
                    .single()
                    .id
            call.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
            assertTrue(
                shell.state.value.entries
                    .single()
                    .id != first,
            )
            sessions.value = null
            assertEquals(emptyList<VoiceIssue>(), shell.state.value.entries)
        }

    private fun startupRecords(): List<String> =
        ShadowLog.getLogsForTag("GoModeVoiceStartup").map { it.msg }.filter {
            "source=DIAL" in it || "source=GLASSES" in it
        }

    private fun newCallOwner(
        localModel: Lazy<LocalModelOwner>,
        glassesOwner: Lazy<GlassesOwner>,
        issues: VoiceIssues,
        gatewayClient: OkHttpClient = http.gatewayClient,
    ) = VoiceCallOwner(
        context,
        repository,
        localModel,
        lazyOf(pages),
        glassesOwner,
        issues,
        http.settingsClient,
        gatewayClient,
    )

    // Saves the fixture service, then loads and signs in its page, whose bootstrap is ready.
    private suspend fun readyPage(): ServiceShellSession {
        val id = repository.addService("Saved server", http.url)
        val settings = repository.settings.first { it.activeServiceId == id }
        pages.start()
        val key = ServiceShellKey(id, settings.activeServiceURL)
        val page =
            pages.state
                .first { key in it.entries }
                .entries
                .getValue(key)
        page.bearerStore.onNavigation(key.url)
        assertTrue(page.bearerStore.receive(Uri.parse(key.url), true, key.url, """{"bearerToken":"fixture"}"""))
        page.updateLoad(WebShellLoadState.Ready)
        page.state.first { it.bootstrap is ServiceBootstrapState.Ready }
        return page
    }

    // Dials the fixture service, whose page Robolectric cannot load, and returns the failed state.
    private suspend fun TestScope.failPublicCall(): VoiceCallState {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
        val id = repository.addService("Saved server", http.url)
        val settings = repository.settings.first { it.activeServiceId == id }
        val identity = owner.request(settings.services.single { it.id == id }, VoiceCallOrigin.DIAL)
        try {
            val activity = Any()
            assertTrue(owner.attach(identity, activity))
            owner.start(identity, activity)
            awaitMain { owner.state.value.status == VoiceCallStatus.FAILED }
            return owner.state.value
        } finally {
            owner.cancel(identity)
        }
    }

    // Core-Telecom hops between the main looper and its own threads.
    private fun TestScope.awaitMain(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            assertTrue("Telecom did not respond", System.nanoTime() < deadline)
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
}

// Serves discovery in test time and holds every gateway request, so startup never proceeds past voice
// discovery on a response the fixture does not model, and otherPaths shows how far it got.
@OptIn(ExperimentalCoroutinesApi::class)
private class DiscoveryOnlyHttp(
    scheduler: TestCoroutineScheduler,
) {
    private val http =
        TestHttp(scheduler) { request ->
            if (request.url.encodedPath == MANIFEST_PATH) 200 to MANIFEST else 503 to ""
        }

    // A .local name qualifies for the local network hint without a lookup.
    val url = "https://service.local/"
    val settingsClient = ServiceSettingsClient(http.client(credentialedHTTPClient))
    val gatewayClient = http.holding(voiceGatewayHTTPClient)
    val otherPaths: List<String>
        get() = (http.requests + http.held).map { it.url.encodedPath }.filter { it != MANIFEST_PATH }

    private companion object {
        const val MANIFEST_PATH = "/.well-known/gomode.json"
        const val MANIFEST =
            """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,"toolGroups":[],
            "voiceGateway":{"required":false,"url":"/"}}}"""
    }
}
