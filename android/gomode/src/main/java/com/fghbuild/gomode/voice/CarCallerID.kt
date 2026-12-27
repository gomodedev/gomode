// Stable Bluetooth call identifiers and display formatting for car contacts.
//
// A car learns a call's number, not its name (see voiceCallAddress), so each saved server gets a stable
// numeric caller identifier. The Go Mode shortcut resolves the
// persisted active saved server at dialing time, independently of background page loading; with no
// unique active server or local settings, its dial is canceled without a cellular call. Assignments
// persist before saved services load and survive renaming, URL changes, reordering, and restarts.
// A removed server frees its slot for the next new server; the car's periodic contact sync updates
// the contact. When all 99 slots are allocated, additional servers use the generic caller identity. Assignments are local
// to the app's settings. Android's Contacts app owns the import; Go Mode neither reads contacts nor
// tracks whether one was saved. Standalone voice without a saved server has no contact mapping.
package com.fghbuild.gomode.voice

import android.net.Uri
import androidx.core.net.toUri
import com.fghbuild.gomode.data.MAX_CAR_CALLER_SLOT

// NANPA reserves 555-0100 through 555-0199 as fictitious, non-working numbers:
// https://nanpa.com/numbering/555-line-numbers
// 0100 is the last-server shortcut; persisted server slots own 0101 through 0199.
internal const val GO_MODE_CAR_NUMBER = "+18675550100"

internal fun carCallerNumber(slot: Int): String {
    require(slot in 1..MAX_CAR_CALLER_SLOT) { "Invalid server contact slot" }
    return "+1867555${(100 + slot).toString().padStart(4, '0')}"
}

// The address of a voice call's Telecom call. AOSP's Bluetooth in-call service sends an HFP car the address's
// scheme-specific part with separators stripped, whatever the scheme, as the call's number in +CLCC; it sends a
// display name only for a ringing incoming call, and only LE Audio's telephony bearer carries one for an
// outgoing call (BluetoothInCallService.java sendClccForCall, updateHeadsetWithCallState, and createTbsCall,
// AOSP main, December 2026). So a saved server's call should reach the car as +1867555 digits. On a Pixel 11
// Pro with Android 17, a car's Bluetooth nonetheless showed "Inconnu" (unknown) for two calls that the
// glasses' wake word started, one with the display name "Go Mode" and one named after its service. Both
// went to a saved server, so both had a gomode:+1867555010x address.
// TODO(hardware): Check the hypothesis that the car names a call only from the phone book it synced. Import
// the car contacts, allow the car to read contacts, check that its phone book lists the Go Mode numbers, then
// start a call from the glasses: if the car still shows an unknown caller, capture the Bluetooth snoop log to
// see whether its +CLCC carries the number, which would mean the gomode: scheme or Telecom withholds it.
internal fun voiceCallAddress(
    serverID: String?,
    slots: Map<String, Int>,
): Uri =
    if (serverID == null) {
        "gomode://voice".toUri()
    } else {
        Uri.fromParts("gomode", slots[serverID]?.let(::carCallerNumber) ?: GO_MODE_CAR_NUMBER, null)
    }

internal fun carNumberLabel(number: String): String =
    "${number.take(2)}-${number.substring(2, 5)}-${number.substring(5, 8)}-${number.substring(8)}"
