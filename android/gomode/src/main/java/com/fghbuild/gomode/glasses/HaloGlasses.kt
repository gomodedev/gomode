// Halo's GlassesDisplay: Go Mode's Lua app draws text and image pages rasterized on the phone and reports presses.
package com.fghbuild.gomode.glasses

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.graphics.Bitmap
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.sdk.v1.Display
import com.fghbuild.gomode.sdk.v1.DisplayColorSpace
import com.fghbuild.gomode.sdk.v1.DisplayShape
import com.fghbuild.gomode.sdk.v1.InputDevice
import com.fghbuild.gomode.voice.PNG_MIME_TYPE
import com.fghbuild.halo.ble.HaloConnection
import com.fghbuild.halo.ble.HaloDeviceType
import com.fghbuild.halo.ble.HaloException
import com.fghbuild.halo.msg.CircularTextLayout
import com.fghbuild.halo.msg.HaloDisplay
import com.fghbuild.halo.msg.HalosideApp
import com.fghbuild.halo.msg.RxClick
import com.fghbuild.halo.msg.TxCode
import com.fghbuild.halo.msg.TxImagePage
import com.fghbuild.halo.msg.TxMessage
import com.fghbuild.halo.msg.TxTextPage
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext

// Message codes that Go Mode's Halo app, assets/halo/main.lua, handles. A page is text or an image.
internal const val HALO_PAGE = 0x20
internal const val HALO_CLEAR = 0x21

/** Go Mode's Halo app: its main.lua asset and the halo-sdk Lua libraries it requires. */
internal const val HALO_APP_MAIN = "halo/main.lua"
internal val HALO_APP_LIBS = listOf("data.min.lua", "sprite.min.lua", "text_page.lua")

// About eight lines fit the circle; large enough to read at a glance.
private const val HALO_FONT_SIZE_PX = 24

// How Go Mode's pages lay text out in Halo's circle.
private val HALO_LAYOUT = CircularTextLayout(HaloDisplay.SIZE_PX, HaloDisplay.SIZE_PX, HALO_FONT_SIZE_PX)

/** One page of [haloTextMessages]: Halo shows a text whole when its first page holds all of it. */
internal data object HaloScreenFit : ScreenFit {
    override fun fits(text: String): Boolean = HALO_LAYOUT.fitsOnePage(text)

    override fun lines(text: String): List<String> = HALO_LAYOUT.lines(text)
}

/**
 * Halo's display as MCP requests declare it: a circle whose sprites choose 16 colours from 24-bit RGB,
 * on which PNG images draw.
 */
internal val HALO_DISPLAY =
    Display(
        width = HaloDisplay.SIZE_PX,
        height = HaloDisplay.SIZE_PX,
        shape = DisplayShape.Circle,
        colorSpace = DisplayColorSpace.RGB,
        bitsPerPixel = bitsPerPixel(HaloDisplay.COLORS),
        imageTypes = listOf(PNG_MIME_TYPE),
        textSize = HALO_FONT_SIZE_PX,
    )

/**
 * The typed messages that make Go Mode's Halo app show [text]: the first page laid out in the
 * display's circle, or a clear when [text] is blank.
 */
internal fun haloTextMessages(text: String): List<Pair<Int, TxMessage>> {
    val page = TxTextPage(HALO_LAYOUT, text).rasterizeNextPage() ?: return listOf(HALO_CLEAR to TxCode(0))
    return listOf(HALO_PAGE to page) + page.rasterizedSprites.map { HALO_PAGE to it }
}

/**
 * The typed messages that make Go Mode's Halo app show [image], fitted to the display and centred in
 * up to [HaloDisplay.COLORS] colours of its own; see [TxImagePage].
 */
internal fun haloImageMessages(image: Bitmap): List<Pair<Int, TxMessage>> {
    val size = HaloDisplay.SIZE_PX
    val page = TxImagePage(fitImage(image, size, size), size, size)
    return listOf(HALO_PAGE to page) + page.sprites.map { HALO_PAGE to it }
}

/**
 * The actions of the presses in the data of Go Mode's Halo app, which reports each single press of
 * the button. They end with the link, whose end the device data reports as a [HaloException].
 */
internal fun haloActions(data: Flow<ByteArray>): Flow<GlassesAction> =
    RxClick()
        .attach(data)
        .mapNotNull(::haloAction)
        .catch { if (it !is HaloException) throw it }

// TODO: Implement GlassesMicrophone so voice can hear the Halo, as it hears Even G2 (EvenG2Glasses). Halo has two
// MEMS microphones (https://docs.brilliant.xyz/halo/hardware/). Go Mode's Lua app on the Halo does not stream them
// yet: per https://docs.brilliant.xyz/halo/halo-sdk-bluetooth-specs/, it would call frame.microphone.start() and
// send PCM or LC3 frames with frame.bluetooth.send() on the Lua RX characteristic, where the Halo SDK's
// RxAudio.attachStreaming receives them. The flow must deliver VOICE_AUDIO_RATE_HZ mono PCM. An LE Audio stream
// to the Halo takes priority, and frame.microphone.start() then fails; report that as a GlassesException. Verify
// on a Halo that the glasses input screen's recording (GlassesRecording) is intelligible.
internal class HaloGlasses private constructor(
    private val connection: HaloConnection,
    private val app: HalosideApp,
    override val closeCause: StateFlow<Exception?>,
    override val actions: Flow<GlassesAction>,
) : GlassesImageDisplay {
    override val description = HALO_DISPLAY
    override val screenFit = HaloScreenFit

    // Go Mode's Halo app reports only the button's single press.
    override val events: Flow<GlassesEvent> = emptyFlow()

    // Halo has no swipe or motion sensor; its button starts and stops voice.
    override val swipes: Flow<WearerInput> = emptyFlow()
    override val input: InputDevice? = null

    // Go Mode's Halo app reports no battery.
    override val batteries: Flow<List<GlassesBattery>> = flowOf(emptyList())

    override suspend fun showText(text: String) = send(haloTextMessages(text), "text")

    private suspend fun send(
        messages: List<Pair<Int, TxMessage>>,
        what: String,
    ) {
        try {
            messages.forEach { (code, message) -> app.send(code, message) }
        } catch (e: HaloException) {
            throw GlassesException(
                "Halo did not take the $what: ${e.message}",
                e,
                problem = GlassesProblem.UNRESPONSIVE,
            )
        }
    }

    override suspend fun showImage(image: Bitmap) = send(haloImageMessages(image), "image")

    override suspend fun close() {
        clearBeforeClose()
        connection.disconnect()
    }

    companion object {
        /**
         * Connects [connection] to [device] and starts Go Mode's app on it, replacing whatever app
         * ran there. A [background] connection waits for the Halo to advertise; see
         * [HaloConnection.connect]. The caller holds BLUETOOTH_CONNECT. A failure or cancellation
         * disconnects.
         */
        suspend fun connect(
            context: Context,
            connection: HaloConnection,
            device: BluetoothDevice,
            background: Boolean,
        ): HaloGlasses {
            var glasses: HaloGlasses? = null
            try {
                val halo = connection.connect(device, background = background)
                if (halo.type != HaloDeviceType.HALO) {
                    throw GlassesException(
                        "Go Mode supports Halo only; this device is a Brilliant Frame",
                        permanent = true,
                        userMessage = userText(R.string.glasses_halo_only),
                    )
                }
                val app = HalosideApp(context, halo)
                val main =
                    context.assets
                        .open(HALO_APP_MAIN)
                        .bufferedReader()
                        .use { it.readText() }
                app.start(main, HALO_APP_LIBS)
                return HaloGlasses(connection, app, halo.closeCause, haloActions(halo.dataResponse)).also {
                    glasses = it
                }
            } catch (e: HaloException) {
                throw GlassesException("Could not start Go Mode on Halo: ${e.message}", e)
            } catch (e: SecurityException) {
                throw GlassesException("Bluetooth permission is missing: ${e.message}", e)
            } finally {
                if (glasses == null) withContext(NonCancellable) { connection.disconnect() }
            }
        }
    }
}
