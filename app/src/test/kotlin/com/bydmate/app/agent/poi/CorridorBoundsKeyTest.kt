package com.bydmate.app.agent.poi

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [CorridorBounds.key] must be a stable, locale-independent cache key: the same corridor built
 * under any decimal-separator locale hits the same entry.
 */
class CorridorBoundsKeyTest {

    private var defaultLocale: Locale? = null

    @Before
    fun saveLocale() {
        defaultLocale = Locale.getDefault()
    }

    @After
    fun restoreLocale() {
        defaultLocale?.let { Locale.setDefault(it) }
    }

    @Test
    fun `key pads the anchor box`() {
        val box = CorridorBounds.of(listOf(RouteAnchor(55.0, 37.0), RouteAnchor(55.2, 37.2)))!!

        assertEquals("54.98,36.98,55.22,37.22", box.key())
    }

    @Test
    fun `key is identical under a comma-decimal locale`() {
        Locale.setDefault(Locale.GERMANY)
        val box = CorridorBounds.of(listOf(RouteAnchor(55.0, 37.0), RouteAnchor(55.2, 37.2)))!!

        assertEquals("54.98,36.98,55.22,37.22", box.key())
    }

    @Test
    fun `box is clamped to the world`() {
        val box = CorridorBounds.of(
            listOf(RouteAnchor(89.99, 179.99), RouteAnchor(90.0, 180.0)),
        )!!

        assertTrue(box.south >= -90.0 && box.north <= 90.0)
        assertTrue(box.west >= -180.0 && box.east <= 180.0)
    }

    @Test
    fun `fewer than two anchors has no box`() {
        assertNull(CorridorBounds.of(emptyList()))
        assertNull(CorridorBounds.of(listOf(RouteAnchor(55.0, 37.0))))
    }
}
