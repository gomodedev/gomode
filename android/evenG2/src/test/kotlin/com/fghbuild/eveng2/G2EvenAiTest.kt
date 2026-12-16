// Stock firmware's Even AI messages (SID 0x07) against the wake word decoder, from faceclaw's IosProtocolTest.kt bytes.

package com.fghbuild.eveng2

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class G2EvenAiTest {
    private fun wakeWord(payload: String) =
        G2EvenAi.wakeWord(
            G2Message(sync = 0, sid = G2Protocol.SID_EVEN_AI, flag = G2Protocol.FLAG_NOTIFY, payload = hex(payload)),
        )

    @Test
    fun onlyTheEvenAiWakeUpStatusIsTheWakeWord() {
        // tests/kotlin/src/iosTest/kotlin/com/faceclaw/app/IosProtocolTest.kt of jimrandomh/faceclaw (GPL-3.0):
        // {1: EVEN_AI_CMD_CTRL, 3: {1: EVEN_AI_WAKE_UP}}.
        assertTrue(wakeWord("08011a020801"))
        // Fields that faceclaw does not read are allowed.
        assertTrue(wakeWord("08011a0408011005" + "2001"))
        // EVEN_AI_ENTER and EVEN_AI_EXIT.
        assertFalse(wakeWord("08011a020802"))
        assertFalse(wakeWord("08011a020803"))
        // Another command, no control, a malformed message.
        assertFalse(wakeWord("08021a020801"))
        assertFalse(wakeWord("0801"))
        assertFalse(wakeWord("08011a0508"))
    }
}
