package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.poi.RouteAnchor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D3.5 precision gate helpers: only a house- or street-level point may arm the tracked
 * destination coordinates, adopt a leg target, or fill route-level coordinates. A target
 * needs both the precision and the point; explicit coordinates are stamped
 * [RESOLVED_COORD_PRECISION] so they pass as house-level.
 */
class RouteAnchorPrecisionTest {

    @Test
    fun `house and street anchors are precise and area and unknown are not`() {
        assertTrue(RouteAnchor(52.0, 5.1, AddressPrecision.HOUSE).isPreciseAnchor())
        assertTrue(RouteAnchor(52.0, 5.1, AddressPrecision.STREET).isPreciseAnchor())
        assertFalse(RouteAnchor(52.0, 5.1, AddressPrecision.AREA).isPreciseAnchor())
        assertFalse(RouteAnchor(52.0, 5.1, AddressPrecision.UNKNOWN).isPreciseAnchor())
        assertFalse("the default precision never passes", RouteAnchor(52.0, 5.1).isPreciseAnchor())
    }

    @Test
    fun `a precise target needs both the precision and both coordinates`() {
        fun target(lat: Double?, lon: Double?, precision: AddressPrecision) = NavigationStateStore.RouteTarget(
            label = "Stop", routingText = "Stop street", lat = lat, lon = lon, precision = precision,
        )

        assertTrue(target(52.0, 5.1, AddressPrecision.HOUSE).isPreciseTarget())
        assertTrue(target(52.0, 5.1, AddressPrecision.STREET).isPreciseTarget())
        assertFalse(target(52.0, 5.1, AddressPrecision.AREA).isPreciseTarget())
        assertFalse(target(52.0, 5.1, AddressPrecision.UNKNOWN).isPreciseTarget())
        assertFalse("precision without a point is not precise", target(null, null, AddressPrecision.HOUSE).isPreciseTarget())
        assertFalse("half a point is not precise", target(52.0, null, AddressPrecision.HOUSE).isPreciseTarget())
        assertFalse("half a point is not precise", target(null, 5.1, AddressPrecision.STREET).isPreciseTarget())
    }

    @Test
    fun `resolved coordinates carry house precision`() {
        assertEquals(AddressPrecision.HOUSE, RESOLVED_COORD_PRECISION)
    }
}
