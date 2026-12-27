// Tests the voice image on Halo and Faceclaw: the status and its wrap, the clock, the conversation's scroll, circles.
//
// Each test run writes the screens it checks to build/glasses-voice/<display>-<screen>.png, so a layout
// change can be looked at in seconds:
//
// 	cd android && ./gradlew :gomode:testDebugUnitTest --tests '*GlassesVoiceImageTest'
package com.fghbuild.gomode.glasses

import android.graphics.Bitmap
import android.graphics.Color
import android.provider.Settings
import android.util.Base64
import androidx.core.graphics.createBitmap
import com.fghbuild.gomode.R
import com.fghbuild.gomode.VOICE_LISTENING_TEXT
import com.fghbuild.gomode.englishResources
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.sdk.v1.Display
import com.fghbuild.gomode.sdk.v1.DisplayShape
import com.fghbuild.gomode.sdk.v1.Widget
import com.fghbuild.gomode.sdk.v1.WidgetItem
import com.fghbuild.gomode.voice.MicrophoneMode
import com.fghbuild.gomode.voice.TranscriptEntry
import com.fghbuild.gomode.voice.TranscriptSpeaker
import com.fghbuild.gomode.voice.VoiceConnectStatus
import com.fghbuild.gomode.voice.VoiceState
import com.fghbuild.halo.msg.TextPageData
import com.fghbuild.voicegateway.sdk.v3.TurnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

private val OUTPUT_DIR = File("build/glasses-voice")

private val SCREENS =
    listOf(
        "halo" to GlassesLink.Connected(HALO_DISPLAY, HaloScreenFit, null),
        "faceclaw" to GlassesLink.Connected(G2_FACECLAW_DISPLAY, G2PanelFit, null),
    )

private val CONVERSATION =
    VoiceState(
        connected = true,
        transcript =
            listOf(
                TranscriptEntry(TranscriptSpeaker.USER, "What time is it?", final = true),
                TranscriptEntry(TranscriptSpeaker.ASSISTANT, "It is noon.", final = true),
            ),
    )

// A tool per display whose "Calling tool: …" status is longer than the status row and shorter than two rows.
private val LONG_TOOLS = mapOf("halo" to "lookup", "faceclaw" to "search_the_kitchen_renovation")

// The display and state pairs whose words wrap onto a second row: on Halo, Transcribing… splits with a
// hyphen and the tool and reconnect statuses wrap at spaces; on Faceclaw, the tool status wraps.
private val WRAPPING_STATES =
    setOf("halo" to "transcribing", "halo" to "tool", "halo" to "reconnecting", "faceclaw" to "tool")

// Each state whose status line has its own icon, named for its file.
private val STATES =
    listOf(
        "listening" to CONVERSATION,
        "muted" to CONVERSATION.copy(microphoneMode = MicrophoneMode.MUTED),
        "transcribing" to CONVERSATION.copy(turnState = TurnState.Transcribing),
        "thinking" to CONVERSATION.copy(turnState = TurnState.Thinking),
        "tool" to CONVERSATION.copy(activeTool = "search_the_kitchen_renovation_items"),
        "speaking" to CONVERSATION.copy(speaking = true),
        "reconnecting" to
            CONVERSATION.copy(
                connected = false,
                connectStatus = VoiceConnectStatus(userText(R.string.voice_status_connecting)),
            ),
    )

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassesVoiceImageTest {
    private val resources = RuntimeEnvironment.getApplication().resources

    @Test
    fun eachStatusDrawsItsIconAtTheStartOfTheStatusRowAndItsWordsAfterIt() {
        for ((name, screen) in SCREENS) {
            val display = screen.display
            val icons = mutableMapOf<String, Set<Pair<Int, Int>>>()
            for ((state, voice) in STATES) {
                val shown = statusScreen(screen, voice)
                val image = draw(display, "", shown.status, clock = "")
                save("$name-status-$state", image)
                val lit = lit(image)
                // The status's rows lie at the display's bottom.
                val rows = (display.height * 2 / 3)..display.height
                assertTrue("$name $state", lit.isNotEmpty() && lit.all { (x, y) -> y in rows && inside(display, x, y) })
                // A status that fits beside its icon keeps one row; a longer one wraps onto a second.
                assertEquals("$name $state rows", if (name to state in WRAPPING_STATES) 2 else 1, shown.wordRows)
                val icon = shown.icon
                assertTrue("$name $state icon", icon.isNotEmpty())
                // Nothing lies before the icon, and the words follow it.
                val iconEnd = icon.maxOf { it.first }
                assertTrue("$name $state start", lit.none { (x, _) -> x < icon.minOf { it.first } })
                assertTrue("$name $state words", lit.count { (x, _) -> x > iconEnd } > icon.size / 2)
                icons[state] = lit.filter { (x, _) -> x <= iconEnd }.toSet()
                if (state == "listening") {
                    // A rectangle's row starts at the box; a circle's centres the icon and its words.
                    val start = lit.minOf { it.first }
                    val centre = (start + lit.maxOf { it.first }) / 2
                    if (display.shape == DisplayShape.Circle) {
                        assertTrue("$name: centred at $centre", abs(centre - display.width / 2) < display.width / 32)
                    } else {
                        assertTrue(
                            "$name: starts at $start",
                            abs(start - GlassesImageLayout(display).box.left) < display.width / 32,
                        )
                    }
                }
            }
            assertEquals("$name: each status has its own icon", STATES.size, icons.values.toSet().size)
            assertNotEquals("$name: the struck microphone", icons["listening"], icons["muted"])
        }
    }

    // The clock ends the status row on Faceclaw's wide panel, at the lower right; Halo's circle narrows
    // at the bottom, so it takes the row below the status there. The longest status words stop before it.
    @Test
    fun theClockShowsAtTheLowerRightApartFromTheStatus() {
        for ((name, screen) in SCREENS) {
            val display = screen.display
            for ((state, voice) in STATES) {
                val status = checkNotNull(glassesVoiceText(voice, englishResources, true, screen, null).status)
                val image = draw(display, "", status)
                save("$name-clock-$state", image)
                // A time as wide with other digits changes the clock's box alone; the status row is the rest.
                val lit = lit(image).toSet()
                val other = lit(draw(display, "", status, clock = "03:47")).toSet()
                val changed = (lit - other) + (other - lit)
                val xs = changed.minOf { it.first }..changed.maxOf { it.first }
                val ys = changed.minOf { it.second }..changed.maxOf { it.second }
                val clock = lit.filter { (x, y) -> x in xs && y in ys }
                val words = lit - clock.toSet()
                assertTrue("$name $state", clock.isNotEmpty() && clock.all { (x, y) -> inside(display, x, y) })
                assertTrue("$name $state: low", clock.all { (_, y) -> y > display.height * 3 / 4 })
                val beside = clock.minOf { it.first } > words.maxOf { it.first }
                val below = clock.minOf { it.second } > words.maxOf { it.second }
                assertTrue("$name $state: apart", beside || below)
                if (display.shape == DisplayShape.Circle) {
                    assertTrue("$name $state: below", below)
                } else {
                    assertTrue("$name $state: right", clock.all { (x, _) -> x > display.width / 2 })
                    val right = GlassesImageLayout(display).box.right
                    assertTrue("$name $state: at ${clock.maxOf { it.first }}", right - clock.maxOf { it.first } < 4)
                    assertTrue("$name $state: beside", beside)
                }
            }
            // The conversation stays above both rows.
            val status = checkNotNull(glassesVoiceText(CONVERSATION, englishResources, false, screen, null).status)
            val statusTop = lit(draw(display, "", status)).minOf { it.second }
            val frame = glassesVoiceText(CONVERSATION, englishResources, true, screen, null)
            val conversation = lit(draw(display, frame.text, status)).toSet() - lit(draw(display, "", status)).toSet()
            assertTrue(name, conversation.isNotEmpty() && conversation.all { (_, y) -> y < statusTop })
        }
    }

    // The glasses show HH:mm even on a phone set to 12-hour time, and in locales that write time otherwise,
    // such as fr_CA's "15 h 07" and fi_FI's "15.07".
    @Test
    fun theClockShowsHoursAndMinutesInEveryLocale() {
        val context = RuntimeEnvironment.getApplication()
        Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, "12")
        val zone = ZoneId.systemDefault()
        val saved = Locale.getDefault()
        try {
            for (locale in listOf(Locale.US, Locale.CANADA_FRENCH, Locale.forLanguageTag("fi-FI"))) {
                Locale.setDefault(locale)
                assertEquals(
                    "$locale",
                    "15:07",
                    glassesClock(ZonedDateTime.of(2026, 12, 10, 15, 7, 0, 0, zone).toInstant().toEpochMilli()),
                )
                assertEquals(
                    "$locale",
                    "00:30",
                    glassesClock(ZonedDateTime.of(2026, 12, 10, 0, 30, 0, 0, zone).toInstant().toEpochMilli()),
                )
            }
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun aLongStatusWrapsOntoTheRowAboveAndTheConversationGivesUpARow() {
        val transcript =
            (1..30).flatMap {
                listOf(
                    TranscriptEntry(TranscriptSpeaker.USER, "Q$it?", final = true),
                    TranscriptEntry(TranscriptSpeaker.ASSISTANT, "A$it.", final = true),
                )
            }
        val listening = CONVERSATION.copy(transcript = transcript)
        for ((name, screen) in SCREENS) {
            val tool = LONG_TOOLS.getValue(name)
            val short = statusScreen(screen, listening)
            val long = statusScreen(screen, listening.copy(activeTool = tool))
            save("$name-status-long-tool", draw(screen.display, "", long.status))
            save("$name-conversation-long-status", long.image)
            assertEquals("$name: a short status keeps one row", 1, short.wordRows)
            assertEquals("$name: a long status takes two rows", 2, long.wordRows)
            // The tool's last letter shows: the words end where the status does, not at an ellipsis.
            val other = statusScreen(screen, listening.copy(activeTool = tool.dropLast(1) + "x"))
            assertTrue("$name: the whole tool name shows", lit(long.image) != lit(other.image))
            assertTrue(name, lit(long.image).all { (x, y) -> inside(screen.display, x, y) })
            assertEquals("$name: conversation rows", short.conversationRows - 1, long.conversationRows)
        }
    }

    @Test
    fun aWordWiderThanTheStatusRowSplitsWithAHyphenOnHalo() {
        val (_, screen) = SCREENS.first { it.first == "halo" }
        val transcribing = statusScreen(screen, CONVERSATION.copy(turnState = TurnState.Transcribing))
        assertEquals("Transcribing… takes two rows", 2, transcribing.wordRows)
        // Its last letter shows: the second row ends where the word does, not at an ellipsis.
        val status = transcribing.status
        val text = status.text
        val image = draw(screen.display, "", status, clock = "")
        val other = status.copy(text = text.dropLast(2) + "x" + text.last())
        assertTrue(lit(image) != lit(draw(screen.display, "", other, clock = "")))
        // The top row ends with a hyphen: the word split at some letter with a hyphen and a space, which
        // wraps at the space, draws the same.
        val split =
            (1 until text.length).firstOrNull {
                val hyphenated = status.copy(text = text.substring(0, it) + "- " + text.substring(it))
                draw(screen.display, "", hyphenated, clock = "").sameAs(image)
            }
        assertTrue("$text with a hyphen", split != null)
    }

    @Test
    fun theConversationSitsRightAboveTheStatusRowAndScrollsUpAsTurnsArrive() {
        for ((name, screen) in SCREENS) {
            val display = screen.display
            val status = checkNotNull(glassesVoiceText(CONVERSATION, englishResources, false, screen, null).status)
            val statusTop = lit(draw(display, "", status)).minOf { it.second }
            val bottoms = mutableSetOf<Int>()
            var tops = emptyList<Int>()
            var transcript = emptyList<TranscriptEntry>()
            for (turn in 1..30) {
                transcript = transcript +
                    TranscriptEntry(TranscriptSpeaker.USER, "Question $turn?", final = true) +
                    TranscriptEntry(TranscriptSpeaker.ASSISTANT, "Answer $turn.", final = true)
                val frame =
                    glassesVoiceText(CONVERSATION.copy(transcript = transcript), englishResources, true, screen, null)
                val image = draw(display, frame.text, status)
                if (turn in setOf(1, 2, 30)) save("$name-conversation-$turn", image)
                val text = lit(image).filter { (_, y) -> y < statusTop }
                assertTrue("$name turn $turn", text.isNotEmpty() && text.all { (x, y) -> inside(display, x, y) })
                // The newest line, "Answer N.", always ends at the same row, right above the status.
                bottoms += text.maxOf { it.second }
                tops += text.minOf { it.second }
            }
            assertEquals("$name: the newest line stays put", 1, bottoms.size)
            assertTrue("$name: lines leave room for the gap", statusTop - bottoms.single() < display.height / 12)
            // Older lines move up as turns arrive, until they fill the space and leave at the top.
            assertTrue("$name: $tops", tops.zipWithNext().all { (a, b) -> b <= a } && tops.first() > tops.last())
            assertTrue("$name: $tops", tops.last() < display.height / 4)
        }
    }

    @Test
    fun aConversationFittedForOtherGlassesLosesItsOldestLinesAtTheTop() {
        for ((name, screen) in SCREENS) {
            val long = (1..40).joinToString("\n") { "Line $it of a conversation fitted for a taller screen" }
            val status = GlassesStatus("Listening…", R.drawable.ic_mic)
            assertTrue(!GlassesVoiceImage(screen.display, VOICE_LISTENING_TEXT).fits(status, false)(long))
            val image = draw(screen.display, long, status)
            save("$name-overflow", image)
            assertTrue(name, lit(image).all { (x, y) -> inside(screen.display, x, y) })
        }
    }

    @Test
    fun aPinnedNotificationTakesTheTopRowAndTheConversationFitsBelowIt() {
        val transcript =
            (1..30).flatMap {
                listOf(
                    TranscriptEntry(TranscriptSpeaker.USER, "Question $it?", final = true),
                    TranscriptEntry(TranscriptSpeaker.ASSISTANT, "Answer $it.", final = true),
                )
            }
        val state = CONVERSATION.copy(transcript = transcript)
        for ((name, screen) in SCREENS) {
            val display = screen.display
            val side = GlassesVoiceImage(display, VOICE_LISTENING_TEXT).iconSide
            val icon = IconPixels(createBitmap(side, side).apply { eraseColor(Color.WHITE) })
            val pin = GlassesPin("250 m · Turn left onto Main Street toward the river crossing", icon, screen)
            val unpinned = glassesVoiceText(state, englishResources, true, screen, null)
            val frame = glassesVoiceText(state, englishResources, true, screen, pin)
            assertEquals(pin, frame.pin)
            assertTrue("$name: the pin takes conversation rows", frame.text.length < unpinned.text.length)
            val status = checkNotNull(frame.status)
            val image = draw(display, frame.text, status, pin = pin)
            save("$name-pinned", image)
            assertTrue(name, lit(image).all { (x, y) -> inside(display, x, y) })
            val bare = lit(draw(display, "", status)).toSet()
            val pinned = lit(draw(display, "", status, pin = pin)).toSet() - bare
            assertTrue(
                "$name: the pin is at the top",
                pinned.isNotEmpty() && pinned.maxOf { it.second } < display.height / 4,
            )
            val conversation = lit(image).toSet() - bare - pinned
            assertTrue(
                "$name: the conversation is below the pin",
                conversation.isNotEmpty() && conversation.minOf { it.second } > pinned.maxOf { it.second },
            )
        }
    }

    // Halo's text page showed six conversation lines above the status line; the image's rows follow
    // the same circle, so it holds as many. Lines short enough for any row count the rows.
    @Test
    fun haloHoldsAsManyConversationLinesAsItsTextPageWithinTheCircle() {
        val transcript =
            (1..30).flatMap {
                listOf(
                    TranscriptEntry(TranscriptSpeaker.USER, "Q$it?", final = true),
                    TranscriptEntry(TranscriptSpeaker.ASSISTANT, "A$it.", final = true),
                )
            }
        val state = CONVERSATION.copy(transcript = transcript)
        val textOnly = GlassesLink.Connected(HALO_DISPLAY.copy(imageTypes = null), HaloScreenFit, null)
        val page = glassesVoiceText(state, englishResources, true, textOnly, null).shownText
        val pageLines = (haloTextMessages(page).first().second as TextPageData).lineTexts.size - 1
        val screen = SCREENS.toMap().getValue("halo")
        val frame = glassesVoiceText(state, englishResources, true, screen, null)
        val status = checkNotNull(frame.status)
        val statusTop = lit(draw(HALO_DISPLAY, "", status)).minOf { it.second }
        val image = draw(HALO_DISPLAY, frame.text, status)
        save("halo-capacity", image)
        val lit = lit(image)
        assertTrue(lit.all { (x, y) -> inside(HALO_DISPLAY, x, y) })
        val rows = rowBands(lit.map { it.second }.filter { it < statusTop })
        assertTrue("$rows image rows, $pageLines page lines", pageLines >= 6 && rows >= pageLines)
    }

    // An item draws left of the clock on the clock's row, its icon in its own colour; the status, its words,
    // and the conversation stay where they were.
    @Test
    fun theWidgetDrawsLeftOfTheClockOnItsRowAndMovesNothingElse() {
        val widget = checkNotNull(glassesWidget(Widget(listOf(WidgetItem(widgetIcon(Color.RED), "3")))))
        for ((name, screen) in SCREENS) {
            val display = screen.display
            val frame = glassesVoiceText(CONVERSATION, englishResources, true, screen, null)
            val status = checkNotNull(frame.status)
            val base = lit(draw(display, frame.text, status, clock = "")).toSet()
            val image = draw(display, frame.text, status, widget = widget)
            save("$name-widget", image)
            val shown = lit(image).toSet()
            assertTrue("$name: the conversation and the status stay", shown.containsAll(base))
            val other = lit(draw(display, frame.text, status, clock = "03:47", widget = widget)).toSet()
            // The clock's box holds every pixel another time changes; the colon changes none.
            val changed = (shown - other) + (other - shown)
            val xs = changed.minOf { it.first }..changed.maxOf { it.first }
            val ys = changed.minOf { it.second }..changed.maxOf { it.second }
            val clock = shown.filter { (x, y) -> x in xs && y in ys }.toSet()
            val items = shown - base - clock
            assertTrue(name, items.isNotEmpty() && items.all { (x, y) -> inside(display, x, y) })
            assertTrue("$name: left of the clock", items.maxOf { it.first } < clock.minOf { it.first })
            val clockRows = clock.minOf { it.second }..clock.maxOf { it.second }
            assertTrue("$name: on the clock's row", items.any { (_, y) -> y in clockRows })
            val pixels = items.map { (x, y) -> image.getPixel(x, y) }
            assertTrue("$name: the icon keeps its colour", pixels.any { Color.red(it) > 2 * Color.green(it) })
        }
    }

    // Items the clock's row does not hold drop whole from the end; on Faceclaw, a status whose words fill the
    // clock's row leaves the widget no room.
    @Test
    fun itemsTheRowDoesNotHoldDropWholeFromTheEnd() {
        val icons = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).map { widgetIcon(it) }
        // Texts as long as the room on each row makes an overflow: Halo holds about one short item.
        val texts = mapOf("halo" to "3", "faceclaw" to "12345678")
        for ((name, screen) in SCREENS) {
            val items = icons.map { WidgetItem(it, texts.getValue(name)) }
            val display = screen.display
            val status = checkNotNull(glassesVoiceText(CONVERSATION, englishResources, false, screen, null).status)
            val image = draw(display, "", status, widget = glassesWidget(Widget(items)))
            save("$name-widget-overflow", image)
            // The fewest first items that draw the same: the row shows them whole and drops the rest.
            val kept =
                (0..items.size).first { count ->
                    draw(display, "", status, widget = glassesWidget(Widget(items.take(count)))).sameAs(image)
                }
            assertTrue("$name: $kept items", kept in 1 until items.size)
        }
        val (_, faceclaw) = SCREENS.first { it.first == "faceclaw" }
        val calling = CONVERSATION.copy(activeTool = LONG_TOOLS.getValue("faceclaw"))
        val tool = checkNotNull(glassesVoiceText(calling, englishResources, false, faceclaw, null).status)
        val short = glassesWidget(Widget(listOf(WidgetItem(icons.first(), "3"))))
        assertTrue(draw(faceclaw.display, "", tool, widget = short).sameAs(draw(faceclaw.display, "", tool)))
    }

    // An empty or malformed widget shows nothing: one item out of the bounds of widget.go spoils it whole.
    @Test
    fun anEmptyOrMalformedWidgetShowsNothing() {
        val icon = widgetIcon(Color.WHITE)
        val item = WidgetItem(icon, "3")
        assertTrue(glassesWidget(Widget(List(4) { item })) != null)
        assertTrue(glassesWidget(Widget(listOf(WidgetItem(widgetIcon(Color.WHITE, 64, 1), "é".repeat(8))))) != null)
        // A PNG whose base64 ends in padding, which a lenient decoder would take without it.
        val padded = (1..16).map { widgetIcon(Color.WHITE, it, 1) }.first { it.endsWith("=") }
        assertTrue(glassesWidget(Widget(listOf(WidgetItem(padded, "3")))) != null)
        val prefix = "data:image/png;base64,"
        for ((case, widget) in listOf(
            "empty" to Widget(emptyList()),
            "five items" to Widget(List(5) { item }),
            "long text" to Widget(listOf(item, WidgetItem(icon, "123456789"))),
            "line feed" to Widget(listOf(WidgetItem(icon, "1\n2"))),
            "wide icon" to Widget(listOf(WidgetItem(widgetIcon(Color.WHITE, 65, 1), "3"))),
            "not a data URI" to Widget(listOf(WidgetItem(icon.removePrefix("data:"), "3"))),
            "not base64" to Widget(listOf(WidgetItem("${prefix}AAA!", "3"))),
            "short base64" to Widget(listOf(WidgetItem("${prefix}AA", "3"))),
            "unpadded" to Widget(listOf(WidgetItem(padded.trimEnd('='), "3"))),
            "line break" to Widget(listOf(WidgetItem(prefix + "\n" + icon.removePrefix(prefix), "3"))),
            "noise" to Widget(listOf(WidgetItem(icon.replaceFirst(prefix, "$prefix!!!!"), "3"))),
            "not a PNG" to Widget(listOf(WidgetItem("data:image/png;base64,R0lGODlh", "3"))),
        )) {
            assertNull(case, glassesWidget(widget))
        }
    }

    // The voice screen [screen] shows for [state], with the rows its status words and conversation take.
    private fun statusScreen(
        screen: GlassesLink.Connected,
        state: VoiceState,
    ): StatusScreen {
        val frame = glassesVoiceText(state, englishResources, true, screen, null)
        val status = checkNotNull(frame.status)
        val alone = lit(draw(screen.display, "", status, clock = ""))
        // The words lie past the icon's column.
        val icon = iconPixels(screen.display, status)
        val iconEnd = icon.maxOf { it.first }
        val image = draw(screen.display, frame.text, status, clock = "")
        val statusTop = alone.minOf { it.second }
        return StatusScreen(
            status,
            image,
            icon,
            rowBands(alone.filter { (x, _) -> x > iconEnd }.map { it.second }),
            rowBands(lit(image).map { it.second }.filter { it < statusTop }),
        )
    }

    private class StatusScreen(
        val status: GlassesStatus,
        val image: Bitmap,
        val icon: Set<Pair<Int, Int>>,
        val wordRows: Int,
        val conversationRows: Int,
    )

    // The pixels of [status]'s icon on [display], without a clock: those another icon changes.
    private fun iconPixels(
        display: Display,
        status: GlassesStatus,
    ): Set<Pair<Int, Int>> {
        val lit = lit(draw(display, "", status, clock = "")).toSet()
        val other = if (status.icon == R.drawable.ic_mic) R.drawable.ic_check else R.drawable.ic_mic
        val swapped = lit(draw(display, "", status.copy(icon = other), clock = "")).toSet()
        return (lit - swapped) + (swapped - lit)
    }

    // Draws [text] above [status], below [pin], as the owner would on [display] at [clock], with [widget].
    private fun draw(
        display: Display,
        text: String,
        status: GlassesStatus,
        clock: String = "12:58",
        pin: GlassesPin? = null,
        widget: GlassesWidget? = null,
    ): Bitmap = GlassesVoiceImage(display, VOICE_LISTENING_TEXT).draw(resources, text, status, clock, pin, widget)

    private fun save(
        name: String,
        image: Bitmap,
    ) {
        OUTPUT_DIR.mkdirs()
        OUTPUT_DIR.resolve("$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}

/** A widget icon: the data URI of a [width] by [height] PNG of [color]. */
internal fun widgetIcon(
    color: Int,
    width: Int = 16,
    height: Int = 16,
): String = widgetIcon(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) })

/** A widget icon: the data URI of [image] as a PNG. */
internal fun widgetIcon(image: Bitmap): String {
    val png = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    return "data:image/png;base64," + Base64.encodeToString(png, Base64.NO_WRAP)
}

// The pixels [image] lights, as x to y.
private fun lit(image: Bitmap): List<Pair<Int, Int>> {
    val pixels = IntArray(image.width * image.height)
    image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
    return pixels.indices.filter { pixels[it] != Color.BLACK }.map { it % image.width to it / image.width }
}

// Whether a pixel at [x], [y] lies in [display]'s circle, or in the box of a rectangle's images.
private fun inside(
    display: Display,
    x: Int,
    y: Int,
): Boolean {
    if (display.shape != DisplayShape.Circle) return GlassesImageLayout(display).box.contains(x + 0.5f, y + 0.5f)
    val radius = display.width / 2.0
    return hypot(x + 0.5 - radius, y + 0.5 - display.height / 2.0) <= radius
}

// Counts runs of consecutive lit rows: one per drawn line.
private fun rowBands(rows: List<Int>): Int {
    val sorted = rows.distinct().sorted()
    return sorted.zipWithNext().count { (a, b) -> b - a > 1 } + if (sorted.isEmpty()) 0 else 1
}
