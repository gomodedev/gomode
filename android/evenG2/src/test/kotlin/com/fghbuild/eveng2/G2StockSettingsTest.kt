// G2Glasses' stored settings on fake firmware: the bytes of each write, reports, and unanswered writes.

package com.fghbuild.eveng2

import com.fghbuild.eveng2.testing.FakeG2Firmware
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class) // Virtual time: runCurrent.
class G2StockSettingsTest {
    private val pair =
        G2Pair(
            "1",
            G2Arm(G2Side.LEFT, "1-L", "Even G2_1_L_000001"),
            G2Arm(G2Side.RIGHT, "1-R", "Even G2_1_R_000002"),
        )

    // The body of field 3, by hand from the g2_setting schema: <setting tag> <length> <fields>.
    @Test
    fun eachSettingIsWrittenAsTheSchemaHasIt() {
        val units =
            G2Setting.Units(
                imperial = true,
                miles = false,
                twelveHourClock = true,
                date = G2DateFormat.DAY_MONTH_YEAR,
                fahrenheit = true,
            )
        val expected =
            mapOf(
                G2Setting.AutoBrightness(true) to "0a020801",
                G2Setting.AutoBrightness(false) to "0a020800",
                G2Setting.Brightness(40) to "0a021028",
                G2Setting.ScreenHeight(12) to "1202080c",
                G2Setting.ScreenDepth(2) to "1a020802",
                G2Setting.HeadUp(false) to "22020800",
                G2Setting.HeadUpAngle(30) to "2202101e",
                G2Setting.SilentMode(true) to "32020801",
                units to "4a0a08011000180120022802",
                G2Setting.LongPress(G2LongPressSource.RING, screenOn = false, opensMenu = true) to
                    "52080a06080010021801",
                G2Setting.DominantHand(G2Side.RIGHT) to "5a020801",
            )
        for ((setting, body) in expected) {
            val frame = G2StockSettingsCodec.write(setting, magic = 7, sync = 1).single()
            val payload = frame.copyOfRange(8, frame.size - 2).joinToString("") { "%02x".format(it) }
            assertEquals("$setting", "080110071a%02x".format(body.length / 2) + body, payload)
        }
    }

    @Test
    fun valuesTheFirmwareWouldNotTakeAreRefused() {
        for (level in listOf(1, 101)) {
            assertThrows(IllegalArgumentException::class.java) { G2Setting.Brightness(level) }
        }
        assertThrows(IllegalArgumentException::class.java) { G2Setting.ScreenHeight(13) }
        assertThrows(IllegalArgumentException::class.java) { G2Setting.ScreenDepth(3) }
        assertThrows(IllegalArgumentException::class.java) { G2Setting.HeadUpAngle(61) }
    }

    @Test
    fun stockFirmwareStoresSettingsAndReportsWhatItKept() =
        runTest {
            val firmware = FakeG2Firmware()
            val glasses = G2Glasses(firmware.connector, backgroundScope)
            assertNull(glasses.settings.value)
            val connection = glasses.connect(pair)
            connection.state.first { it is G2State.Ready }
            assertEquals(G2StockSettings(false, 50, 0, 0, false, 0, false), glasses.settings.value)

            for (setting in listOf(
                G2Setting.AutoBrightness(true),
                G2Setting.Brightness(41),
                G2Setting.ScreenHeight(5),
                G2Setting.ScreenDepth(1),
                G2Setting.HeadUp(true),
                G2Setting.HeadUpAngle(25),
                G2Setting.SilentMode(true),
            )) {
                assertTrue("$setting", connection.set(setting))
            }
            // The firmware rounds the odd brightness down.
            assertEquals(G2StockSettings(true, 40, 5, 1, true, 25, true), glasses.settings.value)

            connection.close()
            assertNull(glasses.settings.value)
        }

    @Test
    fun anUnansweredWriteLeavesTheSessionUpAndOneOnAClosedSessionReturns() =
        runTest {
            val firmware = FakeG2Firmware()
            firmware.answersSettingWrites = false
            val connection = G2Glasses(firmware.connector, backgroundScope).connect(pair)
            connection.state.first { it is G2State.Ready }
            assertFalse(connection.set(G2Setting.HeadUp(true)))
            assertTrue(connection.state.value is G2State.Ready)

            // Acknowledged, but what the glasses kept stays unknown.
            firmware.answersSettingWrites = true
            firmware.answersSettings = false
            assertFalse(connection.set(G2Setting.HeadUp(true)))
            firmware.answersSettingWrites = false

            // One write in flight and one behind it when the session ends.
            val pending = List(2) { async { connection.set(G2Setting.HeadUp(false)) } }
            runCurrent()
            connection.close()
            pending.forEach { assertFalse(it.await()) }
            assertFalse(connection.set(G2Setting.HeadUp(false)))
        }
}
