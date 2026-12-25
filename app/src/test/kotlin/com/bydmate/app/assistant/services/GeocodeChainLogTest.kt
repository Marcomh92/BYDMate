package com.bydmate.app.assistant.services

import android.content.Context
import android.location.Address
import android.location.Geocoder
import com.bydmate.app.agent.place.GooglePlaceDetailsClient
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeLocationPort
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * D3.6 diagnostics of [GeocodeChain]: every single-match resolution logs its backend and
 * precision only. Robolectric solely for the existing [ShadowLog] capture seam (the chain
 * itself runs on fakes/mocks, as in [GeocodeChainTest]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GeocodeChainLogTest {

    @Before
    fun setUp() {
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `resolution log carries backend and precision without the address or coordinates`() = runBlocking {
        val settings = mockk<AssistantSettings>()
        every { settings.voiceLanguage() } returns VoiceLanguage.EN
        coEvery { settings.googleMapsApiKey() } returns "key"
        val googlePlaces = mockk<GooglePlaceDetailsClient>()
        coEvery { googlePlaces.search(any(), any(), any(), any(), any()) } returns Result.success(
            listOf(
                PlaceDetails(
                    name = "Kerkstraat 12, Haarlem",
                    address = null,
                    lat = 52.38,
                    lon = 4.65,
                    hoursToday = null,
                    types = listOf("street_address"),
                ),
            ),
        )
        val chain = GeocodeChain(
            mockk<Context>(relaxed = true),
            settings,
            googlePlaces,
            FakeLocationPort(),
        )

        chain.resolve("Kerkstraat 12, Haarlem")

        val lines = ShadowLog.getLogsForTag("GeocodeChain").map { it.msg }
        assertTrue(
            "backend and precision belong on the resolution line: $lines",
            lines.any {
                it.contains("backend=google_places") && it.contains("precision=HOUSE") &&
                    it.contains("approximate=false")
            },
        )
        assertTrue(
            "no address or coordinate value may be logged: $lines",
            lines.none { it.contains("Kerkstraat") || it.contains("52.38") || it.contains("4.65") },
        )
    }

    @Test
    fun `android geocoder resolution log carries the geocoder backend and house precision`() = runBlocking {
        // No Maps key: the chain falls through to the platform Geocoder, whose
        // sub-thoroughfare makes the match HOUSE precision (D3.1/D3.6).
        val settings = mockk<AssistantSettings>()
        every { settings.voiceLanguage() } returns VoiceLanguage.EN
        coEvery { settings.googleMapsApiKey() } returns ""
        val address = mockk<Address> {
            every { maxAddressLineIndex } returns 1
            every { getAddressLine(0) } returns "Kerkstraat 12"
            every { getAddressLine(1) } returns "Haarlem"
            every { latitude } returns 52.38
            every { longitude } returns 4.65
            every { subThoroughfare } returns "12"
            every { thoroughfare } returns "Kerkstraat"
        }
        mockkStatic(Geocoder::class)
        every { Geocoder.isPresent() } returns true
        mockkConstructor(Geocoder::class)
        every { anyConstructed<Geocoder>().getFromLocationName(any<String>(), any<Int>()) } returns listOf(address)
        // The async overload exists only from API 33; this suite pins sdk 29 (sync path), so
        // stub it only where the runtime class actually carries it.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            every {
                anyConstructed<Geocoder>().getFromLocationName(
                    any<String>(), any<Int>(), any<Geocoder.GeocodeListener>(),
                )
            } answers {
                thirdArg<Geocoder.GeocodeListener>().onGeocode(mutableListOf(address))
                Unit
            }
        }
        val chain = GeocodeChain(
            mockk<Context>(relaxed = true),
            settings,
            mockk<GooglePlaceDetailsClient>(),
            FakeLocationPort(),
        )

        chain.resolve("Kerkstraat 12, Haarlem")

        val lines = ShadowLog.getLogsForTag("GeocodeChain").map { it.msg }
        assertTrue(
            "the android backend belongs on the resolution line: $lines",
            lines.any {
                it.contains("backend=android_geocoder") && it.contains("precision=HOUSE") &&
                    it.contains("approximate=false")
            },
        )
        assertTrue(
            "no address or coordinate value may be logged: $lines",
            lines.none { it.contains("Kerkstraat") || it.contains("52.38") || it.contains("4.65") },
        )
    }
}
