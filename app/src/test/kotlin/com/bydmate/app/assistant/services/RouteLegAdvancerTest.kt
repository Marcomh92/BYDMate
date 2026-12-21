package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D2.3 leg advance: only positive signals (arrival maneuver, near facts, or guidance removed
 * near the target) move a `legs` plan to its next stop; removal far away ends the plan.
 */
class RouteLegAdvancerTest {

    @After fun resetHub() = NavGuidanceHub.reset()

    private companion object {
        const val T0 = 1_000_000L
        const val SEEN_MS = T0 + 10_000L
        const val REMOVED_MS = SEEN_MS + 5_000L
        const val TICK_MS = REMOVED_MS + 10_000L
    }

    private val stopOne = NavigationStateStore.RouteTarget(
        "Stop one", "Stop one street", 52.1, 5.1, AddressPrecision.HOUSE,
    )
    private val stopTwo = NavigationStateStore.RouteTarget(
        "Stop two", "Stop two street", 52.2, 5.2, AddressPrecision.HOUSE,
    )
    private val finalStop = NavigationStateStore.RouteTarget(
        "Home street", "Home street 1", 52.0, 5.0, AddressPrecision.HOUSE,
    )

    private class FakeStarter : RouteLauncherPort {
        var outcome: RouteLaunchOutcome = RouteLaunchOutcome.Started("google_maps", "next")
        var onLaunch: (() -> Unit)? = null
        val requests = mutableListOf<RouteLaunchRequest>()

        override suspend fun resolveAddress(query: String): AddressResolveOutcome =
            AddressResolveOutcome.Unresolved

        override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome {
            requests += request
            onLaunch?.invoke()
            return outcome
        }
    }

    private class Fixture {
        val state = NavigationStateStore()
        val starter = FakeStarter()
        val events = mutableListOf<ConversationEvent>()
        val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { events += it })
    }

    private fun legsRoute(
        current: NavigationStateStore.RouteTarget = stopOne,
        remaining: List<NavigationStateStore.RouteTarget> = listOf(stopTwo, finalStop),
        startedAtMs: Long = T0,
        strategy: GoogleMultistopMode = GoogleMultistopMode.LEGS,
        providerId: String = GoogleMapsNavigationProvider.ID,
    ) = NavigationStateStore.Route(
        providerId = providerId,
        destination = "Home street",
        waypoints = listOf("Stop one street", "Stop two street"),
        startedAtMs = startedAtMs,
        destinationLat = 52.0,
        destinationLon = 5.0,
        routingQuery = "Home street 1",
        currentTarget = current,
        remainingStops = remaining,
        strategy = strategy,
    )

    private fun arrivalSnapshot(atMs: Long = T0 + 1_000L) = NavGuidanceHub.Snapshot(
        active = true,
        maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
        maneuverGaodeMs = atMs,
        lastUpdateMs = atMs,
    )

    private fun factsSnapshot(distanceMeters: Int, timeSec: Int, updatedAtMs: Long) =
        NavGuidanceHub.Snapshot(
            active = true,
            lastUpdateMs = updatedAtMs,
            routeFacts = NavRouteFacts(
                remainingDistanceMeters = distanceMeters,
                remainingTimeSec = timeSec,
                updatedAtMs = updatedAtMs,
            ),
        )

    /** Seeds the hub stamps the removal check reads: seen at [SEEN_MS], removed at [REMOVED_MS]. */
    private fun seedGuidanceRemoved() {
        NavGuidanceHub.reset()
        NavGuidanceHub.updateGoogle(
            NavGuidance(
                maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                routeFacts = NavRouteFacts(destination = "Stop one", updatedAtMs = SEEN_MS),
            ),
            nowMs = SEEN_MS,
        )
        NavGuidanceHub.snapshot(SEEN_MS)
        NavGuidanceHub.noteNotificationRemoved(NavGuidanceHub.GuidanceFamily.GOOGLE, REMOVED_MS)
    }

    @Test fun `budgets pin the leg radius and the native and restore windows`() {
        assertEquals(8_000L, AssistantBudgets.NATIVE_START_CONFIRM_MS)
        assertEquals(300.0, AssistantBudgets.LEG_ARRIVAL_RADIUS_METERS, 0.0)
        assertEquals(180_000L, AssistantBudgets.RESTORED_ROUTE_CONFIRM_MS)
        assertEquals(120_000L, AssistantBudgets.PREVIEW_CONFIRM_WINDOW_MS)
    }

    @Test fun `arrival maneuver launches the next leg and advances the plan`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        val request = f.starter.requests.single()
        assertEquals(RouteMode.START, request.mode)
        assertEquals(RouteDestination.Coordinates(52.2, 5.2, "Stop two"), request.destination)
        val tracked = f.state.current()
        assertEquals(stopTwo, tracked?.currentTarget)
        assertEquals(listOf(finalStop), tracked?.remainingStops)
        assertEquals(listOf("Stop two street"), tracked?.waypoints)
        assertEquals(T0 + 2_000L, tracked?.startedAtMs)
        assertEquals(listOf("arrived at Stop one, guiding to Stop two"), f.events.map { it.text })
    }

    @Test fun `text next stop launches by its routing text`() = runTest {
        val f = Fixture()
        val textStop = NavigationStateStore.RouteTarget("Stop two", "Stop two street")
        val route = legsRoute(remaining = listOf(textStop, finalStop))
        f.state.set(route)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals(
            RouteDestination.Text("Stop two street", "Stop two"),
            f.starter.requests.single().destination,
        )
        assertTrue(f.starter.requests.single().approximate)
    }

    @Test fun `arrival maneuver from before this leg launched does not advance`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)

        val action = f.advancer.onWatcherTick(
            T0 + 2_000L, route, arrivalSnapshot(atMs = T0 - 1), NavGuidanceHub.GuidanceFamily.GOOGLE,
        )

        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertTrue(f.starter.requests.isEmpty())
        assertEquals(route, f.state.current())
    }

    @Test fun `fresh facts at the leg radius boundary advance`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val hub = factsSnapshot(distanceMeters = 300, timeSec = 600, updatedAtMs = T0 + 1_000L)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals(stopTwo, f.state.current()?.currentTarget)
    }

    @Test fun `fresh facts with one minute remaining advance even when far in metres`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val hub = factsSnapshot(distanceMeters = 5_000, timeSec = 60, updatedAtMs = T0 + 1_000L)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
    }

    @Test fun `facts just outside both near bounds do not advance`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val hub = factsSnapshot(distanceMeters = 301, timeSec = 61, updatedAtMs = T0 + 1_000L)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertTrue(f.starter.requests.isEmpty())
    }

    @Test fun `stale facts from the previous leg do not advance this leg`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val hub = factsSnapshot(distanceMeters = 100, timeSec = 30, updatedAtMs = T0 - 1)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertTrue(f.starter.requests.isEmpty())
    }

    @Test fun `facts without a stamp count as stale`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val hub = factsSnapshot(distanceMeters = 100, timeSec = 30, updatedAtMs = 0L)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertTrue(f.starter.requests.isEmpty())
    }

    @Test fun `signals from another navigator family are ignored`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.YANDEX)

        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertTrue(f.starter.requests.isEmpty())
    }

    @Test fun `guidance removed near the current stop advances`() = runTest {
        NavGuidanceHub.reset()
        try {
            seedGuidanceRemoved()
            val f = Fixture()
            f.advancer.currentLocation = { RouteAnchor(52.1, 5.1) }
            val route = legsRoute()
            f.state.set(route)

            val action = f.advancer.onWatcherTick(
                TICK_MS, route, NavGuidanceHub.Snapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE,
            )

            assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
            assertEquals(stopTwo, f.state.current()?.currentTarget)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `guidance removed far from the current stop ends the plan without launching`() = runTest {
        NavGuidanceHub.reset()
        try {
            seedGuidanceRemoved()
            val f = Fixture()
            f.advancer.currentLocation = { RouteAnchor(53.0, 5.1) }
            val route = legsRoute()
            f.state.set(route)

            val action = f.advancer.onWatcherTick(
                TICK_MS, route, NavGuidanceHub.Snapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE,
            )

            assertEquals(RouteLegAdvancer.Action.END_PLAN, action)
            assertTrue(f.starter.requests.isEmpty())
            assertEquals(route, f.state.current())
            assertTrue(f.events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `guidance removed near an imprecise target still ends the plan`() = runTest {
        NavGuidanceHub.reset()
        try {
            seedGuidanceRemoved()
            val f = Fixture()
            f.advancer.currentLocation = { RouteAnchor(52.1, 5.1) }
            val imprecise = stopOne.copy(precision = AddressPrecision.AREA)
            val route = legsRoute(current = imprecise)
            f.state.set(route)

            val action = f.advancer.onWatcherTick(
                TICK_MS, route, NavGuidanceHub.Snapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE,
            )

            assertEquals(RouteLegAdvancer.Action.END_PLAN, action)
            assertTrue(f.starter.requests.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `tick right after an advance with the old facts does not advance again`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val launchStamp = T0 + 5_000L
        // The real starter stores the provider route for the new leg: a fresh stamp, no plan.
        f.starter.onLaunch = {
            f.state.set(
                legsRoute(current = stopTwo, remaining = listOf(finalStop)).copy(
                    destination = "Stop two street",
                    currentTarget = null,
                    startedAtMs = launchStamp,
                ),
            )
        }
        val hub = factsSnapshot(distanceMeters = 100, timeSec = 30, updatedAtMs = T0 + 1_000L)

        val first = f.advancer.onWatcherTick(T0 + 2_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)
        assertEquals(RouteLegAdvancer.Action.ADVANCED, first)
        val advanced = f.state.current()!!
        assertEquals(launchStamp, advanced.startedAtMs)

        val second = f.advancer.onWatcherTick(launchStamp + 1_000L, advanced, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.NONE, second)
        assertEquals("the old facts must not relaunch the next leg", 1, f.starter.requests.size)
    }

    @Test fun `advance adopts the anchored target the launch stored`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val anchored = stopTwo.copy(lat = 52.25, lon = 5.25, precision = AddressPrecision.STREET)
        f.starter.onLaunch = {
            f.state.set(
                route.copy(currentTarget = anchored, remainingStops = listOf(finalStop), startedAtMs = T0 + 3_000L),
            )
        }

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals(anchored, f.state.current()?.currentTarget)
        assertEquals(T0 + 3_000L, f.state.current()?.startedAtMs)
    }

    // D3.5: an imprecise anchored target stored by the launch is rejected; the planned
    // (unanchored) next target stays current.
    @Test fun `advance rejects an imprecise anchored target and keeps the planned target`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val impreciseAnchored = stopTwo.copy(lat = 52.25, lon = 5.25, precision = AddressPrecision.AREA)
        f.starter.onLaunch = {
            f.state.set(
                route.copy(currentTarget = impreciseAnchored, remainingStops = listOf(finalStop), startedAtMs = T0 + 3_000L),
            )
        }

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals("the planned target wins over the imprecise anchor", stopTwo, f.state.current()?.currentTarget)
    }

    // D3.5: a next stop whose stored point is only area-precise launches by its routing text,
    // even though coordinates are present.
    @Test fun `an imprecise next stop with coordinates launches by text`() = runTest {
        val f = Fixture()
        val impreciseStop = stopTwo.copy(precision = AddressPrecision.AREA)
        val route = legsRoute(remaining = listOf(impreciseStop, finalStop))
        f.state.set(route)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals(
            RouteDestination.Text("Stop two street", "Stop two"),
            f.starter.requests.single().destination,
        )
    }

    // D3.5: route-level destination coordinates are filled from the final target only when
    // that target is precise.
    @Test fun `advance fills route coordinates from a precise final target`() = runTest {
        val f = Fixture()
        val route = legsRoute(remaining = listOf(finalStop)).copy(destinationLat = null, destinationLon = null)
        f.state.set(route)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals(52.0, f.state.current()?.destinationLat)
        assertEquals(5.0, f.state.current()?.destinationLon)
    }

    @Test fun `advance leaves route coordinates unset for an imprecise final target`() = runTest {
        val f = Fixture()
        val impreciseFinal = finalStop.copy(precision = AddressPrecision.AREA)
        val route = legsRoute(remaining = listOf(impreciseFinal)).copy(destinationLat = null, destinationLon = null)
        f.state.set(route)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals("an area-level final point never arms the arrival gate", null, f.state.current()?.destinationLat)
        assertEquals(null, f.state.current()?.destinationLon)
    }

    @Test fun `failed next leg changes nothing and retries only after the backoff`() = runTest {
        val f = Fixture()
        f.starter.outcome = RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
        val route = legsRoute()
        f.state.set(route)
        val hub = arrivalSnapshot()

        val first = f.advancer.onWatcherTick(T0 + 2_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)
        assertEquals(RouteLegAdvancer.Action.NONE, first)
        assertEquals(route, f.state.current())
        assertTrue(f.events.isEmpty())

        val soon = f.advancer.onWatcherTick(T0 + 3_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)
        assertEquals(RouteLegAdvancer.Action.NONE, soon)
        assertEquals("no retry inside the backoff window", 1, f.starter.requests.size)

        f.starter.outcome = RouteLaunchOutcome.Started("google_maps", "Stop two")
        val retried = f.advancer.onWatcherTick(T0 + 20_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE)
        assertEquals(RouteLegAdvancer.Action.ADVANCED, retried)
        assertEquals(2, f.starter.requests.size)
    }

    @Test fun `native strategy routes are left alone even on an arrival signal`() = runTest {
        val f = Fixture()
        val route = legsRoute(strategy = GoogleMultistopMode.NATIVE)
        f.state.set(route)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertTrue(f.starter.requests.isEmpty())
    }

    @Test fun `a plan heading to its final destination has no leg to advance`() = runTest {
        val f = Fixture()
        val route = legsRoute(current = finalStop, remaining = emptyList())
        f.state.set(route)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.GOOGLE)

        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertTrue(f.starter.requests.isEmpty())
    }

    @Test fun `non-google tracked routes are left alone`() = runTest {
        val f = Fixture()
        val route = legsRoute(providerId = "yandex")
        f.state.set(route)

        val action = f.advancer.onWatcherTick(T0 + 2_000L, route, arrivalSnapshot(), NavGuidanceHub.GuidanceFamily.YANDEX)

        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertTrue(f.starter.requests.isEmpty())
    }
}
