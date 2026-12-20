package com.bydmate.app.assistant.services

import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.ChargerQuery
import com.bydmate.app.assistant.ports.ChargerSearchOutcome
import com.bydmate.app.assistant.ports.PlaceNear
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.charging.ChargerSearchClient
import com.bydmate.app.data.charging.ChargerSource
import com.bydmate.app.data.charging.ChargerStation
import com.bydmate.app.data.charging.StationConnector
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ChargerService] over mocked leaves (P3-U2): connector/min-kW/network filters, the
 * unknown-connector honesty rule, route detour budgeting and typed failures.
 */
class ChargerServiceTest {

    private class Fixture {
        val client: ChargerSearchClient = mockk()
        val geocoder: WeatherClient = mockk()
        val geocodeChain: GeocodeChain = mockk()
        val settings: AssistantSettings = mockk()
        val navigation = NavigationStateStore()
        var fix: RouteAnchor? = RouteAnchor(52.0, 5.0)
        val location = object : CurrentLocationSource {
            override fun current(): RouteAnchor? = fix
        }
        val service = ChargerService(
            chargers = client,
            location = location,
            navigation = navigation,
            geocoder = geocoder,
            geocodeChain = geocodeChain,
            settings = settings,
        ).apply { nowMs = { NOW_MS } }

        init {
            every { settings.voiceLanguage() } returns VoiceLanguage.EN
            coEvery { settings.chargeConnector() } returns ChargeConnector.GBT
            // Default: the chain resolves nothing, so text destinations stay unanchored.
            coEvery { geocodeChain.anchor(any()) } returns null
        }

        fun findReturns(stations: List<ChargerStation>, source: ChargerSource = ChargerSource.BETA) {
            coEvery { client.find(any(), any(), any(), any()) } returns
                Result.success(ChargerSearchClient.Found(source, stations))
        }

        /** Stores a route whose destination is unresolved text (no coordinates committed). */
        fun setTextRoute(destination: String) {
            navigation.set(
                NavigationStateStore.Route(
                    providerId = "google",
                    destination = destination,
                    waypoints = emptyList(),
                    startedAtMs = NOW_MS,
                ),
            )
        }

        fun setRoute(destinationLat: Double, destinationLon: Double) {
            navigation.set(
                NavigationStateStore.Route(
                    providerId = "google",
                    destination = "Destination label",
                    waypoints = emptyList(),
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

    private fun station(
        name: String,
        lat: Double = 52.0,
        lon: Double = 5.01,
        operator: String? = null,
        connectors: List<StationConnector>? = null,
    ) = ChargerStation(
        name = name,
        address = "Charger street 1",
        operator = operator,
        lat = lat,
        lon = lon,
        connectors = connectors,
    )

    private fun connector(standard: String, powerKw: Double?, status: String? = "available") =
        StationConnector(
            standard = standard,
            powerKw = powerKw,
            status = status,
            pricePerKwh = null,
            currency = null,
        )

    @Test
    fun `here search without a fix fails with no_location`() = runTest {
        val f = Fixture()
        f.fix = null

        assertEquals(
            ChargerSearchOutcome.Failure(PortFailure.NO_LOCATION),
            f.service.search(ChargerQuery()),
        )
    }

    @Test
    fun `stations without the car connector are dropped but unknown connectors are kept honestly`() = runTest {
        val f = Fixture()
        f.findReturns(
            listOf(
                station("GBT fast", connectors = listOf(connector("GBT_DC", 120.0))),
                station("CCS only", connectors = listOf(connector("CCS2", 150.0))),
                station("OSM unknown", connectors = null),
            ),
        )

        val outcome = f.service.search(ChargerQuery()) as ChargerSearchOutcome.Matches

        assertEquals(listOf("GBT fast", "OSM unknown"), outcome.stations.map { it.name })
        val unknown = outcome.stations.single { it.name == "OSM unknown" }
        assertNull("power stays unknown when the source reports none", unknown.powerKw)
        assertNull(unknown.freeConnectors)
        val known = outcome.stations.single { it.name == "GBT fast" }
        assertEquals(120.0, known.powerKw)
        assertEquals(1, known.freeConnectors)
    }

    @Test
    fun `min_kw drops weak and unknown-power stations`() = runTest {
        val f = Fixture()
        f.findReturns(
            listOf(
                station("Strong", connectors = listOf(connector("GBT_DC", 120.0))),
                station("Weak", connectors = listOf(connector("GBT_DC", 50.0))),
                station("Unknown", connectors = null),
            ),
        )

        val outcome = f.service.search(ChargerQuery(minKw = 100)) as ChargerSearchOutcome.Matches

        assertEquals(listOf("Strong"), outcome.stations.map { it.name })
    }

    @Test
    fun `network filter matches operator or station name case-insensitively`() = runTest {
        val f = Fixture()
        f.findReturns(
            listOf(
                station("Alpha", operator = "Ionity"),
                station("Ionity West", operator = "OtherCo"),
                station("Beta", operator = "OtherCo"),
            ),
        )

        val outcome = f.service.search(ChargerQuery(network = "ionity")) as ChargerSearchOutcome.Matches

        assertEquals(listOf("Alpha", "Ionity West"), outcome.stations.map { it.name })
    }

    @Test
    fun `client failure maps to failed`() = runTest {
        val f = Fixture()
        coEvery { f.client.find(any(), any(), any(), any()) } returns
            Result.failure(IllegalStateException("upstream down"))

        assertEquals(
            ChargerSearchOutcome.Failure(PortFailure.FAILED),
            f.service.search(ChargerQuery()),
        )
    }

    @Test
    fun `route search keeps only stations inside the 4 km detour budget`() = runTest {
        val f = Fixture()
        f.setRoute(destinationLat = 52.0, destinationLon = 5.10)
        f.findReturns(
            listOf(
                station("On route", lat = 52.0, lon = 5.05),
                station("Far off route", lat = 52.20, lon = 5.05),
            ),
        )

        val outcome = f.service.search(
            ChargerQuery(near = PlaceNear.ROUTE),
        ) as ChargerSearchOutcome.Matches

        assertEquals(listOf("On route"), outcome.stations.map { it.name })
        assertEquals(1, outcome.totalFound)
        assertNull("an honored corridor search carries no fallback hint", outcome.hint)
    }

    @Test
    fun `route search without a tracked route fails with no_route`() = runTest {
        val f = Fixture()

        assertEquals(
            ChargerSearchOutcome.Failure(PortFailure.NO_ROUTE),
            f.service.search(ChargerQuery(near = PlaceNear.ROUTE)),
        )
    }

    @Test
    fun `route search with a stored route falls back to the destination with a hint`() = runTest {
        // No live fix and a single destination point: no corridor (a chain needs two
        // points), so stations are searched near the destination, never no_route (A9).
        val f = Fixture()
        f.fix = null
        f.setRoute(destinationLat = 52.0, destinationLon = 5.10)
        var center: Pair<Double, Double>? = null
        coEvery { f.client.find(any(), any(), any(), any()) } coAnswers {
            center = firstArg<Double>() to secondArg<Double>()
            Result.success(ChargerSearchClient.Found(ChargerSource.BETA, listOf(station("Near destination", lon = 5.09))))
        }

        val outcome = f.service.search(ChargerQuery(near = PlaceNear.ROUTE)) as ChargerSearchOutcome.Matches

        assertEquals(52.0 to 5.10, center)
        assertEquals(ChargerService.ROUTE_FALLBACK_DESTINATION_HINT, outcome.hint)
        assertNull(outcome.stations.single().detourMin)
    }

    @Test
    fun `route search falls back to the car when the destination cannot be resolved`() = runTest {
        val f = Fixture()
        f.setTextRoute("Unresolvable text destination")
        f.findReturns(listOf(station("Near car", lon = 5.01)))

        val outcome = f.service.search(ChargerQuery(near = PlaceNear.ROUTE)) as ChargerSearchOutcome.Matches

        assertEquals(ChargerService.ROUTE_FALLBACK_CAR_HINT, outcome.hint)
    }

    @Test
    fun `route search with a stored route but no destination point and no fix fails no_location`() = runTest {
        val f = Fixture()
        f.fix = null
        f.setTextRoute("Unresolvable text destination")

        assertEquals(
            "a stored route must never be reported as no_route (A9)",
            ChargerSearchOutcome.Failure(PortFailure.NO_LOCATION),
            f.service.search(ChargerQuery(near = PlaceNear.ROUTE)),
        )
    }

    @Test
    fun `text destination is re-geocoded once through the chain for a destination search`() = runTest {
        val f = Fixture()
        f.setTextRoute("Text destination street")
        coEvery { f.geocodeChain.anchor("Text destination street") } returns RouteAnchor(52.0, 5.10)
        var center: Pair<Double, Double>? = null
        coEvery { f.client.find(any(), any(), any(), any()) } coAnswers {
            center = firstArg<Double>() to secondArg<Double>()
            Result.success(ChargerSearchClient.Found(ChargerSource.BETA, listOf(station("At destination", lon = 5.09))))
        }

        val outcome = f.service.search(ChargerQuery(near = PlaceNear.DESTINATION)) as ChargerSearchOutcome.Matches

        assertEquals(52.0 to 5.10, center)
        assertNull("an honored destination search carries no hint", outcome.hint)
        coVerify(exactly = 1) { f.geocodeChain.anchor("Text destination street") }
        coVerify(exactly = 0) { f.geocoder.geocode(any(), any()) }
    }

    @Test
    fun `destination search falls back to the car with a hint when the destination is unknown`() = runTest {
        val f = Fixture()
        f.setTextRoute("Unresolvable text destination")
        f.findReturns(listOf(station("Near car", lon = 5.01)))

        val outcome = f.service.search(ChargerQuery(near = PlaceNear.DESTINATION)) as ChargerSearchOutcome.Matches

        assertEquals(ChargerService.DESTINATION_FALLBACK_CAR_HINT, outcome.hint)
    }

    @Test
    fun `empty fallback results keep the hint null`() = runTest {
        val f = Fixture()
        f.setTextRoute("Unresolvable text destination")
        f.findReturns(emptyList())

        val outcome = f.service.search(ChargerQuery(near = PlaceNear.ROUTE)) as ChargerSearchOutcome.Matches

        assertTrue(outcome.stations.isEmpty())
        assertNull("an empty fallback must not contradict the not-found hint", outcome.hint)
    }

    @Test
    fun `backend lookup window shrinks by the elapsed context resolution`() = runTest {
        // 3 s already spent of the 9.5 s search window leaves 6.5 s: a 7 s client times
        // out while a 6 s client still answers inside budget (A9 budget arithmetic).
        val f = Fixture()
        var monotonicCalls = 0
        f.service.monotonicMs = {
            monotonicCalls++
            if (monotonicCalls == 1) 0L else 3_000L
        }
        coEvery { f.client.find(any(), any(), any(), any()) } coAnswers {
            delay(7_000)
            Result.success(ChargerSearchClient.Found(ChargerSource.BETA, listOf(station("Near car"))))
        }

        assertEquals(
            ChargerSearchOutcome.Failure(PortFailure.TIMEOUT),
            f.service.search(ChargerQuery()),
        )

        monotonicCalls = 0
        coEvery { f.client.find(any(), any(), any(), any()) } coAnswers {
            delay(6_000)
            Result.success(ChargerSearchClient.Found(ChargerSource.BETA, listOf(station("Near car"))))
        }
        assertTrue(f.service.search(ChargerQuery()) is ChargerSearchOutcome.Matches)
    }

    @Test
    fun `lookup window is floored at one second and negative elapsed is clamped to zero`() = runTest {
        // MIN_FETCH_BUDGET_MS floor: context resolution spent MORE than the 9.5 s search
        // window, so the lookup still gets exactly 1 s — a 0.9 s client answers, a 1.1 s
        // client times out. Negative elapsed clamps to 0 (budget 9.5 s), so a 9.7 s
        // client times out instead of using a phantom 14.5 s window.
        val f = Fixture()
        var elapsed = 10_500L
        var monotonicCalls = 0
        f.service.monotonicMs = {
            monotonicCalls++
            if (monotonicCalls == 1) 0L else elapsed
        }
        fun stubDelay(ms: Long) {
            coEvery { f.client.find(any(), any(), any(), any()) } coAnswers {
                delay(ms)
                Result.success(ChargerSearchClient.Found(ChargerSource.BETA, listOf(station("Near car"))))
            }
        }

        stubDelay(900)
        assertTrue(
            "a sub-second client still answers at the floor",
            f.service.search(ChargerQuery()) is ChargerSearchOutcome.Matches,
        )

        monotonicCalls = 0
        stubDelay(1_100)
        assertEquals(
            ChargerSearchOutcome.Failure(PortFailure.TIMEOUT),
            f.service.search(ChargerQuery()),
        )

        elapsed = -5_000L
        monotonicCalls = 0
        stubDelay(9_700)
        assertEquals(
            "negative elapsed must clamp to zero, leaving a 9.5 s window",
            ChargerSearchOutcome.Failure(PortFailure.TIMEOUT),
            f.service.search(ChargerQuery()),
        )
    }

    @Test
    fun `results are ordered nearest first`() = runTest {
        val f = Fixture()
        f.findReturns(
            listOf(
                station("Far", lon = 5.10),
                station("Near", lon = 5.01),
                station("Mid", lon = 5.05),
            ),
        )

        val outcome = f.service.search(ChargerQuery()) as ChargerSearchOutcome.Matches

        assertEquals(listOf("Near", "Mid", "Far"), outcome.stations.map { it.name })
    }
}
