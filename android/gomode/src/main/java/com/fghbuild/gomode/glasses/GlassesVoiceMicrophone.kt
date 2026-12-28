// Offers the worn glasses' microphone to voice, and reports whether a Bluetooth headset or speaker is connected.
//
// followGlassesMicrophone feeds VoiceAudioInput, which selects the source (VoiceAudioSource.kt). It offers
// a new GlassesMicrophoneStream for each connection that offers a microphone and whose glasses are not
// known to be off the head, and withdraws it when the wearer takes them off or that connection ends:
// glasses off the head hear the wearer poorly, and their microphone streams over Bluetooth for as long as
// it runs. bluetoothVoiceConnected reports whether a Bluetooth voice device (isBluetoothVoiceDevice) is
// connected, which the automatic choice prefers; GoModeApplication feeds it to VoiceAudioInput. A
// reconnection offers a new microphone. Voice readers already running switch under a running recognizer or
// peer connection (VoiceAudioSource.kt). It also reports whether the glasses are connected, worn or not: taking
// them off moves voice to the phone, while their disconnection can end it (ConversationVoiceSession.kt).
//
// Each open of the stream collects GlassesMicrophone.microphone on its own. The SDK keeps the glasses'
// microphone on while any collector runs, so the input events screen's recorder and voice hear the
// same audio, and neither stops the other's.
package com.fghbuild.gomode.glasses

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.fghbuild.gomode.voice.PcmSink
import com.fghbuild.gomode.voice.VoiceAudioInput
import com.fghbuild.gomode.voice.VoiceAudioSource
import com.fghbuild.gomode.voice.isBluetoothVoiceDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

private const val TAG = "GoModeGlassesVoice"

/**
 * Offers [input] the microphone of the glasses that [microphone] offers while they are not reported off the
 * head, until cancelled. Each offered stream collects in
 * [streamScope], whose dispatcher runs the sinks.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun followGlassesMicrophone(
    input: VoiceAudioInput,
    microphone: Flow<GlassesMicrophone?>,
    streamScope: CoroutineScope,
): Unit =
    microphone
        .flatMapLatest { connected -> whileWorn(connected).map { worn -> (connected != null) to worn } }
        .distinctUntilChanged()
        .collect { (connected, worn) ->
            input.offer(worn?.let { GlassesMicrophoneStream(it.microphone, streamScope) })
            input.streamConnected(connected)
        }

/**
 * Whether a Bluetooth voice device is connected to the phone, as [audioManager]'s outputs list it, from now
 * on, without repeats.
 */
internal fun bluetoothVoiceConnected(audioManager: AudioManager): Flow<Boolean> =
    callbackFlow {
        fun report() {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            trySend(devices.any { isBluetoothVoiceDevice(it.type) })
        }
        val callback =
            object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = report()

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = report()
            }
        report()
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        awaitClose { audioManager.unregisterAudioDeviceCallback(callback) }
    }.distinctUntilChanged()
        .onEach { Log.i(TAG, "Bluetooth voice device connected: $it") }

// [glasses] while they are not reported off the head; glasses without a wear sensor count as worn.
private fun whileWorn(glasses: GlassesMicrophone?): Flow<GlassesMicrophone?> {
    val worn = (glasses as? GlassesSensing)?.worn ?: return flowOf(glasses)
    return worn.map { state -> glasses.takeIf { state != false } }
}

/**
 * [microphone], a [GlassesMicrophone.microphone], as a voice stream. Each open collects it in [scope],
 * converts the samples into its own buffer, and reports the end when the flow completes.
 */
internal class GlassesMicrophoneStream(
    private val microphone: Flow<ShortArray>,
    private val scope: CoroutineScope,
) : VoiceAudioSource.Stream {
    override fun open(
        sink: PcmSink,
        onEnd: () -> Unit,
    ): AutoCloseable {
        val job =
            scope.launch {
                var bytes = ByteArray(0)
                try {
                    microphone.collect { pcm ->
                        val count = pcm.size * Short.SIZE_BYTES
                        if (bytes.size < count) bytes = ByteArray(count)
                        for (index in pcm.indices) {
                            val sample = pcm[index].toInt()
                            bytes[2 * index] = sample.toByte()
                            bytes[2 * index + 1] = (sample shr 8).toByte()
                        }
                        sink.write(bytes, count)
                    }
                    Log.i(TAG, "The glasses' microphone ended")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A failure ends the stream rather than the process; the input then selects the phone microphone.
                    Log.w(TAG, "The glasses' microphone failed", e)
                }
                onEnd()
            }
        return AutoCloseable { job.cancel() }
    }
}
