package com.bydmate.app.assistant.services

import android.content.Context
import android.location.Address
import android.location.Geocoder
import com.bydmate.app.agent.place.GooglePlaceDetailsClient
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeLocationPort
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [GeocodeChain] resolution order (Section 4.13 step 5): Google Places text search when a Maps
 * key exists, then the Android [Geocoder], then unresolved. Pins the dedup/cap at five
 * candidates, the single-candidate resolved forms (coordinates vs text), the backend names,
 * and the `lookup` mapping used by [SavedPlacesService].
 */
class GeocodeChainTest {

    private class Fixture {
        val settings = mockk<AssistantSettings>()
        val googlePlaces = mockk<GooglePlaceDetailsClient>()
        val location = FakeLocationPort()
        val service = GeocodeChain(mockk<Context>(relaxed = true), settings, googlePlaces, location)

        var apiKey = ""

        init {
            coEvery { settings.googleMapsApiKey() } answers { apiKey }
            every { settings.voiceLanguage() } returns VoiceLanguage.EN
        }

        fun googleReturns(places: List<PlaceDetails>) {
            coEvery { googlePlaces.search(any(), any(), any(), any(), any()) } returns Result.success(places)
        }

        fun place(
            name: String,
            address: String? = null,
            lat: Double = 52.37,
            lon: Double = 4.89,
        ) = PlaceDetails(name = name, address = address, lat = lat, lon = lon, hoursToday = null)
    }

    @Before
    fun setUp() {
        mockkStatic(Geocoder::class)
        every { Geocoder.isPresent() } returns true
        mockkConstructor(Geocoder::class)
        every { anyConstructed<Geocoder>().getFromLocationName(any<String>(), any<Int>()) } returns emptyList()
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun platformAddress(
        lines: List<String>,
        lat: Double = 52.09,
        lon: Double = 5.12,
    ): Address = mockk {
        every { maxAddressLineIndex } returns lines.lastIndex
        lines.forEachIndexed { index, line -> every { getAddressLine(index) } returns line }
        every { latitude } returns lat
        every { longitude } returns lon
    }

    private fun androidReturns(addresses: List<Address>) {
        every { anyConstructed<Geocoder>().getFromLocationName(any<String>(), any<Int>()) } returns addresses
    }

    @Test
    fun `blank query is unresolved and touches no backend`() = runTest {
        val f = Fixture()
        f.apiKey = "key"

        assertEquals(AddressResolveOutcome.Unresolved, f.service.resolve("   "))
        coVerify(exactly = 0) { f.googlePlaces.search(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `without a maps key google is skipped and the android geocoder resolves coordinates`() = runTest {
        val f = Fixture()
        androidReturns(listOf(platformAddress(listOf("Main Street 1", "Utrecht"))))

        val outcome = f.service.resolve("Main Street 1 Utrecht") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GEOCODER, outcome.backend)
        val destination = outcome.destination as RouteDestination.Coordinates
        assertEquals(52.09, destination.lat, 1e-9)
        assertEquals(5.12, destination.lon, 1e-9)
        assertEquals("Main Street 1, Utrecht", destination.label)
        coVerify(exactly = 0) { f.googlePlaces.search(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `google single match with coordinates becomes a resolved coordinate destination`() = runTest {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Central Station", address = "Stationsplein 1")))

        val outcome = f.service.resolve("Central Station") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        val destination = outcome.destination as RouteDestination.Coordinates
        assertEquals(52.37, destination.lat, 1e-9)
        assertEquals(4.89, destination.lon, 1e-9)
        assertEquals("Central Station, Stationsplein 1", destination.label)
    }

    @Test
    fun `google single match without valid coordinates stays a text destination`() = runTest {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Somewhere", address = "Far away 9", lat = 999.0, lon = 5.0)))

        val outcome = f.service.resolve("Somewhere") as AddressResolveOutcome.Resolved

        val destination = outcome.destination as RouteDestination.Text
        assertEquals("Somewhere, Far away 9", destination.query)
        assertEquals("Somewhere, Far away 9", destination.label)
    }

    @Test
    fun `google formatted address drops the place name when the address already contains it`() = runTest {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Stationsplein", address = "Stationsplein 1, Amsterdam")))

        val outcome = f.service.resolve("Stationsplein") as AddressResolveOutcome.Resolved
        val destination = outcome.destination as RouteDestination.Coordinates

        assertEquals("Stationsplein 1, Amsterdam", destination.label)
    }

    @Test
    fun `google candidates are deduplicated case-insensitively and capped at five`() = runTest {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.place("Alpha", address = "One street"),
                f.place("ALPHA", address = "one street"),
                f.place("Beta", address = "Two street"),
                f.place("Gamma", address = "Three street"),
                f.place("Delta", address = "Four street"),
                f.place("Epsilon", address = "Five street"),
                f.place("Zeta", address = "Six street"),
            ),
        )

        val outcome = f.service.resolve("street") as AddressResolveOutcome.Candidates

        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        assertEquals(5, outcome.candidates.size)
        assertEquals("Alpha, One street", outcome.candidates.first().formatted)
        assertTrue(outcome.candidates.none { it.formatted.contains("Zeta") })
    }

    @Test
    fun `a failing google search falls through to the android geocoder`() = runTest {
        val f = Fixture()
        f.apiKey = "key"
        androidReturns(listOf(platformAddress(listOf("Main Street 1", "Utrecht"))))
        coEvery { f.googlePlaces.search(any(), any(), any(), any(), any()) } returns
            Result.failure(IOException("places down"))

        val outcome = f.service.resolve("Main Street 1") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GEOCODER, outcome.backend)
        coVerify(exactly = 1) { f.googlePlaces.search(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `when the android geocoder is absent and google has no key the result is unresolved`() = runTest {
        val f = Fixture()
        every { Geocoder.isPresent() } returns false

        assertEquals(AddressResolveOutcome.Unresolved, f.service.resolve("Nowhere lane"))
        coVerify(exactly = 0) { f.googlePlaces.search(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `lookup maps a resolved destination to a single candidate`() = runTest {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Central Station", address = "Stationsplein 1")))

        val outcome = f.service.lookup("Central Station") as AddressLookupOutcome.Candidates

        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        val candidate = outcome.candidates.single()
        assertEquals("Central Station, Stationsplein 1", candidate.formatted)
        assertEquals(52.37, candidate.lat!!, 1e-9)
        assertEquals(4.89, candidate.lon!!, 1e-9)
    }

    @Test
    fun `lookup maps unresolved to empty candidates with a blank backend`() = runTest {
        val f = Fixture()

        val outcome = f.service.lookup("Nowhere lane") as AddressLookupOutcome.Candidates

        assertTrue(outcome.candidates.isEmpty())
        assertEquals("", outcome.backend)
    }
}
