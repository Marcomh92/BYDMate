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
}
