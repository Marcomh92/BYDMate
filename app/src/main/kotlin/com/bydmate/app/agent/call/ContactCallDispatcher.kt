package com.bydmate.app.agent.call

import android.util.Log
import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactNormalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What one contact-call dial attempt actually did, in the call starter's honest vocabulary.
 *
 * [NoPhone] means the contact or the chosen index has no dialable number, [Expired] and
 * [AlreadyConsumed] mean the one-shot confirmation was already used or timed out — never a
 * duplicate dial.
 */
sealed interface ContactDialOutcome {
    data object Started : ContactDialOutcome
    data object NeedsUserTap : ContactDialOutcome
    data object PermissionDenied : ContactDialOutcome
    data object Failed : ContactDialOutcome
    data object NoPhone : ContactDialOutcome
    data object Expired : ContactDialOutcome
    data object AlreadyConsumed : ContactDialOutcome
}

/**
 * Two-step contact calling state: backend-verified phone references behind Contact card Call
 * buttons and the turn-stamped pending call record for later-turn confirmations.
 *
 * Resolving a contact, showing its card or building a choice list never dials. A dial happens
 * only through:
 * 1. [dialByRef] from a user gesture on a phone row's Call button (`CardActionExecutor`), or
 * 2. [confirmPending] for a pending record created in a strictly earlier turn
 *    (`createdTurnId < currentTurnId`, checked by the caller via [matchPending]).
 *
 * The phone list is the complete `_ID`-ascending list from `ContactsProvider.details()`, so the
 * 1-based index a caller passes is the same order the Contact card shows. References are opaque
 * sequence ids containing no contact or phone text; both records expire with the 60 s choice TTL
 * and are consumed exactly once, and expiry/replacement clears them. Automation turns never reach
 * the dialler because `call_contact` is hidden there and the card gate suppresses card emission.
 * Logs carry no name or number.
 *
 * The live pending confirmation awaits the driver's answer, so it holds a [SessionSurfaceLease]
 * (bounded by the same TTL) until it is consumed, cleared, expired or replaced; a card shown for
 * it holds its own lease only while visible (card close or auto-hide does not cancel the pending
 * confirmation). The pending TTL uses the dispatcher's wall-clock [nowMs]
 * seam (callers pass the same wall-clock instants into the dispatcher), while the lease expires
 * on the coordinator's monotonic clock; a manual wall-clock step during the bounded 60 s window
 * can shorten or lengthen the lease relative to the record, never resurrect a consumed record.
 */
@Suppress("TooManyFunctions") // state transitions for refs and the single pending call
@Singleton
class ContactCallDispatcher @Inject constructor(
    private val starters: CallStarterResolver,
) {
    /** Test seam for record timestamps. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    // Method injection: keeps manual constructions in unit tests working; null until Hilt injects
    // it, where pending confirmations still work but pin no session in tests without a coordinator.
    private var surfaceLease: SessionSurfaceLease? = null
    private var leaseToken: SessionSurfaceLease.Token? = null

    /** Called by Hilt after construction; call manually in unit tests of the pending-surface pin. */
    @Inject
    internal fun injectSurfaceLease(lease: SessionSurfaceLease) {
        surfaceLease = lease
    }

    private val refSequence = AtomicLong(0)
    private val refs = LinkedHashMap<String, VerifiedRef>()
    private var pending: PendingContactCall? = null

    private class VerifiedRef(
        val normalizedPhones: List<String>,
        val createdAtMs: Long,
    )

    /** Everything needed to stamp one pending confirmation for a resolved contact. */
    internal data class PendingRequest(
        val contactId: Long,
        val name: String,
        val normalizedPhones: List<String>,
        val keys: Set<String>,
        val selectedIndex: Int?,
        val turnId: Long,
        val ref: String?,
    )

    /**
     * A one-shot confirmation request bound to the selected contact. [normalizedPhones] stays
     * aligned with the displayed phone list; [selectedIndex] is the 0-based number chosen in
     * the first step, or null when the user still has to pick one among several.
     */
    internal data class PendingContactCall(
        val contactId: Long,
        val name: String,
        val normalizedPhones: List<String>,
        val keys: Set<String>,
        val selectedIndex: Int?,
        val ref: String?,
        val createdTurnId: Long,
        val createdAtMs: Long,
    )

    /** A pending record matched to a query, with whether its turn is strictly earlier. */
    internal data class PendingMatch(
        val pending: PendingContactCall,
        val canDial: Boolean,
    )

    /**
     * Registers a verified Contact card Call target and returns its opaque ref, or null when the
     * contact has no dialable stored phone (empty list, or every stored row normalizes to empty —
     * the card then carries no Call buttons). The normalized phone list is kept positionally
     * aligned with the card's displayed phones so the card's 1-based index selects the same row.
     */
    internal fun registerVerified(contact: Contact, atMs: Long = nowMs()): String? {
        val phones = contact.phones.map { it.normalized }
        if (phones.none { it.isNotEmpty() }) return null
        synchronized(this) {
            pruneLocked(atMs)
            val ref = "contact-call-${refSequence.incrementAndGet()}"
            refs[ref] = VerifiedRef(phones, atMs)
            trimRefsLocked()
            return ref
        }
    }

    /**
     * Creates the single pending confirmation record for [request], replacing any previous one
     * (invalidation on replacement). Returns null when the contact has no dialable stored phone,
     * or when a supplied `ref` is no longer live in the dispatcher's ref set (dead/missing ref);
     * in either case nothing is stored and no lease is taken, so no Call buttons exist.
     */
    internal fun createPending(
        request: PendingRequest,
        atMs: Long = nowMs(),
    ): PendingContactCall? {
        if (request.normalizedPhones.none { it.isNotEmpty() }) return null
        val record = PendingContactCall(
            contactId = request.contactId,
            name = request.name,
            normalizedPhones = request.normalizedPhones,
            keys = request.keys,
            selectedIndex = request.selectedIndex,
            ref = request.ref,
            createdTurnId = request.turnId,
            createdAtMs = atMs,
        )
        synchronized(this) {
            pruneLocked(atMs)
            if (request.ref != null && request.ref !in refs) return null
            val old = pending
            pending = record
            if (old?.ref != null && old.ref != request.ref) refs.remove(old.ref)
            releaseLeaseLocked()
            leaseToken = surfaceLease?.acquire(PENDING_SURFACE_ID, ttlMs = TTL_MS)
        }
        return record
    }

    /**
     * Finds the live pending confirmation matching [query] by a stored key or [numberArg] by a
     * verified stored phone, or null after clearing an expired one. [PendingMatch.canDial] is true
     * only when the pending record was created in a strictly earlier turn; a same-turn call never
     * dials.
     */
    internal fun matchPending(
        query: String,
        numberArg: String,
        turnId: Long,
        atMs: Long = nowMs(),
    ): PendingMatch? {
        val normalized = normalize(query)
        val wanted = numberArg.trim().takeIf { it.isNotEmpty() }
            ?.let { ContactNormalizer.normalizeNumber(it) }
            .orEmpty()
        if (normalized.isEmpty() && wanted.isEmpty()) return null
        synchronized(this) {
            pruneLocked(atMs)
            val active = pending ?: return null
            val matchesQuery = normalized.isNotEmpty() && normalized in active.keys
            val matchesNumber = wanted.isNotEmpty() && active.normalizedPhones.any { it == wanted }
            if (!matchesQuery && !matchesNumber) return null
            return PendingMatch(active, canDial = active.createdTurnId < turnId)
        }
    }

    /**
     * Consumes [expected] exactly once and dials its verified phone at 1-based [phoneIndex].
     * Returns [ContactDialOutcome.Expired] when the record crossed the TTL after matching,
     * [ContactDialOutcome.AlreadyConsumed] when a concurrent/duplicate call already consumed it,
     * and [ContactDialOutcome.NoPhone] (without consuming) when [phoneIndex] names no dialable row.
     */
    internal suspend fun confirmPending(
        expected: PendingContactCall,
        phoneIndex: Int,
        atMs: Long = nowMs(),
    ): ContactDialOutcome {
        val phone = synchronized(this) {
            pruneLocked(atMs)
            if (atMs - expected.createdAtMs >= TTL_MS) return ContactDialOutcome.Expired
            val active = pending ?: return ContactDialOutcome.AlreadyConsumed
            if (active !== expected) return ContactDialOutcome.AlreadyConsumed
            val chosen = active.normalizedPhones.getOrNull(phoneIndex - 1)
            if (chosen.isNullOrEmpty()) return ContactDialOutcome.NoPhone
            pending = null
            active.ref?.let { refs.remove(it) }
            releaseLeaseLocked()
            chosen
        }
        return dial(phone)
    }

    /**
     * Consumes the opaque card ref exactly once and dials its verified phone at 1-based
     * [phoneIndex]. A tap after expiry or a duplicate tap returns [ContactDialOutcome.Expired];
     * no number crosses the UI.
     */
    internal suspend fun dialByRef(
        ref: String,
        phoneIndex: Int,
        atMs: Long = nowMs(),
    ): ContactDialOutcome {
        val phone = synchronized(this) {
            pruneLocked(atMs)
            val verified = refs.remove(ref) ?: return ContactDialOutcome.Expired
            if (pending?.ref == ref) {
                pending = null
                releaseLeaseLocked()
            }
            val chosen = verified.normalizedPhones.getOrNull(phoneIndex - 1)
            if (chosen.isNullOrEmpty()) return ContactDialOutcome.NoPhone
            chosen
        }
        return dial(phone)
    }

    /**
     * Drops the pending confirmation record, its card ref and its lease (a new or unrelated call
     * query, card replacement or a non-Call card action); other live refs expire naturally. Card
     * close and auto-hide do not call this, so the pending confirmation survives the card's 15 s
     * TTL until this dispatcher's 60 s TTL or consumption; a CallContact tap leaves its ref for
     * [dialByRef]. [exceptRef] exempts the pending record whose card ref matches the incoming
     * card so a replacement card never clears pending state created just before its own publish.
     */
    internal fun clearPending(exceptRef: String? = null) {
        clearPendingExcept(setOfNotNull(exceptRef))
    }

    /**
     * Drops the pending confirmation unless its ref is in [exceptRefs]. Used when a card
     * replacement/action keeps another card's queued pending call alive.
     */
    internal fun clearPendingExcept(exceptRefs: Set<String>) {
        synchronized(this) {
            val old = pending ?: return
            if (old.ref != null && old.ref in exceptRefs) return
            pending = null
            releaseLeaseLocked()
            old.ref?.let { refs.remove(it) }
        }
    }

    /** True while [ref] is still a registered verified card ref (prunes expired records first). */
    internal fun isRefLive(ref: String, atMs: Long = nowMs()): Boolean = synchronized(this) {
        pruneLocked(atMs)
        ref in refs
    }

    /**
     * Drops one queued card's dead ref before it is shown. Clears the pending record only when
     * it belongs to that same ref, so a newer pending confirmation is never cleared.
     */
    internal fun dropQueuedRef(ref: String, atMs: Long = nowMs()) {
        synchronized(this) {
            pruneLocked(atMs)
            refs.remove(ref)
            if (pending?.ref == ref) {
                pending = null
                releaseLeaseLocked()
            }
        }
    }

    /** Clears all pending/ref state; test seam. */
    internal fun clear() {
        synchronized(this) {
            pending = null
            releaseLeaseLocked()
            refs.clear()
        }
    }

    /** True when a live pending record exists (test/diagnostic surface). */
    internal fun hasPending(atMs: Long = nowMs()): Boolean = synchronized(this) {
        pruneLocked(atMs)
        pending != null
    }

    private suspend fun dial(normalizedPhone: String): ContactDialOutcome =
        when (val outcome = starters.resolve().start(normalizedPhone)) {
            CallOutcome.Started -> {
                Log.i(TAG, "contact call placed")
                ContactDialOutcome.Started
            }
            is CallOutcome.NeedsUserTap -> {
                Log.i(TAG, "contact dial screen opened, needs tap")
                ContactDialOutcome.NeedsUserTap
            }
            is CallOutcome.Failed -> {
                Log.w(TAG, "contact call failed")
                if (outcome.reason == AndroidCallStarter.REASON_PERMISSION_DENIED) {
                    ContactDialOutcome.PermissionDenied
                } else {
                    ContactDialOutcome.Failed
                }
            }
        }

    private fun pruneLocked(nowMs: Long) {
        pending?.let { active ->
            if (nowMs - active.createdAtMs >= TTL_MS) {
                pending = null
                releaseLeaseLocked()
                active.ref?.let { refs.remove(it) }
            }
        }
        refs.values.removeAll { nowMs - it.createdAtMs >= TTL_MS }
    }

    /** Releases the pending confirmation's session lease; caller holds this dispatcher's lock. */
    private fun releaseLeaseLocked() {
        leaseToken?.release()
        leaseToken = null
    }

    private fun trimRefsLocked() {
        while (refs.size > MAX_REFS) {
            val oldest = refs.keys.firstOrNull() ?: break
            refs.remove(oldest)
        }
    }

    private fun normalize(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace('ё', 'е').replace(WHITESPACE, " ")

    private companion object {
        const val TAG = "ContactCall"
        const val TTL_MS = 60_000L
        const val MAX_REFS = 8
        const val PENDING_SURFACE_ID = "contact-call-pending"
        val WHITESPACE = Regex("\\s+")
    }
}
