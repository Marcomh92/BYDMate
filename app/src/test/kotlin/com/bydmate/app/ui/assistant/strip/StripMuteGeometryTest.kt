package com.bydmate.app.ui.assistant.strip

import com.bydmate.app.ui.assistant.CardDisplayProfile
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Placement of a strip grown by message text and the mute panel (mute plan, section 3). */
class StripMuteGeometryTest {

    private val profile = CardDisplayProfile(1920, 1080, 1.5f)
    private val none = OverlayRect(0, 0, 0, 0)

    private fun geometry(pill: OverlayRect = none) = OverlayGeometry(
        x = 0,
        pillBottomY = 0,
        dialogBottomY = 0,
        screenHeightPx = 1080,
        screenWidthPx = 1920,
        density = 1.5f,
        pillRect = pill,
    )

    /** An 800 dp wide strip, 340 dp high: header, text and open panel. */
    private fun place(
        pill: OverlayRect = none,
        card: OverlayRect? = null,
        preferred: StripSlot? = null,
    ): StripPlacement {
        val width = computeStripSize(geometry(pill), profile, STRIP_MUTE_MAX_WIDTH_DP).widthPx
        return computeStripPlacement(
            StripPlacementRequest(geometry(pill), profile, StripSizePx(width, 510), card, preferred),
        )
    }

    private fun assertSafeAndClear(placed: StripPlacement, vararg obstacles: OverlayRect) {
        val margin = 24 // 16 dp at density 1.5
        assertTrue("$placed", placed.xPx >= margin && placed.xPx + placed.widthPx <= 1920 - margin)
        assertTrue("$placed", placed.yPx >= margin && placed.yPx + placed.heightPx <= 1080 - margin)
        for (rect in obstacles) {
            val overlap = placed.xPx < rect.x + rect.width && rect.x < placed.xPx + placed.widthPx &&
                placed.yPx < rect.y + rect.height && rect.y < placed.yPx + placed.heightPx
            assertTrue("$placed overlaps $rect", !overlap)
        }
    }

    @Test
    fun `the mute strip is at most 800 dp wide and shrinks to a narrow screen`() {
        assertEquals(1200, computeStripSize(geometry(), profile, STRIP_MUTE_MAX_WIDTH_DP).widthPx)
        assertEquals(960, computeStripSize(geometry(), profile).widthPx)
        val narrow = geometry().copy(screenWidthPx = 960)
        assertEquals(960 - 48, computeStripSize(narrow, profile, STRIP_MUTE_MAX_WIDTH_DP).widthPx)
    }

    @Test
    fun `a tall strip stays inside the safe area and off the pill and the card`() {
        val pill = OverlayRect(800, 30, 320, 120)
        val card = OverlayRect(40, 600, 600, 450)

        assertSafeAndClear(place(), none)
        assertSafeAndClear(place(pill = pill), pill)
        assertSafeAndClear(place(card = card), card)
        assertSafeAndClear(place(pill = pill, card = card), pill, card)
    }

    @Test
    fun `the preferred slot is kept while it is clear`() {
        for (slot in StripSlot.entries) {
            val placed = place(preferred = slot)

            assertEquals(slot, placed.slot)
            assertSafeAndClear(placed)
        }
    }

    @Test
    fun `the preferred slot is left when something is in the way`() {
        val card = OverlayRect(360, 700, 1200, 350)

        val placed = place(card = card, preferred = StripSlot.BOTTOM_CENTER)

        assertEquals(StripSlot.TOP_CENTER, placed.slot)
        assertSafeAndClear(placed, card)
    }
}
