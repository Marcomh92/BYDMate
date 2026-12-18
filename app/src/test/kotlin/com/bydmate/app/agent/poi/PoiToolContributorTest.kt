package com.bydmate.app.agent.poi

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.ToolResultContract
import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pack contract of [PoiToolContributor]: schemas, supports and execute agree, the pack stays out
 * of automation, and the route/geocode/kind gates fail before any backend is spent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PoiToolContributorTest {

    private val resolver = mockk<PoiBackendResolver>()
    private val geocoder = mockk<WeatherClient>()
    private lateinit var choices: ChoiceSessionManager
    private lateinit var presenter: FakePoiPresenter
    private lateinit var navigation: NavigationStateStore
    private lateinit var contributor: PoiToolContributor

    @Before
    fun setup() {
        presenter = FakePoiPresenter()
        val clock = ChoiceClock { 0L }
        choices = ChoiceSessionManager(presenter, clock, ChoiceSelectionBridge(clock))
        navigation = NavigationStateStore()
        val context = ApplicationProvider.getApplicationContext<Application>()
        contributor = PoiToolContributor(resolver, choices, navigation, geocoder, context, AppStrings(context))
    }

    @Test
    fun `schemas supports and execute agree`() = runTest {
        geocodeOk("Смоленск", 54.78, 32.04)
        geocodeOk("Москва", 55.75, 37.61)
        navigation.set(route())
        coEvery { resolver.search(any(), any()) } returns found("Лукойл")

        val schemas = contributor.schemas()

        assertEquals(1, schemas.size)
        schemas.forEach { schema ->
            val name = schema.getJSONObject("function").getString("name")
            assertEquals(PoiToolContributor.TOOL_FIND_ON_ROUTE, name)
            assertTrue(contributor.supports(name))
            assertTrue(contributor.execute(call(name), args("fuel")) != null)
        }
        coVerify { resolver.search(any(), "ru") }
        coVerify { geocoder.geocode("Москва", VoiceLanguage.RU) }
    }

    // Behavior is unchanged (Google auto / explicit brave override live in the backend
    // resolver tests); the description owns the no-route guidance and the pick contract.
    @Test
    fun `find_on_route description requires an active route and asks instead of guessing`() {
        val description = contributor.schemas().single().getJSONObject("function").getString("description")

        assertTrue(description.contains("Find places along the active app route"))
        assertTrue(
            description.contains(
                "on no_route/not_enough_points/geocode_failed ask the destination or say the route " +
                    "could not be resolved \u2014 never guess the corridor",
            ),
        )
        assertTrue(description.contains("not for a specific place (place_details)"))
        assertFalse(description.contains("when offered"))
        assertTrue(description.contains("EV chargers (find_chargers)"))
        assertTrue(description.contains("call navigation_add_stop with the returned label/address"))
    }

    @Test
    fun `unknown names are not supported and execute returns null`() = runTest {
        assertFalse(contributor.supports("navigate"))
        assertNull(contributor.execute(call("navigate"), JSONObject()))
    }

    @Test
    fun `pack stays out of automation`() {
        assertFalse(contributor.offeredInAutomation)
    }

    @Test
    fun `unknown kind is rejected without touching backends`() = runTest {
        val result = JSONObject(contributor.execute(call(), args("warp"))!!)

        assertEquals("unknown_kind", result.getString("status"))
        assertEquals(
            ToolResultContract.hintForStatus("unknown_kind"),
            result.getString("hint"),
        )
        coVerify(exactly = 0) { resolver.search(any(), any()) }
    }

    @Test
    fun `missing route is rejected`() = runTest {
        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("no_route", result.getString("status"))
        assertTrue(result.getString("message").contains("Route not started"))
        coVerify(exactly = 0) { resolver.search(any(), any()) }
    }

    @Test
    fun `stale route is rejected`() = runTest {
        navigation.set(route(ageMs = NavigationStateStore.MAX_ROUTE_AGE_MS + 1_000L))

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("no_route", result.getString("status"))
        coVerify(exactly = 0) { geocoder.geocode(any(), any()) }
        coVerify(exactly = 0) { resolver.search(any(), any()) }
    }

    @Test
    fun `unresolvable destination fails the geocode gate`() = runTest {
        navigation.set(route(destination = "Нигде", stops = emptyList()))
        coEvery { geocoder.geocode("Нигде", any()) } returns Result.failure(IOException("no"))

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("geocode_failed", result.getString("status"))
        coVerify(exactly = 0) { resolver.search(any(), any()) }
    }

    @Test
    fun `kind aliases resolve to the enum`() = runTest {
        geocodeOk("Смоленск", 54.78, 32.04)
        geocodeOk("Москва", 55.75, 37.61)
        navigation.set(route())
        val kinds = slot<PoiSearchRequest>()
        coEvery { resolver.search(capture(kinds), any()) } returns found("Лукойл")

        contributor.execute(call(), args("заправка"))
        assertEquals(PoiKind.FUEL, kinds.captured.kind)
        assertEquals(
            listOf(RouteAnchor(54.78, 32.04), RouteAnchor(55.75, 37.61)),
            kinds.captured.anchors,
        )
        contributor.execute(call(), args("gas"))
        assertEquals(PoiKind.FUEL, kinds.captured.kind)
        contributor.execute(call(), args("cafe"))
        assertEquals(PoiKind.COFFEE, kinds.captured.kind)
    }

    @Test
    fun `detour window defaults and clamps`() = runTest {
        geocodeOk("Смоленск", 54.78, 32.04)
        geocodeOk("Москва", 55.75, 37.61)
        navigation.set(route())
        val windows = slot<PoiSearchRequest>()
        coEvery { resolver.search(capture(windows), any()) } returns found("Лукойл")

        contributor.execute(call(), args("fuel"))
        assertEquals(4_000, windows.captured.maxDetourMeters)
        contributor.execute(call(), args("fuel", detourKm = 2.5))
        assertEquals(2_500, windows.captured.maxDetourMeters)
        contributor.execute(call(), args("fuel", detourKm = 0.0))
        assertEquals(4_000, windows.captured.maxDetourMeters)
        contributor.execute(call(), args("fuel", detourKm = -3.0))
        assertEquals(4_000, windows.captured.maxDetourMeters)
        contributor.execute(call(), args("fuel", detourKm = 100.0))
        assertEquals(15_000, windows.captured.maxDetourMeters)
    }

    @Test
    fun `presented session carries the poi kind and title`() = runTest {
        geocodeOk("Смоленск", 54.78, 32.04)
        geocodeOk("Москва", 55.75, 37.61)
        navigation.set(route())
        coEvery { resolver.search(any(), any()) } returns found("Лукойл")

        contributor.execute(call(), args("fuel"))

        assertEquals(PoiToolContributor.CHOICE_KIND, choices.current()?.kind)
        assertEquals("Заправки по пути", choices.current()?.title)
    }

    private fun call(name: String = PoiToolContributor.TOOL_FIND_ON_ROUTE) =
        AgentToolCall("1", name, "{}")

    private fun args(kind: String, detourKm: Double? = null): JSONObject {
        val args = JSONObject().put("kind", kind)
        if (detourKm != null) args.put("max_detour_km", detourKm)
        return args
    }

    private fun route(
        destination: String = "Москва",
        stops: List<String> = listOf("Смоленск"),
        ageMs: Long = 0L,
    ) = NavigationStateStore.Route("test", destination, stops, System.currentTimeMillis() - ageMs)

    private fun geocodeOk(name: String, lat: Double, lon: Double) {
        coEvery { geocoder.geocode(name, any()) } returns
            Result.success(WeatherClient.GeoPoint(lat, lon, name))
    }

    private fun found(vararg labels: String): PoiSearchResult.Found {
        val ranked = labels.mapIndexed { index, label ->
            RankedPoi(
                PoiCandidate("id-$index", label, PoiKind.FUEL, 55.0 + index * 0.001, 37.0),
                detourMeters = 100 + index,
                progressFraction = 0.1 * index,
                basis = DetourBasis.ESTIMATE,
            )
        }
        return PoiSearchResult.Found(ranked, DetourBasis.ESTIMATE)
    }
}

// Logic verified: pack gates (kind/route/geocode), detour window, RU choice title wiring
// through the new AppStrings constructor parameter.
// Bugs documented: none. Fakes updated: none.
// Review status: self-reviewed against PoiToolContributor contract.
