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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D2.3/D2.4/D4.1 watcher interactions of [RouteStatusService] with a `legs` plan: leg advance
 * through the real [RouteLegAdvancer], the continuation checks that must not emit a spurious
 * route-ended event, the parked gate counting since the current leg, the 80 m gate applying
 * to the final destination only, and the restore/preview confirmation windows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoutePlanWatcherTest {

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

    private fun nearFacts(updatedAtMs: Long) {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Stop one",
                remainingDistanceMeters = 200,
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

    @Test fun `leg advance tick emits only the arrived event and no spurious route end`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(planRoute())
            val starter = FakeStarter()
            starter.onLaunch = {
                state.set(
                    planRoute().copy(
                        destination = "Stop two street",
                        currentTarget = null,
                        startedAtMs = NOW,
                    ),
                )
            }
            val events = mutableListOf<ConversationEvent>()
            val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { event -> events += event })
            service(state, backgroundScope, events, now = { NOW }, advancer = advancer)
            nearFacts(updatedAtMs = NOW - 1_000L)

            advanceTimeBy(tick())
            // The advanced plan is a continuation (isLegAdvance), and the ADVANCED tick returns
            // before the navdata lane, so no routeEnded/cancelled may appear on either tick.
            advanceTimeBy(tick())

            assertEquals(listOf("arrived at Stop one, guiding to Stop two"), events.map { it.text })
            assertEquals(stopTwo, state.current()?.currentTarget)
            assertEquals(1, starter.requests.size)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // D2.3: guidance removed far from the current stop is a driver cancellation. The
    // advancer's END_PLAN must end the tracked plan through the watcher's route-ended
    // event (cancelled, not arrived), clear the plan, and launch nothing.
    @Test fun `guidance removed far from the stop ends the plan as cancelled through the watcher`() = runTest {
        val seenMs = NOW
        val removedMs = NOW + 5_000L
        seedGuidanceRemoved(seenMs, removedMs)
        try {
            var now = removedMs + 10_000L
            val state = NavigationStateStore()
            state.set(planRoute(startedAtMs = NOW - 10_000L))
            val starter = FakeStarter()
            val events = mutableListOf<ConversationEvent>()
            val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { event -> events += event }).apply {
                currentLocation = { RouteAnchor(53.0, 5.1) } // ~100 km from the stop
            }
            service(state, backgroundScope, events, now = { now }, advancer = advancer)

            advanceTimeBy(tick())

            assertEquals(listOf("route to Home street ended: cancelled"), events.map { it.text })
            assertNull("END_PLAN clears the tracked plan", state.current())
            assertTrue("no next leg is launched on a cancellation", starter.requests.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `advance to an anchored text stop is a continuation with no route-ended event`() = runTest {
        NavGuidanceHub.reset()
        try {
            val textStop = NavigationStateStore.RouteTarget("Stop two", "Stop two street")
            val anchored = textStop.copy(lat = 52.2, lon = 5.2, precision = AddressPrecision.HOUSE)
            val state = NavigationStateStore()
            state.set(planRoute(remaining = listOf(textStop, finalStop)))
            val starter = FakeStarter()
            starter.onLaunch = {
                state.set(
                    planRoute(remaining = listOf(textStop, finalStop)).copy(
                        destination = "Stop two street",
                        currentTarget = anchored,
                        remainingStops = listOf(finalStop),
                        startedAtMs = NOW,
                    ),
                )
            }
            val events = mutableListOf<ConversationEvent>()
            val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { event -> events += event })
            service(state, backgroundScope, events, now = { NOW }, advancer = advancer)
            nearFacts(updatedAtMs = NOW - 1_000L)

            advanceTimeBy(tick())
            advanceTimeBy(tick())

            assertEquals(anchored, state.current()?.currentTarget)
            assertEquals(
                "an anchored text stop still matches by routing text + label (isLegAdvance)",
                listOf("arrived at Stop one, guiding to Stop two"),
                events.map { it.text },
            )
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // D3.5: through the watcher, an imprecise (AREA) anchored target stored by the launch is
    // rejected the same way: the planned text target stays current, with no coordinates.
    @Test fun `advance to an imprecisely anchored text stop keeps the planned target`() = runTest {
        NavGuidanceHub.reset()
        try {
            val textStop = NavigationStateStore.RouteTarget("Stop two", "Stop two street")
            val impreciseAnchored = textStop.copy(lat = 52.2, lon = 5.2, precision = AddressPrecision.AREA)
            val state = NavigationStateStore()
            state.set(planRoute(remaining = listOf(textStop, finalStop)))
            val starter = FakeStarter()
            starter.onLaunch = {
                state.set(
                    planRoute(remaining = listOf(textStop, finalStop)).copy(
                        destination = "Stop two street",
                        currentTarget = impreciseAnchored,
                        remainingStops = listOf(finalStop),
                        startedAtMs = NOW,
                    ),
                )
            }
            val events = mutableListOf<ConversationEvent>()
            val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { event -> events += event })
            service(state, backgroundScope, events, now = { NOW }, advancer = advancer)
            nearFacts(updatedAtMs = NOW - 1_000L)

            advanceTimeBy(tick())
            advanceTimeBy(tick())

            assertEquals("the planned text target wins over the AREA anchor", textStop, state.current()?.currentTarget)
            assertEquals(
                listOf("arrived at Stop one, guiding to Stop two"),
                events.map { it.text },
            )
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `in-flight stop relaunch intermediate route emits no spurious cancelled`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(planRoute(current = finalStop, remaining = emptyList()))
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { NOW })

            advanceTimeBy(tick())

            // The provider's fresh, unplanned route written inside the relaunch launch, before
            // RouteStarter commits the plan. Accepted trade-off: isInFlightStopRelaunch cannot
            // distinguish this intermediate from a genuinely new route started in the same
            // sub-second window, so either is treated as a continuation of the plan.
            state.set(
                planRoute(current = finalStop, remaining = emptyList()).copy(
                    destination = "Fuel stop street",
                    currentTarget = null,
                    waypoints = emptyList(),
                    startedAtMs = NOW,
                ),
            )
            advanceTimeBy(tick())

            assertTrue("no spurious route ended: cancelled: $events", events.isEmpty())
            assertEquals("Fuel stop street", state.current()?.destination)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `a genuinely new route replacing a plan-less route still ends it as cancelled`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            val legacy = planRoute(current = finalStop, remaining = emptyList()).copy(currentTarget = null)
            state.set(legacy)
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { NOW })

            advanceTimeBy(tick())
            state.set(planRoute().copy(destination = "Office park", startedAtMs = NOW))
            advanceTimeBy(tick())

            assertEquals(listOf("route to Home street ended: cancelled"), events.map { it.text })
            assertEquals("Office park", state.current()?.destination)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `parked gate counts driving since the current leg launched`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            var parked: Boolean? = false
            val state = NavigationStateStore()
            state.set(planRoute(startedAtMs = NOW - 10_000L))
            val starter = FakeStarter()
            starter.onLaunch = {
                state.set(
                    planRoute().copy(
                        destination = "Stop two street",
                        currentTarget = null,
                        startedAtMs = now,
                    ),
                )
            }
            val events = mutableListOf<ConversationEvent>()
            val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { event -> events += event })
            service(state, backgroundScope, events, now = { now }, advancer = advancer, parkedProbe = { parked })

            advanceTimeBy(tick()) // driving on leg 1

            parked = true
            now = NOW + 60_000L
            nearFacts(updatedAtMs = now)
            advanceTimeBy(tick()) // arrives at the stop: leg 2 launches, end gates skipped

            NavGuidanceHub.reset()
            now = NOW + 360_000L // five minutes parked, counted from before the stop
            advanceTimeBy(tick())
            now = NOW + 420_000L
            advanceTimeBy(tick())
            // Discriminating tick: without the per-leg parked reset, the gate would have
            // stamped parkedSince at the NOW+360 s tick and silently ended the plan here
            // (340 s >= PARKED_END_MS). With the reset, no driving was seen on leg 2 while
            // parked, so the gate stays closed however long the stop lasts.
            now = NOW + 700_000L
            advanceTimeBy(tick())

            assertEquals(stopTwo, state.current()?.currentTarget)
            assertEquals(
                "the stop must not end the plan through the parked gate",
                listOf("arrived at Stop one, guiding to Stop two"),
                events.map { it.text },
            )
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `parked gate ends the plan silently after driving on the current leg`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            var parked: Boolean? = false
            val state = NavigationStateStore()
            state.set(planRoute(startedAtMs = NOW - 10_000L))
            val starter = FakeStarter()
            starter.onLaunch = {
                state.set(
                    planRoute().copy(
                        destination = "Stop two street",
                        currentTarget = null,
                        startedAtMs = now,
                    ),
                )
            }
            val events = mutableListOf<ConversationEvent>()
            val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { event -> events += event })
            service(state, backgroundScope, events, now = { now }, advancer = advancer, parkedProbe = { parked })

            advanceTimeBy(tick()) // driving on leg 1

            parked = true
            now = NOW + 60_000L
            nearFacts(updatedAtMs = now)
            advanceTimeBy(tick()) // arrives at the stop: leg 2 launches, end gates skipped

            NavGuidanceHub.reset()
            now = NOW + 120_000L
            parked = false // driving on leg 2: the parked gate arms again for this leg
            advanceTimeBy(tick())
            now = NOW + 180_000L
            parked = true
            advanceTimeBy(tick()) // first parked tick on leg 2 stamps the parked window
            assertNotNull(state.current())

            now = NOW + 480_000L // PARKED_END_MS after the leg-2 parked window opened
            advanceTimeBy(tick())

            assertNull("parked 5 min after driving leg 2 ends the plan", state.current())
            assertEquals(
                "the parked end is silent: only the leg-advance event was emitted",
                listOf("arrived at Stop one, guiding to Stop two"),
                events.map { it.text },
            )
        } finally {
            NavGuidanceHub.reset()
        }
    }

    private fun locationAt(lat: Double, lon: Double) = object : CurrentLocationSource {
        override fun current() = RouteAnchor(lat, lon)
    }

    @Test fun `eighty metre gate does not fire while a legs stop is still pending`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(planRoute())
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { NOW }, location = locationAt(52.0, 5.0))

            advanceTimeBy(2 * tick())

            assertTrue("at the final destination but a stop is pending: $events", events.isEmpty())
            assertNotNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `eighty metre gate fires for a legs plan heading to the final destination`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(planRoute(current = finalStop, remaining = emptyList()))
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { NOW }, location = locationAt(52.0, 5.0))

            advanceTimeBy(tick())

            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
            assertNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test fun `eighty metre gate still fires for a native plan with stops pending`() = runTest {
        NavGuidanceHub.reset()
        try {
            val state = NavigationStateStore()
            state.set(planRoute(strategy = GoogleMultistopMode.NATIVE))
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { NOW }, location = locationAt(52.0, 5.0))

            advanceTimeBy(tick())

            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
            assertNull(state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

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
}
