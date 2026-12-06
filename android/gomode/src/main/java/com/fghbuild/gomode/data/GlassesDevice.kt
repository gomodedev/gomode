// The glasses Go Mode connects to: a Halo by address, or an Even G2 pair by both arms.
package com.fghbuild.gomode.data

import com.fghbuild.eveng2.G2Pair

sealed interface GlassesDevice {
    /** The glasses' model as the user knows it, such as "Even G2". */
    val model: String
        get() =
            when (this) {
                is Halo -> "Halo"
                is EvenG2 -> "Even G2"
            }

    data class Halo(
        val address: String,
    ) : GlassesDevice

    data class EvenG2(
        val pair: G2Pair,
    ) : GlassesDevice
}
