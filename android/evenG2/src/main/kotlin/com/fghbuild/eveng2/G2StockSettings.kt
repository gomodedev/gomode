// G2StockSettings: the wearer's settings that either firmware stores, as the right arm reports and takes them.
//
// Ported and modified from BleProtocol.kt (buildSetBrightness, buildSetHeadUp) of jimrandomh/faceclaw
// (GPL-3.0). The other fields follow the g2_setting schema of Commute773/g2-kit-unofficial (MIT). In
// kalanihelekunihi/evenRealities-openCFW (MIT), the handlers recovered from stock firmware give the
// brightness range, and its own client (evenhub/src/setting.ts) the ranges of the screen height, screen
// depth, and head-up angle, which those handlers store unchecked. See NOTICE in this module.
//
// - Write, to the right arm: {1: 1, 2: magic, 3: {<setting>: {<field>: value}}}. The reply {1: 1, 2:
//   magic} says the message arrived; only a later read says what the firmware took. Brightness and
//   head-up are oneofs, so each message carries one of their fields. A value of 0 is written out.
// - Report: field 4 of the reply to G2Settings' read, and of the arm's own pushes. Proto3 drops zeros,
//   so an absent switch is off. Units, long presses, and the dominant hand are never reported.
//
// Left out: setting 8, which kills every feature; 5, wear detection, which G2Session turns on itself;
// 12, which turns the device on; and the per-lens brightness and head-up calibrations, which belong to
// the Even app's guided screens.
//
// TODO(hardware): No pair has taken these writes from this SDK. On a pair, write each setting, compare
// G2Glasses.settings with it, and check in the Even app the settings that no reply reports. Check too
// whether SilentMode closes the page, and if it does, stop G2Session from reopening one while it is on.

package com.fghbuild.eveng2

/** What a held touch acts on; see [G2Setting.LongPress]. */
enum class G2LongPressSource(
    internal val wire: Long,
) {
    LEFT_TEMPLE(0),
    RIGHT_TEMPLE(1),
    RING(2),
}

/** The order of a date on the stock screens. */
enum class G2DateFormat(
    internal val wire: Long,
) {
    YEAR_MONTH_DAY(0),
    MONTH_DAY_YEAR(1),
    DAY_MONTH_YEAR(2),
}

/** One setting the glasses store until something changes it again, the Even app included. */
sealed interface G2Setting {
    /** Whether the glasses set the brightness from the ambient light. */
    data class AutoBrightness(
        val on: Boolean,
    ) : G2Setting

    /**
     * The display's brightness, 2 to 100; the firmware rounds an odd [level] down. It leaves
     * [AutoBrightness] on, which then changes the level again.
     */
    data class Brightness(
        val level: Int,
    ) : G2Setting {
        init {
            require(level in MIN..MAX) { "level $level is outside $MIN..$MAX" }
        }

        companion object {
            const val MIN = 2
            const val MAX = 100
        }
    }

    /** Where stock screens sit vertically, 0 to 12. */
    data class ScreenHeight(
        val level: Int,
    ) : G2Setting {
        init {
            require(level in 0..MAX) { "level $level is outside 0..$MAX" }
        }

        companion object {
            const val MAX = 12
        }
    }

    /** How far away stock screens appear, 0 to 2. */
    data class ScreenDepth(
        val level: Int,
    ) : G2Setting {
        init {
            require(level in 0..MAX) { "level $level is outside 0..$MAX" }
        }

        companion object {
            const val MAX = 2
        }
    }

    /** Whether raising the head past [HeadUpAngle] wakes the glasses. */
    data class HeadUp(
        val on: Boolean,
    ) : G2Setting

    /** How far the head rises, 0 to 60 [degrees], before [HeadUp] wakes the glasses. */
    data class HeadUpAngle(
        val degrees: Int,
    ) : G2Setting {
        init {
            require(degrees in 0..MAX) { "degrees $degrees is outside 0..$MAX" }
        }

        companion object {
            const val MAX = 60
        }
    }

    /** Whether the glasses keep their display off; turning it on also stops what they show. */
    data class SilentMode(
        val on: Boolean,
    ) : G2Setting

    /** The units and formats of the stock screens, which the firmware takes only together. */
    data class Units(
        val imperial: Boolean,
        val miles: Boolean,
        val twelveHourClock: Boolean,
        val date: G2DateFormat,
        val fahrenheit: Boolean,
    ) : G2Setting

    /**
     * Whether holding [source] opens the stock menu, or does nothing, while the display is on or off as
     * [screenOn] says; the firmware stores the two apart.
     */
    data class LongPress(
        val source: G2LongPressSource,
        val screenOn: Boolean,
        val opensMenu: Boolean,
    ) : G2Setting

    /** The wearer's dominant hand. The firmware refuses a second change within 20 s. */
    data class DominantHand(
        val hand: G2Side,
    ) : G2Setting
}

/** The stored settings that the right arm reports; [brightness] is null when the report leaves it out. */
data class G2StockSettings(
    val autoBrightness: Boolean,
    val brightness: Int?,
    val screenHeight: Int,
    val screenDepth: Int,
    val headUp: Boolean,
    val headUpAngle: Int,
    val silentMode: Boolean,
)

internal object G2StockSettingsCodec {
    private const val REPORT_BRIGHTNESS = 2
    private const val REPORT_SCREEN_HEIGHT = 3
    private const val REPORT_SCREEN_DEPTH = 4
    private const val REPORT_HEAD_UP = 7
    private const val REPORT_HEAD_UP_ANGLE = 8
    private const val REPORT_SILENT_MODE = 14
    private const val REPORT_AUTO_BRIGHTNESS = 18

    /** The settings in [message] when it is a settings reply or push; null otherwise. */
    fun report(message: G2Message): G2StockSettings? {
        if (message.sid != G2Protocol.SID_SETTINGS || message.result != 0) return null
        val root = G2ProtoReader.all(message.payload) ?: return null
        if (root.first(1)?.scalar != G2Settings.READ) return null
        val fields = G2ProtoReader.all(root.first(G2Settings.REQUEST_FIELD)?.bytes ?: return null) ?: return null

        fun value(field: Int): Int = fields.first(field)?.scalar?.toInt() ?: 0
        return G2StockSettings(
            autoBrightness = value(REPORT_AUTO_BRIGHTNESS) == 1,
            brightness =
                value(REPORT_BRIGHTNESS).takeIf { it in G2Setting.Brightness.MIN..G2Setting.Brightness.MAX },
            screenHeight = value(REPORT_SCREEN_HEIGHT),
            screenDepth = value(REPORT_SCREEN_DEPTH),
            headUp = value(REPORT_HEAD_UP) == 1,
            headUpAngle = value(REPORT_HEAD_UP_ANGLE),
            silentMode = value(REPORT_SILENT_MODE) == 1,
        )
    }

    /** The write of [setting]. */
    fun write(
        setting: G2Setting,
        magic: Int,
        sync: Int,
    ): List<ByteArray> {
        fun value(value: Long) = protobuf { scalar(1, value) }

        fun switch(on: Boolean) = value(if (on) 1 else 0)
        return when (setting) {
            is G2Setting.AutoBrightness -> {
                G2Settings.write(1, switch(setting.on), magic, sync)
            }

            is G2Setting.Brightness -> {
                G2Settings.write(1, protobuf { scalar(2, setting.level.toLong()) }, magic, sync)
            }

            is G2Setting.ScreenHeight -> {
                G2Settings.write(2, value(setting.level.toLong()), magic, sync)
            }

            is G2Setting.ScreenDepth -> {
                G2Settings.write(3, value(setting.level.toLong()), magic, sync)
            }

            is G2Setting.HeadUp -> {
                G2Settings.write(4, switch(setting.on), magic, sync)
            }

            is G2Setting.HeadUpAngle -> {
                G2Settings.write(4, protobuf { scalar(2, setting.degrees.toLong()) }, magic, sync)
            }

            is G2Setting.SilentMode -> {
                G2Settings.write(6, switch(setting.on), magic, sync)
            }

            is G2Setting.Units -> {
                val units =
                    protobuf {
                        scalar(1, if (setting.imperial) 1 else 0)
                        scalar(2, if (setting.miles) 1 else 0)
                        scalar(3, if (setting.twelveHourClock) 1 else 0)
                        scalar(4, setting.date.wire)
                        scalar(5, if (setting.fahrenheit) 2 else 1)
                    }
                G2Settings.write(9, units, magic, sync)
            }

            is G2Setting.LongPress -> {
                val action =
                    protobuf {
                        scalar(1, if (setting.screenOn) 1 else 0)
                        scalar(2, setting.source.wire)
                        scalar(3, if (setting.opensMenu) 1 else 0)
                    }
                G2Settings.write(10, protobuf { bytes(1, action) }, magic, sync)
            }

            is G2Setting.DominantHand -> {
                G2Settings.write(11, value(if (setting.hand == G2Side.LEFT) 0 else 1), magic, sync)
            }
        }
    }
}
