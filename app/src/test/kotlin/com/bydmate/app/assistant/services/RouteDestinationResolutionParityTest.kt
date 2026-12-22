package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavRouteFacts
import com.bydmate.app.service.TrackingService
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BUG-038 item 12: parity pin for the destination both model-facing surfaces report.
 *
 * `route_status` ([RouteStatusService.current]) and the live `<context route>`
 * ([DeviceLiveContextProvider.current]) must name the same active destination for the
 * same navigation state, so the two cannot silently diverge. Both readers share one
 * [NavigationStateStore] and the [NavGuidanceHub] here, mirroring production wiring,
 * and both resolve the label through `resolveRouteDestination` (D4.2).
 *
 * Parity is asserted on the destination (plus eta, remaining distance and stale where
 * both surfaces expose them): the live context has no stops/current-target fields, so
 * those stay route_status-only and are asserted only where they prove the reported
 * destination is the final one rather than the current stop.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RouteDestinationResolutionParityTest {

    private val navigation = NavigationStateStore()
    private val liveContext = DeviceLiveContextProvider(navigation)
    private var nowMsValue = NOW_MS

    @Before
    fun setUp() {
        NavGuidanceHub.reset()
        clearTracking()
        navigation.clear()
        nowMsValue = NOW_MS
        liveContext.nowMs = { nowMsValue }
    }

    @After
    fun tearDown() {
        NavGuidanceHub.reset()
        clearTracking()
        navigation.clear()
    }

    @Suppress("UNCHECKED_CAST")
    private fun clearTracking() {
        (TrackingService.lastData as MutableStateFlow<DiParsData?>).value = null
        (TrackingService.lastRangeKm as MutableStateFlow<Double?>).value = null
    }

    private fun routeStatusService(scope: CoroutineScope): RouteStatusService {
        val assessor = mockk<RangeAssessor>()
        coEvery { assessor.forDistance(any()) } returns null
        return RouteStatusService(
            navigation,
            assessor,
            NavigationEventSink.None,
            scope,
        ).apply {
            nowMs = { nowMsValue }
            carParkedProbe = { null }
            carMovingProbe = { false }
        }
    }

    private fun trackedRoute(
        destination: String,
        providerId: String = GoogleMapsNavigationProvider.ID,
        startedAtMs: Long = NOW_MS,
        currentTarget: NavigationStateStore.RouteTarget? = null,
        remainingStops: List<NavigationStateStore.RouteTarget> = emptyList(),
    ) = NavigationStateStore.Route(
        providerId = providerId,
        destination = destination,
        waypoints = emptyList(),
        startedAtMs = startedAtMs,
        currentTarget = currentTarget,
        remainingStops = remainingStops,
    )

    private fun seedFacts(
        destination: String?,
        family: NavGuidanceHub.GuidanceFamily = NavGuidanceHub.GuidanceFamily.GOOGLE,
        arrivalTime: String? = null,
        updatedAtMs: Long = NOW_MS,
    ) {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = destination ?: "",
                remainingTimeSec = 360,
                remainingDistanceMeters = 2_150,
                arrivalTime = arrivalTime ?: "",
                source = "google_notification",
                updatedAtMs = updatedAtMs,
            ),
            family = family,
            nowMs = updatedAtMs,
        )
    }

    /**
     * Reads both surfaces over the current shared state and asserts they agree on the
     * destination; returns the `route_status` route for surface-specific assertions.
     */
    private suspend fun assertDestinationParity(
        scope: CoroutineScope,
        expectedDestination: String?,
    ): ActiveRoute {
        val outcome = routeStatusService(scope).current()
        assertTrue("route_status must report an active route: $outcome", outcome is RouteStatusOutcome.Active)
        val statusRoute = (outcome as RouteStatusOutcome.Active).route
        val liveRoute = liveContext.current().route
        assertNotNull("live context must report an active route too", liveRoute)
        assertEquals("route_status destination", expectedDestination, statusRoute.destination)
        assertEquals("live context destination", expectedDestination, liveRoute?.destination)
        return statusRoute
    }

    @Test
    fun `tracked destination wins over the facts destination on both paths`() = runTest {
        seedFacts(destination = "Facts Place", arrivalTime = "14:15")
        navigation.set(trackedRoute(destination = "Kerkstraat 12, Haarlem"))

        val statusRoute = assertDestinationParity(backgroundScope, "Kerkstraat 12, Haarlem")

        assertNull("a known destination carries no reason", statusRoute.destinationReason)
        assertEquals("eta parity over the shared facts", "14:15", statusRoute.eta)
        assertEquals("14:15", liveContext.current().route?.eta)
    }

    @Test
    fun `active guidance distance and eta match on both paths`() = runTest {
        NavGuidanceHub.updateGoogle(
            NavGuidance(
                maneuverGaode = 2,
                distanceMeters = 300,
                etaSeconds = 600,
                totalDistMeters = 12_340,
                routeFacts = NavRouteFacts(
                    destination = "Facts Place",
                    remainingDistanceMeters = 9_999,
                    source = "google_a11y",
                    updatedAtMs = NOW_MS,
                ),
            ),
            nowMs = NOW_MS,
        )
        navigation.set(trackedRoute(destination = "Kerkstraat 12, Haarlem"))

        val statusRoute = assertDestinationParity(backgroundScope, "Kerkstraat 12, Haarlem")

        // Active guidance wins over the facts distance on both readers (12.3 km, not 10.0).
        assertEquals(12.3, statusRoute.remainingKm)
        assertEquals(12.3, liveContext.current().route?.distanceKm)
        assertNotNull("eta computed from the guidance etaSeconds on both paths", statusRoute.eta)
        assertEquals(
            "eta parity under active guidance",
            liveContext.current().route?.eta,
            statusRoute.eta,
        )
    }

    @Test
    fun `no active route is reported as absent by both paths`() = runTest {
        val outcome = routeStatusService(backgroundScope).current()

        assertEquals(RouteStatusOutcome.None, outcome)
        assertNull("live context omits the route when none is active", liveContext.current().route)
    }

    @Test
    fun `blank tracked destination is absent on both paths`() = runTest {
        navigation.set(trackedRoute(destination = ""))

        val outcome = routeStatusService(backgroundScope).current()

        assertEquals(RouteStatusOutcome.None, outcome)
        assertNull("live context omits the route for a blank tracked destination", liveContext.current().route)
    }

    @Test
    fun `coordinate-only tracked destination yields to the facts destination on both paths`() = runTest {
        seedFacts(destination = "Office park")
        navigation.set(trackedRoute(destination = "52.387,4.646"))

        val statusRoute = assertDestinationParity(backgroundScope, "Office park")

        assertNull("raw coordinates are never reported in its place", statusRoute.destinationReason)
    }

    @Test
    fun `coordinate-only tracked destination with no facts is omitted on both paths`() = runTest {
        navigation.set(trackedRoute(destination = "52.387,4.646"))

        val statusRoute = assertDestinationParity(backgroundScope, null)

        assertEquals("not_exposed_by_navigator", statusRoute.destinationReason)
    }

    @Test
    fun `facts-only route without a destination is omitted on both paths`() = runTest {
        seedFacts(destination = null, arrivalTime = "14:15")

        val statusRoute = assertDestinationParity(backgroundScope, null)

        assertEquals("not_exposed_by_navigator", statusRoute.destinationReason)
        assertEquals("eta survives the omitted destination", "14:15", statusRoute.eta)
        assertEquals("14:15", liveContext.current().route?.eta)
    }

    @Test
    fun `stale facts destination matches on both paths and both mark it stale`() = runTest {
        seedFacts(destination = "Albert Heijn Damrak", arrivalTime = "14:15")
        nowMsValue = NOW_MS + 180_000L

        val statusRoute = assertDestinationParity(backgroundScope, "Albert Heijn Damrak")

        val liveRoute = liveContext.current().route
        assertTrue("route_status marks the expired sample stale", statusRoute.isStale)
        assertEquals(true, liveRoute?.stale)
        assertEquals("route_status keeps the stale arrival clock", "14:15", statusRoute.eta)
        assertEquals("live context keeps the stale arrival clock", "14:15", liveRoute?.eta)
        assertNull("an old remaining distance would read as current", statusRoute.remainingKm)
        assertNull(liveRoute?.distanceKm)
    }

    @Test
    fun `tracked route with a silent hub borrows its own stale eta and marks both stale`() = runTest {
        navigation.set(trackedRoute(destination = "Home street", startedAtMs = NOW_MS))
        seedFacts(destination = "Home street", arrivalTime = "14:15", updatedAtMs = NOW_MS + 60_000L)
        nowMsValue = NOW_MS + 60_000L + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 30_000L

        val statusRoute = assertDestinationParity(backgroundScope, "Home street")

        assertTrue("route_status marks the silent-hub route stale", statusRoute.isStale)
        assertEquals("route_status borrows the tracked route's own stale arrival clock", "14:15", statusRoute.eta)
        assertEquals(
            "eta parity in the tracked stale branch",
            liveContext.current().route?.eta,
            statusRoute.eta,
        )
        assertEquals(true, liveContext.current().route?.stale)
        assertNull("an old remaining distance is not presented as current", statusRoute.remainingKm)
        assertNull(liveContext.current().route?.distanceKm)
    }

    @Test
    fun `foreign navigator facts are not borrowed for a coordinate-only tracked destination`() = runTest {
        // A coordinate-only tracked label would fall back to the facts label if either
        // reader stopped isolating the foreign hub, so the null destination below is
        // what actually proves isolation on both paths (with a text tracked label the
        // tracked-first resolver would hide a broken isolation).
        seedFacts(destination = "Facts Place", arrivalTime = "14:15")
        navigation.set(trackedRoute(destination = "52.387,4.646", providerId = "yandex_navi"))

        val statusRoute = assertDestinationParity(backgroundScope, null)

        assertEquals("not_exposed_by_navigator", statusRoute.destinationReason)
        assertNull("foreign eta must never be borrowed", statusRoute.eta)
        assertNull(liveContext.current().route?.eta)
    }

    @Test
    fun `multi-stop plan reports the final destination on both paths not the current stop`() = runTest {
        val currentStop = NavigationStateStore.RouteTarget(
            label = "Stop one",
            routingText = "Stop one street",
        )
        val finalStop = NavigationStateStore.RouteTarget(
            label = "Home street",
            routingText = "Home street 1",
        )
        seedFacts(destination = "Stop one")
        navigation.set(
            trackedRoute(
                destination = "Home street",
                currentTarget = currentStop,
                remainingStops = listOf(finalStop),
            ),
        )

        val statusRoute = assertDestinationParity(backgroundScope, "Home street")

        // The live context exposes no current-target field; these route_status-only
        // fields pin that its destination staying "Home street" is the final-destination
        // contract (D4.2), not an accident of the current stop sharing the label.
        assertEquals(currentStop.label, statusRoute.currentTarget)
        assertEquals(listOf(finalStop.label), statusRoute.stops)
    }

    @Test
    fun `whitespace-padded tracked destination is trimmed identically on both paths`() = runTest {
        navigation.set(trackedRoute(destination = "  Kerkstraat 12, Haarlem  "))

        assertDestinationParity(backgroundScope, "Kerkstraat 12, Haarlem")
    }

    private companion object {
        const val NOW_MS: Long = 1_700_000_100_000L
    }
}
