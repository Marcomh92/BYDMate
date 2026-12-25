package com.bydmate.app.ui.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

/** Zoom, pan, swipe-to-close and decode sizing maths of the fullscreen card image viewer. */
class CardImageViewerMathTest {

    private val square = ViewerLayout(PixelSize(1000, 1000), PixelSize(1000, 1000))

    /** A 2:1 image in a square container: letterboxed above and below at 1x. */
    private val letterboxed = ViewerLayout(PixelSize(1000, 500), PixelSize(1000, 1000))

    @Test
    fun `transform clamps the scale and anchors the zoom with the clamped factor`() {
        val atMax = ViewerZoom.transform(ViewerTransform(scale = 4f), ViewerZoomStep(10f, 100f, 0f), square)
        assertEquals(ViewerTransform(5f, -25f, 0f), atMax)

        val atMin = ViewerZoom.transform(ViewerTransform(2f, 300f, 200f), ViewerZoomStep(0.01f, 100f, 100f), square)
        assertEquals(ViewerTransform(1f, 0f, 0f), atMin)
    }

    @Test
    fun `transform keeps the image point under a moving pinch centroid`() {
        val current = ViewerTransform(2f, 100f, 50f)

        val next = ViewerZoom.transform(current, ViewerZoomStep(1.5f, 200f, 100f, panX = 10f, panY = -20f), square)

        assertEquals(ViewerTransform(3f, 60f, 5f), next)
        // The image point that was at (200, 100) is now at (210, 80).
        assertEquals(210f, (200f - current.offsetX) / current.scale * next.scale + next.offsetX, 0.001f)
        assertEquals(80f, (100f - current.offsetY) / current.scale * next.scale + next.offsetY, 0.001f)
    }

    @Test
    fun `panning stops at the image edges on each axis and centres an axis smaller than the container`() {
        fun pan(scale: Float, x: Float, y: Float) = ViewerZoom.transform(
            ViewerTransform(scale = scale),
            ViewerZoomStep(1f, 0f, 0f, panX = x, panY = y),
            letterboxed,
        )

        assertEquals(ViewerTransform(3f, 1000f, 250f), pan(3f, 10_000f, 10_000f))
        assertEquals(ViewerTransform(3f, -1000f, -250f), pan(3f, -10_000f, -10_000f))
        assertEquals("image lower than the container", ViewerTransform(1.5f, 250f, 0f), pan(1.5f, 900f, 900f))
        assertEquals("nothing to pan at 1x", ViewerTransform(), pan(1f, 900f, 900f))
    }

    @Test
    fun `double tap zooms at the tap point, clamped to the edges, and toggles back to 1x`() {
        val zoomed = ViewerZoom.doubleTap(ViewerTransform(), 100f, 50f, square)
        assertEquals(ViewerTransform(2.5f, -150f, -75f), zoomed)

        assertEquals(ViewerTransform(), ViewerZoom.doubleTap(zoomed, 400f, 400f, square))

        val nearEdge = ViewerZoom.doubleTap(ViewerTransform(), 0f, 400f, letterboxed)
        assertEquals(ViewerTransform(2.5f, 0f, -125f), nearEdge)
    }

    @Test
    fun `settle recentres a barely zoomed image and leaves a zoomed one alone`() {
        assertEquals(ViewerTransform(), ViewerZoom.settle(ViewerTransform(1.04f, 12f, -7f)))
        assertEquals(ViewerTransform(1.05f, 12f, -7f), ViewerZoom.settle(ViewerTransform(1.05f, 12f, -7f)))
    }

    @Test
    fun `fittedSize fills the limiting side including upscaling and is empty for an empty image`() {
        val container = PixelSize(1000, 1000)

        assertEquals(PixelSize(1000, 500), ViewerZoom.fittedSize(PixelSize(200, 100), container))
        assertEquals(PixelSize(250, 1000), ViewerZoom.fittedSize(PixelSize(1000, 4000), container))
        assertEquals(PixelSize(0, 0), ViewerZoom.fittedSize(PixelSize(0, 100), container))
    }

    @Test
    fun `swipe dismisses by distance or outward fling only`() {
        val thresholds = ViewerSwipeThresholds(distance = 200f, velocity = 1000f)
        val cases = listOf(
            Triple("distance reached", ViewerSwipeRelease(0f, 200f, 0f, 0f), true),
            Triple("diagonal distance reached", ViewerSwipeRelease(-120f, 160f, 0f, 0f), true),
            Triple("short slow drag", ViewerSwipeRelease(0f, 199f, 0f, 999f), false),
            Triple("fling at the minimum drag", ViewerSwipeRelease(0f, 50f, 0f, 1000f), true),
            Triple("upward fling", ViewerSwipeRelease(0f, -100f, 0f, -1500f), true),
            Triple("fling below the minimum drag", ViewerSwipeRelease(0f, 49f, 0f, 5000f), false),
            Triple("sideways fling", ViewerSwipeRelease(0f, 100f, 5000f, 0f), false),
            Triple("flung back", ViewerSwipeRelease(0f, 300f, 0f, -1000f), false),
            Triple("drifting back slowly", ViewerSwipeRelease(0f, 300f, 0f, -999f), true),
            Triple("no drag", ViewerSwipeRelease(0f, 0f, 5000f, 5000f), false),
        )

        for ((name, release, expected) in cases) {
            assertEquals(name, expected, ViewerSwipe.shouldDismiss(release, thresholds))
        }
    }

    @Test
    fun `scrim fraction fades linearly within 0 and 1`() {
        assertEquals(1f, ViewerSwipe.scrimFraction(0f, 400f), 0f)
        assertEquals(0.75f, ViewerSwipe.scrimFraction(100f, 400f), 0f)
        assertEquals(0f, ViewerSwipe.scrimFraction(900f, 400f), 0f)
        assertEquals(1f, ViewerSwipe.scrimFraction(-50f, 400f), 0f)
        assertEquals("unmeasured container", 1f, ViewerSwipe.scrimFraction(100f, 0f), 0f)
    }

    @Test
    fun `decode bounds follow the display orientation and cap at 1920 by 1080`() {
        assertEquals(PixelSize(1920, 1080), ViewerDecodeSize.bounds(2560, 1600))
        assertEquals(PixelSize(1080, 1920), ViewerDecodeSize.bounds(1600, 2560))
        assertEquals(PixelSize(1280, 720), ViewerDecodeSize.bounds(1280, 720))
        assertEquals(PixelSize(1, 1), ViewerDecodeSize.bounds(0, 0))
    }

    @Test
    fun `decode target fits the bounds without upscaling or collapsing a side to zero`() {
        val bounds = PixelSize(1920, 1080)

        assertEquals(PixelSize(1440, 1080), ViewerDecodeSize.target(PixelSize(4000, 3000), bounds))
        assertEquals(PixelSize(1920, 960), ViewerDecodeSize.target(PixelSize(4000, 2000), bounds))
        assertEquals(PixelSize(640, 480), ViewerDecodeSize.target(PixelSize(640, 480), bounds))
        assertEquals(PixelSize(1920, 1), ViewerDecodeSize.target(PixelSize(100_000, 2), bounds))
    }

    @Test
    fun `sample size is the largest power of two that stays at least the target size`() {
        val target = PixelSize(1440, 1080)

        assertEquals(2, ViewerDecodeSize.sampleSize(PixelSize(2880, 2160), target))
        assertEquals(1, ViewerDecodeSize.sampleSize(PixelSize(2879, 2160), target))
        assertEquals(1, ViewerDecodeSize.sampleSize(PixelSize(2880, 2159), target))
        assertEquals(4, ViewerDecodeSize.sampleSize(PixelSize(6000, 4500), target))
    }
}
