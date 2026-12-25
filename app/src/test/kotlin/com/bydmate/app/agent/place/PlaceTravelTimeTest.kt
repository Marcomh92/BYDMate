package com.bydmate.app.agent.place

import com.bydmate.app.agent.poi.RouteAnchor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlin.math.roundToInt
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Honesty contract of [PlaceTravelTime]: Routes measures the drive with traffic when a key
 * exists, otherwise the straight-line distance is reported as an estimate with no duration —
 * and with no live position there is neither distance nor duration.
 */
class PlaceTravelTimeTest {

    private val routes = mockk<com.bydmate.app.agent.poi.GoogleRoutesDetourClient>()
    private val cache = PlaceDetailsCache()
    private lateinit var travel: PlaceTravelTime

    private val origin = RouteAnchor(55.75, 37.61)
    private val destination = RouteAnchor(55.76, 37.62)

    @Before
    fun setup() {
        cache.clear()
        travel = PlaceTravelTime(routes, cache)
        travel.nowMs = { 0L }
    }

    @Test
    fun `no origin is distance unknown with no numbers and no routes call`() = runTest {
        val estimate = travel.estimate(null, destination, "key")

        assertEquals(com.bydmate.app.agent.place.TravelBasis.DISTANCE_UNKNOWN, estimate.basis)
        assertNull(estimate.seconds)
        assertNull(estimate.meters)
        coVerify(exactly = 0) { routes.measure(any(), any(), any(), any()) }
    }

    @Test
    fun `blank key reports straight-line meters with no seconds`() = runTest {
        val estimate = travel.estimate(origin, destination, "  ")

        assertEquals(com.bydmate.app.agent.place.TravelBasis.ESTIMATE, estimate.basis)
        assertNull(estimate.seconds)
        assertTrue((estimate.meters ?: 0) > 0)
        coVerify(exactly = 0) { routes.measure(any(), any(), any(), any()) }
    }

    @Test
    fun `same point estimates zero meters`() = runTest {
        val estimate = travel.estimate(origin, origin, "")

        assertEquals(0, estimate.meters)
        assertNull(estimate.seconds)
    }

    @Test
    fun `routes leg maps to traffic aware with the measured numbers`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.success(com.bydmate.app.agent.poi.MeasuredLeg(300, 1500, null))

        val estimate = travel.estimate(origin, destination, "key")

        assertEquals(com.bydmate.app.agent.place.TravelBasis.TRAFFIC_AWARE, estimate.basis)
        assertEquals(300, estimate.seconds)
        assertEquals(1500, estimate.meters)
    }

    @Test
    fun `routes is measured direct without a via`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.success(com.bydmate.app.agent.poi.MeasuredLeg(300, 1500, null))

        travel.estimate(origin, destination, "key")

        coVerify { routes.measure(origin, destination, null, "key") }
    }

    @Test
    fun `routes HTTP 403 answer is cached as a terminal client error`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.failure(com.bydmate.app.data.charging.MapBadAnswer("HTTP 403"))

        val estimate = travel.estimate(origin, destination, "key")

        assertTrue("a 4xx answer must stop calendar retries (CAL-14)", estimate.clientError)
        assertEquals(com.bydmate.app.agent.place.TravelBasis.ESTIMATE, estimate.basis)
        assertNull(estimate.seconds)

        // The terminal answer is cached: a repeat call does not ask Routes again.
        val again = travel.estimate(origin, destination, "key")
        assertTrue(again.clientError)
        coVerify(exactly = 1) { routes.measure(any(), any(), any(), any()) }
    }

    @Test
    fun `routes HTTP 500 answer is not a terminal client error`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.failure(com.bydmate.app.data.charging.MapBadAnswer("HTTP 500"))

        val estimate = travel.estimate(origin, destination, "key")

        assertTrue("a 5xx answer stays retryable, unlike a terminal 4xx (CAL-14)", !estimate.clientError)
    }

    @Test
    fun `routes quota failure is not a terminal client error`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("quota"))

        val estimate = travel.estimate(origin, destination, "key")

        assertTrue(!estimate.clientError)
    }

    @Test
    fun `routes success is not a client error`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.success(com.bydmate.app.agent.poi.MeasuredLeg(300, 1500, null))

        val estimate = travel.estimate(origin, destination, "key")

        assertTrue(!estimate.clientError)
    }

    @Test
    fun `routes failure falls back to the straight-line estimate`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("quota"))

        val estimate = travel.estimate(origin, destination, "key")

        assertEquals(com.bydmate.app.agent.place.TravelBasis.ESTIMATE, estimate.basis)
        assertNull(estimate.seconds)
        assertTrue((estimate.meters ?: 0) > 0)
    }

    @Test
    fun `routes no-route answer falls back to the estimate instead of failing`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns Result.success(null)

        val estimate = travel.estimate(origin, destination, "key")

        assertEquals(com.bydmate.app.agent.place.TravelBasis.ESTIMATE, estimate.basis)
        assertNull(estimate.seconds)
        assertTrue((estimate.meters ?: 0) > 0)
    }

    @Test
    fun `estimate within 60 s is cached`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.success(com.bydmate.app.agent.poi.MeasuredLeg(300, 1500, null))

        travel.estimate(origin, destination, "key")
        travel.nowMs = { 59_999L }
        val cached = travel.estimate(origin, destination, "key")

        coVerify(exactly = 1) { routes.measure(any(), any(), any(), any()) }
        assertEquals(300, cached.seconds)
    }

    @Test
    fun `estimate older than 60 s is remeasured`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.success(com.bydmate.app.agent.poi.MeasuredLeg(300, 1500, null))

        travel.estimate(origin, destination, "key")
        travel.nowMs = { 60_001L }
        travel.estimate(origin, destination, "key")

        coVerify(exactly = 2) { routes.measure(any(), any(), any(), any()) }
    }

    @Test
    fun `keyed and keyless estimates never share a cache entry`() = runTest {
        coEvery { routes.measure(any(), any(), any(), any()) } returns
            Result.success(com.bydmate.app.agent.poi.MeasuredLeg(300, 1500, null))

        val keyed = travel.estimate(origin, destination, "key")
        val plain = travel.estimate(origin, destination, "")
        val keyedAgain = travel.estimate(origin, destination, "key")

        assertEquals(com.bydmate.app.agent.place.TravelBasis.TRAFFIC_AWARE, keyed.basis)
        assertEquals(com.bydmate.app.agent.place.TravelBasis.ESTIMATE, plain.basis)
        assertEquals(300, keyedAgain.seconds)
        coVerify(exactly = 1) { routes.measure(any(), any(), any(), any()) }
    }

    @Test
    fun `estimate meters match the rounded straight-line distance`() = runTest {
        val estimate = travel.estimate(origin, destination, "")

        assertEquals(
            com.bydmate.app.data.automation.PlaceGeometry.distanceMeters(
                origin.lat, origin.lon, destination.lat, destination.lon,
            ).roundToInt(),
            estimate.meters,
        )
        assertNull(estimate.seconds)
    }
}
