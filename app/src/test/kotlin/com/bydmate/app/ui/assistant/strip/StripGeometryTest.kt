package com.bydmate.app.ui.assistant.strip

import com.bydmate.app.ui.assistant.CardDisplayProfile
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U3 strip placement (plan Section 4.12): the strip never overlaps the card window or the
 * pill on any of the four card positions, with a dragged pill, or at either display density;
 * when every slot is blocked (card and pill together) it falls back to top center so it stays
 * visible. Rendering at both card text sizes remains visual acceptance owned by the P11/P12
 * screenshot pass — this JVM geometry suite does not prove it (M9 deferral, recorded open).
 */
class StripGeometryTest {

    private fun profile(density: Float = 2f) = CardDisplayProfile(1920, 1080, density)

    private fun geometry(pill: OverlayRect = OverlayRect(0, 0, 0, 0), density: Float = 2f) = OverlayGeometry(
        x = 0,
        pillBottomY = 0,
        dialogBottomY = 0,
        screenHeightPx = 1080,
        screenWidthPx = 1920,
        density = density,
        pillRect = pill,
    )

    private fun placement(
        card: OverlayRect? = null,
        pill: OverlayRect = OverlayRect(0, 0, 0, 0),
        density: Float = 2f,
    ): StripPlacement {
        val geo = geometry(pill, density)
        val prof = profile(density)
        return computeStripPlacement(
            StripPlacementRequest(geo, prof, computeStripSize(geo, prof), card),
        )
    }

    private fun overlaps(p: StripPlacement, r: OverlayRect): Boolean =
        p.xPx < r.x + r.width && r.x < p.xPx + p.widthPx &&
            p.yPx < r.y + r.height && r.y < p.yPx + p.heightPx

    @Test
    fun `size is capped at six forty dp wide and eighty eight dp high`() {
        val size = computeStripSize(geometry(), profile())
        assertEquals((640f * 2f).toInt(), size.widthPx)
        assertEquals((88f * 2f).toInt(), size.heightPx)
    }

    @Test
    fun `narrow screen shrinks the strip to the safe width between the side margins`() {
        val narrow = geometry().copy(screenWidthPx = 400)
        val size = computeStripSize(narrow, CardDisplayProfile(400, 800, 2f))
        // Safe width: 400 px minus the 16 dp margin on each side at density 2 (32 px/side).
        assertEquals(400 - 2 * 32, size.widthPx)
        assertEquals((88f * 2f).toInt(), size.heightPx)
    }

    @Test
    fun `no overlap with a card in any of the four positions`() {
        val cards = listOf(
            OverlayRect(40, 40, 700, 500), // top-left-ish
            OverlayRect(1180, 40, 700, 500), // top-right-ish
            OverlayRect(40, 540, 700, 500), // bottom-left-ish
            OverlayRect(1180, 540, 700, 500), // bottom-right-ish
            OverlayRect(610, 40, 700, 200), // top center
            OverlayRect(610, 840, 700, 200), // bottom center
        )
        for (card in cards) {
            val placed = placement(card = card)
            assertFalse("strip overlaps card $card", overlaps(placed, card))
            assertTrue(placed.xPx >= 0 && placed.yPx >= 0)
            assertTrue(placed.xPx + placed.widthPx <= 1920)
            assertTrue(placed.yPx + placed.heightPx <= 1080)
        }
    }

    @Test
    fun `a dragged pill at top center moves the strip to bottom center`() {
        val pill = OverlayRect(610, 20, 700, 120)
        val placed = placement(pill = pill)
        assertFalse(overlaps(placed, pill))
        assertEquals(StripSlot.BOTTOM_CENTER, placed.slot)
    }

    @Test
    fun `both densities keep the strip clear of card and pill`() {
        val card = OverlayRect(610, 40, 700, 300)
        val pill = OverlayRect(800, 900, 320, 120)
        for (density in listOf(1.5f, 3f)) {
            // Card and pill separately: together at these densities every slot is blocked and
            // the documented fallback (top center) legitimately overlaps.
            val cardOnly = placement(card = card, density = density)
            assertFalse("density $density overlaps card", overlaps(cardOnly, card))
            val pillOnly = placement(pill = pill, density = density)
            assertFalse("density $density overlaps pill", overlaps(pillOnly, pill))
        }
    }

    @Test
    fun `card and dragged pill together blocking every slot fall back to visible top center`() {
        // Top band (card) + bottom band (dragged pill): no slot is clear, so the documented
        // fallback keeps the strip visible at top center, clamped inside the screen.
        val card = OverlayRect(0, 0, 1920, 300)
        val pill = OverlayRect(0, 780, 1920, 300)
        val placed = placement(card = card, pill = pill)

        assertEquals(StripSlot.TOP_CENTER, placed.slot)
        assertTrue(placed.xPx >= 0 && placed.yPx >= 0)
        assertTrue(placed.xPx + placed.widthPx <= 1920)
        assertTrue(placed.yPx + placed.heightPx <= 1080)
    }

    @Test
    fun `every slot blocked falls back to top center so the strip stays visible`() {
        val blocker = OverlayRect(0, 0, 1920, 1080)
        val placed = placement(card = blocker)
        assertEquals(StripSlot.TOP_CENTER, placed.slot)
    }

    @Test
    fun `degenerate geometry places at the origin`() {
        val placed = computeStripPlacement(
            StripPlacementRequest(
                geometry = OverlayGeometry(0, 0, 0, 0),
                profile = CardDisplayProfile(0, 0, 1f),
                size = StripSizePx(100, 50),
            ),
        )
        assertEquals(0, placed.xPx)
        assertEquals(0, placed.yPx)
        assertEquals(StripSlot.TOP_CENTER, placed.slot)
    }
}
