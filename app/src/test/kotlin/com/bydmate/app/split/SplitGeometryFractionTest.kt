package com.bydmate.app.split

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1 split-interaction change: session geometry derives from the narrow fraction.
 * The default fraction reproduces the exact legacy layout; every other fraction moves
 * the junction while keeping both panes inside the full width.
 */
class SplitGeometryFractionTest {

    // ── Legacy compatibility ──────────────────────────────────────────────────

    @Test fun `default fraction junctions match the legacy split`() {
        assertEquals(1280, junctionXFor(SplitSide.RIGHT))
        assertEquals(640, junctionXFor(SplitSide.LEFT))
    }

    @Test fun `default fraction bounds reproduce the legacy layout exactly`() {
        val (wideR, narrowR) = boundsFor(SplitSide.RIGHT)
        assertEquals("RIGHT wide", SplitBounds(0, 84, 1280, 990), wideR)
        assertEquals("RIGHT narrow", SplitBounds(1280, 84, 1920, 990), narrowR)
        val (wideL, narrowL) = boundsFor(SplitSide.LEFT)
        assertEquals("LEFT wide", SplitBounds(640, 84, 1920, 990), wideL)
        assertEquals("LEFT narrow", SplitBounds(0, 84, 640, 990), narrowL)
    }

    @Test fun `explicit default fraction matches the implicit default`() {
        for (side in SplitSide.entries) {
            val (wideDefault, narrowDefault) = boundsFor(side)
            val (wideExplicit, narrowExplicit) = boundsFor(side, DEFAULT_NARROW_FRACTION)
            assertEquals(wideDefault, wideExplicit)
            assertEquals(narrowDefault, narrowExplicit)
            assertEquals(junctionXFor(side), junctionXFor(side, DEFAULT_NARROW_FRACTION))
        }
    }

    // ── Junction tracks the fraction ──────────────────────────────────────────

    @Test fun `a quarter narrow pane splits at 1440 on the right and 480 on the left`() {
        val (wideR, narrowR) = boundsFor(SplitSide.RIGHT, 0.25f)
        assertEquals(SplitBounds(0, 84, 1440, 990), wideR)
        assertEquals(SplitBounds(1440, 84, 1920, 990), narrowR)
        val (wideL, narrowL) = boundsFor(SplitSide.LEFT, 0.25f)
        assertEquals(SplitBounds(480, 84, 1920, 990), wideL)
        assertEquals(SplitBounds(0, 84, 480, 990), narrowL)
    }

    @Test fun `a half narrow pane splits the screen evenly`() {
        for (side in SplitSide.entries) {
            assertEquals(960, junctionXFor(side, 0.5f))
            val (wide, narrow) = boundsFor(side, 0.5f)
            assertEquals(960, wide.right - wide.left)
            assertEquals(960, narrow.right - narrow.left)
        }
    }

    @Test fun `a non-default fraction moves the split`() {
        val defaultJunction = junctionXFor(SplitSide.RIGHT)
        val movedJunction = junctionXFor(SplitSide.RIGHT, 0.4f)
        assertTrue("0.4 must move the junction, got $movedJunction", movedJunction != defaultJunction)
        assertEquals(1152, movedJunction)
        assertEquals(768, junctionXFor(SplitSide.LEFT, 0.4f))
    }

    // ── Structural invariants across fractions ───────────────────────────────

    @Test fun `narrow and wide widths always sum to the full width`() {
        for (side in SplitSide.entries) {
            for (fraction in listOf(0.2f, 0.25f, 1f / 3f, 0.4f, 0.5f, 0.8f)) {
                val (wide, narrow) = boundsFor(side, fraction)
                assertEquals(
                    "side=$side fraction=$fraction",
                    1920, (wide.right - wide.left) + (narrow.right - narrow.left),
                )
            }
        }
    }

    @Test fun `the junction is exactly the shared boundary of both panes`() {
        for (side in SplitSide.entries) {
            for (fraction in listOf(0.2f, 0.25f, 1f / 3f, 0.4f, 0.5f, 0.8f)) {
                val junction = junctionXFor(side, fraction)
                val (wide, narrow) = boundsFor(side, fraction)
                when (side) {
                    SplitSide.RIGHT -> {
                        assertEquals(junction, wide.right)
                        assertEquals(junction, narrow.left)
                    }
                    SplitSide.LEFT -> {
                        assertEquals(junction, narrow.right)
                        assertEquals(junction, wide.left)
                    }
                }
            }
        }
    }

    @Test fun `vertical edges never move with the fraction`() {
        for (side in SplitSide.entries) {
            for (fraction in listOf(0.2f, 0.5f, 0.8f)) {
                val (wide, narrow) = boundsFor(side, fraction)
                assertEquals(84, wide.top)
                assertEquals(990, wide.bottom)
                assertEquals(84, narrow.top)
                assertEquals(990, narrow.bottom)
            }
        }
    }

    // ── Clamp edges ───────────────────────────────────────────────────────────

    @Test fun `minimum fraction puts the junction at the narrow-pane floor`() {
        assertEquals(1536, junctionXFor(SplitSide.RIGHT, MIN_NARROW_FRACTION))
        assertEquals(384, junctionXFor(SplitSide.LEFT, MIN_NARROW_FRACTION))
    }

    @Test fun `maximum fraction puts the junction at the narrow-pane ceiling`() {
        assertEquals(384, junctionXFor(SplitSide.RIGHT, MAX_NARROW_FRACTION))
        assertEquals(1536, junctionXFor(SplitSide.LEFT, MAX_NARROW_FRACTION))
    }

    @Test fun `out-of-range fractions behave as the clamped edge`() {
        assertEquals(junctionXFor(SplitSide.RIGHT, 0.2f), junctionXFor(SplitSide.RIGHT, 0.1f))
        assertEquals(junctionXFor(SplitSide.RIGHT, 0.8f), junctionXFor(SplitSide.RIGHT, 0.95f))
        assertEquals(junctionXFor(SplitSide.LEFT, 0.2f), junctionXFor(SplitSide.LEFT, -1f))
        assertEquals(junctionXFor(SplitSide.LEFT, 0.8f), junctionXFor(SplitSide.LEFT, 10f))
    }

    @Test fun `non-finite fractions stay inside the screen instead of crashing`() {
        for (side in SplitSide.entries) {
            for (bad in listOf(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
                val junction = junctionXFor(side, bad)
                assertTrue("side=$side input=$bad junction=$junction", junction in 1..1919)
                val (wide, narrow) = boundsFor(side, bad)
                assertTrue(wide.left in 0..1920)
                assertTrue(narrow.right in 0..1920)
            }
        }
    }

    @Test fun `NaN fraction is rejected loudly at the internal seam`() {
        // NaN never reaches this seam in production: SplitPreferencesImpl.getNarrowFraction
        // falls back to the default for non-finite stored values (pinned in
        // SplitPaneModePrefsTest), so the internal helper fails fast instead of painting
        // a degenerate layout.
        for (side in SplitSide.entries) {
            assertThrows(IllegalArgumentException::class.java) { junctionXFor(side, Float.NaN) }
        }
    }

    // ── Session state ─────────────────────────────────────────────────────────

    @Test fun `a new session defaults to the legacy fraction`() {
        val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
        val active = SplitSessionState.Active(pair, narrowTaskId = 11, wideTaskId = 10)
        assertEquals(DEFAULT_NARROW_FRACTION, active.narrowFraction, 0.0f)
    }
}
