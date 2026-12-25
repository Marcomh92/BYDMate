package com.bydmate.app.assistant.services

import android.content.Context
import android.location.Address
import android.location.Geocoder
import com.bydmate.app.agent.place.GooglePlaceDetailsClient
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeLocationPort
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.EqMatcher
import io.mockk.OfTypeMatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    // Harness seam (no dispatcher injected in prod GeocodeChain): both Geocoder overloads answer
    // from this fixture on a real dispatcher (runBlocking below), so the 5 s platform timeout
    // cannot fire under virtual time before the mocked IO work runs.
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
    fun `blank query is unresolved and touches no backend`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"

        assertEquals(AddressResolveOutcome.Unresolved, f.service.resolve("   "))
        coVerify(exactly = 0) { f.googlePlaces.search(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `without a maps key google is skipped and the android geocoder resolves coordinates`() = runBlocking {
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
    fun `platform geocoder is constructed with the voice language locale`() = runBlocking {
        val f = Fixture()
        every { f.settings.voiceLanguage() } returns VoiceLanguage.DE
        val localeMatcher = EqMatcher(java.util.Locale.GERMAN)
        var localeGeocoderCalls = 0
        val localeResult = listOf(platformAddress(listOf("Hauptstrasse 1", "Berlin")))
        every {
            constructedWith<Geocoder>(OfTypeMatcher<Context>(Context::class), localeMatcher)
                .getFromLocationName(any<String>(), any<Int>())
        } answers { localeGeocoderCalls++; localeResult }
        every {
            constructedWith<Geocoder>(OfTypeMatcher<Context>(Context::class), localeMatcher)
                .getFromLocationName(any<String>(), any<Int>(), any<Geocoder.GeocodeListener>())
        } answers {
            localeGeocoderCalls++
            thirdArg<Geocoder.GeocodeListener>().onGeocode(localeResult.toMutableList())
            Unit
        }

        val outcome = f.service.resolve("Hauptstrasse 1 Berlin") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GEOCODER, outcome.backend)
        assertEquals("constructed with the German locale exactly once", 1, localeGeocoderCalls)
    }

    @Test
    fun `platform geocoder locale follows a different voice language`() = runBlocking {
        val f = Fixture()
        every { f.settings.voiceLanguage() } returns VoiceLanguage.TR
        val localeMatcher = EqMatcher(java.util.Locale.forLanguageTag("tr"))
        var localeGeocoderCalls = 0
        val localeResult = listOf(platformAddress(listOf("Ataturk Caddesi 1", "Ankara")))
        every {
            constructedWith<Geocoder>(OfTypeMatcher<Context>(Context::class), localeMatcher)
                .getFromLocationName(any<String>(), any<Int>())
        } answers { localeGeocoderCalls++; localeResult }
        every {
            constructedWith<Geocoder>(OfTypeMatcher<Context>(Context::class), localeMatcher)
                .getFromLocationName(any<String>(), any<Int>(), any<Geocoder.GeocodeListener>())
        } answers {
            localeGeocoderCalls++
            thirdArg<Geocoder.GeocodeListener>().onGeocode(localeResult.toMutableList())
            Unit
        }

        val outcome = f.service.resolve("Ataturk Caddesi 1 Ankara") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GEOCODER, outcome.backend)
        assertEquals("constructed with the Turkish locale exactly once", 1, localeGeocoderCalls)
    }

    @Test
    fun `google single match with coordinates becomes a resolved coordinate destination`() = runBlocking {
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
    fun `google single match without valid coordinates stays a text destination`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Somewhere", address = "Far away 9", lat = 999.0, lon = 5.0)))

        val outcome = f.service.resolve("Somewhere") as AddressResolveOutcome.Resolved

        val destination = outcome.destination as RouteDestination.Text
        assertEquals("Somewhere, Far away 9", destination.query)
        assertEquals("Somewhere, Far away 9", destination.label)
    }

    @Test
    fun `google formatted address drops the place name when the address already contains it`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Stationsplein", address = "Stationsplein 1, Amsterdam")))

        val outcome = f.service.resolve("Stationsplein") as AddressResolveOutcome.Resolved
        val destination = outcome.destination as RouteDestination.Coordinates

        assertEquals("Stationsplein 1, Amsterdam", destination.label)
    }

    @Test
    fun `google candidates are deduplicated case-insensitively and capped at five`() = runBlocking {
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
    fun `a failing google search falls through to the android geocoder`() = runBlocking {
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
    fun `when the android geocoder is absent and google has no key the result is unresolved`() = runBlocking {
        val f = Fixture()
        every { Geocoder.isPresent() } returns false

        assertEquals(AddressResolveOutcome.Unresolved, f.service.resolve("Nowhere lane"))
        coVerify(exactly = 0) { f.googlePlaces.search(any(), any(), any(), any(), any()) }
    }

    // --- B1 ambiguity (B-NAV): no-house-number text must surface several matches, while
    // unambiguous text still resolves to one. Coordinates below use ~111.19 m per 0.001 degree
    // of latitude, so the offsets name the merge radius (200 m) from both sides.

    private fun latNorth(baseLat: Double, meters: Double): Double = baseLat + meters / 111_194.93

    @Test
    fun `no house number google hit plus a distinct geocoder street becomes candidates with combined backend`() =
        runBlocking {
            val f = Fixture()
            f.apiKey = "key"
            f.googleReturns(listOf(f.place("Kerkstraat, Haarlem", lat = 52.38, lon = 4.65)))
            androidReturns(
                listOf(
                    platformAddress(
                        listOf("Kerkstraat, Amsterdam"),
                        lat = latNorth(52.38, 5_000.0),
                        lon = 4.65,
                    ),
                ),
            )

            val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Candidates

            assertEquals(GeocodeChain.BACKEND_GOOGLE_GEOCODER, outcome.backend)
            assertEquals(
                listOf("Kerkstraat, Haarlem", "Kerkstraat, Amsterdam"),
                outcome.candidates.map { it.formatted },
            )
        }

    @Test
    fun `same formatted text 300 metres apart merges into one resolved google hit`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Haarlem", lat = 52.38, lon = 4.65)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Kerkstraat, Haarlem"),
                    lat = latNorth(52.38, 300.0),
                    lon = 4.65,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat Haarlem") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        assertTrue("no house number in the query stays approximate", outcome.approximate)
        val destination = outcome.destination as RouteDestination.Coordinates
        assertEquals(52.38, destination.lat, 1e-9)
        assertEquals("Kerkstraat, Haarlem", destination.label)
    }

    @Test
    fun `differently worded subset hits 150 metres apart merge into one resolved`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Amsterdam", lat = 52.37, lon = 4.89)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Kerkstraat, 1012 AB Amsterdam, Nederland"),
                    lat = latNorth(52.37, 150.0),
                    lon = 4.89,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat Amsterdam") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        val destination = outcome.destination as RouteDestination.Coordinates
        assertEquals("Kerkstraat, Amsterdam", destination.label)
    }

    @Test
    fun `differently worded subset hits 300 metres apart stay candidates`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Amsterdam", lat = 52.37, lon = 4.89)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Kerkstraat, 1012 AB Amsterdam, Nederland"),
                    lat = latNorth(52.37, 300.0),
                    lon = 4.89,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat Amsterdam") as AddressResolveOutcome.Candidates

        assertEquals(GeocodeChain.BACKEND_GOOGLE_GEOCODER, outcome.backend)
        assertEquals(2, outcome.candidates.size)
    }

    @Test
    fun `equal text without coordinates on one side still merges into the google hit`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        // Invalid coordinates: the google candidate carries no point, so no distance exists.
        f.googleReturns(listOf(f.place("Kerkstraat, Haarlem", lat = 999.0, lon = 4.65)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Kerkstraat, Haarlem"),
                    lat = 52.38,
                    lon = 4.65,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat Haarlem") as AddressResolveOutcome.Resolved

        // Equal normalized text merges before any distance is consulted; without that order
        // the missing coordinates would keep two candidates instead of resolving.
        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        assertEquals("Kerkstraat, Haarlem", outcome.destination.label)
    }

    @Test
    fun `differently worded hits without a distance do not merge`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Haarlem", lat = 999.0, lon = 4.65)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Kerkstraat, Haarlem Centrum"),
                    lat = 52.38,
                    lon = 4.65,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat Haarlem") as AddressResolveOutcome.Candidates

        // Different text plus no distance between the points: not the same place, even though
        // the word sets are subsets of each other and the primary names agree.
        assertEquals(GeocodeChain.BACKEND_GOOGLE_GEOCODER, outcome.backend)
        assertEquals(
            listOf("Kerkstraat, Haarlem", "Kerkstraat, Haarlem Centrum"),
            outcome.candidates.map { it.formatted },
        )
    }

    @Test
    fun `Nieuwe Kerkstraat 150 metres from Kerkstraat stays candidates instead of a silent pick`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Haarlem", lat = 52.38, lon = 4.65)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Nieuwe Kerkstraat, Haarlem"),
                    lat = latNorth(52.38, 150.0),
                    lon = 4.65,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Candidates

        assertEquals(GeocodeChain.BACKEND_GOOGLE_GEOCODER, outcome.backend)
        assertEquals(
            listOf("Kerkstraat, Haarlem", "Nieuwe Kerkstraat, Haarlem"),
            outcome.candidates.map { it.formatted },
        )
    }

    @Test
    fun `same street name in different cities does not merge from a shared locality token`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Amsterdam", lat = 52.37, lon = 4.89)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Kerkstraat, Haarlem"),
                    lat = latNorth(52.37, 150.0),
                    lon = 4.89,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Candidates

        assertEquals(2, outcome.candidates.size)
    }

    @Test
    fun `geocoder hit sharing no significant query word is dropped even when nearby`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Amsterdam", lat = 52.37, lon = 4.89)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Damrak, Amsterdam"),
                    lat = latNorth(52.37, 150.0),
                    lon = 4.89,
                ),
            ),
        )

        // The geocoder hit shares no significant word with the query, so matchesQuery drops
        // it before sameCandidate is consulted; proximity to the google hit is irrelevant
        // and the google hit resolves alone.
        val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        assertEquals("Kerkstraat, Amsterdam", outcome.destination.label)
    }

    @Test
    fun `generic article in the geocoder primary name does not stop a merge`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Amsterdam", lat = 52.37, lon = 4.89)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("The Kerkstraat, Amsterdam"),
                    lat = latNorth(52.37, 150.0),
                    lon = 4.89,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Resolved

        // The primary names are equal only because "the" is a generic token: with
        // GENERIC_NAME_TOKENS empty the primaries would differ and this would be Candidates.
        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        assertEquals("Kerkstraat, Amsterdam", outcome.destination.label)
    }

    @Test
    fun `country word alone does not make a geocoder hit a query match`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Haarlem", lat = 52.38, lon = 4.65)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Damrak, Nederland"),
                    lat = latNorth(52.38, 5_000.0),
                    lon = 4.65,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat, Nederland") as AddressResolveOutcome.Resolved

        // "nederland" is generic on both sides, so the geocoder hit shares no significant
        // query word and is dropped. With GENERIC_NAME_TOKENS empty it would intersect on
        // "nederland" and surface as a second candidate 5 km away.
        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        assertEquals("Kerkstraat, Haarlem", outcome.destination.label)
    }

    @Test
    fun `geocoder hit sharing no significant query word is dropped as a fuzzy prefix match`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Haarlem", lat = 52.38, lon = 4.65)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Damrak, Amsterdam"),
                    lat = latNorth(52.38, 5_000.0),
                    lon = 4.65,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        assertTrue(outcome.approximate)
    }

    @Test
    fun `geocoder hit with only generic words has no significant token to match the query`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Kerkstraat, Haarlem", lat = 52.38, lon = 4.65)))
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Straat, Nederland"),
                    lat = latNorth(52.38, 5_000.0),
                    lon = 4.65,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Resolved

        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        assertEquals("Kerkstraat, Haarlem", outcome.destination.label)
    }

    @Test
    fun `house number forms are exact and never become candidates from the geocoder cross check`() = runBlocking {
        val houseQueries = listOf(
            "Kerkstraat 12",
            "Kerkstraat 12a",
            "Kerkstraat 12A",
            "12 Kerkstraat",
            "Kerkstraat 10-12",
            "Kerkstraat 10-12a",
        )
        houseQueries.forEach { query ->
            val f = Fixture()
            f.apiKey = "key"
            // A house-level Google match (street_address): only then is a house-number query
            // exact under D3.2, alongside resolving directly without a candidate cross-check.
            f.googleReturns(
                listOf(
                    f.place(
                        "Kerkstraat, Haarlem",
                        lat = 52.38,
                        lon = 4.65,
                        types = listOf("street_address"),
                    ),
                ),
            )
            // A distinct matching-token hit: consulted, it would surface as a second candidate.
            androidReturns(
                listOf(
                    platformAddress(
                        listOf("Nieuwe Kerkstraat, Haarlem"),
                        lat = latNorth(52.38, 5_000.0),
                        lon = 4.65,
                    ),
                ),
            )

            val outcome = f.service.resolve(query)

            val resolved = outcome as? AddressResolveOutcome.Resolved
            assertNotNull("house query=$query outcome=$outcome", resolved)
            assertEquals("house query=$query", false, resolved!!.approximate)
            assertEquals("house query=$query", GeocodeChain.BACKEND_GOOGLE, resolved.backend)
        }
    }

    @Test
    fun `ordinals and postcodes are not house numbers so the cross check surfaces candidates`() = runBlocking {
        val noHouseQueries = listOf(
            "Kerkstraat 2e",
            "Kerkstraat 2E",
            "5th Avenue",
            "Kerkstraat 1st",
            "Kerkstraat 1012 AB",
            "1012 AB Kerkstraat",
            "Kerkstraat",
        )
        noHouseQueries.forEach { query ->
            val f = Fixture()
            f.apiKey = "key"
            f.googleReturns(listOf(f.place("Kerkstraat, Haarlem", lat = 52.38, lon = 4.65)))
            androidReturns(
                listOf(
                    platformAddress(
                        listOf("Nieuwe Kerkstraat, Haarlem"),
                        lat = latNorth(52.38, 5_000.0),
                        lon = 4.65,
                    ),
                ),
            )

            val outcome = f.service.resolve(query)

            assertTrue(
                "no-house query=$query outcome=$outcome",
                outcome is AddressResolveOutcome.Candidates,
            )
            val candidates = outcome as AddressResolveOutcome.Candidates
            assertEquals("no-house query=$query", GeocodeChain.BACKEND_GOOGLE_GEOCODER, candidates.backend)
            assertEquals("no-house query=$query", 2, candidates.candidates.size)
        }
    }

    @Test
    fun `several google hits stay candidates and the geocoder adds none`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.place("Kerkstraat, Haarlem", lat = 52.38, lon = 4.65),
                f.place("Kerkstraat, Amsterdam", lat = 52.37, lon = 4.89),
            ),
        )
        androidReturns(
            listOf(
                platformAddress(
                    listOf("Kerkstraat, Utrecht"),
                    lat = 52.09,
                    lon = 5.12,
                ),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Candidates

        assertEquals(GeocodeChain.BACKEND_GOOGLE, outcome.backend)
        assertEquals(
            listOf("Kerkstraat, Haarlem", "Kerkstraat, Amsterdam"),
            outcome.candidates.map { it.formatted },
        )
    }

    @Test
    fun `android-only multiple hits become candidates with the geocoder backend`() = runBlocking {
        val f = Fixture()
        androidReturns(
            listOf(
                platformAddress(listOf("Kerkstraat, Haarlem"), lat = 52.38, lon = 4.65),
                platformAddress(listOf("Kerkstraat, Amsterdam"), lat = 52.37, lon = 4.89),
            ),
        )

        val outcome = f.service.resolve("Kerkstraat") as AddressResolveOutcome.Candidates

        assertEquals(GeocodeChain.BACKEND_GEOCODER, outcome.backend)
        assertEquals(2, outcome.candidates.size)
    }

    @Test
    fun `google search receives no location bias when the location port has no fix`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.location.fix = null
        var capturedLocation: RouteAnchor? = RouteAnchor(0.0, 0.0)
        coEvery { f.googlePlaces.search(any(), any(), any(), any(), any()) } coAnswers {
            capturedLocation = thirdArg()
            Result.success(listOf(f.place("Central Station", address = "Stationsplein 1")))
        }

        f.service.resolve("Central Station")

        assertNull(capturedLocation)
    }

    @Test
    fun `anchor returns the coordinates of a resolved destination`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Central Station", address = "Stationsplein 1")))

        assertEquals(RouteAnchor(52.37, 4.89), f.service.anchor("Central Station"))
    }

    @Test
    fun `anchor returns the first candidate that carries coordinates`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(
            listOf(
                f.place("No coords", address = "Far away 9", lat = 999.0, lon = 5.0),
                f.place("With coords", address = "Near street 2", lat = 52.1, lon = 5.1),
            ),
        )

        assertEquals(RouteAnchor(52.1, 5.1), f.service.anchor("ambiguous street"))
    }

    @Test
    fun `anchor is null for a text-only resolved destination`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(listOf(f.place("Somewhere", address = "Far away 9", lat = 999.0, lon = 5.0)))

        assertNull(f.service.anchor("Somewhere"))
    }

    @Test
    fun `anchor is null when the chain finds nothing and for blank queries`() = runBlocking {
        val f = Fixture()
        f.apiKey = "key"
        f.googleReturns(emptyList())

        assertNull(f.service.anchor("Nowhere lane"))
        assertNull(f.service.anchor("   "))
    }

    @Test
    fun `lookup maps a resolved destination to a single candidate`() = runBlocking {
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
    fun `lookup maps unresolved to empty candidates with a blank backend`() = runBlocking {
        val f = Fixture()

        val outcome = f.service.lookup("Nowhere lane") as AddressLookupOutcome.Candidates

        assertTrue(outcome.candidates.isEmpty())
        assertEquals("", outcome.backend)
    }
}
