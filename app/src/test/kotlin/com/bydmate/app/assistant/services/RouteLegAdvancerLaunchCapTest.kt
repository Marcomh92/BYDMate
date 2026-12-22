package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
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
 * BUG-038 item 1: next-leg launch retries are capped per leg.
 * At most [RouteLegAdvancer.MAX_NEXT_LEG_LAUNCH_ATTEMPTS] launches run for one leg key (launch
 * stamp plus next stop's routing text); once they failed, further ticks return
 * [RouteLegAdvancer.Action.NONE] (never HOLD) and launch nothing, and that stays sticky for the
 * same leg key. The attempt memory resets on a successful launch and when the leg key changes.
 * Ordinary backoff HOLDs before exhaustion live in [RouteLegAdvancerTest].
 */
class RouteLegAdvancerLaunchCapTest {

    @Before fun clearHub() = NavGuidanceHub.reset()

    @After fun resetHub() = NavGuidanceHub.reset()

    private companion object {
        const val T0 = 1_000_000L

        /** Retry backoff of the advancer: ticks this far apart may launch again. */
        const val BACKOFF_MS = 15_000L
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
        var outcome: RouteLaunchOutcome = RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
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
            currentLocation = { null } // hermetic: proximity stays UNKNOWN, never a stale global fix
        }
    }

    private fun legsRoute(startedAtMs: Long = T0) = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = "Home street",
        waypoints = listOf("Stop one street", "Stop two street"),
        startedAtMs = startedAtMs,
        destinationLat = 52.0,
        destinationLon = 5.0,
        routingQuery = "Home street 1",
        currentTarget = stopOne,
        remainingStops = listOf(stopTwo, finalStop),
        strategy = GoogleMultistopMode.LEGS,
    )

    private fun arrivalSnapshot(atMs: Long) = NavGuidanceHub.Snapshot(
        active = true,
        maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
        maneuverGaodeMs = atMs,
        lastUpdateMs = atMs,
    )

    private suspend fun tick(
        f: Fixture,
        route: NavigationStateStore.Route,
        atMs: Long,
    ) = f.advancer.onWatcherTick(atMs, route, arrivalSnapshot(T0 + 1_000L), NavGuidanceHub.GuidanceFamily.GOOGLE)

    // Three launches run for the leg (spaced by the backoff), the tick right after the third
    // failure already reads NONE instead of HOLD (exhaustion wins over the backoff), and no
    // later tick for the same leg ever launches again.
    @Test fun `launch attempts are capped per leg and exhaustion returns NONE without launching`() = runTest {
        assertEquals(3, RouteLegAdvancer.MAX_NEXT_LEG_LAUNCH_ATTEMPTS)
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)

        assertEquals(RouteLegAdvancer.Action.HOLD, tick(f, route, T0 + 2_000L))
        assertEquals(1, f.starter.requests.size)
        assertEquals(RouteLegAdvancer.Action.HOLD, tick(f, route, T0 + 2_000L + BACKOFF_MS))
        assertEquals(2, f.starter.requests.size)
        assertEquals(RouteLegAdvancer.Action.HOLD, tick(f, route, T0 + 2_000L + 2 * BACKOFF_MS))
        assertEquals(3, f.starter.requests.size)

        // Inside the backoff of the third failed attempt: exhaustion is decided first.
        val exhausted = tick(f, route, T0 + 2_000L + 2 * BACKOFF_MS + 1_000L)
        assertEquals("an exhausted leg returns NONE, never HOLD", RouteLegAdvancer.Action.NONE, exhausted)
        assertEquals("no fourth launch for the same leg", 3, f.starter.requests.size)

        val muchLater = tick(f, route, T0 + 200_000L)
        assertEquals("exhaustion stays sticky for the same leg key", RouteLegAdvancer.Action.NONE, muchLater)
        assertEquals(3, f.starter.requests.size)
        assertEquals(route, f.state.current())
        assertTrue(f.events.isEmpty())
    }

    // A new launch stamp is a new leg key: a leg exhausted under the old key launches again
    // under the new one, and its retries count from zero (the next tick is a backoff HOLD).
    @Test fun `attempt count resets when the leg key changes`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        tick(f, route, T0 + 2_000L)
        tick(f, route, T0 + 2_000L + BACKOFF_MS)
        tick(f, route, T0 + 2_000L + 2 * BACKOFF_MS)
        assertEquals(RouteLegAdvancer.Action.NONE, tick(f, route, T0 + 2_000L + 2 * BACKOFF_MS + 1_000L))
        assertEquals(3, f.starter.requests.size)

        val newLegStartedAtMs = T0 + 500_000L
        val newLeg = legsRoute(startedAtMs = newLegStartedAtMs)
        f.state.set(newLeg)
        val relaunched = f.advancer.onWatcherTick(
            newLegStartedAtMs + 2_000L,
            newLeg,
            arrivalSnapshot(newLegStartedAtMs + 1_000L),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
        )

        assertEquals("a new leg key launches again instead of staying exhausted", RouteLegAdvancer.Action.HOLD, relaunched)
        assertEquals(4, f.starter.requests.size)
        val inBackoff = f.advancer.onWatcherTick(
            newLegStartedAtMs + 3_000L,
            newLeg,
            arrivalSnapshot(newLegStartedAtMs + 1_000L),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
        )
        assertEquals("the new key counts its attempts from zero: backoff, not exhaustion", RouteLegAdvancer.Action.HOLD, inBackoff)
        assertEquals(4, f.starter.requests.size)
    }

    // Two failures, then the third attempt succeeds: the success clears the attempt memory, so
    // presenting the same leg key again launches (and only then counts up from one) instead of
    // reading the pre-success attempts as exhausted.
    @Test fun `attempt count resets after a successful launch`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        assertEquals(RouteLegAdvancer.Action.HOLD, tick(f, route, T0 + 2_000L))
        assertEquals(RouteLegAdvancer.Action.HOLD, tick(f, route, T0 + 2_000L + BACKOFF_MS))

        f.starter.outcome = RouteLaunchOutcome.Started("google_maps", "Stop two")
        val advancedAtMs = T0 + 2_000L + 2 * BACKOFF_MS
        assertEquals(RouteLegAdvancer.Action.ADVANCED, tick(f, route, advancedAtMs))
        assertEquals(3, f.starter.requests.size)

        f.starter.outcome = RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
        f.state.set(route)
        assertEquals(
            "the successful launch cleared the attempts: the same key launches again",
            RouteLegAdvancer.Action.HOLD,
            tick(f, route, advancedAtMs + BACKOFF_MS),
        )
        assertEquals(4, f.starter.requests.size)
        assertEquals(
            RouteLegAdvancer.Action.HOLD,
            tick(f, route, advancedAtMs + 2 * BACKOFF_MS),
        )
        assertEquals("counting restarted at one: a second failure still launches next time", 5, f.starter.requests.size)
        assertEquals(listOf("arrived at Stop one, guiding to Stop two"), f.events.map { it.text })
    }

    // The other half of the leg key: same launch stamp, but the next stop's routing text
    // changed (an intervening plan edit). The exhausted leg must not carry over to the new
    // next stop: it launches fresh and its next tick is a backoff HOLD, not exhaustion.
    @Test fun `attempt count resets when the next routing text changes at the same stamp`() = runTest {
        val f = Fixture()
        val route = legsRoute()
        f.state.set(route)
        tick(f, route, T0 + 2_000L)
        tick(f, route, T0 + 2_000L + BACKOFF_MS)
        tick(f, route, T0 + 2_000L + 2 * BACKOFF_MS)
        assertEquals(RouteLegAdvancer.Action.NONE, tick(f, route, T0 + 2_000L + 2 * BACKOFF_MS + 1_000L))
        assertEquals(3, f.starter.requests.size)

        val fuelStop = NavigationStateStore.RouteTarget(
            "Fuel stop", "Fuel street", 52.3, 5.3, AddressPrecision.HOUSE,
        )
        val newNext = route.copy(remainingStops = listOf(fuelStop, finalStop))
        f.state.set(newNext)

        assertEquals(
            "a new next routing text is a new leg key: launch again",
            RouteLegAdvancer.Action.HOLD,
            tick(f, newNext, T0 + 40_000L),
        )
        assertEquals(4, f.starter.requests.size)
        assertEquals(
            RouteDestination.Coordinates(52.3, 5.3, "Fuel stop"),
            f.starter.requests.last().destination,
        )
        assertEquals(
            "the new key counts from zero: backoff HOLD, not exhaustion",
            RouteLegAdvancer.Action.HOLD,
            tick(f, newNext, T0 + 41_000L),
        )
        assertEquals(4, f.starter.requests.size)
    }
}
