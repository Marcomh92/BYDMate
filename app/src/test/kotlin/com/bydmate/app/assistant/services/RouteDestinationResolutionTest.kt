package com.bydmate.app.assistant.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * D4.2: `resolveRouteDestination` is the single source for the destination both model-facing
 * surfaces may report: the tracked plan label first, the live-facts destination second, else
 * omitted with the `not_exposed_by_navigator` reason (INV-308). A coordinate-shaped label is
 * never a place name, from either source, in any separator or sign shape.
 */
class RouteDestinationResolutionTest {

    @Test
    fun `the tracked plan label wins over the facts destination`() {
        val resolution = resolveRouteDestination("Home street", "Facts place")
        assertEquals("Home street", resolution.label)
        assertNull("a known label carries no reason", resolution.reason)
    }

    @Test
    fun `the tracked label is trimmed before it wins`() {
        val resolution = resolveRouteDestination("  Home street  ", "Facts place")
        assertEquals("Home street", resolution.label)
    }

    @Test
    fun `the facts destination is used when there is no tracked route`() {
        val resolution = resolveRouteDestination(null, "Office park")
        assertEquals("Office park", resolution.label)
        assertNull(resolution.reason)
    }

    @Test
    fun `the facts destination is used when the tracked label is blank`() {
        val resolution = resolveRouteDestination("   ", "Office park")
        assertEquals("Office park", resolution.label)
    }

    @Test
    fun `a coordinate-only tracked label yields to the facts destination`() {
        for (raw in listOf("52.387,4.646", "52.387; 4.646", "-52.387,-4.646", " 52,5.1 ")) {
            val resolution = resolveRouteDestination(raw, "Office park")
            assertEquals("raw=$raw must never win over a facts label", "Office park", resolution.label)
        }
    }

    @Test
    fun `a coordinate-only tracked label with no facts is omitted with the reason`() {
        val resolution = resolveRouteDestination("52.387,4.646", null)
        assertNull("raw coordinates are never returned as a destination", resolution.label)
        assertEquals(DESTINATION_REASON_NOT_EXPOSED, resolution.reason)
        // Pin the wire literal, not only the constant.
        assertEquals("not_exposed_by_navigator", resolution.reason)
    }

    @Test
    fun `no plan and no facts means omitted with the reason`() {
        val resolution = resolveRouteDestination(null, null)
        assertNull(resolution.label)
        assertEquals("not_exposed_by_navigator", resolution.reason)
    }

    @Test
    fun `blank sources are omitted with the reason`() {
        val resolution = resolveRouteDestination("", "   ")
        assertNull(resolution.label)
        assertEquals("not_exposed_by_navigator", resolution.reason)
    }

    @Test
    fun `a coordinate-shaped facts label is rejected`() {
        val resolution = resolveRouteDestination(null, "52.387,4.646")
        assertNull(resolution.label)
        assertEquals("not_exposed_by_navigator", resolution.reason)
    }

    @Test
    fun `an address containing a comma is a label not coordinates`() {
        // `Kerkstraat 12, Haarlem` has a comma but is not a bare lat,lon pair: it stays.
        assertEquals("Kerkstraat 12, Haarlem", resolveRouteDestination("Kerkstraat 12, Haarlem", null).label)
        assertEquals("Kerkstraat 12, Haarlem", resolveRouteDestination(null, "Kerkstraat 12, Haarlem").label)
    }

    @Test
    fun `facts replace a tracked route only when the replaced guidance ran since its launch`() {
        val tracked = com.bydmate.app.agent.nav.NavigationStateStore.Route(
            providerId = "google",
            destination = "Home street",
            waypoints = emptyList(),
            startedAtMs = 1_000L,
        )
        for ((replacedMs, expected) in listOf(0L to false, 999L to false, 1_000L to true, 1_001L to true)) {
            val facts = com.bydmate.app.navdata.NavRouteFacts(replacedRouteStartedMs = replacedMs)
            assertEquals("replacedMs=$replacedMs", expected, facts.replaces(tracked))
        }
    }

    @Test
    fun `cleanDestinationLabel trims and rejects blank and coordinate shapes only`() {
        assertNull(cleanDestinationLabel(null))
        assertNull(cleanDestinationLabel(""))
        assertNull(cleanDestinationLabel("   "))
        assertNull(cleanDestinationLabel("52,5.1"))
        assertNull(cleanDestinationLabel("-33.86;151.21"))
        assertEquals("Home street", cleanDestinationLabel("  Home street "))
        assertEquals("52.5", cleanDestinationLabel("52.5"))
    }
}
