package com.bydmate.app.agent.call

import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.place.PlaceCandidate
import com.bydmate.app.agent.place.PlaceCandidateStore
import com.bydmate.app.agent.place.PlaceDetails
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Two-step state machine of [PlaceCallDispatcher]: opaque verified refs and the single
 * turn-stamped pending record are consume-once, expire at 60 s, fail closed on a known-city
 * mismatch (a pending record whose city was never known accepts an answer that names one),
 * and only ever dial the backend-verified normalized phone — never a model-supplied number.
 *
 * Tier T1 (a duplicate or wrong-number dial is the failure this unit exists to prevent).
 */
class PlaceCallDispatcherTest {

    private lateinit var starter: CountingStarter
    private lateinit var store: PlaceCandidateStore
    private lateinit var dispatcher: PlaceCallDispatcher
    private lateinit var lease: SessionSurfaceLease
    private var leaseNowMs = 0L

    private class CountingStarter(var outcome: CallOutcome = CallOutcome.Started) : CallStarter {
        val calls = mutableListOf<String>()

        override suspend fun start(normalizedNumber: String): CallOutcome {
            calls += normalizedNumber
            return outcome
        }
    }

    private fun place(phone: String?, name: String = "Аптека Б", address: String? = "Мира 2"): PlaceDetails =
        PlaceDetails(
            name = name,
            address = address,
            lat = 55.752,
            lon = 37.61,
            hoursToday = "09:00–18:00",
            id = "osm:node/2",
            phone = phone,
        )

    private fun candidate(place: PlaceDetails = place("+7 (916) 123-45-62")): PlaceCandidate =
        PlaceCandidate(place, "osm", "Аптека Б, Мира 2")

    @Before
    fun setup() {
        starter = CountingStarter()
        store = PlaceCandidateStore()
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        dispatcher = PlaceCallDispatcher(resolver, store)
        leaseNowMs = 0L
        lease = SessionSurfaceLease(ChoiceClock { leaseNowMs })
            .also { dispatcher.injectSurfaceLease(it) }
    }

    // --- verified refs (card Call tap) ---

    @Test
    fun `registerVerified returns an opaque ref and no ref without a dialable phone`() {
        val ref = dispatcher.registerVerified(place("+79161234562"), atMs = 0L)

        assertNotNull(ref)
        assertFalse("ref must carry no phone text: $ref", ref!!.contains("79161234562"))
        assertNull(dispatcher.registerVerified(place(null), atMs = 0L))
        assertNull(dispatcher.registerVerified(place("   "), atMs = 0L))
        assertNull(dispatcher.registerVerified(place("—"), atMs = 0L))
        assertNull(dispatcher.registerVerified(place("no digits here"), atMs = 0L))
    }

    @Test
    fun `registerVerified refs are opaque and distinct for the same place`() {
        val place = place("+7 (916) 123-45-62")
        val first = dispatcher.registerVerified(place, atMs = 0L)
        val second = dispatcher.registerVerified(place, atMs = 0L)

        assertNotNull(first)
        assertNotNull(second)
        assertTrue("two registrations of one place must mint distinct refs", first != second)
        for (ref in listOf(first!!, second!!)) {
            assertFalse("ref must carry no phone fragments: $ref", ref.contains("916"))
            assertFalse("ref must carry no phone fragments: $ref", ref.contains("1234562"))
            assertFalse("ref must carry no phone fragments: $ref", ref.contains("+7"))
        }
    }

    @Test
    fun `dialByRef dials the backend phone exactly once then expires`() = runTest {
        val ref = dispatcher.registerVerified(place("+7 (916) 123-45-62"), atMs = 0L)!!

        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = 1L))
        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef(ref, atMs = 2L))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    @Test
    fun `dialByRef with an unknown ref dials nothing`() = runTest {
        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef("place-call-999", atMs = 0L))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `dialByRef after the TTL expires without dialling`() = runTest {
        val ref = dispatcher.registerVerified(place("+79161234562"), atMs = 0L)!!

        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef(ref, atMs = 60_000L))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `dialByRef maps starter outcomes honestly`() = runTest {
        starter.outcome = CallOutcome.NeedsUserTap("tel:x")
        val tapRef = dispatcher.registerVerified(place("+79161234562"), atMs = 0L)!!
        assertEquals(PlaceDialOutcome.NeedsUserTap, dispatcher.dialByRef(tapRef, atMs = 1L))

        starter.outcome = CallOutcome.Failed(AndroidCallStarter.REASON_PERMISSION_DENIED)
        val deniedRef = dispatcher.registerVerified(place("+79161234562"), atMs = 0L)!!
        assertEquals(PlaceDialOutcome.PermissionDenied, dispatcher.dialByRef(deniedRef, atMs = 1L))

        starter.outcome = CallOutcome.Failed("boom")
        val failedRef = dispatcher.registerVerified(place("+79161234562"), atMs = 0L)!!
        assertEquals(PlaceDialOutcome.Failed, dispatcher.dialByRef(failedRef, atMs = 1L))
        assertEquals(3, starter.calls.size)
    }

    // --- pending record (spoken confirmation) ---

    private fun pending(turnId: Long = 1L, city: String? = "Москва", atMs: Long = 0L) =
        dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", city, turnId, ref = null),
            atMs = atMs,
        )

    @Test
    fun `same-turn pending never dials but an earlier-turn pending can`() = runTest {
        val record = pending(turnId = 1L)!!

        val sameTurn = dispatcher.matchPending("Аптека Б", "Москва", turnId = 1L, atMs = 1L)
        assertNotNull(sameTurn)
        assertFalse(sameTurn!!.canDial)

        val laterTurn = dispatcher.matchPending("Аптека Б", "Москва", turnId = 2L, atMs = 1L)
        assertTrue(laterTurn!!.canDial)
        assertEquals(record, laterTurn.pending)
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `pending matches by label and name keys`() {
        pending()

        assertNotNull(dispatcher.matchPending("Аптека Б, Мира 2", "Москва", turnId = 2L, atMs = 1L))
        assertNotNull(dispatcher.matchPending("аптека б", "москва", turnId = 2L, atMs = 1L))
        // Tightened per-token matching: a shorter query abbreviation still matches, but a
        // different single-letter qualifier or a distinct word never does.
        assertNotNull(dispatcher.matchPending("Аптека", "Москва", turnId = 2L, atMs = 1L))
        assertNull(dispatcher.matchPending("Аптека А", "Москва", turnId = 2L, atMs = 1L))
        assertNull(dispatcher.matchPending("Кафе Б", "Москва", turnId = 2L, atMs = 1L))
    }

    @Test
    fun `pending city mismatch fails closed`() {
        pending(city = "Москва")

        assertNull(dispatcher.matchPending("Аптека Б", "Казань", turnId = 2L, atMs = 1L))
        assertNotNull(dispatcher.matchPending("Аптека Б", null, turnId = 2L, atMs = 1L))
    }

    // U2 cityMatchesForAnswer: a pending record whose city was never known accepts an answer
    // that names a city (the candidate came from the current lookup); a known-city mismatch
    // still fails closed (see the test above).
    @Test
    fun `requested city matches a pending record with unknown city`() {
        pending(city = null)

        assertNotNull(dispatcher.matchPending("Аптека Б", "Москва", turnId = 2L, atMs = 1L))
        assertNotNull(dispatcher.matchPending("Аптека Б", null, turnId = 2L, atMs = 1L))
    }

    @Test
    fun `confirmPending dials exactly once then reports already consumed`() = runTest {
        val record = pending(turnId = 1L)!!

        assertEquals(PlaceDialOutcome.Started, dispatcher.confirmPending(record, atMs = 1L))
        assertEquals(PlaceDialOutcome.AlreadyConsumed, dispatcher.confirmPending(record, atMs = 2L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertFalse(dispatcher.hasPending(atMs = 3L))
    }

    @Test
    fun `confirmPending crossing the TTL after matching returns expired`() = runTest {
        val record = pending(turnId = 1L, atMs = 0L)!!
        assertNotNull(dispatcher.matchPending("Аптека Б", "Москва", turnId = 2L, atMs = 59_999L))

        assertEquals(PlaceDialOutcome.Expired, dispatcher.confirmPending(record, atMs = 60_000L))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `expired pending no longer matches`() {
        pending(turnId = 1L, atMs = 0L)

        assertNull(dispatcher.matchPending("Аптека Б", "Москва", turnId = 2L, atMs = 60_000L))
        assertFalse(dispatcher.hasPending(atMs = 60_000L))
    }

    @Test
    fun `replacing the pending record invalidates the previous one and its ref`() = runTest {
        val oldRef = dispatcher.registerVerified(place("+79161234561"), atMs = 0L)!!
        val old = dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(
                candidate(place("+79161234561", name = "Старое", address = "Старая 1")),
                "Старое",
                null,
                turnId = 1L,
                ref = oldRef,
            ),
            atMs = 0L,
        )!!
        val current = pending(turnId = 1L, city = null, atMs = 1L)!!

        assertEquals(PlaceDialOutcome.AlreadyConsumed, dispatcher.confirmPending(old, atMs = 2L))
        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef(oldRef, atMs = 2L))
        assertTrue(starter.calls.isEmpty())
        assertEquals(PlaceDialOutcome.Started, dispatcher.confirmPending(current, atMs = 3L))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    @Test
    fun `card tap consumes the pending record so a spoken confirm cannot redial`() = runTest {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        val record = dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", null, turnId = 1L, ref = ref),
            atMs = 0L,
        )!!

        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = 1L))
        assertEquals(PlaceDialOutcome.AlreadyConsumed, dispatcher.confirmPending(record, atMs = 2L))
        assertEquals(1, starter.calls.size)
    }

    @Test
    fun `clearPending drops the record and its card ref`() = runTest {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", null, turnId = 1L, ref = ref),
            atMs = 0L,
        )

        dispatcher.clearPending()

        assertFalse(dispatcher.hasPending(atMs = 1L))
        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef(ref, atMs = 1L))
        assertTrue(starter.calls.isEmpty())
    }

    // Regression: card replacement passes the incoming card's own Call ref as the exemption —
    // the pending record created for that very card (before publish) must survive replacement
    // with its lease and ref intact.
    @Test
    fun `clearPending with the pending ref exempted keeps record lease and ref`() = runTest {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", null, turnId = 1L, ref = ref),
            atMs = 0L,
        )!!
        assertEquals(1, lease.activeCount())

        dispatcher.clearPending(exceptRef = ref)

        assertTrue(dispatcher.hasPending(atMs = 1L))
        assertEquals(1, lease.activeCount())
        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = 1L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `clearPending with an unrelated exempt ref still clears record lease and ref`() = runTest {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", null, turnId = 1L, ref = ref),
            atMs = 0L,
        )!!
        assertEquals(1, lease.activeCount())

        dispatcher.clearPending(exceptRef = "place-call-999")

        assertFalse(dispatcher.hasPending(atMs = 1L))
        assertEquals(0, lease.activeCount())
        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef(ref, atMs = 1L))
        assertTrue(starter.calls.isEmpty())
    }

    // Regression: createPending with a dead/missing ref returns null and must not disturb the
    // previous pending record or its lease (the flow maps null to `expired`).
    @Test
    fun `createPending with a dead ref refuses without touching the live pending record`() = runTest {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        val record = dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", null, turnId = 1L, ref = ref),
            atMs = 0L,
        )!!
        assertEquals(1, lease.activeCount())

        val refused = dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", null, turnId = 1L, ref = "place-call-999"),
            atMs = 1L,
        )

        assertNull(refused)
        assertEquals("the live lease is untouched by the refused create", 1, lease.activeCount())
        assertEquals(record, dispatcher.matchPending("Аптека Б", null, turnId = 2L, atMs = 2L)?.pending)
        assertEquals(PlaceDialOutcome.Started, dispatcher.confirmPending(record, atMs = 3L))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    @Test
    fun `createPending with a dead ref and no live record stores nothing and takes no lease`() {
        val refused = dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", null, turnId = 1L, ref = "place-call-999"),
            atMs = 0L,
        )

        assertNull(refused)
        assertFalse(dispatcher.hasPending(atMs = 0L))
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `createPending refuses a place without a verified phone`() {
        val created = dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(
                candidate(place(null)),
                "Аптека Б",
                null,
                turnId = 1L,
                ref = null,
            ),
            atMs = 0L,
        )

        assertNull(created)
        assertFalse(dispatcher.hasPending(atMs = 0L))
    }

    @Test
    fun `dialCachedPlace dials the verified phone and refuses a phoneless place`() = runTest {
        assertEquals(PlaceDialOutcome.NoPhone, dispatcher.dialCachedPlace(place(null), atMs = 0L))
        assertEquals(PlaceDialOutcome.Started, dispatcher.dialCachedPlace(candidate().place, atMs = 1L))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    // --- session-lease pin (U4): pending confirmation holds the lease until a terminal path ---

    @Test
    fun `createPending acquires the lease and confirmPending releases it`() = runTest {
        val record = pending(turnId = 1L)!!
        assertEquals(1, lease.activeCount())

        assertEquals(PlaceDialOutcome.Started, dispatcher.confirmPending(record, atMs = 1L))

        assertEquals(0, lease.activeCount())
        assertFalse(lease.isActive())
    }

    @Test
    fun `clearPending releases the lease and a second clear does not underflow`() {
        pending()
        assertEquals(1, lease.activeCount())

        dispatcher.clearPending()
        assertEquals(0, lease.activeCount())
        dispatcher.clearPending()
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `replacing the pending record keeps one lease for the new record`() = runTest {
        val old = pending(turnId = 1L, atMs = 0L)!!
        val current = pending(turnId = 1L, atMs = 1L)!!
        assertEquals(1, lease.activeCount())

        assertEquals(PlaceDialOutcome.AlreadyConsumed, dispatcher.confirmPending(old, atMs = 2L))
        assertEquals("the stale confirm must not release the new lease", 1, lease.activeCount())

        assertEquals(PlaceDialOutcome.Started, dispatcher.confirmPending(current, atMs = 3L))
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `expiry pruning releases the lease`() {
        pending(atMs = 0L)
        assertEquals(1, lease.activeCount())

        assertFalse(dispatcher.hasPending(atMs = 60_000L))

        // leaseNowMs is still 0: the coordinator's own TTL (expires at 60_000 on its clock)
        // cannot explain a zero count — only the dispatcher's prune releasing it can.
        assertEquals(0, lease.activeCount())
        leaseNowMs = 60_000L
        assertEquals(0, lease.activeCount())
        assertFalse(lease.isActive())
    }

    @Test
    fun `dialByRef on the pending ref releases the lease`() = runTest {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", null, turnId = 1L, ref = ref),
            atMs = 0L,
        )
        assertEquals(1, lease.activeCount())

        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = 1L))

        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `dialByRef on an unrelated ref keeps the pending lease`() = runTest {
        val otherRef = dispatcher.registerVerified(place("+79161234561"), atMs = 0L)!!
        pending()
        assertEquals(1, lease.activeCount())

        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(otherRef, atMs = 1L))

        assertEquals("an unrelated tap must not drop the pending pin", 1, lease.activeCount())
        assertTrue(dispatcher.hasPending(atMs = 1L))
    }

    @Test
    fun `dialCachedPlace releases the pending lease`() = runTest {
        pending()
        assertEquals(1, lease.activeCount())

        assertEquals(PlaceDialOutcome.Started, dispatcher.dialCachedPlace(candidate().place, atMs = 1L))

        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `a phoneless createPending acquires nothing and keeps the previous lease`() {
        val record = pending(turnId = 1L)!!
        assertEquals(1, lease.activeCount())

        val refused = dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(
                candidate(place(null)),
                "Аптека Б",
                null,
                turnId = 2L,
                ref = null,
            ),
            atMs = 1L,
        )

        assertNull(refused)
        assertEquals(1, lease.activeCount())
        assertEquals(record, dispatcher.matchPending("Аптека Б", "Москва", turnId = 2L, atMs = 1L)?.pending)
    }

    @Test
    fun `createPending inside an automation origin acquires no lease but still records`() = runTest {
        val record = lease.asAutomationOrigin { pending(turnId = 1L) }!!

        assertEquals(0, lease.activeCount())
        assertEquals(record, dispatcher.matchPending("Аптека Б", "Москва", turnId = 2L, atMs = 1L)?.pending)
        dispatcher.clearPending()
        assertEquals(0, lease.activeCount())
    }

    // --- L2: queue-ref surface used by the card broker (isRefLive/dropQueuedRef/exempt clear) ---

    private fun pendingWithRef(ref: String) = dispatcher.createPending(
        PlaceCallDispatcher.PendingRequest(candidate(), "Аптека Б", null, turnId = 1L, ref = ref),
        atMs = 0L,
    )

    @Test
    fun `isRefLive is false after clearPending drops the pending ref`() {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        pendingWithRef(ref)
        assertTrue(dispatcher.isRefLive(ref, atMs = 1L))

        dispatcher.clearPending()

        assertFalse(dispatcher.isRefLive(ref, atMs = 1L))
    }

    @Test
    fun `isRefLive turns false exactly at the TTL`() {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!

        assertTrue(dispatcher.isRefLive(ref, atMs = 59_999L))
        assertFalse(dispatcher.isRefLive(ref, atMs = 60_000L))
    }

    @Test
    fun `isRefLive is false for a ref trimmed beyond the ref cap`() {
        val refs = (1..9).map { dispatcher.registerVerified(candidate().place, atMs = 0L)!! }

        assertFalse("the oldest ref is trimmed past MAX_REFS", dispatcher.isRefLive(refs.first(), atMs = 1L))
        assertTrue(dispatcher.isRefLive(refs.last(), atMs = 1L))
    }

    @Test
    fun `expiring the pending record releases its lease`() {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        pendingWithRef(ref)
        assertEquals(1, lease.activeCount())

        assertFalse(dispatcher.hasPending(atMs = 60_000L))

        assertEquals("prune releases the pending lease", 0, lease.activeCount())
        assertFalse(dispatcher.isRefLive(ref, atMs = 60_000L))
    }

    @Test
    fun `clearPendingExcept with an empty set is equivalent to clearing everything`() {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        pendingWithRef(ref)
        assertEquals(1, lease.activeCount())

        dispatcher.clearPendingExcept(emptySet())

        assertFalse(dispatcher.hasPending(atMs = 1L))
        assertEquals(0, lease.activeCount())
        assertFalse(dispatcher.isRefLive(ref, atMs = 1L))
    }

    @Test
    fun `dropQueuedRef removes only its own ref and pending record`() {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        pendingWithRef(ref)
        assertEquals(1, lease.activeCount())

        dispatcher.dropQueuedRef(ref, atMs = 1L)

        assertFalse(dispatcher.isRefLive(ref, atMs = 1L))
        assertFalse(dispatcher.hasPending(atMs = 1L))
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `dropQueuedRef on an unrelated ref keeps the pending record and lease`() {
        val ref = dispatcher.registerVerified(candidate().place, atMs = 0L)!!
        val otherRef = dispatcher.registerVerified(place("+79161234561"), atMs = 0L)!!
        pendingWithRef(ref)
        assertEquals(1, lease.activeCount())

        dispatcher.dropQueuedRef(otherRef, atMs = 1L)

        assertFalse(dispatcher.isRefLive(otherRef, atMs = 1L))
        assertTrue("the pending ref stays live", dispatcher.isRefLive(ref, atMs = 1L))
        assertTrue(dispatcher.hasPending(atMs = 1L))
        assertEquals(1, lease.activeCount())
    }

    @Test
    fun `normalizedPhoneOf trims and digit-canonicalizes only backend text`() {
        assertEquals("+79161234562", dispatcher.normalizedPhoneOf(place("  +7 (916) 123-45-62 ")))
        assertNull(dispatcher.normalizedPhoneOf(place("")))
        assertNull(dispatcher.normalizedPhoneOf(place(null)))
    }
}
