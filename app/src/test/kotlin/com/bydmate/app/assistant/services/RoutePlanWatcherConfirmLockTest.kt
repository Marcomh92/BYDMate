package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Split out of [RoutePlanWatcherTest] (detekt LargeClass): the restore/preview confirmation
 * windows (including notification-only route-facts evidence), the HOLD end-gate suppression,
 * and the plan-lock re-read guards. Leg advance, parked and 80 m gates stay in
 * [RoutePlanWatcherTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoutePlanWatcherConfirmLockTest {

    private companion object {
        const val NOW = 1_700_000_000_000L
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
    private val finalUnknown = NavigationStateStore.RouteTarget(
        "Home street", "Home street 1", null, null, AddressPrecision.UNKNOWN,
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

    @Suppress("LongParameterList") // route builder: one knob per plan field the cases vary
    private fun planRoute(
        current: NavigationStateStore.RouteTarget = stopOne,
        remaining: List<NavigationStateStore.RouteTarget> = listOf(stopTwo, finalStop),
        startedAtMs: Long = NOW - 5_000L,
        strategy: GoogleMultistopMode = GoogleMultistopMode.LEGS,
        previewDeadlineMs: Long? = null,
        restoredAtMs: Long? = null,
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
        strategy = strategy,
        previewDeadlineMs = previewDeadlineMs,
        restoredAtMs = restoredAtMs,
    )

    @Suppress("LongParameterList") // test factory: one knob per watcher scenario dimension
    private fun service(
        state: NavigationStateStore,
        scope: CoroutineScope,
        events: MutableList<ConversationEvent>,
        now: () -> Long,
        location: CurrentLocationSource? = null,
        advancer: RouteLegAdvancer? = null,
        parkedProbe: () -> Boolean? = { null },
    ): RouteStatusService {
        val assessor = mockk<RangeAssessor>()
        coEvery { assessor.forDistance(any()) } returns null
        return RouteStatusService(
            state,
            assessor,
            NavigationEventSink { event -> events += event },
            scope,
            location,
            advancer,
        ).apply {
            nowMs = now
            carParkedProbe = parkedProbe
            carMovingProbe = { false }
        }
    }

    /** Seeds the arrival maneuver the advancer reads as its leg signal, stamped [atMs]. */
    private fun arrivalSignalAt(atMs: Long) {
        NavGuidanceHub.updateGoogle(
            NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_ARRIVE, etaSeconds = 900),
            nowMs = atMs,
        )
    }

    /** Seeds notification-only route facts (no active guidance) stamped [updatedAtMs]. */
    private fun notificationOnlyFacts(updatedAtMs: Long) {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Home street",
                remainingDistanceMeters = 5_000,
                remainingTimeSec = 600,
                updatedAtMs = updatedAtMs,
            ),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = updatedAtMs,
        )
    }

    /** Seeds the hub removal stamps the advancer reads: guidance seen at [seenMs], removed at [removedMs]. */
    private fun seedGuidanceRemoved(seenMs: Long, removedMs: Long) {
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

    private fun tick() = RouteStatusService.WATCH_INTERVAL_MS + 1

    @Test fun `restored plan without confirmation is cleared silently at the deadline`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(
                    current = finalStop,
                    remaining = emptyList(),
                    startedAtMs = NOW - 60_000L,
                    restoredAtMs = NOW,
                ),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })

            advanceTimeBy(tick())
            assertNotNull(state.current())

            now = NOW + 179_000L
            advanceTimeBy(tick())
            assertNotNull("still inside the confirm window", state.current())

            now = NOW + 180_000L
            advanceTimeBy(tick())
            assertNull("unconfirmed restored plan is dropped", state.current())
            assertTrue("the drop is silent: $events", events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `restored plan confirmed by same-family guidance clears the marker and is kept`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(
                    current = finalStop,
                    remaining = emptyList(),
                    startedAtMs = NOW - 60_000L,
                    restoredAtMs = NOW,
                ),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })
            NavGuidanceHub.updateGoogle(
                NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 300),
                nowMs = NOW + 1_000L,
            )

            now = NOW + 1_000L
            advanceTimeBy(tick())
            assertNull("the restored marker clears once confirmed", state.current()?.restoredAtMs)

            now = NOW + 200_000L
            advanceTimeBy(tick())
            assertNotNull("a confirmed plan behaves as an ordinary tracked route", state.current())
            assertTrue(events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `preview plan without guidance is dropped at its deadline silently`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(
                    startedAtMs = NOW - 1_000L,
                    strategy = GoogleMultistopMode.NATIVE,
                    previewDeadlineMs = NOW + 120_000L,
                ),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })

            advanceTimeBy(tick())
            assertNotNull(state.current())

            now = NOW + 120_000L
            advanceTimeBy(tick())
            assertNull("preview plan expired without guidance", state.current())
            assertTrue(events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `preview plan confirmed by guidance clears its deadline and is kept`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(
                    startedAtMs = NOW - 1_000L,
                    strategy = GoogleMultistopMode.NATIVE,
                    previewDeadlineMs = NOW + 120_000L,
                ),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })
            NavGuidanceHub.updateGoogle(
                NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 300),
                nowMs = NOW + 5_000L,
            )

            now = NOW + 5_000L
            advanceTimeBy(tick())
            assertNull(state.current()?.previewDeadlineMs)

            now = NOW + 130_000L
            advanceTimeBy(tick())
            assertNotNull("past the old deadline a confirmed plan stays", state.current())
            assertTrue(events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // HOLD tick: the arrival maneuver is present but the car is known far from the current
    // stop, so the advancer holds; the watcher must suppress its arrival end gate that tick.
    @Test fun `hold tick suppresses the arrival end gate and keeps the plan`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            val route = planRoute()
            state.set(route)
            val starter = FakeStarter()
            val events = mutableListOf<ConversationEvent>()
            val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { event -> events += event }).apply {
                currentLocation = { RouteAnchor(53.0, 5.1) } // ~100 km from the stop
            }
            service(state, backgroundScope, events, now = { NOW }, advancer = advancer)
            arrivalSignalAt(NOW - 1_000L)

            advanceTimeBy(tick())
            advanceTimeBy(tick())

            assertTrue("a HOLD tick emits no route-ended event: $events", events.isEmpty())
            assertEquals("the plan stays intact on HOLD", route, state.current())
            assertTrue("no next leg launches while the car is known far", starter.requests.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Notification-only confirmation of a restored plan: route facts without active guidance
    // count as same-family evidence since the restore stamp.
    @Test fun `restored plan confirmed by notification-only route facts is kept`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(
                    current = finalStop,
                    remaining = emptyList(),
                    startedAtMs = NOW - 60_000L,
                    restoredAtMs = NOW,
                ),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })
            notificationOnlyFacts(updatedAtMs = NOW + 1_000L)
            assertTrue(
                "premise: notification-only facts leave the hub inactive",
                !NavGuidanceHub.snapshot(NOW + 1_000L).active,
            )
            now = NOW + 1_000L

            advanceTimeBy(tick())
            assertNull("notification-only facts confirm the restore", state.current()?.restoredAtMs)

            now = NOW + 200_000L
            advanceTimeBy(tick())
            assertNotNull("a confirmed plan behaves as an ordinary tracked route", state.current())
            assertTrue(events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Notification-only confirmation of a native preview plan, same evidence rule.
    @Test fun `preview plan confirmed by notification-only route facts is kept`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(
                    startedAtMs = NOW - 1_000L,
                    strategy = GoogleMultistopMode.NATIVE,
                    previewDeadlineMs = NOW + 120_000L,
                ),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })
            notificationOnlyFacts(updatedAtMs = NOW + 5_000L)
            now = NOW + 5_000L

            advanceTimeBy(tick())
            assertNull("notification-only facts confirm the preview", state.current()?.previewDeadlineMs)

            now = NOW + 130_000L
            advanceTimeBy(tick())
            assertNotNull("past the old deadline a confirmed plan stays", state.current())
            assertTrue(events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Facts stamped before the restore do not confirm it: the plan still drops at 180 s.
    @Test fun `restored plan with facts stamped before the restore is dropped at the deadline`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(
                    current = finalStop,
                    remaining = emptyList(),
                    startedAtMs = NOW - 60_000L,
                    restoredAtMs = NOW,
                ),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })
            notificationOnlyFacts(updatedAtMs = NOW - 1_000L)

            now = NOW + 180_000L
            advanceTimeBy(tick())

            assertNull("facts older than the restore stamp never confirm it", state.current())
            assertTrue(events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // A tick that waited for the plan lock re-reads the tracked plan under the lock: when a
    // concurrent add_stop changed it meanwhile, the tick aborts instead of expiring/clearing
    // the new plan on the stale snapshot.
    @Test fun `tick waiting on the plan lock aborts on a concurrent plan change`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            val route = planRoute(
                current = finalStop,
                remaining = emptyList(),
                startedAtMs = NOW - 60_000L,
                restoredAtMs = NOW,
            )
            state.set(route)
            val events = mutableListOf<ConversationEvent>()
            val advancer = RouteLegAdvancer(
                state,
                FakeStarter(),
                NavigationEventSink { event -> events += event },
            )
            service(state, backgroundScope, events, now = { now }, advancer = advancer)

            val gate = CompletableDeferred<Unit>()
            val holder = async { advancer.planLock.mutex.withLock { gate.await() } }
            runCurrent() // the holder now owns the shared plan lock

            now = NOW + 200_000L // past the restore expiry: the stale snapshot would be cleared
            advanceTimeBy(tick()) // the watcher tick blocks on the plan lock in confirmation
            runCurrent()
            assertTrue("the tick is waiting on the held plan lock", advancer.planLock.mutex.isLocked)

            // Models add_stop's commit (a real add_stop writes under this same lock before
            // releasing it) landing while the tick waits.
            val appended = route.copy(waypoints = listOf("Fuel street"))
            state.set(appended)
            gate.complete(Unit)
            runCurrent() // the tick acquires the lock, re-reads, and must abort

            assertEquals("the concurrent plan is not cleared by the stale tick", appended, state.current())
            assertTrue(events.isEmpty())
            holder.await()

            // The watcher is still alive: the next tick reads the appended plan as current
            // and expires it (same restore stamp, still unconfirmed) instead of having
            // cleared it from the stale snapshot above.
            advanceTimeBy(tick())
            assertNull("the following tick expires the appended restored plan", state.current())
            assertTrue(events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // The END_PLAN re-check: the advancer decides END_PLAN from its snapshot, but an
    // add_stop appended a stop after that snapshot was read (modelled here by the location
    // seam mutating the store during the advancer's proximity check, before the watcher
    // re-acquires the lock to end the plan). The re-read under the lock must spare the
    // appended plan: no clear, no cancelled event.
    @Test fun `end plan re-read does not clear a plan appended during the tick`() = runTest {
        val seenMs = NOW
        val removedMs = NOW + 5_000L
        seedGuidanceRemoved(seenMs, removedMs)
        try {
            var now = removedMs + 10_000L
            val state = NavigationStateStore()
            val route = planRoute(startedAtMs = NOW - 10_000L)
            state.set(route)
            val fuelStop = NavigationStateStore.RouteTarget(
                "Fuel stop", "Fuel street", 52.3, 5.3, AddressPrecision.HOUSE,
            )
            val appended = route.copy(remainingStops = listOf(stopTwo, fuelStop, finalStop))
            val starter = FakeStarter()
            val events = mutableListOf<ConversationEvent>()
            val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { event -> events += event }).apply {
                currentLocation = {
                    state.set(appended) // the concurrent add_stop commit, mid-tick
                    RouteAnchor(53.0, 5.1) // ~100 km from the stop: removal-far END_PLAN
                }
            }
            service(state, backgroundScope, events, now = { now }, advancer = advancer)

            advanceTimeBy(tick())

            assertEquals("the appended plan survives the stale END_PLAN decision", appended, state.current())
            assertTrue("no cancelled event for the appended plan: $events", events.isEmpty())
            assertTrue(starter.requests.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Contiguous ARRIVE at an unknown-coordinates final: the pop tick holds the gate, a tick
    // exactly 30 s after the latch still holds, and past 30 s the refreshed arrival ends arrived.
    @Test fun `native contiguous arrival holds at thirty seconds and ends arrived past it`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(strategy = GoogleMultistopMode.NATIVE, remaining = listOf(finalUnknown))
                    .copy(destinationLat = null, destinationLon = null),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })

            arrivalSignalAt(NOW)
            advanceTimeBy(tick())
            assertEquals("the arrival flushed the last intermediate", finalUnknown, state.current()?.currentTarget)
            assertTrue("the pop tick must not end the route: $events", events.isEmpty())

            now = NOW + 30_000L
            arrivalSignalAt(now)
            advanceTimeBy(tick())
            assertNotNull("exactly 30 s after the latch the hold still suppresses the gate", state.current())
            assertTrue(events.isEmpty())

            now = NOW + 30_001L
            arrivalSignalAt(now)
            advanceTimeBy(tick())
            assertNull("past 30 s the final arrival ends the route", state.current())
            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // While intermediates remain, an arrival neither pops the next stop nor ends the route,
    // however long the arrival maneuver has been refreshed.
    @Test fun `native arrival with intermediates left neither pops twice nor ends the route`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(planRoute(strategy = GoogleMultistopMode.NATIVE))
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })

            arrivalSignalAt(NOW)
            advanceTimeBy(tick())
            assertEquals(stopTwo, state.current()?.currentTarget)
            assertTrue(events.isEmpty())

            now = NOW + 60_000L
            arrivalSignalAt(now)
            advanceTimeBy(tick())
            assertEquals("no second pop while the arrival persists", stopTwo, state.current()?.currentTarget)
            assertEquals(listOf(finalStop), state.current()?.remainingStops)
            assertTrue("intermediates remain: the arrival gate stays suppressed: $events", events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Arrival clearing releases the hold at once: the next (final) arrival ends arrived
    // instead of being held by the stale latch.
    @Test fun `native arrival clearing releases the hold and the next final arrival ends arrived`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(strategy = GoogleMultistopMode.NATIVE, remaining = listOf(finalUnknown))
                    .copy(destinationLat = null, destinationLon = null),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })

            arrivalSignalAt(NOW)
            advanceTimeBy(tick())
            assertEquals(finalUnknown, state.current()?.currentTarget)
            assertTrue(events.isEmpty())

            now = NOW + 1_000L
            NavGuidanceHub.updateGoogle(
                NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 900),
                nowMs = now,
            )
            advanceTimeBy(tick())
            assertNotNull("clearing the arrival pops and ends nothing", state.current())
            assertTrue(events.isEmpty())

            now = NOW + 2_000L
            arrivalSignalAt(now)
            advanceTimeBy(tick())
            assertNull("the fresh final arrival ends the route", state.current())
            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Known destination coordinates: the destination-radius gate ends arrived even while
    // the arrival hold is latched (the hold suppresses only the arrival-maneuver gate).
    @Test fun `native known destination ends by the radius gate while the hold is latched`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            var fix: RouteAnchor? = null
            val location = object : CurrentLocationSource {
                override fun current(): RouteAnchor? = fix
            }
            val state = NavigationStateStore()
            state.set(planRoute(strategy = GoogleMultistopMode.NATIVE, remaining = listOf(finalStop)))
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now }, location = location)

            arrivalSignalAt(NOW)
            advanceTimeBy(tick())
            assertEquals(finalStop, state.current()?.currentTarget)
            assertTrue("no fix at the destination yet: the held arrival ends nothing: $events", events.isEmpty())

            fix = RouteAnchor(52.0, 5.0)
            now = NOW + 1_000L
            arrivalSignalAt(now)
            advanceTimeBy(tick())
            assertNull("within 80 m of the known destination the radius gate ends arrived", state.current())
            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Cancel path: arrival false clears the hold, and the removal gate then ends the plan
    // as cancelled at its grace boundary (9 999 ms stands, 10 000 ms ends).
    @Test fun `native guidance removal after arrival clearing still ends cancelled after grace`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(strategy = GoogleMultistopMode.NATIVE, remaining = listOf(finalUnknown))
                    .copy(destinationLat = null, destinationLon = null),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })

            arrivalSignalAt(NOW)
            advanceTimeBy(tick())
            assertEquals(finalUnknown, state.current()?.currentTarget)
            assertTrue(events.isEmpty())

            seedGuidanceRemoved(seenMs = NOW, removedMs = NOW + 1_000L)
            now = NOW + 1_000L + 9_999L
            advanceTimeBy(tick())
            assertNotNull("inside the removal grace the plan stands", state.current())
            assertTrue(events.isEmpty())

            now = NOW + 1_000L + 10_000L
            advanceTimeBy(tick())
            assertNull("past the grace the removal ends the route", state.current())
            assertEquals(listOf("route to Home street ended: cancelled"), events.map { it.text })
        } finally {
            NavGuidanceHub.reset()
        }
    }
}
