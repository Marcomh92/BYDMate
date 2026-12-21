package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Native stop progress: an intermediate stop is dropped on a far-to-near fix transition into
 * the 80 m radius or on the same-family arrival maneuver (unless the car is known far),
 * one stop per tick, never the final destination, never for a preview plan. Any pop latches
 * a hold that suppresses further arrival pops; the hold is exposed (and suppresses the
 * arrival end gate) only while the arrival maneuver is seen, and a non-arrival tick clears
 * only an exposed hold — an unexposed latch from a proximity pop survives non-arrival ticks
 * until the arrival appears. The launch stamp change resets the latch in either state, and
 * at an unknown-coordinates final destination an exposed hold releases once the refreshed
 * arrival has outlived the 30 s maneuver timeout since it latched (strictly).
 */
class NativeStopProgressTest {

    private companion object {
        const val STARTED_MS = 1_700_000_000_000L
    }

    private val stopOne = NavigationStateStore.RouteTarget(
        "Stop one", "Stop one street", 52.1000, 5.1, AddressPrecision.HOUSE,
    )
    private val stopTwo = NavigationStateStore.RouteTarget(
        "Stop two", "Stop two street", 52.1005, 5.1, AddressPrecision.HOUSE,
    )
    private val stopThree = NavigationStateStore.RouteTarget(
        "Stop three", "Stop three street", 52.3000, 5.1, AddressPrecision.HOUSE,
    )
    private val finalStop = NavigationStateStore.RouteTarget(
        "Home street", "Home street 1", 52.0, 5.0, AddressPrecision.HOUSE,
    )

    /** The route-shape knobs a test varies; grouped to keep the factory signature small. */
    private data class NativeRouteOptions(
        val previewDeadlineMs: Long? = null,
        val providerId: String = GoogleMapsNavigationProvider.ID,
        val strategy: GoogleMultistopMode = GoogleMultistopMode.NATIVE,
        val destinationLat: Double? = 52.0,
        val destinationLon: Double? = 5.0,
    )

    private inner class Fixture {
        var fix: RouteAnchor? = null
        val progress = NativeStopProgress(
            object : CurrentLocationSource {
                override fun current(): RouteAnchor? = fix
            },
        )

        fun nativeRoute(
            current: NavigationStateStore.RouteTarget = stopOne,
            remaining: List<NavigationStateStore.RouteTarget> = listOf(stopTwo, finalStop),
            startedAtMs: Long = STARTED_MS,
            options: NativeRouteOptions = NativeRouteOptions(),
        ) = NavigationStateStore.Route(
            providerId = options.providerId,
            destination = "Home street",
            waypoints = listOf(current.routingText),
            startedAtMs = startedAtMs,
            destinationLat = options.destinationLat,
            destinationLon = options.destinationLon,
            routingQuery = "Home street 1",
            currentTarget = current,
            remainingStops = remaining,
            strategy = options.strategy,
            previewDeadlineMs = options.previewDeadlineMs,
        )

        /** One tick against [hub] (inactive by default) under [family]; full tick outcome. */
        fun tick(
            route: NavigationStateStore.Route,
            hub: NavGuidanceHub.Snapshot = NavGuidanceHub.Snapshot(),
            family: NavGuidanceHub.GuidanceFamily? = NavGuidanceHub.GuidanceFamily.GOOGLE,
        ): NativeStopProgress.Result = progress.onTick(route, hub, family)

        /** One tick's route only, for the proximity cases that assert no arrival evidence. */
        fun tickRoute(
            route: NavigationStateStore.Route,
            hub: NavGuidanceHub.Snapshot = NavGuidanceHub.Snapshot(),
        ) = tick(route, hub).route
    }

    /** About 220 m north of stop one: outside 80 m, inside the 300 m leg radius. */
    private fun farFix() = RouteAnchor(52.1020, 5.1)

    /** About 556 m north of stop one: beyond the 300 m leg radius. */
    private fun veryFarFix() = RouteAnchor(52.1050, 5.1)

    /** At stop one's precise point: inside the radius. */
    private fun nearFix() = RouteAnchor(52.1000, 5.1)

    private fun arrivalHub(stampMs: Long) = NavGuidanceHub.Snapshot(
        active = true,
        maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
        maneuverGaodeMs = stampMs,
        lastUpdateMs = stampMs,
    )

    private fun leftHub(stampMs: Long) = NavGuidanceHub.Snapshot(
        active = true,
        maneuverGaode = NavManeuverCodes.GAODE_LEFT,
        maneuverGaodeMs = stampMs,
        lastUpdateMs = stampMs,
    )

    /** A route whose final destination coordinates are unknown, so the radius gate cannot end it. */
    private fun Fixture.unknownDestinationRoute(
        current: NavigationStateStore.RouteTarget = stopOne,
        remaining: List<NavigationStateStore.RouteTarget> = listOf(finalStop),
    ) = nativeRoute(
        current = current,
        remaining = remaining,
        options = NativeRouteOptions(destinationLat = null, destinationLon = null),
    )

    @Test fun `far to near transition pops the passed intermediate stop`() {
        val f = Fixture()
        val route = f.nativeRoute()

        f.fix = farFix()
        assertEquals("far away nothing is passed", route, f.tickRoute(route))

        f.fix = nearFix()
        val popped = f.tickRoute(route)

        assertEquals(stopTwo, popped.currentTarget)
        assertEquals(listOf(finalStop), popped.remainingStops)
        assertEquals(listOf("Stop two street"), popped.waypoints)
    }

    // After a pop the next stop is evaluated on its own distance: still sitting at the popped
    // stop's point does not pop a next stop that is far away.
    @Test fun `after a pop the next far stop is not popped by the same fix`() {
        val f = Fixture()
        val farStopTwo = stopTwo.copy(lat = 52.2000)
        val route = f.nativeRoute(remaining = listOf(farStopTwo, finalStop))
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix()
        val popped = f.tickRoute(route)
        assertEquals(farStopTwo, popped.currentTarget)

        assertEquals("same fix, far next stop: no pop", popped, f.tickRoute(popped))
    }

    // Two stops inside the radius still pop one per tick: after a pop the next target is
    // evaluated afresh on the following tick.
    @Test fun `at most one intermediate stop pops per tick even when the next is also near`() {
        val f = Fixture()
        val route = f.nativeRoute()
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix() // within 80 m of both stop one and stop two (about 55 m apart)
        val first = f.tickRoute(route)
        assertEquals("Stop two", first.currentTarget?.label)
        assertEquals(listOf(finalStop), first.remainingStops)

        val second = f.tickRoute(first)
        assertEquals("the next tick may pop the second stop", finalStop, second.currentTarget)
        assertEquals(emptyList<NavigationStateStore.RouteTarget>(), second.remainingStops)
    }

    // The final destination is never popped, however near the car gets.
    @Test fun `the final destination is never popped`() {
        val f = Fixture()
        val route = f.nativeRoute(current = finalStop, remaining = emptyList())
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix()
        assertEquals(route, f.tickRoute(route))
    }

    // An unconfirmed preview plan keeps matching the stops shown in the preview: no pop.
    @Test fun `an unconfirmed preview plan is left untouched`() {
        val f = Fixture()
        val route = f.nativeRoute(options = NativeRouteOptions(previewDeadlineMs = STARTED_MS + 120_000L))
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix()
        assertEquals(route, f.tickRoute(route))
    }

    // A launch-stamp change (native relaunch or restore) resets the arming: being near at the
    // first tick of the new stamp counts as the far-to-near transition.
    @Test fun `a startedAtMs change resets the arming so near counts as a transition`() {
        val f = Fixture()
        val headingFinal = f.nativeRoute(current = stopOne, remaining = emptyList())
        f.fix = nearFix()
        f.tickRoute(headingFinal) // near now: the old stamp is armed near

        val relaunched = headingFinal.copy(
            currentTarget = stopOne,
            remainingStops = listOf(stopTwo, finalStop),
            startedAtMs = STARTED_MS + 5_000L,
        )
        val popped = f.tickRoute(relaunched)

        assertEquals("the new stamp re-arms, so the near reading pops", stopTwo, popped.currentTarget)
    }

    // Without the stamp change the same sequence stays near and pops nothing.
    @Test fun `without a stamp change a continued near reading pops nothing`() {
        val f = Fixture()
        val headingFinal = f.nativeRoute(current = stopOne, remaining = emptyList())
        f.fix = nearFix()
        f.tickRoute(headingFinal)

        val sameStamp = headingFinal.copy(
            currentTarget = stopOne,
            remainingStops = listOf(stopTwo, finalStop),
        )
        assertEquals(sameStamp, f.tickRoute(sameStamp))
    }

    @Test fun `an imprecise target never pops by proximity`() {
        val f = Fixture()
        val imprecise = stopOne.copy(precision = AddressPrecision.AREA)
        val route = f.nativeRoute(current = imprecise)
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix()
        assertEquals(route, f.tickRoute(route))
    }

    @Test fun `a missing fix never pops by proximity`() {
        val f = Fixture()
        val route = f.nativeRoute()
        f.fix = null
        assertEquals(route, f.tickRoute(route))
    }

    // The rebuilt waypoints list every intermediate still ahead, excluding the final
    // destination: popping stop one leaves stop two and stop three as pending waypoints.
    @Test fun `pop with two intermediates left rebuilds the waypoints list`() {
        val f = Fixture()
        val route = f.nativeRoute(remaining = listOf(stopTwo, stopThree, finalStop))
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix()
        val popped = f.tickRoute(route)

        assertEquals(stopTwo, popped.currentTarget)
        assertEquals(listOf(stopThree, finalStop), popped.remainingStops)
        assertEquals(listOf("Stop two street", "Stop three street"), popped.waypoints)
    }

    // A legacy route with no plan target is returned unchanged, near or far.
    @Test fun `a route without a current target is left alone`() {
        val f = Fixture()
        val legacy = f.nativeRoute(current = stopOne).copy(currentTarget = null)
        f.fix = farFix()
        f.tickRoute(legacy)

        f.fix = nearFix()
        assertEquals(legacy, f.tickRoute(legacy))
    }

    @Test fun `legs and non-google routes are left alone`() {
        val f = Fixture()
        val legs = f.nativeRoute(options = NativeRouteOptions(strategy = GoogleMultistopMode.LEGS))
        val yandex = f.nativeRoute(options = NativeRouteOptions(providerId = "yandex"))
        f.fix = farFix()
        f.tickRoute(legs)
        f.tickRoute(yandex)

        f.fix = nearFix()
        assertEquals(legs, f.tickRoute(legs))
        assertEquals(yandex, f.tickRoute(yandex))
        assertFalse("a legs route never holds the arrival gate", f.tick(legs, arrivalHub(STARTED_MS)).holdArrivalGate)
    }

    // The passed-stop fix for imprecise stops: the arrival maneuver alone flushes the stop,
    // with no fix at all, and latches the arrival hold for that tick.
    @Test fun `arrival maneuver pops an imprecise stop without a fix`() {
        val f = Fixture()
        val imprecise = stopOne.copy(precision = AddressPrecision.AREA)
        val route = f.nativeRoute(current = imprecise)
        f.fix = null

        val result = f.tick(route, arrivalHub(STARTED_MS + 1_000L))

        assertEquals(stopTwo, result.route.currentTarget)
        assertEquals(listOf(finalStop), result.route.remainingStops)
        assertTrue("the arrival pop holds the arrival gate", result.holdArrivalGate)
    }

    // Parked short of a precise stop (beyond 80 m, within the leg radius) still flushes.
    @Test fun `arrival maneuver pops a precise stop parked beyond the radius`() {
        val f = Fixture()
        val route = f.nativeRoute()
        f.fix = farFix() // about 220 m from stop one: not near, not known far

        val result = f.tick(route, arrivalHub(STARTED_MS + 1_000L))

        assertEquals(stopTwo, result.route.currentTarget)
        assertTrue(result.holdArrivalGate)
    }

    // Only a precise target with the car known far (beyond 300 m) blocks the arrival pop.
    @Test fun `arrival maneuver does not pop when the car is known far from a precise stop`() {
        val f = Fixture()
        val route = f.nativeRoute()
        f.fix = veryFarFix()

        val result = f.tick(route, arrivalHub(STARTED_MS + 1_000L))

        assertEquals("known far: the stop stays", route, result.route)
        assertFalse(result.holdArrivalGate)
    }

    // An arrival read before the plan started is the previous trip's maneuver: it must not
    // pop; a stamp exactly at the launch stamp counts.
    @Test fun `arrival stamped before the start does not pop but stamped at the start does`() {
        val f = Fixture()
        val route = f.nativeRoute()
        f.fix = null

        val early = f.tick(route, arrivalHub(STARTED_MS - 1L))
        assertEquals("stale arrival: no pop", route, early.route)
        assertFalse(early.holdArrivalGate)

        val atStart = f.tick(route, arrivalHub(STARTED_MS))
        assertEquals("arrival at the launch stamp pops", stopTwo, atStart.route.currentTarget)
        assertTrue(atStart.holdArrivalGate)
    }

    // The arrival evidence must be the route's own family, actively guiding.
    @Test fun `arrival of another family or an inactive hub does not pop`() {
        val f = Fixture()
        val route = f.nativeRoute()
        f.fix = null

        val foreign = f.tick(route, arrivalHub(STARTED_MS + 1_000L), NavGuidanceHub.GuidanceFamily.YANDEX)
        assertEquals("foreign family: no pop", route, foreign.route)
        assertFalse(foreign.holdArrivalGate)

        val inactive = NavGuidanceHub.Snapshot(
            active = false,
            maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
            maneuverGaodeMs = STARTED_MS + 1_000L,
        )
        val idle = f.tick(route, inactive)
        assertEquals("inactive hub: no pop", route, idle.route)
        assertFalse(idle.holdArrivalGate)
    }

    // The latched hold suppresses further arrival pops while the same arrival persists, so
    // one arrival flushes exactly one intermediate stop.
    @Test fun `the same arrival never pops a second stop`() {
        val f = Fixture()
        val route = f.nativeRoute(remaining = listOf(stopTwo, stopThree, finalStop))
        f.fix = null

        val first = f.tick(route, arrivalHub(STARTED_MS + 1_000L))
        assertEquals(stopTwo, first.route.currentTarget)
        assertTrue(first.holdArrivalGate)

        val second = f.tick(first.route, arrivalHub(STARTED_MS + 6_000L))
        assertEquals("held arrival: no second pop", first.route, second.route)
        assertTrue("still held while the arrival persists", second.holdArrivalGate)
    }

    // Clearing the arrival condition clears the hold at once: the next arrival pops the next stop.
    @Test fun `arrival clearing clears the hold so the next arrival pops the next stop`() {
        val f = Fixture()
        val route = f.nativeRoute(remaining = listOf(stopTwo, stopThree, finalStop))
        f.fix = null

        val first = f.tick(route, arrivalHub(STARTED_MS + 1_000L))
        assertTrue(first.holdArrivalGate)

        val cleared = f.tick(first.route, leftHub(STARTED_MS + 2_000L))
        assertEquals("clearing pops nothing", first.route, cleared.route)
        assertFalse("clearing releases the gate hold immediately", cleared.holdArrivalGate)

        val next = f.tick(cleared.route, arrivalHub(STARTED_MS + 3_000L))
        assertEquals("the fresh arrival pops the next stop", stopThree, next.route.currentTarget)
        assertTrue(next.holdArrivalGate)
    }

    // A proximity pop latches an unexposed hold: a non-arrival tick must not clear it, no
    // gate is held until the arrival maneuver appears, and once exposed and cleared the
    // next arrival pops the next stop again. The fix is dropped before the arrival tick so
    // only the retained latch (not known-far) can block that pop.
    @Test fun `a proximity pop latch survives non-arrival ticks until the arrival exposes and clears it`() {
        val f = Fixture()
        val farStopTwo = stopTwo.copy(lat = 52.2000)
        val route = f.nativeRoute(remaining = listOf(farStopTwo, finalStop))
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix()
        val popped = f.tick(route)
        assertEquals(farStopTwo, popped.route.currentTarget)
        assertFalse("no arrival evidence yet: no gate hold", popped.holdArrivalGate)

        f.fix = null
        val unexposed = f.tick(popped.route, leftHub(STARTED_MS + 500L))
        assertEquals(popped.route, unexposed.route)
        assertFalse("a non-arrival tick does not expose or clear the latch", unexposed.holdArrivalGate)

        val arrived = f.tick(popped.route, arrivalHub(STARTED_MS + 1_000L))
        assertEquals("the retained latch blocks the arrival pop", popped.route, arrived.route)
        assertTrue("the arrival now holds the gate", arrived.holdArrivalGate)

        val cleared = f.tick(popped.route, leftHub(STARTED_MS + 2_000L))
        assertFalse("the exposed hold clears on the non-arrival tick", cleared.holdArrivalGate)

        val next = f.tick(cleared.route, arrivalHub(STARTED_MS + 3_000L))
        assertEquals("cleared: the fresh arrival pops the next stop", finalStop, next.route.currentTarget)
        assertTrue(next.holdArrivalGate)
    }

    // Integrated-review regression, unit level: the last intermediate is popped by
    // proximity, a non-arrival tick follows, then the popped stop's late arrival must hold
    // the gate (not end the route); once cleared, the next final arrival frees the gate.
    @Test fun `proximity pop then late arrival holds the gate until a non-arrival tick clears it`() {
        val f = Fixture()
        val route = f.unknownDestinationRoute()
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix()
        val popped = f.tick(route)
        assertEquals(finalStop, popped.route.currentTarget)
        assertFalse(popped.holdArrivalGate)

        f.fix = null
        val nonArrival = f.tick(popped.route, leftHub(STARTED_MS + 1_000L))
        assertEquals(popped.route, nonArrival.route)
        assertFalse("the unexposed latch holds no gate on non-arrival ticks", nonArrival.holdArrivalGate)

        val lateArrival = f.tick(popped.route, arrivalHub(STARTED_MS + 2_000L))
        assertEquals(popped.route, lateArrival.route)
        assertTrue("the late arrival at the popped stop exposes and holds the gate", lateArrival.holdArrivalGate)

        val cleared = f.tick(popped.route, leftHub(STARTED_MS + 3_000L))
        assertFalse("the non-arrival tick clears the exposed hold", cleared.holdArrivalGate)

        val finalArrival = f.tick(popped.route, arrivalHub(STARTED_MS + 4_000L))
        assertEquals(popped.route, finalArrival.route)
        assertFalse("the real final arrival is no longer held", finalArrival.holdArrivalGate)
    }

    // Characterization (also passes pre-fix): if the arrival maneuver never appears after
    // a proximity pop, the latch stays unexposed (gate never held) and a launch-stamp
    // change resets it.
    @Test fun `arrival never appearing after a proximity pop keeps the gate unexposed until the stamp changes`() {
        val f = Fixture()
        val route = f.nativeRoute()
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix()
        val popped = f.tick(route)
        assertEquals(stopTwo, popped.route.currentTarget)
        assertFalse(popped.holdArrivalGate)

        f.fix = null
        val left = f.tick(popped.route, leftHub(STARTED_MS + 1_000L))
        assertEquals(popped.route, left.route)
        assertFalse(left.holdArrivalGate)
        val idle = f.tick(popped.route)
        assertEquals(popped.route, idle.route)
        assertFalse("no arrival ever: the gate is never held", idle.holdArrivalGate)

        val relaunched = popped.route.copy(
            currentTarget = stopOne,
            remainingStops = listOf(stopTwo, finalStop),
            startedAtMs = STARTED_MS + 60_000L,
        )
        val arrived = f.tick(relaunched, arrivalHub(STARTED_MS + 60_000L))
        assertEquals("the stamp change reset the latch: the arrival pops again", stopTwo, arrived.route.currentTarget)
        assertTrue(arrived.holdArrivalGate)
    }

    // Proximity pop of the last intermediate followed directly by the final arrival: the
    // hold stamp latches at that arrival, so the unknown-coordinates timeout release is
    // measured from the arrival tick, not from the pop.
    @Test fun `proximity pop followed directly by a final arrival latches the hold at that arrival`() {
        val f = Fixture()
        val route = f.unknownDestinationRoute()
        f.fix = farFix()
        f.tickRoute(route)

        f.fix = nearFix()
        val popped = f.tick(route)
        assertEquals(finalStop, popped.route.currentTarget)
        assertFalse(popped.holdArrivalGate)

        f.fix = null
        val t0 = STARTED_MS + 10_000L
        val arrived = f.tick(popped.route, arrivalHub(t0))
        assertTrue("the direct final arrival exposes and holds at once", arrived.holdArrivalGate)

        val atBoundary = f.tick(popped.route, arrivalHub(t0 + 30_000L))
        assertTrue("exactly 30 s after the arrival latch still holds (strict release)", atBoundary.holdArrivalGate)

        val released = f.tick(popped.route, arrivalHub(t0 + 30_001L))
        assertFalse("past 30 s from the arrival latch the hold releases", released.holdArrivalGate)
    }

    // A preview plan is still showing its stops in Maps: arrival evidence pops and holds nothing.
    @Test fun `arrival on an unconfirmed preview plan neither pops nor holds`() {
        val f = Fixture()
        val route = f.nativeRoute(options = NativeRouteOptions(previewDeadlineMs = STARTED_MS + 120_000L))
        f.fix = null

        val result = f.tick(route, arrivalHub(STARTED_MS + 1_000L))

        assertEquals(route, result.route)
        assertFalse(result.holdArrivalGate)
    }

    // At the final destination there is nothing to pop and no hold: the watcher's arrival
    // end gate stays free to end the route as arrived.
    @Test fun `arrival at the final destination neither pops nor holds`() {
        val f = Fixture()
        val route = f.nativeRoute(current = finalStop, remaining = emptyList())
        f.fix = null

        val result = f.tick(route, arrivalHub(STARTED_MS + 1_000L))

        assertEquals(route, result.route)
        assertFalse(result.holdArrivalGate)
    }

    // A launch-stamp change clears a latched hold: a fresh arrival under the new stamp pops again.
    @Test fun `a startedAtMs change resets the arrival hold`() {
        val f = Fixture()
        val route = f.nativeRoute(remaining = listOf(stopTwo, stopThree, finalStop))
        f.fix = null

        val first = f.tick(route, arrivalHub(STARTED_MS + 1_000L))
        assertEquals(stopTwo, first.route.currentTarget)
        assertTrue(first.holdArrivalGate)

        val relaunched = first.route.copy(startedAtMs = STARTED_MS + 60_000L)
        val second = f.tick(relaunched, arrivalHub(STARTED_MS + 60_000L))
        assertEquals("hold reset by the new stamp: the arrival pops again", stopThree, second.route.currentTarget)
        assertTrue(second.holdArrivalGate)
    }

    // Unknown destination coordinates: after the last intermediate pop the hold releases
    // only strictly past 30 s of continuously refreshed arrival, and does not re-latch.
    @Test fun `hold releases strictly past the maneuver timeout at an unknown destination`() {
        val f = Fixture()
        val route = f.unknownDestinationRoute()
        f.fix = null
        val t0 = STARTED_MS + 10_000L

        val popped = f.tick(route, arrivalHub(t0))
        assertEquals(finalStop, popped.route.currentTarget)
        assertEquals(emptyList<NavigationStateStore.RouteTarget>(), popped.route.remainingStops)
        assertTrue("the pop tick holds", popped.holdArrivalGate)

        val atBoundary = f.tick(popped.route, arrivalHub(t0 + 30_000L))
        assertEquals(popped.route, atBoundary.route)
        assertTrue("exactly 30 s after the latch still holds (strict release)", atBoundary.holdArrivalGate)

        val released = f.tick(popped.route, arrivalHub(t0 + 30_001L))
        assertEquals(popped.route, released.route)
        assertFalse("past 30 s the hold releases so the final arrival can end arrived", released.holdArrivalGate)

        val after = f.tick(popped.route, arrivalHub(t0 + 40_000L))
        assertFalse("a released hold does not re-latch on the next arrival tick", after.holdArrivalGate)
    }

    // Known destination coordinates leave the hold to the radius gate: no timeout release.
    @Test fun `hold never releases by timeout when destination coordinates are known`() {
        val f = Fixture()
        val route = f.nativeRoute(remaining = listOf(finalStop))
        f.fix = null
        val t0 = STARTED_MS + 10_000L

        val popped = f.tick(route, arrivalHub(t0))
        assertTrue(popped.holdArrivalGate)

        val muchLater = f.tick(popped.route, arrivalHub(t0 + 60_000L))
        assertEquals(popped.route, muchLater.route)
        assertTrue("known coordinates: the hold stays for the radius gate", muchLater.holdArrivalGate)
    }

    // One known destination coordinate is still unknown-coordinates for the release rule:
    // only both coordinates known leave the hold to the radius gate.
    @Test fun `hold releases by timeout when only one destination coordinate is known`() {
        val f = Fixture()
        val route = f.nativeRoute(
            remaining = listOf(finalStop),
            options = NativeRouteOptions(destinationLat = 52.0, destinationLon = null),
        )
        f.fix = null
        val t0 = STARTED_MS + 10_000L

        val popped = f.tick(route, arrivalHub(t0))
        assertTrue(popped.holdArrivalGate)

        val released = f.tick(popped.route, arrivalHub(t0 + 30_001L))
        assertFalse("partial coordinates count as unknown: the timeout release applies", released.holdArrivalGate)
    }

    // While intermediate stops remain, the hold stays latched however long the arrival lasts.
    @Test fun `hold never releases by timeout while intermediate stops remain`() {
        val f = Fixture()
        val route = f.unknownDestinationRoute(remaining = listOf(stopTwo, finalStop))
        f.fix = null
        val t0 = STARTED_MS + 10_000L

        val popped = f.tick(route, arrivalHub(t0))
        assertEquals(stopTwo, popped.route.currentTarget)
        assertTrue(popped.holdArrivalGate)

        val muchLater = f.tick(popped.route, arrivalHub(t0 + 60_000L))
        assertEquals("intermediates remain: no second pop and no release", popped.route, muchLater.route)
        assertTrue(muchLater.holdArrivalGate)
    }
}
