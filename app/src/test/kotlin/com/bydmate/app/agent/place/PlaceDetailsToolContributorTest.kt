package com.bydmate.app.agent.place

import com.bydmate.app.agent.cards.testCardEmissionGate
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.PlaceDialOutcome
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.CardSurfaceHints
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.agent.cards.testCardSurfaceArbiter
import com.bydmate.app.agent.cards.TravelBasis
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoiceOutcome
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.nav.NavigationCapabilities
import com.bydmate.app.agent.nav.NavigationProvider
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.util.AppStrings
import com.bydmate.app.util.withAppLanguage
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class FakeChoicePresenter(var showResult: Boolean = true) : ChoicePresenter {
    var lastSession: ChoiceSession? = null
        private set

    override fun isAvailable(): Boolean = true

    override fun show(session: ChoiceSession): Boolean {
        lastSession = session
        return showResult
    }

    override fun hide(choiceId: String) = Unit
}

private class FakeLocation(var fix: RouteAnchor? = RouteAnchor(55.75, 37.61)) : CurrentLocationSource {
    override fun current(): RouteAnchor? = fix
}

private class FakePlaceStarter : CallStarter {
    val calls = mutableListOf<String>()

    override suspend fun start(normalizedNumber: String): CallOutcome {
        calls += normalizedNumber
        return CallOutcome.Started
    }
}

/**
 * Flow contract of [PlaceDetailsToolContributor]: schema/support/execute agreement, honest
 * failure shapes, single-found card emission only when the gate allows, multi-match choice
 * presentation with label/identity dedupe, and the conditional Add stop action.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@Suppress("LargeClass") // one contributor harness, many flow scenarios side by side
class PlaceDetailsToolContributorTest {

    private val resolver = mockk<PlaceDetailsResolver>()
    private val travel = mockk<PlaceTravelTime>()
    private val settings = mockk<SettingsRepository>()
    private val location = FakeLocation()
    private lateinit var choices: ChoiceSessionManager
    private lateinit var choicePresenter: FakeChoicePresenter
    private val gate = testCardEmissionGate()
    private val navState = NavigationStateStore()
    private val navResolver = mockk<NavigationProviderResolver>()
    private lateinit var cards: FakeCardPresenter
    private lateinit var contributor: PlaceDetailsToolContributor
    private lateinit var context: Application

    @Before
    fun setup() {
        choicePresenter = FakeChoicePresenter()
        val clock = ChoiceClock { 0L }
        choices = ChoiceSessionManager(choicePresenter, clock, ChoiceSelectionBridge(clock))
        cards = FakeCardPresenter()
        navState.clear()
        context = ApplicationProvider.getApplicationContext<Application>()
        contributor = PlaceDetailsToolContributor(
            resolver, travel, settings, location, choices, gate, navState, navResolver, context,
            AppStrings(context),
        )
        contributor.injectCardPresenter(cards)
        coEvery { settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "") } returns "test-key"
        // available() reads no setting (U1); the stub stays so any incidental read is harmless.
        coEvery { settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "") } returns ""
        coEvery { travel.estimate(any(), any(), any()) } returns
            TravelEstimate(300, 1500, TravelBasis.TRAFFIC_AWARE)
    }

    @Test
    fun `pack identity covers key, automation, availability and supports`() = runTest {
        assertEquals("place", contributor.key)
        assertFalse(contributor.offeredInAutomation)
        assertTrue(contributor.available())
        assertTrue(contributor.supports(PlaceDetailsToolContributor.TOOL_NAME))
        assertFalse(contributor.supports("navigate"))
        assertNull(contributor.execute(call("navigate"), JSONObject()))
    }

    // U1 availability matrix: place_details is always offered. A Brave key, a blank key,
    // or a stored legacy "false" never hides it, and the contributor reads no setting at all.
    private fun contributorWith(repo: SettingsRepository): PlaceDetailsToolContributor =
        PlaceDetailsToolContributor(
            resolver, travel, repo, location, choices, gate, navState, navResolver, context,
            AppStrings(context),
        )

    private fun repoWith(vararg entries: Pair<String, String>): SettingsRepository =
        SettingsRepository(FakeSettingsDao(mapOf(*entries)), mockk<LocalePreferences>(relaxed = true))

    @Test
    fun `available with no brave key ignores a disabled legacy toggle`() = runTest {
        val repo = repoWith(SettingsRepository.KEY_PLACE_DETAILS_ENABLED to "false")
        assertTrue(contributorWith(repo).available())
    }

    @Test
    fun `available with a brave key and disabled legacy toggle still offers the tool`() = runTest {
        val repo = repoWith(
            SettingsRepository.KEY_BRAVE_API_KEY to "brave-key",
            SettingsRepository.KEY_PLACE_DETAILS_ENABLED to "false",
        )
        assertTrue(contributorWith(repo).available())
    }

    @Test
    fun `available does not read settings so a broken repository still offers the tool`() = runTest {
        val broken = mockk<SettingsRepository>(relaxed = true)
        assertTrue(contributorWith(broken).available())
    }

    @Test
    fun `schemas support and execute agree`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        val schemas = contributor.schemas()

        assertEquals(1, schemas.size)
        val name = schemas.single().getJSONObject("function").getString("name")
        assertEquals(PlaceDetailsToolContributor.TOOL_NAME, name)
        assertTrue(contributor.execute(call(name), args("Аптека")) != null)
    }

    @Test
    fun `missing query fails without touching the resolver`() = runTest {
        val result = JSONObject(contributor.execute(call(), JSONObject().put("query", "   "))!!)

        assertEquals(false, result.getBoolean("ok"))
        assertEquals("missing_query", result.getString("status"))
        coVerify(exactly = 0) { resolver.lookup(any(), any(), any(), any()) }
        assertTrue(cards.shown.isEmpty())
    }

    @Test
    fun `resolver failure maps to an honest failure with no card`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("timeout", "поиск не успел")

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals(false, result.getBoolean("ok"))
        assertEquals("timeout", result.getString("status"))
        assertEquals("поиск не успел", result.getString("hint"))
        assertTrue(cards.shown.isEmpty())
    }

    @Test
    fun `empty found is not_found naming the query`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", emptyList())

        val result = JSONObject(contributor.execute(call(), args("Нигде"))!!)

        assertEquals(false, result.getBoolean("ok"))
        assertEquals("not_found", result.getString("status"))
        assertTrue(result.getString("hint").contains("Нигде"))
        assertTrue(cards.shown.isEmpty())
    }

    @Test
    fun `single found emits a place card and returns the found shape`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals(true, result.getBoolean("ok"))
        assertEquals("found", result.getString("status"))
        assertEquals("google", result.getString("source"))
        assertEquals("Аптека 36.6", result.getString("name"))
        assertEquals(55.75123, result.getDouble("lat"), 0.0)
        assertEquals(37.61789, result.getDouble("lon"), 0.0)
        assertEquals("Ленина 1", result.getString("address"))
        assertEquals("09:00–18:00", result.getString("hours"))
        assertEquals("today", result.getString("hours_status"))
        assertEquals(300, result.getInt("travel_s"))
        assertEquals(1500, result.getInt("travel_m"))
        assertEquals("traffic_aware", result.getString("travel_basis"))
        assertEquals("55.75123,37.61789", result.getString("destination"))
        assertEquals("shown", result.getString("surface"))
        assertTrue(result.getString("hint").contains("The place card is already on screen"))

        val card = cards.shown.single() as AssistantCard.Place
        assertEquals("Аптека 36.6", card.name)
        assertEquals("Ленина 1", card.address)
        assertEquals("09:00–18:00", card.hours)
        assertEquals(300, card.travelSeconds)
        assertEquals("google", card.source)
        assertEquals("55.75123,37.61789", card.destination)
        assertEquals(listOf(CardAction.StartRoute("55.75123,37.61789")), card.actions)
    }

    @Test
    fun `suppressed gate keeps the JSON but emits no card`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        gate.beginTurn(false)
        try {
            val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

            assertEquals("found", result.getString("status"))
            assertEquals("unavailable", result.getString("surface"))
            assertTrue(result.getString("hint").contains("Screen unavailable: name only what is in the result"))
            assertTrue(cards.shown.isEmpty())
        } finally {
            gate.endTurn()
        }
    }

    // U2 §6: a live choice foreground queues the Place card; the found JSON stays
    // complete but must report surface=queued with the shared queued hint.
    @Test
    fun `queued card keeps the found JSON with the queued surface and hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        val lease = SessionSurfaceLease(ChoiceClock { 0L })
        val arbiter = testCardSurfaceArbiter(lease)
        arbiter.beginChoicePresentation("blocker-choice")
        val local = PlaceDetailsToolContributor(
            resolver, travel, settings, location, choices, CardEmissionGate(arbiter),
            navState, navResolver, context, AppStrings(context),
        ).apply { injectCardPresenter(cards) }

        val result = JSONObject(local.execute(call(), args("Аптека"))!!)

        assertEquals(true, result.getBoolean("ok"))
        assertEquals("found", result.getString("status"))
        assertEquals("queued", result.getString("surface"))
        assertEquals(CardSurfaceHints.QUEUED, result.getString("hint"))
        assertTrue(cards.shown.isEmpty())
    }

    // U4: during a speech hold the found JSON reports surface=deferred with the shared
    // deferred hint and the coordinate destination; the card appears only on speech start.
    @Test
    fun `held card keeps the found JSON with the deferred surface and hint until speech starts`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        val dispatched = mutableListOf<() -> Unit>()
        val heldGate = testCardEmissionGate()
        val hold = heldGate.beginSpeechHold { dispatched += it }
        val local = PlaceDetailsToolContributor(
            resolver, travel, settings, location, choices, heldGate,
            navState, navResolver, context, AppStrings(context),
        ).apply { injectCardPresenter(cards) }

        val result = JSONObject(local.execute(call(), args("Аптека"))!!)

        assertEquals(true, result.getBoolean("ok"))
        assertEquals("found", result.getString("status"))
        assertEquals("deferred", result.getString("surface"))
        assertEquals(CardSurfaceHints.DEFERRED, result.getString("hint"))
        assertEquals("55.75123,37.61789", result.getString("destination"))
        assertTrue(cards.shown.isEmpty())

        hold.onSpeechStarted()
        dispatched.forEach { it() }

        val card = cards.shown.single() as AssistantCard.Place
        assertEquals("55.75123,37.61789", card.destination)
        assertEquals(listOf(CardAction.StartRoute("55.75123,37.61789")), card.actions)
    }

    // U2 §6: a presenter that refuses the card yields surface=failed with the shared
    // failed hint; the found JSON is still returned in full.
    @Test
    fun `refused card keeps the found JSON with the failed surface and hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        cards.showResult = false

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals(true, result.getBoolean("ok"))
        assertEquals("found", result.getString("status"))
        assertEquals("failed", result.getString("surface"))
        assertEquals(CardSurfaceHints.FAILED, result.getString("hint"))
    }

    @Test
    fun `estimate basis names the straight-line distance`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        coEvery { travel.estimate(any(), any(), any()) } returns
            TravelEstimate(null, 900, TravelBasis.ESTIMATE)

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals("estimate", result.getString("travel_basis"))
        assertEquals(900, result.getInt("travel_m"))
        assertTrue(!result.has("travel_s"))
        assertTrue(result.getString("hint").contains("straight-line distance"))
        assertEquals(1, cards.shown.size)
    }

    // U2 model-first: a plain multi-match returns its labels to the model with NO overlay
    // and NO card; the full candidates are cached for a zero-lookup selection follow-up.
    @Test
    fun `multi-match without show_choices returns multiple_matches with no overlay and no card`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б"), place("В")))
        choicePresenter.showResult = true

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals(true, result.getBoolean("ok"))
        assertEquals("multiple_matches", result.getString("status"))
        assertEquals(3, result.getJSONArray("options").length())
        val hint = result.getString("hint")
        assertTrue("hint must point at selection: $hint", hint.contains("selection"))
        assertTrue("hint must mention show_choices: $hint", hint.contains("show_choices"))
        assertEquals(null, choices.current())
        assertTrue(cards.shown.isEmpty())
    }

    @Test
    fun `multi-match with show_choices presents kind place and awaits selection with no card`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б"), place("В")))
        choicePresenter.showResult = true

        val result = JSONObject(contributor.execute(call(), args("Аптека").put("show_choices", true))!!)

        assertEquals(true, result.getBoolean("ok"))
        assertEquals("awaiting_selection", result.getString("status"))
        assertEquals("shown", result.getString("surface"))
        assertEquals(3, result.getJSONArray("options").length())
        assertTrue(result.getString("hint").contains("choice list is on screen"))
        assertEquals("place", choices.current()?.kind)
        assertTrue(cards.shown.isEmpty())
    }

    @Test
    fun `multi-match without screen falls back to spoken options`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))
        choicePresenter.showResult = false

        val result = JSONObject(contributor.execute(call(), args("Аптека").put("show_choices", true))!!)

        assertEquals("spoken_only", result.getString("status"))
        assertEquals("unavailable", result.getString("surface"))
        assertTrue(result.getString("hint").contains("list the options by number"))
        assertTrue(cards.shown.isEmpty())
    }

    @Test
    fun `duplicate labels collapse to one option`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("А"), place("Б")))

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals("multiple_matches", result.getString("status"))
        assertEquals(2, result.getJSONArray("options").length())
    }

    @Test
    fun `same id twice resolves to a single found result`() = runTest {
        val first = place("А", id = "osm:node/1")
        val second = place("А, другой адрес", id = "osm:node/1")
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(first, second))

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals("found", result.getString("status"))
        assertEquals(1, cards.shown.size)
        assertEquals(null, choices.current())
    }

    @Test
    fun `add stop appears only with a fresh capable route`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        val provider = mockk<NavigationProvider>()
        every { provider.id } returns "google_maps"
        every { provider.capabilities } returns
            NavigationCapabilities(true, true, canManageRoute = true, canObserveGuidance = true)
        every { navResolver.resolve() } returns provider
        navState.set(
            NavigationStateStore.Route("google_maps", "Москва", listOf("Смоленск"), System.currentTimeMillis()),
        )

        contributor.execute(call(), args("Аптека"))

        val card = cards.shown.single() as AssistantCard.Place
        assertEquals(
            listOf(
                CardAction.StartRoute("55.75123,37.61789"),
                CardAction.AddStop("55.75123,37.61789"),
            ),
            card.actions,
        )
    }

    @Test
    fun `stale route drops the add stop`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        navState.set(
            NavigationStateStore.Route(
                "google_maps",
                "Москва",
                listOf("Смоленск"),
                System.currentTimeMillis() - NavigationStateStore.MAX_ROUTE_AGE_MS - 1_000L,
            ),
        )

        contributor.execute(call(), args("Аптека"))

        val card = cards.shown.single() as AssistantCard.Place
        assertEquals(listOf(CardAction.StartRoute("55.75123,37.61789")), card.actions)
    }

    @Test
    fun `city argument is forwarded to the resolver`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        contributor.execute(call(), args("Аптека").put("city", "Москва"))

        coVerify { resolver.lookup("Аптека", "Москва", any(), any()) }
    }

    @Test
    fun `blank ids fall back to name-address-coordinate identity`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(place("А", id = ""), place("А", id = "   ")),
            )

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals("found", result.getString("status"))
        assertEquals(1, cards.shown.size)
    }

    @Test
    fun `assistant language is forwarded to the resolver`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        context.getSharedPreferences("voice", Context.MODE_PRIVATE).edit()
            .putString(VoiceLanguage.PREF_KEY, "en").apply()

        contributor.execute(call(), args("Pharmacy"))

        coVerify { resolver.lookup(any(), any(), any(), "en") }
    }

    @Test
    fun `incapable provider drops the add stop`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        every { navResolver.resolve() } returns capableProvider(canAddStop = false)
        freshRoute()

        contributor.execute(call(), args("Аптека"))

        assertOnlyStartRoute()
    }

    @Test
    fun `other provider id drops the add stop`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        every { navResolver.resolve() } returns capableProvider(id = "google_maps")
        freshRoute(providerId = "yandex_navi")

        contributor.execute(call(), args("Аптека"))

        assertOnlyStartRoute()
    }

    @Test
    fun `failing provider resolution drops the add stop`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        every { navResolver.resolve() } throws RuntimeException("no provider")
        freshRoute()

        contributor.execute(call(), args("Аптека"))

        assertOnlyStartRoute()
    }

    @Test
    fun `full waypoints drop the add stop`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))
        every { navResolver.resolve() } returns capableProvider()
        freshRoute(stops = listOf("1", "2", "3", "4", "5"))

        contributor.execute(call(), args("Аптека"))

        assertOnlyStartRoute()
    }

    private fun capableProvider(
        id: String = "google_maps",
        canAddStop: Boolean = true,
    ): NavigationProvider {
        val provider = mockk<NavigationProvider>()
        every { provider.id } returns id
        every { provider.capabilities } returns
            NavigationCapabilities(true, canAddStop, canManageRoute = true, canObserveGuidance = true)
        return provider
    }

    private fun freshRoute(
        providerId: String = "google_maps",
        stops: List<String> = listOf("Смоленск"),
    ) {
        navState.set(
            NavigationStateStore.Route(providerId, "Москва", stops, System.currentTimeMillis()),
        )
    }

    private fun assertOnlyStartRoute() {
        val card = cards.shown.single() as AssistantCard.Place
        assertEquals(listOf(CardAction.StartRoute("55.75123,37.61789")), card.actions)
    }

    @Test
    fun `follow-up with the presented label resolves without another lookup`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        val first = JSONObject(contributor.execute(call(), args("Аптека"))!!)
        assertEquals("multiple_matches", first.getString("status"))
        val followUp = JSONObject(contributor.execute(call(), args("А, Ленина 1"))!!)

        assertEquals("found", followUp.getString("status"))
        assertEquals("А", followUp.getString("name"))
        assertEquals(1, cards.shown.size)
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }

        // U2-CORE reuse contract: the consumed selection stays as the last-resolved place
        // within the TTL, so a repeated follow-up with the same label still resolves from
        // the snapshot record instead of hitting the resolver again.
        val repeated = JSONObject(contributor.execute(call(), args("А, Ленина 1"))!!)
        assertEquals("found", repeated.getString("status"))
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `follow-up with a unique candidate name resolves`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        contributor.execute(call(), args("Аптека"))
        val followUp = JSONObject(contributor.execute(call(), args("а"))!!)

        assertEquals("found", followUp.getString("status"))
        assertEquals("А", followUp.getString("name"))
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `follow-up with a label prefix resolves`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        contributor.execute(call(), args("Аптека"))
        val followUp = JSONObject(contributor.execute(call(), args("А, Лен"))!!)

        assertEquals("found", followUp.getString("status"))
        assertEquals("А", followUp.getString("name"))
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `ambiguous duplicate names do not falsely resolve`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    place("А", id = "osm:node/1"),
                    place("А", id = "osm:node/2").copy(address = "Мира 2"),
                ),
            )

        val first = JSONObject(contributor.execute(call(), args("Аптека"))!!)
        assertEquals("multiple_matches", first.getString("status"))
        val followUp = JSONObject(contributor.execute(call(), args("А"))!!)

        assertEquals("multiple_matches", followUp.getString("status"))
        assertTrue(cards.shown.isEmpty())
        coVerify(exactly = 2) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `snapshot expires after the choice TTL`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))
        // The store owns the clock now (no per-call nowMs): drive its seam, not the contributor's.
        var nowValue = 0L
        val store = PlaceCandidateStore()
        store.nowMs = { nowValue }
        contributor.injectPlaceCandidates(store)
        choices.injectPlaceCandidates(store)

        val first = JSONObject(contributor.execute(call(), args("Аптека"))!!)
        assertEquals("multiple_matches", first.getString("status"))
        nowValue = ChoiceSessionManager.TTL_MS
        val followUp = JSONObject(contributor.execute(call(), args("А, Ленина 1"))!!)

        assertEquals("multiple_matches", followUp.getString("status"))
        assertTrue(cards.shown.isEmpty())
        coVerify(exactly = 2) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `city mismatch falls through to the resolver`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        val first = JSONObject(contributor.execute(call(), args("Аптека").put("city", "Москва"))!!)
        assertEquals("multiple_matches", first.getString("status"))
        val followUp = JSONObject(
            contributor.execute(call(), args("А, Ленина 1").put("city", "Казань"))!!,
        )

        assertEquals("multiple_matches", followUp.getString("status"))
        assertTrue(cards.shown.isEmpty())
        coVerify(exactly = 2) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `matching city resolves from the snapshot`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        contributor.execute(call(), args("Аптека").put("city", "Москва"))
        val followUp = JSONObject(
            contributor.execute(call(), args("А, Ленина 1").put("city", "москва"))!!,
        )

        assertEquals("found", followUp.getString("status"))
        assertEquals("А", followUp.getString("name"))
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `non-place choice presentation keeps the model-first snapshot`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        val first = JSONObject(contributor.execute(call(), args("Аптека"))!!)
        assertEquals("multiple_matches", first.getString("status"))
        // U2 selective clearing: a contact choice must not wipe the place snapshot.
        choices.present(
            kind = "contact",
            title = "Кому позвонить",
            options = listOf(ChoiceOption("x1", "Иван")),
        )
        val followUp = JSONObject(contributor.execute(call(), args("А, Ленина 1"))!!)

        assertEquals("found", followUp.getString("status"))
        assertEquals("А", followUp.getString("name"))
        assertEquals(1, cards.shown.size)
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `consumed selection stays valid within the TTL`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        contributor.execute(call(), args("Аптека").put("show_choices", true))
        assertTrue(choices.resolveOptionId("p1") is ChoiceOutcome.Selected)
        val followUp = JSONObject(contributor.execute(call(), args("А, Ленина 1"))!!)

        assertEquals("found", followUp.getString("status"))
        assertEquals("А", followUp.getString("name"))
        assertEquals(1, cards.shown.size)
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `unmatched follow-up preserves the snapshot for a later label pick`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returnsMany listOf(
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б"))),
            PlaceLookupResult.Found("osm", emptyList()),
        )

        val first = JSONObject(contributor.execute(call(), args("Аптека"))!!)
        assertEquals("multiple_matches", first.getString("status"))
        val unrelated = JSONObject(contributor.execute(call(), args("Что-то другое"))!!)
        assertEquals("not_found", unrelated.getString("status"))
        // U2: the unmatched lookup did not drop the cached candidates — the label pick
        // still resolves with no further backend call.
        val followUp = JSONObject(contributor.execute(call(), args("А, Ленина 1"))!!)

        assertEquals("found", followUp.getString("status"))
        assertEquals("А", followUp.getString("name"))
        coVerify(exactly = 2) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `multi-match choice title is russian by default`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))
        choicePresenter.showResult = true

        val result = JSONObject(contributor.execute(call(), args("Аптека").put("show_choices", true))!!)

        assertEquals("Уточните место", choices.current()?.title)
        assertEquals("awaiting_selection", result.getString("status"))
    }

    @Test
    fun `multi-match choice title is english under en with unchanged model json`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))
        choicePresenter.showResult = true

        val result = withLanguage("en") {
            JSONObject(contributor.execute(call(), args("Pharmacy").put("show_choices", true))!!)
        }

        assertEquals("Clarify the place", choices.current()?.title)
        assertEquals("awaiting_selection", result.getString("status"))
        assertEquals(
            listOf("А, Ленина 1", "Б, Ленина 1"),
            (0 until result.getJSONArray("options").length()).map {
                result.getJSONArray("options").getString(it)
            },
        )
    }

    @Test
    fun `choice detail localizes closed hours in russian`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(place("А").copy(hoursToday = "закрыто"), place("Б")),
            )

        contributor.execute(call(), args("Аптека").put("show_choices", true))

        assertEquals("сегодня закрыто", choices.current()?.options?.first()?.detail)
    }

    @Test
    fun `choice detail localizes round-the-clock hours in russian`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(place("А").copy(hoursToday = "круглосуточно"), place("Б")),
            )

        contributor.execute(call(), args("Аптека").put("show_choices", true))

        assertEquals("сегодня круглосуточно", choices.current()?.options?.first()?.detail)
    }

    @Test
    fun `choice detail keeps the time range in russian`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        contributor.execute(call(), args("Аптека").put("show_choices", true))

        assertEquals("сегодня 09:00–18:00", choices.current()?.options?.first()?.detail)
    }

    @Test
    fun `choice detail localizes every status in english`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    place("А").copy(hoursToday = "закрыто"),
                    place("Б").copy(hoursToday = "круглосуточно"),
                    place("В").copy(hoursToday = "09:00–18:00"),
                ),
            )
        withLanguage("en") {
            contributor.execute(call(), args("Pharmacy").put("show_choices", true))

            val details = choices.current()?.options?.map { it.detail }
            assertEquals(
                listOf("today closed", "today open 24/7", "today 09:00–18:00"),
                details,
            )
        }
    }

    @Test
    fun `found json keeps the raw hours tokens for the model`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(place().copy(hoursToday = "закрыто")),
            )

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals("закрыто", result.getString("hours"))
        assertEquals("today", result.getString("hours_status"))
    }

    @Test
    fun `unknown hours leave the choice detail empty`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(place("А").copy(hoursToday = null), place("Б")),
            )

        contributor.execute(call(), args("Аптека").put("show_choices", true))

        assertNull(choices.current()?.options?.first()?.detail)
    }

    @Test
    fun `english choice detail keeps long localized hours in full`() = runTest {
        val longHours = "09:00–18:00, перерыв 13:00–14:00, " + "дополнительная информация ".repeat(10)
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    place("А").copy(hoursToday = longHours),
                    place("Б").copy(hoursToday = "10:00–20:00"),
                ),
            )
        withLanguage("en") {
            contributor.execute(call(), args("Pharmacy").put("show_choices", true))

            assertEquals("today $longHours", choices.current()?.options?.first()?.detail)
        }
    }

    @Test
    fun `single found with a backend phone shows the phone and a Call action`() = runTest {
        val starter = FakePlaceStarter()
        val resolverMock = mockk<CallStarterResolver>()
        every { resolverMock.resolve() } returns starter
        val dispatcher = PlaceCallDispatcher(resolverMock, PlaceCandidateStore())
        contributor.injectPlaceCallDispatcher(dispatcher)
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place().copy(phone = "+7 (916) 123-45-62")))

        val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

        assertEquals("+7 (916) 123-45-62", result.getString("phone"))
        val card = cards.shown.single() as AssistantCard.Place
        assertEquals("+7 (916) 123-45-62", card.phone)
        assertEquals(2, card.actions.size)
        assertEquals(CardAction.StartRoute("55.75123,37.61789"), card.actions[0])
        val callAction = card.actions[1] as CardAction.Call
        assertFalse("call ref must be opaque, was: ${callAction.placeRef}", callAction.placeRef.contains("916"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `single found without a phone shows no Call action and no phone line`() = runTest {
        val starter = FakePlaceStarter()
        val resolverMock = mockk<CallStarterResolver>()
        every { resolverMock.resolve() } returns starter
        contributor.injectPlaceCallDispatcher(
            PlaceCallDispatcher(resolverMock, PlaceCandidateStore()),
        )
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place()))

        contributor.execute(call(), args("Аптека"))

        val card = cards.shown.single() as AssistantCard.Place
        assertNull(card.phone)
        assertEquals(listOf(CardAction.StartRoute("55.75123,37.61789")), card.actions)
    }

    @Test
    fun `undialable phone text is hidden from the card with no Call action`() = runTest {
        val starter = FakePlaceStarter()
        val resolverMock = mockk<CallStarterResolver>()
        every { resolverMock.resolve() } returns starter
        contributor.injectPlaceCallDispatcher(
            PlaceCallDispatcher(resolverMock, PlaceCandidateStore()),
        )
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("google", listOf(place().copy(phone = "—")))

        contributor.execute(call(), args("Аптека"))

        val card = cards.shown.single() as AssistantCard.Place
        assertNull(card.phone)
        assertTrue(card.actions.none { it is CardAction.Call })
    }

    // Regression: an undialable backend phone must never reach the model-facing JSON (the
    // model would read a placeholder like "-" aloud as if it were a number) nor the card.
    @Test
    fun `undialable phone values are omitted from the JSON result and the card`() = runTest {
        val starter = FakePlaceStarter()
        val resolverMock = mockk<CallStarterResolver>()
        every { resolverMock.resolve() } returns starter
        contributor.injectPlaceCallDispatcher(PlaceCallDispatcher(resolverMock, PlaceCandidateStore()))

        for (badPhone in listOf("-", "   ", "—", "no digits here")) {
            cards.reset()
            coEvery { resolver.lookup(any(), any(), any(), any()) } returns
                PlaceLookupResult.Found("google", listOf(place().copy(phone = badPhone)))

            val result = JSONObject(contributor.execute(call(), args("Аптека"))!!)

            assertEquals("found", result.getString("status"))
            assertFalse("undialable phone '$badPhone' must not reach the JSON: $result", result.has("phone"))
            val card = cards.shown.single() as AssistantCard.Place
            assertNull(card.phone)
            assertTrue(card.actions.none { it is CardAction.Call })
        }
        assertTrue(starter.calls.isEmpty())
    }

    // Regression: the 3-arg presentResolved must register the verified ref, run beforePublish,
    // and only then publish — so a caller can create its pending record before any tap can
    // consume the ref. A live ref inside the callback proves registration already happened.
    @Test
    fun `beforePublish runs after ref registration and before the card is visible`() = runTest {
        val starter = FakePlaceStarter()
        val resolverMock = mockk<CallStarterResolver>()
        every { resolverMock.resolve() } returns starter
        val dispatcher = PlaceCallDispatcher(resolverMock, PlaceCandidateStore())
        contributor.injectPlaceCallDispatcher(dispatcher)
        val presented = place().copy(phone = "+7 (916) 123-45-62")
        var refInCallback: String? = null
        var shownInCallback: Boolean? = null
        var pendingInCallback: Boolean? = null

        val presentation = contributor.presentResolved(
            PlaceCardTarget(presented, "osm", RouteAnchor(55.75, 37.61), null),
            PlaceCardContext(PlaceDetailsToolContributor.TOOL_NAME, 0L, 1L),
        ) { callRef ->
            refInCallback = callRef
            shownInCallback = cards.shown.isNotEmpty()
            pendingInCallback = dispatcher.createPending(
                PlaceCallDispatcher.PendingRequest(
                    candidate = PlaceCandidate(presented, "osm", "55.75123,37.61789"),
                    query = "Аптека 36.6",
                    city = null,
                    turnId = 1L,
                    ref = callRef,
                ),
                atMs = 0L,
            ) != null
        }

        assertNotNull(presentation.callRef)
        assertEquals(presentation.callRef, refInCallback)
        assertEquals(false, shownInCallback)
        assertEquals("pending must be creatable inside the callback (live ref)", true, pendingInCallback)
        val card = cards.shown.single() as AssistantCard.Place
        assertTrue(card.actions.any { it is CardAction.Call && it.placeRef == presentation.callRef })
        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(presentation.callRef!!, atMs = 0L))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    @Test
    fun `overlay tap selection resolves the full candidate without a second lookup`() = runTest {
        val store = PlaceCandidateStore()
        contributor.nowMs = { 0L }
        contributor.injectPlaceCandidates(store)
        choices.injectPlaceCandidates(store)
        val bridgeClock = com.bydmate.app.agent.choice.ChoiceClock { 0L }
        val second = place("Б").copy(phone = "+79161234562", lat = 55.76, lon = 37.62)
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А").copy(phone = "+79161234561"), second))

        val first = JSONObject(contributor.execute(call(), args("Аптека").put("show_choices", true))!!)
        assertEquals("awaiting_selection", first.getString("status"))

        val outcome = choices.resolveOptionId("p2")
        assertTrue(outcome is ChoiceOutcome.Selected)
        val selection = (outcome as ChoiceOutcome.Selected).selection
        val bridge = com.bydmate.app.agent.choice.ChoiceSelectionBridge(bridgeClock)
        assertTrue(bridge.note(selection).contains("Б, Ленина 1"))

        val followUp = JSONObject(contributor.execute(call(), args("Б, Ленина 1"))!!)

        assertEquals("found", followUp.getString("status"))
        assertEquals("Б", followUp.getString("name"))
        assertEquals("+79161234562", followUp.getString("phone"))
        assertEquals(55.76, followUp.getDouble("lat"), 0.0)
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
        val card = cards.shown.single() as AssistantCard.Place
        assertEquals("Б", card.name)
        assertEquals("+79161234562", card.phone)
    }

    @Test
    fun `spoken ordinal follow-up resolves the candidate without a second lookup`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б").copy(phone = "+79161234562")))

        contributor.execute(call(), args("Аптека"))
        val followUp = JSONObject(contributor.execute(call(), args("the second one"))!!)

        assertEquals("found", followUp.getString("status"))
        assertEquals("Б", followUp.getString("name"))
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `unknown-city snapshot accepts a city-qualified follow-up`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        val first = JSONObject(contributor.execute(call(), args("Аптека"))!!)
        assertEquals("multiple_matches", first.getString("status"))
        // U2: the snapshot city was never known, so a requested city does not reject it.
        val followUp = JSONObject(
            contributor.execute(call(), args("А, Ленина 1").put("city", "Москва"))!!,
        )

        assertEquals("found", followUp.getString("status"))
        assertEquals("А", followUp.getString("name"))
        assertEquals(1, cards.shown.size)
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `cancelled choice clears the snapshot so the follow-up looks up again`() = runTest {
        val store = PlaceCandidateStore()
        contributor.injectPlaceCandidates(store)
        choices.injectPlaceCandidates(store)
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place("А"), place("Б")))

        contributor.execute(call(), args("Аптека").put("show_choices", true))
        assertTrue(choices.cancel())

        val followUp = JSONObject(contributor.execute(call(), args("А, Ленина 1"))!!)

        assertEquals("multiple_matches", followUp.getString("status"))
        coVerify(exactly = 2) { resolver.lookup(any(), any(), any(), any()) }
    }

    /**
     * Runs [block] under [code], restoring the previously selected app language afterwards so
     * one locale test can never leak into another.
     */
    private suspend fun <T> withLanguage(code: String, block: suspend () -> T): T =
        withAppLanguage(context, code, block)

    private fun call(name: String = PlaceDetailsToolContributor.TOOL_NAME) =
        AgentToolCall("1", name, "{}")

    private fun args(query: String): JSONObject = JSONObject().put("query", query)

    private fun place(
        name: String = "Аптека 36.6",
        id: String = "osm:node/$name",
    ): PlaceDetails = PlaceDetails(
        name = name,
        address = "Ленина 1",
        lat = 55.751234,
        lon = 37.617891,
        hoursToday = "09:00–18:00",
        id = id,
    )
}
