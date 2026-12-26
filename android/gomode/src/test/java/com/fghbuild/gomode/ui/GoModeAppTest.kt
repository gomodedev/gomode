// Unit tests for Go Mode shell recovery and voice account changes.
package com.fghbuild.gomode.ui

import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsState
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
            issues.raise(VoiceIssueKey.AUDIO_ROUTE, "Could not switch audio device")
            states.value = states.value.copy(audioSwitching = false)
            assertFalse(confirmation.await())
            assertEquals("Could not switch audio device", issues.state.value.message(VoiceIssueKey.AUDIO_ROUTE))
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

    @Test
    fun bootstrapFailureTakesPriorityOverWebFailure() {
        val recovery =
            shellRecoveryState(
                bootstrapError = "Unsupported service version.",
                webLoadState = WebShellLoadState.Failed("The service took too long to respond."),
                bootstrapFailure = null,
                bootstrapUnreached = false,
                localNetworkHint = null,
            )

        assertEquals(
            ShellRecoveryState(
                title = "Could not use service",
                message = "Unsupported service version.",
                retryTarget = ShellRecoveryRetryTarget.BOOTSTRAP,
            ),
            recovery,
        )
    }

    @Test
    fun completedManifestFailureOffersRetryEvenWhenTheHostedPageLoaded() {
        val recovery =
            shellRecoveryState(
                bootstrapError = null,
                webLoadState = WebShellLoadState.Ready,
                bootstrapFailure = "Could not fetch service settings: offline",
                bootstrapUnreached = false,
                localNetworkHint = null,
            )
        assertEquals(ShellRecoveryRetryTarget.BOOTSTRAP, recovery?.retryTarget)
        assertEquals("Could not fetch service settings: offline", recovery?.message)
    }

    @Test
    fun webFailureOffersServiceRetryAndMarksVoiceUnavailable() {
        val recovery =
            shellRecoveryState(
                bootstrapError = null,
                webLoadState = WebShellLoadState.Failed("The service took too long to respond."),
                bootstrapFailure = null,
                bootstrapUnreached = false,
                localNetworkHint = null,
            )

        assertEquals(
            ShellRecoveryState(
                title = "Could not load service",
                message = "The service took too long to respond.",
                retryTarget = ShellRecoveryRetryTarget.WEB,
            ),
            recovery,
        )
    }

    @Test
    fun webReconnectSuppressesCompetingActions() {
        val recovery =
            shellRecoveryState(
                bootstrapError = null,
                webLoadState = WebShellLoadState.Reconnecting,
                bootstrapFailure = null,
                bootstrapUnreached = false,
                localNetworkHint = null,
            )

        assertEquals(
            ShellRecoveryState(
                title = "Reconnecting to service",
                message = "Go Mode keeps trying to reach the service.",
                retryTarget = null,
            ),
            recovery,
        )
    }

    @Test
    fun unsupportedWebViewRequiresUpdateInsteadOfOfferingAnIneffectiveReload() {
        val recovery =
            shellRecoveryState(
                bootstrapError = null,
                webLoadState = WebShellLoadState.Failed("Update Android System WebView.", canRetry = false),
                bootstrapFailure = null,
                bootstrapUnreached = false,
                localNetworkHint = null,
            )
        assertEquals("Update Android System WebView.", recovery?.message)
        assertNull(recovery?.retryTarget)
    }

    @Test
    fun whileLocalNetworkAccessIsMissingAFailureCarriesTheHint() {
        val hint = "If this service is on your local network, allow Nearby devices."
        assertEquals(
            ShellRecoveryState(
                title = "Could not load service",
                message = "net::ERR_CONNECTION_TIMED_OUT",
                retryTarget = ShellRecoveryRetryTarget.WEB,
                localNetworkHint = hint,
            ),
            shellRecoveryState(
                bootstrapError = null,
                webLoadState = WebShellLoadState.Failed("net::ERR_CONNECTION_TIMED_OUT", networkFailure = true),
                bootstrapFailure = null,
                bootstrapUnreached = false,
                localNetworkHint = hint,
            ),
        )
        // A failure that a grant cannot fix gets no hint.
        assertNull(
            shellRecoveryState(
                bootstrapError = null,
                webLoadState = WebShellLoadState.Ready,
                bootstrapFailure = "HTTP 503",
                bootstrapUnreached = false,
                localNetworkHint = hint,
            )?.localNetworkHint,
        )
        // The hint adds nothing where nothing failed.
        assertNull(
            shellRecoveryState(
                bootstrapError = null,
                webLoadState = WebShellLoadState.Ready,
                bootstrapFailure = null,
                bootstrapUnreached = false,
                localNetworkHint = hint,
            ),
        )
    }

    // Only a failure that got no response may be a block: not one that answered, nor a WebView error that is not a
    // network error.
    @Test
    fun onlyAFailureThatGotNoResponseMayBeALocalNetworkBlock() {
        val bootstraps =
            listOf(
                ServiceBootstrapState.Unvalidated("failed to connect", transient = true, noResponse = true) to true,
                ServiceBootstrapState.Unvalidated("HTTP 503", transient = true) to false,
                ServiceBootstrapState.Error("Invalid service URL") to false,
                null to false,
            )
        for ((bootstrap, expected) in bootstraps) {
            assertEquals("$bootstrap", expected, bootstrap.mayBeLocalNetworkBlock())
        }
        val loads =
            listOf(
                WebShellLoadState.Failed("net::ERR_CONNECTION_TIMED_OUT", networkFailure = true) to true,
                WebShellLoadState.Failed("net::ERR_CERT_AUTHORITY_INVALID") to false,
                WebShellLoadState.Reconnecting to true,
                WebShellLoadState.Ready to false,
            )
        for ((load, expected) in loads) {
            assertEquals("$load", expected, load.mayBeLocalNetworkBlock())
        }
    }

    @Test
    fun readyServiceAndWebViewNeedNoRecoveryStrip() {
        assertNull(
            shellRecoveryState(
                bootstrapError = null,
                webLoadState = WebShellLoadState.Ready,
                bootstrapFailure = null,
                bootstrapUnreached = false,
                localNetworkHint = null,
            ),
        )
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
        assertNull(serviceRetryTarget(discarded, authReady = false, readiness = ServiceReadiness.NOT_LOADED))
        assertNull(serviceRetryTarget(ServiceShellState(bootstrap = ready), authReady = false, readiness = null))
        assertEquals(
            ServiceRetryTarget.PAGE,
            serviceRetryTarget(
                ServiceShellState(bootstrap = ready, load = WebShellLoadState.Failed("offline"), pageRequested = true),
                authReady = false,
                readiness = ServiceReadiness.WAITING_FOR_PAGE,
            ),
        )
    }
}
