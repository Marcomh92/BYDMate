package com.bydmate.app.agent.poi

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.BraveSearchClient
import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.util.AppStrings
import com.bydmate.app.util.withAppLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Result-mapping contract of [PoiToolContributor]: every [PoiSearchResult] has its own message,
 * labels and failure reasons are carried in full, and the spoken body never carries a detour number.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PoiToolContributorResultTest {

    private val resolver = mockk<PoiBackendResolver>()
    private val geocoder = mockk<WeatherClient>()
    private lateinit var choices: ChoiceSessionManager
    private lateinit var presenter: FakePoiPresenter
    private lateinit var navigation: NavigationStateStore
    private lateinit var contributor: PoiToolContributor
    private lateinit var context: Application

    @Before
    fun setup() {
        presenter = FakePoiPresenter()
        val clock = ChoiceClock { 0L }
        choices = ChoiceSessionManager(presenter, clock, ChoiceSelectionBridge(clock))
        navigation = NavigationStateStore()
        context = ApplicationProvider.getApplicationContext<Application>()
        contributor = PoiToolContributor(resolver, choices, navigation, geocoder, context, AppStrings(context))
    }

    @Test
    fun `found on screen awaits selection with labels`() = runTest {
        shortRoute()
        coEvery { resolver.search(any(), any()) } returns estimate("Лукойл, Ленина 12", "Садко, Мира 3")
        presenter.showResult = true

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("awaiting_selection", result.getString("status"))
        assertEquals("osm", result.getString("source"))
        assertEquals(listOf("Лукойл, Ленина 12", "Садко, Мира 3"), optionsOf(result))
        assertTrue(result.getString("hint").contains("already on screen"))
    }

    @Test
    fun `found without screen is spoken by numbers`() = runTest {
        shortRoute()
        coEvery { resolver.search(any(), any()) } returns estimate("Лукойл, Ленина 12")
        presenter.showResult = false

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("spoken_only", result.getString("status"))
        assertEquals(listOf("Лукойл, Ленина 12"), optionsOf(result))
        assertTrue(result.getString("hint").contains("list the options by number"))
    }

    @Test
    fun `spoken body carries no detour numbers`() = runTest {
        shortRoute()
        coEvery { resolver.search(any(), any()) } returns trafficAware(
            "Лукойл, Ленина двенадцать",
            meters = 1234,
            seconds = 567,
        )
        presenter.showResult = false

        val body = contributor.execute(call(), args("fuel"))!!

        assertFalse(body.contains("1234"))
        assertFalse(body.contains("567"))
        assertTrue(JSONObject(body).getString("status") == "spoken_only")
    }

    @Test
    fun `five long labels are returned in full in both modes`() = runTest {
        shortRoute()
        val labels = listOf("Б", "В", "Г", "Д", "Е").map { "А".repeat(79) + it }
        coEvery { resolver.search(any(), any()) } returns estimate(*labels.toTypedArray())

        presenter.showResult = true
        assertEquals(labels, optionsOf(JSONObject(contributor.execute(call(), args("fuel"))!!)))
        presenter.showResult = false
        assertEquals(labels, optionsOf(JSONObject(contributor.execute(call(), args("fuel"))!!)))
    }

    @Test
    fun `nothing on route names the detour budget`() = runTest {
        shortRoute()
        coEvery { resolver.search(any(), any()) } returns PoiSearchResult.NoCandidates

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertFalse(result.getBoolean("ok"))
        assertEquals("nothing_on_route", result.getString("status"))
        assertTrue(result.getString("message").contains("Did not find anything along the route"))
        assertTrue(result.getString("message").contains("км"))
    }

    @Test
    fun `sampling caveat appears only past two hundred kilometres`() = runTest {
        geocodeOk("Одинцово", 55.67, 37.28)
        geocodeOk("Москва", 55.75, 37.61)
        navigation.set(route(destination = "Москва", stops = listOf("Одинцово")))
        coEvery { resolver.search(any(), any()) } returns PoiSearchResult.NoCandidates

        val near = JSONObject(contributor.execute(call(), args("fuel"))!!).getString("message")
        assertFalse(near.contains("sample"))

        geocodeOk("Мурманск", 68.97, 33.07)
        navigation.set(route(destination = "Мурманск", stops = listOf("Одинцово")))

        val far = JSONObject(contributor.execute(call(), args("fuel"))!!).getString("message")
        assertTrue(far.contains("sample"))
    }

    @Test
    fun `no route from the resolver is not enough points`() = runTest {
        shortRoute()
        coEvery { resolver.search(any(), any()) } returns PoiSearchResult.NoRoute

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("not_enough_points", result.getString("status"))
        assertTrue(result.getString("message").contains("Not enough location data"))
    }

    @Test
    fun `unreachable keeps the no-driving-route wording`() = runTest {
        shortRoute()
        coEvery { resolver.search(any(), any()) } returns PoiSearchResult.Unreachable

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("unreachable", result.getString("status"))
        assertEquals("There is no drivable route to the found places.", result.getString("message"))
    }

    @Test
    fun `failed reason is preserved in full`() = runTest {
        shortRoute()
        val reason = "R".repeat(500)
        coEvery { resolver.search(any(), any()) } returns PoiSearchResult.Failed(reason)

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("search_failed", result.getString("status"))
        assertEquals(reason, result.getString("message"))
    }

    @Test
    fun `geocode failure preserves a long destination name in full`() = runTest {
        val destination = "Н".repeat(80)
        navigation.set(route(destination = destination, stops = emptyList()))
        coEvery { geocoder.geocode(destination, any()) } returns Result.failure(IOException("no such place"))

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("geocode_failed", result.getString("status"))
        assertEquals("not found on the map: $destination", result.getString("message"))
    }

    // U3 §5: with both stored destination coordinates finite, anchorsOf uses them directly and
    // never geocodes the destination text (even when the geocoder would fail for it).
    @Test
    fun `stored destination coordinates anchor the corridor without geocoding the destination`() = runTest {
        geocodeOk("Одинцово", 55.67, 37.28)
        coEvery { geocoder.geocode("Москва", any()) } returns Result.failure(IOException("must not be called"))
        navigation.set(
            NavigationStateStore.Route(
                providerId = "test",
                destination = "Москва",
                waypoints = listOf("Одинцово"),
                startedAtMs = System.currentTimeMillis(),
                destinationLat = 55.75,
                destinationLon = 37.61,
            ),
        )
        val requestSlot = slot<PoiSearchRequest>()
        coEvery { resolver.search(capture(requestSlot), any()) } returns PoiSearchResult.NoCandidates

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("nothing_on_route", result.getString("status"))
        coVerify(exactly = 0) { geocoder.geocode("Москва", any()) }
        val anchors = requestSlot.captured.anchors
        assertEquals(RouteAnchor(55.67, 37.28), anchors[anchors.size - 2])
        assertEquals(RouteAnchor(55.75, 37.61), anchors.last())
    }

    // U3 §5: a destination without both stored coordinates (label-only route) is geocoded.
    @Test
    fun `label-only destination is geocoded into the anchors`() = runTest {
        geocodeOk("Москва", 55.75, 37.61)
        navigation.set(route(destination = "Москва", stops = emptyList()))
        val requestSlot = slot<PoiSearchRequest>()
        coEvery { resolver.search(capture(requestSlot), any()) } returns PoiSearchResult.NoCandidates

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("nothing_on_route", result.getString("status"))
        assertEquals(RouteAnchor(55.75, 37.61), requestSlot.captured.anchors.last())
    }

    // U3 §5: exactly one stored coordinate is not trusted; the label is geocoded instead.
    @Test
    fun `single stored coordinate falls back to geocoding the destination`() = runTest {
        geocodeOk("Москва", 55.75, 37.61)
        navigation.set(
            NavigationStateStore.Route(
                providerId = "test",
                destination = "Москва",
                waypoints = emptyList(),
                startedAtMs = System.currentTimeMillis(),
                destinationLat = 1.0,
                destinationLon = null,
            ),
        )
        val requestSlot = slot<PoiSearchRequest>()
        coEvery { resolver.search(capture(requestSlot), any()) } returns PoiSearchResult.NoCandidates

        contributor.execute(call(), args("fuel"))

        assertEquals(RouteAnchor(55.75, 37.61), requestSlot.captured.anchors.last())
        coVerify(exactly = 1) { geocoder.geocode("Москва", any()) }
    }

    // U3 §5: a waypoint the geocoder cannot place fails honestly before any search, naming it.
    @Test
    fun `unresolvable waypoint fails with geocode_failed and no search`() = runTest {
        geocodeOk("Одинцово", 55.67, 37.28)
        geocodeOk("Москва", 55.75, 37.61)
        coEvery { geocoder.geocode("Незнайка", any()) } returns Result.failure(IOException("no such place"))
        navigation.set(
            route(destination = "Москва", stops = listOf("Одинцово", "Незнайка")),
        )

        val result = JSONObject(contributor.execute(call(), args("fuel"))!!)

        assertEquals("geocode_failed", result.getString("status"))
        assertEquals("not found on the map: Незнайка", result.getString("message"))
        coVerify(exactly = 0) { resolver.search(any(), any()) }
    }

    // L1.5/U3 §5: non-finite stored coordinates are as untrusted as a missing half — the
    // destination label is geocoded instead of anchoring the corridor on NaN.
    @Test
    fun `non-finite stored coordinates fall back to geocoding the destination`() = runTest {
        geocodeOk("Москва", 55.75, 37.61)
        navigation.set(
            NavigationStateStore.Route(
                providerId = "test",
                destination = "Москва",
                waypoints = emptyList(),
                startedAtMs = System.currentTimeMillis(),
                destinationLat = Double.NaN,
                destinationLon = 37.61,
            ),
        )
        val requestSlot = slot<PoiSearchRequest>()
        coEvery { resolver.search(capture(requestSlot), any()) } returns PoiSearchResult.NoCandidates

        contributor.execute(call(), args("fuel"))

        assertEquals(RouteAnchor(55.75, 37.61), requestSlot.captured.anchors.last())
        coVerify(exactly = 1) { geocoder.geocode("Москва", any()) }
    }

    // L1.5: a live GPS fix anchors the corridor first, ahead of the stops and destination.
    @Test
    fun `live location fix anchors the corridor first`() = runTest {
        shortRoute()
        val requestSlot = slot<PoiSearchRequest>()
        coEvery { resolver.search(capture(requestSlot), any()) } returns PoiSearchResult.NoCandidates
        val liveFix = android.location.Location("test").apply {
            latitude = 55.0
            longitude = 37.0
        }
        setLastLocationFix(com.bydmate.app.service.TrackingService.LocationFix(liveFix, isLive = true))
        try {
            contributor.execute(call(), args("fuel"))
        } finally {
            setLastLocationFix(null)
        }

        assertEquals(
            listOf(RouteAnchor(55.0, 37.0), RouteAnchor(55.67, 37.28), RouteAnchor(55.75, 37.61)),
            requestSlot.captured.anchors,
        )
    }

    // L1.5: a stale (non-live) cached fix is omitted — it must not drag the corridor
    // backwards over ground already driven.
    @Test
    fun `stale location fix is omitted from the anchors`() = runTest {
        shortRoute()
        val requestSlot = slot<PoiSearchRequest>()
        coEvery { resolver.search(capture(requestSlot), any()) } returns PoiSearchResult.NoCandidates
        val staleFix = android.location.Location("test").apply {
            latitude = 55.0
            longitude = 37.0
        }
        setLastLocationFix(com.bydmate.app.service.TrackingService.LocationFix(staleFix, isLive = false))
        try {
            contributor.execute(call(), args("fuel"))
        } finally {
            setLastLocationFix(null)
        }

        assertEquals(
            listOf(RouteAnchor(55.67, 37.28), RouteAnchor(55.75, 37.61)),
            requestSlot.captured.anchors,
        )
    }

    @Test
    fun `brave found wires the honest source and aligned hours into the result`() = runTest {
        shortRoute()
        val longHours = "09:00–21:00".repeat(5)
        val ranked = listOf(
            RankedPoi(
                PoiCandidate("b-1", "Кафе", PoiKind.FOOD, 55.05, 37.05, openingHours = longHours),
                detourMeters = 800,
                progressFraction = 0.2,
                basis = DetourBasis.ESTIMATE,
            ),
            RankedPoi(
                PoiCandidate("b-2", "Садко", PoiKind.FOOD, 55.06, 37.06),
                detourMeters = 900,
                progressFraction = 0.3,
                basis = DetourBasis.ESTIMATE,
            ),
        )
        coEvery { resolver.search(any(), any()) } returns
            PoiSearchResult.Found(ranked, DetourBasis.ESTIMATE, source = "brave")
        presenter.showResult = true

        val result = JSONObject(contributor.execute(call(), args("food"))!!)

        // The tool result seen by the model is source-honest with an aligned hours array.
        assertEquals("brave", result.getString("source"))
        val hours = result.getJSONArray("hours")
        assertEquals(2, hours.length())
        assertEquals(longHours, hours.getString(0))
        assertTrue(hours.isNull(1))
        // The presented choice detail leads with today's hours, not the detour.
        val detail = presenter.lastSession?.options?.first()?.detail.orEmpty()
        assertTrue("detail was: $detail", detail.startsWith("сегодня $longHours"))
    }

    @Test
    fun `english choice detail is fully localized with hours and detour`() = runTest {
        shortRoute()
        coEvery { resolver.search(any(), any()) } returns estimateWithHours("Cafe", hours = "закрыто")
        presenter.showResult = true

        withLanguage("en") {
            contributor.execute(call(), args("food"))!!
        }

        val session = presenter.lastSession
        assertEquals("Food along the route", session?.title)
        assertEquals("today closed · detour 100 m (estimate)", session?.options?.first()?.detail)
    }

    @Test
    fun `english choice detail without hours is the localized detour alone`() = runTest {
        shortRoute()
        coEvery { resolver.search(any(), any()) } returns estimate("Cafe")
        presenter.showResult = true

        withLanguage("en") {
            contributor.execute(call(), args("food"))!!
        }

        assertEquals("detour 100 m (estimate)", presenter.lastSession?.options?.first()?.detail)
    }

    @Test
    fun `english overlay carries no russian words`() = runTest {
        shortRoute()
        coEvery { resolver.search(any(), any()) } returns estimateWithHours("Cafe", hours = "закрыто")
        presenter.showResult = true

        withLanguage("en") {
            contributor.execute(call(), args("food"))!!
        }

        val session = presenter.lastSession
        val russian = listOf(
            "сегодня", "крюк", "закрыто", "круглосуточно", "меньше минуты", "оценка", "по пути",
            "км", "мин", "м",
        )
        val texts = listOfNotNull(session?.title) + session?.options?.map { it.detail.orEmpty() }.orEmpty()
        texts.forEach { text ->
            russian.forEach { word ->
                assertFalse("text was: $text", text.contains(word))
            }
        }
    }

    @Test
    fun `model hours stay raw under english display`() = runTest {
        shortRoute()
        val found = estimateWithHours("Cafe", hours = "закрыто")
        coEvery { resolver.search(any(), any()) } returns found
        presenter.showResult = true

        val body = withLanguage("en") {
            contributor.execute(call(), args("food"))!!
        }

        // Display is localized while the model-facing JSON keeps the raw token.
        val detail = presenter.lastSession?.options?.first()?.detail.orEmpty()
        assertEquals("today closed · detour 100 m (estimate)", detail)
        val hours = JSONObject(body).getJSONArray("hours")
        assertEquals("закрыто", hours.getString(0))
        assertEquals(listOf("закрыто"), PoiPresentation.hoursOf(found.ranked))
    }

    @Test
    fun `closed-today model token stays raw russian`() {
        assertEquals("закрыто", BraveSearchClient.CLOSED_TODAY)
    }

    /** [TrackingService.lastLocationFix] has a private setter, so tests install the fix
     *  through the companion backing field. The field's JVM name is mangled for the
     *  `internal` companion property, so it is located by its LocationFix type. */
    private fun setLastLocationFix(fix: com.bydmate.app.service.TrackingService.LocationFix?) {
        val companionField =
            com.bydmate.app.service.TrackingService::class.java.getDeclaredField("Companion")
        companionField.isAccessible = true
        val companion = companionField.get(null)
        val candidates = listOf(
            companion.javaClass to companion,
            com.bydmate.app.service.TrackingService::class.java to null,
        )
        val (ownerClass, target) = candidates.first { (cls, _) ->
            cls.declaredFields.any { it.type.simpleName == "LocationFix" }
        }
        val field = ownerClass.declaredFields.single {
            it.type.simpleName == "LocationFix"
        }
        field.isAccessible = true
        field.set(target, fix)
    }

    private fun call() = AgentToolCall("1", PoiToolContributor.TOOL_FIND_ON_ROUTE, "{}")

    private fun args(kind: String) = JSONObject().put("kind", kind)

    private fun route(
        destination: String,
        stops: List<String>,
    ) = NavigationStateStore.Route("test", destination, stops, System.currentTimeMillis())

    private fun shortRoute() {
        geocodeOk("Одинцово", 55.67, 37.28)
        geocodeOk("Москва", 55.75, 37.61)
        navigation.set(route(destination = "Москва", stops = listOf("Одинцово")))
    }

    private fun geocodeOk(name: String, lat: Double, lon: Double) {
        coEvery { geocoder.geocode(name, any()) } returns
            Result.success(WeatherClient.GeoPoint(lat, lon, name))
    }

    private fun estimate(vararg labels: String): PoiSearchResult.Found =
        PoiSearchResult.Found(labels.mapIndexed { index, label -> ranked(label, index) }, DetourBasis.ESTIMATE)

    private fun trafficAware(label: String, meters: Int, seconds: Int): PoiSearchResult.Found =
        PoiSearchResult.Found(
            listOf(
                RankedPoi(
                    PoiCandidate("id-0", label, PoiKind.FUEL, 55.05, 37.05),
                    detourMeters = meters,
                    detourSeconds = seconds,
                    progressFraction = 0.5,
                    basis = DetourBasis.TRAFFIC_AWARE,
                ),
            ),
            DetourBasis.TRAFFIC_AWARE,
        )

    private fun ranked(label: String, index: Int) = RankedPoi(
        PoiCandidate("id-$index", label, PoiKind.FUEL, 55.0 + index * 0.001, 37.0),
        detourMeters = 100 + index,
        progressFraction = 0.1 * index,
        basis = DetourBasis.ESTIMATE,
    )

    private fun estimateWithHours(label: String, hours: String): PoiSearchResult.Found =
        PoiSearchResult.Found(
            listOf(
                RankedPoi(
                    PoiCandidate("id-0", label, PoiKind.FOOD, 55.05, 37.05, openingHours = hours),
                    detourMeters = 100,
                    progressFraction = 0.5,
                    basis = DetourBasis.ESTIMATE,
                ),
            ),
            DetourBasis.ESTIMATE,
        )

    /**
     * Runs [block] under [code], restoring the previously selected app language afterwards so
     * one locale test can never leak into another.
     */
    private suspend fun <T> withLanguage(code: String, block: suspend () -> T): T =
        withAppLanguage(context, code, block)

    private fun optionsOf(result: JSONObject): List<String> {
        val options = result.getJSONArray("options")
        return (0 until options.length()).map { options.getString(it) }
    }
}

// Logic verified: result mapping per PoiSearchResult, full long labels and failure reasons,
// EN display (title, detail with/without hours, no-Russian leak) with raw model hours, and
// the raw CLOSED_TODAY token.
// Bugs documented: none. Fakes updated: none.
// Review status: self-reviewed against PoiToolContributor contract.
