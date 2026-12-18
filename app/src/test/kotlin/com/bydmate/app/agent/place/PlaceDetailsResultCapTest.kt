package com.bydmate.app.agent.place

import com.bydmate.app.agent.cards.testCardEmissionGate
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.cards.AssistantCard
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
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

private class CapChoicePresenter(var showResult: Boolean = true) : ChoicePresenter {
    override fun isAvailable(): Boolean = true
    override fun show(session: ChoiceSession): Boolean = showResult
    override fun hide(choiceId: String) = Unit
}

private class CapLocation : CurrentLocationSource {
    override fun current(): RouteAnchor? = RouteAnchor(55.75, 37.61)
}

/**
 * No-cap contract of [PlaceDetailsToolContributor]: the removed 1,200-byte append budget and
 * field clipping helpers must not shrink model-visible JSON, the Place card, or choice rows.
 * Long names/addresses/hours/events survive verbatim (escaping-heavy and multi-byte content
 * included); the only remaining limits are semantic (the 5-option overlay ceiling, unknown
 * fields omitted, coordinates rounded to 5 decimals). The removed `clipBytes` helper is gone
 * with the budget it served.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PlaceDetailsResultCapTest {

    private val resolver = mockk<PlaceDetailsResolver>()
    private val travel = mockk<PlaceTravelTime>()
    private val settings = mockk<SettingsRepository>()
    private lateinit var choices: ChoiceSessionManager
    private val gate = testCardEmissionGate()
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
    fun `escaping-heavy single found keeps every field in full past 1200 bytes`() = runTest {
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

        assertTrue(text.toByteArray(Charsets.UTF_8).size > 1_200)
        val result = JSONObject(text)
        assertEquals(true, result.getBoolean("ok"))
        assertEquals("found", result.getString("status"))
        assertEquals(hostile.name, result.getString("name"))
        assertEquals(hostile.address, result.getString("address"))
        assertEquals(hostile.hoursToday, result.getString("hours"))
        val coordinateDestination = String.format(Locale.US, "%.5f,%.5f", hostile.lat, hostile.lon)
        assertEquals(coordinateDestination, result.getString("destination"))

        val card = cards.shown.single() as AssistantCard.Place
        assertEquals(coordinateDestination, card.destination)
        assertEquals(
            com.bydmate.app.agent.cards.CardAction.StartRoute(coordinateDestination),
            card.actions.single(),
        )
        assertEquals(hostile.name, card.name)
        assertEquals(hostile.address, card.address)
        assertEquals(hostile.hoursToday, card.hours)
    }

    @Test
    fun `five options stay semantic while labels keep full length`() = runTest {
        val many = (1..6).map {
            PlaceDetails("$it-" + "А".repeat(60), "Ленина $it", 55.75 + it * 0.001, 37.61, null, id = "osm:node/$it")
        }
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", many)

        val text = contributor.execute(call(), args("Аптека").put("show_choices", true))!!

        val options = JSONObject(text).getJSONArray("options")
        assertEquals(5, options.length())
        for (index in 0 until 5) {
            assertEquals(many[index].name + ", " + many[index].address, options.getString(index))
        }
        assertEquals(many.take(5).map { "${it.name}, ${it.address}" }, choices.current()?.options?.map { it.label })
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
        assertTrue(!result.has("phone"))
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
    fun `choice detail keeps long hours in full behind the today prefix`() = runTest {
        val longHours = "09:00–18:00, перерыв 13:00–14:00, " + "дополнительная информация ".repeat(10)
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    PlaceDetails("А", null, 55.75, 37.61, longHours, id = "osm:node/1"),
                    PlaceDetails("Б", null, 55.76, 37.62, "10:00–20:00", id = "osm:node/2"),
                ),
            )

        contributor.execute(call(), args("Аптека").put("show_choices", true))

        assertEquals("сегодня $longHours", choices.current()?.options?.first()?.detail)
    }

    @Test
    fun `failure shapes carry ok false with a status and hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("not_found", "ничего рядом")

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals(false, result.getBoolean("ok"))
        assertEquals("not_found", result.getString("status"))
        assertEquals("ничего рядом", result.getString("hint"))
    }

    private fun call() = AgentToolCall("1", PlaceDetailsToolContributor.TOOL_NAME, "{}")

    private fun args(query: String): JSONObject = JSONObject().put("query", query)
}
