// G2Glasses' buzzer on fake firmware: tone sequences on Faceclaw, none on stock, none after their session.

package com.fghbuild.eveng2

import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.FakeG2Tone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class) // Virtual time: advanceTimeBy, runCurrent.
class G2BuzzerTest {
    private fun pair() =
        G2Pair(
            "1",
            G2Arm(G2Side.LEFT, "1-L", "Even G2_1_L_000001"),
            G2Arm(G2Side.RIGHT, "1-R", "Even G2_1_R_000002"),
        )

    // The layout g2flash's patches/zlib_glue.c reads: kind 4, a count, then frequency, duty, and duration.
    @Test
    fun aSequenceIsKindFourOfTheBuzzerMessage() {
        val message = G2Buzzer.sequence(listOf(G2Tone(523, 120), G2Tone.rest(35), G2Tone(20_000, 0xFFFF, 1)))
        val expected =
            byteArrayOf(5, 4, 3) +
                byteArrayOf(0x0B, 0x02, 50, 120, 0) +
                byteArrayOf(1, 0, 0, 35, 0) +
                byteArrayOf(0x20, 0x4E, 1, 0xFF.toByte(), 0xFF.toByte())
        assertArrayEquals(expected, message)
    }

    @Test
    fun tonesOutsideWhatTheFirmwarePlaysAreRefused() =
        runTest {
            assertThrows(IllegalArgumentException::class.java) { G2Tone(0, 100) }
            assertThrows(IllegalArgumentException::class.java) { G2Tone(440, 0) }
            assertThrows(IllegalArgumentException::class.java) { G2Tone(440, 100, dutyPercent = 51) }
            val glasses = G2Glasses(FakeG2Firmware().connector, backgroundScope)
            assertThrows(IllegalArgumentException::class.java) { glasses.play(emptyList()) }
            assertThrows(IllegalArgumentException::class.java) { glasses.play(List(49) { G2Tone(440, 10) }) }
        }

    @Test
    fun faceclawFirmwarePlaysEachSound() =
        runTest {
            val firmware = FakeG2Firmware()
            firmware.revision = "Faceclaw/45"
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            glasses.connect(pair())
            glasses.state.first { it is G2State.Ready }
            runCurrent()

            glasses.play(listOf(G2Tone(523, 120), G2Tone.rest(35), G2Tone(659, 120)))
            runCurrent()
            assertEquals(
                listOf(FakeG2Tone(523, 50, 120), FakeG2Tone(1, 0, 35), FakeG2Tone(659, 50, 120)),
                firmware.sounds.single().tones,
            )
            // The session goes on: a sound is no frame.
            glasses.show("after")
            runCurrent()
            assertTrue(glasses.state.value is G2State.Ready)
        }

    @Test
    fun stockFirmwarePlaysNothing() =
        runTest {
            val firmware = FakeG2Firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            glasses.connect(pair())
            glasses.state.first { it is G2State.Ready }
            glasses.play(listOf(G2Tone(523, 120)))
            advanceTimeBy(G2Protocol.COMMAND_TIMEOUT_MS + 1)
            assertTrue(firmware.sounds.isEmpty())
            assertTrue(glasses.state.value is G2State.Ready)
        }

    @Test
    fun aSoundPlayedWithoutASessionIsDropped() =
        runTest {
            val firmware = FakeG2Firmware()
            firmware.revision = "Faceclaw/45"
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            glasses.play(listOf(G2Tone(523, 120)))
            val connection = glasses.connect(pair())
            glasses.state.first { it is G2State.Ready }
            connection.close()
            glasses.play(listOf(G2Tone(659, 120)))
            glasses.connect(pair())
            glasses.state.first { it is G2State.Ready }
            runCurrent()
            assertTrue(firmware.sounds.toString(), firmware.sounds.isEmpty())
        }
}
