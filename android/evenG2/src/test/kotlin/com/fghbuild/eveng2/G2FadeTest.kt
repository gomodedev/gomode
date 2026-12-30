// G2Glasses' brightness ramp on fake firmware: up with the first content, down before the leases go, and when it is skipped.

package com.fghbuild.eveng2

import com.fghbuild.eveng2.testing.FakeG2Firmware
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class) // Virtual time: currentTime.
class G2FadeTest {
    private val pair =
        G2Pair(
            "1",
            G2Arm(G2Side.LEFT, "1-L", "Even G2_1_L_000001"),
            G2Arm(G2Side.RIGHT, "1-R", "Even G2_1_R_000002"),
        )

    private fun TestScope.glasses(firmware: FakeG2Firmware) = G2Glasses(firmware.connector, backgroundScope)

    private suspend fun G2Connection.shows(text: String) =
        state.first { it is G2State.Ready && it.shown == G2Content.Text(text) }

    private fun FakeG2Firmware.fades() = requests.filter { it.kind == "fade" }.map { it.toString() }

    // The layout brightness_control in g2flash's patches/brightness.c reads.
    @Test
    fun aRampIsVersionOneOfTheBrightnessMessage() {
        assertArrayEquals(byteArrayOf(30, 1, 80, 1, 0x58, 2), G2Fade.ramp(80, visible = true, durationMs = 600))
        assertArrayEquals(byteArrayOf(30, 1, 80, 0, 0, 0), G2Fade.ramp(80, visible = false, durationMs = 0))
    }

    @Test
    fun theFirstContentRampsUpAndClosingRampsDownBeforeTheLeasesGo() =
        runTest {
            val firmware = FakeG2Firmware().apply { revision = "Faceclaw/45" }
            val glasses = glasses(firmware)
            assertThrows(IllegalArgumentException::class.java) { glasses.connect(pair, fadeMs = 3_001) }
            val connection = glasses.connect(pair, fadeMs = 600)
            connection.shows("")
            assertEquals(emptyList<String>(), firmware.fades())

            firmware.requests.clear()
            glasses.show("one")
            connection.shows("one")
            glasses.show("two")
            connection.shows("two")
            assertEquals(
                listOf("LEFT fade in 50 600 ms", "LEFT draw", "LEFT present", "LEFT draw", "LEFT present"),
                firmware.requests.filter { it.side == G2Side.LEFT }.map { it.toString() },
            )

            firmware.requests.clear()
            val start = currentTime
            connection.close()
            assertTrue("closed after ${currentTime - start} ms", currentTime - start >= 600)
            assertEquals("LEFT fade out 50 600 ms", firmware.requests.first().toString())
            assertEquals(emptySet<G2Side>(), firmware.leased)
            assertEquals(listOf("two"), firmware.presented.last().lines)
        }

    @Test
    fun closingABlankPageDoesNotWaitForARamp() =
        runTest {
            val firmware = FakeG2Firmware().apply { revision = "Faceclaw/45" }
            val glasses = glasses(firmware)
            glasses.show("one")
            val connection = glasses.connect(pair, fadeMs = 600)
            connection.shows("one")
            glasses.show("")
            connection.shows("")
            val start = currentTime
            connection.close()
            assertEquals(0, currentTime - start)
            assertEquals(listOf("LEFT fade in 50 600 ms"), firmware.fades())
            assertEquals(emptySet<G2Side>(), firmware.leased)
        }

    @Test
    fun aBrightnessStoredMeanwhileMovesTheRampedPanel() =
        runTest {
            val firmware = FakeG2Firmware().apply { revision = "Faceclaw/45" }
            val glasses = glasses(firmware)
            glasses.show("one")
            val connection = glasses.connect(pair, fadeMs = 600)
            connection.shows("one")
            assertTrue(connection.set(G2Setting.Brightness(80)))
            connection.close()
            assertEquals(
                listOf("LEFT fade in 50 600 ms", "LEFT fade in 80 0 ms", "LEFT fade out 80 600 ms"),
                firmware.fades(),
            )
        }

    @Test
    fun noRampWithoutAStoredBrightnessOrARequestOrOnStockFirmware() =
        runTest {
            val unknown = FakeG2Firmware().apply { revision = "Faceclaw/45" }
            unknown.brightness = null
            val unasked = FakeG2Firmware().apply { revision = "Faceclaw/45" }
            for ((firmware, fadeMs) in listOf(unknown to 600, unasked to 0, FakeG2Firmware() to 600)) {
                val glasses = glasses(firmware)
                glasses.show("one")
                val connection = glasses.connect(pair, fadeMs = fadeMs)
                connection.shows("one")
                val start = currentTime
                connection.close()
                assertEquals(0, currentTime - start)
                assertEquals(emptyList<String>(), firmware.fades())
            }
        }
}
