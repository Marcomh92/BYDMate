package com.bydmate.app.agent.place

import com.bydmate.app.agent.choice.ChoiceSelection
import com.bydmate.app.agent.choice.ChoiceSessionManager
import org.junit.Assert.assertEquals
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

    private lateinit var store: PlaceCandidateStore

    @Before
    fun setup() {
        store = PlaceCandidateStore()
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

    @Test
    fun `complete candidate resolves by spoken label with phone and coordinates`() {
        store.putChoiceCandidates("c1", "Москва", three(), nowMs = 0L)

        val resolved = store.resolve("Аптека Б, Мира 2", "Москва", nowMs = 1L)

        assertEquals("+79161234562", resolved?.candidate?.place?.phone)
        assertEquals(55.752, resolved?.candidate?.place?.lat!!, 1e-9)
        assertEquals(37.61, resolved?.candidate?.place?.lon!!, 1e-9)
        assertEquals("Москва", resolved?.city)
        assertEquals(2, resolved?.index)
        assertNull("snapshot must be consumed into last-resolved", store.activeChoiceId())
    }

    @Test
    fun `candidate resolves by place name alone`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        val resolved = store.resolve("Аптека А", null, nowMs = 1L)

        assertEquals("+79161234561", resolved?.candidate?.place?.phone)
        assertEquals(1, resolved?.index)
    }

    @Test
    fun `candidate resolves by the spoken ordinal the second one`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        val resolved = store.resolve("the second one", null, nowMs = 1L)

        assertEquals("Аптека Б", resolved?.candidate?.place?.name)
        assertEquals(2, resolved?.index)
    }

    @Test
    fun `russian spoken ordinal resolves against the snapshot`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        val resolved = store.resolve("третий", null, nowMs = 1L)

        assertEquals("Аптека В", resolved?.candidate?.place?.name)
        assertEquals(3, resolved?.index)
    }

    @Test
    fun `overlay selection moves the picked candidate into last resolved`() {
        store.putChoiceCandidates("c1", "Москва", three(), nowMs = 0L)

        store.onSelection(
            ChoiceSelection(choiceId = "c1", index = 2, optionId = "p2", label = "Аптека Б, Мира 2", kind = "place"),
            nowMs = 5L,
        )
        val resolved = store.resolve("Аптека Б, Мира 2", "москва", nowMs = 6L)

        assertEquals("+79161234562", resolved?.candidate?.place?.phone)
        assertEquals(2, resolved?.index)
        assertNull(store.activeChoiceId())
    }

    @Test
    fun `selection for a different choice id does not move a candidate`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        store.onSelection(
            ChoiceSelection(choiceId = "other", index = 1, optionId = "p1", label = "Аптека А, Ленина 1", kind = "place"),
            nowMs = 5L,
        )

        assertEquals("c1", store.activeChoiceId())
        assertEquals("Аптека А", store.resolve("Аптека А, Ленина 1", null, 6L)?.candidate?.place?.name)
    }

    @Test
    fun `selection with an out-of-range index falls back to the label`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        store.onSelection(
            ChoiceSelection(choiceId = "c1", index = 99, optionId = "p99", label = "Аптека Б, Мира 2", kind = "place"),
            nowMs = 5L,
        )

        val resolved = store.resolve("Аптека Б, Мира 2", null, nowMs = 6L)
        assertEquals("+79161234562", resolved?.candidate?.place?.phone)
        assertEquals(99, resolved?.index)
        assertNull(store.activeChoiceId())
    }

    @Test
    fun `new candidate list drops the previously resolved place`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)
        assertEquals("Аптека А", store.resolve("Аптека А, Ленина 1", null, 1L)?.candidate?.place?.name)

        store.putSearchCandidates(
            city = null,
            candidates = listOf(candidate("Кафе Г", "Тверская 4", "+79161234564", 4)),
            nowMs = 2L,
        )

        assertNull(
            "the old last-resolved place must not survive a new search candidate list",
            store.resolve("Аптека А, Ленина 1", null, 3L),
        )

        // Same guarantee for a fresh choice snapshot.
        store.putChoiceCandidates("c2", null, three(), nowMs = 4L)
        assertEquals("Аптека Б", store.resolve("Аптека Б, Мира 2", null, 5L)?.candidate?.place?.name)
        store.putChoiceCandidates(
            "c3",
            null,
            listOf(candidate("Кафе Г", "Тверская 4", "+79161234564", 4)),
            nowMs = 6L,
        )
        assertNull(
            "the old last-resolved place must not survive a new choice candidate list",
            store.resolve("Аптека Б, Мира 2", null, 7L),
        )
    }

    @Test
    fun `clearActiveSnapshot drops the snapshot but keeps the last resolved place`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)
        store.rememberPresented(three()[0], city = null, turnId = 1L, nowMs = 1L)

        store.clearActiveSnapshot()

        assertNull(store.activeChoiceId())
        assertEquals("+79161234561", store.resolve("Аптека А, Ленина 1", null, 2L)?.candidate?.place?.phone)
        assertNull("snapshot-only candidates must be gone", store.resolve("Аптека Б, Мира 2", null, 3L))
    }

    @Test
    fun `unmatched query clears the snapshot so stale options cannot leak`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        assertNull(store.resolve("Совсем другое место", null, nowMs = 1L))
        assertNull(store.resolve("Аптека А, Ленина 1", null, nowMs = 2L))
    }

    @Test
    fun `new candidate list replaces the previous snapshot`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)
        store.putSearchCandidates(
            city = null,
            candidates = listOf(candidate("Кафе Г", "Тверская 4", "+79161234564", 4)),
            nowMs = 1L,
        )

        assertNull(store.resolve("Аптека А, Ленина 1", null, nowMs = 2L))
        assertNull("unmatched resolve must have dropped the replacement too", store.activeChoiceId())
    }

    @Test
    fun `replacement snapshot resolves its own candidates`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)
        store.putSearchCandidates(
            city = null,
            candidates = listOf(candidate("Кафе Г", "Тверская 4", "+79161234564", 4)),
            nowMs = 1L,
        )

        val resolved = store.resolve("Кафе Г, Тверская 4", null, nowMs = 2L)

        assertEquals("+79161234564", resolved?.candidate?.place?.phone)
    }

    @Test
    fun `city mismatch fails closed and clears the snapshot`() {
        store.putChoiceCandidates("c1", "Москва", three(), nowMs = 0L)

        assertNull(store.resolve("Аптека А, Ленина 1", "Казань", nowMs = 1L))
        assertNull(store.activeChoiceId())
        assertNull(store.resolve("Аптека А, Ленина 1", "Москва", nowMs = 2L))
    }

    @Test
    fun `requested city never matches an unknown snapshot city`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        assertNull(store.resolve("Аптека А, Ленина 1", "Москва", nowMs = 1L))
    }

    @Test
    fun `missing requested city accepts a known snapshot city`() {
        store.putChoiceCandidates("c1", "Москва", three(), nowMs = 0L)

        val resolved = store.resolve("Аптека А, Ленина 1", null, nowMs = 1L)

        assertEquals("Москва", resolved?.city)
        assertEquals("+79161234561", resolved?.candidate?.place?.phone)
    }

    @Test
    fun `snapshot resolves just before the TTL and expires exactly at it`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)
        val before = store.resolve("Аптека А, Ленина 1", null, nowMs = ChoiceSessionManager.TTL_MS - 1)
        assertEquals("Аптека А", before?.candidate?.place?.name)

        val fresh = PlaceCandidateStore()
        fresh.putChoiceCandidates("c1", null, three(), nowMs = 0L)
        assertNull(fresh.resolve("Аптека А, Ленина 1", null, nowMs = ChoiceSessionManager.TTL_MS))
    }

    @Test
    fun `last resolved place expires at the TTL too`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)
        store.resolve("Аптека А, Ленина 1", null, nowMs = 1L)

        assertTrue(store.resolve("Аптека А", null, nowMs = 1L + ChoiceSessionManager.TTL_MS - 1) != null)
        assertNull(store.resolve("Аптека А", null, nowMs = 1L + ChoiceSessionManager.TTL_MS))
    }

    @Test
    fun `closing the choice clears only its own snapshot`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        store.onChoiceClosed("other")
        assertEquals("c1", store.activeChoiceId())

        store.onChoiceClosed("c1")
        assertNull(store.activeChoiceId())
        assertNull(store.resolve("Аптека А, Ленина 1", null, nowMs = 1L))
    }

    @Test
    fun `a new choice presentation clears the previous snapshot`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        store.onChoicePresented()

        assertNull(store.activeChoiceId())
        assertNull(store.resolve("Аптека А, Ленина 1", null, nowMs = 1L))
    }

    @Test
    fun `duplicate exact names never resolve falsely`() {
        val dupes = listOf(
            candidate("Аптека", "Ленина 1", "+79161234561", 1),
            candidate("Аптека", "Мира 2", "+79161234562", 2),
        )
        store.putChoiceCandidates("c1", null, dupes, nowMs = 0L)

        assertNull(store.resolve("Аптека", null, nowMs = 1L))
    }

    @Test
    fun `blank query resolves nothing`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        assertNull(store.resolve("   ", null, nowMs = 1L))
        assertEquals("c1", store.activeChoiceId())
    }

    @Test
    fun `snapshot is bounded at fifty candidates`() {
        val many = (1..55).map { candidate("Место $it", "Адрес $it", "+791600000$it", it) }
        store.putChoiceCandidates("c1", null, many, nowMs = 0L)

        assertEquals("Место 50", store.resolve("Место 50, Адрес 50", null, nowMs = 1L)?.candidate?.place?.name)
    }

    @Test
    fun `fifty-first candidate is outside the bounded snapshot`() {
        val many = (1..55).map { candidate("Место $it", "Адрес $it", "+791600000$it", it) }
        store.putChoiceCandidates("c1", null, many, nowMs = 0L)

        assertNull(store.resolve("Место 51, Адрес 51", null, nowMs = 1L))
    }

    @Test
    fun `remembered presented place keeps its turn stamp for later resolution`() {
        val presented = three()[1]

        store.rememberPresented(presented, "Москва", turnId = 7L, nowMs = 10L)
        val resolved = store.resolve("Аптека Б", "Москва", nowMs = 11L)

        assertEquals(7L, resolved?.presentedTurnId)
        assertEquals("+79161234562", resolved?.candidate?.place?.phone)
    }

    @Test
    fun `remembered place resolves by its selection ordinal`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)
        store.onSelection(
            ChoiceSelection(choiceId = "c1", index = 2, optionId = "p2", label = "Аптека Б, Мира 2", kind = "place"),
            nowMs = 1L,
        )
        store.rememberPresented(three()[1], null, turnId = 3L, nowMs = 2L)

        val resolved = store.resolve("второй", null, nowMs = 3L)

        assertEquals("Аптека Б", resolved?.candidate?.place?.name)
        assertEquals(3L, resolved?.presentedTurnId)
    }

    @Test
    fun `clearPresented drops the last resolved place`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)
        store.resolve("Аптека А, Ленина 1", null, nowMs = 1L)

        store.clearPresented()

        assertNull(store.resolve("Аптека А", null, nowMs = 2L))
    }

    @Test
    fun `label prefix resolves a unique candidate`() {
        store.putChoiceCandidates("c1", null, three(), nowMs = 0L)

        val resolved = store.resolve("Аптека Б, Ми", null, nowMs = 1L)

        assertEquals("Аптека Б", resolved?.candidate?.place?.name)
    }
}
