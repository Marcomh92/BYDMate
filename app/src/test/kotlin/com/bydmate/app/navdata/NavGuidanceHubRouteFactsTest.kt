package com.bydmate.app.navdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * U3 hub contract for route facts: freshness window, family isolation (stale Yandex fields
 * never leak into a Google route and a facts-only foreign read never deactivates an active
 * route), provenance-scoped clearing, and merge keep-previous semantics.
 */
class NavGuidanceHubRouteFactsTest {

    @Before fun reset() = NavGuidanceHub.reset()

    private fun facts(
        destination: String = "",
        timeSec: Int = 0,
        distM: Int = 0,
        arrival: String = "",
        source: String = "google_notification",
    ) = NavRouteFacts(destination, timeSec, distM, arrival, source, 0L)

    @Test fun `facts-only google update stamps facts without activating guidance`() {
        NavGuidanceHub.updateRouteFacts(facts(timeSec = 720, distM = 5400, arrival = "19:42"), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 1000)
        val s = NavGuidanceHub.snapshot(nowMs = 1000)
        assertFalse(s.active)
        assertEquals(720, s.routeFacts.remainingTimeSec)
        assertEquals(5400, s.routeFacts.remainingDistanceMeters)
        assertEquals("19:42", s.routeFacts.arrivalTime)
        assertEquals(1000, s.routeFacts.updatedAtMs)
        assertEquals(NavGuidanceHub.GuidanceFamily.GOOGLE, NavGuidanceHub.activeFamily())
    }

    @Test fun `empty facts update is a no-op`() {
        NavGuidanceHub.updateRouteFacts(NavRouteFacts(), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 1000)
        val s = NavGuidanceHub.snapshot(nowMs = 1000)
        assertFalse(s.routeFacts.hasData)
        assertNull(NavGuidanceHub.activeFamily())
    }

    @Test fun `facts survive exactly to the timeout and expire one millisecond later`() {
        NavGuidanceHub.updateRouteFacts(facts(timeSec = 720), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 1000)
        val atBoundary = NavGuidanceHub.snapshot(nowMs = 1000 + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS)
        assertTrue(atBoundary.routeFacts.hasData)
        val past = NavGuidanceHub.snapshot(nowMs = 1001 + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS)
        assertFalse(past.routeFacts.hasData)
        assertNull(NavGuidanceHub.activeFamily())
    }

    @Test fun `a later merge refreshes freshness even when values are smaller`() {
        NavGuidanceHub.updateRouteFacts(facts(timeSec = 720, distM = 5400), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 1000)
        NavGuidanceHub.updateRouteFacts(facts(timeSec = 300, distM = 2000), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 5000)
        val s = NavGuidanceHub.snapshot(nowMs = 5000 + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS)
        assertTrue(s.routeFacts.hasData)
        assertEquals(5000, s.routeFacts.updatedAtMs)
    }

    @Test fun `merge keeps previous destination and zero fields, incoming wins when present`() {
        NavGuidanceHub.updateRouteFacts(facts(destination = "Дом", timeSec = 720, distM = 5400), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 1000)
        NavGuidanceHub.updateRouteFacts(facts(timeSec = 300), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 2000)
        val s = NavGuidanceHub.snapshot(nowMs = 2000)
        assertEquals("Дом", s.routeFacts.destination)
        assertEquals(300, s.routeFacts.remainingTimeSec)
        assertEquals(5400, s.routeFacts.remainingDistanceMeters)
    }

    @Test fun `foreign facts never deactivate or rewrite an active route`() {
        NavGuidanceHub.update(NavGuidance(maneuverGaode = 2, distanceMeters = 250, road = "ул. Ленина"), NavGuidanceHub.Source.A11Y, nowMs = 1000)
        NavGuidanceHub.updateRouteFacts(facts(destination = "Чужой маршрут", timeSec = 720), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 2000)
        val s = NavGuidanceHub.snapshot(nowMs = 2000)
        assertTrue(s.active)
        assertEquals("ул. Ленина", s.road)
        assertFalse(s.routeFacts.hasData)
        assertEquals(NavGuidanceHub.GuidanceFamily.YANDEX, NavGuidanceHub.activeFamily())
    }

    @Test fun `foreign facts replace an inactive route and carry the new family`() {
        NavGuidanceHub.updateRouteFacts(facts(destination = "Яндекс", source = "yandex_notification"), NavGuidanceHub.GuidanceFamily.YANDEX, nowMs = 1000)
        NavGuidanceHub.updateRouteFacts(facts(destination = "Google", timeSec = 720), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 2000)
        val s = NavGuidanceHub.snapshot(nowMs = 2000)
        assertEquals("Google", s.routeFacts.destination)
        assertEquals(NavGuidanceHub.GuidanceFamily.GOOGLE, NavGuidanceHub.activeFamily())
    }

    @Test fun `clearing with a non-matching source prefix keeps the record`() {
        NavGuidanceHub.updateRouteFacts(facts(timeSec = 720, source = "google_notification"), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 1000)
        NavGuidanceHub.clearRouteFacts(NavGuidanceHub.GuidanceFamily.GOOGLE, source = "google_a11y")
        assertTrue(NavGuidanceHub.snapshot(nowMs = 1000).routeFacts.hasData)
    }

    @Test fun `clearing with the owning source drops the record`() {
        NavGuidanceHub.updateRouteFacts(facts(timeSec = 720, source = "google_notification"), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 1000)
        NavGuidanceHub.clearRouteFacts(NavGuidanceHub.GuidanceFamily.GOOGLE, source = "google_notification")
        val s = NavGuidanceHub.snapshot(nowMs = 1000)
        assertFalse(s.routeFacts.hasData)
        assertNull(NavGuidanceHub.activeFamily())
    }

    @Test fun `clearing another family never touches the active record`() {
        NavGuidanceHub.updateRouteFacts(facts(timeSec = 720), NavGuidanceHub.GuidanceFamily.GOOGLE, nowMs = 1000)
        NavGuidanceHub.clearRouteFacts(NavGuidanceHub.GuidanceFamily.YANDEX, source = null)
        assertTrue(NavGuidanceHub.snapshot(nowMs = 1000).routeFacts.hasData)
    }

    @Test fun `google guidance derives facts from eta and total distance when the record is empty`() {
        NavGuidanceHub.updateGoogle(
            NavGuidance(maneuverGaode = 2, distanceMeters = 200, etaSeconds = 720, totalDistMeters = 5400),
            nowMs = 1000,
        )
        val s = NavGuidanceHub.snapshot(nowMs = 1000)
        assertTrue(s.active)
        assertEquals(720, s.routeFacts.remainingTimeSec)
        assertEquals(5400, s.routeFacts.remainingDistanceMeters)
        assertEquals("google_a11y", s.routeFacts.source)
    }

    @Test fun `explicit google facts win over eta and total distance fallbacks`() {
        NavGuidanceHub.updateGoogle(
            NavGuidance(
                maneuverGaode = 2,
                etaSeconds = 999,
                totalDistMeters = 9999,
                routeFacts = facts(timeSec = 720, distM = 5400, source = "google_a11y"),
            ),
            nowMs = 1000,
        )
        val s = NavGuidanceHub.snapshot(nowMs = 1000)
        assertEquals(720, s.routeFacts.remainingTimeSec)
        assertEquals(5400, s.routeFacts.remainingDistanceMeters)
    }

    @Test fun `route expiry clears facts but keeps a still-active maneuver stream`() {
        NavGuidanceHub.updateGoogle(NavGuidance(maneuverGaode = 2, distanceMeters = 200, etaSeconds = 720), nowMs = 1000)
        NavGuidanceHub.updateGoogle(NavGuidance(maneuverGaode = 2, distanceMeters = 150), nowMs = 1000 + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 1)
        val s = NavGuidanceHub.snapshot(nowMs = 1000 + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 1)
        assertTrue(s.active)
        // The second update carried no eta/total, so only the freshness stamp moved if a merge
        // happened; with no incoming facts the old record must be gone by the timeout.
        assertFalse(s.routeFacts.hasData)
    }
}
