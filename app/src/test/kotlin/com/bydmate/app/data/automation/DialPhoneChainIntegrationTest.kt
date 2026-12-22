package com.bydmate.app.data.automation

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.CurrentLocationSource
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.agent.place.PlaceDetailsResolver
import com.bydmate.app.agent.place.PlaceLookupResult
import com.bydmate.app.agent.place.PlaceTravelTime
import com.bydmate.app.agent.place.TravelBasis
import com.bydmate.app.agent.place.TravelEstimate
import com.bydmate.app.agent.poi.PoiBackendResolver
import com.bydmate.app.agent.poi.PoiSearchResult
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.core.dialableNumber
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.services.GeocodeChain
import com.bydmate.app.assistant.services.PlaceSearchService
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Item-5 dial chain end to end: one raw stored number through `PhoneNumbers.dialString`
 * (and its `dialableNumber` alias), the automation dispatcher's `tel:` intent,
 * `ContactNormalizer.normalizeNumber` matching keys, and `PlaceSearchService` place records.
 * The per-function suites pin each stage alone; this file pins that the stages agree:
 * every raw verdict (dialable or not) is the same everywhere, international trunk-zero
 * forms dial and key identically, no dispatcher URI carries a raw space or `%20`, a
 * service code keeps `#` encoded, and a number with no dialable digit falls back raw.
 */
// Robolectric for a real Intent: the android.jar stub hands back null from addFlags.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DialPhoneChainIntegrationTest {

    private val context = mockk<Context>(relaxed = true) {
        every { getSystemService(Context.NOTIFICATION_SERVICE) } returns
            mockk<NotificationManager>(relaxed = true)
    }
    private val dispatcher = testDispatcher(context = context)
    private val dialedIntents = mutableListOf<Intent>()

    private fun callAction(phone: String): ActionDef = ActionDef(
        command = "call",
        displayName = "c",
        kind = "call",
        payload = """{"phone":"$phone"}""",
    )

    private suspend fun dispatchToIntents(phone: String): Intent {
        dialedIntents.clear()
        every { context.startActivity(any<Intent>()) } answers {
            dialedIntents += firstArg<Intent>()
            Unit
        }
        val result = dispatcher.dispatch(callAction(phone), null)
        assertTrue("dispatch of $phone succeeds", result.success)
        return dialedIntents.single()
    }

    /**
     * [PlaceSearchService] over mocked leaves, mirroring `PlaceSearchServiceTest`'s fixture.
     *
     * Linked duplicate, intentionally kept local: `PlaceSearchServiceTest.Fixture` is private
     * to its file in another package and no shared place-search fixture exists in
     * `assistant/testkit`, so extracting one would require editing that other suite (out of
     * scope here). This chain test needs only the minimal stubs below (English voice language,
     * empty keys, no POI candidates, no anchor, no Brave details, unknown travel) plus its own
     * [recordPhoneFor] helper. Keep the two fixtures in sync: if a `PlaceSearchService`
     * constructor argument or leaf contract changes, update both.
     */
    private class PlaceFixture {
        val resolver: PlaceDetailsResolver = mockk()
        val travel: PlaceTravelTime = mockk()
        val poi: PoiBackendResolver = mockk()
        val geocoder: WeatherClient = mockk()
        val geocodeChain: GeocodeChain = mockk()
        val settings: AssistantSettings = mockk()
        val navigation = NavigationStateStore()
        val location = object : CurrentLocationSource {
            override fun current(): RouteAnchor? = RouteAnchor(52.0, 5.0)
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
            coEvery { geocodeChain.anchor(any()) } returns null
            coEvery { resolver.braveRefDetails(any()) } returns null
            coEvery { travel.estimate(any(), any(), any()) } returns
                TravelEstimate(seconds = null, meters = null, basis = TravelBasis.DISTANCE_UNKNOWN)
        }

        /** The record phone a `here` search carries for a backend phone of [raw]. */
        suspend fun recordPhoneFor(raw: String?): String? {
            coEvery { resolver.lookup(any(), any(), any(), any()) } returns PlaceLookupResult.Found(
                "google",
                listOf(
                    PlaceDetails(
                        name = "Place",
                        address = "Street 1",
                        lat = 52.0,
                        lon = 5.0,
                        hoursToday = null,
                        id = "google:1",
                        phone = raw,
                    ),
                ),
            )
            val outcome = service.search(PlaceSearchRequest(query = "place"))
            return (outcome as PlaceSearchOutcome.Matches).places.single().phone
        }

        private companion object {
            const val NOW_MS = 1_700_000_000_000L
        }
    }

    // Trunk-zero and separator spellings dial the cleaned number: no raw space, no %20,
    // no surviving (0) group, and `#` in a service code stays percent-encoded in the URI.
    // The `*123#` row intentionally repeats the `ActionDispatcherDialTest` row so this chain
    // file documents the full agreement table in one place; the trunk-zero rows are new.
    @Test fun `dispatcher dials trunk-zero and separator forms as clean tel URIs`() = runTest {
        val table = listOf(
            "+31 (0)6 12345678" to "tel:+31612345678",
            "0031 (0)6 12345678" to "tel:+31612345678",
            "0031 6 1234 5678" to "tel:+31612345678",
            "06-12345678" to "tel:0612345678",
            "*123#" to "tel:*123%23",
        )
        for ((raw, expectedUri) in table) {
            val intent = dispatchToIntents(raw)
            assertEquals("raw number $raw", Intent.ACTION_DIAL, intent.action)
            assertEquals("raw number $raw", expectedUri, intent.data.toString())
            assertFalse("raw number $raw carries no encoded space", intent.data.toString().contains("%20"))
            assertFalse("raw number $raw carries no raw space", intent.data.toString().contains(' '))
        }
    }

    // A bare international prefix holds no dialable digit, so dialString is null and the
    // dispatcher falls back to the raw phone in the tel URI, exactly as before the fix.
    @Test fun `dispatcher falls back to the raw phone when dialString holds no digit`() = runTest {
        val intent = dispatchToIntents("00")

        assertEquals(Intent.ACTION_DIAL, intent.action)
        assertEquals("tel:00", intent.data.toString())
    }

    // One agreement matrix across all four stages: the dialString verdict, the
    // dialableNumber alias and the place-record phone (trimmed display text kept exactly
    // when dialable) must never disagree, and international trunk-zero forms key in
    // ContactNormalizer exactly as they dial.
    @Test fun `dialability verdicts agree across dialString dialableNumber normalize and place records`() =
        runTest {
            val f = PlaceFixture()
            val table = listOf<Pair<String?, String?>>(
                "+31 (0)6 12345678" to "+31612345678",
                "0031 (0)6 12345678" to "+31612345678",
                "0031 6 1234 5678" to "+31612345678",
                "*123#" to "*123#",
                "06-12345678" to "0612345678",
                "  +31 6 1234 5678  " to "+31612345678",
                "00" to null,
                "no digits here" to null,
                null to null,
            )
            for ((raw, expectedDial) in table) {
                assertEquals("dialString of <$raw>", expectedDial, dialString(raw))
                assertEquals("dialableNumber of <$raw>", expectedDial, dialableNumber(raw))
                val expectedRecordPhone = expectedDial?.let { raw?.trim() }
                assertEquals("place record phone of <$raw>", expectedRecordPhone, f.recordPhoneFor(raw))
            }
            val international = listOf(
                "+31 (0)6 12345678",
                "0031 (0)6 12345678",
                "0031 6 1234 5678",
                "+31612345678",
            )
            for (raw in international) {
                assertEquals(
                    "normalizeNumber of $raw keys like its dialed digits",
                    dialString(raw),
                    ContactNormalizer.normalizeNumber(raw),
                )
            }
        }
}
