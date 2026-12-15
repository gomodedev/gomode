// Checks a server's gomode://widget against the bounds of widget.go and decodes its icons for the voice image.
//
// widget.go at the repository root owns the contract; these bounds repeat its constants, since the
// generated SDK carries types alone. One item out of bounds, or an icon that does not decode as a PNG,
// makes the whole widget malformed, and a malformed or empty widget shows nothing.
package com.fghbuild.gomode.glasses

import android.graphics.Bitmap
import android.util.Log
import com.fghbuild.gomode.sdk.v1.Widget
import com.fghbuild.gomode.voice.BoundedPng
import java.util.Base64

// widget.go's MaxWidgetItems, MaxWidgetTextRunes, MaxWidgetIconBytes, MaxWidgetIconSide, and WidgetIconPrefix.
private const val MAX_ITEMS = 4
private const val MAX_TEXT_CODE_POINTS = 8
private const val MAX_ICON_BYTES = 4096
private const val MAX_ICON_SIDE = 64
private const val ICON_PREFIX = "data:image/png;base64,"

/** A server's widget as the voice image draws it: at least one item, each an [Item.icon] before its [Item.text]. */
internal data class GlassesWidget(
    val items: List<Item>,
) {
    /** One item; [icon] is decoded at its own size, which the voice image scales to the clock's. */
    data class Item(
        val icon: Bitmap,
        val text: String,
    )
}

/** [widget] decoded, or null when it is empty or breaks a bound of widget.go. */
internal fun glassesWidget(widget: Widget): GlassesWidget? {
    if (widget.items.isEmpty()) return null
    if (widget.items.size > MAX_ITEMS) return malformed("${widget.items.size} items")
    val items =
        widget.items.map { item ->
            val text = item.text
            if (text.codePointCount(0, text.length) > MAX_TEXT_CODE_POINTS || text.any(Char::isISOControl)) {
                return malformed("text out of bounds")
            }
            GlassesWidget.Item(decodeIcon(item.icon) ?: return malformed("icon out of bounds"), text)
        }
    return GlassesWidget(items)
}

private fun malformed(why: String): GlassesWidget? {
    Log.w(GLASSES_LOG_TAG, "Malformed widget: $why")
    return null
}

// The PNG that [icon] encodes, or null when it is not a PNG data URI within the bounds. widget.go takes
// standard padded base64 alone, so another alphabet, missing padding, or a line break makes it malformed.
private fun decodeIcon(icon: String): Bitmap? {
    if (!icon.startsWith(ICON_PREFIX)) return null
    val data = icon.substring(ICON_PREFIX.length)
    // Base64 holds 3 bytes in 4 characters, the last 2 possibly padding; refuse a larger icon before
    // decoding it.
    if (data.length % 4 != 0 || data.length / 4 * 3 > MAX_ICON_BYTES + 2) return null
    val bytes =
        try {
            Base64.getDecoder().decode(data)
        } catch (_: IllegalArgumentException) {
            return null
        }
    val sides = 1..MAX_ICON_SIDE
    val png = BoundedPng.of(bytes, MAX_ICON_BYTES) ?: return null
    return if (png.width in sides && png.height in sides) png.decode() else null
}
