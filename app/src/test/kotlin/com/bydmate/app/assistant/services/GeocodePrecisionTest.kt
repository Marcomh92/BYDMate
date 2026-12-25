package com.bydmate.app.assistant.services

import android.content.Context
import android.location.Address
import android.location.Geocoder
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.place.GooglePlaceDetailsClient
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeLocationPort
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * D3.1/D3.2 precision of [GeocodeChain], split out of [GeocodeChainTest] for detekt
 * LargeClass. Test bodies are unchanged from there: Google `types` and Android
 * thoroughfare fields drive the match precision, and `approximate` is false only for
 * a house-number query matched at HOUSE. House-number queries resolve directly (no
 * geocoder cross-check), so each case is one Google (or Android-only) hit.
 */
class GeocodePrecisionTest {

    // Both Geocoder overloads answer from this fixture on a real dispatcher (runBlocking):
    // prod has no injected dispatcher seam, and virtual time would time out the IO mock.
    private var androidResult: List<Address> = emptyList()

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
            types: List<String> = emptyList(),
        ) = PlaceDetails(
            name = name,
            address = address,
            lat = lat,
            lon = lon,
            hoursToday = null,
            types = types,
        )
    }

    @Before
    fun setUp() {
        mockkStatic(Geocoder::class)
        every { Geocoder.isPresent() } returns true
        mockkConstructor(Geocoder::class)
        every { anyConstructed<Geocoder>().getFromLocationName(any<String>(), any<Int>()) } answers { androidResult }
        every {
            anyConstructed<Geocoder>().getFromLocationName(any<String>(), any<Int>(), any<Geocoder.GeocodeListener>())
        } answers {
            thirdArg<Geocoder.GeocodeListener>().onGeocode(androidResult.toMutableList())
            Unit
        }
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun platformAddress(
        lines: List<String>,
        lat: Double = 52.09,
        lon: Double = 5.12,
        subValue: String? = null,
        thoroughValue: String? = null,
    ): Address = mockk {
        every { maxAddressLineIndex } returns lines.lastIndex
        lines.forEachIndexed { index, line -> every { getAddressLine(index) } returns line }
        every { latitude } returns lat
        every { longitude } returns lon
        every { subThoroughfare } returns subValue
        every { thoroughfare } returns thoroughValue
    }

    private fun androidReturns(addresses: List<Address>) {
        androidResult = addresses
    }

    @Test
    fun `google house types make a house-number query exact at house precision`() = runBlocking {
        for (type in listOf("street_address", "premise", "subpremise")) {
            val f = Fixture()
            f.apiKey = "key"
            f.googleReturns(listOf(f.place("Kerkstraat 12, Haarlem", lat = 52.38, lon = 4.65, types = listOf(type))))

            val outcome = f.service.resolve("Kerkstraat 12, Haarlem") as AddressResolveOutcome.Resolved

            assertEquals("type=$type", AddressPrecision.HOUSE, outcome.precision)
            assertFalse("type=$type must not be approximate", outcome.approximate)
        }
    }

    @Test
    fun `google street area and unknown types keep a house-number query approximate`() = runBlocking {
        val cases = listOf(
            "route" to AddressPrecision.STREET,
            "locality" to AddressPrecision.AREA,
            "sublocality" to AddressPrecision.AREA,
            "sublocality_level_1" to AddressPrecision.AREA,
            "postal_code" to AddressPrecision.AREA,
            "administrative_area_level_2" to AddressPrecision.AREA,
            "administrative_area" to AddressPrecision.AREA,
            "restaurant" to AddressPrecision.UNKNOWN,
        )
        for ((type, expected) in cases) {
            val f = Fixture()
            f.apiKey = "key"
            f.googleReturns(listOf(f.place("Haarlem", lat = 52.38, lon = 4.65, types = listOf(type))))

            val outcome = f.service.resolve("Kerkstraat 12, Haarlem") as AddressResolveOutcome.Resolved

            assertEquals("type=$type", expected, outcome.precision)
            assertTrue("type=$type stays approximate for a house-number query", outcome.approximate)
        }

        val noTypes = Fixture()
        noTypes.apiKey = "key"
        noTypes.googleReturns(listOf(noTypes.place("Haarlem", lat = 52.38, lon = 4.65)))
        val unclassified = noTypes.service.resolve("Kerkstraat 12, Haarlem") as AddressResolveOutcome.Resolved
        assertEquals(AddressPrecision.UNKNOWN, unclassified.precision)
        assertTrue(unclassified.approximate)
    }

    @Test
    fun `google precision precedence is house over street over area and types are normalized`() = runBlocking {
        val cases = listOf(
            listOf("route", "street_address") to AddressPrecision.HOUSE,
            listOf("locality", "route") to AddressPrecision.STREET,
            listOf("  Street_Address ") to AddressPrecision.HOUSE,
        )
        for ((types, expected) in cases) {
            val f = Fixture()
            f.apiKey = "key"
            f.googleReturns(listOf(f.place("Kerkstraat 12, Haarlem", lat = 52.38, lon = 4.65, types = types)))

            val outcome = f.service.resolve("Kerkstraat 12, Haarlem") as AddressResolveOutcome.Resolved

            assertEquals("types=$types", expected, outcome.precision)
        }
    }

    @Test
    fun `no house number in the query stays approximate even at house precision`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(f.place("Kerkstraat 12, Haarlem", lat = 52.38, lon = 4.65, types = listOf("street_address"))),
        )

        val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Resolved

        assertEquals(AddressPrecision.HOUSE, outcome.precision)
        assertTrue("D3.2 exactness needs both a house number in the query and HOUSE precision", outcome.approximate)
    }

    @Test
    fun `hyphenated house number is exact at house and a decimal or postcode is not a house number`() = runBlocking {
        val hyphenated = Fixture()
        hyphenated.apiKey = "key"
        hyphenated.googleReturns(
            listOf(hyphenated.place("Kerkstraat 38-A, Haarlem", lat = 52.38, lon = 4.65, types = listOf("street_address"))),
        )
        val hyphenatedOutcome = hyphenated.service.resolve("Kerkstraat 38-A, Haarlem")
            as AddressResolveOutcome.Resolved
        assertEquals(AddressPrecision.HOUSE, hyphenatedOutcome.precision)
        assertFalse("38-A is a house number, so a HOUSE match is exact", hyphenatedOutcome.approximate)

        for (query in listOf("Kerkstraat 38.5, Haarlem", "12345 Berlin")) {
            val f = Fixture()
            f.apiKey = "key"
            f.googleReturns(
                listOf(f.place("Haarlem", lat = 52.38, lon = 4.65, types = listOf("street_address"))),
            )

            val outcome = f.service.resolve(query) as AddressResolveOutcome.Resolved

            assertEquals("query=$query", AddressPrecision.HOUSE, outcome.precision)
            assertTrue(
                "query=$query carries no house number, so even a HOUSE match stays approximate",
                outcome.approximate,
            )
        }
    }

    @Test
    fun `android sub thoroughfare is house precision and a blank one falls through to street`() = runBlocking {
        val house = Fixture()
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Kerkstraat 12", "Haarlem"),
                    subValue = "12",
                    thoroughValue = "Kerkstraat",
                ),
            ),
        )
        val houseOutcome = house.service.resolve("Kerkstraat 12, Haarlem") as AddressResolveOutcome.Resolved
        assertEquals(AddressPrecision.HOUSE, houseOutcome.precision)
        assertFalse(houseOutcome.approximate)

        val blankSub = Fixture()
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Kerkstraat", "Haarlem"),
                    subValue = "  ",
                    thoroughValue = "Kerkstraat",
                ),
            ),
        )
        val streetOutcome = blankSub.service.resolve("Kerkstraat 12, Haarlem") as AddressResolveOutcome.Resolved
        assertEquals("a blank sub-thoroughfare is no house number", AddressPrecision.STREET, streetOutcome.precision)
        assertTrue(streetOutcome.approximate)
    }

    @Test
    fun `android thoroughfare without a sub thoroughfare is street precision`() = runBlocking {
        val f = Fixture()
        androidReturns(
            listOf(
                platformAddress(listOf("Kerkstraat", "Haarlem"), thoroughValue = "Kerkstraat"),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat 12, Haarlem") as AddressResolveOutcome.Resolved

        assertEquals(AddressPrecision.STREET, outcome.precision)
        assertTrue("a street-level match never makes a house-number query exact", outcome.approximate)
    }

    @Test
    fun `android address without a thoroughfare is area precision`() = runBlocking {
        val f = Fixture()
        androidReturns(listOf(platformAddress(listOf("Haarlem"))))

        val outcome = f.service.resolve("Kerkstraat 12, Haarlem") as AddressResolveOutcome.Resolved

        assertEquals(AddressPrecision.AREA, outcome.precision)
        assertTrue(outcome.approximate)
    }

    @Test
    fun `anchor carries the match precision and lookup candidates keep it`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.place("Kerkstraat 12, Haarlem", lat = 52.38, lon = 4.65, types = listOf("street_address")),
            ),
        )

        assertEquals(
            RouteAnchor(52.38, 4.65, AddressPrecision.HOUSE),
            f.service.anchor("Kerkstraat 12, Haarlem"),
        )
        val lookup = f.service.lookup("Kerkstraat 12, Haarlem") as AddressLookupOutcome.Candidates
        assertEquals(AddressPrecision.HOUSE, lookup.candidates.single().precision)
    }
}
