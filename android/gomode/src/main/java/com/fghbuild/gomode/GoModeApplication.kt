// Keeps native shell owners across Activity replacement without initializing unused owners during shutdown.
package com.fghbuild.gomode

import android.app.Activity
import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.util.AtomicFile
import androidx.annotation.VisibleForTesting
import androidx.datastore.preferences.preferencesDataStore
import androidx.work.Configuration
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2ArmConnector
import com.fghbuild.eveng2.G2ArmLink
import com.fghbuild.eveng2.G2GattConnector
import com.fghbuild.eveng2.G2Scanner
import com.fghbuild.gomode.data.LocalLlmModel
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.glasses.bluetoothVoiceConnected
import com.fghbuild.gomode.glasses.followGlassesMicrophone
import com.fghbuild.gomode.glasses.holdProcessWhileLinked
import com.fghbuild.gomode.glasses.showPhoneNotifications
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.sdk.v1.ClientExtensions
import com.fghbuild.gomode.service.LocalNetworkAccess
import com.fghbuild.gomode.service.ServiceIcons
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import com.fghbuild.gomode.voice.CallAudioRoute
import com.fghbuild.gomode.voice.GlassesVoiceOwner
import com.fghbuild.gomode.voice.LocalLlmEngine
import com.fghbuild.gomode.voice.LocalModelDownloads
import com.fghbuild.gomode.voice.LocalModelLoadDiagnostics
import com.fghbuild.gomode.voice.LocalModelOwner
import com.fghbuild.gomode.voice.VoiceAudioInput
import com.fghbuild.gomode.voice.VoiceCallOwner
import com.fghbuild.gomode.voice.VoiceChimes
import com.fghbuild.gomode.voice.VoiceForegrounds
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.ble.HaloConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File

internal val Context.goModeSettingsDataStore by preferencesDataStore(name = "gomode_settings")

class GoModeApplication :
    Application(),
    Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    // The process's lifetime, within which the glasses owner runs; cancelling it ends that owner.
    private val scope = MainScope()

    internal val settingsRepository by lazy { SettingsRepository(goModeSettingsDataStore) }

    // Creates the engine of each local model preparation, which loads real weights. Only instrumentation
    // replaces it; see GoModeTestRunner.
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    @Volatile
    internal var localLlmEngines: (LocalLlmModel) -> LocalLlmEngine = { model -> LocalLlmEngine(this, model = model) }
    private val localModelOwnerDelegate: Lazy<LocalModelOwner> =
        lazy {
            LocalModelOwner(modelDownloads.states) { model -> localLlmEngines(model) }
        }
    internal val localModelOwner by localModelOwnerDelegate
    private val modelDownloadsDelegate: Lazy<LocalModelDownloads> =
        lazy {
            LocalModelDownloads(this) { model ->
                if (localModelOwnerDelegate.isInitialized()) localModelOwner.modelInstalled(model)
            }
        }
    internal val modelDownloads by modelDownloadsDelegate
    private val modelLoadDiagnosticsDelegate = lazy { LocalModelLoadDiagnostics(this) }
    internal val modelLoadDiagnostics by modelLoadDiagnosticsDelegate

    // Each saved service's icon, for its notifications.
    internal val serviceIcons by lazy { ServiceIcons(File(cacheDir, "service-icons")) }

    // Whether Android lets the app reach the local network; see LocalNetworkAccess.
    internal val localNetworkAccess by lazy { LocalNetworkAccess(this) }

    // The shell's voice problems, across sessions and Activities; see VoiceIssues.
    internal val voiceIssues = VoiceIssues()

    // The source every voice session hears, across sessions and Activities.
    internal val voiceAudioInput = VoiceAudioInput()

    // The voice microphone foreground service's lease holder, title, and running instance.
    internal val voiceForegrounds = VoiceForegrounds(this)

    // This process's started Activities; Activity callbacks run on the main thread.
    private var startedActivities = 0
    private val mutableActivityStarted = MutableStateFlow(false)

    // Whether one of this process's Activities is started: only then may it start a microphone foreground service.
    internal val activityStarted: StateFlow<Boolean> = mutableActivityStarted.asStateFlow()

    // Whether a starting call's audio has reached its route; Telecom calls hold it, chimes wait for it.
    internal val callAudioRoute = CallAudioRoute()

    // Voice-mode chimes, which outlive the session that plays them, on the worn glasses' buzzer
    // instead of the phone; see VoiceChimes. Chiming must not create the glasses owner.
    internal val voiceChimes =
        VoiceChimes(awaitCallAudio = callAudioRoute::awaitSettled) {
            glassesDelegate.isInitialized() && glassesOwner.chime(it)
        }

    // The active notifications of the apps the user does not block, which NotificationCaptureService feeds
    // while access lasts.
    internal val phoneNotifications by lazy { PhoneNotifications() }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    startedActivities++
                    mutableActivityStarted.value = true
                }

                override fun onActivityStopped(activity: Activity) {
                    startedActivities--
                    mutableActivityStarted.value = startedActivities > 0
                }

                override fun onActivityCreated(
                    activity: Activity,
                    savedInstanceState: Bundle?,
                ) = Unit

                override fun onActivityResumed(activity: Activity) = Unit

                override fun onActivityPaused(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(
                    activity: Activity,
                    outState: Bundle,
                ) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
        // Recover the last load before settings can initiate another preparation.
        modelLoadDiagnostics
        // TODO: delete this cleanup once the first release tag that contains it is more than 90 days old.
        // Releases before it kept the five newest voice failures in this file; nothing reads or writes it now.
        scope.launch(Dispatchers.IO) { AtomicFile(File(noBackupFilesDir, "voice-errors.json")).delete() }
    }

    internal suspend fun removeLocalModel(model: LocalLlmModel) {
        localModelOwner.removeModel(model) { modelDownloads.removeFiles(model) }
    }

    private val serviceShellOwnerDelegate =
        lazy { ServiceShellOwner(this, settingsRepository, ::connectedGlassesExtensions) }
    internal val serviceShellOwner by serviceShellOwnerDelegate
    private val voiceCallOwnerDelegate =
        lazy {
            VoiceCallOwner(
                this,
                settingsRepository,
                localModelOwnerDelegate,
                serviceShellOwnerDelegate,
                lazy { glassesOwner },
                voiceIssues,
            )
        }
    internal val voiceCallOwner by voiceCallOwnerDelegate

    private class Glasses(
        val owner: GlassesOwner,
        val voice: GlassesVoiceOwner,
    )

    // Bonds and connects Even G2 arms when set; otherwise the platform does. Only instrumentation sets it:
    // pairing with unreachable arms runs on in the platform after its test ends, and Android then shows
    // a toast over whatever runs next.
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    @Volatile
    internal var g2ArmConnector: G2ArmConnector? = null

    // Created at the first read of either owner: no glasses connect before then.
    private val glassesDelegate =
        lazy {
            val owner =
                GlassesOwner(
                    scope,
                    this,
                    settingsRepository,
                    HaloConnection(this),
                    G2Scanner(this),
                    platformOr(G2GattConnector(this)),
                    voiceIssues,
                )
            Glasses(owner, attachGlasses(owner))
        }
    internal val glassesOwner: GlassesOwner get() = glassesDelegate.value.owner

    // Reads g2ArmConnector at each call, since the glasses owner outlives the tests that set it.
    private fun platformOr(platform: G2ArmConnector): G2ArmConnector =
        object : G2ArmConnector {
            override suspend fun bond(arm: G2Arm) = (g2ArmConnector ?: platform).bond(arm)

            override suspend fun connect(
                arm: G2Arm,
                background: Boolean,
            ): G2ArmLink = (g2ArmConnector ?: platform).connect(arm, background)
        }

    internal val glassesVoiceOwner: GlassesVoiceOwner get() = glassesDelegate.value.voice

    /**
     * Makes voice follow [owner]'s microphone, shows the captured apps' new notifications on its glasses
     * while the setting asks for it, holds the process with a foreground service while [owner] runs a link,
     * and returns the owner of the voice its gesture starts while no Activity is started.
     */
    internal fun attachGlasses(owner: GlassesOwner): GlassesVoiceOwner {
        // Sinks meter, duck, and buffer each block off the main thread.
        val streams = CoroutineScope(scope.coroutineContext + Dispatchers.Default)
        scope.launch { followGlassesMicrophone(voiceAudioInput, owner.microphone, streams) }
        scope.launch {
            bluetoothVoiceConnected(
                getSystemService(AudioManager::class.java),
            ).collect(voiceAudioInput::bluetoothConnected)
        }
        scope.launch { holdProcessWhileLinked(this@GoModeApplication, owner) }
        scope.launch { relayPhoneNotifications(owner) }
        return GlassesVoiceOwner(
            this,
            settingsRepository,
            serviceShellOwner,
            owner,
            voiceIssues,
            activityStarted,
            voiceCallOwnerDelegate,
        )
    }

    /**
     * Shows the captured apps' new notifications on [owner]'s glasses while the saved setting asks for it,
     * off until the settings load. Returns only when cancelled.
     */
    internal suspend fun relayPhoneNotifications(owner: GlassesOwner) {
        val on =
            settingsRepository.settings.map { it.loadState == SettingsLoadState.Ready && it.showNotificationsOnGlasses }
        showPhoneNotifications(this, phoneNotifications.notifications, on, owner)
    }

    // An owner that does not exist yet has no glasses connected; reading the glasses must not create one.
    private fun connectedGlassesExtensions(): ClientExtensions? =
        if (glassesDelegate.isInitialized()) glassesOwner.connectedExtensions else null

    // Trimming must not create the shell owner.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (serviceShellOwnerDelegate.isInitialized()) serviceShellOwner.onTrimMemory(level)
    }

    override fun onTerminate() {
        if (modelLoadDiagnosticsDelegate.isInitialized()) modelLoadDiagnostics.close()
        if (voiceCallOwnerDelegate.isInitialized()) voiceCallOwner.close()
        if (glassesDelegate.isInitialized()) glassesVoiceOwner.close()
        if (serviceShellOwnerDelegate.isInitialized()) serviceShellOwner.close()
        if (modelDownloadsDelegate.isInitialized()) modelDownloads.close()
        if (localModelOwnerDelegate.isInitialized()) localModelOwner.close()
        voiceChimes.close()
        scope.cancel()
        super.onTerminate()
    }
}
