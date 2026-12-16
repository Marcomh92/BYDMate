package com.bydmate.app.ui.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-geometry pins for [computeCardLayout]: the card window docks at the pill x, directly below
 * the lower of the dialog/pill bottom edges plus the gap, clamped in width and capped in height,
 * and refused when the remaining space is too small.
 *
 * Adversary notes (T2: every distinct branch + domain boundary):
 * - y must take the MAX of the two bottoms (a dialog that collapsed above the pill must not pull
 *   the card up over the pill, and vice versa).
 * - x tracks the pill but must be shoved left / clamped when the pill sits near or past the right
 *   edge, and coerced from negative values.
 * - width prefers the 480 dp cap, shrinks to the available strip, floors at 240 dp, and degrades
 *   below the floor (rather than vanishing) on ultra-narrow screens.
 * - height is the smaller of the available space and the 35% screen cap; the float cap truncates,
 *   so exact-equality tests use available-bound cases and cap cases assert a ±1 range.
 * - refusal is strict `<` on the 120 dp minimum: exactly-minimum is accepted, one pixel below is
 *   not; degenerate screens (zero/negative height) refuse.
 * Consciously skipped: zero/negative density (unphysical — metrics always report > 0), Int
 * overflow on pixel sums (screen pixels are small bounded ints).
 */
class CardLayoutTest {

    @Test fun `card docks at the pill x below the dialog plus the gap`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 500), 1080, 1f)

        assertEquals(CardLayout(x = 40, y = 328, width = 480, maxHeightPx = 156), layout)
    }

    @Test fun `y follows the pill when the pill hangs lower than the dialog`() {
        val layout = computeCardLayout(geo(x = 40, pill = 400, dialog = 250, screenH = 600), 1080, 1f)

        assertEquals(CardLayout(x = 40, y = 408, width = 480, maxHeightPx = 176), layout)
    }

    @Test fun `x tracks the pill x`() {
        val layout = computeCardLayout(geo(x = 200, pill = 200, dialog = 320, screenH = 500), 1080, 1f)

        assertEquals(CardLayout(x = 200, y = 328, width = 480, maxHeightPx = 156), layout)
    }

    @Test fun `width caps at the max on wide screens`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 500), 2560, 1f)

        assertEquals(480, layout?.width)
    }

    @Test fun `width shrinks to the available strip on narrow screens`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 500), 400, 1f)

        assertEquals(CardLayout(x = 40, y = 328, width = 352, maxHeightPx = 156), layout)
    }

    @Test fun `minimum width floor holds and the card shifts left to stay on screen`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 500), 260, 1f)

        assertEquals(CardLayout(x = 12, y = 328, width = 240, maxHeightPx = 156), layout)
    }

    @Test fun `pill near the right edge shifts the card left`() {
        val layout = computeCardLayout(geo(x = 1000, pill = 200, dialog = 320, screenH = 500), 1080, 1f)

        assertEquals(CardLayout(x = 832, y = 328, width = 240, maxHeightPx = 156), layout)
    }

    @Test fun `negative pill x clamps to zero`() {
        val layout = computeCardLayout(geo(x = -50, pill = 200, dialog = 320, screenH = 500), 1080, 1f)

        assertEquals(CardLayout(x = 0, y = 328, width = 480, maxHeightPx = 156), layout)
    }

    @Test fun `ultra-narrow screens degrade below the floor instead of vanishing`() {
        val layout = computeCardLayout(geo(x = 10, pill = 200, dialog = 320, screenH = 500), 100, 1f)

        assertEquals(CardLayout(x = 8, y = 328, width = 84, maxHeightPx = 156), layout)
    }

    @Test fun `height caps near 35 percent of the screen on tall screens`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 2000), 1080, 1f)

        assertTrue("capped height must sit at the 35% line, got ${layout?.maxHeightPx}", layout != null)
        assertTrue(
            "2000px * 0.35 = 700, float truncation may shave one, got ${layout?.maxHeightPx}",
            layout!!.maxHeightPx in 699..700,
        )
        assertTrue("the cap, not the available space, must bind here", layout.maxHeightPx < 2000 - 328 - 16)
    }

    @Test fun `exactly the minimum available space is accepted`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 464), 1080, 1f)

        assertEquals(CardLayout(x = 40, y = 328, width = 480, maxHeightPx = 120), layout)
    }

    @Test fun `one pixel below the minimum available space is refused`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 463), 1080, 1f)

        assertNull("119px available < 120dp minimum must refuse", layout)
    }

    @Test fun `cramped space below a low dialog is refused`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 400, screenH = 500), 1080, 1f)

        assertNull("76px available must refuse", layout)
    }

    @Test fun `degenerate zero and negative screens are refused`() {
        assertNull(computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 0), 1080, 1f))
        assertNull(computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = -100), 1080, 1f))
    }

    @Test fun `density scales every pixel term`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 1000), 1080, 2f)

        assertTrue("expected a layout, got null", layout != null)
        assertEquals(40, layout!!.x)
        assertEquals(336, layout.y)
        assertEquals(960, layout.width)
        assertTrue("35% cap with float truncation, got ${layout.maxHeightPx}", layout.maxHeightPx in 349..350)
    }

    @Test fun `fractional density truncates like the production rounding`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 1000), 1080, 1.5f)

        assertTrue("expected a layout, got null", layout != null)
        assertEquals(40, layout!!.x)
        assertEquals(332, layout.y)
        assertEquals(720, layout.width)
        assertTrue("35% cap with float truncation, got ${layout.maxHeightPx}", layout.maxHeightPx in 349..350)
    }

    @Test fun `max width constant is 480dp`() {
        assertEquals(480, CARD_MAX_WIDTH_DP)
    }

    @Test fun `zero screen width degrades to a one-pixel strip instead of vanishing`() {
        val layout = computeCardLayout(geo(x = 40, pill = 200, dialog = 320, screenH = 500), 0, 1f)

        assertEquals(CardLayout(x = 0, y = 328, width = 1, maxHeightPx = 156), layout)
    }

    private fun geo(x: Int, pill: Int, dialog: Int, screenH: Int) =
        OverlayGeometry(x = x, pillBottomY = pill, dialogBottomY = dialog, screenHeightPx = screenH)
}

// Logic Verified: dock x/y incl. max-bottom choice, width cap/shrink/floor/degrade,
// right-edge shift, negative-x clamp, zero-width one-pixel degrade, tall-screen 35% cap (range),
// min-available boundary accept/refuse, cramped + degenerate refusal, 1x/2x/1.5x density
// arithmetic, constant pin.
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none (pure function — no doubles needed).
// Review Status: reviewer round 1 findings applied (structural-equality tautology dropped for the
// zero-width degrade case).
