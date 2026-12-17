// Golden bytes of the even-g2-protocol Python library's live-confirmed builders against the G2 codecs.
//
// Generated from even-g2-protocol commit f352806135c1a892eb10ca4d616f9fa0c186fc83 (MIT) by
// loading transport/transport.py and widgets/evenhub.py with `python3 -I` and calling
// auth_frame() with its counter at 41, PRELUDE_F5872, build_create_input_page(101, "Hello"),
// build_text_upgrade(…), build_heartbeat(103), build_audio_control(104 and 105, …), and
// frame_pb(…, 0xE0, 0x20, seq). The device events
// come from tests/test_g2_widgets.py, which built them by hand from the Even app's proto schema and
// never sent them to glasses.

package com.fghbuild.eveng2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class G2PythonGoldenTest {
    private val dashboard = G2TextPage(containerName = "dashboard")

    @Test
    fun authFrame() {
        assertEquals("aa212a0c010180000804102a1a04080110041573", G2Auth.request(magic = 42, sync = 42).hex())
    }

    @Test
    fun setupTutorialFinish() {
        assertEquals("aa21400a01011020080110401a0208042848", G2Onboarding.finish(0x40, 0x40).single().hex())
        val reply = G2Message(0x31, G2Protocol.SID_ONBOARDING, 0, hex("080110401a020804"))
        assertTrue(G2Onboarding.finished(reply, 0x40))
        assertFalse(G2Onboarding.finished(reply, 0x41))
    }

    @Test
    fun preludeFrame() {
        assertEquals("aa219213010101200802109c01220a1a081206120408001000a142", G2Prelude.frame().hex())
    }

    @Test
    fun textUpdateFrame() {
        val golden = "aa210c230101e020080510664a1b0801120964617368626f617264180020082a084869207468657265260e"
        assertEquals(golden, G2EvenHub.updateText(dashboard, "Hi there", magic = 102, sync = 12).single().hex())
    }

    @Test
    fun microphoneFrames() {
        val on = G2EvenHub.microphone(true, magic = 104, sync = 15).single()
        assertEquals("aa210f0b0101e020080f106892010208013b6e", on.hex())
        val off = G2EvenHub.microphone(false, magic = 105, sync = 16).single()
        assertEquals("aa21100b0101e020080f10699201020800ba3b", off.hex())
    }

    // The Python create page omits the page session ID (field 7) and its heartbeat body writes
    // an explicit zero count, so only the framing of those payloads is compared.
    @Test
    fun framingOfPythonPayloads() {
        val create =
            "080010651a2708011a200800100018c00420a0024801520964617368626f6172645801620548656c6c6f28904e"
        assertEquals(
            "aa210b2f0101e020${create}1805",
            G2Frame.packets(hex(create), G2Protocol.SID_EVEN_HUB, G2Protocol.FLAG_SYNC_BOTH, 11).single().hex(),
        )
        assertEquals(
            "aa210d0a0101e020080c106772020800d751",
            G2Frame
                .packets(
                    hex("080c106772020800"),
                    G2Protocol.SID_EVEN_HUB,
                    G2Protocol.FLAG_SYNC_BOTH,
                    13,
                ).single()
                .hex(),
        )
    }

    // Python cuts payload+CRC into 232-byte bodies; this client cuts at most 139 and keeps the
    // CRC whole in the final packet. Both carry the same byte stream with the same CRC.
    @Test
    fun multiPacketStreamMatches() {
        val packets = G2EvenHub.updateText(dashboard, "x".repeat(300), magic = 104, sync = 14)
        assertEquals(listOf(139, 139, 52), packets.map { it[3].toInt() and 0xFF })
        assertEquals(listOf(147, 147, 60), packets.map { it.size })
        val stream = packets.map { it.copyOfRange(8, it.size) }.reduce(ByteArray::plus)
        // Python: packet 1 holds 0xe8 = 232 bytes, packet 2 0x62 = 98 bytes ending in CRC 19 74.
        assertEquals(232 + 98, stream.size)
        assertEquals("080510684ac1020801120964617368626f617264180020ac022aac02", stream.copyOfRange(0, 28).hex())
        assertEquals("x".repeat(300), String(stream, 28, 300))
        assertEquals("1974", stream.copyOfRange(stream.size - 2, stream.size).hex())
    }

    // Root field 2, which the enterprise vectors omit, carries 1 in these events.
    @Test
    fun textEventsOnTheTextContainerAreGesturesAndListEventsAreNot() {
        val page = G2TextPage(containerName = "t")
        val longPress = hex("080210016a09120708011201741809")
        assertEquals(G2Gesture(G2GestureType.LONG_PRESS, null), G2EvenHub.gesture(event(longPress), page, 1))
        // The same text event without its type is a click.
        assertEquals(
            G2Gesture(G2GestureType.CLICK, null),
            G2EvenHub.gesture(event(hex("080210016a0712050801120174")), page, 1),
        )
        val listClick = hex("080210016a070a05080412016d")
        assertNull(G2EvenHub.gesture(event(listClick), page.copy(containerId = 4, containerName = "m"), 1))
    }

    private fun event(payload: ByteArray) = G2Message(1, G2Protocol.SID_EVEN_HUB, G2Protocol.FLAG_NOTIFY, payload)

    @Test
    fun crcCheckValue() {
        // CRC-16/CCITT-FALSE check value, the same as transport.crc16_ccitt(b"123456789").
        assertEquals(0x29B1, G2Frame.crc16("123456789".toByteArray()))
    }
}
