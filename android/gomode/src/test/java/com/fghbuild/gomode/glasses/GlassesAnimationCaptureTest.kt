// Records Go Mode's glasses animations on fake Faceclaw Even G2 glasses as animated WebP in build/glasses-animations.
//
// Each scene runs the production GlassesOwner against FakeG2Firmware on a virtual clock, so a frame
// lasts exactly as long as the owner and the link keep it, and two runs write the same bytes. The
// recording is what the glasses were sent: each screen buffer that PRESENT showed, its 16 grey levels
// drawn in G2 green by Robolectric's native graphics. The firmware's glyphs are not available, so
// stock-font lines are drawn in the platform font at their positions. Every unit test run records the
// scenes; to look at one change in seconds:
//
// 	cd android && ./gradlew :gomode:testDebugUnitTest --tests '*GlassesAnimationCaptureTest'
//
// make screenshots-update runs this class twice, compares the runs, and publishes
// e2e/screenshots/glasses/<scene>.webp.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.animation.ValueAnimator
import android.app.Application
import android.bluetooth.BluetoothManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.drawable.Icon
import androidx.core.graphics.createBitmap
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Panel
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.FakeG2Frame
import com.fghbuild.eveng2.testing.fakeG2Scanner
import com.fghbuild.gomode.R
import com.fghbuild.gomode.VOICE_LISTENING_TEXT
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.notifications.statusBarNotification
import com.fghbuild.gomode.sdk.v1.Widget
import com.fghbuild.gomode.sdk.v1.WidgetItem
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.TimeZone

// Documentation-range addresses for the fake pair.
private val CAPTURE_G2 =
    GlassesDevice.EvenG2(
        G2Pair(
            "S200GCBD005306",
            G2Arm(G2Side.LEFT, "00:00:5E:00:53:06", "Even G2_7_L_005306"),
            G2Arm(G2Side.RIGHT, "00:00:5E:00:53:07", "Even G2_7_R_005307"),
        ),
    )

// The first revision that GlassesOwner drives as Faceclaw firmware, which draws images.
private const val FACECLAW = "Faceclaw/45"

// Blank time around each animation, so a loop shows where it starts and ends.
private const val IDLE_MS = 600L

// Longer than any logo animation, so the next step starts after it.
private const val SETTLE_MS = 4_000L

// A voice session that ends while the greeting holds the whole logo, after drawing it and before it fades,
// so the farewell collapses it with no blank display between them.
private const val LOGO_SESSION_MS = 1_050L

// A voice session long enough to see its screen.
private const val SESSION_MS = 2_000L

// Longer than the logo's fade.
private const val FADE_TAIL_MS = 800L

// Voice connecting for the greeting and two turns of the arc around the logo.
private const val CONNECTING_MS = 5_000L

// As long as a session on a local gateway takes to connect.
private const val FAST_CONNECT_MS = 450L

// Longer than the farewell, so a scene that ends voice ends on the blank display.
private const val FAREWELL_TAIL_MS = 2_000L

// The wall clock when a scene starts, 2027-01-15 09:41 UTC.
private const val CAPTURE_EPOCH_MS = 1_800_006_060_000L

// The conversation on the voice screen when the voice-end scene ends voice.
private const val CAPTURE_CONVERSATION = "You: When does the plumber come?\nTuesday at nine."

// The approximate colour the G2 lenses show at full level; G2Panel.GREY_LEVELS steps run from black to it.
private const val G2_RED = 0x33
private const val G2_GREEN = 0xFF
private const val G2_BLUE = 0x66

// The stock font's size, which G2Panel's text calls use.
private const val STOCK_FONT_PX = 20f

// The app whose notification the notification scene shows.
private const val CAPTURE_APP = "com.example.messages"

// The chat bubble icon's side, and its dots' radius, as a status-bar icon's 24 dp at 4x.
private const val ICON_PX = 96f
private const val DOT_RADIUS = 7f

// A widget mark's side: a server's icon larger than the clock, which the voice image scales down.
private const val MARK_PX = 32

// Where the scenes go, relative to the module directory that Gradle runs unit tests in.
private val OUTPUT_DIR = File("build/glasses-animations")

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassesAnimationCaptureTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val timeZone = TimeZone.getDefault()

    @Before
    fun setUp() {
        // The voice screen's clock reads the default time zone; a fixed one keeps the bytes the same on every host.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        Dispatchers.setMain(StandardTestDispatcher())
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(context.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        TimeZone.setDefault(timeZone)
    }

    @Test
    fun captureGlassesAnimations() =
        runTest {
            check(ValueAnimator.areAnimatorsEnabled()) { "Glasses animations need Android animations on" }
            val directory = OUTPUT_DIR
            check(directory.mkdirs() || directory.isDirectory) { "Could not create the animation directory" }
            directory.listFiles()?.forEach { check(it.delete()) { "Could not remove old animation ${it.name}" } }

            // The greeting confirms a new connection.
            scene(directory, "connect", connected = false) { owner, _ ->
                owner.connect(CAPTURE_G2)
                owner.state.first { it.link is GlassesLink.Connected }
                advanceTimeBy(SETTLE_MS)
            }
            // The greeting when voice starts, and the farewell when it ends.
            scene(directory, "voice", connected = true) { _, voice ->
                voice.value = VoicePhase.READY
                advanceTimeBy(LOGO_SESSION_MS)
                voice.value = VoicePhase.OFF
                advanceTimeBy(FAREWELL_TAIL_MS)
            }
            // The farewell after a conversation on the voice screen: the logo shows before it collapses.
            scene(directory, "voice-end", connected = true) { owner, voice ->
                voice.value = VoicePhase.READY
                runCurrent()
                val listening = GlassesStatus(VOICE_LISTENING_TEXT, R.drawable.ic_mic)
                owner.show(GlassesFrame.Text(CAPTURE_CONVERSATION, listening))
                advanceTimeBy(SESSION_MS)
                voice.value = VoicePhase.OFF
                owner.show(GlassesFrame.Text(""))
                advanceTimeBy(FAREWELL_TAIL_MS)
            }
            // The arc orbiting the logo while voice connects, until it listens.
            scene(directory, "voice-connecting", connected = true) { _, voice ->
                voice.value = VoicePhase.CONNECTING
                advanceTimeBy(CONNECTING_MS)
                voice.value = VoicePhase.READY
                advanceTimeBy(FADE_TAIL_MS + IDLE_MS)
            }
            // A voice session that connects before the greeting ends: the voice screen shows around the logo.
            scene(directory, "voice-start", connected = true) { owner, voice ->
                voice.value = VoicePhase.CONNECTING
                advanceTimeBy(FAST_CONNECT_MS)
                voice.value = VoicePhase.READY
                owner.show(GlassesFrame.Text("", GlassesStatus(VOICE_LISTENING_TEXT, R.drawable.ic_mic)))
                advanceTimeBy(SESSION_MS)
            }
            // A server's widget beside the clock: it shows, its counts change, and it leaves.
            scene(directory, "voice-widget", connected = true) { owner, voice ->
                voice.value = VoicePhase.READY
                runCurrent()
                val listening = GlassesStatus(VOICE_LISTENING_TEXT, R.drawable.ic_mic)
                val ring = widgetIcon(markIcon(filled = false))
                val dot = widgetIcon(markIcon(filled = true))
                for ((working, waiting) in listOf(null to null, "3" to "1", "2" to "2", null to null)) {
                    val items =
                        listOfNotNull(working?.let { WidgetItem(ring, it) }, waiting?.let { WidgetItem(dot, it) })
                    val widget = glassesWidget(Widget(items))
                    owner.show(GlassesFrame.Text(CAPTURE_CONVERSATION, listening, widget = widget))
                    advanceTimeBy(if (working == null) SETTLE_MS else SESSION_MS)
                }
            }
            // A phone notification with its app's icon, for its time.
            scene(directory, "notification", connected = true) { owner, _ ->
                val store = PhoneNotifications()
                store.connect(emptySet(), emptyList(), {}) { "Messages" }
                backgroundScope.launch { showPhoneNotifications(context, store.notifications, flowOf(true), owner) }
                runCurrent()
                val posted =
                    statusBarNotification(CAPTURE_APP, 1, CAPTURE_EPOCH_MS + currentTime) {
                        setSmallIcon(Icon.createWithBitmap(chatIcon()))
                        setContentTitle("Ana")
                        setContentText("Lunch at noon? I booked the place on 5th, the one with the patio.")
                    }
                store.post(posted) { "Messages" }
                advanceTimeBy(GLASSES_NOTIFICATION_MS + IDLE_MS)
            }
        }

    // Runs [play] on a new owner, after its glasses connect and settle when [connected] holds, and
    // writes what the glasses showed from IDLE_MS before [play] to <name>.webp.
    private suspend fun TestScope.scene(
        directory: File,
        name: String,
        connected: Boolean,
        play: suspend TestScope.(GlassesOwner, MutableStateFlow<VoicePhase>) -> Unit,
    ) {
        val firmware =
            FakeG2Firmware().apply {
                revision = FACECLAW
                clock = { testScheduler.currentTime }
                // Off the head, voice leaves the motion sensors off. The fake never answers their start,
                // as no source shows the reply, so the link would wait out its command timeout instead of
                // drawing the animation.
                worn = false
            }
        val job = Job(backgroundScope.coroutineContext[Job])
        val scope = CoroutineScope(backgroundScope.coroutineContext + job)
        try {
            val owner =
                GlassesOwner(
                    scope,
                    context,
                    SettingsRepository(MemoryPreferences(), backgroundScope),
                    FakeHaloTransport(context),
                    fakeG2Scanner(CAPTURE_G2.pair),
                    firmware.connector,
                    VoiceIssues(),
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                    clock = { CAPTURE_EPOCH_MS + testScheduler.currentTime },
                )
            val voice = MutableStateFlow(VoicePhase.OFF)
            scope.launch { owner.trackVoice(voice) }
            if (connected) {
                owner.connect(CAPTURE_G2)
                owner.state.first { it.link is GlassesLink.Connected }
                advanceTimeBy(SETTLE_MS)
            }
            val start = currentTime
            advanceTimeBy(IDLE_MS)
            play(owner, voice)
            runCurrent()
            val frames = recording(firmware.presented, start, currentTime)
            File(directory, "$name.webp").writeBytes(animatedWebp(frames))
        } finally {
            job.cancel()
        }
    }
}

// A chat bubble with three dots cut out, an alpha mask like an app's status-bar icon.
private fun chatIcon(): Bitmap {
    val bitmap = createBitmap(ICON_PX.toInt(), ICON_PX.toInt())
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    canvas.drawRoundRect(0f, 0f, ICON_PX, ICON_PX * 3 / 4, ICON_PX / 4, ICON_PX / 4, paint)
    val tail =
        Path().apply {
            moveTo(ICON_PX / 4, ICON_PX * 5 / 8)
            lineTo(ICON_PX / 8, ICON_PX)
            lineTo(ICON_PX / 2, ICON_PX * 5 / 8)
            close()
        }
    canvas.drawPath(tail, paint)
    paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    for (x in 1..3) canvas.drawCircle(ICON_PX * x / 4, ICON_PX * 3 / 8, DOT_RADIUS, paint)
    return bitmap
}

// A widget mark, a ring or a dot, white on transparent as a server might send it.
private fun markIcon(filled: Boolean): Bitmap {
    val bitmap = createBitmap(MARK_PX, MARK_PX)
    val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = if (filled) Paint.Style.FILL else Paint.Style.STROKE
            strokeWidth = MARK_PX / 6f
        }
    Canvas(bitmap).drawCircle(MARK_PX / 2f, MARK_PX / 2f, MARK_PX / 2f - paint.strokeWidth, paint)
    return bitmap
}

// What the glasses showed from [start] to [end]: the frame presented before [start], if any, from
// [start], then each later one until the next. Frames that no time showed, or that repeat the one
// before, merge into it.
private fun recording(
    presented: List<FakeG2Frame>,
    start: Long,
    end: Long,
): List<AnimationFrame> {
    val shown = presented.filter { it.presentedAtMillis < end }
    val first = shown.indexOfLast { it.presentedAtMillis <= start }.coerceAtLeast(0)
    val timed = shown.drop(first).map { maxOf(it.presentedAtMillis, start) to it }
    val frames = mutableListOf<Pair<Long, Bitmap>>()
    // A frame that the next one replaces at the same time never showed.
    for ((at, frame) in timed.filterIndexed { index, (at, _) -> timed.getOrNull(index + 1)?.first != at }) {
        val image = frame.g2Image()
        if (frames.lastOrNull()?.second?.sameAs(image) != true) frames += at to image
    }
    check(frames.isNotEmpty()) { "The glasses showed nothing" }
    return frames.mapIndexed { index, (at, image) ->
        AnimationFrame(image, (frames.getOrNull(index + 1)?.first ?: end) - at)
    }
}

// The screen buffer as the lenses show it: each grey level a step from black to G2 green.
private fun FakeG2Frame.g2Image(): Bitmap {
    val width = G2Panel.WIDTH_PX
    val height = G2Panel.HEIGHT_PX
    val top = G2Panel.GREY_LEVELS - 1
    val colours =
        IntArray(G2Panel.GREY_LEVELS) { Color.rgb(G2_RED * it / top, G2_GREEN * it / top, G2_BLUE * it / top) }
    val pixels = IntArray(width * height) { colours[level(it % width, it / width)] }
    val bitmap = createBitmap(width, height)
    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
    if (texts.isNotEmpty()) {
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = colours[top]
                textSize = STOCK_FONT_PX
            }
        val canvas = Canvas(bitmap)
        for (line in texts) canvas.drawText(line.text, line.x.toFloat(), line.y - paint.ascent(), paint)
    }
    return bitmap
}
