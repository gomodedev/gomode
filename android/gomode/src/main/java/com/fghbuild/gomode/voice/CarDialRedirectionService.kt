// Starts native voice for exact server or last-server dials when the user enables call redirection.
//
// The entry point is Android's user-selected call-redirection role. For an exact server or Go Mode
// identifier match, the service launches the ordinary Activity while Telecom's binding permits a
// background Activity, cancels the cellular attempt, and then registers a fresh self-managed call,
// before network or model setup; Bluetooth must know that call before the cancelled attempt's audio
// session asks the car for call audio (CarDialVoiceOwner.request). redirectCall() only targets SIM
// accounts, so it cannot transfer the cellular call into the Core-Telecom session. The callback must
// answer within five seconds, so host discovery, authentication, model loading, and network requests
// cannot delay it.
//
// Ordinary and unrecognized numbers keep their original number and phone account. Emergency routing
// stays with Android. Unavailable local settings never hold up ordinary dialing, and no number
// prefix is intercepted. Matching uses the network number Android supplies: Telecom removes post-
// dial digits first, and only presentation separators are stripped, so extra digits or extensions
// never match. Recognized requests that fail later stay canceled and cannot fall back to a cellular
// attempt. Go Mode's own calls never launch another session.
//
// Immediate handover accepts an early-hangup race. CallRedirectionService provides neither an
// original-call identifier nor a user-disconnect callback, so Android can destroy the managed call
// while redirection is pending and still allow the later Activity launch. isInManagedCall() cannot
// authorize the launch: it requires READ_PHONE_STATE and reports any managed call, including an
// unrelated one. The replacement call is registered before network or model setup, and its Telecom
// disconnect ends startup. The debug CarDialLaunchProbeService and android/car-dial-fixture
// reproduce both locked-screen eligibility and this race.
package com.fghbuild.gomode.voice

import android.content.Intent
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.telecom.CallRedirectionService
import android.telecom.PhoneAccountHandle
import android.util.Log
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.data.MAX_CAR_CALLER_SLOT
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// Disabled by default. Native settings explicitly enable this component before asking
// Android to select Go Mode for call redirection; role ownership is checked by the voice owner.
class CarDialRedirectionService : CallRedirectionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onPlaceCall(
        handle: Uri,
        initialPhoneAccount: PhoneAccountHandle,
        allowInteractiveResponse: Boolean,
    ) {
        val number = carDialNumber(handle)
        if (number == null) {
            placeCallUnmodified()
            return
        }
        val placed = SystemClock.elapsedRealtime()
        val bound = telecomBoundAt(placed, Process.getStartRequestedElapsedRealtime())
        val repository = (application as GoModeApplication).settingsRepository
        scope.launch {
            // Only reserved Go Mode numbers wait for local settings; ordinary numbers above never do.
            // Host discovery and voice setup remain outside this local-storage wait. Loaded settings
            // need no wait: telecomBoundAt also bounds a warm process younger than Telecom's timeout
            // at its start, which leaves no budget once that process is 4 s old.
            val settings =
                repository.settings.value.takeIf { it.loadState != SettingsLoadState.Loading }
                    ?: withTimeoutOrNull(SETTINGS_BUDGET_MS - (placed - bound)) {
                        repository.settings.first { it.loadState != SettingsLoadState.Loading }
                    }
            val loaded = SystemClock.elapsedRealtime()
            if (settings == null) {
                // A saved server's number then passes through to the phone; a cold start can cause it.
                Log.w("GoModeCarDial", "Settings did not load within ${loaded - bound} ms of Telecom's binding")
            }
            when (val target = resolveCarDial(number, settings)) {
                CarDialTarget.Unrecognized -> {
                    placeCallUnmodified()
                }

                CarDialTarget.Unavailable -> {
                    cancelCall()
                }

                is CarDialTarget.Server -> {
                    val server = target.server
                    val owner = (application as GoModeApplication).carDialVoiceOwner
                    val identity = owner.request(server, VoiceCallOrigin.DIAL)
                    var launched = false
                    if (identity != null) {
                        // Accepted race: Android exposes no original-call identity or hang-up
                        // callback here. A user can cancel that dial before this launch and
                        // still see Go Mode start. Launch the native surface while Telecom's
                        // binding grants background Activity eligibility; cancelCall unbinds.
                        // The replacement call is registered before network/auth/model work.
                        try {
                            startActivity(
                                Intent(this@CarDialRedirectionService, MainActivity::class.java)
                                    .putExtra(MainActivity.EXTRA_CAR_REQUEST, identity)
                                    .addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                                    ),
                            )
                            launched = true
                        } catch (error: android.content.ActivityNotFoundException) {
                            Log.w("GoModeCarDial", "Native call surface unavailable", error)
                        } catch (error: SecurityException) {
                            Log.w("GoModeCarDial", "Native call surface launch rejected", error)
                        }
                    }
                    // Cancellation is final: later voice setup must never retry this through a SIM.
                    // It answers Telecom first; the failed request's cleanup can wait.
                    cancelCall()
                    if (identity != null && !launched) owner.cancel(identity)
                }
            }
            val answered = SystemClock.elapsedRealtime()
            Log.i(
                "GoModeCarDial",
                "Answered Telecom ${answered - bound} ms after its binding: settings ${loaded - placed} ms, " +
                    "then ${answered - loaded} ms",
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

// Telecom's user-defined redirection timeout, which starts when it binds this service: AOSP
// Timeouts.getUserDefinedCallRedirectionTimeoutMillis and CallRedirectionProcessor.
private const val TELECOM_TIMEOUT_MS = 5_000L

// How long after Telecom's binding a reserved number waits for local settings; the rest of
// TELECOM_TIMEOUT_MS covers the launch and the answer.
private const val SETTINGS_BUDGET_MS = 4_000L

/**
 * When Telecom bound this service, at the latest, given the [placed] callback time and this process's
 * [processStartRequested] time. Telecom calls
 * onPlaceCall as soon as a warm process binds, but a cold start runs first: on a CI emulator it
 * took 2.2 s. A process younger than Telecom's timeout may have started for this binding, so its
 * start request bounds the binding; an older process was bound just before [placed].
 */
internal fun telecomBoundAt(
    placed: Long,
    processStartRequested: Long,
): Long = if (placed - processStartRequested < TELECOM_TIMEOUT_MS) processStartRequested else placed

internal sealed interface CarDialTarget {
    data object Unrecognized : CarDialTarget

    data object Unavailable : CarDialTarget

    data class Server(
        val server: ServiceInstance,
    ) : CarDialTarget
}

internal fun carDialNumber(handle: Uri): String? {
    // Telecom supplies its formatted network number, with post-dial digits already removed:
    // AOSP CallRedirectionProcessorHelper.formatNumberForRedirection. Exactness applies to
    // that callback-visible number; the raw keypad string is unavailable to this service.
    if (handle.scheme != "tel" || handle.fragment != null) return null
    val raw = handle.schemeSpecificPart
    // Only presentation separators are removable. Letters, extensions, pauses, suffixes,
    // alternate schemes, and control characters must not turn into a saved identifier.
    if (raw.any { it !in "+0123456789 ()-." }) return null
    val number = raw.filter { it in "+0123456789" }
    return number.takeIf { candidate ->
        candidate == GO_MODE_CAR_NUMBER || (1..MAX_CAR_CALLER_SLOT).any { carCallerNumber(it) == candidate }
    }
}

internal fun resolveCarDial(
    number: String,
    settings: SettingsState?,
): CarDialTarget {
    val generic = number == GO_MODE_CAR_NUMBER
    if (settings?.loadState != SettingsLoadState.Ready) {
        return if (generic) CarDialTarget.Unavailable else CarDialTarget.Unrecognized
    }
    val matches =
        settings.services.filter {
            it.id.isNotBlank() &&
                if (generic) {
                    it.id == settings.activeServiceId
                } else {
                    settings.carCallerSlots[it.id]?.let(::carCallerNumber) == number
                }
        }
    return when {
        matches.size == 1 -> CarDialTarget.Server(matches.single())
        generic -> CarDialTarget.Unavailable
        else -> CarDialTarget.Unrecognized
    }
}
