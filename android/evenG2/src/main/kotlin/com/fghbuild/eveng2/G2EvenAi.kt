// G2EvenAi: the "Hey Even" wake word that the glasses detect, from the stock Even AI service (SID 0x07).
//
// The decoding follows decodePayload of
// native/kotlin/shared/src/commonMain/kotlin/com/faceclaw/app/g2protocol/G2Event.kt, the status
// names of app/g2/events.ts, and the input routing of session/GlassesSessionCore.kt of
// jimrandomh/faceclaw (GPL-3.0); see NOTICE in this module.
//
// The glasses run the wake word detector themselves, on stock firmware too. When it fires, they
// notify an EvenAIDataPackage on SID 0x07: {1: command, 3: control {1: status}}. Command 1 is the
// control; status 1 is the wake word, 2 a manual entry into Even AI, and 3 its exit. faceclaw reads
// only these fields, so other fields are allowed and nothing answers the notification. faceclaw
// takes it from the right arm only, with header flag 1 or 6; flag 6 would read as result 3 in
// G2Message, so the flag is not checked here.
//
// On stock firmware the same wake word also opens the firmware's Even AI screen, which closes the
// open Even Hub page; G2Session then creates the page again. On Faceclaw firmware, g2flash's
// faceclaw_evenai_display_entry in patches/settings_ext.c (GPL-3.0) skips that start while the wake
// lease (G2Settings.WAKE_ACQUIRE) is held, so the page stays open.
//
// TODO(hardware): Unverified on a pair with Go Mode: that the right arm sends the wake event, and
// whether the detector must first be turned on from the Even app; faceclaw sends no command to turn
// it on. G2Session logs every SID 0x07 message with its arm. Say "Hey Even" with Go Mode connected, on
// stock firmware and on Faceclaw/45, and watch Input Events and the log. If only the left arm reports
// it, accept the left arm's in G2Session; if no arm does, find the setting that turns the detector on.

package com.fghbuild.eveng2

internal object G2EvenAi {
    private const val COMMAND_CONTROL = 1L
    private const val CONTROL_FIELD = 3
    private const val STATUS_WAKE_WORD = 1L

    /** Whether [message], on SID 0x07, reports that the wearer said the wake word. */
    fun wakeWord(message: G2Message): Boolean {
        val root = G2ProtoReader.all(message.payload) ?: return false
        if (root.first(1)?.scalar != COMMAND_CONTROL) return false
        val control = G2ProtoReader.all(root.first(CONTROL_FIELD)?.bytes ?: return false) ?: return false
        return control.first(1)?.scalar == STATUS_WAKE_WORD
    }
}
