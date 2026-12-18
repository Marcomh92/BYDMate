package com.bydmate.app.agent.call

import android.util.Log
import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.agent.place.PlaceCandidate
import com.bydmate.app.agent.place.PlaceCandidateStore
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.agent.place.cityMatchesForAnswer
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** Digit-canonical dialable backend phone for [place], or null when absent/undialable. */
internal fun dialablePlacePhone(place: PlaceDetails): String? =
    place.phone
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { ContactNormalizer.normalizeNumber(it) }
        ?.takeIf { it.isNotEmpty() }

/**
 * What one place-call dial attempt actually did, in the call starter's honest vocabulary.
 *
 * [NoPhone] means the cached place carries no backend-dialable number, [Expired] and
 * [AlreadyConsumed] mean the one-shot confirmation was already used or timed out — never a
 * duplicate dial.
 */
sealed interface PlaceDialOutcome {
    data object Started : PlaceDialOutcome
    data object NeedsUserTap : PlaceDialOutcome
    data object PermissionDenied : PlaceDialOutcome
    data object Failed : PlaceDialOutcome
    data object NoPhone : PlaceDialOutcome
    data object Expired : PlaceDialOutcome
    data object AlreadyConsumed : PlaceDialOutcome
}

/**
 * Two-step place calling state: backend-verified phone references for card Call buttons and the
 * turn-stamped pending call record for later-turn confirmations.
 *
 * A place lookup or card emission never dials. A dial happens only through:
 * 1. [dialByRef] from a user gesture on the Place card's Call button (`CardActionExecutor`), or
 * 2. [confirmPending] for a pending record created in a strictly earlier turn
 *    (`createdTurnId < currentTurnId`, checked by the caller via [matchPending]).
 *
 * Phone values are backend-verified cached data. Callers never pass a model-supplied number, and
 * references are opaque sequence ids containing no place or phone text. Both records expire with
 * the 60 s choice TTL and are consumed exactly once; expiry/replacement clears them. Automation
 * turns never reach the dialler because `call_place` is hidden there and the card gate suppresses
 * card emission. Logs carry no number or place text.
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
class PlaceCallDispatcher @Inject constructor(
    private val starters: CallStarterResolver,
    private val store: PlaceCandidateStore,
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
    private var pending: PendingPlaceCall? = null

    private class VerifiedRef(
        val placeKey: String,
        val normalizedPhone: String,
        val createdAtMs: Long,
    )

    /** Everything needed to stamp one pending confirmation for a resolved candidate. */
    internal data class PendingRequest(
        val candidate: PlaceCandidate,
        val query: String,
        val city: String?,
        val turnId: Long,
        val ref: String?,
    )

    /** A one-shot confirmation request bound to the selected backend place. */
    internal data class PendingPlaceCall(
        val candidate: PlaceCandidate,
        val normalizedPhone: String,
        val keys: Set<String>,
        val city: String?,
        val ref: String?,
        val createdTurnId: Long,
        val createdAtMs: Long,
    )

    /** A pending record matched to a query, with whether its turn is strictly earlier. */
    internal data class PendingMatch(
        val pending: PendingPlaceCall,
        val canDial: Boolean,
    )

    /**
     * Registers a verified Place card Call target and returns its opaque ref, or null when the
     * place has no backend-dialable phone (the card then has no Call action at all).
     */
    internal fun registerVerified(place: PlaceDetails, atMs: Long = nowMs()): String? {
        val phone = normalizedPhoneOf(place) ?: return null
        synchronized(this) {
            pruneLocked(atMs)
            val ref = "place-call-${refSequence.incrementAndGet()}"
            refs[ref] = VerifiedRef(placeKeyOf(place), phone, atMs)
            trimRefsLocked()
            return ref
        }
    }

    /** The digit-canonical backend phone for [place], or null when absent/undialable. */
    internal fun normalizedPhoneOf(place: PlaceDetails): String? = dialablePlacePhone(place)

    /**
     * Creates the single pending confirmation record for [request]'s candidate with its earlier
     * card ref. Replaces any previous pending record (invalidation on replacement). Returns null
     * when the place has no verified phone, or when a supplied `ref` is no longer live in the
     * dispatcher's ref set (dead/missing ref); in either case nothing is stored and no lease is
     * taken.
     */
    internal fun createPending(
        request: PendingRequest,
        atMs: Long = nowMs(),
    ): PendingPlaceCall? {
        val candidate = request.candidate
        val phone = normalizedPhoneOf(candidate.place) ?: return null
        val keys = keysOf(candidate, request.query)
        val record = PendingPlaceCall(
            candidate = candidate,
            normalizedPhone = phone,
            keys = keys,
            city = request.city?.trim()?.takeIf { it.isNotEmpty() },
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
     * Finds the live pending confirmation whose keys/city match [query] or [selection], or null
     * after clearing an expired one. [PendingMatch.canDial] is true only when the pending record
     * was created in a strictly earlier turn; a same-turn call never dials. A pending record with
     * no known city accepts an answer that names one.
     */
    internal fun matchPending(
        query: String,
        city: String?,
        turnId: Long,
        atMs: Long = nowMs(),
        selection: String? = null,
    ): PendingMatch? {
        val candidates = listOfNotNull(
            normalize(query).takeIf { it.isNotEmpty() },
            selection?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalize)?.takeIf { it.isNotEmpty() },
        )
        if (candidates.isEmpty()) return null
        synchronized(this) {
            pruneLocked(atMs)
            val active = pending ?: return null
            if (candidates.none { matchesPendingKeys(it, active.keys) }) return null
            if (!cityMatchesForAnswer(active.city, city?.trim()?.takeIf { it.isNotEmpty() })) return null
            return PendingMatch(active, canDial = active.createdTurnId < turnId)
        }
    }

    private fun matchesPendingKeys(normalized: String, keys: Set<String>): Boolean {
        if (normalized in keys) return true
        // Only a shorter query abbreviation of a pending key may match: a longer new query that
        // merely starts with the earlier query names a different place (for example "pizza" vs
        // "Pizza Hut") and must never consume the pending confirmation.
        if (normalized.length >= MIN_PREFIX_MATCH && keys.any { it.startsWith(normalized) }) {
            return true
        }
        val tokens = normalized.split(' ').filter { it.isNotEmpty() && it !in STOPWORDS }
        if (tokens.isEmpty()) return false
        // Every non-stopword query token must match a token of one pending key, so a
        // single-letter qualifier (for example "А" vs "Б") still tells two places apart.
        return keys.any { key ->
            val keyTokens = key.split(' ')
            tokens.all { token -> keyTokens.any { keyToken -> tokenMatches(token, keyToken) } }
        }
    }

    private fun tokenMatches(queryToken: String, keyToken: String): Boolean {
        if (queryToken == keyToken) return true
        if (queryToken.length < MIN_PREFIX_MATCH || keyToken.length < MIN_PREFIX_MATCH) return false
        return keyToken.startsWith(queryToken)
    }

    /**
     * Consumes [expected] exactly once and dials its verified backend phone. Returns
     * [PlaceDialOutcome.Expired] when the record crossed the TTL after matching, and
     * [PlaceDialOutcome.AlreadyConsumed] when a concurrent/duplicate call already consumed it.
     */
    internal suspend fun confirmPending(
        expected: PendingPlaceCall,
        atMs: Long = nowMs(),
    ): PlaceDialOutcome {
        val phone = synchronized(this) {
            pruneLocked(atMs)
            if (atMs - expected.createdAtMs >= TTL_MS) return PlaceDialOutcome.Expired
            val active = pending ?: return PlaceDialOutcome.AlreadyConsumed
            if (active !== expected) return PlaceDialOutcome.AlreadyConsumed
            pending = null
            active.ref?.let { refs.remove(it) }
            releaseLeaseLocked()
            store.clearPresented()
            active.normalizedPhone
        }
        return dial(phone)
    }

    /**
     * Consumes the opaque card ref exactly once and dials its verified backend phone. A tap after
     * expiry or a duplicate tap returns [PlaceDialOutcome.Expired]; no number crosses the UI.
     */
    internal suspend fun dialByRef(ref: String, atMs: Long = nowMs()): PlaceDialOutcome {
        val phone = synchronized(this) {
            pruneLocked(atMs)
            val verified = refs.remove(ref) ?: return PlaceDialOutcome.Expired
            if (pending?.ref == ref) {
                pending = null
                releaseLeaseLocked()
            }
            store.clearPresented()
            verified.normalizedPhone
        }
        return dial(phone)
    }

    /**
     * Dials an already-cached verified place directly (lookup/place_details then later-turn
     * `call_place`). The presented record is cleared so a duplicate request cannot redial it.
     */
    internal suspend fun dialCachedPlace(place: PlaceDetails, atMs: Long = nowMs()): PlaceDialOutcome {
        val phone = normalizedPhoneOf(place) ?: return PlaceDialOutcome.NoPhone
        synchronized(this) {
            pruneLocked(atMs)
            pending?.ref?.let { refs.remove(it) }
            pending = null
            releaseLeaseLocked()
            refs.values.removeAll { it.placeKey == placeKeyOf(place) }
            store.clearPresented()
        }
        return dial(phone)
    }

    /**
     * Drops the pending confirmation record, its card ref and its lease (a new or unrelated call
     * query, card replacement or a non-Call card action); other live refs expire naturally. Card
     * close and auto-hide do not call this, so the pending confirmation survives the card's 15 s
     * TTL until this dispatcher's 60 s TTL or consumption; a Call tap leaves its ref for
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

    private suspend fun dial(normalizedPhone: String): PlaceDialOutcome {
        return when (val outcome = starters.resolve().start(normalizedPhone)) {
            CallOutcome.Started -> {
                Log.i(TAG, "place call placed")
                PlaceDialOutcome.Started
            }
            is CallOutcome.NeedsUserTap -> {
                Log.i(TAG, "place dial screen opened, needs tap")
                PlaceDialOutcome.NeedsUserTap
            }
            is CallOutcome.Failed -> {
                Log.w(TAG, "place call failed")
                if (outcome.reason == AndroidCallStarter.REASON_PERMISSION_DENIED) {
                    PlaceDialOutcome.PermissionDenied
                } else {
                    PlaceDialOutcome.Failed
                }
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

    private fun keysOf(candidate: PlaceCandidate, query: String): Set<String> = buildSet {
        add(normalize(query))
        add(normalize(candidate.label))
        add(normalize(candidate.place.name))
        candidate.place.address?.takeIf { it.isNotBlank() }?.let { address ->
            add(normalize("${candidate.place.name}, $address"))
        }
        remove("")
    }

    private fun placeKeyOf(place: PlaceDetails): String =
        if (place.id.isNotBlank()) place.id else "${place.name}|${place.address.orEmpty()}"

    private fun normalize(value: String): String =
        value.trim()
            .lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(PUNCTUATION, " ")
            .replace(WHITESPACE, " ")
            .trim()

    private companion object {
        const val TAG = "PlaceCall"
        const val TTL_MS = 60_000L
        const val MAX_REFS = 8
        const val PENDING_SURFACE_ID = "place-call-pending"
        const val MIN_PREFIX_MATCH = 4
        val WHITESPACE = Regex("\\s+")
        val PUNCTUATION = Regex("[«»\"'`.,!?;:()\\[\\]—–-]")
        val STOPWORDS = setOf(
            "on", "at", "in", "of", "the", "one", "near", "by", "and", "to",
            "street", "st", "place", "address", "city",
            "на", "в", "и", "ул", "улица", "д", "дом", "рядом", "возле",
        )
    }
}
