// Writes an animated lossless WebP from frames that Bitmap.compress encodes, since Android encodes only still WebP.
//
// The container is the one https://developers.google.com/speed/webp/docs/riff_container describes:
//
//     RIFF <size u32> WEBP
//     VP8X <10> <flags: animation> <reserved 3> <canvas width - 1 u24> <canvas height - 1 u24>
//     ANIM <6>  <background BGRA u32> <loop count u16, 0 forever>
//     ANMF <16 + frame> <x / 2 u24> <y / 2 u24> <width - 1 u24> <height - 1 u24> <duration ms u24> <flags>
//          <the frame's VP8L chunk>
//     ...
//
// Integers are little-endian; a chunk of odd size is followed by a zero byte its size leaves out. The
// first frame covers the canvas; each later one holds only the rectangle where it differs from the one
// before, its left and top rounded down to even pixels as ANMF requires, and replaces those pixels
// without blending. The bytes depend only on the frames and their durations.
package com.fghbuild.gomode.glasses

import android.graphics.Bitmap
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One frame of an animation: [bitmap] shows for [durationMs]. */
internal class AnimationFrame(
    val bitmap: Bitmap,
    val durationMs: Long,
)

private const val MAX_U24 = 0xFFFFFF
private const val VP8X_ANIMATION = 0x02
private const val ANMF_NO_BLEND = 0x02
private const val RIFF_HEADER_BYTES = 12

/** The animated WebP of [frames], which all share the first frame's size, looping forever. */
internal fun animatedWebp(frames: List<AnimationFrame>): ByteArray {
    require(frames.isNotEmpty()) { "An animation needs a frame" }
    val width = frames.first().bitmap.width
    val height = frames.first().bitmap.height
    val body = ByteArrayOutputStream()
    body.write("WEBP".toByteArray())
    body.chunk("VP8X") {
        u8(VP8X_ANIMATION)
        u24(0)
        u24(width - 1)
        u24(height - 1)
    }
    body.chunk("ANIM") {
        u32(0)
        u16(0)
    }
    var previous: IntArray? = null
    for (frame in frames) {
        require(frame.bitmap.width == width && frame.bitmap.height == height) { "Frames differ in size" }
        require(frame.durationMs in 1..MAX_U24) { "Frame duration ${frame.durationMs} ms out of range" }
        val pixels = IntArray(width * height).also { frame.bitmap.getPixels(it, 0, width, 0, 0, width, height) }
        val changed = previous?.let { changedArea(it, pixels, width, height) } ?: Rect(0, 0, width, height)
        previous = pixels
        val region = Bitmap.createBitmap(frame.bitmap, changed.left, changed.top, changed.width(), changed.height())
        val image = losslessChunk(region)
        body.chunk("ANMF") {
            u24(changed.left / 2)
            u24(changed.top / 2)
            u24(changed.width() - 1)
            u24(changed.height() - 1)
            u24(frame.durationMs.toInt())
            u8(ANMF_NO_BLEND)
            write(image)
        }
    }
    val out = ByteArrayOutputStream()
    out.write("RIFF".toByteArray())
    out.write(le(4).putInt(body.size()).array())
    body.writeTo(out)
    return out.toByteArray()
}

// The smallest rectangle, its left and top even, that holds every pixel where [before] and [after]
// differ; a single pixel when none does, since a frame cannot be empty.
private fun changedArea(
    before: IntArray,
    after: IntArray,
    width: Int,
    height: Int,
): Rect {
    var left = width
    var top = height
    var right = 0
    var bottom = 0
    for (y in 0 until height) {
        for (x in 0 until width) {
            if (before[y * width + x] != after[y * width + x]) {
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x + 1)
                bottom = maxOf(bottom, y + 1)
            }
        }
    }
    if (left >= right) return Rect(0, 0, 1, 1)
    return Rect(left - left % 2, top - top % 2, right, bottom)
}

// The VP8L chunk, header and padding included, of [bitmap] as Bitmap.compress encodes it losslessly.
private fun losslessChunk(bitmap: Bitmap): ByteArray {
    val still = ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, it)) }
    val bytes = still.toByteArray()
    var at = RIFF_HEADER_BYTES
    while (at + 8 <= bytes.size) {
        val name = String(bytes, at, 4, Charsets.US_ASCII)
        val size = ByteBuffer.wrap(bytes, at + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val end = at + 8 + size + size % 2
        if (name == "VP8L") return bytes.copyOfRange(at, minOf(end, bytes.size))
        at = end
    }
    error("Bitmap.compress wrote no VP8L chunk")
}

private class ChunkWriter : ByteArrayOutputStream() {
    fun u8(value: Int) = write(value)

    fun u16(value: Int) = write(le(2).putShort(value.toShort()).array())

    fun u24(value: Int) {
        require(value in 0..MAX_U24) { "$value exceeds 24 bits" }
        write(le(4).putInt(value).array(), 0, 3)
    }

    fun u32(value: Int) = write(le(4).putInt(value).array())
}

private fun ByteArrayOutputStream.chunk(
    name: String,
    content: ChunkWriter.() -> Unit,
) {
    val payload = ChunkWriter().apply(content)
    write(name.toByteArray(Charsets.US_ASCII))
    write(le(4).putInt(payload.size()).array())
    payload.writeTo(this)
    if (payload.size() % 2 == 1) write(0)
}

private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
