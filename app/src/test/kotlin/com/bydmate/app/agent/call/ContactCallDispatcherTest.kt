package com.bydmate.app.agent.call

import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.agent.contacts.ContactPhone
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
 * Two-step state machine of [ContactCallDispatcher]: opaque verified refs and the single
 * turn-stamped pending record are consume-once, expire at 60 s, and only ever dial the
 * backend-verified stored phone at the displayed 1-based row — never a model-supplied number.
 *
 * Tier T1 (a duplicate, wrong-number, or same-turn dial is the failure this unit prevents).
 */
class ContactCallDispatcherTest {

    private lateinit var starter: CountingStarter
    private lateinit var dispatcher: ContactCallDispatcher
    private lateinit var lease: SessionSurfaceLease
    private var leaseNowMs = 0L

    private class CountingStarter(var outcome: CallOutcome = CallOutcome.Started) : CallStarter {
        val calls = mutableListOf<String>()

        override suspend fun start(normalizedNumber: String): CallOutcome {
            calls += normalizedNumber
            return outcome
        }
    }

    private fun contact(vararg numbers: String, id: Long = 7L, name: String = "Маша"): Contact = Contact(
        id = id,
        name = name,
        phones = numbers.map { ContactPhone(it, ContactNormalizer.normalizeNumber(it), 2) },
    )

    @Before
    fun setup() {
        starter = CountingStarter()
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        dispatcher = ContactCallDispatcher(resolver)
        leaseNowMs = 0L
        lease = SessionSurfaceLease(ChoiceClock { leaseNowMs })
            .also { dispatcher.injectSurfaceLease(it) }
    }

    // --- verified refs (card per-number Call tap) ---

    @Test
    fun `registerVerified returns an opaque ref and no ref without a dialable phone`() {
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)

        assertNotNull(ref)
        assertFalse("ref must carry no phone text: $ref", ref!!.contains("79161234562"))
        assertNull(dispatcher.registerVerified(contact(), atMs = 0L))
        assertNull(dispatcher.registerVerified(contact("—"), atMs = 0L))
        assertNull(dispatcher.registerVerified(contact("   "), atMs = 0L))
        assertNull(dispatcher.registerVerified(contact("no digits"), atMs = 0L))
    }

    @Test
    fun `registerVerified mints distinct refs for the same contact`() {
        val c = contact("+79161234562")
        val first = dispatcher.registerVerified(c, atMs = 0L)
        val second = dispatcher.registerVerified(c, atMs = 0L)

        assertNotNull(first)
        assertNotNull(second)
        assertTrue("two registrations must mint distinct refs", first != second)
    }

    @Test
    fun `dialByRef dials the tapped 1-based row exactly once then expires`() = runTest {
        val ref = dispatcher.registerVerified(contact("+79161234561", "+79161234562"), atMs = 0L)!!

        assertEquals(ContactDialOutcome.Started, dispatcher.dialByRef(ref, 2, atMs = 1L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(ContactDialOutcome.Expired, dispatcher.dialByRef(ref, 2, atMs = 2L))
        assertEquals(1, starter.calls.size)
    }

    @Test
    fun `dialByRef keeps row alignment across an undialable row and a NoPhone tap burns the ref`() = runTest {
        // Row alignment: row 2 still dials across the undialable row 1 on a fresh ref.
        val freshRef = dispatcher.registerVerified(contact("—", "+79161234562"), atMs = 0L)!!
        assertEquals(ContactDialOutcome.Started, dispatcher.dialByRef(freshRef, 2, atMs = 1L))
        assertEquals(listOf("+79161234562"), starter.calls)

        // Asymmetry vs confirmPending (which keeps the pending on NoPhone): dialByRef removes
        // the ref before validating the row, so a NoPhone tap burns it — pin that as-is.
        val ref = dispatcher.registerVerified(contact("—", "+79161234562"), atMs = 0L)!!
        assertEquals(ContactDialOutcome.NoPhone, dispatcher.dialByRef(ref, 1, atMs = 1L))
        assertEquals(ContactDialOutcome.Expired, dispatcher.dialByRef(ref, 2, atMs = 2L))
        assertEquals(1, starter.calls.size)
    }

    @Test
    fun `dialByRef with an unknown ref or after the TTL dials nothing`() = runTest {
        assertEquals(ContactDialOutcome.Expired, dispatcher.dialByRef("contact-call-999", 1, atMs = 0L))
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        assertEquals(ContactDialOutcome.Expired, dispatcher.dialByRef(ref, 1, atMs = 60_000L))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `dialByRef maps starter outcomes honestly`() = runTest {
        starter.outcome = CallOutcome.NeedsUserTap("tel:x")
        val tapRef = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        assertEquals(ContactDialOutcome.NeedsUserTap, dispatcher.dialByRef(tapRef, 1, atMs = 1L))

        starter.outcome = CallOutcome.Failed(AndroidCallStarter.REASON_PERMISSION_DENIED)
        val deniedRef = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        assertEquals(ContactDialOutcome.PermissionDenied, dispatcher.dialByRef(deniedRef, 1, atMs = 1L))

        starter.outcome = CallOutcome.Failed("boom")
        val failedRef = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        assertEquals(ContactDialOutcome.Failed, dispatcher.dialByRef(failedRef, 1, atMs = 1L))
        assertEquals(3, starter.calls.size)
    }

    // --- pending record (spoken confirmation) ---

    @Suppress("LongParameterList") // test factory: one knob per pending-record dimension
    private fun pending(
        turnId: Long = 1L,
        atMs: Long = 0L,
        phones: List<String> = listOf("+79161234561", "+79161234562"),
        ref: String? = null,
        keys: Set<String> = setOf("маша"),
    ) = dispatcher.createPending(
        ContactCallDispatcher.PendingRequest(
            contactId = 7L,
            name = "Маша",
            normalizedPhones = phones.map { ContactNormalizer.normalizeNumber(it) },
            keys = keys,
            selectedIndex = null,
            turnId = turnId,
            ref = ref,
        ),
        atMs = atMs,
    )

    @Test
    fun `same-turn pending never dials but an earlier-turn pending can`() {
        val record = pending(turnId = 1L)!!

        val sameTurn = dispatcher.matchPending("Маша", "", turnId = 1L, atMs = 1L)
        assertNotNull(sameTurn)
        assertFalse(sameTurn!!.canDial)
        assertEquals(record, sameTurn.pending)

        val laterTurn = dispatcher.matchPending("маша", "", turnId = 2L, atMs = 1L)
        assertTrue(laterTurn!!.canDial)
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `pending matches by verified number and refuses mismatches`() {
        pending()

        assertNotNull(dispatcher.matchPending("", "+7 916 123-45-62", turnId = 2L, atMs = 1L))
        assertNull(dispatcher.matchPending("Иван", "", turnId = 2L, atMs = 1L))
        assertNull(dispatcher.matchPending("", "+70000000000", turnId = 2L, atMs = 1L))
        assertNull(dispatcher.matchPending("", "", turnId = 2L, atMs = 1L))
    }

    @Test
    fun `confirmPending dials the chosen row exactly once then reports already consumed`() = runTest {
        val record = pending()!!

        assertEquals(ContactDialOutcome.Started, dispatcher.confirmPending(record, 2, atMs = 1L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(ContactDialOutcome.AlreadyConsumed, dispatcher.confirmPending(record, 2, atMs = 2L))
        assertEquals(1, starter.calls.size)
        assertFalse(dispatcher.hasPending(atMs = 3L))
    }

    @Test
    fun `confirmPending with an undialable or out-of-range row refuses without consuming`() = runTest {
        val record = pending(phones = listOf("—", "+79161234562"))!!

        assertEquals(ContactDialOutcome.NoPhone, dispatcher.confirmPending(record, 1, atMs = 1L))
        assertEquals(ContactDialOutcome.NoPhone, dispatcher.confirmPending(record, 3, atMs = 1L))
        assertTrue(dispatcher.hasPending(atMs = 1L))
        assertEquals(ContactDialOutcome.Started, dispatcher.confirmPending(record, 2, atMs = 2L))
        assertEquals(listOf("+79161234562"), starter.calls)
    }

    @Test
    fun `confirmPending crossing the TTL after matching returns expired`() = runTest {
        val record = pending(atMs = 0L)!!
        assertNotNull(dispatcher.matchPending("Маша", "", turnId = 2L, atMs = 59_999L))

        assertEquals(ContactDialOutcome.Expired, dispatcher.confirmPending(record, 1, atMs = 60_000L))
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `expired pending no longer matches`() {
        pending(atMs = 0L)

        assertNull(dispatcher.matchPending("Маша", "", turnId = 2L, atMs = 60_000L))
        assertFalse(dispatcher.hasPending(atMs = 60_000L))
    }

    @Test
    fun `createPending refuses a contact without a dialable phone`() {
        assertNull(pending(phones = listOf("—", "  ")))
        assertNull(pending(phones = emptyList()))
        assertFalse(dispatcher.hasPending(atMs = 0L))
    }

    @Test
    fun `replacing the pending record invalidates the previous one and its ref`() = runTest {
        val oldRef = dispatcher.registerVerified(contact("+79161234561"), atMs = 0L)!!
        val old = pending(ref = oldRef, atMs = 0L)!!
        val current = pending(atMs = 1L, keys = setOf("иван"))!!

        assertEquals(ContactDialOutcome.AlreadyConsumed, dispatcher.confirmPending(old, 1, atMs = 2L))
        assertEquals(ContactDialOutcome.Expired, dispatcher.dialByRef(oldRef, 1, atMs = 2L))
        assertTrue(starter.calls.isEmpty())
        assertEquals(ContactDialOutcome.Started, dispatcher.confirmPending(current, 1, atMs = 3L))
        assertEquals(listOf("+79161234561"), starter.calls)
    }

    @Test
    fun `card tap consumes the pending record so a spoken confirm cannot redial`() = runTest {
        val ref = dispatcher.registerVerified(contact("+79161234561", "+79161234562"), atMs = 0L)!!
        val record = pending(ref = ref)!!

        assertEquals(ContactDialOutcome.Started, dispatcher.dialByRef(ref, 1, atMs = 1L))
        assertEquals(ContactDialOutcome.AlreadyConsumed, dispatcher.confirmPending(record, 1, atMs = 2L))
        assertEquals(1, starter.calls.size)
        assertFalse(dispatcher.hasPending(atMs = 2L))
    }

    // --- session-lease pin (U4): pending confirmation holds the lease until a terminal path ---

    @Test
    fun `createPending acquires the lease and confirmPending releases it`() = runTest {
        val record = pending()!!
        assertEquals(1, lease.activeCount())

        assertEquals(ContactDialOutcome.Started, dispatcher.confirmPending(record, 1, atMs = 1L))

        assertEquals(0, lease.activeCount())
        assertFalse(lease.isActive())
    }

    @Test
    fun `a NoPhone confirm keeps both the pending record and its lease`() = runTest {
        val record = pending(phones = listOf("—", "+79161234562"))!!
        assertEquals(1, lease.activeCount())

        assertEquals(ContactDialOutcome.NoPhone, dispatcher.confirmPending(record, 1, atMs = 1L))

        assertEquals("NoPhone must not consume the pending pin", 1, lease.activeCount())
        assertEquals(ContactDialOutcome.Started, dispatcher.confirmPending(record, 2, atMs = 2L))
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `clearPending releases the lease and clear is safe to repeat`() {
        pending()
        assertEquals(1, lease.activeCount())

        dispatcher.clearPending()
        assertEquals(0, lease.activeCount())
        dispatcher.clear()
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `replacing the pending record keeps one lease for the new record`() = runTest {
        val old = pending(atMs = 0L)!!
        val current = pending(atMs = 1L, keys = setOf("иван"))!!
        assertEquals(1, lease.activeCount())

        assertEquals(ContactDialOutcome.AlreadyConsumed, dispatcher.confirmPending(old, 1, atMs = 2L))
        assertEquals(1, lease.activeCount())

        assertEquals(ContactDialOutcome.Started, dispatcher.confirmPending(current, 1, atMs = 3L))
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
        val ref = dispatcher.registerVerified(contact("+79161234561"), atMs = 0L)!!
        pending(ref = ref)
        assertEquals(1, lease.activeCount())

        assertEquals(ContactDialOutcome.Started, dispatcher.dialByRef(ref, 1, atMs = 1L))

        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `dialByRef on an unrelated ref keeps the pending lease`() = runTest {
        val otherRef = dispatcher.registerVerified(contact("+79161234563"), atMs = 0L)!!
        pending()
        assertEquals(1, lease.activeCount())

        assertEquals(ContactDialOutcome.Started, dispatcher.dialByRef(otherRef, 1, atMs = 1L))

        assertEquals(1, lease.activeCount())
        assertTrue(dispatcher.hasPending(atMs = 1L))
    }

    @Test
    fun `a NoPhone dialByRef on the pending ref drops the record and its lease`() = runTest {
        val ref = dispatcher.registerVerified(contact("—", "+79161234562"), atMs = 0L)!!
        pending(ref = ref, phones = listOf("—", "+79161234562"))
        assertEquals(1, lease.activeCount())

        assertEquals(ContactDialOutcome.NoPhone, dispatcher.dialByRef(ref, 1, atMs = 1L))

        assertEquals(0, lease.activeCount())
        assertFalse(dispatcher.hasPending(atMs = 1L))
    }

    @Test
    fun `a phoneless createPending acquires nothing and keeps the previous lease`() {
        val record = pending()!!
        assertEquals(1, lease.activeCount())

        assertNull(pending(phones = listOf("—", "  "), atMs = 1L))

        assertEquals(1, lease.activeCount())
        assertEquals(record, dispatcher.matchPending("Маша", "", turnId = 2L, atMs = 1L)?.pending)
    }

    @Test
    fun `createPending inside an automation origin acquires no lease but still records`() = runTest {
        val record = lease.asAutomationOrigin { pending() }!!

        assertEquals(0, lease.activeCount())
        assertEquals(record, dispatcher.matchPending("Маша", "", turnId = 2L, atMs = 1L)?.pending)
        dispatcher.clearPending()
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `clearPending drops the record and its card ref`() = runTest {
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        pending(ref = ref)

        dispatcher.clearPending()

        assertFalse(dispatcher.hasPending(atMs = 1L))
        assertEquals(ContactDialOutcome.Expired, dispatcher.dialByRef(ref, 1, atMs = 1L))
        assertTrue(starter.calls.isEmpty())
    }

    // Regression: card replacement passes the incoming card's own CallContact ref as the
    // exemption — the pending record created for that very card (before publish) must survive
    // replacement with its lease and ref intact.
    @Test
    fun `clearPending with the pending ref exempted keeps record lease and ref`() = runTest {
        val ref = dispatcher.registerVerified(contact("+79161234561", "+79161234562"), atMs = 0L)!!
        pending(ref = ref)
        assertEquals(1, lease.activeCount())

        dispatcher.clearPending(exceptRef = ref)

        assertTrue(dispatcher.hasPending(atMs = 1L))
        assertEquals(1, lease.activeCount())
        assertEquals(ContactDialOutcome.Started, dispatcher.dialByRef(ref, 2, atMs = 1L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `clearPending with an unrelated exempt ref still clears record lease and ref`() = runTest {
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        pending(ref = ref)
        assertEquals(1, lease.activeCount())

        dispatcher.clearPending(exceptRef = "contact-call-999")

        assertFalse(dispatcher.hasPending(atMs = 1L))
        assertEquals(0, lease.activeCount())
        assertEquals(ContactDialOutcome.Expired, dispatcher.dialByRef(ref, 1, atMs = 1L))
        assertTrue(starter.calls.isEmpty())
    }

    // Regression: createPending with a dead/missing ref returns null and must not disturb the
    // previous pending record or its lease (the flow maps null to `expired`).
    @Test
    fun `createPending with a dead ref refuses without touching the live pending record`() = runTest {
        val ref = dispatcher.registerVerified(contact("+79161234561", "+79161234562"), atMs = 0L)!!
        val record = pending(ref = ref)!!
        assertEquals(1, lease.activeCount())

        val refused = pending(ref = "contact-call-999", atMs = 1L)

        assertNull(refused)
        assertEquals("the live lease is untouched by the refused create", 1, lease.activeCount())
        assertEquals(record, dispatcher.matchPending("Маша", "", turnId = 2L, atMs = 2L)?.pending)
        assertEquals(ContactDialOutcome.Started, dispatcher.confirmPending(record, 1, atMs = 3L))
        assertEquals(listOf("+79161234561"), starter.calls)
    }

    @Test
    fun `createPending with a dead ref and no live record stores nothing and takes no lease`() {
        val refused = pending(ref = "contact-call-999")

        assertNull(refused)
        assertFalse(dispatcher.hasPending(atMs = 0L))
        assertEquals(0, lease.activeCount())
    }

    // --- L2: queue-ref surface used by the card broker (isRefLive/dropQueuedRef/exempt clear) ---

    @Test
    fun `isRefLive is false after clearPending drops the pending ref`() {
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        pending(ref = ref)
        assertTrue(dispatcher.isRefLive(ref, atMs = 1L))

        dispatcher.clearPending()

        assertFalse(dispatcher.isRefLive(ref, atMs = 1L))
    }

    @Test
    fun `isRefLive turns false exactly at the TTL`() {
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!

        assertTrue(dispatcher.isRefLive(ref, atMs = 59_999L))
        assertFalse(dispatcher.isRefLive(ref, atMs = 60_000L))
    }

    @Test
    fun `isRefLive is false for a ref trimmed beyond the ref cap`() {
        val refs = (1..9).map { dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!! }

        assertFalse("the oldest ref is trimmed past MAX_REFS", dispatcher.isRefLive(refs.first(), atMs = 1L))
        assertTrue(dispatcher.isRefLive(refs.last(), atMs = 1L))
    }

    @Test
    fun `expiring the pending record releases its lease`() {
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        pending(ref = ref)
        assertEquals(1, lease.activeCount())

        assertFalse(dispatcher.hasPending(atMs = 60_000L))

        assertEquals("prune releases the pending lease", 0, lease.activeCount())
        assertFalse(dispatcher.isRefLive(ref, atMs = 60_000L))
    }

    @Test
    fun `clearPendingExcept with an empty set is equivalent to clearing everything`() {
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        pending(ref = ref)
        assertEquals(1, lease.activeCount())

        dispatcher.clearPendingExcept(emptySet())

        assertFalse(dispatcher.hasPending(atMs = 1L))
        assertEquals(0, lease.activeCount())
        assertFalse(dispatcher.isRefLive(ref, atMs = 1L))
    }

    @Test
    fun `dropQueuedRef removes only its own ref and pending record`() {
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        pending(ref = ref)
        assertEquals(1, lease.activeCount())

        dispatcher.dropQueuedRef(ref, atMs = 1L)

        assertFalse(dispatcher.isRefLive(ref, atMs = 1L))
        assertFalse(dispatcher.hasPending(atMs = 1L))
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `dropQueuedRef on an unrelated ref keeps the pending record and lease`() {
        val ref = dispatcher.registerVerified(contact("+79161234562"), atMs = 0L)!!
        val otherRef = dispatcher.registerVerified(contact("+79161234561"), atMs = 0L)!!
        pending(ref = ref)
        assertEquals(1, lease.activeCount())

        dispatcher.dropQueuedRef(otherRef, atMs = 1L)

        assertFalse(dispatcher.isRefLive(otherRef, atMs = 1L))
        assertTrue("the pending ref stays live", dispatcher.isRefLive(ref, atMs = 1L))
        assertTrue(dispatcher.hasPending(atMs = 1L))
        assertEquals(1, lease.activeCount())
    }
}
