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
 * Freshness contract of [TrackingLocationSource]: only a live fix younger than 120 s counts
 * as the car's current position. A restored stale fix must never produce a fake travel time
 * or anchor a place lookup around an hours-old position.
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
    fun `non-live fix is no position`() {
        setFix(
            TrackingService.LocationFix(
                location = liveAt(lat = 55.75, lon = 37.61, ageMs = 1_000L),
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
    fun `fix older than 120 s is no position`() {
        setFix(
            TrackingService.LocationFix(
                location = liveAt(lat = 55.75, lon = 37.61, ageMs = 120_001L),
                isLive = true,
            ),
        )

        assertNull(source.current())
    }

    @Test
    fun `fix without monotonic clock falls back to wall time`() {
        setFix(
            TrackingService.LocationFix(
                location = Location("gps").apply {
                    latitude = 55.75
                    longitude = 37.61
                    elapsedRealtimeNanos = 0L
                    time = System.currentTimeMillis() - 60_000L
                },
                isLive = true,
            ),
        )

        assertEquals(55.75, source.current()?.lat ?: Double.NaN, 0.0)
    }

    @Test
    fun `stale wall-time fix is no position`() {
        setFix(
            TrackingService.LocationFix(
                location = Location("gps").apply {
                    latitude = 55.75
                    longitude = 37.61
                    elapsedRealtimeNanos = 0L
                    time = System.currentTimeMillis() - 180_000L
                },
                isLive = true,
            ),
        )

        assertNull(source.current())
    }

    @Test
    fun `fix with no clock at all is no position`() {
        setFix(
            TrackingService.LocationFix(
                location = Location("gps").apply {
                    latitude = 55.75
                    longitude = 37.61
                    elapsedRealtimeNanos = 0L
                    time = 0L
                },
                isLive = true,
            ),
        )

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
