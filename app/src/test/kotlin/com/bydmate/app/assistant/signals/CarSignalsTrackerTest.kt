package com.bydmate.app.assistant.signals

import com.bydmate.app.assistant.testkit.FakeIgnitionSource
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.navdata.NavManeuverCodes
import java.time.ZoneId
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U1 derived signals (plan Sections 4.5.3, 4.8.6): first drive of the day after 04:00,
 * the drive clock, park causes (seat belt, ignition off, 60 s in P) and arrival.
 */
class CarSignalsTrackerTest {

    private val zone: ZoneId = ZoneId.of("UTC")

    private fun tracker(
        beltRuleEnabled: Boolean = false,
        storedFirstDriveDate: String? = null,
        onStoreFirstDrive: (String) -> Unit = {},
    ): CarSignalsTracker {
        val ignition = FakeIgnitionSource().source
        // Pre-drive the ignition so powered/driveReady read true inside the tracker.
        ignition.onTick(fakeDiPars(powerState = 2), 0L, at(8))
        ignition.onTick(fakeDiPars(powerState = 2), 3_000L, at(8) + 3_000L)
        return CarSignalsTracker(
            ticks = Channel<CarSignalsTick>(Channel.UNLIMITED).receiveAsFlow(),
            ignitionEdges = Channel<IgnitionTransition>(Channel.UNLIMITED).receiveAsFlow(),
            ignition = ignition,
            zone = zone,
            beltRuleEnabled = beltRuleEnabled,
            firstDriveDate = { storedFirstDriveDate },
            storeFirstDriveDate = onStoreFirstDrive,
        )
    }

    @Suppress("LongParameterList") // one parameter per signal a scenario varies
    private fun tick(
        wallMs: Long,
        speed: Int? = null,
        gear: Int? = null,
        seatbeltFL: Int? = null,
        soc: Int? = null,
        nav: NavSignals = NavSignals(),
    ) = CarSignalsTick(
        data = fakeDiPars(speed = speed, gear = gear, seatbeltFL = seatbeltFL, soc = soc),
        measuredAtElapsedMs = wallMs,
        receivedAtWallMs = wallMs,
        nav = nav,
    )

    /** Epoch ms for [hour]:[minute] UTC on 2026-12-23. */
    private fun at(hour: Int, minute: Int = 0): Long =
        java.time.LocalDateTime.of(2026, 12, 23, hour, minute)
            .toInstant(java.time.ZoneOffset.UTC).toEpochMilli()

    @Test
    fun `first start of the service day is flagged and persisted`() = runTest {
        val stored = mutableListOf<String>()
        val tracker = tracker(onStoreFirstDrive = { stored += it })
        val seen = mutableListOf<CarSignalEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { tracker.events.collect { seen += it } }

        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        assertTrue(tracker.current().firstDriveOfDay)
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(9)))
        assertFalse("second start same day is not the first", tracker.current().firstDriveOfDay)
        job.cancel()

        assertEquals(listOf("2026-12-23"), stored)
        assertEquals(
            listOf(true, false),
            seen.filterIsInstance<CarSignalEvent.Start>().map { it.firstDriveOfDay },
        )
    }

    @Test
    fun `a start before four in the morning belongs to the previous service day`() {
        val stored = mutableListOf<String>()
        val tracker = tracker(onStoreFirstDrive = { stored += it })

        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(3, 30)))
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(5)))

        assertEquals(listOf("2026-12-22", "2026-12-23"), stored)
    }

    @Test
    fun `persisted first-drive date suppresses the flag after a restart`() {
        val tracker = tracker(storedFirstDriveDate = "2026-12-23")

        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(9)))

        assertFalse(tracker.current().firstDriveOfDay)
    }

    @Test
    fun `drive clock accumulates only above five km-h and null speed leaves it alone`() {
        val tracker = tracker()
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 50))
        tracker.onTick(tick(at(8, 1), speed = 50))
        assertEquals(60_000L, tracker.current().driveMillis)

        tracker.onTick(tick(at(8, 2), speed = 5))
        assertEquals("at 5 km-h the clock does not advance", 60_000L, tracker.current().driveMillis)

        tracker.onTick(tick(at(8, 3), speed = null))
        assertEquals(60_000L, tracker.current().driveMillis)
    }

    @Test
    fun `a fifteen minute stop resets the drive clock`() {
        val tracker = tracker()
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60))
        tracker.onTick(tick(at(8, 1), speed = 60))
        tracker.onTick(tick(at(8, 2), speed = 60))
        assertEquals(120_000L, tracker.current().driveMillis)

        tracker.onTick(tick(at(8, 3), speed = 0))
        tracker.onTick(tick(at(8, 18), speed = 0))
        assertEquals(0L, tracker.current().driveMillis)
    }

    @Test
    fun `park fires after sixty seconds in P once two minutes were driven`() = runTest {
        val tracker = tracker()
        val seen = mutableListOf<CarSignalEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { tracker.events.collect { seen += it } }
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 1), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 2), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 2), speed = 0, gear = 1))
        tracker.onTick(tick(at(8, 2) + 59_000L, speed = 0, gear = 1))
        assertFalse("59s in P must not park yet", tracker.current().parked)

        tracker.onTick(tick(at(8, 2) + 60_000L, speed = 0, gear = 1))
        job.cancel()
        assertTrue(tracker.current().parked)
        assertEquals(
            listOf(ParkCause.PARK_HELD),
            seen.filterIsInstance<CarSignalEvent.Park>().map { it.cause },
        )
    }

    @Test
    fun `leaving P before sixty seconds cancels the park candidate`() {
        val tracker = tracker()
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 1), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 2), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 2), speed = 0, gear = 1))
        tracker.onTick(tick(at(8, 2) + 30_000L, speed = 20, gear = 4))
        tracker.onTick(tick(at(8, 3) + 30_000L, speed = 0, gear = 1))

        assertFalse(tracker.current().parked)
    }

    @Test
    fun `seat belt unbuckled parks at once when the belt rule is enabled`() = runTest {
        val tracker = tracker(beltRuleEnabled = true)
        val seen = mutableListOf<CarSignalEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { tracker.events.collect { seen += it } }
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 1), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 2), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 3), speed = 0, gear = 1, seatbeltFL = 0))
        job.cancel()

        assertTrue(tracker.current().parked)
        assertFalse(tracker.current().driverSeatbeltBelted ?: true)
        assertEquals(
            listOf(ParkCause.DRIVER_SEATBELT_UNBUCKLED),
            seen.filterIsInstance<CarSignalEvent.Park>().map { it.cause },
        )
    }

    @Test
    fun `seat belt unbuckled does not park while the belt rule is disabled`() {
        val tracker = tracker(beltRuleEnabled = false)
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 1), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 2), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 3), speed = 0, gear = 1, seatbeltFL = 0))

        assertFalse("belt rule off (the default) must not park on unbuckle", tracker.current().parked)
    }

    @Test
    fun `a drive shorter than two minutes never parks in P`() = runTest {
        val tracker = tracker()
        val seen = mutableListOf<CarSignalEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { tracker.events.collect { seen += it } }
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 1), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 1) + 30_000L, speed = 0, gear = 1))
        tracker.onTick(tick(at(8, 1) + 90_000L, speed = 0, gear = 1))
        job.cancel()

        assertFalse(tracker.current().parked)
        assertTrue(seen.filterIsInstance<CarSignalEvent.Park>().isEmpty())
    }

    @Test
    fun `a stop shorter than fifteen minutes keeps the drive clock`() {
        val tracker = tracker()
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60))
        tracker.onTick(tick(at(8, 1), speed = 60))
        tracker.onTick(tick(at(8, 2), speed = 60))
        assertEquals(120_000L, tracker.current().driveMillis)

        tracker.onTick(tick(at(8, 3), speed = 0))
        tracker.onTick(tick(at(8, 13), speed = 0))
        assertEquals("10 minute stop must not reset the drive clock", 120_000L, tracker.current().driveMillis)
        tracker.onTick(tick(at(8, 18), speed = 0))
        assertEquals(0L, tracker.current().driveMillis)
    }

    @Test
    fun `ignition off in P after a drive parks with the off cause`() = runTest {
        val tracker = tracker()
        val seen = mutableListOf<CarSignalEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { tracker.events.collect { seen += it } }
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 1), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 2), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 3), speed = 0, gear = 1))

        tracker.onIgnition(IgnitionTransition(IgnitionEdge.OFF, at(8, 4)))
        job.cancel()

        assertTrue(tracker.current().parked)
        assertEquals(
            listOf(ParkCause.IGNITION_OFF),
            seen.filterIsInstance<CarSignalEvent.Park>().map { it.cause },
        )
    }

    @Test
    fun `parking after a route also emits arrival with the route destination`() = runTest {
        val tracker = tracker()
        val seen = mutableListOf<CarSignalEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { tracker.events.collect { seen += it } }
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        val routeNav = NavSignals(guidanceActive = true, maneuverGaode = 0, destination = "Home")
        tracker.onTick(tick(at(8), speed = 60, gear = 4, nav = routeNav))
        tracker.onTick(tick(at(8, 1), speed = 60, gear = 4, nav = routeNav))
        tracker.onTick(tick(at(8, 2), speed = 60, gear = 4))
        tracker.onTick(tick(at(8, 2), speed = 0, gear = 1))
        tracker.onTick(tick(at(8, 2) + 60_000L, speed = 0, gear = 1))
        job.cancel()

        val arrivals = seen.filterIsInstance<CarSignalEvent.Arrival>()
        assertEquals(1, arrivals.size)
        assertEquals("Home", arrivals.single().destination)
        assertEquals(
            listOf(ParkCause.PARK_HELD),
            seen.filterIsInstance<CarSignalEvent.Park>().map { it.cause },
        )
    }

    @Test
    fun `arrival fires on the arrive maneuver and only once per route`() = runTest {
        val tracker = tracker()
        val seen = mutableListOf<CarSignalEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { tracker.events.collect { seen += it } }
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        val arriveNav = NavSignals(
            guidanceActive = true,
            maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
            destination = "Home",
        )
        tracker.onTick(tick(at(8, 5), nav = arriveNav))
        tracker.onTick(tick(at(8, 6), nav = arriveNav))
        job.cancel()

        val arrivals = seen.filterIsInstance<CarSignalEvent.Arrival>()
        assertEquals(1, arrivals.size)
        assertTrue(arrivals.single().afterRoute)
        assertEquals("Home", arrivals.single().destination)
    }

    @Test
    fun `H2 a sleep hole between samples resets the drive clock although off and start share a stamp`() {
        val tracker = tracker()
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60))
        tracker.onTick(tick(at(8, 1), speed = 60))
        tracker.onTick(tick(at(8, 2), speed = 60))

        // The unit slept; after waking the off and the start are reported with one wall time.
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.OFF, at(11)))
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(11)))
        tracker.onTick(tick(at(11), speed = 60))

        assertEquals("yesterday evening's drive must not count", 0L, tracker.current().driveMillis)
        tracker.onTick(tick(at(11, 1), speed = 60))
        assertEquals(60_000L, tracker.current().driveMillis)
    }

    @Test
    fun `H2 a hole just short of fifteen minutes keeps the drive clock`() {
        val tracker = tracker()
        tracker.onIgnition(IgnitionTransition(IgnitionEdge.START, at(8)))
        tracker.onTick(tick(at(8), speed = 60))
        tracker.onTick(tick(at(8, 1), speed = 60))

        tracker.onTick(tick(at(8, 16) - 1L, speed = 60))

        assertEquals("one more capped sample", 120_000L, tracker.current().driveMillis)
    }

    @Test
    fun `reverse gear and belt and soc mirror the latest tick`() {
        val tracker = tracker()
        tracker.onTick(tick(at(8), gear = 2, seatbeltFL = 1, soc = 73))

        val signals = tracker.current()
        assertTrue(signals.inReverse)
        assertEquals(true, signals.driverSeatbeltBelted)
        assertEquals(73, signals.socPercent)
        tracker.onTick(tick(at(8, 1), gear = 4, seatbeltFL = 2, soc = 41))
        assertFalse(tracker.current().inReverse)
        assertEquals(null, tracker.current().driverSeatbeltBelted)
        assertEquals(41, tracker.current().socPercent)
    }
}
