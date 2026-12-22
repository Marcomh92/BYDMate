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
import com.bydmate.app.navdata.NavGuidanceHub
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-037: a native passed-stop pop racing a concurrent `add_stop`.
 *
 * The pop commits under the shared plan lock and re-bases the watcher's followed route to the
 * popped plan in the same lock section, so an `add_stop` append that lands on the popped plan
 * while the tick is still running (the tick then aborts on its re-read) reads as the same
 * continuing route on the next tick instead of emitting a spurious
 * `route to <destination> ended: cancelled`. Covered shapes: the same-stamp append (recognized
 * by `isStopAppend`) and the re-stamped reissue a native preview `add_stop` relaunch writes
 * (recognized by `isStopReissue` over the popped plan's pending-stop waypoints).
 *
 * The append is modelled faithfully on the production serialization: a waiter on the shared
 * [RoutePlanLock] that builds on whatever plan is current when it acquires the lock, exactly
 * like a real `add_stop`. It is registered from the location seam during the pop tick (while
 * the watcher holds the lock inside the pop), so it acquires the lock the moment the pop commit
 * unlocks and appends on the popped plan before the tick's later lock sections re-read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoutePlanWatcherNativePopAddStopTest {

    private companion object {
        const val NOW = 1_700_000_000_000L
    }

    private val stopOne = NavigationStateStore.RouteTarget(
        "Stop one", "Stop one street", 52.1000, 5.1, AddressPrecision.HOUSE,
    )
    private val stopTwo = NavigationStateStore.RouteTarget(
        "Stop two", "Stop two street", 52.2000, 5.2, AddressPrecision.HOUSE,
    )
    private val fuelStop = NavigationStateStore.RouteTarget(
        "Fuel stop", "Fuel street", 52.3000, 5.3, AddressPrecision.HOUSE,
    )
    private val finalStop = NavigationStateStore.RouteTarget(
        "Home street", "Home street 1", 52.0, 5.0, AddressPrecision.HOUSE,
    )

    private class FakeStarter : RouteLauncherPort {
        val requests = mutableListOf<RouteLaunchRequest>()

        override suspend fun resolveAddress(query: String): AddressResolveOutcome =
            AddressResolveOutcome.Unresolved

        override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome {
            requests += request
            return RouteLaunchOutcome.Started("google_maps", request.destination.label)
        }
    }

    private class MutableLocation(var fix: RouteAnchor?) : CurrentLocationSource {
        var onRead: (() -> Unit)? = null

        override fun current(): RouteAnchor? {
            onRead?.invoke()
            return fix
        }
    }

    private fun nativeRoute() = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = "Home street",
        waypoints = listOf("Stop one street", "Stop two street"),
        startedAtMs = NOW - 5_000L,
        destinationLat = 52.0,
        destinationLon = 5.0,
        routingQuery = "Home street 1",
        currentTarget = stopOne,
        remainingStops = listOf(stopTwo, finalStop),
        strategy = GoogleMultistopMode.NATIVE,
    )

    private fun service(
        state: NavigationStateStore,
        scope: CoroutineScope,
        events: MutableList<ConversationEvent>,
        location: CurrentLocationSource,
        advancer: RouteLegAdvancer,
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
            nowMs = { NOW }
            carParkedProbe = { null }
            carMovingProbe = { false }
        }
    }

    private fun tick() = RouteStatusService.WATCH_INTERVAL_MS + 1

    /** One watcher scenario: native plan set, service and advancer sharing the plan lock. */
    private inner class Fixture(private val testScope: TestScope) {
        val state = NavigationStateStore()
        val route = nativeRoute()
        val starter = FakeStarter()
        val events = mutableListOf<ConversationEvent>()
        val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { event -> events += event }).apply {
            currentLocation = { null } // hermetic: the advancer never reads a stale global fix
        }

        // About 220 m from stop one: outside the 80 m pop radius, arms the far reading.
        val location = MutableLocation(RouteAnchor(52.1020, 5.1))

        init {
            service(state, testScope.backgroundScope, events, location, advancer)
        }
        var appendQueued = false
            private set

        /** Phase 1: a far tick registers the pre-pop route as watched; nothing pops or emits. */
        fun registerFarTick() {
            state.set(route)
            testScope.advanceTimeBy(tick())
            assertEquals(route, state.current())
            assertTrue(events.isEmpty())
        }

        /**
         * Queue the `add_stop` on the shared plan lock from the pop tick's location read:
         * the watcher holds the lock inside the pop at that moment, so the append registers
         * as a waiter and runs the instant the pop commit unlocks — building on the popped
         * plan, before the tick's later lock sections re-read and abort. With
         * [restampMs] set, the append is written as a re-stamped reissue (the native preview
         * relaunch shape); otherwise it keeps the popped plan's stamp. [Dispatchers.Unconfined]
         * resumes the waiter inline at unlock, keeping the interleaving deterministic.
         */
        fun queueAddStopOnPop(restampMs: Long? = null) {
            val addStopScope = CoroutineScope(Dispatchers.Unconfined)
            location.fix = RouteAnchor(52.1000, 5.1)
            location.onRead = {
                if (!appendQueued) {
                    appendQueued = true
                    addStopScope.launch {
                        advancer.planLock.mutex.withLock {
                            val current = state.current()
                            if (current != null && current.remainingStops.isNotEmpty()) {
                                state.set(
                                    current.copy(
                                        startedAtMs = restampMs ?: current.startedAtMs,
                                        remainingStops = current.remainingStops.dropLast(1) +
                                            fuelStop + current.remainingStops.last(),
                                        waypoints = listOfNotNull(current.currentTarget?.routingText) +
                                            fuelStop.routingText,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

        /** Phase 3: the following tick must compare the appended plan against the popped one. */
        fun assertContinuationTickAppended() {
            assertTrue("the append waiter was queued during the pop tick", appendQueued)
            val appended = state.current()
            assertEquals("the append built on the popped plan", stopTwo, appended?.currentTarget)
            assertEquals(listOf(fuelStop, finalStop), appended?.remainingStops)
            assertTrue("the aborting pop tick emits nothing: $events", events.isEmpty())

            testScope.advanceTimeBy(tick())

            assertTrue("no spurious route ended cancelled after pop plus add_stop: $events", events.isEmpty())
            assertEquals(appended, state.current())
            assertTrue("a native plan never launches a leg through the advancer", starter.requests.isEmpty())
        }
    }

    // Same-stamp append on the popped plan: recognized as a continuation by isStopAppend.
    @Test fun `native pop followed by an add stop append in the same tick emits no spurious cancelled`() = runTest {
        NavGuidanceHub.reset()
        try {
            val f = Fixture(this)
            f.registerFarTick()

            f.queueAddStopOnPop()
            advanceTimeBy(tick()) // pop tick: pop commits, append lands, tick aborts on re-read

            f.assertContinuationTickAppended()
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // Re-stamped reissue on the popped plan (the native preview add_stop relaunch shape: new
    // launch stamp, waypoints = the pending stops after the pop): recognized as a continuation
    // by isStopReissue over the popped plan's waypoint prefix, still no spurious cancelled.
    @Test fun `native pop followed by a restamped add stop reissue in the same tick emits no spurious cancelled`() = runTest {
        NavGuidanceHub.reset()
        try {
            val f = Fixture(this)
            f.registerFarTick()

            f.queueAddStopOnPop(restampMs = NOW)
            advanceTimeBy(tick()) // pop tick: pop commits, reissue lands, tick aborts on re-read

            assertEquals("the reissue carries the new launch stamp", NOW, f.state.current()?.startedAtMs)
            assertEquals(
                listOf("Stop two street", "Fuel street"),
                f.state.current()?.waypoints,
            )
            f.assertContinuationTickAppended()
        } finally {
            NavGuidanceHub.reset()
        }
    }
}
