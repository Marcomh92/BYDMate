package com.bydmate.app.navdata

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Which destination seen on a Google Maps screen ends up on the hub's Google route. */
class GoogleDestinationHubTest {

    private companion object {
        const val T0 = 1_700_000_000_000L
        val GOOGLE = NavGuidanceHub.GuidanceFamily.GOOGLE
    }

    @Before fun setUp() = NavGuidanceHub.reset()

    @After fun tearDown() = NavGuidanceHub.reset()

    private fun evidence(atMs: Long, meters: Int = 30_000) {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(remainingDistanceMeters = meters, source = "google_notification"),
            GOOGLE,
            nowMs = atMs,
        )
    }

    private fun destination(atMs: Long) = NavGuidanceHub.snapshot(atMs).routeFacts.destination

    /** A route to "Dam 1" whose first evidence is at [T0]. */
    private fun routeToDam(stops: Int = 1, meters: Int = 30_000) {
        NavGuidanceHub.sightGoogleDestination("Dam 1", T0 - 1_000, stops)
        evidence(T0, meters)
    }

    @Test fun `preview followed by guidance commits the destination`() {
        NavGuidanceHub.sightGoogleDestination("Dam 1", T0)
        NavGuidanceHub.updateGoogle(NavGuidance(maneuverGaode = 2, distanceMeters = 300), nowMs = T0 + 3_000)

        assertEquals("Dam 1", destination(T0 + 3_000))
    }

    @Test fun `an unclicked sighting is trusted for fifteen seconds only`() {
        for ((age, expected) in listOf(15_000L to "Dam 1", 15_001L to "")) {
            NavGuidanceHub.reset()
            NavGuidanceHub.sightGoogleDestination("Dam 1", T0)
            evidence(T0 + age)
            assertEquals("age=$age", expected, destination(T0 + age))
        }
    }

    @Test fun `a start click carries a fresh sighting to late guidance and not a stale one`() {
        NavGuidanceHub.sightGoogleDestination("Dam 1", T0)
        NavGuidanceHub.noteGoogleStart(T0 + 1_000)
        evidence(T0 + 60_000)
        assertEquals("Dam 1", destination(T0 + 60_000))

        NavGuidanceHub.reset()
        NavGuidanceHub.sightGoogleDestination("Dam 1", T0)
        NavGuidanceHub.noteGoogleStart(T0 + 16_000)
        evidence(T0 + 17_000)
        assertEquals("", destination(T0 + 17_000))
    }

    @Test fun `screens passing by right after a start only name a start without a destination`() {
        NavGuidanceHub.sightGoogleDestination("Dam 1", T0)
        NavGuidanceHub.noteGoogleStart(T0 + 1_000)
        NavGuidanceHub.sightGoogleDestination("Centraal", T0 + 2_000, isPreview = false)
        evidence(T0 + 5_000)
        assertEquals("Dam 1", destination(T0 + 5_000))

        NavGuidanceHub.reset()
        NavGuidanceHub.noteGoogleStart(T0)
        NavGuidanceHub.sightGoogleDestination("Dam 1", T0 + 500)
        evidence(T0 + 30_000)
        assertEquals("Dam 1", destination(T0 + 30_000))
    }

    @Test fun `browsing another place during guidance changes nothing`() {
        routeToDam()
        NavGuidanceHub.sightGoogleDestination("Rijksmuseum", T0 + 20_000, isPreview = false)
        evidence(T0 + 25_000, 29_500)
        NavGuidanceHub.sightGoogleDestination("Centraal", T0 + 30_000)
        evidence(T0 + 35_000, 29_000)

        assertEquals("Dam 1", destination(T0 + 35_000))
    }

    @Test fun `a started preview during guidance replaces the destination and says which route it replaced`() {
        routeToDam()
        NavGuidanceHub.sightGoogleDestination("Centraal", T0 + 40_000)
        NavGuidanceHub.noteGoogleStart(T0 + 41_000)
        evidence(T0 + 42_000, 31_000)

        val facts = NavGuidanceHub.snapshot(T0 + 42_000).routeFacts
        assertEquals("Centraal", facts.destination)
        assertEquals(T0, facts.replacedRouteStartedMs)
    }

    @Test fun `destination survives fact expiry and repeated notification merges`() {
        routeToDam()
        for (step in 1..5) evidence(T0 + step * 60_000L, 30_000 - step * 1_000)
        assertEquals("Dam 1", destination(T0 + 300_000))

        val stale = NavGuidanceHub.reportedRoute(T0 + 500_000)
        assertEquals(true, stale?.isStale)
        assertEquals("Dam 1", stale?.facts?.destination)

        evidence(T0 + 510_000, 20_000)
        assertEquals("Dam 1", destination(T0 + 510_000))
    }

    @Test fun `a notification posted again within the grace keeps the route`() {
        routeToDam()
        NavGuidanceHub.noteNotificationRemoved(GOOGLE, T0 + 30_000)
        evidence(T0 + 39_000, 29_000)

        assertEquals("Dam 1", destination(T0 + 39_000))
    }

    @Test fun `nothing from an ended route reaches the next one`() {
        val endings: Map<String, (Long) -> Long> = mapOf(
            "notification gone" to { at ->
                NavGuidanceHub.noteNotificationRemoved(GOOGLE, at)
                at + 10_001
            },
            "route forgotten" to { at ->
                NavGuidanceHub.forgetRoute(at)
                at + 1_000
            },
            "silent for over ten minutes" to { _ -> T0 + NavGuidanceHub.STALE_ROUTE_MS + 1 },
        )
        for ((name, end) in endings) {
            NavGuidanceHub.reset()
            routeToDam()
            NavGuidanceHub.sightGoogleDestination("Browsed", T0 + 1_000)
            val next = end(T0 + 2_000)
            evidence(next)
            assertEquals(name, "", destination(next))
        }
    }

    @Test fun `a preview seen after the removal names the next route`() {
        routeToDam()
        NavGuidanceHub.noteNotificationRemoved(GOOGLE, T0 + 30_000)
        NavGuidanceHub.sightGoogleDestination("Centraal", T0 + 32_000)
        evidence(T0 + 35_000)

        assertEquals("Centraal", destination(T0 + 35_000))
    }

    @Test fun `ending a route that already ended keeps a place sighted since`() {
        routeToDam()
        NavGuidanceHub.forgetRoute(T0 + 2_000)
        NavGuidanceHub.sightGoogleDestination("Centraal", T0 + 3_000)
        NavGuidanceHub.forgetRoute(T0 + 4_000)
        evidence(T0 + 5_000)

        assertEquals("Centraal", destination(T0 + 5_000))
    }

    @Test fun `yandex route drops the google destination and never receives one`() {
        routeToDam()
        NavGuidanceHub.update(
            NavGuidance(maneuverGaode = 2, distanceMeters = 300, totalDistMeters = 5_000),
            NavGuidanceHub.Source.A11Y,
            nowMs = T0 + 5_000,
        )
        NavGuidanceHub.sightGoogleDestination("Centraal", T0 + 6_000)
        NavGuidanceHub.noteGoogleStart(T0 + 6_500)

        val yandex = NavGuidanceHub.snapshot(T0 + 7_000).routeFacts
        assertEquals("", yandex.destination)
        assertEquals(0L, yandex.replacedRouteStartedMs)
        assertEquals(5_000, yandex.remainingDistanceMeters)
    }

    @Test fun `a large rise of the distance makes a single-destination route unknown`() {
        for ((stops, meters, expected) in listOf(
            Triple(1, 15_001, ""),
            Triple(1, 15_000, "Dam 1"),
            Triple(3, 40_000, "Dam 1"),
        )) {
            NavGuidanceHub.reset()
            routeToDam(stops = stops, meters = 10_000)
            evidence(T0 + 20_000, meters)
            assertEquals("stops=$stops meters=$meters", expected, destination(T0 + 20_000))
        }
    }

    @Test fun `a distance drop beside a destination that was never started makes the route unknown`() {
        for (isPreview in listOf(true, false)) {
            NavGuidanceHub.reset()
            routeToDam()
            NavGuidanceHub.sightGoogleDestination("Centraal", T0 + 18_000, isPreview = isPreview)
            evidence(T0 + 20_000, 10_000)

            val facts = NavGuidanceHub.snapshot(T0 + 20_000).routeFacts
            assertEquals("preview=$isPreview", "", facts.destination)
            assertEquals("preview=$isPreview", 0L, facts.replacedRouteStartedMs)
        }
    }

    @Test fun `a clear distance rise commits a preview beside it, beside a place page it is unknown`() {
        for ((isPreview, expected) in listOf(true to "Centraal", false to "")) {
            NavGuidanceHub.reset()
            routeToDam()
            NavGuidanceHub.sightGoogleDestination("Centraal", T0 + 18_000, isPreview = isPreview)
            evidence(T0 + 20_000, 45_000)
            assertEquals("preview=$isPreview", expected, destination(T0 + 20_000))
        }
    }

    @Test fun `starting the same destination again is no replacement`() {
        routeToDam()
        NavGuidanceHub.sightGoogleDestination("Dam 1", T0 + 40_000)
        NavGuidanceHub.noteGoogleStart(T0 + 41_000)
        evidence(T0 + 42_000)
        NavGuidanceHub.noteGoogleLaunch("Dam 1", T0 + 60_000)
        evidence(T0 + 61_000)

        val facts = NavGuidanceHub.snapshot(T0 + 61_000).routeFacts
        assertEquals("Dam 1", facts.destination)
        assertEquals(0L, facts.replacedRouteStartedMs)
    }
}
