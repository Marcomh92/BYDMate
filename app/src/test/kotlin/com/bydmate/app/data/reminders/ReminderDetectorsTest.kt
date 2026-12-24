package com.bydmate.app.data.reminders

import com.bydmate.app.assistant.signals.ParkCause
import com.bydmate.app.data.automation.triggers.ApproachDetector
import com.bydmate.app.data.automation.triggers.CarStartDetector
import com.bydmate.app.data.automation.triggers.LeaveDetector
import com.bydmate.app.data.automation.triggers.ParkDetector
import com.bydmate.app.data.automation.triggers.ThresholdDetector
import com.bydmate.app.data.automation.triggers.TriggerSchedule
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shared trigger detectors of Section 4.5.3/4.5.4 (P10-T1), driven by recorded-style GPS tracks:
 * city and highway approaches, a reminder created at 700 m and at 300 m while approaching, a car
 * started at the place, and a pass-by that must not fire. Each test attacks one rule: the arming
 * margins, the accuracy and distance-fall gates, the route-aware fire, the leave radius floor,
 * the car-start once/hourly/weekday rules, the park causes (short stop, unbuckle, ignition off,
 * 60 s held) and the battery/odometer re-arm hysteresis.
 *
 * Logic verified: `ApproachDetector` (armed/Fix/History/route-aware), `LeaveDetector`,
 * `CarStartDetector.qualifies`, `ParkDetector`, `ThresholdDetector`, `TriggerSchedule`.
 */
class ReminderDetectorsTest {

    private val zone: ZoneId = ZoneId.of("Europe/Amsterdam")

    // --- Approach: arming ---

    @Test
    fun `initialArmed is false at exactly R plus 150 and true one metre beyond`() {
        assertFalse(ApproachDetector.initialArmed(distanceM = 550.0, radiusM = 400))
        assertTrue(ApproachDetector.initialArmed(distanceM = 551.0, radiusM = 400))
        assertFalse(ApproachDetector.initialArmed(distanceM = 0.0, radiusM = 400))
    }

    @Test
    fun `shouldArm for a small radius needs more than 600 m`() {
        // Created at 300 m with R=400: only leaving beyond max(550, 600) re-arms it.
        assertFalse(ApproachDetector.shouldArm(distanceM = 600.0, radiusM = 400))
        assertTrue(ApproachDetector.shouldArm(distanceM = 601.0, radiusM = 400))
    }

    @Test
    fun `shouldArm for a large radius needs more than R plus 150`() {
        assertFalse(ApproachDetector.shouldArm(distanceM = 950.0, radiusM = 800))
        assertTrue(ApproachDetector.shouldArm(distanceM = 951.0, radiusM = 800))
    }

    // --- Approach: firing gates ---

    private fun fix(
        distanceM: Double = 300.0,
        radiusM: Int = 400,
        accuracyMeters: Float? = 20f,
        distanceFell: Boolean = true,
        speedKmh: Double? = 50.0,
    ) = ApproachDetector.Fix(distanceM, radiusM, accuracyMeters, distanceFell, speedKmh)

    @Test
    fun `shouldFire needs armed, inside radius, accurate fix and a fall or slow speed`() {
        assertTrue(ApproachDetector.shouldFire(armed = true, fix = fix()))
        assertFalse(ApproachDetector.shouldFire(armed = false, fix = fix()))
        assertFalse(ApproachDetector.shouldFire(armed = true, fix = fix(distanceM = 401.0)))
        assertTrue(ApproachDetector.shouldFire(armed = true, fix = fix(distanceM = 400.0)))
        assertFalse(ApproachDetector.shouldFire(armed = true, fix = fix(accuracyMeters = 101f)))
        assertTrue(ApproachDetector.shouldFire(armed = true, fix = fix(accuracyMeters = 100f)))
        assertTrue(ApproachDetector.shouldFire(armed = true, fix = fix(accuracyMeters = null)))
        assertFalse(
            ApproachDetector.shouldFire(
                armed = true,
                fix = fix(distanceFell = false, speedKmh = 50.0),
            ),
        )
        assertTrue(
            ApproachDetector.shouldFire(
                armed = true,
                fix = fix(distanceFell = false, speedKmh = 19.9),
            ),
        )
        assertFalse(
            ApproachDetector.shouldFire(
                armed = true,
                fix = fix(distanceFell = false, speedKmh = 20.0),
            ),
        )
        assertFalse(
            ApproachDetector.shouldFire(
                armed = true,
                fix = fix(distanceFell = false, speedKmh = null),
            ),
        )
    }

    @Test
    fun `distanceFell counts only samples from the last 30 seconds with a 50 m drop`() {
        val now = 100_000L
        val samples = listOf(
            ApproachDetector.Sample(atMs = now - 31_000L, distanceM = 900.0),
            ApproachDetector.Sample(atMs = now - 10_000L, distanceM = 349.0),
        )
        // The 900 m sample is stale; the fresh one dropped only 49 m against 300 m now.
        assertFalse(ApproachDetector.distanceFell(distanceM = 300.0, samples = samples, nowMs = now))
        assertTrue(ApproachDetector.distanceFell(distanceM = 299.0, samples = samples, nowMs = now))
        // A sample from the future never counts.
        assertFalse(
            ApproachDetector.distanceFell(
                distanceM = 300.0,
                samples = listOf(ApproachDetector.Sample(atMs = now + 5_000L, distanceM = 900.0)),
                nowMs = now,
            ),
        )
        // Exactly 30 000 ms old is inside the inclusive window; 30 001 ms is outside it.
        assertTrue(
            ApproachDetector.distanceFell(
                distanceM = 300.0,
                samples = listOf(ApproachDetector.Sample(atMs = now - 30_000L, distanceM = 350.0)),
                nowMs = now,
            ),
        )
        assertFalse(
            ApproachDetector.distanceFell(
                distanceM = 300.0,
                samples = listOf(ApproachDetector.Sample(atMs = now - 30_001L, distanceM = 350.0)),
                nowMs = now,
            ),
        )
    }

    // --- Approach: recorded tracks through History + shouldFire ---

    private fun runTrack(
        samples: List<Pair<Long, Double>>,
        radiusM: Int,
        speedKmh: Double?,
        initiallyArmed: (Double) -> Boolean,
    ): Boolean {
        val history = ApproachDetector.History()
        var armed = initiallyArmed(samples.first().second)
        var firedAt: Long? = null
        for ((atMs, distance) in samples) {
            if (!armed && ApproachDetector.shouldArm(distance, radiusM)) armed = true
            val fell = history.fell(ROW_ID, atMs, distance)
            history.observe(ROW_ID, atMs, distance)
            val candidate = ApproachDetector.shouldFire(
                armed,
                ApproachDetector.Fix(distance, radiusM, 15f, fell, speedKmh),
            )
            if (candidate && firedAt == null) firedAt = atMs
        }
        return firedAt != null
    }

    @Test
    fun `city track fires once inside the radius at crawling speed`() {
        // 900 m to 350 m over two minutes, slowing to 15 km/h near the place.
        val track = listOf(
            0L to 900.0, 20_000L to 700.0, 40_000L to 520.0,
            60_000L to 430.0, 80_000L to 380.0, 100_000L to 350.0,
        )
        assertTrue(trackFires(track, RADIUS_M, 15.0))
    }

    @Test
    fun `highway track fires on the 50 m fall inside the radius at full speed`() {
        val track = listOf(
            0L to 2_000.0, 10_000L to 1_600.0, 20_000L to 1_200.0, 30_000L to 850.0,
            40_000L to 600.0, 50_000L to 470.0, 60_000L to 390.0, 70_000L to 300.0,
        )
        assertTrue(trackFires(track, RADIUS_M, 100.0))
    }

    @Test
    fun `reminder created at 700 m while approaching is armed and fires`() {
        val track = listOf(
            0L to 700.0, 15_000L to 560.0, 30_000L to 470.0, 45_000L to 390.0,
        )
        assertTrue(ApproachDetector.initialArmed(700.0, RADIUS_M))
        assertTrue(trackFires(track, RADIUS_M, 60.0))
    }

    @Test
    fun `reminder created at 300 m never fires before the car has left and returned`() {
        // Created inside R=400 at 300 m: unarmed, stays silent at the place...
        val atPlace = listOf(0L to 300.0, 20_000L to 180.0, 40_000L to 60.0)
        assertFalse(trackFires(atPlace, RADIUS_M, 5.0))
        // ...arms after leaving beyond 600 m and fires on the way back in.
        val roundTrip = atPlace + listOf(
            60_000L to 350.0, 80_000L to 650.0, 100_000L to 500.0, 120_000L to 390.0,
        )
        assertTrue(trackFires(roundTrip, RADIUS_M, 30.0))
    }

    @Test
    fun `car started at the place does not fire an arrival reminder`() {
        val track = listOf(0L to 20.0, 10_000L to 45.0, 20_000L to 90.0)
        assertFalse(trackFires(track, RADIUS_M, 0.0))
    }

    @Test
    fun `passing by within the radius at speed without a 50 m fall does not fire`() {
        // Closest approach 390 m (< R=400) at 70 s, but no sample within the inclusive
        // 30 s window before it is 50 m farther away (50 s sample: 405 m, a 15 m drop;
        // the 470 m sample is 40 s old and excluded). The car drives past, never to, the place.
        val track = listOf(
            0L to 800.0, 15_000L to 620.0, 30_000L to 470.0, 50_000L to 405.0,
            70_000L to 390.0, 90_000L to 420.0, 110_000L to 500.0, 130_000L to 640.0,
        )
        assertFalse(trackFires(track, RADIUS_M, 50.0))
    }

    private fun trackFires(
        track: List<Pair<Long, Double>>,
        radiusM: Int,
        speedKmh: Double,
    ): Boolean = runTrack(track, radiusM, speedKmh) { distance ->
        ApproachDetector.initialArmed(distance, radiusM)
    }

    @Test
    fun `route aware fire needs guidance, a positive remaining distance within R and the end near`() {
        val base = ApproachDetector.RouteCheck(
            guidanceActive = true,
            remainingRouteMeters = 350,
            routeEndLat = PLACE_LAT,
            routeEndLon = PLACE_LON,
            placeLat = PLACE_LAT,
            placeLon = PLACE_LON,
            radiusM = RADIUS_M,
        )
        assertTrue(ApproachDetector.routeAwareFire(base))
        assertFalse(ApproachDetector.routeAwareFire(base.copy(guidanceActive = false)))
        assertFalse(ApproachDetector.routeAwareFire(base.copy(remainingRouteMeters = 0)))
        assertFalse(ApproachDetector.routeAwareFire(base.copy(remainingRouteMeters = RADIUS_M + 1)))
        assertTrue(ApproachDetector.routeAwareFire(base.copy(remainingRouteMeters = RADIUS_M)))
        assertFalse(ApproachDetector.routeAwareFire(base.copy(routeEndLat = PLACE_LAT + 0.01)))
        assertFalse(ApproachDetector.routeAwareFire(base.copy(routeEndLat = null)))
    }

    // --- Leave ---

    @Test
    fun `leave radius never drops below 150 m`() {
        assertEquals(150, LeaveDetector.effectiveRadiusM(radiusM = null))
        assertEquals(150, LeaveDetector.effectiveRadiusM(radiusM = 80))
        assertEquals(300, LeaveDetector.effectiveRadiusM(radiusM = 300))
        assertTrue(LeaveDetector.isInside(distanceM = 150.0, radiusM = 150))
        assertFalse(LeaveDetector.isInside(distanceM = 151.0, radiusM = 150))
        assertTrue(LeaveDetector.movedBeyond(distanceM = 151.0, radiusM = 150))
        assertFalse(LeaveDetector.movedBeyond(distanceM = 150.0, radiusM = 150))
    }

    // --- Car start ---

    @Suppress("LongParameterList") // test factory: every field is a scenario knob
    private fun startCheck(
        everyTime: Boolean = false,
        firedCount: Int = 0,
        lastFiredAtMs: Long? = null,
        startAtMs: Long = START_MS,
        daysMask: Int = 0,
    ) = CarStartDetector.StartCheck(everyTime, firedCount, lastFiredAtMs, startAtMs, daysMask, zone)

    @Test
    fun `car start once fires only before its first fire`() {
        assertTrue(CarStartDetector.qualifies(startCheck()))
        assertFalse(CarStartDetector.qualifies(startCheck(firedCount = 1)))
    }

    @Test
    fun `car start every_time respects the hourly cooldown boundary`() {
        val last = START_MS - 1_000L
        assertFalse(CarStartDetector.qualifies(startCheck(everyTime = true, lastFiredAtMs = last)))
        val cooled = START_MS - TriggerSchedule.HOURLY_COOLDOWN_MS
        assertTrue(
            CarStartDetector.qualifies(startCheck(everyTime = true, lastFiredAtMs = cooled)),
        )
        assertTrue(CarStartDetector.qualifies(startCheck(everyTime = true, lastFiredAtMs = null)))
    }

    @Test
    fun `car start weekday mask blocks a disallowed day`() {
        // START_MS is a Monday in Europe/Amsterdam; a Tuesday-only mask blocks it.
        val tuesdayOnly = RecurrenceEvaluator.weekdayBit(java.time.DayOfWeek.TUESDAY)
        assertFalse(CarStartDetector.qualifies(startCheck(daysMask = tuesdayOnly)))
        val mondayOnly = RecurrenceEvaluator.weekdayBit(java.time.DayOfWeek.MONDAY)
        assertTrue(CarStartDetector.qualifies(startCheck(daysMask = mondayOnly)))
    }

    @Test
    fun `withinCooldown is false at exactly one hour and for a future last fire`() {
        val now = 10_000_000L
        assertFalse(TriggerSchedule.withinCooldown(now - 3_600_000L, now))
        assertTrue(TriggerSchedule.withinCooldown(now - 3_599_999L, now))
        assertFalse(TriggerSchedule.withinCooldown(now + 5_000L, now))
        assertFalse(TriggerSchedule.withinCooldown(null, now))
    }

    // --- Park ---

    @Test
    fun `park needs two minutes of driving before any cause counts`() {
        val detector = ParkDetector(beltRuleEnabled = true)
        val cause = detector.onTick(
            gear = GEAR_PARK,
            driveMillis = ParkDetector.MIN_PARK_DRIVE_MS - 1,
            carOn = true,
            seatbeltUnbuckled = true,
            atWallMs = 1_000L,
        )
        assertNull(cause)
    }

    @Test
    fun `park fires on unbuckle only when the belt rule is enabled`() {
        val enabled = ParkDetector(beltRuleEnabled = true)
        assertEquals(
            ParkCause.DRIVER_SEATBELT_UNBUCKLED,
            enabled.onTick(GEAR_PARK, ParkDetector.MIN_PARK_DRIVE_MS, true, true, 1_000L),
        )
        // The production default keeps the belt rule off until the encoding is confirmed.
        val disabled = ParkDetector()
        assertNull(
            disabled.onTick(GEAR_PARK, ParkDetector.MIN_PARK_DRIVE_MS, true, true, 1_000L),
        )
    }

    @Test
    fun `park fires at 60 seconds held in P and a short P stop does not consume it`() {
        val detector = ParkDetector()
        val drive = ParkDetector.MIN_PARK_DRIVE_MS
        assertNull(detector.onTick(GEAR_PARK, drive, true, null, 10_000L))
        // Leaving P resets the candidate: the 60 s clock restarts at the next stop.
        assertNull(detector.onTick(GEAR_DRIVE, drive, true, null, 40_000L))
        assertNull(detector.onTick(GEAR_PARK, drive, true, null, 50_000L))
        assertNull(detector.onTick(GEAR_PARK, drive, true, null, 50_000L + 59_999L))
        assertEquals(
            ParkCause.PARK_HELD,
            detector.onTick(GEAR_PARK, drive, true, null, 50_000L + 60_000L),
        )
        // One cause per stop.
        assertNull(detector.onTick(GEAR_PARK, drive, true, null, 50_000L + 61_000L))
    }

    @Test
    fun `park ignition off needs gear P and two minutes of driving`() {
        val detector = ParkDetector()
        detector.onTick(GEAR_PARK, ParkDetector.MIN_PARK_DRIVE_MS, true, null, 1_000L)
        assertEquals(ParkCause.IGNITION_OFF, detector.onIgnitionOff(ParkDetector.MIN_PARK_DRIVE_MS))
        val shortDrive = ParkDetector()
        shortDrive.onTick(GEAR_PARK, 1_000L, true, null, 1_000L)
        assertNull(shortDrive.onIgnitionOff(1_000L))
        val notParked = ParkDetector()
        notParked.onTick(GEAR_DRIVE, ParkDetector.MIN_PARK_DRIVE_MS, true, null, 1_000L)
        assertNull(notParked.onIgnitionOff(ParkDetector.MIN_PARK_DRIVE_MS))
    }

    // --- Thresholds ---

    @Test
    fun `battery below fires once and re-arms only above threshold plus three`() {
        val threshold = 20
        var edge = ThresholdDetector.batteryStep(socPercent = 21, threshold, armed = true, carOn = true)
        assertFalse(edge.fires)
        assertTrue(edge.armed)
        edge = ThresholdDetector.batteryStep(socPercent = 20, threshold, armed = true, carOn = true)
        assertFalse(edge.fires) // at the threshold is not below it
        edge = ThresholdDetector.batteryStep(socPercent = 19, threshold, armed = true, carOn = true)
        assertTrue(edge.fires)
        assertFalse(edge.armed)
        // Still below: no second fire while disarmed.
        edge = ThresholdDetector.batteryStep(socPercent = 18, threshold, armed = false, carOn = true)
        assertFalse(edge.fires)
        // Exactly threshold+3 does not re-arm; one more percent does.
        edge = ThresholdDetector.batteryStep(socPercent = 23, threshold, armed = false, carOn = true)
        assertFalse(edge.fires)
        assertFalse(edge.armed)
        edge = ThresholdDetector.batteryStep(socPercent = 24, threshold, armed = false, carOn = true)
        assertTrue(edge.armed)
        // Car off never fires even below the threshold.
        edge = ThresholdDetector.batteryStep(socPercent = 10, threshold, armed = true, carOn = false)
        assertFalse(edge.fires)
        assertTrue(edge.armed)
    }

    @Test
    fun `odometer fires at the reading and re-arms only below it`() {
        var edge = ThresholdDetector.odometerStep(odometerKm = 99.9, thresholdKm = 100, armed = true)
        assertFalse(edge.fires)
        edge = ThresholdDetector.odometerStep(odometerKm = 100.0, thresholdKm = 100, armed = true)
        assertTrue(edge.fires)
        assertFalse(edge.armed)
        edge = ThresholdDetector.odometerStep(odometerKm = 150.0, thresholdKm = 100, armed = false)
        assertFalse(edge.fires)
        assertFalse(edge.armed)
        edge = ThresholdDetector.odometerStep(odometerKm = 99.0, thresholdKm = 100, armed = false)
        assertTrue(edge.armed)
    }

    private companion object {
        const val ROW_ID = 7L
        const val RADIUS_M = 400
        const val GEAR_PARK = 1
        const val GEAR_DRIVE = 2
        const val PLACE_LAT = 52.09
        const val PLACE_LON = 5.12

        /** Monday 2026-12-21 09:00 Europe/Amsterdam. */
        val START_MS: Long = java.time.ZonedDateTime.of(
            2026, 12, 21, 9, 0, 0, 0, ZoneId.of("Europe/Amsterdam"),
        ).toInstant().toEpochMilli()
    }
}
