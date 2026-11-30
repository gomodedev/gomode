// Turns glasses motion into head gestures: a nod says yes, a shake says no.
//
// HeadGestureDetector follows two angles: pitch, from the accelerometer's gravity vector, and yaw, the
// compass heading, which only Faceclaw firmware reports, so stock firmware only nods. Each angle is
// traced as legs between its turning points: a leg ends when the angle comes back far enough from its
// latest extreme. Two reversals within the axis's time limits form a gesture: down, up, and down again
// for a nod, or left, right, and left again for a shake. The yaw limits allow slower deliberate shakes.
// A glance aside and back has one reversal and is no gesture. A shake can swing the pitch before the
// compass reports a reversal. A heading range of YAW_LEG_DEGREES during the pitch oscillation, or a
// recent yaw reversal, suppresses a nod. After a gesture, both axes need DEBOUNCE_MS without a reversal
// before another can start, so a long shake is one answer.
//
// GlassesOwner runs the detector during voice or input inspection.
package com.fghbuild.gomode.glasses

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

// TODO(hardware): On 2.3.0.24 with Faceclaw/45, at about 10 accelerometer samples and 10 headings per
// second, nods dipped 10° to 20° and came back within 0.2 s, and shakes turned 20° to 45° at about
// 2.5 times a second. Keep the thresholds below deliberate swings and above still-head jitter (about
// 5°). The current yaw timing limits and heading-range check need a physical retest after trace replay.
// Capture labeled motions one at a time in Input Events with `adb logcat -s GoModeGlasses`. Deliberate
// motions must appear once and ordinary head motion must have no event. Then delete the per-reading
// log in GlassesOwner and this TODO.

/** How far the pitch comes back from its latest extreme to end a leg, in degrees. */
private const val PITCH_LEG_DEGREES = 12f

/** How far the heading comes back from its latest extreme to end a leg, in degrees. */
private const val YAW_LEG_DEGREES = 15f

/** The longest pitch leg between two consecutive extremes. */
private const val PITCH_LEG_MAX_MS = 600L

/** The longest time from the first pitch extreme to the end of the second reversal. */
private const val PITCH_GESTURE_MAX_MS = 1_000L

/** The longest yaw leg between two consecutive extremes. A comfortable Faceclaw/45 shake took 690 ms. */
private const val YAW_LEG_MAX_MS = 1_000L

/** The longest time from the first yaw extreme to the end of the second reversal, 1,094 ms in that shake. */
private const val YAW_GESTURE_MAX_MS = 1_300L

/** How long the head stays without a reversal after a gesture before the next can start. */
private const val DEBOUNCE_MS = 1_000L

/** What the wearer's head says: a nod is [YES], a shake [NO]. */
internal enum class HeadAnswer(
    val gesture: GlassesGesture,
) {
    YES(GlassesGesture.HEAD_NOD),
    NO(GlassesGesture.HEAD_SHAKE),
}

/**
 * The head's pitch in degrees, positive up, from [acceleration]: the angle of the forward axis above the
 * plane square to gravity. A level head, which reads (0, 0, 1), is at 0.
 */
internal fun pitchDegrees(acceleration: GlassesAcceleration): Float =
    Math
        .toDegrees(
            atan2(
                acceleration.x.toDouble(),
                sqrt(acceleration.y.toDouble() * acceleration.y + acceleration.z.toDouble() * acceleration.z),
            ),
        ).toFloat()

/**
 * Finds nods and shakes in a stream of readings; see the file header. Not thread safe: one collector
 * feeds it. [log] receives each gesture with its swings and duration.
 */
internal class HeadGestureDetector(
    private val log: (String) -> Unit = {},
) {
    private val pitch = LegAxis(PITCH_LEG_DEGREES, PITCH_LEG_MAX_MS, PITCH_GESTURE_MAX_MS, wraps = false)
    private val yaw = LegAxis(YAW_LEG_DEGREES, YAW_LEG_MAX_MS, YAW_GESTURE_MAX_MS, wraps = true)
    private val recentHeadings = ArrayDeque<HeadingReading>()
    private var quietUntilMs = Long.MIN_VALUE

    private data class HeadingReading(
        val atMs: Long,
        val degrees: Float,
    )

    /**
     * Takes the readings at [atMs], monotonic time: the head's [pitch] in degrees, positive up, and the
     * compass [heading] in degrees, 0 to 359, each null without a reading. Returns the answer they end, if any.
     */
    fun accept(
        atMs: Long,
        pitch: Float?,
        heading: Int?,
    ): HeadAnswer? {
        val tilted = pitch?.let { this.pitch.accept(atMs, it) } == true
        val turned =
            heading?.toFloat()?.let { degrees ->
                rememberHeading(atMs, degrees)
                yaw.accept(atMs, degrees)
            } == true
        if (atMs < quietUntilMs) {
            // The gesture goes on: wait until the head has been still for DEBOUNCE_MS.
            if (tilted || turned) quietUntilMs = atMs + DEBOUNCE_MS
            return null
        }
        val answer =
            when {
                // A yaw sequence can outlast the quiet period. Only a fresh reversal can finish it.
                turned && yaw.oscillates(atMs) -> HeadAnswer.NO

                pitch != null && isNod(atMs) -> HeadAnswer.YES

                else -> return null
            }
        val axis = if (answer == HeadAnswer.NO) yaw else this.pitch
        log("${answer.gesture.label} in ${axis.since(atMs)} ms")
        quietUntilMs = atMs + DEBOUNCE_MS
        reset()
        return answer
    }

    private fun isNod(atMs: Long): Boolean =
        pitch.oscillates(atMs) &&
            !yaw.reversedSince(atMs - PITCH_GESTURE_MAX_MS) &&
            !headingMovedSince(atMs - pitch.since(atMs))

    private fun rememberHeading(
        atMs: Long,
        degrees: Float,
    ) {
        recentHeadings.addLast(HeadingReading(atMs, degrees))
        val cutoff = atMs - PITCH_GESTURE_MAX_MS
        // Keep the latest reading at or before the cutoff as the window's starting heading.
        while (recentHeadings.size > 1 && recentHeadings[1].atMs <= cutoff) recentHeadings.removeFirst()
    }

    private fun headingMovedSince(startMs: Long): Boolean {
        var startingHeading = recentHeadings.firstOrNull()?.degrees ?: return false
        var lowest = 0f
        var highest = 0f
        for ((atMs, degrees) in recentHeadings) {
            if (atMs <= startMs) {
                startingHeading = degrees
                continue
            }
            val offset = wrapHeadingChange(degrees - startingHeading)
            lowest = minOf(lowest, offset)
            highest = maxOf(highest, offset)
            if (highest - lowest >= YAW_LEG_DEGREES) return true
        }
        return false
    }

    /** Forgets both angles, as when the glasses come off the head. */
    fun reset() {
        pitch.clear()
        yaw.clear()
        recentHeadings.clear()
    }
}

// One angle traced as legs between turning points; see the file header. A [wraps] angle, a heading,
// takes 359 to 0 as one degree.
private class LegAxis(
    private val legDegrees: Float,
    private val legMaxMs: Long,
    private val gestureMaxMs: Long,
    private val wraps: Boolean,
) {
    // The latest extreme and when it was reached; null before the first reading.
    private var extreme: Float? = null
    private var extremeMs = 0L

    // The direction of the leg under way: +1 rising, -1 falling, 0 before the first leg.
    private var trend = 0

    // When each of the latest reversals' extremes was reached, oldest first.
    private val reversals = ArrayDeque<Long>()

    // Returns whether this reading ends a leg.
    fun accept(
        atMs: Long,
        value: Float,
    ): Boolean {
        val last = extreme
        if (last == null) {
            extreme = value
            extremeMs = atMs
            return false
        }
        val delta = difference(value, last)
        when {
            trend == 0 && abs(delta) >= legDegrees -> {
                trend = if (delta > 0) 1 else -1
                moveTo(value, atMs)
            }

            trend == 0 -> {}

            delta * trend > 0 -> {
                moveTo(value, atMs)
            }

            abs(delta) >= legDegrees -> {
                // A slow leg, such as a pause at rest, starts the count again.
                if (reversals.lastOrNull()?.let { extremeMs - it > legMaxMs } == true) reversals.clear()
                reversals.addLast(extremeMs)
                while (reversals.size > 2) reversals.removeFirst()
                trend = -trend
                moveTo(value, atMs)
                return true
            }
        }
        return false
    }

    // Count the total duration from the first reversal's extreme to the end of the second.
    fun oscillates(atMs: Long) = reversals.size == 2 && since(atMs) <= gestureMaxMs

    fun reversedSince(ms: Long) = reversals.lastOrNull()?.let { it >= ms } == true

    fun since(atMs: Long) = atMs - (reversals.firstOrNull() ?: atMs)

    fun clear() {
        extreme = null
        trend = 0
        reversals.clear()
    }

    private fun moveTo(
        value: Float,
        atMs: Long,
    ) {
        extreme = if (wraps) (value % 360f + 360f) % 360f else value
        extremeMs = atMs
    }

    // The signed angle from [base] to [value]: for a heading, the shorter way round, positive clockwise.
    private fun difference(
        value: Float,
        base: Float,
    ): Float {
        val away = value - base
        return if (wraps) wrapHeadingChange(away) else away
    }
}

// A signed change in degrees, positive clockwise, taking the shorter way around the compass.
private fun wrapHeadingChange(degrees: Float): Float = ((degrees % 360f + 540f) % 360f) - 180f
