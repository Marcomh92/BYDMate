package com.bydmate.app.ui.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Anchor contract of the card window: the assistant overlay publishes where
 * the pill and dialog sit so the card can dock directly beneath the dialog.
 */
class CardAnchorTest {

    @Test
    fun `geometry keeps the anchor edges`() {
        val geometry = OverlayGeometry(
            x = 16,
            pillBottomY = 200,
            dialogBottomY = 320,
            screenHeightPx = 800,
        )

        assertEquals(16, geometry.x)
        assertEquals(200, geometry.pillBottomY)
        assertEquals(320, geometry.dialogBottomY)
        assertEquals(800, geometry.screenHeightPx)
    }

    @Test
    fun `geometry equality is structural`() {
        val first = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 800)
        val second = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 800)

        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
    }

    @Test
    fun `geometries differ when any edge moves`() {
        val base = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 800)

        assertNotEquals(base, base.copy(x = 24))
        assertNotEquals(base, base.copy(pillBottomY = 210))
        assertNotEquals(base, base.copy(dialogBottomY = 330))
        assertNotEquals(base, base.copy(screenHeightPx = 801))
    }

    @Test
    fun `rect right and bottom are the exclusive far edges`() {
        val rect = OverlayRect(x = 10, y = 20, width = 30, height = 40)

        assertEquals(40, rect.right)
        assertEquals(60, rect.bottom)
    }

    @Test
    fun `zero size rect edges coincide with its origin`() {
        val rect = OverlayRect(x = 7, y = 9, width = 0, height = 0)

        assertEquals(7, rect.right)
        assertEquals(9, rect.bottom)
    }

    @Test
    fun `four argument geometry keeps the extended fields at their defaults`() {
        // Anchor-only call sites (existing tests and fixtures) construct with four arguments;
        // the extended fields must default so those constructions stay valid and behave as
        // an unknown display with density 1 and no insets.
        val geometry = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 800)

        assertEquals(0, geometry.screenWidthPx)
        assertEquals(1f, geometry.density)
        assertEquals(OverlayRect(0, 0, 0, 0), geometry.pillRect)
        assertEquals(OverlayRect(0, 0, 0, 0), geometry.dialogRect)
        assertEquals(0, geometry.insetTopPx)
        assertEquals(0, geometry.insetBottomPx)
    }

    @Test
    fun `geometries differ when any extended field moves`() {
        val base = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 800)

        assertNotEquals(base, base.copy(screenWidthPx = 400))
        assertNotEquals(base, base.copy(density = 2f))
        assertNotEquals(base, base.copy(pillRect = OverlayRect(16, 160, 100, 40)))
        assertNotEquals(base, base.copy(dialogRect = OverlayRect(16, 208, 200, 112)))
        assertNotEquals(base, base.copy(insetTopPx = 24))
        assertNotEquals(base, base.copy(insetBottomPx = 48))
    }
}

/*
 * Logic Verified: OverlayGeometry anchor edges, structural equality and the four-argument
 * construction with extended-field defaults (U4-A: screen width 0, density 1, zero rects,
 * zero insets) so existing call sites stay source-compatible; equality sensitivity to every
 * extended field; OverlayRect exclusive right/bottom derived edges incl. the zero-size case.
 * Bugs Documented: none (no production defect found).
 * Fakes Updated: none (pure value types, no doubles needed).
 * Review Status: not yet reviewed.
 */
