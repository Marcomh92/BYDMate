package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.RoutePlanPersistence
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Item-5 route stack through the real watcher: [RouteStatusService] driving
 * [RouteLegAdvancer] over [NavigationStateStore], the interleaving the per-class suites
 * (`RouteLegAdvancerLaunchCapTest`, `RouteLegAdvancerLaunchCommitTest`,
 * `RoutePlanWatcherNativePopAddStopTest`) cannot reach because they call one class at a time.
 * Five integrations: (1) a `legs` leg whose launches keep failing exhausts through the watcher
 * — HOLD ticks suppress the end gates, and the exhausted NONE tick ends the route as arrived
 * (the accepted residual documented on `RouteStatusService.isArrivalManeuverOf`) with no
 * fourth launch and no cancelled event; (2) a failed launch that clears the store mid-launch
 * has the pre-launch plan restored by `setIfNull` and retried after the backoff, still with
 * no event; (3) a successful coordinate-commit advance persists initial, observed and
 * advanced plans in order and the following tick reads the advanced plan as a continuation;
 * (4) a `legs` advance followed by a concurrent `add_stop` append on the advanced plan (the
 * plan-lock waiter shape of `RoutePlanWatcherNativePopAddStopTest`) before the next tick,
 * which must likewise read as a continuation with no spurious cancelled event; (5) the same
 * interleaving onto a re-anchored final stop followed by a concurrent `add_stop` relaunch,
 * where the relaunch keeps the re-anchored final target (same routing text and label, new
 * coordinates and precision) as its remaining queue.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RouteStackIntegrationTest {

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val BACKOFF_MS = 15_000L
    }

    private val stopOne = NavigationStateStore.RouteTarget(
        "Stop one", "Stop one street", 52.1, 5.1, AddressPrecision.HOUSE,
    )
    private val stopTwo = NavigationStateStore.RouteTarget(
        "Stop two", "Stop two street", 52.2, 5.2, AddressPrecision.HOUSE,
    )
    private val fuelStop = NavigationStateStore.RouteTarget(
        "Fuel stop", "Fuel street", 52.3, 5.3, AddressPrecision.HOUSE,
    )
    private val finalStop = NavigationStateStore.RouteTarget(
        "Home street", "Home street 1", 52.0, 5.0, AddressPrecision.HOUSE,
    )
    private val unanchoredFinalStop = NavigationStateStore.RouteTarget(
        label = "Home street",
        routingText = "Home street 1",
        precision = AddressPrecision.UNKNOWN,
    )
    private val reanchoredFinalStop = NavigationStateStore.RouteTarget(
        label = "Home street",
        routingText = "Home street 1",
        lat = 52.4,
        lon = 5.4,
        precision = AddressPrecision.HOUSE,
    )

    private class RecordingPersistence : RoutePlanPersistence {
        val saves = mutableListOf<NavigationStateStore.Route>()

        override fun restore(): NavigationStateStore.Route? = null

        override fun save(route: NavigationStateStore.Route) {
            saves += route
        }

        override fun clear() = Unit
    }

    private class FakeStarter : RouteLauncherPort {
        var onLaunch: (() -> Unit)? = null
        var outcome: RouteLaunchOutcome = RouteLaunchOutcome.Started("google_maps", "next")
        val requests = mutableListOf<RouteLaunchRequest>()

        override suspend fun resolveAddress(query: String): AddressResolveOutcome =
            AddressResolveOutcome.Unresolved

        override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome {
            requests += request
            onLaunch?.invoke()
            return outcome
        }
    }

    private fun legsRoute() = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = "Home street",
        waypoints = listOf("Stop one street", "Stop two street"),
        startedAtMs = NOW - 5_000L,
        destinationLat = 52.0,
        destinationLon = 5.0,
        routingQuery = "Home street 1",
        currentTarget = stopOne,
        remainingStops = listOf(stopTwo, finalStop),
        strategy = GoogleMultistopMode.LEGS,
    )

    private fun finalLegRoute() = NavigationStateStore.Route(
        providerId = GoogleMapsNavigationProvider.ID,
        destination = "Home street",
        waypoints = listOf(stopOne.routingText),
        startedAtMs = NOW - 5_000L,
        destinationLat = 52.0,
        destinationLon = 5.0,
        routingQuery = "Home street 1",
        currentTarget = stopOne,
        remainingStops = listOf(unanchoredFinalStop),
        strategy = GoogleMultistopMode.LEGS,
    )

    /** One watcher scenario: service and advancer sharing the store, the lock and the event sink. */
    private inner class Fixture(
        private val testScope: TestScope,
        initialRoute: NavigationStateStore.Route = legsRoute(),
    ) {
        var now = NOW
        val persistence = RecordingPersistence()
        val state = NavigationStateStore(persistence)
        val route = initialRoute
        val starter = FakeStarter()
        val events = mutableListOf<ConversationEvent>()
        val advancer = RouteLegAdvancer(state, starter, NavigationEventSink { events += it }).apply {
            currentLocation = { null } // hermetic: proximity stays UNKNOWN, never a stale global fix
        }

        init {
            val assessor = mockk<RangeAssessor>()
            coEvery { assessor.forDistance(any()) } returns null
            RouteStatusService(
                state,
                assessor,
                NavigationEventSink { event -> events += event },
                testScope.backgroundScope,
                null,
                advancer,
            ).apply {
                nowMs = { now }
                carParkedProbe = { null }
                carMovingProbe = { false }
            }
        }

        /** A signal-less tick registers the route as watched; nothing launches or emits. */
        fun registerTick() {
            state.set(route)
            testScope.advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
            assertEquals(route, state.current())
            assertTrue("no event on the registering tick: $events", events.isEmpty())
        }

        /** Refreshes the hub arrival maneuver at the current seam time, then runs one watcher tick. */
        fun arrivalTick() {
            NavGuidanceHub.updateGoogle(
                NavGuidance(maneuverGaode = NavManeuverCodes.GAODE_ARRIVE, etaSeconds = 900),
                nowMs = now - 1_000L,
            )
            testScope.advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
        }

        /** One plain watcher tick at the current seam time. */
        fun plainTick() {
            testScope.advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
        }

        var addStopQueued = false
            private set

        /**
         * Queue the concurrent `add_stop` append on the shared plan lock from the next-leg
         * launch seam, modelled on `RoutePlanWatcherNativePopAddStopTest.queueAddStopOnPop`:
         * the advancer holds the lock while the launch runs, so the waiter registers while
         * locked and acquires the lock the moment the advance commit unlocks — building the
         * LEGS append shape (`appendGoogleStop`: same stamp and current target, the new stop
         * inserted before the final destination, pending waypoints recomputed) on the
         * advanced plan, before the next watcher tick reads the store. [Dispatchers.Unconfined]
         * resumes the waiter inline at unlock, keeping the interleaving deterministic.
         */
        fun queueAddStopOnAdvance() {
            val addStopScope = CoroutineScope(Dispatchers.Unconfined)
            starter.onLaunch = {
                if (!addStopQueued) {
                    addStopQueued = true
                    addStopScope.launch {
                        advancer.planLock.mutex.withLock {
                            val current = state.current()
                            val target = current?.currentTarget
                            if (current != null && target != null && current.remainingStops.isNotEmpty()) {
                                val remaining = current.remainingStops.dropLast(1) + fuelStop +
                                    current.remainingStops.last()
                                state.set(
                                    current.copy(
                                        waypoints = listOf(target.routingText) +
                                            remaining.dropLast(1).map { it.routingText },
                                        remainingStops = remaining,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

        var addStopRelaunchQueued = false
            private set

        /**
         * Queue the concurrent `add_stop` relaunch on the shared plan lock from the next-leg
         * launch seam, mirroring `queueAddStopOnAdvance`: the launch first commits the observed
         * re-anchored final target for [RouteLegAdvancer] to adopt (same routing text and label
         * as the planned final stop, precise coordinates instead), and the waiter then acquires
         * the lock at the advancer's unlock and relaunches to [fuelStop] on the advanced plan,
         * keeping the advanced plan's final target (`remainingStops.lastOrNull()` or its current
         * target, the `finalTargetOf` shape) as the remaining queue with a fresh stamp.
         */
        fun queueRelaunchAddStopOnAdvance() {
            val relaunchScope = CoroutineScope(Dispatchers.Unconfined)
            starter.onLaunch = {
                if (!addStopRelaunchQueued) {
                    addStopRelaunchQueued = true
                    relaunchScope.launch {
                        advancer.planLock.mutex.withLock {
                            val current = state.current()
                            val finalTarget = current?.remainingStops?.lastOrNull() ?: current?.currentTarget
                            if (current != null && finalTarget != null && current.remainingStops.isEmpty()) {
                                state.set(
                                    current.copy(
                                        waypoints = listOf(fuelStop.routingText),
                                        startedAtMs = NOW + 3_000L,
                                        currentTarget = fuelStop,
                                        remainingStops = listOf(finalTarget),
                                    ),
                                )
                            }
                        }
                    }
                    state.set(
                        route.copy(
                            waypoints = emptyList(),
                            currentTarget = reanchoredFinalStop,
                            remainingStops = emptyList(),
                            startedAtMs = NOW + 2_000L,
                        ),
                    )
                }
            }
        }
    }

    // Three failed launches spaced by the backoff exhaust through the watcher: HOLD ticks keep
    // the plan and emit nothing, the exhausted tick returns NONE from the advancer so the
    // arrival end gate ends the route as arrived (never cancelled), and no fourth launch runs.
    @Test fun `watcher exhausts a failing leg after the cap and ends arrived without a cancelled event`() = runTest {
        NavGuidanceHub.reset()
        try {
            val f = Fixture(this)
            f.registerTick()
            f.starter.outcome = RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)

            f.arrivalTick()
            assertEquals(1, f.starter.requests.size)
            assertTrue("a HOLD tick emits nothing: ${f.events}", f.events.isEmpty())

            f.now += BACKOFF_MS + 1_000L
            f.arrivalTick()
            assertEquals(2, f.starter.requests.size)
            assertTrue("the second HOLD tick emits nothing: ${f.events}", f.events.isEmpty())

            f.now += BACKOFF_MS + 1_000L
            f.arrivalTick()
            assertEquals(3, f.starter.requests.size)
            assertEquals(f.route, f.state.current())

            // Inside the third attempt's backoff the leg is already exhausted: the advancer
            // returns NONE (never HOLD), so the watcher's arrival gate ends the route.
            f.now += 1_000L
            f.arrivalTick()
            assertEquals("no fourth launch after exhaustion", 3, f.starter.requests.size)
            assertEquals(
                listOf("route to Home street ended: arrived"),
                f.events.map { it.text },
            )
            assertNull("the exhausted route is cleared", f.state.current())

            f.now += BACKOFF_MS + 5_000L
            f.arrivalTick()
            assertEquals("an exhausted leg never launches again", 3, f.starter.requests.size)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // A next-leg launch that committed and then failed clears the store; the advancer restores
    // the pre-launch plan through setIfNull so the watcher HOLD tick keeps the leg, and the
    // retry after the backoff launches the same next stop again, still without any event.
    @Test fun `watcher keeps the plan restored after a launch cleared the store and retries after backoff`() = runTest {
        NavGuidanceHub.reset()
        try {
            val f = Fixture(this)
            f.registerTick()
            f.starter.outcome = RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
            f.starter.onLaunch = { f.state.clear() }

            f.arrivalTick()
            assertEquals(
                RouteDestination.Coordinates(52.2, 5.2, "Stop two"),
                f.starter.requests.single().destination,
            )
            assertEquals("the pre-launch plan is restored, not lost", f.route, f.state.current())
            assertTrue("a HOLD tick after the restore emits nothing: ${f.events}", f.events.isEmpty())

            f.now += BACKOFF_MS + 1_000L
            f.arrivalTick()
            assertEquals("the retry after the backoff launches the same next stop", 2, f.starter.requests.size)
            assertEquals(f.route, f.state.current())
            assertTrue("the retried HOLD tick still emits nothing: ${f.events}", f.events.isEmpty())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // A successful coordinate-commit advance through the watcher: the store persists the
    // initial plan, the launch's observed coordinate plan and the conditionally committed
    // advanced plan in that order, and the next tick treats the advanced plan as the same
    // route's next leg (no cancelled, no second launch off the stale arrival maneuver).
    @Test fun `watcher advance with a coordinate commit persists in order and continues without a cancelled event`() = runTest {
        NavGuidanceHub.reset()
        try {
            val f = Fixture(this)
            f.registerTick()
            val observed = f.route.copy(
                waypoints = emptyList(),
                currentTarget = NavigationStateStore.RouteTarget(
                    label = "Stop two",
                    routingText = formatCoordinates(52.2, 5.2),
                    lat = 52.2,
                    lon = 5.2,
                    precision = AddressPrecision.HOUSE,
                ),
                remainingStops = emptyList(),
                startedAtMs = NOW + 2_000L,
            )
            f.starter.onLaunch = { f.state.set(observed) }

            f.arrivalTick()
            assertEquals(
                RouteDestination.Coordinates(52.2, 5.2, "Stop two"),
                f.starter.requests.single().destination,
            )
            val advanced = f.state.current()
            assertEquals(stopTwo, advanced?.currentTarget)
            assertEquals(listOf(finalStop), advanced?.remainingStops)
            assertEquals("the validated observed launch stamp becomes the leg stamp", NOW + 2_000L, advanced?.startedAtMs)
            assertEquals(listOf(f.route, observed, advanced), f.persistence.saves)
            assertEquals(listOf("arrived at Stop one, guiding to Stop two"), f.events.map { it.text })

            f.plainTick()
            assertEquals("no spurious cancelled on the continuation tick", listOf("arrived at Stop one, guiding to Stop two"), f.events.map { it.text })
            assertEquals("the stale arrival maneuver predates the new leg: no relaunch", 1, f.starter.requests.size)
            assertEquals(advanced, f.state.current())
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // A LEGS advance with a concurrent add_stop append landing on the advanced plan between
    // the ADVANCED tick and the next tick: on ADVANCED the watcher re-bases its followed route
    // under the plan lock to the advanced (here appended) plan, so the next tick reads it as
    // the same continuing route — no spurious cancelled event, the plan stays active, and
    // nothing is relaunched.
    @Test fun `legs advance followed by a concurrent add stop append emits no spurious cancelled`() = runTest {
        NavGuidanceHub.reset()
        try {
            val f = Fixture(this)
            f.registerTick()
            f.queueAddStopOnAdvance()

            f.arrivalTick()
            assertEquals(1, f.starter.requests.size)
            assertTrue("the add-stop waiter was queued during the advance launch", f.addStopQueued)
            val appended = f.state.current()
            assertEquals(stopTwo, appended?.currentTarget)
            assertEquals(listOf(fuelStop, finalStop), appended?.remainingStops)
            assertEquals(listOf("Stop two street", "Fuel street"), appended?.waypoints)
            assertEquals("an append keeps the advanced leg stamp", NOW, appended?.startedAtMs)
            assertEquals(listOf("arrived at Stop one, guiding to Stop two"), f.events.map { it.text })

            f.plainTick()
            assertEquals(
                "no spurious cancelled after advance plus add_stop",
                listOf("arrived at Stop one, guiding to Stop two"),
                f.events.map { it.text },
            )
            assertEquals("the appended plan stays active", appended, f.state.current())
            assertEquals("the continuation tick launches nothing new", 1, f.starter.requests.size)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    // A LEGS advance onto the final destination whose launch re-geocodes that stop (the advancer
    // adopts the anchored target: same routing text and label, precise coordinates where the
    // planned stop had none), with a concurrent add_stop relaunch landing on the advanced plan
    // between the ADVANCED tick and the next tick: the relaunch keeps the re-anchored final
    // target as its remaining queue, and the next tick must still read the relaunched plan as
    // the same continuing route — the re-anchored target matches the planned final stop by
    // routing text and label, not by full equality — with no spurious cancelled event.
    @Test fun `legs advance onto a reanchored final followed by a concurrent add stop relaunch emits no spurious cancelled`() = runTest {
        NavGuidanceHub.reset()
        try {
            val f = Fixture(this, finalLegRoute())
            f.registerTick()
            f.queueRelaunchAddStopOnAdvance()

            f.arrivalTick()
            assertEquals(
                RouteDestination.Text("Home street 1", "Home street"),
                f.starter.requests.single().destination,
            )
            assertTrue("the relaunch waiter was queued during the advance launch", f.addStopRelaunchQueued)
            val relaunched = f.state.current()
            assertEquals(fuelStop, relaunched?.currentTarget)
            assertEquals(listOf(reanchoredFinalStop), relaunched?.remainingStops)
            assertEquals(listOf(fuelStop.routingText), relaunched?.waypoints)
            assertEquals("a relaunch carries its own stamp", NOW + 3_000L, relaunched?.startedAtMs)
            assertEquals(listOf("arrived at Stop one, guiding to Home street"), f.events.map { it.text })

            f.plainTick()
            assertEquals(
                "no spurious cancelled after advance plus add_stop relaunch",
                listOf("arrived at Stop one, guiding to Home street"),
                f.events.map { it.text },
            )
            assertEquals("the relaunched plan stays active", relaunched, f.state.current())
            assertEquals("the continuation tick launches nothing new", 1, f.starter.requests.size)
        } finally {
            NavGuidanceHub.reset()
        }
    }
}
