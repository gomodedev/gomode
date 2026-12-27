// Tests Telecom call disconnect callbacks and starting-endpoint fallback.
package com.fghbuild.gomode.voice

import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.os.ParcelUuid
import android.telecom.CallControlCallback
import android.telecom.CallEndpoint
import android.telecom.DisconnectCause
import android.telecom.TelecomManager
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.errors.UserText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.AudioDeviceInfoBuilder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowTransactionalTelecomManager::class])
class TelecomCallControllerTest {
    private val context = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Main.immediate)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun yieldingToAnotherCallReportsWhyVoiceEnded() {
        assertEquals(listOf(VOICE_CALL_PREEMPTED_ERROR), endCall { it.onSetInactive {} })
    }

    @Test
    fun telecomHangUpEndsVoiceWithoutAnError() {
        val ended = endCall { it.onDisconnect(DisconnectCause(DisconnectCause.LOCAL)) {} }
        assertEquals(listOf<UserText?>(null), ended)
    }

    @Test
    fun missingInitialTelecomEndpointsFallBackToStartingEndpointsUntilLiveUpdatesArrive() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
        val audio = context.getSystemService(AudioManager::class.java)
        val shadowAudio = shadowOf(audio)
        // Start with no communication devices so start() enters activeCall before starting endpoints arrive,
        // matching the cold-start race where Telecom drops initial endpoint callbacks.
        shadowAudio.setAvailableCommunicationDevices(emptyList())
        val telecom =
            Shadow.extract<ShadowTransactionalTelecomManager>(context.getSystemService(TelecomManager::class.java))
        telecom.emitInitialEndpoints = false

        val controller = TelecomCallController(context, onTelecomEnded = {})
        try {
            var started: Boolean? = null
            scope.launch { started = controller.start("Fixture", null) {} }
            // Core-Telecom waits 2s on the main looper for Telecom's initial endpoints before
            // entering addCall's block; advance Robolectric's looper clock so that timeout fires.
            idleUntil(advanceClockMs = 100) { started != null }
            assertEquals(true, started)
            assertTrue(
                controller.audioState.value.devices
                    .isEmpty(),
            )

            val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
            val earpiece = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE).build()
            shadowAudio.addAvailableCommunicationDevice(speaker, true)
            shadowAudio.addAvailableCommunicationDevice(earpiece, true)
            idleUntil { controller.audioState.value.devices.size == 2 }

            val fallbackDevices = controller.audioState.value.devices
            val speakerDevice = fallbackDevices.single { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            val earpieceDevice = fallbackDevices.single { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            assertEquals(speakerDevice.id, controller.audioState.value.selectedDeviceId)

            controller.selectAudioDevice(earpieceDevice.id)
            idleUntil {
                !controller.audioState.value.switching &&
                    controller.audioState.value.selectedDeviceId == earpieceDevice.id
            }
            assertTrue(
                "Expected requestCallEndpointChange in ${telecom.controlRequests}",
                telecom.controlRequests.contains("requestCallEndpointChange"),
            )

            val liveSpeaker = CallEndpoint("Speaker", CallEndpoint.TYPE_SPEAKER, ParcelUuid(UUID.randomUUID()))
            val liveEarpiece = CallEndpoint("Earpiece", CallEndpoint.TYPE_EARPIECE, ParcelUuid(UUID.randomUUID()))
            telecom.eventCallbacks.single().apply {
                onAvailableCallEndpointsChanged(listOf(liveEarpiece, liveSpeaker))
                onCallEndpointChanged(liveSpeaker)
            }
            idleUntil { controller.audioState.value.selectedDeviceId == speakerDevice.id }
            assertEquals(
                setOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                controller.audioState.value.devices
                    .map { it.type }
                    .toSet(),
            )
            assertEquals(
                fallbackDevices.map { it.id }.toSet(),
                controller.audioState.value.devices
                    .map { it.id }
                    .toSet(),
            )
        } finally {
            controller.close()
            idleUntil(advanceClockMs = 50) {
                controller.audioState.value.devices
                    .isEmpty()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun oneSidedLateTelecomCallbacksUpdateSelectionAndDevicesIndependently() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
        val audio = context.getSystemService(AudioManager::class.java)
        val shadowAudio = shadowOf(audio)
        shadowAudio.setAvailableCommunicationDevices(emptyList())
        val telecom =
            Shadow.extract<ShadowTransactionalTelecomManager>(context.getSystemService(TelecomManager::class.java))
        telecom.emitInitialEndpoints = false

        val controller = TelecomCallController(context, onTelecomEnded = {})
        try {
            var started: Boolean? = null
            scope.launch { started = controller.start("Fixture", null) {} }
            idleUntil(advanceClockMs = 100) { started != null }
            assertEquals(true, started)

            val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
            shadowAudio.addAvailableCommunicationDevice(speaker, true)
            idleUntil { controller.audioState.value.devices.size == 1 }

            // Only currentCallEndpoint arrives (no availableEndpoints): external route change must still apply.
            val headset = CallEndpoint("Car BT", CallEndpoint.TYPE_BLUETOOTH, ParcelUuid(UUID.randomUUID()))
            telecom.eventCallbacks.single().onCallEndpointChanged(headset)
            idleUntil {
                controller.audioState.value.devices
                    .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            }
            val headsetDevice =
                controller.audioState.value.devices
                    .single { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            assertEquals(headsetDevice.id, controller.audioState.value.selectedDeviceId)
            assertEquals(
                setOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
                controller.audioState.value.devices
                    .map { it.type }
                    .toSet(),
            )
        } finally {
            controller.close()
            idleUntil(advanceClockMs = 50) {
                controller.audioState.value.devices
                    .isEmpty()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }

        // Now verify the opposite one-sided callback: only availableEndpoints arrives without currentCallEndpoint.
        shadowAudio.setAvailableCommunicationDevices(emptyList())
        val second = TelecomCallController(context, onTelecomEnded = {})
        try {
            var started: Boolean? = null
            scope.launch { started = second.start("Fixture", null) {} }
            idleUntil(advanceClockMs = 100) { started != null }
            assertEquals(true, started)

            val wired = CallEndpoint("Wired", CallEndpoint.TYPE_WIRED_HEADSET, ParcelUuid(UUID.randomUUID()))
            val liveSpeaker = CallEndpoint("Speaker", CallEndpoint.TYPE_SPEAKER, ParcelUuid(UUID.randomUUID()))
            telecom.eventCallbacks.last().onAvailableCallEndpointsChanged(listOf(wired, liveSpeaker))
            idleUntil { second.audioState.value.devices.size == 2 }
            val speakerDevice =
                second.audioState.value.devices
                    .single { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            assertEquals(speakerDevice.id, second.audioState.value.selectedDeviceId)
            assertEquals(
                setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                second.audioState.value.devices
                    .map { it.type }
                    .toSet(),
            )
        } finally {
            second.close()
            idleUntil(advanceClockMs = 50) {
                second.audioState.value.devices
                    .isEmpty()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    // Phone chimes wait until Android plays the call's audio on Telecom's endpoint: here, the earpiece
    // that the Telecom fixture reports, with MODE_IN_COMMUNICATION.
    @Test
    fun aStartingCallHoldsPhoneChimesUntilItsAudioPlaysOnTelecomsEndpoint() {
        val audio = context.getSystemService(AudioManager::class.java)
        val earpiece = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE).build()
        shadowOf(audio).setAvailableCommunicationDevices(listOf(earpiece))
        val (controller, settled) = startHeldCall()
        try {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            idleUntil(advanceClockMs = 100) { controller.audioState.value.selectedDeviceId != null }
            assertFalse(settled())
            // Robolectric's setCommunicationDevice does not notify listeners, as Android does.
            shadowOf(audio).callOnCommunicationDeviceChangedListeners(earpiece)
            idleUntil { settled() }
        } finally {
            controller.close()
        }
    }

    @Test
    fun endingACallReleasesItsChimeHold() {
        val (controller, settled) = startHeldCall()
        try {
            controller.endLocal {}
            idleUntil { settled() }
        } finally {
            controller.close()
        }
    }

    // A route that never settles must not mute the call's notes.
    @Test
    fun aCallReleasesItsChimeHoldAtItsLimit() {
        val (controller, settled) = startHeldCall()
        try {
            idleUntil(advanceClockMs = 500) { settled() }
        } finally {
            controller.close()
        }
    }

    // startHeldCall starts a call and returns it with whether phone chimes may play.
    private fun startHeldCall(): Pair<TelecomCallController, () -> Boolean> {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
        val controller = TelecomCallController(context, onTelecomEnded = {})
        var started: Boolean? = null
        scope.launch { started = controller.start("Fixture", null) {} }
        idleUntil { started != null }
        assertEquals(true, started)
        var settled = false
        scope.launch {
            (context as GoModeApplication).callAudioRoute.awaitSettled()
            settled = true
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(settled)
        return controller to { settled }
    }

    // endCall starts a call, lets Telecom end it through request, and returns the session's callbacks.
    private fun endCall(request: (CallControlCallback) -> Unit): List<UserText?> {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELECOM, true)
        val controller = TelecomCallController(context, onTelecomEnded = {})
        val ended = mutableListOf<UserText?>()
        var started: Boolean? = null
        scope.launch { started = controller.start("Fixture", null) { ended += it } }
        idleUntil { started != null }
        assertEquals(true, started)
        val telecom =
            Shadow.extract<ShadowTransactionalTelecomManager>(context.getSystemService(TelecomManager::class.java))
        request(telecom.controlCallbacks.single())
        idleUntil { ended.isNotEmpty() }
        return ended
    }

    // Core-Telecom hops between the main looper and its own threads.
    private fun idleUntil(
        advanceClockMs: Long = 0,
        done: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            assertTrue("Telecom did not respond", System.nanoTime() < deadline)
            if (advanceClockMs > 0) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(advanceClockMs))
            } else {
                shadowOf(Looper.getMainLooper()).idle()
            }
            Thread.sleep(10)
        }
    }
}
