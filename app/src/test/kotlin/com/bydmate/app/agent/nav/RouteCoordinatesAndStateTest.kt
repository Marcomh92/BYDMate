package com.bydmate.app.agent.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * U3 §1: the shared `"lat,lon"` / `"lat;lon"` parser and the [NavigationStateStore.Route]
 * coordinate fields (nullable, trailing defaults, process-local, 4-hour freshness unchanged).
 */
class RouteCoordinatesAndStateTest {

    @Test fun `comma and semicolon pairs parse to the same coordinates`() {
        assertEquals(55.1 to 27.2, parseRouteCoordinates("55.1,27.2"))
        assertEquals(55.1 to 27.2, parseRouteCoordinates("55.1;27.2"))
    }

    @Test fun `whitespace and sign variations still parse`() {
        assertEquals(55.1 to 27.2, parseRouteCoordinates("  55.1 , 27.2  "))
        assertEquals(55.1 to 27.2, parseRouteCoordinates("55.1 ;27.2"))
        assertEquals(-33.86 to 151.21, parseRouteCoordinates("-33.86,151.21"))
        assertEquals(0.0 to 0.0, parseRouteCoordinates("0,0"))
        assertEquals(12.0 to 3.0, parseRouteCoordinates("12,3"))
    }

    @Test fun `range boundaries are inclusive`() {
        assertEquals(90.0 to 180.0, parseRouteCoordinates("90,180"))
        assertEquals(-90.0 to -180.0, parseRouteCoordinates("-90,-180"))
    }

    @Test fun `out of range values are rejected`() {
        assertNull(parseRouteCoordinates("90.1,0"))
        assertNull(parseRouteCoordinates("-90.1,0"))
        assertNull(parseRouteCoordinates("0,180.1"))
        assertNull(parseRouteCoordinates("0,-180.1"))
    }

    @Test fun `non entire-pair text is rejected`() {
        assertNull(parseRouteCoordinates("house 12, flat 3"))
        assertNull(parseRouteCoordinates("55.1"))
        assertNull(parseRouteCoordinates("55.1,27.2,3.0"))
        assertNull(parseRouteCoordinates("55.1,"))
        assertNull(parseRouteCoordinates(",27.2"))
        assertNull(parseRouteCoordinates("55.1,27.2 extra"))
        assertNull(parseRouteCoordinates(""))
        assertNull(parseRouteCoordinates("   "))
        assertNull(parseRouteCoordinates("NaN,0"))
        assertNull(parseRouteCoordinates("Москва, Россия"))
    }

    @Test fun `route coordinates default to null and survive a store round trip`() {
        val store = NavigationStateStore()
        val labelOnly = NavigationStateStore.Route("google", "Дом", emptyList(), startedAtMs = 42L)
        assertNull(labelOnly.destinationLat)
        assertNull(labelOnly.destinationLon)

        store.set(labelOnly)
        assertEquals(labelOnly, store.current())

        val withCoords = NavigationStateStore.Route(
            providerId = "google",
            destination = "55.1,27.2",
            waypoints = emptyList(),
            startedAtMs = 7L,
            destinationLat = 55.1,
            destinationLon = 27.2,
        )
        store.set(withCoords)
        assertEquals(withCoords, store.current())
        assertEquals(55.1, store.current()?.destinationLat)
        assertEquals(27.2, store.current()?.destinationLon)

        store.clear()
        assertNull(store.current())
    }

    @Test fun `route freshness window stays four hours`() {
        assertEquals(4 * 60 * 60 * 1000L, NavigationStateStore.MAX_ROUTE_AGE_MS)
    }
}
