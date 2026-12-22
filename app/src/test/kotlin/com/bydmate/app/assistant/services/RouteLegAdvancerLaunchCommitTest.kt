package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BUG-038 item 2 and the observed-route validator: a successful next-leg launch commits through
 * [NavigationStateStore.replaceIf] only when the state observed after the launch is one the
 * launch itself left. The real starter commits a coordinate launch target whose routing text is
 * the formatted coordinates (`GooglePlanCommit.targetOf` over
 * [RouteDestination.Coordinates]), which differs from a precise anchored text target's routing
 * text (`withFinalAnchor` keeps the text); that shape must still advance. A foreign route
 * committed during the launch is left untouched and emits no event.
 */
class RouteLegAdvancerLaunchCommitTest {

    @Before fun clearHub() = NavGuidanceHub.reset()

    @After fun resetHub() = NavGuidanceHub.reset()

    private companion object {
        const val T0 = 1_000_000L
    }

    private val stopOne = NavigationStateStore.RouteTarget(
        "Stop one", "Stop one street", 52.1, 5.1, AddressPrecision.HOUSE,
    )

    /** Final stop routed by text but anchored precisely (D3.5): text routing, known point. */
    private val anchoredFinal = NavigationStateStore.RouteTarget(
        "Home street", "Home street 1, Amsterdam", 52.0, 5.0, AddressPrecision.STREET,
    )

    private val stopTwo = NavigationStateStore.RouteTarget(
        "Stop two", "Stop two street", 52.2, 5.2, AddressPrecision.HOUSE,
    )

    private class FakeStarter : RouteLauncherPort {
        var onLaunch: (() -> Unit)? = null
        val requests = mutableListOf<RouteLaunchRequest>()

        override suspend fun resolveAddress(query: String): AddressResolveOutcome =
            AddressResolveOutcome.Unresolved

        override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome {
            requests += request
            onLaunch?.invoke()
            return RouteLaunchOutcome.Started("google_maps", request.destination.label)
        }
    }

    private class Fixture {
        val state = NavigationStateStore()
        val starter = FakeStarter()
        val events = mutableListOf<ConversationEvent>()
        val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { events += it }).apply {
            currentLocation = { null } // hermetic: proximity stays UNKNOWN, never a stale global fix
        }
    }

    private fun legsRoute(remaining: List<NavigationStateStore.RouteTarget>) = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = "Home street",
        waypoints = listOf("Stop one street"),
        startedAtMs = T0,
        destinationLat = null,
        destinationLon = null,
        routingQuery = "Home street 1, Amsterdam",
        currentTarget = stopOne,
        remainingStops = remaining,
        strategy = GoogleMultistopMode.LEGS,
    )

    private fun arrivalSnapshot() = NavGuidanceHub.Snapshot(
        active = true,
        maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
        maneuverGaodeMs = T0 + 1_000L,
        lastUpdateMs = T0 + 1_000L,
    )

    /**
     * The committed target `GooglePlanCommit.targetOf` writes for a coordinate destination:
     * routing text is [formatCoordinates] of the point, label is the destination label.
     */
    private fun coordinateCommitTarget(destination: RouteDestination.Coordinates) =
        NavigationStateStore.RouteTarget(
            label = destination.label.trim().ifEmpty { formatCoordinates(destination.lat, destination.lon) },
            routingText = formatCoordinates(destination.lat, destination.lon),
            lat = destination.lat,
            lon = destination.lon,
            precision = AddressPrecision.HOUSE,
        )

    // Reviewer High regression (U5-A round 1): the last leg's next stop is a precise anchored
    // TEXT target, so the advancer launches it by coordinates and the real plan commit stores
    // routingText "52,5" instead of the address text. The advance must adopt the planned next
    // target, commit conditionally and emit the arrived event.
    @Test fun `advance accepts the coordinate commit for a precise anchored text next stop`() = runTest {
        val f = Fixture()
        val route = legsRoute(remaining = listOf(anchoredFinal))
        f.state.set(route)
        val launchStampMs = T0 + 3_000L
        f.starter.onLaunch = {
            // The full route `GoogleRoutePlan.planStart` -> `planCommit` -> `commitPlan`
            // writes for this launch: destination label, routing query = the formatted
            // coordinates, route-level coordinates, LEGS strategy, pending waypoints empty.
            f.state.set(
                route.copy(
                    destination = "Home street",
                    waypoints = emptyList(),
                    destinationLat = 52.0,
                    destinationLon = 5.0,
                    routingQuery = formatCoordinates(52.0, 5.0),
                    currentTarget = coordinateCommitTarget(RouteDestination.Coordinates(52.0, 5.0, "Home street")),
                    remainingStops = emptyList(),
                    strategy = GoogleMultistopMode.LEGS,
                    startedAtMs = launchStampMs,
                ),
            )
        }

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals(
            RouteDestination.Coordinates(52.0, 5.0, "Home street"),
            f.starter.requests.single().destination,
        )
        assertEquals("the planned anchored text target is adopted", anchoredFinal, f.state.current()?.currentTarget)
        assertEquals(emptyList<NavigationStateStore.RouteTarget>(), f.state.current()?.remainingStops)
        assertEquals("the validated observed launch stamp becomes the leg stamp", launchStampMs, f.state.current()?.startedAtMs)
        assertEquals(52.0, f.state.current()?.destinationLat)
        assertEquals(listOf("arrived at Stop one, guiding to Home street"), f.events.map { it.text })
    }

    // The provider-fresh shape of the same launch: no plan target yet, the tracked destination
    // is the formatted coordinates of the launched point. Also accepted, with the planned target.
    @Test fun `advance accepts a provider fresh coordinate route for the next stop`() = runTest {
        val f = Fixture()
        val route = legsRoute(remaining = listOf(anchoredFinal))
        f.state.set(route)
        f.starter.onLaunch = {
            f.state.set(
                route.copy(
                    destination = formatCoordinates(52.0, 5.0),
                    waypoints = emptyList(),
                    currentTarget = null,
                    remainingStops = emptyList(),
                    startedAtMs = T0 + 3_000L,
                ),
            )
        }

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals(anchoredFinal, f.state.current()?.currentTarget)
        assertEquals(T0 + 3_000L, f.state.current()?.startedAtMs)
        assertEquals(listOf("arrived at Stop one, guiding to Home street"), f.events.map { it.text })
    }

    // A route the driver started during the suspended launch is not the launch's own state:
    // the conditional commit must not overwrite it and no arrived event may be emitted for it.
    @Test fun `advance leaves a foreign route committed during the launch and emits no event`() = runTest {
        val f = Fixture()
        val route = legsRoute(remaining = listOf(stopTwo, anchoredFinal))
        f.state.set(route)
        val foreignTarget = NavigationStateStore.RouteTarget(
            "Office park", "Office street 9", 53.0, 6.0, AddressPrecision.HOUSE,
        )
        val foreign = route.copy(
            destination = "Office street 9",
            waypoints = emptyList(),
            currentTarget = foreignTarget,
            remainingStops = emptyList(),
            startedAtMs = T0 + 3_000L,
        )
        f.starter.onLaunch = { f.state.set(foreign) }

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertEquals(
            RouteDestination.Coordinates(52.2, 5.2, "Stop two"),
            f.starter.requests.single().destination,
        )
        assertEquals("the concurrent newer route is never overwritten", foreign, f.state.current())
        assertTrue("no arrived event for a commit that was not ours: ${f.events}", f.events.isEmpty())
    }
}
