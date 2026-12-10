// G2Buzzer: Faceclaw custom firmware's tone sequences on the arms' piezo buzzer, one message on the private stream.
//
// The receiver is the CFW_MSG_BUZZER handler and seq_tick in g2flash's patches/zlib_glue.c (GPL-3.0);
// see NOTICE in this module. A buzzer plays square waves only, so a sound is a list of tones, at most
// MAX_TONES, which one message carries:
//
//     05 04 <count> { <frequency Hz u16 LE> <duty % u8> <duration ms u16 LE> }
//
// The firmware copies the tones and plays them back to back on its own timer, then silences the
// buzzer; it acknowledges the message at once, before the sound ends. A duty of 0 rests for the
// duration. A new sound, of this or any other kind, replaces the one that plays.

package com.fghbuild.eveng2

/**
 * One tone of a buzzer sound: a square wave of [frequencyHz], 1 to 20000, for [durationMs], 1 to 65535.
 * [dutyPercent], 0 to 50, sets its loudness; 0 rests for the duration.
 */
data class G2Tone(
    val frequencyHz: Int,
    val durationMs: Int,
    val dutyPercent: Int = MAX_DUTY_PERCENT,
) {
    init {
        require(frequencyHz in 1..MAX_FREQUENCY_HZ) { "frequencyHz $frequencyHz is outside 1..$MAX_FREQUENCY_HZ" }
        require(durationMs in 1..MAX_DURATION_MS) { "durationMs $durationMs is outside 1..$MAX_DURATION_MS" }
        require(dutyPercent in 0..MAX_DUTY_PERCENT) { "dutyPercent $dutyPercent is outside 0..$MAX_DUTY_PERCENT" }
    }

    companion object {
        const val MAX_FREQUENCY_HZ = 20_000
        const val MAX_DURATION_MS = 0xFFFF

        // A square wave is loudest at half duty; the firmware takes up to 100, which sounds the same as
        // its complement.
        const val MAX_DUTY_PERCENT = 50

        /** A silent [durationMs] between tones. */
        fun rest(durationMs: Int) = G2Tone(1, durationMs, dutyPercent = 0)
    }
}

internal object G2Buzzer {
    // CFW_MSG_BUZZER and its tone-sequence kind.
    private const val MESSAGE = 5
    private const val SEQUENCE = 4

    // CFW_SEQ_MAX in patches/cfw_context.h; the firmware drops the tones past it.
    const val MAX_TONES = 48

    /** The message that plays [tones], one to [MAX_TONES] of them, on the buzzer. */
    fun sequence(tones: List<G2Tone>): ByteArray {
        require(tones.size in 1..MAX_TONES) { "${tones.size} tones is outside 1..$MAX_TONES" }
        val message = ByteArray(3 + tones.size * 5)
        message[0] = MESSAGE.toByte()
        message[1] = SEQUENCE.toByte()
        message[2] = tones.size.toByte()
        tones.forEachIndexed { index, tone ->
            val at = 3 + index * 5
            message[at] = tone.frequencyHz.toByte()
            message[at + 1] = (tone.frequencyHz shr 8).toByte()
            message[at + 2] = tone.dutyPercent.toByte()
            message[at + 3] = tone.durationMs.toByte()
            message[at + 4] = (tone.durationMs shr 8).toByte()
        }
        return message
    }
}
