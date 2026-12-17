package com.bydmate.app.agent.place

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.PlaceDialOutcome
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Backend selection for two-step place calling: explicit `poi_source` backends never
 * fall back silently to Brave, a blank/auto source falls back only with a Brave key,
 * expired or unrelated pending confirmations never dial, and automation never dials.
 * The confirmation/dial happy paths live in [PlaceCallFlowTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PlaceCallFlowFallbackTest : PlaceCallFlowTestRig() {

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
        )
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        val result = callPlace("Аптека Б, Мира 2", city = "Москва")

        assertEquals("confirmation_requested", result.getString("status"))
        coVerify(exactly = 1) { resolver.lookup(any(), any(), any(), any()) }
    }

    // Regression: the pending confirmation must already exist when the card reaches the
    // presenter, so a tap in the same instant can never race ahead of the pending record.
    @Test
    fun `pending confirmation exists before the card is published`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        var pendingAtShow: Boolean? = null
        val probe = PendingProbePresenter { pendingAtShow = dispatcher.hasPending(atMs = now) }
        presenter.injectCardPresenter(probe)

        val result = callPlace("Аптека Б")

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals(true, pendingAtShow)
        assertTrue(starter.calls.isEmpty())
        val card = probe.shown.single() as AssistantCard.Place
        assertEquals(1, card.actions.count { it is CardAction.Call })
        val ref = (card.actions.single { it is CardAction.Call } as CardAction.Call).placeRef
        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = now))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    // Regression: when createPending rejects the just-registered ref as no longer live, the
    // flow must answer `expired` instead of confirmation_requested. Unlike the contact path
    // (which creates pending before publishing), the place presenter publishes inside
    // presentResolved before the flow checks the callback result — so on this branch the
    // card IS shown carrying the dead ref; pin that current contract explicitly instead of
    // pretending no card appears. A tap on it consumes nothing (no pending behind the ref).
    @Test
    fun `dead call ref answers expired instead of confirmation`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        val deadRefDispatcher = mockk<PlaceCallDispatcher>()
        every { deadRefDispatcher.matchPending(any(), any(), any(), any()) } returns null
        every { deadRefDispatcher.clearPending(any()) } answers { Unit }
        every { deadRefDispatcher.normalizedPhoneOf(any()) } returns "+79161234562"
        every { deadRefDispatcher.registerVerified(any(), any()) } returns "place-call-1"
        every { deadRefDispatcher.createPending(any(), any()) } returns null
        // Flow and presenter must share the ONE dispatcher under test, so the ref registered
        // by the presenter is the ref the flow's createPending rejects.
        val context = ApplicationProvider.getApplicationContext<Application>()
        val expiredPresenter = PlaceDetailsToolContributor(
            resolver, travel, settings, location, choices, gate, navState, navResolver, context,
            AppStrings(context),
        ).apply {
            injectCardPresenter(cards)
            injectPlaceCandidates(store)
            injectPlaceCallDispatcher(deadRefDispatcher)
            injectTurnGate(turnGate)
            nowMs = { now }
        }
        val expiredFlow = PlaceCallFlow(
            resolver, location, settings, store, deadRefDispatcher, expiredPresenter, gate, turnGate,
        )
        expiredFlow.nowMs = { now }

        val result = JSONObject(expiredFlow.execute(JSONObject().put("query", "Аптека Б")))

        assertFalse(result.getBoolean("ok"))
        assertEquals("expired", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
        verify(exactly = 1) { deadRefDispatcher.registerVerified(any(), any()) }
        verify(exactly = 1) { deadRefDispatcher.createPending(any(), any()) }
        // Observable contract on this branch (see comment above): the card was published with
        // the rejected ref's Call action before the flow answered expired.
        val card = cards.shown.single() as AssistantCard.Place
        val callAction = card.actions.single { it is CardAction.Call } as CardAction.Call
        assertEquals("place-call-1", callAction.placeRef)
    }
}
