package com.bydmate.app.assistant.services

import android.content.Context
import android.location.Address
import android.location.Geocoder
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.place.GooglePlaceDetailsClient
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeLocationPort
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * The confident-match rule behind calendar leave-by (Section 4.4.4, P10-T1): only a single
 * candidate matched at house or street precision without being approximate may be trusted for
 * routing. Several candidates, a looser area match, a street match for a query without a house
 * number, and a text-only destination all stay unresolved, so the resolver reports
 * `location_unresolved` instead of guessing.
 *
 * Logic verified: `GeocodeChain.resolveConfident` over Google and Android-geocoder outcomes.
 */
class CalendarGeocodeConfidentTest {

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
    fun `single house-level google match for a house-number query is confident`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.place(
                    "Invented Street 1",
                    address = "Invented Street 1",
                    types = listOf("street_address"),
                ),
            ),
        )

        val candidate = f.service.resolveConfident("Invented Street 1")

        assertEquals("Invented Street 1", candidate?.formatted)
        assertEquals(52.37, candidate?.lat)
        assertEquals(4.89, candidate?.lon)
        assertEquals(AddressPrecision.HOUSE, candidate?.precision)
    }

    @Test
    fun `several google candidates are never confident`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.place("Invented Street, North", types = listOf("street_address")),
                f.place("Invented Street, South", types = listOf("street_address")),
            ),
        )

        assertNull(f.service.resolveConfident("Invented Street 1"))
    }

    @Test
    fun `locality match without coordinates precision is not confident`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(f.place("Invented Town", types = listOf("locality")))
        )

        assertNull(f.service.resolveConfident("Invented Town"))
    }

    @Test
    fun `street match for a query without a house number stays approximate and unconfident`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.place(
                    "Invented Street",
                    address = "Invented Street",
                    types = listOf("route"),
                ),
            ),
        )

        assertNull(f.service.resolveConfident("Invented Street"))
    }

    @Test
    fun `text-only google destination is not confident`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.place(
                    "Invented Street 1",
                    address = "Invented Street 1",
                    lat = 999.0,
                    types = listOf("street_address"),
                ),
            ),
        )

        assertNull(f.service.resolveConfident("Invented Street 1"))
    }

    @Test
    fun `house-level android geocoder match for a house-number query is confident`() = runBlocking {
        val f = Fixture()
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Invented Street 1"),
                    subValue = "1",
                ),
            ),
        )

        val candidate = f.service.resolveConfident("Invented Street 1")

        assertEquals(52.09, candidate?.lat)
        assertEquals(5.12, candidate?.lon)
        assertEquals(AddressPrecision.HOUSE, candidate?.precision)
    }

    @Test
    fun `no backend hit is not confident`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(emptyList())

        assertNull(f.service.resolveConfident("Nowhere Invented 99"))
    }

    @Test
    fun `D12 an unspaced Dutch postcode with an English country matches Google's Dutch spelling`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.place(
                    "Kerkstraat 1",
                    address = "Kerkstraat 1, 1017 GA Amsterdam, Nederland",
                    types = listOf("street_address"),
                ),
            ),
        )

        val candidate = f.service.resolveConfident("Kerkstraat 1, 1017GA Amsterdam, Netherlands")

        assertEquals("Kerkstraat 1, 1017 GA Amsterdam, Nederland", candidate?.formatted)
    }

    @Test
    fun `D8 a platform geocoder that ignores interrupts is timed out below API 33`() = runTest {
        val release = CountDownLatch(1)
        val late = listOf(platformAddress(listOf("Invented Street 1"), subValue = "1"))
        every { anyConstructed<Geocoder>().getFromLocationName(any<String>(), any<Int>()) } answers {
            // Like the platform Binder call: interrupts don't end it. The bound only stops a hang.
            var released = false
            while (!released) {
                released = try {
                    release.await(20, TimeUnit.SECONDS)
                    true
                } catch (ignored: InterruptedException) {
                    false
                }
            }
            late
        }
        val f = Fixture()

        val outcome = f.service.resolve("Invented Street 1")
        release.countDown()

        assertEquals(AddressResolveOutcome.Unresolved, outcome)
    }
}
