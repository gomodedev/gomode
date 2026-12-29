// G2Fade: Faceclaw custom firmware's brightness ramp of the whole panel, one message on the private stream.
//
// The receiver is brightness_control in g2flash's patches/brightness.c (GPL-3.0); see NOTICE in this
// module. The message needs the framebuffer lease:
//
//     1E 01 <level 2..100> <visible 0|1> <duration ms u16 LE, at most 3000>
//
// The first visible message holds the panel at level 2 until the PRESENT that follows it, and then
// ramps to <level>. An invisible one ramps to level 2 on the frame that shows, blacks the panel, and
// leaves later frames undrawn. The ramp starts up to 40 ms after the message. None of it changes the
// stored setting, and releasing the lease gives the panel back at the stored level.

package com.fghbuild.eveng2

internal object G2Fade {
    private const val MESSAGE = 30
    private const val VERSION = 1

    /** The longest ramp the firmware takes. */
    const val MAX_MS = 3_000

    // BRIGHTNESS_TICK_MS: how late a ramp starts at most.
    private const val TICK_MS = 40L

    /** How long a ramp of [durationMs] takes from its message to its end. */
    fun settledMs(durationMs: Int): Long = durationMs + TICK_MS

    /** The message that ramps the panel to [level] when [visible], else to black, over [durationMs]. */
    fun ramp(
        level: Int,
        visible: Boolean,
        durationMs: Int,
    ): ByteArray =
        byteArrayOf(
            MESSAGE.toByte(),
            VERSION.toByte(),
            level.toByte(),
            if (visible) 1 else 0,
            durationMs.toByte(),
            (durationMs ushr 8).toByte(),
        )
}
