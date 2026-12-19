package com.bydmate.app.assistant.services

import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.place.TravelBasis
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.agent.place.PlaceDetailsResolver
import com.bydmate.app.agent.place.PlaceLookupResult
import com.bydmate.app.agent.place.PlaceTravelTime
import com.bydmate.app.agent.place.TravelEstimate
import com.bydmate.app.agent.poi.DetourBasis
import com.bydmate.app.agent.poi.PoiBackendResolver
import com.bydmate.app.agent.poi.PoiCandidate
import com.bydmate.app.agent.poi.PoiKind
import com.bydmate.app.agent.poi.PoiSearchResult
import com.bydmate.app.agent.poi.RankedPoi
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.PlaceDetailsOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsRequest
import com.bydmate.app.assistant.ports.PlaceNear
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlaceSearchService] over mocked leaves (P3-U2): ordering (nearest first, closed last),
 * detour-budget filtering for route searches, anchor-aware `details()`, typed failures and
 * the travel-enrichment honesty rule (minutes only when measured).
 */
class PlaceSearchServiceTest {

    private val car = RouteAnchor(52.0, 5.0)

    @Suppress("LongParameterList") // test factory: every field is a scenario knob
    private fun place(
        name: String,
        lat: Double,
        lon: Double,
        id: String = name,
        hours: String? = null,
        phone: String? = "+31 20 555 0100",
        address: String? = "Street 1",
    ) = PlaceDetails(
        name = name,
        address = address,
        lat = lat,
        lon = lon,
        hoursToday = hours,
        id = id,
        phone = phone,
    )

    private class Fixture {
        val resolver: PlaceDetailsResolver = mockk()
        val travel: PlaceTravelTime = mockk()
        val poi: PoiBackendResolver = mockk()
        val geocoder: WeatherClient = mockk()
        val settings: AssistantSettings = mockk()
        val navigation = NavigationStateStore()
        var fix: RouteAnchor? = RouteAnchor(52.0, 5.0)
        val location = object : CurrentLocationSource {
            override fun current(): RouteAnchor? = fix
        }
        val service = PlaceSearchService(
            resolver = resolver,
            travel = travel,
            poiBackend = poi,
            location = location,
            navigation = navigation,
            geocoder = geocoder,
            settings = settings,
        ).apply {
            nowMs = { NOW_MS }
            nowMinutes = { 20 * 60 }
        }

        init {
            every { settings.voiceLanguage() } returns VoiceLanguage.EN
            coEvery { settings.googleMapsApiKey() } returns ""
            coEvery { poi.search(any(), any()) } returns PoiSearchResult.NoCandidates
            // Default: travel unmeasured, so a single match carries no invented minutes.
            coEvery { travel.estimate(any(), any(), any()) } returns
                TravelEstimate(seconds = null, meters = null, basis = TravelBasis.DISTANCE_UNKNOWN)
        }

        fun lookupReturns(places: List<PlaceDetails>, source: String = "google") {
            coEvery {
                resolver.lookup(query = any(), city = any(), location = any(), language = any())
            } returns PlaceLookupResult.Found(source, places)
        }

        fun setRoute(destinationLat: Double, destinationLon: Double, waypoints: List<String> = emptyList()) {
            navigation.set(
                NavigationStateStore.Route(
                    providerId = "google",
                    destination = "Destination label",
                    waypoints = waypoints,
                    startedAtMs = NOW_MS,
                    destinationLat = destinationLat,
                    destinationLon = destinationLon,
                ),
            )
        }

        companion object {
            const val NOW_MS = 1_700_000_000_000L
        }
    }

    @Test
    fun `here search without a live fix fails with no_location`() = runTest {
        val f = Fixture()
        f.fix = null

        val outcome = f.service.search(PlaceSearchRequest(query = "pharmacy"))

        assertEquals(PlaceSearchOutcome.Failure(PortFailure.NO_LOCATION), outcome)
    }

    @Test
    fun `here search orders nearest first and closed places last`() = runTest {
        val f = Fixture()
        f.lookupReturns(
            listOf(
                place("Far open", 52.0, 5.10, hours = "08:00-23:00"),
                place("Near closed", 52.0, 5.01, hours = "08:00-18:00"),
                place("Mid open", 52.0, 5.05, hours = "08:00-23:00"),
            ),
        )

        val outcome = f.service.search(PlaceSearchRequest(query = "supermarket")) as PlaceSearchOutcome.Matches

        assertEquals(
            listOf("Mid open", "Far open", "Near closed"),
            outcome.places.map { it.name },
        )
        assertEquals(3, outcome.totalFound)
    }

    @Test
    fun `open_now keeps only places known to be open`() = runTest {
        val f = Fixture()
        f.lookupReturns(
            listOf(
                place("Open one", 52.0, 5.01, hours = "08:00-23:00"),
                place("Closed one", 52.0, 5.02, hours = "08:00-18:00"),
                place("Unknown hours", 52.0, 5.03, hours = null),
            ),
        )

        val outcome = f.service.search(
            PlaceSearchRequest(query = "supermarket", openNow = true),
        ) as PlaceSearchOutcome.Matches

        assertEquals(listOf("Open one"), outcome.places.map { it.name })
    }

    @Test
    fun `single match gains measured travel minutes only`() = runTest {
        val f = Fixture()
        f.lookupReturns(listOf(place("Only shop", 52.0, 5.02)))
        coEvery { f.travel.estimate(any(), any(), any()) } returns
            TravelEstimate(seconds = 600, meters = 3000, basis = TravelBasis.ESTIMATE)

        val measured = f.service.search(PlaceSearchRequest(query = "shop")) as PlaceSearchOutcome.Matches
        assertEquals(10, measured.places.single().travelMin)

        coEvery { f.travel.estimate(any(), any(), any()) } returns
            TravelEstimate(seconds = null, meters = null, basis = TravelBasis.DISTANCE_UNKNOWN)
        val unmeasured = f.service.search(PlaceSearchRequest(query = "shop")) as PlaceSearchOutcome.Matches
        assertEquals(
            "an unmeasured estimate must never invent minutes",
            null,
            unmeasured.places.single().travelMin,
        )
    }

    @Test
    fun `resolver failures map to typed port failures`() = runTest {
        val f = Fixture()
        val cases = mapOf(
            "key_missing" to PortFailure.KEY_MISSING,
            "timeout" to PortFailure.TIMEOUT,
            "whatever" to PortFailure.FAILED,
        )
        for ((status, expected) in cases) {
            coEvery {
                f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
            } returns PlaceLookupResult.Failed(status, "hint")
            val outcome = f.service.search(PlaceSearchRequest(query = "shop"))
            assertEquals("status $status", PlaceSearchOutcome.Failure(expected), outcome)
        }
    }

    @Test
    fun `slow backend fails with timeout instead of hanging`() = runTest {
        val f = Fixture()
        coEvery {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        } coAnswers {
            delay(60_000)
            PlaceLookupResult.Found("google", emptyList())
        }

        val outcome = f.service.search(PlaceSearchRequest(query = "shop"))

        assertEquals(PlaceSearchOutcome.Failure(PortFailure.TIMEOUT), outcome)
    }

    @Test
    fun `route search for a named place keeps only places inside the detour budget`() = runTest {
        val f = Fixture()
        f.setRoute(destinationLat = 52.0, destinationLon = 5.10)
        f.lookupReturns(
            listOf(
                place("On route", 52.0, 5.05),
                place("Far north", 52.20, 5.05),
            ),
        )

        val outcome = f.service.search(
            PlaceSearchRequest(query = "Albert Heijn", near = PlaceNear.ROUTE),
        ) as PlaceSearchOutcome.Matches

        assertEquals(listOf("On route"), outcome.places.map { it.name })
        assertTrue(outcome.places.single().detourMin != null)
    }

    @Test
    fun `route search without a tracked route fails with no_route`() = runTest {
        val f = Fixture()

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        )

        assertEquals(PlaceSearchOutcome.Failure(PortFailure.NO_ROUTE), outcome)
    }

    @Test
    fun `route category search ranks by detour through the POI backend`() = runTest {
        val f = Fixture()
        f.setRoute(destinationLat = 52.0, destinationLon = 5.10)
        val near = PoiCandidate(
            id = "p-near", name = "Pharmacy Near", kind = PoiKind.PHARMACY,
            lat = 52.0, lon = 5.04, openingHours = "08:00-23:00",
        )
        val far = PoiCandidate(
            id = "p-far", name = "Pharmacy Far", kind = PoiKind.PHARMACY,
            lat = 52.0, lon = 5.06, openingHours = "08:00-23:00",
        )
        coEvery { f.poi.search(any(), any()) } returns PoiSearchResult.Found(
            ranked = listOf(
                RankedPoi(far, detourMeters = 2000, progressFraction = 0.6, basis = DetourBasis.ESTIMATE),
                RankedPoi(near, detourMeters = 500, progressFraction = 0.4, basis = DetourBasis.ESTIMATE),
            ),
            basis = DetourBasis.ESTIMATE,
            source = "osm",
        )

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        ) as PlaceSearchOutcome.Matches

        assertEquals(listOf("Pharmacy Near", "Pharmacy Far"), outcome.places.map { it.name })
        assertEquals("osm", outcome.backend)
    }

    @Test
    fun `area search anchors at the geocoded area and reports unknown area as not_found`() = runTest {
        val f = Fixture()
        coEvery { f.geocoder.geocode("Harlem", any()) } returns
            Result.success(WeatherClient.GeoPoint(52.38, 4.64, "Harlem"))
        f.lookupReturns(listOf(place("Area shop", 52.38, 4.65)))

        val found = f.service.search(
            PlaceSearchRequest(query = "shop", area = "Harlem"),
        ) as PlaceSearchOutcome.Matches
        assertEquals(listOf("Area shop"), found.places.map { it.name })

        coEvery { f.geocoder.geocode("Nowhere", any()) } returns
            Result.failure(WeatherClient.UserError("not found"))
        val missing = f.service.search(PlaceSearchRequest(query = "shop", area = "Nowhere"))
        assertEquals(PlaceSearchOutcome.Failure(PortFailure.NOT_FOUND), missing)
    }

    // --- details() ---

    @Test
    fun `details prefers the provider id match over another same-named result`() = runTest {
        val f = Fixture()
        f.lookupReturns(
            listOf(
                place("Cafe", 52.0, 5.01, id = "other", phone = "+31 111"),
                place("Cafe", 52.0, 5.02, id = "target", phone = "+31 222"),
            ),
        )

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "target", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals("target", outcome.place.providerId)
        assertEquals("+31 222", outcome.place.phone)
    }

    @Test
    fun `details with several same-named results and no provider match is not_found`() = runTest {
        val f = Fixture()
        f.lookupReturns(
            listOf(
                place("Cafe", 52.0, 5.01, id = "a"),
                place("Cafe", 52.0, 5.02, id = "b"),
            ),
        )

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "gone", name = "Cafe"),
        )

        assertEquals(
            "an ambiguous refresh must not hand back another branch",
            PlaceDetailsOutcome.Failure(PortFailure.NOT_FOUND),
            outcome,
        )
    }

    @Test
    fun `details anchors the lookup at the stored coordinates of an area-search match`() = runTest {
        val f = Fixture()
        var captured: RouteAnchor? = null
        coEvery {
            f.resolver.lookup(
                query = any(),
                city = any(),
                location = any(),
                language = any(),
            )
        } coAnswers {
            captured = thirdArg<RouteAnchor?>()
            PlaceLookupResult.Found(
                "google",
                listOf(place("Cafe", 51.9, 4.5, id = "target")),
            )
        }

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "target", name = "Cafe", lat = 51.9, lon = 4.5),
        )

        assertTrue(outcome is PlaceDetailsOutcome.Found)
        assertEquals(RouteAnchor(51.9, 4.5), captured)
    }

    @Test
    fun `details ignores out-of-range stored coordinates and anchors at the car`() = runTest {
        val f = Fixture()
        var captured: RouteAnchor? = null
        coEvery {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        } coAnswers {
            captured = thirdArg<RouteAnchor?>()
            PlaceLookupResult.Found("google", listOf(place("Cafe", 52.0, 5.0, id = "target")))
        }

        f.service.details(
            PlaceDetailsRequest(providerId = "target", name = "Cafe", lat = 91.0, lon = 4.5),
        )

        assertEquals(car, captured)
    }

    @Test
    fun `details without a live fix and without stored coordinates still resolves`() = runTest {
        val f = Fixture()
        f.fix = null
        f.lookupReturns(listOf(place("Cafe", 52.0, 5.0, id = "target")))

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "target", name = "Cafe"),
        )

        val found = outcome as PlaceDetailsOutcome.Found
        assertEquals(null, found.place.distanceKm)
    }

    // --- Opening hours reader (pure helper) ---

    @Test
    fun `zero-length hours range is unknown never open`() {
        val state = PlaceOpeningHours.read("09:00-09:00", nowMinutes = 10 * 60)
        assertEquals(null, state.openNow)
    }

    @Test
    fun `wrapping hours range is open late evening and closed after midnight wrap`() {
        val late = PlaceOpeningHours.read("22:00-02:00", nowMinutes = 23 * 60)
        assertEquals(true, late.openNow)
        val after = PlaceOpeningHours.read("22:00-02:00", nowMinutes = 3 * 60)
        assertEquals(false, after.openNow)
        assertEquals("22:00", after.opensAt)
    }

    @Test
    fun `closing time is reported while open`() {
        val state = PlaceOpeningHours.read("08:00-18:00", nowMinutes = 17 * 60)
        assertEquals(true, state.openNow)
        assertEquals("18:00", state.closesAt)
    }
}
