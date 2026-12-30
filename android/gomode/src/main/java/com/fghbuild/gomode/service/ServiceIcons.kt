// Keeps each service's icon, as its page declares it, for the notifications that name the service.
//
// Android draws a notification's small icon from its alpha alone, so that one stays Go Mode's. The service's
// icon is the large icon of its alerts and of the call alert, and the caller's picture in the voice notification.
//
// WebView downloads a page's favicon by itself, but reports none in SVG, and only the address of an
// apple-touch-icon, which is usually larger. PageIcon downloads that one from the service's origin and keeps
// the largest image. The cache holds one PNG per service address: a notification can come before any page of the
// service loads in this process, and the next page load restores an icon that Android cleared.
package com.fghbuild.gomode.service

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Icon
import android.util.Log
import android.webkit.CookieManager
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

private const val TAG = "GoModeServiceIcons"

// A notification shows at most 64 dp, which is 256 pixels at the highest density.
private const val MAX_PIXELS = 256
private const val MAX_DOWNLOAD_BYTES = 1L shl 20

internal class ServiceIcons(
    private val directory: File,
) {
    // Serializes the changes to the directory; a reader sees a whole file, since a rename publishes it.
    private val changes = Mutex()

    /** The icon of the service at [serviceURL], or null when none is known. Reads one small file. */
    fun icon(serviceURL: String): Icon? {
        val png =
            try {
                file(serviceURL).readBytes()
            } catch (_: FileNotFoundException) {
                return null
            } catch (error: IOException) {
                Log.w(TAG, "Service icon not read", error)
                return null
            }
        return Icon.createWithData(png, 0, png.size)
    }

    suspend fun save(
        serviceURL: String,
        image: Bitmap,
    ) = change {
        directory.mkdirs()
        val written = File(directory, "written")
        val longest = maxOf(image.width, image.height)
        val scaled =
            if (longest <= MAX_PIXELS) {
                image
            } else {
                image.scale(
                    (image.width * MAX_PIXELS / longest).coerceAtLeast(1),
                    (image.height * MAX_PIXELS / longest).coerceAtLeast(1),
                )
            }
        // compress reports a failed write, such as on full storage, only in its result.
        val complete = written.outputStream().use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (!complete) throw IOException("Service icon not written")
        if (!written.renameTo(file(serviceURL))) throw IOException("Service icon not renamed")
    }

    /** Deletes the icons of all services but those at [serviceURLs]. */
    suspend fun retain(serviceURLs: Set<String>) =
        change {
            val kept = serviceURLs.map(::file)
            directory.listFiles()?.filter { it !in kept }?.forEach { it.delete() }
        }

    // An icon is decoration: a full or broken storage must not end the page or the settings that offered the change.
    private suspend fun change(block: () -> Unit) =
        changes.withLock {
            withContext(Dispatchers.IO) {
                try {
                    block()
                } catch (error: IOException) {
                    Log.w(TAG, "Service icons not changed", error)
                }
            }
        }

    private fun file(serviceURL: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(serviceURL.encodeToByteArray())
        return File(directory, digest.toHexString() + ".png")
    }
}

/**
 * Saves the largest icon that the documents of one WebView offer for the service at [serviceURL]; among equally
 * large ones, the last to download. Main thread only.
 *
 * It does not start over with each document: WebView can report a document's icon before both onPageStarted and
 * the document-start message, so neither tells which document an icon belongs to. A service that changes to a
 * smaller icon therefore keeps the larger one until its WebView is rebuilt.
 */
internal class PageIcon(
    private val icons: ServiceIcons,
    private val serviceURL: String,
) {
    private var pixels = 0

    suspend fun offer(image: Bitmap) {
        val offered = minOf(image.width, image.height)
        if (offered < pixels) return
        pixels = offered
        icons.save(serviceURL, image)
    }

    /** Offers the image at [url], which the caller checked to be on the service's origin. */
    suspend fun offer(url: String) {
        val image =
            try {
                withContext(Dispatchers.IO) { download(url) }
            } catch (error: IOException) {
                Log.w(TAG, "Service icon not downloaded", error)
                return
            }
        offer(image)
    }

    private fun download(url: String): Bitmap {
        val request = Request.Builder().url(url)
        CookieManager.getInstance().getCookie(url)?.let { request.header("Cookie", it) }
        val bytes =
            credentialedHTTPClient.newCall(request.build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val source = response.body.source()
                if (source.request(MAX_DOWNLOAD_BYTES + 1)) throw IOException("Larger than $MAX_DOWNLOAD_BYTES bytes")
                source.readByteArray()
            }
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            // A small file can declare a huge image.
            decoder.setTargetSampleSize((maxOf(info.size.width, info.size.height) / MAX_PIXELS).coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
}
