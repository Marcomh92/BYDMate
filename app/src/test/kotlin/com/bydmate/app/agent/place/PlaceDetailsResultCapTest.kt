package com.bydmate.app.agent.place

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.agent.cards.TravelBasis
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.mockk
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class CapChoicePresenter(var showResult: Boolean = true) : ChoicePresenter {
    override fun isAvailable(): Boolean = true
    override fun show(session: ChoiceSession): Boolean = showResult
    override fun hide(choiceId: String) = Unit
}

private class CapLocation : CurrentLocationSource {
    override fun current(): RouteAnchor? = RouteAnchor(55.75, 37.61)
}

/**
 * Byte-budget contract of [PlaceDetailsToolContributor]: every result shape the tool returns —
 * single found, multi-match choice, failures — fits the 1,200-byte append cap (INV-301) even
 * with escaping-heavy content, rounds coordinates to 5 decimals, and omits unknown fields.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PlaceDetailsResultCapTest {

    private val resolver = mockk<PlaceDetailsResolver>()
    private val travel = mockk<PlaceTravelTime>()
    private val settings = mockk<SettingsRepository>()
    private lateinit var choices: ChoiceSessionManager
    private val gate = CardEmissionGate()
    private val navState = NavigationStateStore()
    private val navResolver = mockk<NavigationProviderResolver>()
    private lateinit var cards: FakeCardPresenter
    private lateinit var contributor: PlaceDetailsToolContributor

    @Before
    fun setup() {
        val clock = ChoiceClock { 0L }
        choices = ChoiceSessionManager(CapChoicePresenter(), clock, ChoiceSelectionBridge(clock))
        cards = FakeCardPresenter()
        val context = ApplicationProvider.getApplicationContext<Application>()
        contributor = PlaceDetailsToolContributor(
            resolver, travel, settings, CapLocation(), choices, gate, navState, navResolver, context,
            AppStrings(context),
        )
        contributor.injectCardPresenter(cards)
        coEvery { settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "") } returns "k"
        coEvery { travel.estimate(any(), any(), any()) } returns
            TravelEstimate(300, 1500, TravelBasis.TRAFFIC_AWARE)
    }

    @Test
    fun `escaping-heavy single found still fits 1200 bytes`() = runTest {
        val hostile = PlaceDetails(
            name = """"Экранированная" \ аптека 😂 ${"あ".repeat(150)}""",
            address = """Улица "Ленина", д. 1 \\ подъезд ${"中".repeat(60)}""",
            lat = 55.751234,
            lon = 37.617891,
            hoursToday = """"09:00"–"18:00", перерыв 😷 ${"ü".repeat(40)}""",
            id = "osm:node/1",
        )
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(hostile))

        val text = contributor.execute(call(), args("Аптека"))!!

        assertTrue(text.toByteArray(StandardCharsets.UTF_8).size <= 1_200)
        val result = JSONObject(text)
        assertEquals(true, result.getBoolean("ok"))
        assertEquals("found", result.getString("status"))
        assertTrue(result.getString("name").isNotBlank())
    }

    @Test
    fun `five max-length options fit 1200 bytes`() = runTest {
        val many = (1..6).map {
            PlaceDetails("$it-" + "А".repeat(60), "Ленина $it", 55.75 + it * 0.001, 37.61, null, id = "osm:node/$it")
        }
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", many)

        val text = contributor.execute(call(), args("Аптека"))!!

        assertTrue(text.toByteArray(StandardCharsets.UTF_8).size <= 1_200)
        assertEquals(5, JSONObject(text).getJSONArray("options").length())
    }

    @Test
    fun `unknown optionals are omitted, never invented`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(PlaceDetails("Аптека", null, 55.751234, 37.617891, null, id = "osm:node/9")),
            )
        coEvery { travel.estimate(any(), any(), any()) } returns
            TravelEstimate(basis = TravelBasis.DISTANCE_UNKNOWN)

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertTrue(!result.has("address"))
        assertTrue(!result.has("hours"))
        assertTrue(!result.has("hours_status"))
        assertTrue(!result.has("travel_s"))
        assertTrue(!result.has("travel_m"))
        assertEquals("distance_unknown", result.getString("travel_basis"))
        assertTrue(result.getString("hint").contains("GPS"))
    }

    @Test
    fun `coordinates round to five decimals with a lat-lon destination`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    PlaceDetails("Точка", null, 55.123456789, 37.987654321, null, id = "osm:node/3"),
                ),
            )

        val result = JSONObject(contributor.execute(call(), args("Точка"))!!)

        assertEquals(55.12346, result.getDouble("lat"), 0.0)
        assertEquals(37.98765, result.getDouble("lon"), 0.0)
        assertEquals("55.12346,37.98765", result.getString("destination"))
    }

    @Test
    fun `choice detail clips to 60 bytes with the today prefix`() = runTest {
        val longHours = "09:00–18:00, перерыв 13:00–14:00, " + "дополнительная информация ".repeat(10)
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    PlaceDetails("А", null, 55.75, 37.61, longHours, id = "osm:node/1"),
                    PlaceDetails("Б", null, 55.76, 37.62, "10:00–20:00", id = "osm:node/2"),
                ),
            )

        contributor.execute(call(), args("Аптека"))

        val detail = choices.current()?.options?.first()?.detail
        assertTrue(detail != null && detail.startsWith("сегодня "))
        assertTrue(detail!!.toByteArray(StandardCharsets.UTF_8).size <= 60)
    }

    @Test
    fun `clipBytes returns empty at or below the ellipsis budget`() {
        // The ellipsis itself costs 3 bytes: anything at or below that cannot carry content.
        assertEquals("", clipBytes("abcd", 2))
        assertEquals("", clipBytes("abcd", 3))
        assertEquals("abcd", clipBytes("abcd", 4))
        assertEquals("a…", clipBytes("abcde", 4))
    }

    @Test
    fun `failure shapes carry ok false with a status and hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("not_found", "ничего рядом")

        val text = contributor.execute(call(), args("Аптека"))!!
        val result = JSONObject(text)

        assertEquals(false, result.getBoolean("ok"))
        assertEquals("not_found", result.getString("status"))
        assertEquals("ничего рядом", result.getString("hint"))
        assertTrue(text.toByteArray(StandardCharsets.UTF_8).size <= 1_200)
    }

    private fun call() = AgentToolCall("1", PlaceDetailsToolContributor.TOOL_NAME, "{}")

    private fun args(query: String): JSONObject = JSONObject().put("query", query)
}
