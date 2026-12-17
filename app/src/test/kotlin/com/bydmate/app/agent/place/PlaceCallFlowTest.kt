package com.bydmate.app.agent.place

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentTurnGate
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.PlaceDialOutcome
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.agent.cards.TravelBasis
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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

private class FlowChoicePresenter(var showResult: Boolean = true) : ChoicePresenter {
    override fun isAvailable(): Boolean = true
    override fun show(session: ChoiceSession): Boolean = showResult
    override fun hide(choiceId: String) = Unit
}

private class FlowLocation(var fix: RouteAnchor? = RouteAnchor(55.75, 37.61)) : CurrentLocationSource {
    override fun current(): RouteAnchor? = fix
}

private class FlowStarter(var outcome: CallOutcome = CallOutcome.Started) : CallStarter {
    val calls = mutableListOf<String>()

    override suspend fun start(normalizedNumber: String): CallOutcome {
        calls += normalizedNumber
        return outcome
    }
}

/**
 * Two-step place calling through [PlaceCallFlow] + [PlaceDetailsToolContributor] +
 * [PlaceCallDispatcher]: a direct call never dials in its own turn, a later-turn confirmation
 * or an earlier presented card dials exactly once, explicit `poi_source` backends never fall
 * back silently to Brave, and automation never dials.
 *
 * Tier T1: wrong-number, duplicate, or same-turn dials are the failures under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PlaceCallFlowTest {

    private val resolver = mockk<PlaceDetailsResolver>()
    private val travel = mockk<PlaceTravelTime>()
    private val settings = mockk<SettingsRepository>()
    private val location = FlowLocation()
    private val gate = CardEmissionGate()
    private val turnGate = AgentTurnGate(gate)
    private val navState = NavigationStateStore()
    private val navResolver = mockk<NavigationProviderResolver>()
    private val store = PlaceCandidateStore()
    private val starter = FlowStarter()
    private lateinit var dispatcher: PlaceCallDispatcher
    private lateinit var choices: ChoiceSessionManager
    private lateinit var cards: FakeCardPresenter
    private lateinit var presenter: PlaceDetailsToolContributor
    private lateinit var flow: PlaceCallFlow

    private var now = 0L
    private var poiSource = ""
    private var braveKey = ""
    private var placeDetailsEnabledValue = "true"

    @Before
    fun setup() {
        now = 0L
        poiSource = ""
        braveKey = ""
        placeDetailsEnabledValue = "true"
        val clock = ChoiceClock { now }
        choices = ChoiceSessionManager(FlowChoicePresenter(), clock, ChoiceSelectionBridge(clock))
        choices.injectPlaceCandidates(store)
        cards = FakeCardPresenter()
        navState.clear()
        val context = ApplicationProvider.getApplicationContext<Application>()
        presenter = PlaceDetailsToolContributor(
            resolver, travel, settings, location, choices, gate, navState, navResolver, context,
            AppStrings(context),
        )
        presenter.injectCardPresenter(cards)
        presenter.injectPlaceCandidates(store)
        val starterResolver = mockk<CallStarterResolver>()
        every { starterResolver.resolve() } returns starter
        dispatcher = PlaceCallDispatcher(starterResolver, store)
        dispatcher.nowMs = { now }
        presenter.injectPlaceCallDispatcher(dispatcher)
        presenter.injectTurnGate(turnGate)
        presenter.nowMs = { now }
        flow = PlaceCallFlow(resolver, location, settings, store, dispatcher, presenter, gate, turnGate)
        flow.nowMs = { now }

        coEvery { settings.getString(any(), any()) } coAnswers {
            when (firstArg<String>()) {
                SettingsRepository.KEY_POI_SOURCE -> poiSource
                SettingsRepository.KEY_BRAVE_API_KEY -> braveKey
                SettingsRepository.KEY_PLACE_DETAILS_ENABLED -> placeDetailsEnabledValue
                else -> "test-key"
            }
        }
        // Seeded from the same raw value so a flow that ever reads the toggle through the
        // repository helper sees the same state as the raw key read above.
        coEvery { settings.isPlaceDetailsEnabled() } coAnswers {
            !placeDetailsEnabledValue.trim().equals("false", ignoreCase = true)
        }
        coEvery { travel.estimate(any(), any(), any()) } returns
            TravelEstimate(300, 1500, TravelBasis.TRAFFIC_AWARE)
        turnGate.beginTurn(true)
    }

    private fun place(
        name: String = "Аптека Б",
        phone: String? = "+7 (916) 123-45-62",
        id: String = "osm:node/2",
    ): PlaceDetails = PlaceDetails(
        name = name,
        address = "Мира 2",
        lat = 55.752,
        lon = 37.61,
        hoursToday = "09:00–18:00",
        id = id,
        phone = phone,
    )

    private fun newTurn(userPresent: Boolean = true) = turnGate.beginTurn(userPresent)

    private suspend fun callPlace(query: String, city: String? = null): JSONObject =
        JSONObject(flow.execute(JSONObject().put("query", query).apply {
            if (city != null) put("city", city)
        }))

    private suspend fun placeDetails(query: String, city: String? = null): JSONObject =
        JSONObject(presenter.execute(
            AgentToolCall("1", PlaceDetailsToolContributor.TOOL_NAME, "{}"),
            JSONObject().put("query", query).apply { if (city != null) put("city", city) },
        )!!)

    private fun lastCard(): AssistantCard.Place = cards.shown.last() as AssistantCard.Place

    // --- direct call: confirmation first, dial only later ---

    @Test
    fun `direct call shows the selected card and never dials in its own turn`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        val result = callPlace("Аптека Б")

        assertTrue(result.getBoolean("ok"))
        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("Аптека Б", result.getString("name"))
        assertTrue(starter.calls.isEmpty())
        val card = lastCard()
        assertEquals("+7 (916) 123-45-62", card.phone)
        assertTrue(card.actions.any { it is CardAction.Call })
        assertTrue(dispatcher.hasPending(atMs = now))
    }

    @Test
    fun `same-turn repeat call still does not dial`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        callPlace("Аптека Б")

        val again = callPlace("Аптека Б")

        assertEquals("confirmation_requested", again.getString("status"))
        assertTrue(again.getString("hint").contains("в этом ходу"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `later-turn confirmation dials the backend phone exactly once`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        callPlace("Аптека Б")
        newTurn()

        val confirmed = callPlace("Аптека Б")

        assertTrue(confirmed.getBoolean("ok"))
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)

        // Consumed: the same spoken confirm in yet another turn must not redial. The presented
        // record was cleared with the dial, so this goes to a fresh lookup/confirmation instead.
        newTurn()
        val third = callPlace("Аптека Б")
        assertEquals("confirmation_requested", third.getString("status"))
        assertEquals(1, starter.calls.size)
    }

    @Test
    fun `lookup then later call_place dials the presented place without extra confirmation`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        val found = placeDetails("Аптека Б")
        assertEquals("found", found.getString("status"))
        newTurn()

        val result = callPlace("Аптека Б")

        assertEquals("calling", result.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    // The presented-turn guard (not just the pending guard): a place presented in THIS turn
    // must ask for confirmation even though it is already cached — dialling waits for a
    // strictly later turn.
    @Test
    fun `place_details then same-turn call_place asks confirmation and dials nothing`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        val found = placeDetails("Аптека Б")
        assertEquals("found", found.getString("status"))

        val result = callPlace("Аптека Б")

        assertEquals("confirmation_requested", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
        assertTrue(dispatcher.hasPending(atMs = now))
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `dismissed card in the same turn still needs confirmation before dialling`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        placeDetails("Аптека Б")
        // Card dismissal clears the pending record but keeps the last-resolved place; the
        // same-turn guard must still hold on the cached path alone.
        dispatcher.clearPending()

        val result = callPlace("Аптека Б")

        assertEquals("confirmation_requested", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `cached search candidate is reused with no API call across both steps`() = runTest {
        store.putSearchCandidates(
            city = null,
            candidates = listOf(PlaceCandidate(place(), "brave", "Аптека Б, Мира 2")),
            nowMs = now,
        )

        val first = callPlace("Аптека Б, Мира 2")
        assertEquals("confirmation_requested", first.getString("status"))
        newTurn()
        val second = callPlace("Аптека Б, Мира 2")

        assertEquals("calling", second.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
        coVerify(exactly = 0) { resolver.lookup(any(), any(), any(), any()) }
        coVerify(exactly = 0) { resolver.lookupBrave(any(), any(), any(), any()) }
    }

    @Test
    fun `a model-supplied phone argument is ignored in favour of the backend number`() = runTest {
        store.putSearchCandidates(
            city = null,
            candidates = listOf(PlaceCandidate(place(), "brave", "Аптека Б, Мира 2")),
            nowMs = now,
        )
        callPlace("Аптека Б, Мира 2")
        newTurn()

        val result = JSONObject(flow.execute(
            JSONObject().put("query", "Аптека Б, Мира 2").put("phone", "+70000000000"),
        ))

        assertEquals("calling", result.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    // --- card tap path ---

    @Test
    fun `card Call tap dials once through the dispatcher and consumes the pending record`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        callPlace("Аптека Б")
        val ref = (lastCard().actions.single { it is CardAction.Call } as CardAction.Call).placeRef

        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = now))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(
            PlaceDialOutcome.Expired,
            dispatcher.dialByRef(ref, atMs = now),
        )
        assertEquals(1, starter.calls.size)

        newTurn()
        val after = callPlace("Аптека Б")
        assertEquals("confirmation_requested", after.getString("status"))
        assertEquals(1, starter.calls.size)
    }

    // --- zero / multiple / phoneless ---

    @Test
    fun `zero lookup results answer not_found honestly with no card and no dial`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", emptyList())

        val result = callPlace("Нигде")

        assertFalse(result.getBoolean("ok"))
        assertEquals("not_found", result.getString("status"))
        assertTrue(cards.shown.isEmpty())
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `phoneless single place answers no_phone with no Call action and no pending record`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place(phone = null)))

        val result = callPlace("Аптека Б")

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_phone", result.getString("status"))
        val card = lastCard()
        assertEquals(null, card.phone)
        assertTrue(card.actions.none { it is CardAction.Call })
        assertFalse(dispatcher.hasPending(atMs = now))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `undialable phone text answers no_phone and hides the phone line`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place(phone = "—")))

        val result = callPlace("Аптека Б")

        assertEquals("no_phone", result.getString("status"))
        assertEquals(null, lastCard().phone)
        assertTrue(lastCard().actions.none { it is CardAction.Call })
    }

    @Test
    fun `cached phoneless presented place answers no_phone on call_place with no pending`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place(phone = null)))
        val found = placeDetails("Аптека Б")
        assertEquals("found", found.getString("status"))

        val result = callPlace("Аптека Б")

        assertEquals("no_phone", result.getString("status"))
        assertEquals(null, lastCard().phone)
        assertTrue(lastCard().actions.none { it is CardAction.Call })
        assertFalse(dispatcher.hasPending(atMs = now))
        assertTrue(starter.calls.isEmpty())
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `multiple lookup results present choices and store the full candidates`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    place(name = "Аптека А", phone = "+79161234561", id = "osm:node/1"),
                    place(),
                ),
            )

        val result = callPlace("Аптека")

        assertEquals("awaiting_selection", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
        assertEquals("place", choices.current()?.kind)
        assertEquals(2, choices.current()?.options?.size)
        // The snapshot holds the complete candidates (phone/coords), not just labels.
        val resolved = store.resolve("Аптека А, Мира 2", null, nowMs = now)
        assertEquals("+79161234561", resolved?.candidate?.place?.phone)
        assertEquals(55.752, resolved?.candidate?.place?.lat!!, 1e-9)
        assertEquals(37.61, resolved?.candidate?.place?.lon!!, 1e-9)
    }

    @Test
    fun `spoken ordinal after a call_place choice confirms then dials the picked place only`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    place(name = "Аптека А", phone = "+79161234561", id = "osm:node/1"),
                    place(),
                ),
            )
        callPlace("Аптека")

        val picked = callPlace("the second one")
        assertEquals("confirmation_requested", picked.getString("status"))
        assertEquals("Аптека Б", picked.getString("name"))
        assertTrue(starter.calls.isEmpty())

        newTurn()
        val confirmed = callPlace("Аптека Б, Мира 2")
        assertEquals("calling", confirmed.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    // --- backend selection / brave fallback ---

    @Test
    fun `explicit google poi_source failure never falls back to brave`() = runTest {
        poiSource = "google"
        braveKey = "brave-key"
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("failed", "поиск места в Google не удался")
        coEvery { resolver.lookupBrave(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("brave", listOf(place()))

        val result = callPlace("Аптека Б")

        assertFalse(result.getBoolean("ok"))
        assertEquals("failed", result.getString("status"))
        assertEquals("поиск места в Google не удался", result.getString("hint"))
        coVerify(exactly = 0) { resolver.lookupBrave(any(), any(), any(), any()) }
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `explicit osm poi_source failure never falls back to brave`() = runTest {
        poiSource = "osm"
        braveKey = "brave-key"
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("timeout", "поиск места в OSM не удался")
        coEvery { resolver.lookupBrave(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("brave", listOf(place()))

        val result = callPlace("Аптека Б")

        assertEquals("timeout", result.getString("status"))
        coVerify(exactly = 0) { resolver.lookupBrave(any(), any(), any(), any()) }
    }

    @Test
    fun `explicit brave poi_source failure returns the primary failure without a second brave lookup`() = runTest {
        poiSource = "brave"
        braveKey = "brave-key"
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("failed", "brave lookup failed")
        coEvery { resolver.lookupBrave(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("brave", listOf(place()))

        val result = callPlace("Аптека Б")

        assertFalse(result.getBoolean("ok"))
        assertEquals("failed", result.getString("status"))
        assertEquals("brave lookup failed", result.getString("hint"))
        coVerify(exactly = 0) { resolver.lookupBrave(any(), any(), any(), any()) }
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `blank poi_source with a brave key falls back to brave only after primary failure`() = runTest {
        braveKey = "brave-key"
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("failed", "primary down")
        coEvery { resolver.lookupBrave(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("brave", listOf(place()))

        val result = callPlace("Аптека Б")

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("brave", result.getString("source"))
        coVerify(exactly = 1) { resolver.lookupBrave(any(), any(), any(), any()) }
        assertTrue(starter.calls.isEmpty())
    }

    // U5 contract: hiding place_details (Brave key + place_details_enabled=false) must not
    // break call_place — it still resolves through the Brave fallback after a primary
    // failure. The presenter availability assert proves the disabled state is actually
    // seeded, so this cannot pass by silently running with the toggle at its default.
    @Test
    fun `disabled place_details toggle with a brave key still resolves call_place via brave fallback`() = runTest {
        braveKey = "brave-key"
        placeDetailsEnabledValue = "false"
        assertFalse(
            "seeded toggle must really hide place_details",
            presenter.available(),
        )
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("failed", "primary down")
        coEvery { resolver.lookupBrave(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("brave", listOf(place()))

        val result = callPlace("Аптека Б")

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("brave", result.getString("source"))
        assertFalse(result.getString("status") == "key_missing")
        coVerify(exactly = 1) { resolver.lookupBrave(any(), any(), any(), any()) }
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `auto poi_source with a brave key also falls back to brave`() = runTest {
        poiSource = "auto"
        braveKey = "brave-key"
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("failed", "primary down")
        coEvery { resolver.lookupBrave(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("brave", listOf(place()))

        val result = callPlace("Аптека Б")

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("brave", result.getString("source"))
        coVerify(exactly = 1) { resolver.lookupBrave(any(), any(), any(), any()) }
    }

    @Test
    fun `blank poi_source without a brave key returns the primary failure`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("failed", "primary down")
        coEvery { resolver.lookupBrave(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("brave", listOf(place()))

        val result = callPlace("Аптека Б")

        assertEquals("failed", result.getString("status"))
        coVerify(exactly = 0) { resolver.lookupBrave(any(), any(), any(), any()) }
    }

    @Test
    fun `brave fallback failure keeps the primary honest failure`() = runTest {
        braveKey = "brave-key"
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("failed", "primary down")
        coEvery { resolver.lookupBrave(any(), any(), any(), any()) } returns
            PlaceLookupResult.Failed("key_missing", "brave down")

        val result = callPlace("Аптека Б")

        assertEquals("failed", result.getString("status"))
        assertEquals("primary down", result.getString("hint"))
    }

    // --- expiry / replacement / gates / starter outcomes ---

    @Test
    fun `expired pending confirmation never dials on a later turn`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        callPlace("Аптека Б")
        now = 60_000L
        newTurn()

        val result = callPlace("Аптека Б")

        // The pending record and the presented cache both crossed the 60 s TTL: a fresh
        // lookup asks confirmation again instead of dialling the stale record.
        assertEquals("confirmation_requested", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
        coVerify(exactly = 2) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `a pending record for another place is dropped by an unrelated call`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        callPlace("Аптека Б")
        newTurn()
        val otherPlace = place(name = "Кафе Г", phone = "+79161234564", id = "osm:node/4")
            .copy(address = "Тверская 4")
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(otherPlace))

        val unrelated = callPlace("Кафе Г")
        assertEquals("confirmation_requested", unrelated.getString("status"))

        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        newTurn()
        val backToFirst = callPlace("Аптека Б")
        assertEquals("confirmation_requested", backToFirst.getString("status"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `automation turns never resolve, present, or dial`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        newTurn(userPresent = false)

        val result = callPlace("Аптека Б")

        assertFalse(result.getBoolean("ok"))
        assertEquals("automation_unavailable", result.getString("status"))
        assertTrue(cards.shown.isEmpty())
        assertTrue(starter.calls.isEmpty())
        coVerify(exactly = 0) { resolver.lookup(any(), any(), any(), any()) }
        assertFalse(dispatcher.hasPending(atMs = now))
    }

    @Test
    fun `missing query fails without touching the resolver`() = runTest {
        val result = JSONObject(flow.execute(JSONObject().put("query", "   ")))

        assertEquals("missing_query", result.getString("status"))
        coVerify(exactly = 0) { resolver.lookup(any(), any(), any(), any()) }
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `later-turn confirm surfaces permission denial honestly`() = runTest {
        starter.outcome = CallOutcome.Failed(com.bydmate.app.agent.call.AndroidCallStarter.REASON_PERMISSION_DENIED)
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        callPlace("Аптека Б")
        newTurn()

        val result = callPlace("Аптека Б")

        assertFalse(result.getBoolean("ok"))
        assertEquals("permission_denied", result.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    @Test
    fun `later-turn confirm maps a generic starter failure to call_failed`() = runTest {
        starter.outcome = CallOutcome.Failed("boom")
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        callPlace("Аптека Б")
        newTurn()

        val result = callPlace("Аптека Б")

        assertFalse(result.getBoolean("ok"))
        assertEquals("call_failed", result.getString("status"))
    }

    @Test
    fun `later-turn confirm maps needs-user-tap to dial_opened`() = runTest {
        starter.outcome = CallOutcome.NeedsUserTap("tel:+79161234562")
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        callPlace("Аптека Б")
        newTurn()

        val result = callPlace("Аптека Б")

        assertTrue(result.getBoolean("ok"))
        assertEquals("dial_opened", result.getString("status"))
    }

    @Test
    fun `city-qualified call against an unknown-city cache falls through to lookup`() = runTest {
        store.putSearchCandidates(
            city = null,
            candidates = listOf(PlaceCandidate(place(), "brave", "Аптека Б, Мира 2")),
            nowMs = now,
        )
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        val result = callPlace("Аптека Б, Мира 2", city = "Москва")

        assertEquals("confirmation_requested", result.getString("status"))
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }
}
