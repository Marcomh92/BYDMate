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
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavRouteFacts
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shared car anchor, place factory and [Fixture] for both test classes in this file. */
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
    val geocodeChain: GeocodeChain = mockk()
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
        geocodeChain = geocodeChain,
        settings = settings,
    ).apply {
        nowMs = { NOW_MS }
        nowMinutes = { 20 * 60 }
    }

    init {
        every { settings.voiceLanguage() } returns VoiceLanguage.EN
        coEvery { settings.googleMapsApiKey() } returns ""
        coEvery { poi.search(any(), any()) } returns PoiSearchResult.NoCandidates
        // Default: the chain resolves nothing, so text destinations stay unanchored.
        coEvery { geocodeChain.anchor(any()) } returns null
        // Default: no direct Brave ref read, so details() exercises the search fallback path.
        coEvery { resolver.braveRefDetails(any()) } returns null
        // Default: travel unmeasured, so a single match carries no invented minutes.
        coEvery { travel.estimate(any(), any(), any()) } returns
            TravelEstimate(seconds = null, meters = null, basis = TravelBasis.DISTANCE_UNKNOWN)
    }

    /** Anchor (location argument) of the most recent lookup; fallback tests pin it. */
    var capturedLocation: RouteAnchor? = null

    fun lookupReturns(places: List<PlaceDetails>, source: String = "google") {
        coEvery {
            resolver.lookup(query = any(), city = any(), location = any(), language = any())
        } coAnswers {
            capturedLocation = thirdArg<RouteAnchor?>()
            PlaceLookupResult.Found(source, places)
        }
    }

    /** Stores a route whose destination is unresolved text (no coordinates committed). */
    fun setTextRoute(destination: String, waypoints: List<String> = emptyList()) {
        navigation.set(
            NavigationStateStore.Route(
                providerId = "google",
                destination = destination,
                waypoints = waypoints,
                startedAtMs = NOW_MS,
            ),
        )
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

/**
 * [PlaceSearchService] over mocked leaves (P3-U2): ordering (nearest first, closed last),
 * detour-budget filtering for route searches, anchor-aware `details()`, typed failures and
 * the travel-enrichment honesty rule (minutes only when measured).
 *
 * Split for detekt LargeClass: the main search matrix (here/route/destination modes, N1
 * `searchRoute` resolution, fallback hints, budget arithmetic) lives here; the details(),
 * POI-category/area-mode and opening-hours tests are in [PlaceSearchServiceDetailsTest].
 */
class PlaceSearchServiceTest {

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
        assertNull("an honored corridor search carries no fallback hint", outcome.hint)
    }

    @Test
    fun `route search without a tracked route fails with no_route`() = runTest {
        val f = Fixture()

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        )

        assertEquals(PlaceSearchOutcome.Failure(PortFailure.NO_ROUTE), outcome)
    }

    // --- N1: searchRoute resolution (store, hub with/without destination, none) ---

    @Test
    fun `searchRoute prefers the stored route over hub evidence`() {
        NavGuidanceHub.reset()
        try {
            val navigation = NavigationStateStore()
            val stored = NavigationStateStore.Route(
                providerId = "google",
                destination = "Stored destination",
                waypoints = listOf("Stored stop"),
                startedAtMs = Fixture.NOW_MS,
            )
            navigation.set(stored)
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(destination = "Hub destination", remainingTimeSec = 600),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = Fixture.NOW_MS,
            )

            assertEquals(SearchRoute.Known(stored), navigation.searchRoute(Fixture.NOW_MS))
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `searchRoute builds a known route from hub facts with a destination`() {
        NavGuidanceHub.reset()
        try {
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(destination = "Hub destination", remainingTimeSec = 600),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = Fixture.NOW_MS,
            )

            val found = NavigationStateStore().searchRoute(Fixture.NOW_MS) as SearchRoute.Known

            assertEquals("Hub destination", found.route.destination)
            assertEquals("navdata", found.route.providerId)
            assertTrue("a hub-only route carries no stops", found.route.waypoints.isEmpty())
            assertEquals(Fixture.NOW_MS, found.route.startedAtMs)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `searchRoute is hub-destination-unknown while guidance carries no destination`() {
        NavGuidanceHub.reset()
        try {
            NavGuidanceHub.updateGoogle(
                NavGuidance(maneuverGaode = 2, etaSeconds = 600, totalDistMeters = 5_000),
                nowMs = Fixture.NOW_MS,
            )

            assertEquals(
                SearchRoute.HubDestinationUnknown,
                NavigationStateStore().searchRoute(Fixture.NOW_MS),
            )
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `searchRoute is none without a stored route or hub evidence`() {
        NavGuidanceHub.reset()
        try {
            assertEquals(SearchRoute.None, NavigationStateStore().searchRoute(Fixture.NOW_MS))
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `searchRoute serves the remembered hub route stale within ten minutes, none beyond`() {
        NavGuidanceHub.reset()
        try {
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(destination = "Hub destination", remainingTimeSec = 600),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = Fixture.NOW_MS,
            )
            val navigation = NavigationStateStore()

            val stale = navigation.searchRoute(Fixture.NOW_MS + 180_000L) as SearchRoute.Known
            assertEquals("Hub destination", stale.route.destination)

            assertEquals(
                SearchRoute.None,
                navigation.searchRoute(Fixture.NOW_MS + NavGuidanceHub.STALE_ROUTE_MS + 1),
            )
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `searchRoute does not hide a stored route past the four hour ceiling`() {
        // T2: no four-hour cut in the readers; the end watcher owns the ceiling.
        val navigation = NavigationStateStore()
        val stored = NavigationStateStore.Route(
            providerId = "google",
            destination = "Stored destination",
            waypoints = emptyList(),
            startedAtMs = Fixture.NOW_MS - NavigationStateStore.MAX_ROUTE_AGE_MS - 1,
        )
        navigation.set(stored)

        assertEquals(SearchRoute.Known(stored), navigation.searchRoute(Fixture.NOW_MS))
    }

    @Test
    fun `hub-only route with a destination is searchable along its corridor`() = runTest {
        NavGuidanceHub.reset()
        try {
            val f = Fixture()
            NavGuidanceHub.updateRouteFacts(
                NavRouteFacts(destination = "Hub destination street", remainingTimeSec = 600),
                NavGuidanceHub.GuidanceFamily.GOOGLE,
                nowMs = Fixture.NOW_MS,
            )
            coEvery { f.geocodeChain.anchor("Hub destination street") } returns RouteAnchor(52.0, 5.10)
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
            assertNull("an honored corridor search carries no fallback hint", outcome.hint)
            assertEquals(52.0, f.capturedLocation?.lat ?: -1.0, 1e-9)
            assertEquals(5.05, f.capturedLocation?.lon ?: -1.0, 1e-9)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `hub-only route without a destination searches near the car with the honest hint`() = runTest {
        NavGuidanceHub.reset()
        try {
            val f = Fixture()
            NavGuidanceHub.updateGoogle(
                NavGuidance(maneuverGaode = 2, etaSeconds = 600, totalDistMeters = 5_000),
                nowMs = Fixture.NOW_MS,
            )
            f.lookupReturns(listOf(place("Near car", 52.0, 5.01)))

            val outcome = f.service.search(
                PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
            ) as PlaceSearchOutcome.Matches

            assertEquals(listOf("Near car"), outcome.places.map { it.name })
            assertEquals(HUB_DESTINATION_UNKNOWN_HINT, outcome.hint)
            assertEquals("the lookup anchors at the car the hint names", car, f.capturedLocation)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `route search with a stored route releases no_route and falls back to the destination`() = runTest {
        // No live fix and a single destination point: no corridor can be built (a chain needs
        // two points), so the search anchors at the destination with an honest hint instead
        // of claiming there is no route (A9).
        val f = Fixture()
        f.fix = null
        f.setRoute(destinationLat = 52.0, destinationLon = 5.10)
        f.lookupReturns(listOf(place("Near destination", 52.0, 5.09)))

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        ) as PlaceSearchOutcome.Matches

        assertEquals(listOf("Near destination"), outcome.places.map { it.name })
        assertEquals(PlaceSearchService.ROUTE_FALLBACK_DESTINATION_HINT, outcome.hint)
        assertNull("fallback results carry no detour ranking", outcome.places.single().detourMin)
        assertEquals(
            "the lookup must anchor at the destination the hint names",
            RouteAnchor(52.0, 5.10),
            f.capturedLocation,
        )
    }

    @Test
    fun `route search falls back to the car when the destination cannot be resolved`() = runTest {
        val f = Fixture()
        f.setTextRoute("Unresolvable text destination")
        f.lookupReturns(listOf(place("Near car", 52.0, 5.01)))

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        ) as PlaceSearchOutcome.Matches

        assertEquals(PlaceSearchService.ROUTE_FALLBACK_CAR_HINT, outcome.hint)
        assertNull(outcome.places.single().detourMin)
        assertEquals(
            "the lookup must anchor at the car the hint names",
            car,
            f.capturedLocation,
        )
    }

    @Test
    fun `route search with a stored route but no destination point and no fix fails no_location`() = runTest {
        val f = Fixture()
        f.fix = null
        f.setTextRoute("Unresolvable text destination")

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        )

        assertEquals(
            "a stored route must never be reported as no_route (A9)",
            PlaceSearchOutcome.Failure(PortFailure.NO_LOCATION),
            outcome,
        )
    }

    @Test
    fun `text destination is re-geocoded once through the geocode chain and never the weather client`() = runTest {
        // No live fix: the single resolved destination point cannot form a corridor, so the
        // fallback destination hint applies; the point must come from GeocodeChain.anchor
        // exactly once and the area-only WeatherClient must stay untouched (A9).
        val f = Fixture()
        f.fix = null
        f.setTextRoute("Text destination street")
        coEvery { f.geocodeChain.anchor("Text destination street") } returns RouteAnchor(52.0, 5.10)
        f.lookupReturns(listOf(place("Near destination", 52.0, 5.09)))

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        ) as PlaceSearchOutcome.Matches

        assertEquals(PlaceSearchService.ROUTE_FALLBACK_DESTINATION_HINT, outcome.hint)
        assertEquals(
            "the re-geocoded point must be the lookup anchor",
            RouteAnchor(52.0, 5.10),
            f.capturedLocation,
        )
        coVerify(exactly = 1) { f.geocodeChain.anchor("Text destination street") }
        coVerify(exactly = 0) { f.geocoder.geocode(any(), any()) }
    }

    @Test
    fun `destination search with stored coordinates needs no geocoding and carries no hint`() = runTest {
        val f = Fixture()
        f.fix = null
        f.setRoute(destinationLat = 52.0, destinationLon = 5.10)
        f.lookupReturns(listOf(place("At destination", 52.0, 5.09)))

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.DESTINATION),
        ) as PlaceSearchOutcome.Matches

        assertNull(outcome.hint)
        assertEquals(RouteAnchor(52.0, 5.10), f.capturedLocation)
        coVerify(exactly = 0) { f.geocodeChain.anchor(any()) }
    }

    @Test
    fun `destination search parses lat lon destination text without geocoding`() = runTest {
        val f = Fixture()
        f.fix = null
        f.setTextRoute("52.0,5.1")
        f.lookupReturns(listOf(place("At destination", 52.0, 5.09)))

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.DESTINATION),
        ) as PlaceSearchOutcome.Matches

        assertNull(outcome.hint)
        assertEquals(
            "the parsed lat,lon text is the lookup anchor",
            RouteAnchor(52.0, 5.1),
            f.capturedLocation,
        )
        coVerify(exactly = 0) { f.geocodeChain.anchor(any()) }
    }

    @Test
    fun `destination search falls back to the car with a hint when the destination is unknown`() = runTest {
        val f = Fixture()
        f.setTextRoute("Unresolvable text destination")
        f.lookupReturns(listOf(place("Near car", 52.0, 5.01)))

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.DESTINATION),
        ) as PlaceSearchOutcome.Matches

        assertEquals(PlaceSearchService.DESTINATION_FALLBACK_CAR_HINT, outcome.hint)
        assertEquals("the lookup must anchor at the car the hint names", car, f.capturedLocation)
    }

    @Test
    fun `destination search without a destination point and without a fix fails no_location`() = runTest {
        val f = Fixture()
        f.fix = null
        f.setTextRoute("Unresolvable text destination")

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.DESTINATION),
        )

        assertEquals(PlaceSearchOutcome.Failure(PortFailure.NO_LOCATION), outcome)
    }

    @Test
    fun `empty fallback results keep the hint null`() = runTest {
        val f = Fixture()
        f.setTextRoute("Unresolvable text destination")
        f.lookupReturns(emptyList())

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        ) as PlaceSearchOutcome.Matches

        assertTrue(outcome.places.isEmpty())
        assertNull("an empty fallback must not contradict the not-found hint", outcome.hint)
    }

    @Test
    fun `anchor resolution timeout falls back to the car instead of consuming the tool budget`() = runTest {
        // The chain stalls past the 3 s anchor budget; the search must still run near the
        // car with a workable backend window, not time out (A9 budget arithmetic).
        val f = Fixture()
        f.setTextRoute("Slow text destination")
        coEvery { f.geocodeChain.anchor(any()) } coAnswers {
            delay(10_000)
            RouteAnchor(52.0, 5.10)
        }
        f.lookupReturns(listOf(place("Near car", 52.0, 5.01)))

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        ) as PlaceSearchOutcome.Matches

        assertEquals(PlaceSearchService.ROUTE_FALLBACK_CAR_HINT, outcome.hint)
        coVerify(exactly = 1) { f.geocodeChain.anchor(any()) }
    }

    @Test
    fun `backend lookup window shrinks by the elapsed context resolution`() = runTest {
        // Context resolution already spent 3 s of the 8 s search window, so the lookup gets
        // 5 s: a 5.5 s backend times out while a 4 s backend still answers inside budget.
        val f = Fixture()
        var monotonicCalls = 0
        f.service.monotonicMs = {
            monotonicCalls++
            if (monotonicCalls == 1) 0L else 3_000L
        }
        f.lookupReturns(listOf(place("Near car", 52.0, 5.01)))
        coEvery {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        } coAnswers {
            delay(5_500)
            PlaceLookupResult.Found("google", listOf(place("Near car", 52.0, 5.01)))
        }

        val timedOut = f.service.search(PlaceSearchRequest(query = "shop"))
        assertEquals(PlaceSearchOutcome.Failure(PortFailure.TIMEOUT), timedOut)

        monotonicCalls = 0
        coEvery {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        } coAnswers {
            delay(4_000)
            PlaceLookupResult.Found("google", listOf(place("Near car", 52.0, 5.01)))
        }
        val answered = f.service.search(PlaceSearchRequest(query = "shop"))
        assertTrue(answered is PlaceSearchOutcome.Matches)
    }

    @Test
    fun `lookup window is floored at one second and negative elapsed is clamped to zero`() = runTest {
        // MIN_FETCH_BUDGET_MS floor: context resolution spent MORE than the 8 s search
        // window, so the lookup still gets exactly 1 s — a 0.9 s backend answers, a
        // 1.1 s backend times out. Negative-elapsed clamp: a jittered monotonic seam
        // reporting -5 s elapsed must clamp to 0 (budget 8 s), so a 9 s backend times
        // out instead of slipping past the 10 s tool budget arithmetic.
        val f = Fixture()
        var elapsed = 9_000L
        var monotonicCalls = 0
        f.service.monotonicMs = {
            monotonicCalls++
            if (monotonicCalls == 1) 0L else elapsed
        }
        fun stubDelay(ms: Long) {
            coEvery {
                f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
            } coAnswers {
                delay(ms)
                PlaceLookupResult.Found("google", listOf(place("Near car", 52.0, 5.01)))
            }
        }

        stubDelay(900)
        assertTrue(
            "a sub-second backend still answers at the floor",
            f.service.search(PlaceSearchRequest(query = "shop")) is PlaceSearchOutcome.Matches,
        )

        monotonicCalls = 0
        stubDelay(1_100)
        assertEquals(
            PlaceSearchOutcome.Failure(PortFailure.TIMEOUT),
            f.service.search(PlaceSearchRequest(query = "shop")),
        )

        elapsed = -5_000L
        monotonicCalls = 0
        stubDelay(9_000)
        assertEquals(
            "negative elapsed must clamp to zero, leaving an 8 s window",
            PlaceSearchOutcome.Failure(PortFailure.TIMEOUT),
            f.service.search(PlaceSearchRequest(query = "shop")),
        )
    }

}

/**
 * The details() refresh path, the POI-backend route-category and area search modes, the
 * Brave phone enrichment cases (search and details), and the pure opening-hours reader —
 * split out of [PlaceSearchServiceTest] so neither class trips detekt LargeClass. Uses the
 * same top-level [Fixture] and place factory.
 */
class PlaceSearchServiceDetailsTest {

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

    // --- Brave phone enrichment (D5.2): search and details ---
    // Search-side cases live here with the other search-mode tests so neither class in this
    // file grows past the detekt LargeClass threshold.

    @Test
    fun `single brave match without a phone is enriched by provider id`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:abc", phone = null)),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone("brave:abc") } returns "  +31 20 555 0999  "

        val outcome = f.service.search(PlaceSearchRequest(query = "cafe")) as PlaceSearchOutcome.Matches

        assertEquals("+31 20 555 0999", outcome.places.single().phone)
        coVerify(exactly = 1) { f.resolver.bravePhone("brave:abc") }
    }

    @Test
    fun `brave enrichment is skipped when the phone is present and a dutch number survives unchanged`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:abc", phone = " 06 12345678 ")),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone(any()) } returns "+31 20 555 9999"

        val outcome = f.service.search(PlaceSearchRequest(query = "cafe")) as PlaceSearchOutcome.Matches

        assertEquals("06 12345678", outcome.places.single().phone)
        coVerify(exactly = 0) { f.resolver.bravePhone(any()) }
    }

    @Test
    fun `brave enrichment is skipped for a non brave single match`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "google:abc", phone = null)),
            source = "google",
        )
        coEvery { f.resolver.bravePhone(any()) } returns "+31 20 555 9999"

        val outcome = f.service.search(PlaceSearchRequest(query = "cafe")) as PlaceSearchOutcome.Matches

        assertNull(outcome.places.single().phone)
        coVerify(exactly = 0) { f.resolver.bravePhone(any()) }
    }

    @Test
    fun `brave enrichment is skipped for a list of matches`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(
                place("Cafe One", 52.0, 5.01, id = "brave:a", phone = null),
                place("Cafe Two", 52.0, 5.02, id = "brave:b", phone = null),
            ),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone(any()) } returns "+31 20 555 9999"

        val outcome = f.service.search(PlaceSearchRequest(query = "cafe")) as PlaceSearchOutcome.Matches

        assertEquals(2, outcome.places.size)
        assertTrue(outcome.places.all { it.phone == null })
        coVerify(exactly = 0) { f.resolver.bravePhone(any()) }
    }

    @Test
    fun `brave enrichment never runs for a corridor category search`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.setRoute(destinationLat = 52.0, destinationLon = 5.10)
        val candidate = PoiCandidate(
            id = "brave:pharmacy1", name = "Pharmacy", kind = PoiKind.PHARMACY,
            lat = 52.0, lon = 5.04, openingHours = "08:00-23:00", phone = null,
        )
        coEvery { f.poi.search(any(), any()) } returns PoiSearchResult.Found(
            ranked = listOf(
                RankedPoi(candidate, detourMeters = 500, progressFraction = 0.4, basis = DetourBasis.ESTIMATE),
            ),
            basis = DetourBasis.ESTIMATE,
            source = "brave",
        )
        coEvery { f.resolver.bravePhone(any()) } returns "+31 20 555 9999"

        val outcome = f.service.search(
            PlaceSearchRequest(query = "pharmacy", near = PlaceNear.ROUTE),
        ) as PlaceSearchOutcome.Matches

        assertNull(outcome.places.single().phone)
        coVerify(exactly = 0) { f.resolver.bravePhone(any()) }
    }

    @Test
    fun `brave enrichment is skipped when the match has no provider id`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "", phone = null)),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone(any()) } returns "+31 20 555 9999"

        val outcome = f.service.search(PlaceSearchRequest(query = "cafe")) as PlaceSearchOutcome.Matches

        assertNull(outcome.places.single().phone)
        coVerify(exactly = 0) { f.resolver.bravePhone(any()) }
    }

    @Test
    fun `brave enrichment with an undialable answer leaves the phone null`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:abc", phone = null)),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone(any()) } returns "call the cafe"

        val outcome = f.service.search(PlaceSearchRequest(query = "cafe")) as PlaceSearchOutcome.Matches

        assertNull("a digit-less answer must never become the record phone", outcome.places.single().phone)
        coVerify(exactly = 1) { f.resolver.bravePhone(any()) }
    }

    @Test
    fun `place phones survive only when dialString can dial them`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(
                place("Star Cafe", 52.0, 5.01, id = "p1", phone = "  *123#  "),
                place("Zero Cafe", 52.0, 5.02, id = "p2", phone = "00"),
                place("Letters Cafe", 52.0, 5.03, id = "p3", phone = "call the cafe"),
                place("Trunk Cafe", 52.0, 5.04, id = "p4", phone = "  +31 (0)6 12345678  "),
            ),
        )

        val outcome = f.service.search(PlaceSearchRequest(query = "cafe")) as PlaceSearchOutcome.Matches

        // Dialable phones keep their trimmed raw display text (not the cleaned dial string);
        // a bare "00" and digit-free text are dropped, matching dialString != null.
        assertEquals(
            mapOf(
                "Star Cafe" to "*123#",
                "Zero Cafe" to null,
                "Letters Cafe" to null,
                "Trunk Cafe" to "+31 (0)6 12345678",
            ),
            outcome.places.associate { it.name to it.phone },
        )
    }

    @Test
    fun `brave enrichment timeout keeps the single match without a phone`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:abc", phone = null)),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone(any()) } coAnswers {
            delay(10_000)
            "+31 20 555 0999"
        }

        val outcome = f.service.search(PlaceSearchRequest(query = "cafe")) as PlaceSearchOutcome.Matches

        assertEquals(listOf("Cafe"), outcome.places.map { it.name })
        assertNull("enrichment expiry returns the match unchanged, never a failure", outcome.places.single().phone)
    }

    // --- details() Brave phone enrichment (D5.2) ---

    @Test
    fun `details brave match without a phone is enriched by id`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:abc", phone = null)),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone("brave:abc") } returns "+31 20 555 0999"

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals("+31 20 555 0999", outcome.place.phone)
        coVerify(exactly = 1) { f.resolver.bravePhone("brave:abc") }
    }

    @Test
    fun `details brave enrichment is skipped when the phone is already present`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:abc", phone = "+31 20 555 0111")),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone(any()) } returns "+31 20 555 9999"

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals("+31 20 555 0111", outcome.place.phone)
        coVerify(exactly = 0) { f.resolver.bravePhone(any()) }
    }

    @Test
    fun `details enrichment timeout returns the found record without a phone`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:abc", phone = null)),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone(any()) } coAnswers {
            delay(10_000)
            "+31 20 555 0999"
        }

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertNull("enrichment expiry must not fail the detail", outcome.place.phone)
        assertEquals("brave:abc", outcome.place.providerId)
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

/**
 * The direct Brave ref read in `details()` (unit P): a real `brave:` ref is read by id first
 * inside the detail budget and answered without a search; a direct miss or timeout falls back
 * to the name search bounded by the remaining detail window, with Brave phone enrichment as
 * before. Non-Brave and synthetic refs never reach the direct read.
 */
class PlaceSearchServiceDirectBraveTest {

    @Test
    fun `details brave ref direct read returns phone hours and open now without a search`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails("brave:abc") } returns place(
            "Direct Cafe", 52.0, 5.01, id = "brave:abc", hours = "08:00-23:00", phone = "+31 20 555 0100",
        )
        f.lookupReturns(
            listOf(place("Search Cafe", 52.0, 5.02, id = "brave:abc", phone = "+31 20 555 0111")),
            source = "brave",
        )

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe", address = "Street 1"),
        ) as PlaceDetailsOutcome.Found

        assertEquals("brave", outcome.backend)
        assertEquals("Direct Cafe", outcome.place.name)
        assertEquals("brave:abc", outcome.place.providerId)
        assertEquals("Street 1", outcome.place.address)
        assertEquals("+31 20 555 0100", outcome.place.phone)
        assertEquals("08:00-23:00", outcome.place.hours)
        assertEquals(true, outcome.place.openNow)
        assertEquals("23:00", outcome.place.closesAt)
        assertEquals(52.0, outcome.place.lat ?: -1.0, 1e-9)
        assertEquals(5.01, outcome.place.lon ?: -1.0, 1e-9)
        coVerify(exactly = 1) { f.resolver.braveRefDetails("brave:abc") }
        coVerify(exactly = 0) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
        coVerify(exactly = 0) { f.resolver.bravePhone(any()) }
    }

    @Test
    fun `details brave ref direct read without a phone is found without re-searching for one`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails("brave:abc") } returns place(
            "Direct Cafe", 52.0, 5.01, id = "brave:abc", phone = null,
        )
        f.lookupReturns(
            listOf(place("Search Cafe", 52.0, 5.02, id = "brave:abc", phone = "+31 20 555 0111")),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone(any()) } returns "+31 20 555 9999"

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals("brave", outcome.backend)
        assertEquals("Direct Cafe", outcome.place.name)
        assertNull("a phoneless direct record stays found, never re-searched or enriched", outcome.place.phone)
        coVerify(exactly = 0) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
        coVerify(exactly = 0) { f.resolver.bravePhone(any()) }
    }

    @Test
    fun `details brave ref direct miss falls back to search and phone enrichment`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails("brave:abc") } returns null
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:abc", phone = null)),
            source = "brave",
        )
        coEvery { f.resolver.bravePhone("brave:abc") } returns "+31 20 555 0999"

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals("brave", outcome.backend)
        assertEquals("+31 20 555 0999", outcome.place.phone)
        coVerify(exactly = 1) { f.resolver.braveRefDetails("brave:abc") }
        coVerify(exactly = 1) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
        coVerify(exactly = 1) { f.resolver.bravePhone("brave:abc") }
    }

    @Test
    fun `details brave ref direct timeout falls back to search and returns found`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails("brave:abc") } coAnswers {
            delay(10_000)
            place("Slow Direct Cafe", 52.0, 5.01, id = "brave:abc", phone = "+31 20 555 0100")
        }
        f.lookupReturns(
            listOf(place("Fallback Cafe", 52.0, 5.02, id = "brave:abc", phone = "+31 20 555 0111")),
            source = "brave",
        )

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals(
            "a direct-read timeout must fall back, never surface as a timeout failure",
            "Fallback Cafe",
            outcome.place.name,
        )
        assertEquals("+31 20 555 0111", outcome.place.phone)
        assertEquals("brave", outcome.backend)
        coVerify(exactly = 1) { f.resolver.braveRefDetails("brave:abc") }
        coVerify(exactly = 1) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
    }

    @Test
    fun `details non brave ref never calls the direct brave read`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails(any()) } returns place(
            "Direct Cafe", 52.0, 5.01, id = "brave:abc",
        )
        f.lookupReturns(
            listOf(place("Search Cafe", 52.0, 5.01, id = "google:abc", phone = "+31 20 555 0111")),
            source = "google",
        )

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "google:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals("google", outcome.backend)
        assertEquals("Search Cafe", outcome.place.name)
        coVerify(exactly = 0) { f.resolver.braveRefDetails(any()) }
        coVerify(exactly = 1) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
    }

    @Test
    fun `details synthetic brave ref skips the direct read and searches instead`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails(any()) } returns place(
            "Direct Cafe", 52.0, 5.01, id = "brave:abc",
        )
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:52.0,5.0|Cafe", phone = "+31 20 555 0111")),
            source = "brave",
        )

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:52.0,5.0|Cafe", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals("Cafe", outcome.place.name)
        assertEquals("brave:52.0,5.0|Cafe", outcome.place.providerId)
        coVerify(exactly = 0) { f.resolver.braveRefDetails(any()) }
        coVerify(exactly = 1) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
    }

    @Test
    fun `details brave ref fallback lookup timeout status maps to timeout failure`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails("brave:abc") } returns null
        coEvery {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        } returns PlaceLookupResult.Failed("timeout", "hint")

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        )

        assertEquals(PlaceDetailsOutcome.Failure(PortFailure.TIMEOUT), outcome)
        coVerify(exactly = 1) { f.resolver.braveRefDetails("brave:abc") }
        coVerify(exactly = 1) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
    }

    @Test
    fun `details brave ref fallback lookup expiry maps to timeout failure`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails("brave:abc") } returns null
        coEvery {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        } coAnswers {
            delay(10_000)
            PlaceLookupResult.Found(
                "brave",
                listOf(place("Cafe", 52.0, 5.01, id = "brave:abc")),
            )
        }

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        )

        assertEquals(
            "a fallback lookup past the remaining detail window is a timeout, not a hang",
            PlaceDetailsOutcome.Failure(PortFailure.TIMEOUT),
            outcome,
        )
        coVerify(exactly = 1) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
    }

    // --- Budget boundaries (Finding 1): budgets are pinned at their edges, not just cut off
    // by the 10 s outer wrapper. Direct = 2 000 - elapsed - 500; Brave-ref fallback =
    // 2 000 - elapsed; non-Brave fallback = SEARCH_BUDGET_MS (8 000). ---

    @Test
    fun `details brave ref direct read inside its budget answers direct and past it falls back`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        f.lookupReturns(
            listOf(place("Fallback Cafe", 52.0, 5.02, id = "brave:abc", phone = "+31 20 555 0111")),
            source = "brave",
        )
        coEvery { f.resolver.braveRefDetails("brave:abc") } coAnswers {
            delay(1_400)
            place("Direct Cafe", 52.0, 5.01, id = "brave:abc", phone = "+31 20 555 0100")
        }

        val direct = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found
        assertEquals("1 400 ms is inside the 1 500 ms direct budget", "Direct Cafe", direct.place.name)

        coEvery { f.resolver.braveRefDetails("brave:abc") } coAnswers {
            delay(1_600)
            place("Direct Cafe", 52.0, 5.01, id = "brave:abc", phone = "+31 20 555 0100")
        }
        val fallback = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found
        assertEquals(
            "1 600 ms is past the 1 500 ms direct budget (not the 2 000 ms window): search answers",
            "Fallback Cafe",
            fallback.place.name,
        )
        assertEquals("+31 20 555 0111", fallback.place.phone)
    }

    @Test
    fun `details brave ref fallback lookup inside the detail window returns found and past it times out`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails("brave:abc") } returns null
        fun stubLookupDelay(ms: Long) {
            coEvery {
                f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
            } coAnswers {
                delay(ms)
                PlaceLookupResult.Found(
                    "brave",
                    listOf(place("Fallback Cafe", 52.0, 5.02, id = "brave:abc", phone = "+31 20 555 0111")),
                )
            }
        }

        stubLookupDelay(1_900)
        val found = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found
        assertEquals("1 900 ms is inside the 2 000 ms detail window", "Fallback Cafe", found.place.name)

        stubLookupDelay(2_100)
        val timedOut = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        )
        assertEquals(
            "2 100 ms is past the 2 000 ms detail window (not the 8 000 ms search budget)",
            PlaceDetailsOutcome.Failure(PortFailure.TIMEOUT),
            timedOut,
        )
    }

    @Test
    fun `details brave ref fallback window shrinks by the time the direct read spent`() = runTest {
        val f = Fixture()
        // Samples 1 (start) and 2 (direct budget) read 0, so the direct read gets 1 500 ms and
        // is cut there; sample 3 (fallback window) reads 1 500, leaving exactly 500 ms.
        var monotonicCalls = 0
        f.service.monotonicMs = {
            monotonicCalls++
            if (monotonicCalls <= 2) 0L else 1_500L
        }
        coEvery { f.resolver.braveRefDetails("brave:abc") } coAnswers {
            delay(10_000)
            place("Slow Direct Cafe", 52.0, 5.01, id = "brave:abc", phone = "+31 20 555 0100")
        }
        fun stubLookupDelay(ms: Long) {
            coEvery {
                f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
            } coAnswers {
                delay(ms)
                PlaceLookupResult.Found(
                    "brave",
                    listOf(place("Fallback Cafe", 52.0, 5.02, id = "brave:abc", phone = "+31 20 555 0111")),
                )
            }
        }

        stubLookupDelay(400)
        val found = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found
        assertEquals("400 ms fits the 500 ms left after the direct read spent 1 500 ms", "Fallback Cafe", found.place.name)

        monotonicCalls = 0
        stubLookupDelay(600)
        val timedOut = f.service.details(
            PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"),
        )
        assertEquals(
            "600 ms exceeds the 500 ms remaining window (elapsed must be subtracted)",
            PlaceDetailsOutcome.Failure(PortFailure.TIMEOUT),
            timedOut,
        )
        coVerify(exactly = 2) { f.resolver.braveRefDetails(any()) }
        coVerify(exactly = 2) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
    }

    @Test
    fun `details google ref lookup past the detail window still returns found`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails(any()) } returns place(
            "Direct Cafe", 52.0, 5.01, id = "brave:abc",
        )
        coEvery {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        } coAnswers {
            delay(3_000)
            PlaceLookupResult.Found(
                "google",
                listOf(place("Search Cafe", 52.0, 5.01, id = "google:abc", phone = "+31 20 555 0111")),
            )
        }

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "google:abc", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals(
            "a non-Brave ref keeps the 8 000 ms search budget, so 3 000 ms still answers",
            "Search Cafe",
            outcome.place.name,
        )
        assertEquals("google", outcome.backend)
        coVerify(exactly = 0) { f.resolver.braveRefDetails(any()) }
    }

    @Test
    fun `details synthetic brave ref lookup is bounded by the detail window`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        // Any brave: ref takes the detail-window budget in the fallback, synthetic included
        // (PlaceSearchService lookupBudget branch); only non-Brave refs keep SEARCH_BUDGET_MS.
        fun stubLookupDelay(ms: Long) {
            coEvery {
                f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
            } coAnswers {
                delay(ms)
                PlaceLookupResult.Found(
                    "brave",
                    listOf(place("Cafe", 52.0, 5.01, id = "brave:52.0,5.0|Cafe", phone = "+31 20 555 0111")),
                )
            }
        }

        stubLookupDelay(1_900)
        val found = f.service.details(
            PlaceDetailsRequest(providerId = "brave:52.0,5.0|Cafe", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found
        assertEquals("1 900 ms is inside the detail window a synthetic ref keeps whole", "Cafe", found.place.name)

        stubLookupDelay(2_100)
        val timedOut = f.service.details(
            PlaceDetailsRequest(providerId = "brave:52.0,5.0|Cafe", name = "Cafe"),
        )
        assertEquals(
            "2 100 ms is past the 2 000 ms detail window a synthetic ref is bounded by",
            PlaceDetailsOutcome.Failure(PortFailure.TIMEOUT),
            timedOut,
        )
        coVerify(exactly = 0) { f.resolver.braveRefDetails(any()) }
    }

    @Test
    fun `details empty brave ref skips the direct read and searches`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails(any()) } returns place(
            "Direct Cafe", 52.0, 5.01, id = "brave:abc",
        )
        f.lookupReturns(
            listOf(place("Cafe", 52.0, 5.01, id = "brave:", phone = "+31 20 555 0111")),
            source = "brave",
        )

        val outcome = f.service.details(
            PlaceDetailsRequest(providerId = "brave:", name = "Cafe"),
        ) as PlaceDetailsOutcome.Found

        assertEquals("Cafe", outcome.place.name)
        assertEquals("brave:", outcome.place.providerId)
        coVerify(exactly = 0) { f.resolver.braveRefDetails(any()) }
        coVerify(exactly = 1) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
    }

    // --- Cancellation (Finding 2): parent cancellation must escape both withTimeoutOrNull
    // wrappers, never degrade into a fallback search or a TIMEOUT failure. ---

    @Test
    fun `details cancellation during the direct brave read propagates without fallback`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails("brave:abc") } coAnswers {
            delay(Long.MAX_VALUE)
            place("Direct Cafe", 52.0, 5.01, id = "brave:abc")
        }
        f.lookupReturns(
            listOf(place("Fallback Cafe", 52.0, 5.02, id = "brave:abc", phone = "+31 20 555 0111")),
            source = "brave",
        )

        val job = launch {
            f.service.details(PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"))
        }
        testScheduler.runCurrent() // let the direct read actually suspend before cancelling
        job.cancel()
        job.join()

        assertTrue("cancellation must escape details(), not degrade to fallback or failure", job.isCancelled)
        coVerify(exactly = 1) { f.resolver.braveRefDetails("brave:abc") }
        coVerify(exactly = 0) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
    }

    @Test
    fun `details cancellation during the fallback lookup propagates`() = runTest {
        val f = Fixture()
        f.service.monotonicMs = { 0L }
        coEvery { f.resolver.braveRefDetails("brave:abc") } returns null
        coEvery {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        } coAnswers {
            delay(Long.MAX_VALUE)
            PlaceLookupResult.Found(
                "brave",
                listOf(place("Cafe", 52.0, 5.01, id = "brave:abc")),
            )
        }

        val job = launch {
            f.service.details(PlaceDetailsRequest(providerId = "brave:abc", name = "Cafe"))
        }
        testScheduler.runCurrent() // let the fallback lookup actually suspend before cancelling
        job.cancel()
        job.join()

        assertTrue("cancellation must escape details(), not degrade to a timeout failure", job.isCancelled)
        coVerify(exactly = 1) { f.resolver.braveRefDetails("brave:abc") }
        coVerify(exactly = 1) {
            f.resolver.lookup(query = any(), city = any(), location = any(), language = any())
        }
    }
}
