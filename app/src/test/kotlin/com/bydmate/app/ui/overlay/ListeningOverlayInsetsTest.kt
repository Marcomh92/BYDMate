package com.bydmate.app.ui.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure fallback-inset derivation for [deriveFallbackInsets] (API 29 and the API 30+ fallback
 * in `overlayInsets`): the vertical difference between the real and app-usable display bounds
 * is split between the status bar (top) and the navigation bar (bottom), except in landscape
 * with a side navigation bar, where the whole vertical difference is the top decoration.
 *
 * This pins the C1 fix: the derivation must be position-independent and must never charge the
 * whole difference to one side in portrait, let an oversized status bar height overflow the
 * consumed height, or let degenerate metrics (non-positive dimensions, a usable height at
 * least the real height) leak negative or oversized insets into the overlay clamp.
 */
class ListeningOverlayInsetsTest {

    // Portrait: 191px consumed height (2400 real - 2209 usable) split by the status bar.

    @Test
    fun `portrait consumed height splits between status top and bottom remainder`() {
        val result = deriveFallbackInsets(
            realWidthPx = 1080,
            realHeightPx = 2400,
            usableWidthPx = 1080,
            usableHeightPx = 2209,
            statusBarPx = 128,
        )

        assertEquals(OverlayInsets(topPx = 128, bottomPx = 63), result)
    }

    @Test
    fun `portrait status smaller than consumed height leaves the larger bottom remainder`() {
        val result = deriveFallbackInsets(
            realWidthPx = 1080,
            realHeightPx = 2400,
            usableWidthPx = 1080,
            usableHeightPx = 2209,
            statusBarPx = 63,
        )

        assertEquals(OverlayInsets(topPx = 63, bottomPx = 128), result)
    }

    @Test
    fun `portrait status larger than consumed height clamps top to the consumed height`() {
        // Int.MAX_VALUE also pins that clamping an extreme status height cannot overflow
        // into a negative top or bottom inset.
        val result = deriveFallbackInsets(
            realWidthPx = 1080,
            realHeightPx = 2400,
            usableWidthPx = 1080,
            usableHeightPx = 2209,
            statusBarPx = Int.MAX_VALUE,
        )

        assertEquals(OverlayInsets(topPx = 191, bottomPx = 0), result)
    }

    @Test
    fun `portrait zero status bar charges the whole consumed height to the bottom`() {
        val result = deriveFallbackInsets(
            realWidthPx = 1080,
            realHeightPx = 2400,
            usableWidthPx = 1080,
            usableHeightPx = 2209,
            statusBarPx = 0,
        )

        assertEquals(OverlayInsets(topPx = 0, bottomPx = 191), result)
    }

    @Test
    fun `portrait negative status bar clamps to zero top`() {
        val result = deriveFallbackInsets(
            realWidthPx = 1080,
            realHeightPx = 2400,
            usableWidthPx = 1080,
            usableHeightPx = 2209,
            statusBarPx = -128,
        )

        assertEquals(OverlayInsets(topPx = 0, bottomPx = 191), result)
    }

    @Test
    fun `portrait usable height equal to real height yields zero insets`() {
        val result = deriveFallbackInsets(
            realWidthPx = 1080,
            realHeightPx = 2400,
            usableWidthPx = 1080,
            usableHeightPx = 2400,
            statusBarPx = 128,
        )

        assertEquals(OverlayInsets(topPx = 0, bottomPx = 0), result)
    }

    @Test
    fun `portrait usable height larger than real height yields zero insets`() {
        val result = deriveFallbackInsets(
            realWidthPx = 1080,
            realHeightPx = 2400,
            usableWidthPx = 1080,
            usableHeightPx = 2500,
            statusBarPx = 128,
        )

        assertEquals(OverlayInsets(topPx = 0, bottomPx = 0), result)
    }

    @Test
    fun `portrait usable width larger than real width still splits the consumed height`() {
        // A wider usable width only disables the landscape side-bar branch; it must not
        // zero the insets (only a usable height at least the real height does that).
        val result = deriveFallbackInsets(
            realWidthPx = 1080,
            realHeightPx = 2400,
            usableWidthPx = 1200,
            usableHeightPx = 2209,
            statusBarPx = 128,
        )

        assertEquals(OverlayInsets(topPx = 128, bottomPx = 63), result)
    }

    // Landscape: a side navigation bar (usable width below real width) takes the whole
    // vertical difference at the top; without one the consumed height splits as in portrait.

    @Test
    fun `landscape side navigation bar charges the whole consumed height to the top`() {
        // Status 0 keeps this distinguishable from the portrait split: without the
        // landscape branch the split would yield (0, 63) instead of (63, 0).
        val result = deriveFallbackInsets(
            realWidthPx = 2400,
            realHeightPx = 1080,
            usableWidthPx = 2274,
            usableHeightPx = 1017,
            statusBarPx = 0,
        )

        assertEquals(OverlayInsets(topPx = 63, bottomPx = 0), result)
    }

    @Test
    fun `landscape side navigation bar of one pixel still takes the side branch`() {
        val result = deriveFallbackInsets(
            realWidthPx = 2400,
            realHeightPx = 1080,
            usableWidthPx = 2399,
            usableHeightPx = 1017,
            statusBarPx = 10,
        )

        assertEquals(OverlayInsets(topPx = 63, bottomPx = 0), result)
    }

    @Test
    fun `landscape bottom-only bar splits the consumed height between top and bottom`() {
        // Usable width equals real width, so there is no side bar: 180px consumed height
        // splits into the 63px status bar and a 117px bottom bar.
        val result = deriveFallbackInsets(
            realWidthPx = 2400,
            realHeightPx = 1080,
            usableWidthPx = 2400,
            usableHeightPx = 900,
            statusBarPx = 63,
        )

        assertEquals(OverlayInsets(topPx = 63, bottomPx = 117), result)
    }

    @Test
    fun `square display is not treated as landscape with a side bar`() {
        // The landscape test is strict (realWidth > realHeight): equal dimensions with a
        // narrower usable width still split the consumed height portrait-style.
        val result = deriveFallbackInsets(
            realWidthPx = 1000,
            realHeightPx = 1000,
            usableWidthPx = 900,
            usableHeightPx = 900,
            statusBarPx = 40,
        )

        assertEquals(OverlayInsets(topPx = 40, bottomPx = 60), result)
    }

    // Degenerate metrics: any non-positive dimension yields (0, 0). Four cases are
    // discriminating (without the guard they would yield nonzero insets); zero real height
    // is not, because the vertical difference already clamps to 0 without it, and is kept
    // only to document the any-non-positive-dimension contract.

    @Test
    fun `non-positive dimensions yield zero insets`() {
        val cases = listOf(
            "zero real width" to deriveFallbackInsets(
                realWidthPx = 0,
                realHeightPx = 2400,
                usableWidthPx = 1080,
                usableHeightPx = 2209,
                statusBarPx = 128,
            ),
            "zero real height" to deriveFallbackInsets(
                realWidthPx = 1080,
                realHeightPx = 0,
                usableWidthPx = 1080,
                usableHeightPx = 2209,
                statusBarPx = 128,
            ),
            "zero usable width" to deriveFallbackInsets(
                realWidthPx = 1080,
                realHeightPx = 2400,
                usableWidthPx = 0,
                usableHeightPx = 2209,
                statusBarPx = 128,
            ),
            "zero usable height" to deriveFallbackInsets(
                realWidthPx = 1080,
                realHeightPx = 2400,
                usableWidthPx = 1080,
                usableHeightPx = 0,
                statusBarPx = 128,
            ),
            "negative usable height in landscape" to deriveFallbackInsets(
                realWidthPx = 2400,
                realHeightPx = 1080,
                usableWidthPx = 2274,
                usableHeightPx = -1,
                statusBarPx = 128,
            ),
        )

        for ((name, result) in cases) {
            assertEquals(name, OverlayInsets(topPx = 0, bottomPx = 0), result)
        }
    }
}

/*
 * Logic Verified: deriveFallbackInsets portrait split (status top, remainder bottom), status
 * smaller than the consumed height, clamping of oversized status incl. Int.MAX_VALUE, zero
 * and negative status coercion, consumed height zero and negative (usable height at least the
 * real height), a wider usable width not zeroing portrait insets, the landscape side-bar
 * branch (incl. the one-pixel boundary and independence from the status height), the
 * landscape bottom-only split, the strict square-display boundary, and non-positive
 * dimensions yielding (0, 0).
 * Bugs Documented: none (no production defect found; the C1 fix this pins is already in
 * ListeningOverlay.kt).
 * Fakes Updated: none (pure function, no doubles needed).
 * Review Status: dedicated test review round 1 - approved; L1/N1/N2 fixed.
 */
