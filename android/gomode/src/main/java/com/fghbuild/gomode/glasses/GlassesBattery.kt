// The batteries connected glasses report: the glasses' and the charging case's level and whether it charges.
package com.fghbuild.gomode.glasses

import android.content.res.Resources
import androidx.annotation.StringRes
import com.fghbuild.gomode.R

/**
 * Which battery of the glasses a reading is for: [reading] names it with its level on screen and aloud, and
 * [title] names the battery alone, such as "Case battery".
 */
internal enum class GlassesBatteryPart(
    @param:StringRes val reading: Int,
    @param:StringRes val title: Int,
) {
    GLASSES(R.string.glasses_battery_glasses, R.string.glasses_battery_glasses_title),
    CASE(R.string.glasses_battery_case, R.string.glasses_battery_case_title),
}

/** One battery's level in [percent], 0 to 100, and whether it is [charging]. */
internal data class GlassesBattery(
    val part: GlassesBatteryPart,
    val percent: Int,
    val charging: Boolean,
) {
    /** The part and its level, such as "Glasses 80%". */
    fun reading(resources: Resources): String = resources.getString(part.reading, percent)

    /** The reading as a screen reader says it, such as "Glasses 80%, charging". */
    fun description(resources: Resources): String =
        reading(resources).let { if (charging) resources.getString(R.string.glasses_battery_charging, it) else it }

    /** The level alone, such as "80%, charging". */
    fun level(resources: Resources): String =
        resources.getString(
            if (charging) R.string.glasses_battery_level_charging else R.string.glasses_battery_level,
            percent,
        )
}
