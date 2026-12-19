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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ChargerService] over mocked leaves (P3-U2): connector/min-kW/network filters, the
 * unknown-connector honesty rule, route detour budgeting and typed failures.
 */
class ChargerServiceTest {

    private class Fixture {
        val client: ChargerSearchClient = mockk()
        val geocoder: WeatherClient = mockk()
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
            settings = settings,
        ).apply { nowMs = { NOW_MS } }

        init {
            every { settings.voiceLanguage() } returns VoiceLanguage.EN
            coEvery { settings.chargeConnector() } returns ChargeConnector.GBT
        }

        fun findReturns(stations: List<ChargerStation>, source: ChargerSource = ChargerSource.BETA) {
            coEvery { client.find(any(), any(), any(), any()) } returns
                Result.success(ChargerSearchClient.Found(source, stations))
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
