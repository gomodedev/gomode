// G2Glasses sessions on fake Faceclaw firmware: detection, lease, drawing, page return, gestures, wakes, failures.

package com.fghbuild.eveng2

import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.FakeG2Text
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class) // Virtual time: advanceTimeBy, runCurrent, currentTime.
class G2FaceclawSessionTest {
    private val pair =
        G2Pair(
            "1",
            G2Arm(G2Side.LEFT, "1-L", "Even G2_1_L_000001"),
            G2Arm(G2Side.RIGHT, "1-R", "Even G2_1_R_000002"),
        )

    private val faceclaw = G2Firmware.Faceclaw(45)

    private fun firmware(revision: String? = "Faceclaw/45") = FakeG2Firmware().also { it.revision = revision }

    private suspend fun G2Connection.ready(shown: G2Content): G2State =
        state.first {
            it is G2State.Ready &&
                it.shown == shown
        }

    private suspend fun G2Connection.closeCause(): G2CloseCause =
        (
            state.first {
                it is G2State.Closed
            } as G2State.Closed
        ).cause

    private fun FakeG2Firmware.requestList() = requests.map { it.toString() }

    @Test
    fun drawsTextOnThePanelOverAnEmptyContainer() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            glasses.show("Hello\nworld")
            val connection = glasses.connect(pair)
            assertEquals(
                G2State.Ready(pair, faceclaw, G2Content.Text("Hello\nworld")),
                connection.ready(G2Content.Text("Hello\nworld")),
            )
            assertEquals(
                listOf(
                    "RIGHT auth",
                    "LEFT auth",
                    "RIGHT prelude",
                    "RIGHT settings",
                    "RIGHT lease acquire",
                    "LEFT lease acquire",
                    "RIGHT wake lease acquire",
                    "LEFT wake lease acquire",
                    "RIGHT wear detection on",
                    "RIGHT wear query",
                    "LEFT wear query",
                    "RIGHT shutdown",
                    "RIGHT create ",
                    "LEFT root",
                    "LEFT draw",
                    "LEFT present",
                ),
                firmware.requestList(),
            )
            assertEquals(
                listOf(FakeG2Text(0, 0, "Hello"), FakeG2Text(0, 27, "world")),
                firmware.presented.single().texts,
            )

            firmware.requests.clear()
            glasses.show("Updated")
            connection.ready(G2Content.Text("Updated"))
            assertEquals(listOf("LEFT draw", "LEFT present"), firmware.requestList())
            assertEquals(listOf("Updated"), firmware.presented.last().lines)
        }

    @Test
    fun drawsAnImageCentredOnTheClearedPanel() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            glasses.show("Before")
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text("Before"))

            // A 200 × 100 image whose level is its column modulo 16, on the panel at 220, 190.
            val image = G2Image(200, 100, ByteArray(200 * 100) { (it % 200 % 16).toByte() })
            firmware.requests.clear()
            glasses.show(image)
            connection.ready(G2Content.Image(image))
            assertEquals(listOf("LEFT draw", "LEFT present"), firmware.requestList())
            val frame = firmware.presented.last()
            assertEquals(emptyList<FakeG2Text>(), frame.texts)
            for ((x, y) in listOf(0 to 0, 17 to 50, 199 to 99)) assertEquals(x % 16, frame.level(220 + x, 190 + y))
            for ((x, y) in listOf(219 to 190, 420 to 190, 220 to 189, 220 to 290)) assertEquals(0, frame.level(x, y))
        }

    @Test
    fun renewsBothLeasesOnBothArmsAndReleasesThemOnClose() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text(""))
            firmware.requests.clear()

            advanceTimeBy(G2Settings.LEASE_RENEW_MS + 1)
            assertEquals(
                listOf(
                    "RIGHT lease acquire",
                    "LEFT lease acquire",
                    "RIGHT wake lease acquire",
                    "LEFT wake lease acquire",
                ),
                firmware.requestList().filter { it.contains("lease") },
            )

            firmware.requests.clear()
            connection.close()
            assertEquals(
                listOf(
                    "RIGHT lease release",
                    "RIGHT wake lease release",
                    "LEFT lease release",
                    "LEFT wake lease release",
                    "RIGHT shutdown",
                ),
                firmware.requestList(),
            )
            assertEquals(emptySet<G2Side>(), firmware.leased)
        }

    @Test
    fun aClosedPageReturnsWithTheFrameDrawnAgainUnderTheHeldLease() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            // A 200 × 100 image whose level is its column modulo 16, on the panel at 220, 190.
            val image = G2Image(200, 100, ByteArray(200 * 100) { (it % 200 % 16).toByte() })
            glasses.show(image)
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Image(image))
            advanceTimeBy(G2Protocol.PAGE_SETTLED_MS)
            val first = firmware.pageSession
            val presented = firmware.presented.size
            firmware.requests.clear()

            firmware.exitPage(type = G2InputEvent.EXIT, session = first)
            runCurrent()
            assertEquals(
                listOf("RIGHT create ", "LEFT root", "LEFT draw", "LEFT present"),
                firmware.requests.filterNot { it.kind in setOf("heartbeat", "settings", "case") }.map { it.toString() },
            )
            assertTrue(firmware.pageSession != first)
            assertEquals(setOf(G2Side.LEFT, G2Side.RIGHT), firmware.leased)
            assertEquals(presented + 1, firmware.presented.size)
            assertEquals(17 % 16, firmware.presented.last().level(220 + 17, 190 + 50))
            assertEquals(G2State.Ready(pair, faceclaw, G2Content.Image(image)), connection.state.value)
        }

    // The wake claims and readies, both arms each, in order.
    private fun FakeG2Firmware.wakeRequests() =
        requestList().filter {
            it.contains(" wake claim ") ||
                it.contains(" wake ready ")
        }

    @Test
    fun aDeferredDoubleTapOnTheOpenPageIsADoubleClickReadiedOnceItsFrameIsPresentedAgain() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val gestures = mutableListOf<G2Gesture>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { glasses.gestures.toList(gestures) }
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text(""))
            firmware.requests.clear()
            val presented = firmware.presented.size

            val nonce = firmware.wakeFromIdle()
            runCurrent()
            assertEquals(listOf(G2Gesture(G2GestureType.DOUBLE_CLICK, null)), gestures)
            assertEquals(
                listOf(
                    "RIGHT wake claim $nonce",
                    "LEFT wake claim $nonce",
                    "LEFT root",
                    "LEFT present",
                    "RIGHT wake ready $nonce",
                    "LEFT wake ready $nonce",
                ),
                firmware.requestList().filter {
                    it.contains(" wake ") || it.endsWith(" root") || it.endsWith(" present")
                },
            )
            assertEquals(presented + 1, firmware.presented.size)
        }

    @Test
    fun aDeferredDoubleTapEndsThePauseAndIsReadiedOnceThePageShows() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text(""))
            // A page that closes before it settles returns after a pause.
            firmware.exitPage(type = G2InputEvent.EXIT, session = firmware.pageSession)
            runCurrent()
            firmware.requests.clear()
            val tapped = currentTime

            val nonce = firmware.wakeFromIdle()
            runCurrent()
            assertEquals(tapped, currentTime)
            assertEquals(
                listOf(
                    "RIGHT wake claim $nonce",
                    "LEFT wake claim $nonce",
                    "RIGHT create ",
                    "LEFT root",
                    "LEFT present",
                    "RIGHT wake ready $nonce",
                    "LEFT wake ready $nonce",
                ),
                firmware.requestList().filter {
                    it.contains(" wake ") || it.endsWith(" create ") || it.endsWith(" root") || it.endsWith(" present")
                },
            )
            assertTrue(connection.state.value is G2State.Ready)
        }

    @Test
    fun aDeferredHeadUpIsLeftToTheDashboard() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val gestures = mutableListOf<G2Gesture>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { glasses.gestures.toList(gestures) }
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text(""))

            firmware.wakeFromIdle(headUp = true)
            runCurrent()
            assertEquals(emptyList<G2Gesture>(), gestures)
            assertEquals(emptyList<String>(), firmware.wakeRequests())
        }

    @Test
    fun aLostArmReleasesTheLeaseOnTheOther() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text(""))
            firmware.requests.clear()

            firmware.link(G2Side.LEFT).drop(status = 8)
            assertEquals(G2CloseCause.Disconnected(G2Side.LEFT, 8), connection.closeCause())
            assertEquals(
                listOf("RIGHT lease release", "RIGHT wake lease release", "RIGHT shutdown"),
                firmware.requestList(),
            )
            assertEquals(setOf(G2Side.LEFT), firmware.leased)
        }

    @Test
    fun eachFrameShowsItsOwnPixelsWhateverTheOneBeforeLeft() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text(""))
            val logo = G2Image(200, 100, ByteArray(200 * 100) { (it % 200 % 16).toByte() })
            val faded = G2Image(200, 100, ByteArray(200 * 100) { maxOf(0, it % 200 % 16 - 1).toByte() })
            // A footer in the last ten rows of the whole panel, under where the logo showed.
            val footer = G2Image(640, 480, ByteArray(640 * 480) { (if (it >= 640 * 470) it % 7 else 0).toByte() })
            val noise = G2Image(640, 480, ByteArray(640 * 480) { (it % 13 + it / 640 % 3).toByte() })
            for (image in listOf(logo, faded, footer, noise, footer, logo)) {
                glasses.show(image)
                connection.ready(G2Content.Image(image))
                val frame = firmware.presented.last()
                val left = (640 - image.width) / 2
                val top = (480 - image.height) / 2
                val wrong =
                    (0 until 640 * 480).count {
                        val x = it % 640
                        val y = it / 640
                        val inside = x - left in 0 until image.width && y - top in 0 until image.height
                        frame.level(x, y) != if (inside) image.level(x - left, y - top) else 0
                    }
                assertEquals(0, wrong)
            }
            glasses.show("Text")
            connection.ready(G2Content.Text("Text"))
            assertEquals(0, firmware.presented.last().level(0, 479))
        }

    @Test
    fun aFramesMessagesGoOutBeforeTheirAnswers() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text(""))
            firmware.answersStream = false
            firmware.requests.clear()
            glasses.show("Updated")
            runCurrent()
            assertEquals(listOf("LEFT draw", "LEFT present"), firmware.requestList())
            assertEquals(G2CloseCause.DrawFailed(rejected = false), connection.closeCause())
        }

    @Test
    fun anUnacknowledgedFrameEndsTheSession() =
        runTest {
            val firmware = firmware()
            firmware.answersStream = false
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val connection = glasses.connect(pair)
            val cause = connection.closeCause()
            assertEquals(G2CloseCause.DrawFailed(rejected = false), cause)
            assertTrue(cause.retryable)
            assertTrue(firmware.links.all { it.closed })
            assertEquals(
                listOf(
                    "RIGHT lease release",
                    "RIGHT wake lease release",
                    "LEFT lease release",
                    "LEFT wake lease release",
                    "RIGHT shutdown",
                ),
                firmware.requestList().takeLast(5),
            )
        }

    @Test
    fun aRefusedFrameEndsTheSession() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text(""))
            firmware.draws = false
            val sent = currentTime
            glasses.show("Refused")
            assertEquals(G2CloseCause.DrawFailed(rejected = true), connection.closeCause())
            assertEquals(sent, currentTime)
        }

    @Test
    fun ringAndTouchpadGesturesAreReportedOnceAndOtherEventsAreNot() =
        runTest {
            val firmware = firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            val gestures = mutableListOf<G2Gesture>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { glasses.gestures.toList(gestures) }
            val connection = glasses.connect(pair)
            connection.ready(G2Content.Text(""))

            // Report type 1 is a click, sent as system event 0; one within 100 ring ticks repeats it.
            firmware.ringReport(type = 1, event = 0, tick = 1_000)
            firmware.ringReport(type = 1, event = 0, tick = 1_050)
            // Type 2 is a double click (event 3), type 0 a long press (event 9).
            firmware.ringReport(type = 2, event = 3, tick = 1_200)
            firmware.ringReport(type = 0, event = 9, tick = 1_300)
            // Types 4 and 5 are scrolls up and down (events 1 and 2).
            firmware.ringReport(type = 4, event = 1, tick = 1_400)
            firmware.ringReport(type = 5, event = 2, tick = 1_500)
            // A ring touch-down and release, a tap then hold, and the head going up and down are not gestures.
            firmware.ringReport(type = 10, event = 14, tick = 1_600)
            firmware.ringReport(type = 8, event = 10, tick = 1_700)
            for (type in listOf(9L, 11L, 12L, 15L)) firmware.systemInput(G2Side.RIGHT, type, source = 1)
            firmware.touch(G2Side.RIGHT, type = 3)
            runCurrent()
            assertEquals(
                listOf(
                    G2Gesture(G2GestureType.CLICK, G2GestureSource.RING),
                    G2Gesture(G2GestureType.DOUBLE_CLICK, G2GestureSource.RING),
                    G2Gesture(G2GestureType.LONG_PRESS, G2GestureSource.RING),
                    G2Gesture(G2GestureType.SCROLL_UP, G2GestureSource.RING),
                    G2Gesture(G2GestureType.SCROLL_DOWN, G2GestureSource.RING),
                    G2Gesture(G2GestureType.LONG_PRESS, G2GestureSource.RIGHT_TEMPLE),
                    G2Gesture(G2GestureType.DOUBLE_CLICK, null),
                ),
                gestures,
            )
            assertTrue(connection.state.value is G2State.Ready)
        }

    @Test
    fun otherFirmwareGetsTheStockPage() =
        runTest {
            for (revision in listOf(null, "Faceclaw/44", "EVENCFW/0.3 fb")) {
                val firmware = firmware(revision)
                val glasses = G2Glasses(firmware.connector, backgroundScope)
                val image = G2Image(1, 1, byteArrayOf(15))
                glasses.show(image)
                val connection = glasses.connect(pair)
                // Stock firmware shows an image as empty text.
                assertEquals(
                    G2State.Ready(pair, G2Firmware.EvenHub(revision), G2Content.Text("")),
                    connection.state.first { it is G2State.Ready },
                )
                assertEquals(
                    listOf("RIGHT settings", "RIGHT shutdown", "RIGHT create "),
                    firmware.requestList().drop(3),
                )
                connection.close()
            }
        }

    @Test
    fun anUnansweredSettingsReadCountsAsStockFirmware() =
        runTest {
            val firmware = firmware()
            firmware.answersSettings = false
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            glasses.show("Hello")
            val connection = glasses.connect(pair)
            assertEquals(
                G2State.Ready(pair, G2Firmware.EvenHub(null), G2Content.Text("Hello")),
                connection.state.first { it is G2State.Ready },
            )
            assertEquals(G2Protocol.COMMAND_TIMEOUT_MS, currentTime)
            assertEquals(
                listOf("RIGHT settings", "RIGHT shutdown", "RIGHT create Hello"),
                firmware.requestList().drop(3),
            )
        }
}
