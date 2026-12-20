package com.bydmate.app.agent.place

import android.location.Location
import com.bydmate.app.service.TrackingService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Freshness contract of [TrackingLocationSource] (A9): a live GPS fix counts at any age (the
 * listener only reports after the car moved, so a stationary car keeps its last live fix),
 * while a seeded last-known fix counts only within 120 s. A stale seeded fix must never
 * produce a fake travel time or anchor a place lookup around an hours-old position.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TrackingLocationSourceTest {

    private val source = TrackingLocationSource()

    private val nowMs = 1_000_000_000L

    @Before
    fun setup() {
        setFix(null)
        source.elapsedRealtimeMs = { nowMs }
    }

    @After
    fun tearDown() {
        setFix(null)
    }

    @Test
    fun `no fix is no position`() {
        setFix(null)

        assertNull(source.current())
    }

    @Test
    fun `seeded non-live fix within 120 s is the current position`() {
        setFix(
            TrackingService.LocationFix(
                location = liveAt(lat = 55.75, lon = 37.61, ageMs = 1_000L),
                isLive = false,
            ),
        )

        assertEquals(55.75, source.current()?.lat ?: Double.NaN, 0.0)
    }

    @Test
    fun `seeded non-live fix at exactly 120 s still counts`() {
        setFix(
            TrackingService.LocationFix(
                location = liveAt(lat = 55.75, lon = 37.61, ageMs = 120_000L),
                isLive = false,
            ),
        )

        assertEquals(55.75, source.current()?.lat ?: Double.NaN, 0.0)
    }

    @Test
    fun `seeded non-live fix older than 120 s is no position`() {
        setFix(
            TrackingService.LocationFix(
                location = liveAt(lat = 55.75, lon = 37.61, ageMs = 120_001L),
                isLive = false,
            ),
        )

        assertNull(source.current())
    }

    @Test
    fun `fresh live fix is the current position`() {
        setFix(
            TrackingService.LocationFix(
                location = liveAt(lat = 55.75, lon = 37.61, ageMs = 60_000L),
                isLive = true,
            ),
        )

        val anchor = source.current()

        assertEquals(55.75, anchor?.lat ?: Double.NaN, 0.0)
        assertEquals(37.61, anchor?.lon ?: Double.NaN, 0.0)
    }

    @Test
    fun `fix exactly at the 120 s bound still counts`() {
        setFix(
            TrackingService.LocationFix(
                location = liveAt(lat = 55.75, lon = 37.61, ageMs = 120_000L),
                isLive = true,
            ),
        )

        assertEquals(55.75, source.current()?.lat ?: Double.NaN, 0.0)
    }

    @Test
    fun `live fix older than 120 s still counts for a stationary car`() {
        // The GPS listener reports only after the car moved, so a parked car keeps its last
        // live fix for as long as it stands; age alone must not discard it (A9).
        setFix(
            TrackingService.LocationFix(
                location = liveAt(lat = 55.75, lon = 37.61, ageMs = 3_600_000L),
                isLive = true,
            ),
        )

        assertEquals(55.75, source.current()?.lat ?: Double.NaN, 0.0)
    }

    @Test
    fun `usable fix rule applies the 120 s cutoff to seeded fixes only`() {
        assertEquals(true, isUsablePositionFix(isLive = true, ageMs = Long.MAX_VALUE))
        assertEquals(true, isUsablePositionFix(isLive = false, ageMs = 120_000L))
        assertEquals(false, isUsablePositionFix(isLive = false, ageMs = 120_001L))
        assertEquals(false, isUsablePositionFix(isLive = false, ageMs = Long.MAX_VALUE))
    }

    @Test
    fun `seeded wall-time fix without monotonic clock counts when fresh`() {
        // Discriminating case for the wall-clock fallback: a SEEDED fix (isLive=false) can
        // only pass through the computed wall age (60 s <= 120 s); a live fix would
        // short-circuit any age and prove nothing about fixAgeMs.
        setFix(
            TrackingService.LocationFix(
                location = Location("gps").apply {
                    latitude = 55.75
                    longitude = 37.61
                    elapsedRealtimeNanos = 0L
                    time = System.currentTimeMillis() - 60_000L
                },
                isLive = false,
            ),
        )

        assertEquals(55.75, source.current()?.lat ?: Double.NaN, 0.0)
    }

    @Test
    fun `stale wall-time live fix still counts but a stale seeded wall-time fix does not`() {
        val staleWallClock = Location("gps").apply {
            latitude = 55.75
            longitude = 37.61
            elapsedRealtimeNanos = 0L
            time = System.currentTimeMillis() - 180_000L
        }

        setFix(TrackingService.LocationFix(location = staleWallClock, isLive = true))
        assertEquals(55.75, source.current()?.lat ?: Double.NaN, 0.0)

        setFix(TrackingService.LocationFix(location = staleWallClock, isLive = false))
        assertNull(source.current())
    }

    @Test
    fun `live fix with no clock at all still counts while a seeded one does not`() {
        // No clock means the age is unknowable (Long.MAX_VALUE inside); only the live flag
        // can carry the fix, and for a seeded fix that must not be enough.
        val clockless = Location("gps").apply {
            latitude = 55.75
            longitude = 37.61
            elapsedRealtimeNanos = 0L
            time = 0L
        }

        setFix(TrackingService.LocationFix(location = clockless, isLive = true))
        assertEquals(55.75, source.current()?.lat ?: Double.NaN, 0.0)

        setFix(TrackingService.LocationFix(location = clockless, isLive = false))
        assertNull(source.current())
    }

    /**
     * Test-only write path for `lastLocationFix`, whose production setter is private.
     * Production code is untouched; the freshness gate itself is exercised through `current()`.
     */
    /**
     * Test-only write path for `lastLocationFix`, whose production setter is private.
     * The backing field lives on the outer service class (kotlinc places companion backing
     * fields there; the companion exposes only the mangled internal getter). Production
     * code is untouched; the freshness gate itself is exercised through `current()`.
     */
    private fun setFix(fix: TrackingService.LocationFix?) {
        val field = TrackingService::class.java.getDeclaredField("lastLocationFix")
        field.isAccessible = true
        field.set(null, fix)
        check(TrackingService.lastLocationFix == fix) { "lastLocationFix did not stick" }
    }

    private fun liveAt(lat: Double, lon: Double, ageMs: Long): Location =
        Location("gps").apply {
            latitude = lat
            longitude = lon
            elapsedRealtimeNanos = (nowMs - ageMs) * 1_000_000L
        }
}
