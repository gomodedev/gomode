// The sensors connected glasses report and their latest readings: worn, head, accelerometer, light, and compass.
package com.fghbuild.gomode.glasses

import androidx.annotation.StringRes
import com.fghbuild.gomode.R

/** A sensor of connected glasses, with the [label] that names it on screen. */
internal enum class GlassesSensor(
    @param:StringRes val label: Int,
) {
    WORN(R.string.glasses_sensor_worn),
    HEAD(R.string.glasses_sensor_head),
    ACCELEROMETER(R.string.glasses_sensor_accelerometer),
    LIGHT(R.string.glasses_sensor_light),
    HEADING(R.string.glasses_sensor_heading),
}

/** One accelerometer sample in g along the glasses' axes: [x] forward, [y] to the wearer's left, [z] up. */
internal data class GlassesAcceleration(
    val x: Float,
    val y: Float,
    val z: Float,
)

/**
 * The sensors connected glasses [report], in the order a screen lists them, and their latest readings,
 * each null until its first: whether the glasses are [worn], whether the head last went up ([headUp]),
 * the latest [acceleration], the ambient [lux], and the compass [heading] in degrees, 0 to 359.
 */
internal data class GlassesSensors(
    val report: List<GlassesSensor>,
    val worn: Boolean? = null,
    val headUp: Boolean? = null,
    val acceleration: GlassesAcceleration? = null,
    val lux: Float? = null,
    val heading: Int? = null,
)
