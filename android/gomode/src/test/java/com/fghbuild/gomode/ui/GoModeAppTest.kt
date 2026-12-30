// Unit tests for Go Mode shell recovery and voice account changes.
package com.fghbuild.gomode.ui

import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.errors.ErrorDescription
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.sdk.v1.Settings
import com.fghbuild.gomode.sdk.v1.VoiceGatewaySettings
import com.fghbuild.gomode.sdk.v1.WebShellSettings
import com.fghbuild.gomode.service.ServiceReadiness
import com.fghbuild.gomode.ui.web.ServiceShellState
import com.fghbuild.gomode.ui.web.WebShellLoadState
import com.fghbuild.gomode.voice.AudioDevice
import com.fghbuild.gomode.voice.VoiceIssueKey
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.gomode.voice.VoiceState
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoModeAppTest {
    @Test
    fun bluetoothWinsAtStartupAndOnArrivalButAllowsAManualSpeakerChoice() =
        runTest {
            val speaker = AudioDevice(1, 2, "Speaker")
            val bluetooth = AudioDevice(2, 7, "Car")
            val states =
                MutableStateFlow(
                    VoiceState(
                        connected = true,
                        availableDevices = listOf(speaker, bluetooth),
                        selectedDeviceId = 1,
                    ),
                )
            assertEquals(2, preferredVoiceAudioDevice(states, audioSettings(2), emptySet()))
            assertEquals(2, preferredVoiceAudioDevice(states, audioSettings(2), setOf(1)))
            assertNull(preferredVoiceAudioDevice(states, audioSettings(2), setOf(1, 2)))
            states.value = states.value.copy(availableDevices = listOf(speaker, AudioDevice(3, 26, "LE headset")))
            assertEquals(3, preferredVoiceAudioDevice(states, audioSettings(2), setOf(1, 2)))
        }

    @Test
    fun savedOutputUsesCurrentCallIdsAndLeavesUnavailableRoutesAlone() =
        runTest {
            val states =
                MutableStateFlow(
                    VoiceState(
                        connected = true,
                        availableDevices = listOf(AudioDevice(41, 2, "Speaker"), AudioDevice(42, 1, "Earpiece")),
                        selectedDeviceId = 41,
                    ),
                )
            assertEquals(42, preferredVoiceAudioDevice(states, audioSettings(1), emptySet()))
            assertNull(preferredVoiceAudioDevice(states, audioSettings(2), emptySet()))
            assertNull(preferredVoiceAudioDevice(states, audioSettings(7), emptySet()))
            assertNull(preferredVoiceAudioDevice(states, audioSettings(null), emptySet()))
            states.value = states.value.copy(connected = false)
            assertEquals(42, preferredVoiceAudioDevice(states, audioSettings(1), emptySet()))
            states.value =
                states.value.copy(connected = true, availableDevices = listOf(AudioDevice(99, 1, "Earpiece")))
            assertEquals(99, preferredVoiceAudioDevice(states, audioSettings(1), emptySet()))
        }

    @Test
    fun restoredEndpointWaitsForAnOutstandingSwitch() =
        runTest {
            val states =
                MutableStateFlow(
                    VoiceState(connected = true, audioSwitching = true, selectedDeviceId = 41),
                )
            val selection = async { preferredVoiceAudioDevice(states, audioSettings(1), emptySet()) }
            yield()
            assertFalse(selection.isCompleted)
            states.value = states.value.copy(availableDevices = listOf(AudioDevice(99, 1, "Earpiece")))
            yield()
            assertFalse(selection.isCompleted)
            states.value = states.value.copy(audioSwitching = false)
            assertEquals(99, selection.await())
        }

    @Test
    fun failedExplicitSwitchDoesNotBecomeASavedPreference() =
        runTest {
            val states =
                MutableStateFlow(
                    VoiceState(connected = true, audioSwitching = true, selectedDeviceId = 41),
                )
            val issues = VoiceIssues()
            val confirmation = async { awaitVoiceAudioSelection(states, issues.state, 42) }
            yield()
            assertFalse(confirmation.isCompleted)
            issues.raise(VoiceIssueKey.AUDIO_ROUTE, userText(R.string.voice_audio_switch_failed))
            states.value = states.value.copy(audioSwitching = false)
            assertFalse(confirmation.await())
            assertEquals(
                userText(R.string.voice_audio_switch_failed),
                issues.state.value.message(VoiceIssueKey.AUDIO_ROUTE),
            )
            issues.resolve(VoiceIssueKey.AUDIO_ROUTE)
            states.value = states.value.copy(selectedDeviceId = 42)
            assertTrue(awaitVoiceAudioSelection(states, issues.state, 42))
            assertNull(
                preferredVoiceAudioDevice(
                    MutableStateFlow(states.value.copy(availableDevices = listOf(AudioDevice(42, 1, "Earpiece")))),
                    audioSettings(1),
                    emptySet(),
                ),
            )
            assertTrue(
                awaitVoiceAudioSelection(MutableStateFlow(states.value.copy(connected = false)), issues.state, 42),
            )
        }

    @Test
    fun savedAudioPreferenceWaitsForSettingsWhenEndpointsArriveFirst() =
        runTest {
            val states =
                MutableStateFlow(
                    VoiceState(
                        availableDevices = listOf(AudioDevice(41, 2, "Speaker"), AudioDevice(42, 1, "Earpiece")),
                        selectedDeviceId = 41,
                    ),
                )
            val settings = MutableStateFlow(SettingsState())
            val selection = async { preferredVoiceAudioDevice(states, settings, emptySet()) }
            yield()
            assertFalse(selection.isCompleted)
            settings.value = SettingsState(voiceAudioDeviceType = 1, loadState = SettingsLoadState.Ready)
            assertEquals(42, selection.await())
            states.value = states.value.copy(selectedDeviceId = 42)
            settings.value = settings.value.copy(voiceAudioDeviceType = 2)
            assertEquals(41, preferredVoiceAudioDevice(states, settings, setOf(41, 42)))
        }

    private fun audioSettings(type: Int?) =
        MutableStateFlow(
            SettingsState(voiceAudioDeviceType = type, loadState = SettingsLoadState.Ready),
        )

    private val unreachable = ErrorDescription(ErrorCause.NETWORK, "failed to connect after 10000ms")

    // The card states the failure the service's card in Settings states: the page's, then the voice settings'.
    @Test
    fun theCardStatesTheFailureTheServiceCardStates() {
        val page = ErrorDescription(ErrorCause.CERTIFICATE, "certificate expired")
        val state =
            ServiceShellState(
                bootstrap = ServiceBootstrapState.Unvalidated(unreachable, transient = true),
                load = WebShellLoadState.Failed(page),
            )
        assertEquals(page, state.failure)
        assertEquals(
            ShellRecoveryState(
                summary = page.serviceText(),
                failure = page,
                retryTarget = ShellRecoveryRetryTarget.WEB,
                pageFailed = true,
            ),
            shellRecoveryState(state, networkAvailable = true, localNetworkHint = true),
        )
        // Without a page failure, the voice settings' failure retries the voice settings and keeps the page shown.
        val bootstrap = shellRecoveryState(state.copy(load = WebShellLoadState.Ready), true, false)
        assertEquals(ShellRecoveryRetryTarget.BOOTSTRAP, bootstrap?.retryTarget)
        assertEquals(false, bootstrap?.pageFailed)
    }

    // Retry shows only where it can succeed: not for a fix in Settings, a WebView update, or a network Go Mode awaits.
    @Test
    fun retryShowsOnlyForACauseARetryCanClear() {
        val cases =
            listOf(
                ServiceBootstrapState.Error(ErrorDescription(ErrorCause.INCOMPATIBLE)) to
                    ShellRecoveryRetryTarget.BOOTSTRAP,
                ServiceBootstrapState.Unvalidated(ErrorDescription(ErrorCause.CERTIFICATE)) to
                    ShellRecoveryRetryTarget.BOOTSTRAP,
                ServiceBootstrapState.Error(ErrorDescription(ErrorCause.INVALID_ADDRESS)) to null,
                ServiceBootstrapState.Unvalidated(ErrorDescription(ErrorCause.SERVER, "HTTP 503")) to
                    ShellRecoveryRetryTarget.BOOTSTRAP,
            )
        for ((bootstrap, target) in cases) {
            val recovery = shellRecoveryState(ServiceShellState(bootstrap, WebShellLoadState.Ready), true, false)
            assertEquals("$bootstrap", target, recovery?.retryTarget)
        }
        val outdated = WebShellLoadState.Failed(ErrorDescription(ErrorCause.WEBVIEW_OUTDATED))
        assertNull(shellRecoveryState(ServiceShellState(load = outdated), true, false)?.retryTarget)
        val stopped = WebShellLoadState.Failed(ErrorDescription(ErrorCause.PAGE_STOPPED))
        assertEquals(
            ShellRecoveryRetryTarget.WEB,
            shellRecoveryState(ServiceShellState(load = stopped), true, false)?.retryTarget,
        )
        // Without a network, the unreachable service is the missing network, which Go Mode awaits by itself.
        val offline =
            shellRecoveryState(
                ServiceShellState(ServiceBootstrapState.Unvalidated(unreachable), WebShellLoadState.Ready),
                false,
                false,
            )
        assertEquals(ErrorCause.OFFLINE, offline?.failure?.cause)
        assertNull(offline?.retryTarget)
    }

    @Test
    fun webReconnectSuppressesCompetingActions() {
        val recovery =
            shellRecoveryState(ServiceShellState(load = WebShellLoadState.Reconnecting), true, false)
        assertEquals(
            ShellRecoveryState(
                summary = userText(R.string.state_reconnecting_progress),
                failure = null,
                retryTarget = null,
            ),
            recovery,
        )
    }

    @Test
    fun aSuspectedServicesFailureCarriesTheHint() {
        val failed = WebShellLoadState.Failed(unreachable, networkFailure = true)
        assertEquals(
            true,
            shellRecoveryState(ServiceShellState(load = failed), true, true)?.localNetworkHint,
        )
        // A shown failure that a grant cannot fix gets no hint.
        val answered = WebShellLoadState.Failed(ErrorDescription(ErrorCause.SERVER, "HTTP 503"))
        assertEquals(false, shellRecoveryState(ServiceShellState(load = answered), true, true)?.localNetworkHint)
        // The hint adds nothing where nothing failed.
        assertNull(shellRecoveryState(ServiceShellState(load = WebShellLoadState.Ready), true, true))
    }

    // Only a failure that got no response may be a block: not one that answered, a certificate problem, nor a
    // WebView error that is not a network error.
    @Test
    fun onlyAFailureThatGotNoResponseMayBeALocalNetworkBlock() {
        val bootstraps =
            listOf(
                ServiceBootstrapState.Unvalidated(unreachable, transient = true) to true,
                ServiceBootstrapState.Unvalidated(
                    ErrorDescription(ErrorCause.SERVER),
                    transient = true,
                ) to false,
                ServiceBootstrapState.Unvalidated(ErrorDescription(ErrorCause.CERTIFICATE), transient = true) to false,
                ServiceBootstrapState.Error(ErrorDescription(ErrorCause.INVALID_ADDRESS)) to false,
                null to false,
            )
        for ((bootstrap, expected) in bootstraps) {
            assertEquals("$bootstrap", expected, bootstrap.mayBeLocalNetworkBlock())
        }
        val loads =
            listOf(
                WebShellLoadState.Failed(unreachable, networkFailure = true) to true,
                WebShellLoadState.Failed(ErrorDescription(ErrorCause.CERTIFICATE)) to false,
                WebShellLoadState.Reconnecting to true,
                WebShellLoadState.Ready to false,
            )
        for ((load, expected) in loads) {
            assertEquals("$load", expected, load.mayBeLocalNetworkBlock())
        }
    }

    @Test
    fun settingsOffersNoButtonForAPageThatLoadsWhenItsServerIsSelected() {
        val ready =
            ServiceBootstrapState.Ready(
                Settings(
                    service = "generic",
                    apiVersion = 1,
                    webShell = WebShellSettings(3, emptyList(), VoiceGatewaySettings(required = false)),
                ),
            )
        val discarded = ServiceShellState(bootstrap = ready, load = WebShellLoadState.Discarded)
        assertNull(serviceRetryTarget(discarded, null, authReady = false, readiness = ServiceReadiness.NOT_LOADED))
        assertNull(serviceRetryTarget(ServiceShellState(bootstrap = ready), null, authReady = false, readiness = null))
        val failed =
            ServiceShellState(bootstrap = ready, load = WebShellLoadState.Failed(unreachable), pageRequested = true)
        assertEquals(
            ServiceRetryTarget.PAGE,
            serviceRetryTarget(
                failed,
                failed.failure,
                authReady = false,
                readiness = ServiceReadiness.WAITING_FOR_PAGE,
            ),
        )
        // The card hides Retry for a cause a retry cannot clear, such as the missing network.
        assertNull(
            serviceRetryTarget(
                failed,
                failed.failure?.onNetwork(available = false),
                authReady = false,
                readiness = ServiceReadiness.RECONNECTING,
            ),
        )
    }
}
