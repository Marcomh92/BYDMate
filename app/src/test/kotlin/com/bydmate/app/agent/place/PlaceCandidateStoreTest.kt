package com.bydmate.app.agent.place

import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceSelection
import com.bydmate.app.agent.choice.ChoiceSessionManager
import javax.inject.Inject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Snapshot contract of [PlaceCandidateStore]: complete backend candidates (phone and
 * coordinates included) resolve by label, place name, or spoken ordinal with no backend call;
 * city matching fails closed; snapshots expire at the 60 s choice TTL and are cleared on
 * consumption, replacement, cancel, and selection.
 *
 * Tier T1 (wrong-place reuse could dial or route to the wrong business).
 */
class PlaceCandidateStoreTest {

    private var nowMsValue = 0L
    private lateinit var store: PlaceCandidateStore

    @Before
    fun setup() {
        nowMsValue = 0L
        store = PlaceCandidateStore()
        store.nowMs = { nowMsValue }
    }

    private fun candidate(name: String, address: String?, phone: String?, index: Int): PlaceCandidate =
        PlaceCandidate(
            place = PlaceDetails(
                name = name,
                address = address,
                lat = 55.75 + index * 0.001,
                lon = 37.61,
                hoursToday = "09:00–18:00",
                id = "osm:node/$index",
                phone = phone,
            ),
            source = "osm",
            label = if (address == null) name else "$name, $address",
        )

    private fun three(): List<PlaceCandidate> = listOf(
        candidate("Аптека А", "Ленина 1", "+79161234561", 1),
        candidate("Аптека Б", "Мира 2", "+79161234562", 2),
        candidate("Аптека В", "Садовая 3", null, 3),
    )

    private fun cafe(): List<PlaceCandidate> =
        listOf(candidate("Кафе Г", "Тверская 4", "+79161234564", 4))

    @Test
    fun `complete candidate resolves by spoken label with phone and coordinates`() {
        store.putChoiceCandidates("c1", "Москва", three())

        val resolved = store.resolve("Аптека Б, Мира 2", "Москва")

        assertEquals("+79161234562", resolved?.candidate?.place?.phone)
        assertEquals(55.752, resolved?.candidate?.place?.lat!!, 1e-9)
        assertEquals(37.61, resolved?.candidate?.place?.lon!!, 1e-9)
        assertEquals("Москва", resolved?.city)
        assertEquals(2, resolved?.index)
        assertNull("snapshot must be consumed into last-resolved", store.activeChoiceId())
    }

    @Test
    fun `candidate resolves by place name alone`() {
        store.putChoiceCandidates("c1", null, three())

        val resolved = store.resolve("Аптека А", null)

        assertEquals("+79161234561", resolved?.candidate?.place?.phone)
        assertEquals(1, resolved?.index)
    }

    @Test
    fun `candidate resolves by the spoken ordinal the second one`() {
        store.putChoiceCandidates("c1", null, three())

        val resolved = store.resolve("the second one", null)

        assertEquals("Аптека Б", resolved?.candidate?.place?.name)
        assertEquals(2, resolved?.index)
    }

    @Test
    fun `russian spoken ordinal resolves against the snapshot`() {
        store.putChoiceCandidates("c1", null, three())

        val resolved = store.resolve("третий", null)

        assertEquals("Аптека В", resolved?.candidate?.place?.name)
        assertEquals(3, resolved?.index)
    }

    @Test
    fun `empty model-first candidate list never replaces a live snapshot`() {
        store.putChoiceCandidates("c1", null, three())

        store.putCandidates("аптека", null, emptyList())

        val resolved = store.resolve("Аптека Б, Мира 2", null)
        assertEquals("Аптека Б", resolved?.candidate?.place?.name)
    }

    @Test
    fun `explicit selection matching nothing returns unmatched options and keeps the snapshot`() {
        store.putCandidates("аптека", null, three())

        val result = store.resolveAnswer("аптека", null, selection = "Несуществующая")

        assertTrue(result is PlaceResolution.Unmatched)
        assertEquals(3, (result as PlaceResolution.Unmatched).options.size)
        // The snapshot survived the miss: a later label pick still resolves from cache.
        val resolved = store.resolve("Аптека В", null)
        assertEquals("Аптека В", resolved?.candidate?.place?.name)
    }

    @Test
    fun `overlay pick is consumed exactly once regardless of the next query and city`() {
        store.putChoiceCandidates("c1", null, three(), query = "аптека")
        store.onSelection(ChoiceSelection("c1", 2, "opt-b", "Аптека Б, Мира 2", "place"))

        val first = store.resolveAnswer("аптека", "Казань", selection = null)
        assertTrue(first is PlaceResolution.Resolved)
        assertEquals("Аптека Б", (first as PlaceResolution.Resolved).place.candidate.place.name)

        val second = store.resolveAnswer("кафе совсем другое", null, selection = null)
        assertEquals(PlaceResolution.None, second)
    }

    @Test
    fun `overlay selection moves the picked candidate into last resolved`() {
        store.putChoiceCandidates("c1", "Москва", three())

        store.onSelection(
            ChoiceSelection(choiceId = "c1", index = 2, optionId = "p2", label = "Аптека Б, Мира 2", kind = "place"),
        )
        val resolved = store.resolve("Аптека Б, Мира 2", "москва")

        assertEquals("+79161234562", resolved?.candidate?.place?.phone)
        assertEquals(2, resolved?.index)
        assertNull(store.activeChoiceId())
    }

    @Test
    fun `selection for a different choice id does not move a candidate`() {
        store.putChoiceCandidates("c1", null, three())

        store.onSelection(
            ChoiceSelection(choiceId = "other", index = 1, optionId = "p1", label = "Аптека А, Ленина 1", kind = "place"),
        )

        assertEquals("c1", store.activeChoiceId())
        assertEquals("Аптека А", store.resolve("Аптека А, Ленина 1", null)?.candidate?.place?.name)
    }

    @Test
    fun `selection with an out-of-range index falls back to the label and records the matched position`() {
        store.putChoiceCandidates("c1", null, three())

        store.onSelection(
            ChoiceSelection(choiceId = "c1", index = 99, optionId = "p99", label = "Аптека Б, Мира 2", kind = "place"),
        )

        val resolved = store.resolve("Аптека Б, Мира 2", null)
        assertEquals("+79161234562", resolved?.candidate?.place?.phone)
        // The fallback records the matched candidate's actual 1-based position, not the bogus 99.
        assertEquals(2, resolved?.index)
        assertNull(store.activeChoiceId())
    }

    @Test
    fun `new candidate list drops the previously resolved place`() {
        store.putChoiceCandidates("c1", null, three())
        assertEquals("Аптека А", store.resolve("Аптека А, Ленина 1", null)?.candidate?.place?.name)

        store.putSearchCandidates(city = null, candidates = cafe())

        assertNull(
            "the old last-resolved place must not survive a new search candidate list",
            store.resolve("Аптека А, Ленина 1", null),
        )

        // Same guarantee for a fresh choice snapshot.
        store.putChoiceCandidates("c2", null, three())
        assertEquals("Аптека Б", store.resolve("Аптека Б, Мира 2", null)?.candidate?.place?.name)
        store.putChoiceCandidates("c3", null, cafe())
        assertNull(
            "the old last-resolved place must not survive a new choice candidate list",
            store.resolve("Аптека Б, Мира 2", null),
        )
    }

    @Test
    fun `clearActiveSnapshot drops the snapshot but keeps the last resolved place`() {
        store.putChoiceCandidates("c1", null, three())
        store.rememberPresented(three()[0], city = null, turnId = 1L)

        store.clearActiveSnapshot()

        assertNull(store.activeChoiceId())
        assertEquals("+79161234561", store.resolve("Аптека А, Ленина 1", null)?.candidate?.place?.phone)
        assertNull("snapshot-only candidates must be gone", store.resolve("Аптека Б, Мира 2", null))
    }

    // U2: an unmatched follow-up must NOT drop the candidates — the model/driver can still
    // pick from the same list (by selection or show_choices) without another backend call.
    @Test
    fun `unmatched query preserves the snapshot so a later pick still resolves`() {
        store.putChoiceCandidates("c1", null, three())

        assertNull(store.resolve("Совсем другое место", null))
        assertEquals("c1", store.activeChoiceId())
        assertEquals("+79161234561", store.resolve("Аптека А, Ленина 1", null)?.candidate?.place?.phone)
    }

    // U2: a new candidate list supersedes the old one. Callers cancel a live place choice
    // before storing new candidates, so replacing the snapshot behind a pending overlay
    // pick cannot happen through the contributor paths; the store itself always installs
    // the newest list (and drops the choiceId binding of the previous one).
    @Test
    fun `search candidates replace an active choice snapshot`() {
        store.putChoiceCandidates("c1", null, three())
        store.putSearchCandidates(city = null, candidates = cafe())

        assertNull("model-first snapshot has no choice id", store.activeChoiceId())
        assertNull("the superseded candidate must not resolve", store.resolve("Аптека А, Ленина 1", null))
        assertEquals("+79161234564", store.resolve("Кафе Г, Тверская 4", null)?.candidate?.place?.phone)
    }

    // U2: a named-city snapshot rejects a different requested city for query matching,
    // but the snapshot itself survives so a matching-city retry still resolves from cache.
    @Test
    fun `city mismatch fails closed but preserves the snapshot`() {
        store.putChoiceCandidates("c1", "Москва", three())

        assertNull(store.resolve("Аптека А, Ленина 1", "Казань"))
        assertEquals("c1", store.activeChoiceId())
        assertEquals("+79161234561", store.resolve("Аптека А, Ленина 1", "Москва")?.candidate?.place?.phone)
    }

    // U2: a snapshot whose city was never known accepts a requested city — the candidates
    // were returned for the current lookup and the model only repeats the city for context.
    @Test
    fun `requested city matches an unknown snapshot city`() {
        store.putChoiceCandidates("c1", null, three())

        val resolved = store.resolve("Аптека А, Ленина 1", "Москва")

        assertEquals("+79161234561", resolved?.candidate?.place?.phone)
        assertEquals("Москва", resolved?.city)
    }

    @Test
    fun `missing requested city accepts a known snapshot city`() {
        store.putChoiceCandidates("c1", "Москва", three())

        val resolved = store.resolve("Аптека А, Ленина 1", null)

        assertEquals("Москва", resolved?.city)
        assertEquals("+79161234561", resolved?.candidate?.place?.phone)
    }

    @Test
    fun `snapshot resolves just before the TTL and expires exactly at it`() {
        store.putChoiceCandidates("c1", null, three())
        nowMsValue = ChoiceSessionManager.TTL_MS - 1
        val before = store.resolve("Аптека А, Ленина 1", null)
        assertEquals("Аптека А", before?.candidate?.place?.name)

        nowMsValue = 0L
        val fresh = PlaceCandidateStore()
        fresh.nowMs = { nowMsValue }
        fresh.putChoiceCandidates("c1", null, three())
        nowMsValue = ChoiceSessionManager.TTL_MS
        assertNull(fresh.resolve("Аптека А, Ленина 1", null))
    }

    @Test
    fun `last resolved place expires at the TTL too`() {
        store.putChoiceCandidates("c1", null, three())
        nowMsValue = 1L
        assertEquals("Аптека А", store.resolve("Аптека А, Ленина 1", null)?.candidate?.place?.name)

        nowMsValue = 1L + ChoiceSessionManager.TTL_MS - 1
        assertNotNull(store.resolve("Аптека А", null))
        nowMsValue = 1L + ChoiceSessionManager.TTL_MS
        assertNull(store.resolve("Аптека А", null))
    }

    @Test
    fun `closing the choice clears only its own snapshot`() {
        store.putChoiceCandidates("c1", null, three())

        store.onChoiceClosed("other")
        assertEquals("c1", store.activeChoiceId())

        store.onChoiceClosed("c1")
        assertNull(store.activeChoiceId())
        assertNull(store.resolve("Аптека А, Ленина 1", null))
    }

    @Test
    fun `non-place choice presentations keep the model-first snapshot`() {
        store.putChoiceCandidates("c1", null, three())

        store.onChoicePresented("contact")
        assertEquals("c1", store.activeChoiceId())

        store.onChoicePresented("choice")
        assertEquals("c1", store.activeChoiceId())

        store.onChoicePresented("generic")
        assertEquals("c1", store.activeChoiceId())
        assertNotNull(store.resolve("Аптека А, Ленина 1", null))
    }

    @Test
    fun `a new choice presentation clears the previous snapshot`() {
        store.putChoiceCandidates("c1", null, three())

        store.onChoicePresented("place")

        assertNull(store.activeChoiceId())
        assertNull(store.resolve("Аптека А, Ленина 1", null))
    }

    @Test
    fun `duplicate exact names never resolve falsely`() {
        val dupes = listOf(
            candidate("Аптека", "Ленина 1", "+79161234561", 1),
            candidate("Аптека", "Мира 2", "+79161234562", 2),
        )
        store.putChoiceCandidates("c1", null, dupes)

        assertNull(store.resolve("Аптека", null))
    }

    @Test
    fun `blank query resolves nothing`() {
        store.putChoiceCandidates("c1", null, three())

        assertNull(store.resolve("   ", null))
        assertEquals("c1", store.activeChoiceId())
    }

    @Test
    fun `snapshot is bounded at fifty candidates`() {
        val many = (1..55).map { candidate("Место $it", "Адрес $it", "+791600000$it", it) }
        store.putChoiceCandidates("c1", null, many)

        assertEquals("Место 50", store.resolve("Место 50, Адрес 50", null)?.candidate?.place?.name)
    }

    @Test
    fun `fifty-first candidate is outside the bounded snapshot`() {
        val many = (1..55).map { candidate("Место $it", "Адрес $it", "+791600000$it", it) }
        store.putChoiceCandidates("c1", null, many)

        assertNull(store.resolve("Место 51, Адрес 51", null))
    }

    @Test
    fun `remembered presented place keeps its turn stamp for later resolution`() {
        val presented = three()[1]

        store.rememberPresented(presented, "Москва", turnId = 7L)
        val resolved = store.resolve("Аптека Б", "Москва")

        assertEquals(7L, resolved?.presentedTurnId)
        assertEquals("+79161234562", resolved?.candidate?.place?.phone)
    }

    @Test
    fun `remembered place resolves by its selection ordinal`() {
        store.putChoiceCandidates("c1", null, three())
        store.onSelection(
            ChoiceSelection(choiceId = "c1", index = 2, optionId = "p2", label = "Аптека Б, Мира 2", kind = "place"),
        )
        store.rememberPresented(three()[1], null, turnId = 3L)

        val resolved = store.resolve("второй", null)

        assertEquals("Аптека Б", resolved?.candidate?.place?.name)
        assertEquals(3L, resolved?.presentedTurnId)
    }

    @Test
    fun `clearPresented drops the last resolved place`() {
        store.putChoiceCandidates("c1", null, three())
        store.resolve("Аптека А, Ленина 1", null)

        store.clearPresented()

        assertNull(store.resolve("Аптека А", null))
    }

    @Test
    fun `label prefix resolves a unique candidate`() {
        store.putChoiceCandidates("c1", null, three())

        val resolved = store.resolve("Аптека Б, Ми", null)

        assertEquals("Аптека Б", resolved?.candidate?.place?.name)
    }

    // Regression: the store must stamp and prune in ONE clock domain — the injected monotonic
    // ChoiceClock. Small monotonic stamps (~0) must never be pruned by a wall-clock-sized
    // instant, and a selection stamped on the monotonic domain stays resolvable. The clock
    // counter also pins the stamp side: every mutating entry point must consult the injected
    // clock (a method bypassing it for wall time would leave the counter unchanged).
    @Test
    fun `injected monotonic clock domain keeps snapshot and selection live`() {
        var monoMs = 0L
        var clockCalls = 0
        val monoStore = PlaceCandidateStore(ChoiceClock { clockCalls++; monoMs })

        fun assertConsulted(before: Int, method: String) {
            assertTrue("$method must consult the injected clock", clockCalls > before)
        }

        var before = clockCalls
        monoStore.putSearchCandidates(city = null, candidates = cafe())
        assertConsulted(before, "putSearchCandidates")

        before = clockCalls
        monoStore.putChoiceCandidates("c1", null, three())
        assertConsulted(before, "putChoiceCandidates")

        monoMs += 5_000L
        before = clockCalls
        monoStore.onSelection(
            ChoiceSelection(choiceId = "c1", index = 2, optionId = "p2", label = "Аптека Б, Мира 2", kind = "place"),
        )
        assertConsulted(before, "onSelection")

        before = clockCalls
        monoStore.rememberPresented(three()[1], city = null, turnId = 1L)
        assertConsulted(before, "rememberPresented")

        monoMs += 5_000L
        before = clockCalls
        val resolved = monoStore.resolve("Аптека Б, Мира 2", null)
        assertConsulted(before, "resolve")

        assertEquals("+79161234562", resolved?.candidate?.place?.phone)
        assertEquals(2, resolved?.index)
    }

    // Regression: an empty search result must not erase the last resolved place (the old code
    // installed an empty snapshot and cleared lastResolved).
    @Test
    fun `empty search candidate list does not drop the last resolved place`() {
        store.putChoiceCandidates("c1", null, three())
        assertEquals("Аптека А", store.resolve("Аптека А, Ленина 1", null)?.candidate?.place?.name)

        store.putSearchCandidates(city = null, candidates = emptyList())

        assertEquals("Аптека А", store.resolve("Аптека А, Ленина 1", null)?.candidate?.place?.name)
    }

    @Test
    fun `empty search candidate list does not clear an active choice snapshot`() {
        store.putChoiceCandidates("c1", null, three())

        store.putSearchCandidates(city = null, candidates = emptyList())

        assertEquals("c1", store.activeChoiceId())
        assertEquals("Аптека А", store.resolve("Аптека А, Ленина 1", null)?.candidate?.place?.name)
    }

    // U2: storing a new candidate list supersedes the previous state wholesale — the old
    // snapshot and the presented record are both dropped (callers cancel a live place
    // choice first so no overlay can reference the superseded candidates).
    @Test
    fun `search candidates supersede the presented place and the choice snapshot`() {
        store.putChoiceCandidates("c1", null, three())
        store.rememberPresented(three()[0], city = null, turnId = 1L)

        store.putSearchCandidates(city = null, candidates = cafe())

        assertNull(store.activeChoiceId())
        assertNull(store.resolve("Аптека А, Ленина 1", null))
        assertEquals("+79161234564", store.resolve("Кафе Г, Тверская 4", null)?.candidate?.place?.phone)
    }

    // Prune runs before the live-choice guard: once the choice snapshot is past its TTL, a new
    // search list is accepted instead of being blocked forever by the stale snapshot.
    @Test
    fun `expired choice snapshot is pruned before the search guard so new candidates are accepted`() {
        store.putChoiceCandidates("c1", null, three())
        nowMsValue = ChoiceSessionManager.TTL_MS + 1_000L

        store.putSearchCandidates(city = null, candidates = cafe())

        assertNull(store.activeChoiceId())
        assertEquals("+79161234564", store.resolve("Кафе Г, Тверская 4", null)?.candidate?.place?.phone)
    }

    // Regression: normalize folds ё→е on both stored labels and queries (spoken queries and
    // provider labels routinely disagree on ё).
    @Test
    fun `yo-folded query resolves a yo-stored candidate`() {
        val yo = listOf(candidate("Аптека Ёлочка", "Ленина 1", "+79161234565", 1))
        store.putChoiceCandidates("c1", null, yo)

        val resolved = store.resolve("Аптека Елочка, Ленина 1", null)

        assertEquals("+79161234565", resolved?.candidate?.place?.phone)
    }

    @Test
    fun `primary constructor is the injected monotonic-clock constructor`() {
        val injected = PlaceCandidateStore::class.java.constructors
            .single { it.getAnnotation(Inject::class.java) != null }

        assertEquals(listOf(ChoiceClock::class.java), injected.parameterTypes.toList())
    }
}
