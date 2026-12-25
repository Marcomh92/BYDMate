package com.bydmate.app.assistant.services

import android.location.Location
import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.place.PlaceTravelTime
import com.bydmate.app.agent.place.TravelBasis
import com.bydmate.app.agent.place.TravelEstimate
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeMemoryPort
import com.bydmate.app.assistant.fakes.FakeRouteStatusPort
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.assistant.ports.LocationOutcome
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.service.TrackingService
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * B2 liveness contract of [LocationService] over the real tracking cache (A9 rule):
 * a live GPS fix is served at any age (a parked car gets no updates), a seeded last-known
 * fix only within two minutes, and [GeoFix.isLive] is preserved so `set_place{here}` can
 * refuse a seeded position. Consumers reading through `LocationPort` inherit the rule:
 * a stale seed yields no travel-time origin and no weather location, a live old fix does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocationServiceLivenessTest {

    private val nowMs = 1_000_000_000L

    private val service = LocationService().apply { elapsedRealtimeMs = { nowMs } }

    @Before
    fun setup() {
        setFix(null)
    }

    @After
    fun tearDown() {
        setFix(null)
    }

    @Test
    fun `live fix an hour old is served with liveness preserved`() = runTest {
        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 3_600_000L), isLive = true))

        val outcome = service.currentFix()

        assertEquals(LocationOutcome.Fix(GeoFix(52.37, 4.89, isLive = true)), outcome)
    }

    @Test
    fun `seeded fix at exactly two minutes is served as not live`() = runTest {
        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 120_000L), isLive = false))

        val outcome = service.currentFix()

        assertEquals(LocationOutcome.Fix(GeoFix(52.37, 4.89, isLive = false)), outcome)
    }

    @Test
    fun `seeded fix older than two minutes is no location`() = runTest {
        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 120_001L), isLive = false))

        assertEquals(LocationOutcome.Failure(PortFailure.NO_LOCATION), service.currentFix())
    }

    @Test
    fun `clockless seeded fix is rejected while a clockless live fix is served`() = runTest {
        val clockless = Location("gps").apply {
            latitude = 52.37
            longitude = 4.89
            elapsedRealtimeNanos = 0L
            time = 0L
        }

        setFix(TrackingService.LocationFix(location = clockless, isLive = false))
        assertEquals(LocationOutcome.Failure(PortFailure.NO_LOCATION), service.currentFix())

        setFix(TrackingService.LocationFix(location = clockless, isLive = true))
        assertEquals(LocationOutcome.Fix(GeoFix(52.37, 4.89, isLive = true)), service.currentFix())
    }

    @Test
    fun `live fix with out of range coordinates is still no location`() = runTest {
        val invalid = Location("gps").apply {
            latitude = 91.0
            longitude = 4.89
            elapsedRealtimeNanos = (nowMs - 1_000L) * 1_000_000L
        }
        setFix(TrackingService.LocationFix(location = invalid, isLive = true))

        assertEquals(LocationOutcome.Failure(PortFailure.NO_LOCATION), service.currentFix())
    }

    @Test
    fun `gate description names the refusing gate for each missing-fix shape`() {
        // N3: the log line a missing position produces must say which gate refused
        // the fix, so an on-car log shows why there is no location.
        assertEquals("no position fix cached", describeFixGate(nowMs))

        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 180_000L), isLive = false))
        assertEquals("seeded fix age 180s exceeds 120s", describeFixGate(nowMs))

        val clockless = Location("gps").apply {
            latitude = 52.37
            longitude = 4.89
            elapsedRealtimeNanos = 0L
            time = 0L
        }
        setFix(TrackingService.LocationFix(location = clockless, isLive = false))
        assertEquals("seeded fix age unknown exceeds 120s", describeFixGate(nowMs))

        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 3_600_000L), isLive = true))
        assertEquals("live fix cached but not served", describeFixGate(nowMs))
    }

    @Test
    fun `refused fixes are logged with their gate`() = runTest {
        ShadowLog.clear()
        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 180_000L), isLive = false))
        assertEquals(LocationOutcome.Failure(PortFailure.NO_LOCATION), service.currentFix())
        val lines = ShadowLog.getLogsForTag("LocationService").map { it.msg }
        assertTrue(
            "the stale-seed refusal names its gate: $lines",
            lines.contains("fix refused: seeded fix age 180s exceeds 120s"),
        )

        ShadowLog.clear()
        val refusing = LocationService().apply {
            elapsedRealtimeMs = { nowMs }
            fixProvider = { GeoFix(Double.NaN, 4.89) }
        }
        assertEquals(LocationOutcome.Failure(PortFailure.NO_LOCATION), refusing.currentFix())
        val invalidLines = ShadowLog.getLogsForTag("LocationService").map { it.msg }
        assertTrue(
            "the invalid-coordinates refusal is logged: $invalidLines",
            invalidLines.contains("fix refused: coordinates not finite or out of range"),
        )
    }

    @Test
    fun `a throwing fix provider is a failed outcome`() = runTest {
        val throwing = LocationService().apply {
            fixProvider = { throw IllegalStateException("cache unreadable") }
        }

        assertEquals(LocationOutcome.Failure(PortFailure.FAILED), throwing.currentFix())
    }

    @Test
    fun `non finite and out of range fix coordinates are no location`() = runTest {
        val invalidFixes = listOf(
            GeoFix(Double.NaN, 4.89),
            GeoFix(Double.POSITIVE_INFINITY, 4.89),
            GeoFix(52.37, Double.NaN),
            GeoFix(52.37, Double.NEGATIVE_INFINITY),
            GeoFix(52.37, 181.0),
            GeoFix(52.37, -181.0),
        )
        invalidFixes.forEach { fix ->
            val refusing = LocationService().apply { fixProvider = { fix } }
            assertEquals("fix=$fix", LocationOutcome.Failure(PortFailure.NO_LOCATION), refusing.currentFix())
        }

        val edge = LocationService().apply { fixProvider = { GeoFix(-90.0, 180.0) } }
        assertEquals(LocationOutcome.Fix(GeoFix(-90.0, 180.0)), edge.currentFix())
    }

    @Test
    fun `travel time refuses a stale seeded origin and accepts a live old one`() = runTest {
        val travel = mockk<PlaceTravelTime>()
        var capturedOrigin: RouteAnchor? = null
        coEvery { travel.estimate(any(), any(), any()) } coAnswers {
            capturedOrigin = firstArg()
            TravelEstimate(seconds = 900, meters = 12_000, basis = TravelBasis.TRAFFIC_AWARE)
        }
        val assessor = mockk<RangeAssessor>()
        coEvery { assessor.forDistance(any()) } returns null
        val settings = mockk<AssistantSettings>()
        coEvery { settings.googleMapsApiKey() } returns ""
        val travelTime = TravelTimeService(
            service, mockk(), travel, assessor, settings,
            FakePhoneTimeSource.of({ nowMs }, ZoneId.of("Europe/Amsterdam")),
        )
        val request = TravelTimeRequest(RouteDestination.Coordinates(52.0, 5.1, "Somewhere"))

        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 3_600_000L), isLive = false))
        assertEquals(
            TravelTimeOutcome.Failure(PortFailure.NO_LOCATION),
            travelTime.estimate(request),
        )
        coVerify(exactly = 0) { travel.estimate(any(), any(), any()) }

        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 3_600_000L), isLive = true))
        val outcome = travelTime.estimate(request)
        assertTrue("live old fix anchors the estimate: $outcome", outcome is TravelTimeOutcome.Estimate)
        assertEquals(15, (outcome as TravelTimeOutcome.Estimate).estimate.minutes)
        assertEquals("travel estimate runs from the live fix, not just any origin", RouteAnchor(52.37, 4.89), capturedOrigin)
    }

    @Test
    fun `weather here refuses a stale seeded fix and serves a live old one`() = runTest {
        val client = mockk<WeatherClient>()
        var forecastLat: Double? = null
        coEvery { client.forecast(any(), any(), any()) } coAnswers {
            forecastLat = firstArg()
            Result.success(FORECAST_JSON)
        }
        val settings = mockk<AssistantSettings>()
        every { settings.voiceLanguage() } returns VoiceLanguage.EN
        val places = mockk<PlaceRepository>()
        coEvery { places.getAllSnapshot() } returns emptyList()
        val weather = WeatherService(
            WeatherSources(
                client,
                service,
                FakeRouteStatusPort(),
                FakeMemoryPort(),
                mockk<SavedPlacesPort>(relaxed = true),
                places,
                settings,
            ),
        ).apply { nowMs = { this@LocationServiceLivenessTest.nowMs } }

        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 180_000L), isLive = false))
        assertEquals(
            WeatherOutcome.Failure(PortFailure.NO_LOCATION),
            weather.report(WeatherRequest(where = "here")),
        )
        coVerify(exactly = 0) { client.forecast(any(), any(), any()) }

        setFix(TrackingService.LocationFix(location = fixAt(ageMs = 3_600_000L), isLive = true))
        val outcome = weather.report(WeatherRequest(where = "here"))
        assertTrue("live old fix serves weather here: $outcome", outcome is WeatherOutcome.Found)
        assertEquals(52.37, forecastLat ?: Double.NaN, 1e-9)
        assertFalse((outcome as WeatherOutcome.Found).report.location.isBlank())
    }

    /**
     * Test-only write path for `lastLocationFix`, whose production setter is private; the
     * same reflection seam [com.bydmate.app.agent.place.TrackingLocationSourceTest] uses.
     */
    private fun setFix(fix: TrackingService.LocationFix?) {
        val field = TrackingService::class.java.getDeclaredField("lastLocationFix")
        field.isAccessible = true
        field.set(null, fix)
        check(TrackingService.lastLocationFix == fix) { "lastLocationFix did not stick" }
    }

    private fun fixAt(ageMs: Long): Location = Location("gps").apply {
        latitude = 52.37
        longitude = 4.89
        elapsedRealtimeNanos = (nowMs - ageMs) * 1_000_000L
    }

    private companion object {
        const val FORECAST_JSON =
            """{"now":{"temp_c":7.5,"text":"overcast","feels_c":6.0,"wind_ms":4.2,"humidity":81,"precip_prob":20},""" +
                """"days":[{"date":"2026-12-20","text":"today","min_c":5.0,"max_c":9.0,"precip_prob":20}]}"""
    }
}
