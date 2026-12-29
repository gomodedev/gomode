// Tests which icon a service's page leaves for its notifications, its size, and when it goes away.
package com.fghbuild.gomode.service

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import com.fghbuild.gomode.testing.jsonResponse
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServiceIconsTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val icons by lazy { ServiceIcons(folder.root.resolve("icons")) }

    private fun image(
        size: Int,
        color: Int = Color.RED,
    ) = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun png(size: Int) =
        ByteArrayOutputStream().also { image(size).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    private fun shown(icon: Icon?): Bitmap? =
        icon?.let {
            val drawable = checkNotNull(it.loadDrawable(RuntimeEnvironment.getApplication()))
            (drawable as BitmapDrawable).bitmap
        }

    @Test
    fun aPageLeavesItsLargestIconAndTheNextPageReplacesIt() =
        runTest {
            val first = PageIcon(icons, WORK)
            first.offer(image(32))
            first.offer(image(192))
            first.offer(image(48))
            assertEquals(192, shown(icons.icon(WORK))?.width)

            first.close()
            PageIcon(icons, WORK).offer(image(64, Color.BLUE))
            // The replaced page's download can finish late.
            first.offer(image(256))
            assertEquals(Color.BLUE, shown(icons.icon(WORK))?.getPixel(0, 0))
        }

    @Test
    fun aHugeIconIsStoredAtNotificationSize() =
        runTest {
            icons.save(WORK, image(1024))
            assertEquals(256, shown(icons.icon(WORK))?.width)
        }

    @Test
    fun aDeletedServiceLosesItsIcon() =
        runTest {
            icons.save(WORK, image(32))
            icons.save(HOME, image(32))
            icons.retain(setOf(HOME))
            assertNull(icons.icon(WORK))
            assertNotNull(icons.icon(HOME))
        }

    // A failed or oversized download leaves the favicon that WebView already delivered.
    @Test
    fun aTouchIconReplacesASmallerFaviconOnlyOnceItDownloads() =
        runTest {
            MockWebServer().use { server ->
                val touch = server.url("/touch.png").toString()
                val page = PageIcon(icons, WORK)
                page.offer(image(32))
                server.enqueue(MockResponse().setResponseCode(404))
                page.offer(touch)
                server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(1024 * 1024 + 1))))
                page.offer(touch)
                server.enqueue(jsonResponse("{}"))
                page.offer(touch)
                assertEquals(32, shown(icons.icon(WORK))?.width)

                server.enqueue(MockResponse().setBody(Buffer().write(png(192))))
                page.offer(touch)
                assertEquals(192, shown(icons.icon(WORK))?.width)
            }
        }

    private companion object {
        const val WORK = "https://work.example"
        const val HOME = "https://home.example"
    }
}
