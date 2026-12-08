// Records Go Mode's glasses animations on fake Faceclaw Even G2 glasses as animated WebP for the screenshot runner.
//
// Each scene runs the production GlassesOwner against FakeG2Firmware on a virtual clock, so a frame
// lasts exactly as long as the owner and the link keep it, and two runs write the same bytes. The
// recording is what the glasses were sent: each screen buffer that PRESENT showed, its 16 grey levels
// drawn in G2 green. The firmware's glyphs are not available, so stock-font lines are drawn in the
// platform font at their positions. scripts/android_screenshots.py runs this class with Android
// animations on, since the owner plays still frames when they are off, compares two runs, and publishes
// e2e/screenshots/glasses/<scene>.webp.
package com.fghbuild.gomode.glasses

import android.Manifest
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Environment
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Panel
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.FakeG2Frame
import com.fghbuild.eveng2.testing.fakeG2Scanner
import com.fghbuild.gomode.DocumentationCapture
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.voice.VoiceIssues
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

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

// A voice session long enough to see the greeting end before the farewell.
private const val SESSION_MS = 3_000L

// Longer than the farewell, so the loop ends on the blank display.
private const val FAREWELL_TAIL_MS = 1_000L

// The approximate colour the G2 lenses show at full level; G2Panel.GREY_LEVELS steps run from black to it.
private const val G2_RED = 0x33
private const val G2_GREEN = 0xFF
private const val G2_BLUE = 0x66

// The stock font's size, which G2Panel's text calls use.
private const val STOCK_FONT_PX = 20f

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@DocumentationCapture
class GlassesAnimationCaptureTest {
    @get:Rule
    val permissionRule: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun captureGlassesAnimations() =
        runTest {
            assumeTrue(
                "documentation captures require the explicit screenshot runner",
                InstrumentationRegistry.getArguments().getString("gomodeScreenshots") == "true",
            )
            check(ValueAnimator.areAnimatorsEnabled()) { "Glasses animations need Android animations on" }
            val directory =
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "gomode-glasses")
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
                voice.value = true
                advanceTimeBy(SESSION_MS)
                voice.value = false
                advanceTimeBy(FAREWELL_TAIL_MS)
            }
        }

    // Runs [play] on a new owner, after its glasses connect and settle when [connected] holds, and
    // writes what the glasses showed from IDLE_MS before [play] to <name>.webp.
    private suspend fun TestScope.scene(
        directory: File,
        name: String,
        connected: Boolean,
        play: suspend TestScope.(GlassesOwner, MutableStateFlow<Boolean>) -> Unit,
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
                    SettingsRepository(MemoryPreferences()),
                    FakeHaloTransport(context),
                    fakeG2Scanner(CAPTURE_G2.pair),
                    firmware.connector,
                    VoiceIssues(),
                )
            val voice = MutableStateFlow(false)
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
