package com.bydmate.app.agent.contacts

import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * On-device phone-book access for the assistant: the pick-list [search] and the rich per-contact
 * [details] used to show a Contact card and call a specific number.
 *
 * Implementations never throw for a denied permission or a provider failure: they return
 * [Result.failure] with a stable reason ([ContactsAccessDenied], a `SecurityException`, for a
 * missing `READ_CONTACTS`), and the tool contributor turns that into an honest `ok=false` result.
 */
interface ContactsProvider {

    /**
     * Finds phone-book entries whose name or number resembles [query].
     *
     * At most [limit] contacts come back, best match first, each carrying the mobile-first,
     * three-number view and the formatted postal address(es) only when addresses were requested.
     * The [Contact.phones] order of a search result is for pick lists only and is NOT the spoken
     * phone index authority: resolve and validate a phone index against [details].
     *
     * @param query a name fragment or a digit fragment of a phone number; blank matches nothing.
     * @param limit upper bound on returned contacts, best match first.
     * @param includeAddresses true when the caller needs postal addresses (address lookup costs one
     *   extra provider query per returned contact, so callers that never read the address leave it
     *   off). Also populates [Contact.addresses] alongside [Contact.address].
     */
    suspend fun search(query: String, limit: Int = 8, includeAddresses: Boolean = false): Result<List<Contact>>

    /**
     * Deadline-aware variant of [search] for layered providers.
     *
     * [deadlineMs] is an absolute epoch-millisecond instant; [Long.MAX_VALUE] means no deadline.
     * A layered provider returns [ContactsSearchResult.Loading] when the deadline passes while a
     * slow layer (the Bluetooth phonebook) is still fetching and no other layer matched; the
     * fetch itself keeps running so a later search can hit its cache (D1.2, D1.4).
     *
     * The default derives the result from [search] for single-layer providers.
     */
    suspend fun searchWithDeadline(
        query: String,
        limit: Int = 8,
        includeAddresses: Boolean = false,
        deadlineMs: Long = Long.MAX_VALUE,
    ): ContactsSearchResult = search(query, limit, includeAddresses).fold(
        onSuccess = { ContactsSearchResult.Matches(it) },
        onFailure = { ContactsSearchResult.Failure(it) },
    )

    /**
     * Loads the complete phone-book entry for [contactId].
     *
     * [Contact.phones] carries every stored number in deterministic row id (`_ID` ascending) order
     * (no three-number cap, duplicate digit forms collapsed), each with the provider's type and
     * custom label; this list — and only this list — defines the 1-based spoken phone index
     * ("second number") for the contact. [Contact.addresses] lists every formatted postal address
     * in row id order (with [Contact.address] equal to the first), [Contact.emails] every email
     * address, [Contact.note] the first stored note, and [Contact.photoUri] the contact photo URI
     * when available (thumbnail URI as fallback). Sections without data stay empty/null; an id with
     * no contacts row resolves to `null`.
     *
     * Never throws for a denied permission or a provider failure: returns [Result.failure] with a
     * stable reason (`ContactsAccessDenied` for a missing `READ_CONTACTS`).
     */
    suspend fun details(contactId: Long): Result<Contact?>
}

/** Outcome of a deadline-aware [ContactsProvider.searchWithDeadline] (D1.2, D1.4). */
sealed interface ContactsSearchResult {
    /** The ranked matches; an empty list means every consulted layer answered and nothing matched. */
    data class Matches(val contacts: List<Contact>) : ContactsSearchResult

    /**
     * The deadline passed while the phonebook layer was still loading in the background and no
     * other layer matched; the fetch continues, so a later search can hit its cache.
     */
    data object Loading : ContactsSearchResult

    /** No layer could answer; [error] carries the failure the search failed on. */
    data class Failure(val error: Throwable) : ContactsSearchResult
}

/**
 * No phone delivered a phonebook (none could be asked, or the asked one failed), so a name that
 * matched nothing may still be in it.
 */
class PhonebookUnavailable : IOException("phone phonebook unavailable")

/** Outcome of one layered phonebook fetch (`VendorContactsSource`, `PbapContactsSource`). */
sealed interface ContactsLayerOutcome {
    /** The layer answered with its contacts; an empty list is a real empty phonebook. */
    data class Loaded(val contacts: List<Contact>) : ContactsLayerOutcome

    /** The caller's deadline passed before the layer answered; the fetch keeps running. */
    data object Loading : ContactsLayerOutcome

    /** The fetch failed or was cancelled by a cache clear or ACL change; [error] is the cause. */
    data class Failed(val error: Throwable) : ContactsLayerOutcome
}

/**
 * One app-scoped job shared by every caller of a layered phonebook fetch (D1.3, PAT-002).
 *
 * The job runs in [scope], never in a caller's coroutine: a caller that times out or is cancelled
 * stops awaiting [Deferred.await] and nothing else, so the fetch still finishes and fills the
 * cache for the next caller. Only [cancel] stops it, which the owning source calls on a cache
 * clear or an ACL change.
 */
internal class ContactsSingleFlight<T : Any>(
    private val scope: CoroutineScope,
    private val block: suspend () -> T,
) {
    private val lock = Any()
    private var flight: Deferred<T>? = null

    /** Returns the running job, starting one on [scope] when none is in flight. */
    fun current(): Deferred<T> {
        synchronized(lock) {
            flight?.takeIf { it.isActive }?.let { return it }
            val job = scope.async(start = CoroutineStart.LAZY) { block() }
            flight = job
            job.invokeOnCompletion { synchronized(lock) { if (flight === job) flight = null } }
            job.start()
            return job
        }
    }

    /** Cancels the in-flight job, if any; the next [current] call starts a fresh fetch. */
    fun cancel() {
        val active = synchronized(lock) {
            val running = flight
            flight = null
            running
        }
        active?.cancel()
    }
}

/**
 * Awaits a shared layer [job] until [deadlineMs] (absolute epoch milliseconds, judged through
 * [clockMs]) without cancelling it: the job keeps running in its own scope when the wait ends.
 *
 * Returns [ContactsLayerOutcome.Loading] when the job is still in flight at the deadline. When
 * the shared job itself was cancelled (a cache clear or ACL change) while this caller is still
 * active, returns [ContactsLayerOutcome.Failed] with that cancellation; the caller's own
 * cancellation is rethrown. [Long.MAX_VALUE] waits for the job to finish.
 */
internal suspend fun awaitLayerOutcome(
    job: Deferred<ContactsLayerOutcome>,
    deadlineMs: Long,
    clockMs: () -> Long,
): ContactsLayerOutcome {
    if (deadlineMs == Long.MAX_VALUE) return awaitShared(job)
    val remainingMs = deadlineMs - clockMs()
    val outcome = if (remainingMs <= 0L) {
        if (job.isCompleted) awaitShared(job) else null
    } else {
        withTimeoutOrNull(remainingMs) { awaitShared(job) }
    }
    return outcome ?: ContactsLayerOutcome.Loading
}

private suspend fun awaitShared(job: Deferred<ContactsLayerOutcome>): ContactsLayerOutcome = try {
    job.await()
} catch (cancelled: CancellationException) {
    currentCoroutineContext().ensureActive()
    ContactsLayerOutcome.Failed(cancelled)
}

/**
 * In-memory TTL cache plus the app-scoped single-flight fetch of one layered phonebook source
 * (D1.3).
 *
 * [clear] increments a generation and drops the cache under one lock, and a fetch commits only
 * under the same lock while the generation it started under is still current, so a cache clear
 * or Bluetooth ACL change can never be followed by a stale commit. A `null` fetch result marks a
 * failed read: it is cached only for [failureTtlMs] so a transient provider failure does not
 * suppress lookups for the whole success TTL.
 *
 * @param nowMs monotonic clock for cache age; [ttlMs], [failureTtlMs] and [fetch] are read on
 *   every use so a source with test seams can override them after construction.
 */
internal class ContactsLayerCache(
    scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val ttlMs: () -> Long,
    private val failureTtlMs: () -> Long,
    private val fetch: suspend () -> List<Contact>?,
) {
    private val cacheLock = Any()
    private val generation = AtomicLong(0L)
    @Volatile
    private var cached: Entry? = null
    private val flight = ContactsSingleFlight<ContactsLayerOutcome>(scope) { runFetch() }

    /**
     * Returns the fresh cache at once, or awaits the shared fetch until [deadlineMs] (absolute
     * epoch milliseconds judged through [wallClockMs]) without cancelling it.
     */
    suspend fun load(deadlineMs: Long, wallClockMs: () -> Long): ContactsLayerOutcome {
        fresh()?.let { return ContactsLayerOutcome.Loaded(it) }
        return awaitLayerOutcome(flight.current(), deadlineMs, wallClockMs)
    }

    /** True while a cached snapshot is still within its success or failure TTL. */
    fun hasFresh(): Boolean = fresh() != null

    /** Drops the cache and cancels the in-flight fetch; its result is discarded when it ends. */
    fun clear() {
        synchronized(cacheLock) {
            generation.incrementAndGet()
            cached = null
        }
        flight.cancel()
    }

    private fun fresh(): List<Contact>? {
        val entry = cached ?: return null
        val age = nowMs() - entry.fetchedAtMs
        val ttl = if (entry.success) ttlMs() else failureTtlMs()
        return if (age in 0..ttl) entry.contacts else null
    }

    private suspend fun runFetch(): ContactsLayerOutcome {
        fresh()?.let { return ContactsLayerOutcome.Loaded(it) }
        val startedGeneration = generation.get()
        val loaded = try {
            val fetched = fetch()
            currentCoroutineContext().ensureActive()
            fetched
        } catch (raised: CancellationException) {
            // A CancellationException raised by the fetch itself becomes a typed failure;
            // cancelling this job rethrows through ensureActive().
            currentCoroutineContext().ensureActive()
            return ContactsLayerOutcome.Failed(raised)
        }
        val entry = if (loaded != null) {
            Entry(loaded, nowMs(), success = true)
        } else {
            Entry(emptyList(), nowMs(), success = false)
        }
        synchronized(cacheLock) {
            if (generation.get() == startedGeneration) cached = entry
        }
        return ContactsLayerOutcome.Loaded(loaded ?: emptyList())
    }

    private data class Entry(val contacts: List<Contact>, val fetchedAtMs: Long, val success: Boolean)
}
