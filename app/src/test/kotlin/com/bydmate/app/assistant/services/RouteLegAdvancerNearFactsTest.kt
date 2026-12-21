package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Near-facts latch of [RouteLegAdvancer]: near route facts observed on a signal-less tick are
 * remembered for the current leg, so the guidance-removal tick that follows the notification
 * path clearing the hub's live facts (and family) still reads NEAR within the facts timeout.
 * Fresher known-far facts clear the latch, unknown remaining fields never do, facts stamped
 * before the leg launched (or unstamped) never set it, a new leg never reuses it, and the
 * timeout is hard even across a held (failed/backoff) launch.
 */
class RouteLegAdvancerNearFactsTest {

    @Before fun clearHub() = NavGuidanceHub.reset()

    @After fun resetHub() = NavGuidanceHub.reset()

    private companion object {
        const val T0 = 1_000_000L
        const val SEEN_MS = T0 + 10_000L
        const val REMOVED_MS = SEEN_MS + 5_000L
        const val TICK_MS = REMOVED_MS + 10_000L

        /** One second after the removal stamp: inside the grace, so a tick here has no signal. */
        const val NEAR_MS = REMOVED_MS + 1_000L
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
        val requests = mutableListOf<RouteLaunchRequest>()

        override suspend fun resolveAddress(query: String): AddressResolveOutcome =
            AddressResolveOutcome.Unresolved

        override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome {
            requests += request
            return outcome
        }
    }

    private class Fixture {
        val state = NavigationStateStore()
        val starter = FakeStarter()
        val events = mutableListOf<ConversationEvent>()
        val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { events += it }).apply {
            currentLocation = { RouteAnchor(53.0, 5.1) } // ~100 km from every stop: fix never NEAR
        }
    }

    private fun legsRoute(
        current: NavigationStateStore.RouteTarget = stopOne,
        remaining: List<NavigationStateStore.RouteTarget> = listOf(stopTwo, finalStop),
        startedAtMs: Long = T0,
    ) = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = "Home street",
        waypoints = listOf("Stop one street", "Stop two street"),
        startedAtMs = startedAtMs,
        destinationLat = 52.0,
        destinationLon = 5.0,
        routingQuery = "Home street 1",
        currentTarget = current,
        remainingStops = remaining,
        strategy = GoogleMultistopMode.LEGS,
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

    /** Facts with data only via the destination label: both remaining fields unknown (0). */
    private fun unknownRemainingSnapshot(updatedAtMs: Long) = NavGuidanceHub.Snapshot(
        active = true,
        lastUpdateMs = updatedAtMs,
        routeFacts = NavRouteFacts(destination = "Stop one", updatedAtMs = updatedAtMs),
    )

    /** Seeds the hub stamps the removal check reads: seen at [seenMs], removed at [removedMs]. */
    private fun seedGuidanceRemoved(seenMs: Long = SEEN_MS, removedMs: Long = REMOVED_MS) {
        NavGuidanceHub.reset()
        NavGuidanceHub.updateGoogle(
            NavGuidance(
                maneuverGaode = NavManeuverCodes.GAODE_LEFT,
                routeFacts = NavRouteFacts(destination = "Stop one", updatedAtMs = seenMs),
            ),
            nowMs = seenMs,
        )
        NavGuidanceHub.snapshot(seenMs)
        NavGuidanceHub.noteNotificationRemoved(NavGuidanceHub.GuidanceFamily.GOOGLE, removedMs)
    }

    /** Latches near facts (100 m / 30 s at [NEAR_MS]) on a leg-1 signal-less tick; the removal grace has not passed yet. */
    private suspend fun Fixture.latchNearFacts(route: NavigationStateStore.Route) {
        val action = advancer.onWatcherTick(
            NEAR_MS,
            route,
            factsSnapshot(distanceMeters = 100, timeSec = 30, updatedAtMs = NEAR_MS),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertEquals(RouteLegAdvancer.Action.NONE, action)
        assertTrue(starter.requests.isEmpty())
    }

    // Fresher known-far facts (stamped after the near ones) clear the latch: the later removal
    // tick with cleared facts and no family then ends the plan instead of advancing.
    @Test fun `fresher known-far facts clear the latch so the removal ends the plan`() = runTest {
        seedGuidanceRemoved()
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        f.latchNearFacts(route)

        val farTick = f.advancer.onWatcherTick(
            REMOVED_MS + 2_000L,
            route,
            factsSnapshot(distanceMeters = 5_000, timeSec = 600, updatedAtMs = REMOVED_MS + 2_000L),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertEquals(RouteLegAdvancer.Action.NONE, farTick)

        val action = f.advancer.onWatcherTick(TICK_MS, route, NavGuidanceHub.Snapshot(), null)

        assertEquals(RouteLegAdvancer.Action.END_PLAN, action)
        assertTrue(f.starter.requests.isEmpty())
        assertEquals(route, f.state.current())
        assertTrue(f.events.isEmpty())
    }

    // Facts whose remaining fields are unknown (0/0, data only via the destination) are
    // neither near nor known-far: they must not clear a latched near, so the removal advances.
    @Test fun `unknown remaining fields do not clear the latch so the removal advances`() = runTest {
        seedGuidanceRemoved()
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        f.latchNearFacts(route)

        val unknownTick = f.advancer.onWatcherTick(
            REMOVED_MS + 2_000L,
            route,
            unknownRemainingSnapshot(updatedAtMs = REMOVED_MS + 2_000L),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertEquals(RouteLegAdvancer.Action.NONE, unknownTick)

        val action = f.advancer.onWatcherTick(TICK_MS, route, NavGuidanceHub.Snapshot(), null)

        assertEquals(RouteLegAdvancer.Action.ADVANCED, action)
        assertEquals(stopTwo, f.state.current()?.currentTarget)
    }

    // One millisecond past the facts timeout the latch no longer counts as NEAR: the removal
    // tick ends the plan rather than advancing on remembered facts.
    @Test fun `removal after the latch timeout ends the plan instead of advancing`() = runTest {
        seedGuidanceRemoved()
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        f.latchNearFacts(route)

        val action = f.advancer.onWatcherTick(
            NEAR_MS + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 1L,
            route,
            NavGuidanceHub.Snapshot(),
            null,
        )

        assertEquals(RouteLegAdvancer.Action.END_PLAN, action)
        assertTrue(f.starter.requests.isEmpty())
        assertEquals(route, f.state.current())
    }

    // Near facts stamped before this leg launched never latch: the tick must not rescue the
    // later removal from ending the plan (within the latch TTL, so only the since-leg guard
    // can explain the END_PLAN).
    @Test fun `pre-leg near facts never latch`() = runTest {
        seedGuidanceRemoved()
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)

        val preLeg = f.advancer.onWatcherTick(
            REMOVED_MS + 2_000L,
            route,
            factsSnapshot(distanceMeters = 100, timeSec = 30, updatedAtMs = T0 - 1L),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertEquals(RouteLegAdvancer.Action.NONE, preLeg)

        val action = f.advancer.onWatcherTick(TICK_MS, route, NavGuidanceHub.Snapshot(), null)

        assertEquals(RouteLegAdvancer.Action.END_PLAN, action)
        assertTrue(f.starter.requests.isEmpty())
        assertEquals(route, f.state.current())
    }

    // Unstamped near facts (updatedAtMs == 0) count as stale, distinctly from a pre-leg stamp:
    // an arrival with a far fix must HOLD, not advance on the unstamped near numbers.
    @Test fun `arrival with unstamped near facts and a far fix holds`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val hub = NavGuidanceHub.Snapshot(
            active = true,
            maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
            maneuverGaodeMs = T0 + 1_000L,
            lastUpdateMs = T0 + 1_000L,
            routeFacts = NavRouteFacts(
                remainingDistanceMeters = 100,
                remainingTimeSec = 30,
                updatedAtMs = 0L,
            ),
        )

        val action = f.advancer.onWatcherTick(
            T0 + 2_000L, route, hub, NavGuidanceHub.GuidanceFamily.GOOGLE,
        )

        assertEquals(RouteLegAdvancer.Action.HOLD, action)
        assertTrue(f.starter.requests.isEmpty())
        assertEquals(route, f.state.current())
        assertTrue(f.events.isEmpty())
    }

    // A restarted leg (new startedAtMs) for the same stop never reuses the prior leg's latch.
    // The restart and the removal decision stay inside the prior latch's 90 s TTL (decision at
    // T0 + 40_000, latch age 39 s), so only the startedAtMs key mismatch can prevent the advance.
    @Test fun `a new leg launched later never reuses the prior leg latch`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        val latchTick = f.advancer.onWatcherTick(
            T0 + 2_000L,
            route,
            factsSnapshot(distanceMeters = 100, timeSec = 30, updatedAtMs = T0 + 1_000L),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertEquals(RouteLegAdvancer.Action.NONE, latchTick)

        val restartedAtMs = T0 + 20_000L
        val seenMs = restartedAtMs + 5_000L
        val removedMs = seenMs + 5_000L
        val restarted = legsRoute(startedAtMs = restartedAtMs)
        f.state.set(restarted)
        seedGuidanceRemoved(seenMs, removedMs)

        val action = f.advancer.onWatcherTick(
            removedMs + 10_000L, restarted, NavGuidanceHub.Snapshot(), null,
        )

        assertEquals(RouteLegAdvancer.Action.END_PLAN, action)
        assertTrue(f.starter.requests.isEmpty())
        assertEquals(restarted, f.state.current())
    }

    // A different current stop on the same launch stamp never reuses the latch either.
    @Test fun `a different current stop never reuses the prior stop latch`() = runTest {
        seedGuidanceRemoved()
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        f.latchNearFacts(route)

        val movedOn = legsRoute(current = stopTwo, remaining = listOf(finalStop))
        f.state.set(movedOn)

        val action = f.advancer.onWatcherTick(TICK_MS, movedOn, NavGuidanceHub.Snapshot(), null)

        assertEquals(RouteLegAdvancer.Action.END_PLAN, action)
        assertTrue(f.starter.requests.isEmpty())
        assertEquals(movedOn, f.state.current())
    }

    // A failed launch HOLDs (and the backoff tick HOLDs without relaunching) without dropping
    // the latch: the retry at exactly the facts-timeout boundary still advances.
    @Test fun `held launch retains the latch and the retry at the timeout boundary advances`() = runTest {
        seedGuidanceRemoved()
        val f = Fixture()
        f.starter.outcome = RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
        val route = legsRoute()
        f.state.set(route)
        f.latchNearFacts(route)

        val held = f.advancer.onWatcherTick(TICK_MS, route, NavGuidanceHub.Snapshot(), null)
        assertEquals(RouteLegAdvancer.Action.HOLD, held)
        assertEquals(1, f.starter.requests.size)
        assertEquals(route, f.state.current())

        val backedOff = f.advancer.onWatcherTick(TICK_MS + 1_000L, route, NavGuidanceHub.Snapshot(), null)
        assertEquals(RouteLegAdvancer.Action.HOLD, backedOff)
        assertEquals("no relaunch inside the backoff window", 1, f.starter.requests.size)

        f.starter.outcome = RouteLaunchOutcome.Started("google_maps", "next")
        val retried = f.advancer.onWatcherTick(
            NEAR_MS + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS,
            route,
            NavGuidanceHub.Snapshot(),
            null,
        )

        assertEquals(RouteLegAdvancer.Action.ADVANCED, retried)
        assertEquals(2, f.starter.requests.size)
        assertEquals(stopTwo, f.state.current()?.currentTarget)
    }

    // The timeout is hard even after a HOLD: once the latched facts are stale the removal
    // ends the plan (END_PLAN, no relaunch) instead of holding forever on the backoff path.
    @Test fun `removal after the timeout ends the plan even after a held launch`() = runTest {
        seedGuidanceRemoved()
        val f = Fixture()
        f.starter.outcome = RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
        val route = legsRoute()
        f.state.set(route)
        f.latchNearFacts(route)

        val held = f.advancer.onWatcherTick(TICK_MS, route, NavGuidanceHub.Snapshot(), null)
        assertEquals(RouteLegAdvancer.Action.HOLD, held)
        assertEquals(1, f.starter.requests.size)

        val action = f.advancer.onWatcherTick(
            NEAR_MS + NavGuidanceHub.ROUTE_FACTS_TIMEOUT_MS + 1L,
            route,
            NavGuidanceHub.Snapshot(),
            null,
        )

        assertEquals(RouteLegAdvancer.Action.END_PLAN, action)
        assertEquals("the expired latch must not relaunch the next leg", 1, f.starter.requests.size)
        assertEquals(route, f.state.current())
    }
}
