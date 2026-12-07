// Tests the logo's frames: the greeting's ring over the name or typed text, the farewell's collapse or erasure.
package com.fghbuild.gomode.glasses

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassesLogoTest {
    @Test
    fun imageDisplaysGetARingThatClosesAroundACheckMarkOverTheName() {
        val steps = greetingSteps(images = true, width = 640, height = 480, animate = true)
        val images = steps.map { (it.frame as GlassesFrame.Image).image }
        // The ring is half the shorter side wide; the name sits under it from the first frame.
        assertTrue(images.all { it.width == 240 && it.height > 240 })
        val labelLit = { i: Int -> (0 until 240).any { x -> Color.green(images[i].getPixel(x, 240 + 40)) > 0 } }
        assertTrue(labelLit(0))
        // The ring starts at the top and closes clockwise: its left edge lights only at the end of the sweep.
        val leftEdge = { i: Int -> images[i].getPixel(10, 120) }
        assertEquals(Color.BLACK, leftEdge(0))
        assertTrue(Color.green(leftEdge(images.lastIndex)) > 0)
        // The check mark's corner appears only in the last frames.
        val corner = { i: Int -> images[i].getPixel(105, 158) }
        assertEquals(Color.BLACK, corner(images.size / 2))
        assertTrue(Color.green(corner(images.lastIndex)) > 0)
        assertTrue(steps.sumOf { it.durationMs } < 10_000L)
    }

    @Test
    fun textDisplaysGetTheMessageTyped() {
        val steps = greetingSteps(images = false, width = 576, height = 288, animate = true)
        val texts = steps.map { (it.frame as GlassesFrame.Text).text }
        assertTrue(texts.zipWithNext().all { (a, b) -> b.startsWith(a) && b.length > a.length })
        assertEquals(GREETING_TEXT, texts.last())
        assertTrue(steps.sumOf { it.durationMs } < 10_000L)
    }

    @Test
    fun withoutAnimationsOnlyTheFinalFrameShows() {
        val steps = greetingSteps(images = false, width = 576, height = 288, animate = false)
        assertEquals(listOf(GreetingStep(GlassesFrame.Text(GREETING_TEXT), GREETING_HOLD_MS)), steps)
        val still = greetingSteps(images = true, width = 256, height = 256, animate = false)
        assertEquals(1, still.size)
        assertTrue((still.single().frame as GlassesFrame.Image).image.height <= 256)
        assertTrue(farewellSteps(images = true, width = 256, height = 256, animate = false).isEmpty())
    }

    @Test
    fun imageDisplaysSeeTheLogoCollapseIntoALineThenADot() {
        val still = greetingSteps(images = true, width = 640, height = 480, animate = false)
        val logo = (still.single().frame as GlassesFrame.Image).image
        val steps = farewellSteps(images = true, width = 640, height = 480, animate = true)
        val images = steps.map { (it.frame as GlassesFrame.Image).image }
        // Each frame keeps the logo's size, so the collapse stays where the logo showed.
        assertTrue(images.all { it.width == logo.width && it.height == logo.height })
        val lit = images.map(::litBounds)
        val logoLit = litBounds(logo)
        // The picture flattens into a line, then the line narrows to a dot at the centre.
        assertTrue(lit.first().height() < logoLit.height())
        assertTrue(lit.zipWithNext().all { (a, b) -> b.height() <= a.height() })
        val line = lit.indexOfFirst { it.height() < logo.height / 8 }
        assertTrue(lit.toString(), line in 1 until lit.lastIndex)
        assertTrue(lit.drop(line).zipWithNext().all { (a, b) -> b.width() < a.width() })
        val dot = lit.last()
        assertTrue(dot.toString(), dot.width() < logo.width / 8 && dot.height() < logo.width / 8)
        assertTrue(dot.toString(), dot.contains(logo.width / 2, logo.height / 2))
        assertTrue(steps.sumOf { it.durationMs } < 1_000L)
    }

    @Test
    fun textDisplaysSeeTheNameErased() {
        val steps = farewellSteps(images = false, width = 576, height = 288, animate = true)
        val texts = steps.map { (it.frame as GlassesFrame.Text).text }
        assertEquals(GREETING_LABEL, texts.first())
        assertTrue(texts.zipWithNext().all { (a, b) -> a.startsWith(b) && b.length < a.length && b.isNotEmpty() })
        assertTrue(steps.sumOf { it.durationMs } < 1_000L)
    }
}

// The smallest rectangle that holds every pixel of [image] that is not black.
private fun litBounds(image: Bitmap): Rect {
    val bounds = Rect()
    for (y in 0 until image.height) {
        for (x in 0 until image.width) {
            if (image.getPixel(x, y) != Color.BLACK) bounds.union(x, y, x + 1, y + 1)
        }
    }
    return bounds
}
