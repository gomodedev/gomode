// G2Onboarding: the FINISH of the stock setup tutorial (SID 0x10) that ends a "Setup your glasses" screen.
//
// Ported from build_onboarding_config, build_onboarding_finish, and decode_onboarding of device/device.py
// of ithinkthisiscool/even-g2-protocol (MIT); see NOTICE in this module. Its captures of the official
// app show it sending CONFIG FINISH, {1: 1 (CONFIG), 2: magic, 3: {1: 4 (FINISH)}} with header flag
// 0x20, to the right arm after AUTH on every connection, to end a tutorial left running; the right arm
// echoes {1: 1, 2: magic, 3: {1: 4}}. The library marks the other process IDs, such as START_UP, which
// starts the tutorial, as read from the app's schema only.
//
// On a pair on 2.3.0.24 with Faceclaw/45 that showed "Setup your glasses using the Even Realities app",
// the settings and case reads were answered but every CREATE_PAGE went unanswered, worn or not. The
// right arm answered FINISH with result 0, and the next create was acknowledged 100 ms later.

package com.fghbuild.eveng2

internal object G2Onboarding {
    private const val CONFIG = 1L
    private const val CONFIG_FIELD = 3
    private const val FINISH = 4L

    /** The CONFIG FINISH request for the right arm. */
    fun finish(
        magic: Int,
        sync: Int,
    ): List<ByteArray> {
        require(magic in G2EvenHub.MAGIC_RANGE) { "magic $magic" }
        val payload =
            protobuf {
                scalar(1, CONFIG)
                scalar(2, magic.toLong())
                bytes(CONFIG_FIELD, protobuf { scalar(1, FINISH) })
            }
        return G2Frame.packets(payload, G2Protocol.SID_ONBOARDING, G2Protocol.FLAG_SYNC_BOTH, sync)
    }

    /** Whether [message] echoes the FINISH sent with [magic]. */
    fun finished(
        message: G2Message,
        magic: Int,
    ): Boolean {
        if (message.sid != G2Protocol.SID_ONBOARDING) return false
        val root = G2ProtoReader.all(message.payload) ?: return false
        if (root.first(1)?.scalar != CONFIG || root.first(2)?.scalar != magic.toLong()) return false
        val config = G2ProtoReader.all(root.first(CONFIG_FIELD)?.bytes ?: return false) ?: return false
        return config.first(1)?.scalar == FINISH
    }
}
