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
    }

    @Test
    fun `stale route facts past the 90s window leave no route`() {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(
                destination = "Albert Heijn Damrak",
                remainingTimeSec = 360,
                updatedAtMs = NOW_MS,
            ),
            nowMs = NOW_MS,
        )
        provider.nowMs = { NOW_MS + 91_000L }

        assertNull(provider.current().route)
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
    fun `a coordinate-only tracked destination yields unknown destination`() {
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = "52.387,4.646",
                waypoints = emptyList(),
                startedAtMs = NOW_MS,
            ),
        )

        assertEquals("unknown destination", provider.current().route?.destination)
    }

    @Test
    fun `a tracked route of the other family is not presented`() {
        // Hub family is GOOGLE (facts), tracked route is Yandex: incompatible, so no route
        // from the tracked store; facts alone still carry the destination.
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(destination = "Facts Place", updatedAtMs = NOW_MS),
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

        assertEquals("Facts Place", provider.current().route?.destination)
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
    fun `tracked route is live at exactly four hours and gone one millisecond later`() {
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
        assertNull("past the four-hour ceiling the tracked route is not presented", provider.current().route)
    }

    @Test
    fun `route facts are present at exactly 90 seconds and gone one millisecond later`() {
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(destination = "Facts Place", updatedAtMs = NOW_MS),
            nowMs = NOW_MS,
        )

        provider.nowMs = { NOW_MS + 90_000L }
        assertEquals("Facts Place", provider.current().route?.destination)

        provider.nowMs = { NOW_MS + 90_001L }
        assertNull("past the 90 s hub TTL the facts leave no route", provider.current().route)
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
