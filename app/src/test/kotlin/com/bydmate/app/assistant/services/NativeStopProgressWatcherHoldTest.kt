package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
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
 * Watcher arrival-gate suppression for `native` plans, split out of
 * [RoutePlanWatcherConfirmLockTest] (detekt LargeClass). Pins the two suppression terms of
 * `RouteStatusService.gateHold` independently: pending intermediate stops with no latched
 * arrival hold (car known far, so no pop), and the removal gate firing while the arrival
 * hold is still latched. Also pins the exposed/unexposed hold across non-arrival ticks (a
 * proximity pop's unexposed latch survives until a late arrival exposes it, and a
 * non-arrival tick then clears it so the next final arrival ends `arrived`) and the
 * destination-radius gate's precedence over a latched hold at known coordinates.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NativeStopProgressWatcherHoldTest {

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

    private fun planRoute(
        current: NavigationStateStore.RouteTarget = stopOne,
        remaining: List<NavigationStateStore.RouteTarget> = listOf(stopTwo, finalStop),
        startedAtMs: Long = NOW - 5_000L,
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
        strategy = GoogleMultistopMode.NATIVE,
    )

    private fun service(
        state: NavigationStateStore,
        scope: CoroutineScope,
        events: MutableList<ConversationEvent>,
        now: () -> Long,
        location: CurrentLocationSource? = null,
    ): RouteStatusService {
        val assessor = mockk<RangeAssessor>()
        coEvery { assessor.forDistance(any()) } returns null
        return RouteStatusService(
            state,
            assessor,
            NavigationEventSink { event -> events += event },
            scope,
            location,
        ).apply {
            nowMs = now
            carParkedProbe = { null }
            carMovingProbe = { false }
        }
    }

    /** Seeds the arrival maneuver stamped [atMs], as the navigator would re-read each second. */
    private fun arrivalSignalAt(atMs: Long) {
        NavGuidanceHub.updateGoogle(
            NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_ARRIVE, etaSeconds = 900),
            nowMs = atMs,
        )
    }

    /** Seeds a non-arrival maneuver stamped [atMs], as the navigator would re-read each second. */
    private fun leftSignalAt(atMs: Long) {
        NavGuidanceHub.updateGoogle(
            NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_LEFT, etaSeconds = 900),
            nowMs = atMs,
        )
    }

    private fun tick() = RouteStatusService.WATCH_INTERVAL_MS + 1

    // The deciding-term case for `hasPendingNativeIntermediates`: the car is known far from
    // the precise current stop, so the arrival maneuver pops nothing and no hold latches —
    // only the pending intermediate itself suppresses the arrival end gate this tick.
    @Test fun `native arrival with intermediates pending and no pop does not end the route`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val location = object : CurrentLocationSource {
                override fun current(): RouteAnchor? = RouteAnchor(53.0, 5.1) // ~100 km from stop one
            }
            val state = NavigationStateStore()
            state.set(planRoute().copy(destinationLat = null, destinationLon = null))
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now }, location = location)

            arrivalSignalAt(NOW)
            advanceTimeBy(tick())

            assertEquals("known far: nothing pops", stopOne, state.current()?.currentTarget)
            assertEquals(listOf(stopTwo, finalStop), state.current()?.remainingStops)
            assertTrue("pending intermediates alone suppress the arrival gate: $events", events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // The arrival hold suppresses only the arrival-maneuver gate: with the hold still
    // latched (ARRIVE unrefreshed but fresh, inside the 30 s release window) the removal
    // gate still ends the plan as cancelled once its grace expires.
    @Test fun `native removal ends cancelled while the arrival hold is still latched`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            val state = NavigationStateStore()
            state.set(
                planRoute(remaining = listOf(finalUnknown))
                    .copy(destinationLat = null, destinationLon = null),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now })

            arrivalSignalAt(NOW)
            advanceTimeBy(tick())
            assertEquals("the arrival flushed the last intermediate", finalUnknown, state.current()?.currentTarget)
            assertTrue(events.isEmpty())

            // Removal is stamped without touching the guiding snapshot: ARRIVE stays latched.
            NavGuidanceHub.noteNotificationRemoved(NavGuidanceHub.GuidanceFamily.GOOGLE, NOW + 1_000L)
            now = NOW + 1_000L + 9_999L
            advanceTimeBy(tick())
            assertNotNull("inside the removal grace, and the hold suppresses arrival: stands", state.current())
            assertTrue(events.isEmpty())

            now = NOW + 1_000L + 10_000L
            advanceTimeBy(tick())
            assertNull("past the grace the removal gate ends the route despite the latched hold", state.current())
            assertEquals(listOf("route to Home street ended: cancelled"), events.map { it.text })
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Integrated-review regression: the last intermediate is proximity-popped before any
    // arrival maneuver, a non-arrival tick follows, and the popped stop's late arrival
    // must still hold the gate; only after a non-arrival tick clears the exposed hold
    // does the next final arrival end the route as arrived.
    @Test fun `native proximity pop then late arrival holds until cleared and the next final arrival ends arrived`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            var fix: RouteAnchor? = RouteAnchor(52.1020, 5.1) // ~220 m from stop one: far arm
            val location = object : CurrentLocationSource {
                override fun current(): RouteAnchor? = fix
            }
            val state = NavigationStateStore()
            state.set(
                planRoute(remaining = listOf(finalUnknown))
                    .copy(destinationLat = null, destinationLon = null),
            )
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now }, location = location)

            advanceTimeBy(tick())
            assertEquals(stopOne, state.current()?.currentTarget)

            fix = RouteAnchor(52.1000, 5.1)
            advanceTimeBy(tick())
            assertEquals("proximity popped the last intermediate", finalUnknown, state.current()?.currentTarget)
            assertTrue(events.isEmpty())

            fix = null
            now = NOW + 1_000L
            leftSignalAt(now)
            advanceTimeBy(tick())
            assertEquals(finalUnknown, state.current()?.currentTarget)
            assertTrue("the non-arrival tick keeps the unexposed latch: $events", events.isEmpty())

            now = NOW + 2_000L
            arrivalSignalAt(now)
            advanceTimeBy(tick())
            assertEquals(finalUnknown, state.current()?.currentTarget)
            assertTrue("the late arrival at the popped stop is held, not an early arrived: $events", events.isEmpty())

            now = NOW + 3_000L
            leftSignalAt(now)
            advanceTimeBy(tick())
            assertNotNull("clearing the exposed hold ends nothing by itself", state.current())
            assertTrue(events.isEmpty())

            now = NOW + 4_000L
            arrivalSignalAt(now)
            advanceTimeBy(tick())
            assertNull("the next final arrival ends the route as arrived", state.current())
            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Proximity pop followed directly by the final arrival at known destination
    // coordinates: the arrival hold latches, but the destination-radius gate (checked
    // first) still ends the route as arrived.
    @Test fun `native proximity pop then final arrival ends by the radius gate at known coordinates`() = runTest {
        NavGuidanceHub.reset()
        try {
            var now = NOW
            var fix: RouteAnchor? = RouteAnchor(52.1020, 5.1) // ~220 m from stop one: far arm
            val location = object : CurrentLocationSource {
                override fun current(): RouteAnchor? = fix
            }
            val state = NavigationStateStore()
            state.set(planRoute(remaining = listOf(finalStop)))
            val events = mutableListOf<ConversationEvent>()
            service(state, backgroundScope, events, now = { now }, location = location)

            advanceTimeBy(tick())
            assertEquals(stopOne, state.current()?.currentTarget)

            fix = RouteAnchor(52.1000, 5.1)
            advanceTimeBy(tick())
            assertEquals("proximity popped the last intermediate", finalStop, state.current()?.currentTarget)
            assertTrue(events.isEmpty())

            fix = RouteAnchor(52.0, 5.0)
            now = NOW + 1_000L
            arrivalSignalAt(now)
            advanceTimeBy(tick())
            assertNull("at the known destination the radius gate ends arrived despite the latched hold", state.current())
            assertEquals(listOf("route to Home street ended: arrived"), events.map { it.text })
        } finally {
            NavGuidanceHub.reset()
        }
    }
}
