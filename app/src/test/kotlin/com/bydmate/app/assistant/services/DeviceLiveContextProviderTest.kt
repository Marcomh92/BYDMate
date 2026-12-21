package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavRouteFacts
import com.bydmate.app.service.TrackingService
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * P2-U4: [DeviceLiveContextProvider] mapping from the tracking cache, the guidance hub and
 * the assistant-tracked route.
 *
 * Adversary angles: a parked car reported as moving, stale route facts outliving their
 * 90 s window, a coordinate-only destination leaking into the context, an ETA computed for a
 * route that is not active, a tracked route from the wrong guidance family, and the range
 * fallback chain inventing whole kilometers from a rounded-down zero.
 */
class DeviceLiveContextProviderTest {

    private val navigation = NavigationStateStore()
    private val provider = DeviceLiveContextProvider(navigation)

    @Before
    fun setUp() {
        NavGuidanceHub.reset()
        clearTracking()
        navigation.clear()
        provider.nowMs = { NOW_MS }
    }

    @After
    fun tearDown() {
        NavGuidanceHub.reset()
        clearTracking()
        navigation.clear()
    }

    @Suppress("UNCHECKED_CAST")
    private fun setLastData(data: DiParsData?) {
        (TrackingService.lastData as MutableStateFlow<DiParsData?>).value = data
    }

    @Suppress("UNCHECKED_CAST")
    private fun setLastRangeKm(value: Double?) {
        (TrackingService.lastRangeKm as MutableStateFlow<Double?>).value = value
    }

    private fun clearTracking() {
        setLastData(null)
        setLastRangeKm(null)
    }

    private fun snapshot(
        soc: Int? = null,
        speed: Int? = null,
        evRangeKm: Int? = null,
        fuelRangeKm: Int? = null,
    ) = DiParsData(
        soc = soc, speed = speed, mileage = null, power = null, chargeGunState = null,
        maxBatTemp = null, avgBatTemp = null, minBatTemp = null, chargingStatus = null,
        batteryCapacityKwh = null, totalElecConsumption = null, voltage12v = null,
        maxCellVoltage = null, minCellVoltage = null, exteriorTemp = null,
        gear = null, powerState = null, insideTemp = null, acStatus = null, acTemp = null,
        fanLevel = null, acCirc = null, doorFL = null, doorFR = null, doorRL = null,
        doorRR = null, windowFL = null, windowFR = null, windowRL = null, windowRR = null,
        sunroof = null, trunk = null, hood = null, seatbeltFL = null, lockFL = null,
        tirePressFL = null, tirePressFR = null, tirePressRL = null, tirePressRR = null,
        driveMode = null, workMode = null, autoPark = null, rain = null,
        lightLow = null, drl = null, seatHeatDriver = null,
        evRangeKm = evRangeKm, fuelRangeKm = fuelRangeKm,
    )

    @Test
    fun `defaults stay null when nothing is published`() {
        val live = provider.current()
        assertNull(live.movingKmh)
        assertNull(live.batteryPercent)
        assertNull(live.rangeKm)
        assertNull(live.location)
        assertNull(live.route)
    }

    @Test
    fun `speed above zero is moving and zero means parked`() {
        setLastData(snapshot(speed = 42, soc = 78))
        assertEquals(42, provider.current().movingKmh)
        assertEquals(78, provider.current().batteryPercent)

        setLastData(snapshot(speed = 0, soc = 78))
        assertNull(provider.current().movingKmh)
    }

    @Test
    fun `range prefers the live estimate then ev then fuel and never rounds zero up`() {
        setLastData(snapshot(evRangeKm = 300, fuelRangeKm = 500))
        setLastRangeKm(271.6)
        assertEquals(272, provider.current().rangeKm)

        setLastRangeKm(null)
        assertEquals(300, provider.current().rangeKm)

        setLastData(snapshot(evRangeKm = 0, fuelRangeKm = 500))
        assertEquals(500, provider.current().rangeKm)

        setLastData(snapshot(evRangeKm = 0, fuelRangeKm = 0))
        setLastRangeKm(0.4)
        assertNull(provider.current().rangeKm)
    }

    @Test
    fun `route facts supply destination eta clock and remaining distance`() {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Albert Heijn Damrak",
                remainingTimeSec = 360,
                remainingDistanceMeters = 2_150,
                arrivalTime = "14:15",
                source = "google_notification",
                updatedAtMs = NOW_MS,
            ),
            family = NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = NOW_MS,
        )

        val route = provider.current().route
        assertEquals("Albert Heijn Damrak", route?.destination)
        assertEquals("14:15", route?.eta)
        assertEquals(2.2, route?.distanceKm)
        assertEquals("a live route carries no stale marker", false, route?.stale)
    }

    @Test
    fun `stale route facts past the 90s window serve the last known route marked stale`() {
        // T2/N7: silence does not drop the route; the provider's stale branch keeps only
        // the destination and the arrival clock (none here), never the old remaining
        // time or distance, and marks the summary stale.
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Albert Heijn Damrak",
                remainingTimeSec = 360,
                remainingDistanceMeters = 2_150,
                updatedAtMs = NOW_MS,
            ),
            nowMs = NOW_MS,
        )
        provider.nowMs = { NOW_MS + 91_000L }

        val route = provider.current().route
        assertEquals("Albert Heijn Damrak", route?.destination)
        assertEquals(true, route?.stale)
        assertNull("no arrival clock was reported, none is computed from the old sample", route?.eta)
        assertNull("an old remaining distance would read as current", route?.distanceKm)
    }

    @Test
    fun `stale branch keeps the arrival clock and drops the distance`() {
        // N7: the stale branch sets stale = true and serves destination + arrival
        // clock only, agreeing with route_status.
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Albert Heijn Damrak",
                remainingTimeSec = 360,
                remainingDistanceMeters = 2_150,
                arrivalTime = "14:15",
                source = "google_notification",
                updatedAtMs = NOW_MS,
            ),
            family = NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = NOW_MS,
        )
        provider.nowMs = { NOW_MS + 180_000L }

        val route = provider.current().route
        assertEquals("Albert Heijn Damrak", route?.destination)
        assertEquals("14:15", route?.eta)
        assertEquals(true, route?.stale)
        assertNull(route?.distanceKm)
    }

    @Test
    fun `eta is computed from remaining time only while guidance is active`() {
        NavGuidanceHub.updateGoogle(
            NavGuidance(
                maneuverGaode = 2,
                distanceMeters = 300,
                etaSeconds = 600,
                totalDistMeters = 12_340,
                routeFacts = NavRouteFacts(
                    destination = "Home",
                    remainingDistanceMeters = 9_999,
                    source = "google_a11y",
                    updatedAtMs = NOW_MS,
                ),
            ),
            nowMs = NOW_MS,
        )

        val route = provider.current().route
        assertEquals("Home", route?.destination)
        // Active guidance distance wins over the facts distance.
        assertEquals(12.3, route?.distanceKm)
        // No arrival clock in facts: ETA computed as now + 600 s in the system zone.
        val expectedEta = java.time.Instant.ofEpochMilli(NOW_MS + 600_000L)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT))
        assertEquals(expectedEta, route?.eta)
    }

    @Test
    fun `a tracked route alone still presents with its label`() {
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "Kerkstraat 12, Haarlem",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
            ),
        )

        val route = provider.current().route
        assertEquals("Kerkstraat 12, Haarlem", route?.destination)
        assertNull(route?.eta)
        assertNull(route?.distanceKm)
    }

    @Test
    fun `a coordinate-only tracked destination is omitted never reported as coordinates or unknown`() {
        // D4.2/INV-308: no readable label anywhere means the destination is null (omitted
        // from <context route>), never the raw coordinates and never a fabricated label.
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "52.387,4.646",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
            ),
        )

        val route = provider.current().route
        assertNull("a coordinate-only label must be omitted, not reported", route?.destination)
    }

    @Test
    fun `a coordinate-only tracked destination yields to the facts destination`() {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(destination = "Facts place", updatedAtMs = NOW_MS),
            family = NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = NOW_MS,
        )
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "52.387,4.646",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
            ),
        )

        assertEquals("Facts place", provider.current().route?.destination)
    }

    @Test
    fun `route facts without a destination yield an omitted destination`() {
        // A Maps-started route: facts carry ETA and distance but no destination.
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                remainingTimeSec = 360,
                remainingDistanceMeters = 2_150,
                arrivalTime = "14:15",
                source = "google_notification",
                updatedAtMs = NOW_MS,
            ),
            family = NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = NOW_MS,
        )

        val route = provider.current().route
        assertNull("no source names a destination: it is omitted", route?.destination)
        assertEquals("ETA and distance survive the omitted destination", "14:15", route?.eta)
        assertEquals(2.2, route?.distanceKm)
    }

    @Test
    fun `an app-started route shows despite the other family's hub guidance`() {
        // A9: the hub family is GOOGLE (facts), the tracked route is Yandex. The tracked
        // route must not be hidden behind the guidance-family filter, and the foreign
        // facts must not be mixed into it.
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Facts Place",
                remainingTimeSec = 360,
                remainingDistanceMeters = 2_150,
                arrivalTime = "14:15",
                updatedAtMs = NOW_MS,
            ),
            family = NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = NOW_MS,
        )
        navigation.set(
            NavigationStateStore.Route(
                providerId = "yandex_navi",
                destination = "Yandex Place",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
            ),
        )

        val route = provider.current().route
        assertEquals("Yandex Place", route?.destination)
        assertNull("foreign ETA must never be borrowed", route?.eta)
        assertNull("foreign distance must never be borrowed", route?.distanceKm)
    }

    @Test
    fun `a tracked Google route shows while the hub guides Yandex without mixing numbers`() {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Foreign Place",
                remainingTimeSec = 360,
                remainingDistanceMeters = 2_150,
                arrivalTime = "14:15",
                updatedAtMs = NOW_MS,
            ),
            family = NavGuidanceHub.GuidanceFamily.YANDEX,
            nowMs = NOW_MS,
        )
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "Kerkstraat 12, Haarlem",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
            ),
        )

        val route = provider.current().route
        assertEquals("Kerkstraat 12, Haarlem", route?.destination)
        assertNull(route?.eta)
        assertNull(route?.distanceKm)
    }

    @Test
    fun `tracked route label wins over the facts destination`() {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(destination = "Facts Place", updatedAtMs = NOW_MS),
            family = NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = NOW_MS,
        )
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "Kerkstraat 12, Haarlem",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
            ),
        )

        assertEquals("Kerkstraat 12, Haarlem", provider.current().route?.destination)
    }

    @Test
    fun `tracked route is still presented past the four hour ceiling`() {
        // T2: the readers dropped their four-hour cut; the end watcher owns the ceiling
        // (and keeps a moving car's route), so the context must not hide it either.
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "Kerkstraat 12, Haarlem",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
            ),
        )
        val fourHoursMs = 4L * 60 * 60 * 1000

        provider.nowMs = { NOW_MS + fourHoursMs }
        assertEquals("Kerkstraat 12, Haarlem", provider.current().route?.destination)

        provider.nowMs = { NOW_MS + fourHoursMs + 1 }
        assertEquals(
            "past the four-hour ceiling the reader still presents the tracked route",
            "Kerkstraat 12, Haarlem",
            provider.current().route?.destination,
        )
    }

    @Test
    fun `route facts are live at exactly 90 seconds and stale one millisecond later`() {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(destination = "Facts Place", updatedAtMs = NOW_MS),
            nowMs = NOW_MS,
        )

        provider.nowMs = { NOW_MS + 90_000L }
        val live = provider.current().route
        assertEquals("Facts Place", live?.destination)
        assertEquals(false, live?.stale)

        provider.nowMs = { NOW_MS + 90_001L }
        val stale = provider.current().route
        assertEquals("the ten-minute stale window keeps the last known route", "Facts Place", stale?.destination)
        assertEquals(true, stale?.stale)
    }

    @Test
    fun `previous route's stale hub arrival is not shown for a replacement tracked route`() {
        // N6: hub evidence seen before the tracked route started belongs to the previous
        // route; its arrival clock must not be presented as the new route's ETA.
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Previous place",
                remainingTimeSec = 900,
                remainingDistanceMeters = 9_000,
                arrivalTime = "14:15",
                source = "google_notification",
                updatedAtMs = NOW_MS,
            ),
            family = NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = NOW_MS,
        )
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "New place",
                waypoints = emptyList(),
                startedAtMs = NOW_MS + 120_000L,
            ),
        )
        provider.nowMs = { NOW_MS + 180_000L }

        val route = provider.current().route
        assertEquals("New place", route?.destination)
        assertNull("the previous route's arrival clock must not be borrowed", route?.eta)
        assertEquals(false, route?.stale)
        assertNull(route?.distanceKm)
    }

    @Test
    fun `stale hub arrival seen after the tracked route started is shown marked stale`() {
        // Positive control for N6: evidence at or after the tracked start may fill the
        // stale branch, with the tracked label winning over the facts destination.
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Facts place",
                remainingTimeSec = 900,
                remainingDistanceMeters = 9_000,
                arrivalTime = "14:15",
                source = "google_notification",
                updatedAtMs = NOW_MS + 60_000L,
            ),
            family = NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = NOW_MS + 60_000L,
        )
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "Kerkstraat 12, Haarlem",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
            ),
        )
        provider.nowMs = { NOW_MS + 180_000L }

        val route = provider.current().route
        assertEquals("Kerkstraat 12, Haarlem", route?.destination)
        assertEquals("14:15", route?.eta)
        assertEquals(true, route?.stale)
        assertNull(route?.distanceKm)
    }

    @Test
    fun `repeated reads are stable and never block`() {
        setLastData(snapshot(speed = 10, soc = 50))
        val first = provider.current()
        val second = provider.current()
        assertEquals(first, second)
    }

    companion object {
        const val NOW_MS: Long = 1_700_000_100_000L
    }
}
