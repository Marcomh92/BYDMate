package com.bydmate.app.agent.place

import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.PlaceDialOutcome
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardDisposition
import com.bydmate.app.agent.cards.CardSurfaceHints
import io.mockk.coEvery
import io.mockk.coVerify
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
 * Two-step place calling through [PlaceCallFlow] + [PlaceDetailsToolContributor] +
 * [PlaceCallDispatcher]: a direct call never dials in its own turn, and a later-turn
 * confirmation or an earlier presented card dials exactly once.
 *
 * Backend selection / Brave fallback coverage lives in [PlaceCallFlowFallbackTest];
 * the shared fixture is [PlaceCallFlowTestRig].
 *
 * Tier T1: wrong-number, duplicate, or same-turn dials are the failures under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PlaceCallFlowTest : PlaceCallFlowTestRig() {
    // --- direct call: confirmation first, dial only later ---

    @Test
    fun `direct call shows the selected card and never dials in its own turn`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        val result = callPlace("Аптека Б")

        assertTrue(result.getBoolean("ok"))
        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("shown", result.getString("surface"))
        assertEquals(
            "The place card with a \"Call\" button is on screen. Ask for confirmation; " +
                "after \"yes\" call call_place again with the same query — the call will start.",
            result.getString("hint"),
        )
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
        // U2 §6: the same-turn repeat carries no surface key at all — only the exact
        // same-turn hint, with no card disposition to contradict.
        assertFalse(again.has("surface"))
        assertEquals(
            "The confirmation was requested in this turn; wait for the driver's confirmation " +
                "and do not call in the same turn.",
            again.getString("hint"),
        )
        assertTrue(starter.calls.isEmpty())
    }

    // --- U2 §6 surface/hint contract per disposition (mocked presenter seam) ---

    @Test
    fun `confirmation result carries the queued surface and hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        val result = JSONObject(flowWithPresenterDisposition(CardDisposition.QUEUED)
            .execute(JSONObject().put("query", "Аптека Б")))

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("queued", result.getString("surface"))
        assertEquals(CardSurfaceHints.QUEUED, result.getString("hint"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `confirmation result carries the deferred surface and hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        val result = JSONObject(flowWithPresenterDisposition(CardDisposition.DEFERRED)
            .execute(JSONObject().put("query", "Аптека Б")))

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("deferred", result.getString("surface"))
        assertEquals(CardSurfaceHints.DEFERRED, result.getString("hint"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `confirmation result carries the failed surface and hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        val result = JSONObject(flowWithPresenterDisposition(CardDisposition.FAILED)
            .execute(JSONObject().put("query", "Аптека Б")))

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("failed", result.getString("surface"))
        assertEquals(CardSurfaceHints.FAILED, result.getString("hint"))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `confirmation result carries the unavailable surface and the spoken hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))

        val result = JSONObject(flowWithPresenterDisposition(CardDisposition.UNAVAILABLE)
            .execute(JSONObject().put("query", "Аптека Б")))

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("unavailable", result.getString("surface"))
        assertEquals(
            "Screen unavailable: name the place and ask for confirmation; " +
                "after \"yes\" call call_place again with the same query — the call will start.",
            result.getString("hint"),
        )
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `no-phone failure carries the queued surface and the suffixed hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place(phone = null)))

        val result = JSONObject(flowWithPresenterDisposition(CardDisposition.QUEUED)
            .execute(JSONObject().put("query", "Аптека Б")))

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_phone", result.getString("status"))
        assertEquals("queued", result.getString("surface"))
        assertEquals(
            "This place has no verified number — there is nowhere to call. ${CardSurfaceHints.QUEUED}",
            result.getString("hint"),
        )
    }

    @Test
    fun `no-phone failure carries the deferred surface and the suffixed hint`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place(phone = null)))

        val result = JSONObject(flowWithPresenterDisposition(CardDisposition.DEFERRED)
            .execute(JSONObject().put("query", "Аптека Б")))

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_phone", result.getString("status"))
        assertEquals("deferred", result.getString("surface"))
        assertEquals(
            "This place has no verified number — there is nowhere to call. ${CardSurfaceHints.DEFERRED}",
            result.getString("hint"),
        )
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
    fun `explicitly cleared pending in the same turn still needs confirmation via the presented record`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found("osm", listOf(place()))
        placeDetails("Аптека Б")
        // An explicit clearPending() is the replacement/non-Call-action path (CardOverlayManager
        // passes the incoming card's own ref as the exemption). Card close/auto-hide KEEP the
        // pending record instead (INV-326) — that path is pinned in CardOverlayManagerTest.
        // Here the cleared pending must not let the same-turn cached path dial directly.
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
        )

        val first = callPlace("Аптека Б, Мира 2")
        assertEquals("confirmation_requested", first.getString("status"))
        newTurn()
        val second = callPlace("Аптека Б, Мира 2")

        assertEquals("calling", second.getString("status"))
        assertEquals(listOf("+79161234562"), starter.calls)
        coVerify(exactly = 0) { resolver.lookup(any(), any(), any(), any()) }
    }

    @Test
    fun `a model-supplied phone argument is ignored in favour of the backend number`() = runTest {
        store.putSearchCandidates(
            city = null,
            candidates = listOf(PlaceCandidate(place(), "brave", "Аптека Б, Мира 2")),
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
    fun `multiple lookup results return multiple_matches and store the full candidates`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    place(name = "Аптека А", phone = "+79161234561", id = "osm:node/1"),
                    place(),
                ),
            )

        val result = callPlace("Аптека")

        // U2 model-first: no overlay, no dial; labels go back to the model and the full
        // candidates (phone/coords) are cached for a zero-lookup selection follow-up.
        assertEquals("multiple_matches", result.getString("status"))
        assertTrue(result.getBoolean("ok"))
        assertEquals(2, result.getJSONArray("options").length())
        assertTrue(starter.calls.isEmpty())
        assertEquals(null, choices.current())
        val resolved = store.resolve("Аптека А, Мира 2", null)
        assertEquals("+79161234561", resolved?.candidate?.place?.phone)
        assertEquals(55.752, resolved?.candidate?.place?.lat!!, 1e-9)
        assertEquals(37.61, resolved?.candidate?.place?.lon!!, 1e-9)
    }

    @Test
    fun `multiple lookup results with show_choices present the choice overlay`() = runTest {
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            PlaceLookupResult.Found(
                "osm",
                listOf(
                    place(name = "Аптека А", phone = "+79161234561", id = "osm:node/1"),
                    place(),
                ),
            )

        val result = callPlace("Аптека", showChoices = true)

        assertEquals("awaiting_selection", result.getString("status"))
        assertTrue(starter.calls.isEmpty())
        assertEquals("place", choices.current()?.kind)
        assertEquals(2, choices.current()?.options?.size)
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
}
