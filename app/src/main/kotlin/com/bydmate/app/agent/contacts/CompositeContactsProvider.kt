package com.bydmate.app.agent.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Composite phone-book provider behind the [ContactsProvider] port.
 *
 * Search layers:
 * 1. the standard `ContactsContract` provider (visible + invisible directories, raw/Data fallback),
 *    bounded by [PRIMARY_TIMEOUT_MS];
 * 2. defensive vendor phonebook providers ([VendorContactsSource]),
 * 3. the Bluetooth PBAP fallback ([PbapContactsSource]), whose result is used only when the
 *    provider layers yield no ranked match.
 *
 * All three start together, so the lookup costs the slowest layer it needs rather than their
 * sum, and a cold PBAP phonebook has the whole deadline to load. The blocking layer-1 query runs
 * detached, so only the wait for it ends at its limit; at most one runs at a time, which an equal
 * lookup joins and any other lookup skips. When PBAP has no phonebook (no phone to ask, or the
 * fetch delivered none) an otherwise unmatched lookup is a [ContactsSearchResult.Failure], never
 * "no match".
 * Vendor and PBAP fetches are app-scoped single-flight jobs (D1.3): a wait that ends leaves the
 * fetch running, and a layer still in flight at the caller's [searchWithDeadline] deadline with
 * nothing matched yields [ContactsSearchResult.Loading] instead of an empty result (D1.4). A
 * fetch cancelled while a lookup awaited it — a Bluetooth ACL change or a cache clear in the
 * head unit — is treated as still loading rather than as an empty phonebook, so that lookup also
 * yields [ContactsSearchResult.Loading] unless another layer matched. When the provider layer
 * already ranked a match, the vendor wait is bounded by [VENDOR_GRACE_MS] so a cold vendor
 * provider cannot delay an answered lookup. A layer timeout never turns a ranked match into
 * nothing, because every layer that answered is merged before ranking.
 *
 * The permission gate always runs first; vendor/PBAP failures are swallowed (only the caller's
 * own cancellation propagates) and contacts from layered sources receive stable negative
 * synthetic ids resolved by [details]. Search results keep the existing view contract
 * (mobile-first at most three numbers, address only when requested) while details returns the
 * complete entry. Diagnostics log one line per layer with duration and hit count only — no
 * names and no numbers.
 */
@Suppress("TooManyFunctions")
class CompositeContactsProvider(
    private val context: Context,
    private val primary: ContactsProvider,
    private val vendor: VendorContactsSource,
    private val pbap: PbapContactsSource,
    private val ioDispatcher: CoroutineDispatcher,
) : ContactsProvider {

    internal var nowMs: () -> Long = { SystemClock.elapsedRealtime() }

    /** Wall-clock seam for epoch-millisecond deadlines (D1.2); tests override it. */
    internal var wallClockMs: () -> Long = { System.currentTimeMillis() }
    private val syntheticIds = ConcurrentHashMap<Long, SyntheticEntry>()
    private val keyToSyntheticId = ConcurrentHashMap<String, Long>()
    private val nextSyntheticId = AtomicLong(-1L)

    // Outlives a lookup: a blocking provider query ignores cancellation and must not be joined.
    private val blockingLookups = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val primaryLock = Any()
    private var primaryFlight: PrimaryFlight? = null

    override suspend fun search(
        query: String,
        limit: Int,
        includeAddresses: Boolean,
    ): Result<List<Contact>> = when (val result = searchWithDeadline(query, limit, includeAddresses, Long.MAX_VALUE)) {
        is ContactsSearchResult.Matches -> Result.success(result.contacts)
        ContactsSearchResult.Loading -> Result.success(emptyList())
        is ContactsSearchResult.Failure -> Result.failure(result.error)
    }

    override suspend fun searchWithDeadline(
        query: String,
        limit: Int,
        includeAddresses: Boolean,
        deadlineMs: Long,
    ): ContactsSearchResult {
        if (!hasReadPermission()) return ContactsSearchResult.Failure(ContactsAccessDenied())
        val needle = ContactNormalizer.normalizeQuery(query)
        if (needle.isEmpty()) return ContactsSearchResult.Matches(emptyList())
        return withContext(ioDispatcher) {
            pruneSynthetic()
            val safeLimit = limit.coerceAtLeast(1)
            val pbapStartedAt = nowMs()
            val pbapLayer = async { loadPbap(deadlineMs) }
            val layers = searchProviderLayers(query, safeLimit, includeAddresses, needle, deadlineMs)
            val merged = mergePrimaryAndVendor(layers.primaryContacts, layers.vendorContacts)
            val ranked = ContactNormalizer.rank(merged, needle).take(safeLimit)
            if (ranked.isNotEmpty()) {
                // Ends this wait only; the app-scoped PBAP fetch keeps filling its cache.
                pbapLayer.cancel()
                return@withContext ContactsSearchResult.Matches(
                    prepareSearchResults(ranked, layers.primaryContacts, includeAddresses),
                )
            }
            val pbapOutcome = pbapLayer.await()
            val pbapRanked = rankPbap(pbapOutcome, needle, safeLimit)
            logLayer("pbap", nowMs() - pbapStartedAt, pbapRanked.size, loading = pbapOutcome.isLoadingLike())
            pbapResult(pbapRanked, includeAddresses, pbapOutcome, layers)
        }
    }

    override suspend fun details(contactId: Long): Result<Contact?> {
        if (!hasReadPermission()) return Result.failure(ContactsAccessDenied())
        return withContext(ioDispatcher) {
            pruneSynthetic()
            val live = syntheticIds.computeIfPresent(contactId) { _, entry ->
                entry.copy(createdAtMs = nowMs())
            }
            if (live != null) return@withContext Result.success(live.contact)
            guardedResult("details") { primary.details(contactId) }
        }
    }

    private data class PrimaryRequest(val query: String, val limit: Int, val includeAddresses: Boolean)

    private class PrimaryFlight(val request: PrimaryRequest, val lookup: Deferred<ContactsSearchResult>)

    private class ProviderLayers(
        val primaryContacts: List<Contact>,
        val primaryFailure: Throwable?,
        val vendorContacts: List<Contact>,
        val vendorLoading: Boolean,
    )

    /** Result of awaiting the vendor layer; [cutAtGrace] means the fetch is still running. */
    private class VendorWait(
        val outcome: ContactsLayerOutcome,
        val cutAtGrace: Boolean,
    )

    private suspend fun searchProviderLayers(
        query: String,
        limit: Int,
        includeAddresses: Boolean,
        needle: String,
        deadlineMs: Long,
    ): ProviderLayers = coroutineScope {
        val primaryLayer = async {
            val startedAt = nowMs()
            val outcome = searchPrimary(query, limit, includeAddresses, deadlineMs)
            val hits = ContactNormalizer.rank(outcome.getOrElse { emptyList() }, needle).size
            logLayer("primary", nowMs() - startedAt, hits)
            outcome
        }
        val vendorStartedAt = nowMs()
        val vendorLayer = async { loadVendor(deadlineMs) }
        val primaryOutcome = primaryLayer.await()
        val primaryRanked = ContactNormalizer.rank(primaryOutcome.getOrElse { emptyList() }, needle).isNotEmpty()
        val vendorWait = awaitVendor(vendorLayer, primaryRanked, deadlineMs)
        val vendorOutcome = vendorWait.outcome
        val vendorContacts = (vendorOutcome as? ContactsLayerOutcome.Loaded)?.contacts.orEmpty()
        val vendorHits = ContactNormalizer.rank(vendorContacts, needle).size
        val vendorLoading = vendorOutcome.isLoadingLike()
        logLayer("vendor", nowMs() - vendorStartedAt, vendorHits, loading = vendorLoading || vendorWait.cutAtGrace)
        ProviderLayers(
            primaryContacts = primaryOutcome.getOrElse { emptyList() },
            primaryFailure = primaryOutcome.exceptionOrNull(),
            vendorContacts = vendorContacts,
            vendorLoading = vendorLoading,
        )
    }

    /**
     * Awaits the concurrently started vendor layer: to the full deadline when the primary layer
     * ranked nothing, and at most [VENDOR_GRACE_MS] past the primary answer when it already
     * ranked a match. The app-scoped fetch keeps running either way; only this coroutine's wait
     * is cancelled at the grace bound, which is reported as [VendorWait.cutAtGrace] so the layer
     * line still shows the vendor fetch as loading.
     */
    private suspend fun awaitVendor(
        vendorLayer: Deferred<ContactsLayerOutcome>,
        primaryRanked: Boolean,
        deadlineMs: Long,
    ): VendorWait {
        if (!primaryRanked) return VendorWait(vendorLayer.await(), cutAtGrace = false)
        val graceMs = vendorGraceRemainingMs(deadlineMs)
        val outcome = if (graceMs <= 0L) {
            if (vendorLayer.isCompleted) vendorLayer.await() else null
        } else {
            withTimeoutOrNull(graceMs) { vendorLayer.await() }
        }
        if (outcome != null) return VendorWait(outcome, cutAtGrace = false)
        vendorLayer.cancel()
        return VendorWait(ContactsLayerOutcome.Loaded(emptyList()), cutAtGrace = true)
    }

    private fun vendorGraceRemainingMs(deadlineMs: Long): Long {
        val graceDeadline = if (deadlineMs == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            minOf(deadlineMs, wallClockMs() + VENDOR_GRACE_MS)
        }
        return if (graceDeadline == Long.MAX_VALUE) {
            VENDOR_GRACE_MS
        } else {
            (graceDeadline - wallClockMs()).coerceAtLeast(0L)
        }
    }

    private suspend fun searchPrimary(
        query: String,
        limit: Int,
        includeAddresses: Boolean,
        deadlineMs: Long,
    ): Result<List<Contact>> = guardedResult("primary search") {
        val budgetMs = primaryBudgetMs(deadlineMs)
        val lookup = primaryLookup(PrimaryRequest(query, limit, includeAddresses), deadlineMs)
        val result = lookup?.let { withTimeoutOrNull(budgetMs) { it.await() } }
        when (result) {
            null -> {
                Log.w(TAG, "primary search gave no answer: budgetMs=$budgetMs busy=${lookup == null}")
                Result.failure(TimeoutException("primary contacts search timed out"))
            }
            is ContactsSearchResult.Matches -> Result.success(result.contacts)
            ContactsSearchResult.Loading -> Result.success(emptyList())
            is ContactsSearchResult.Failure -> Result.failure(result.error)
        }
    }

    /** The running query for [request], a new one when none runs, or null when another one does. */
    private fun primaryLookup(request: PrimaryRequest, deadlineMs: Long): Deferred<ContactsSearchResult>? =
        synchronized(primaryLock) {
            val running = primaryFlight?.takeUnless { it.lookup.isCompleted }
            if (running != null) return running.lookup.takeIf { running.request == request }
            val lookup = blockingLookups.async {
                primary.searchWithDeadline(request.query, request.limit, request.includeAddresses, deadlineMs)
            }
            primaryFlight = PrimaryFlight(request, lookup)
            lookup
        }

    private fun primaryBudgetMs(deadlineMs: Long): Long {
        if (deadlineMs == Long.MAX_VALUE) return PRIMARY_TIMEOUT_MS
        val remainingMs = deadlineMs - wallClockMs()
        return minOf(PRIMARY_TIMEOUT_MS, remainingMs.coerceAtLeast(1L))
    }

    private suspend fun loadVendor(deadlineMs: Long): ContactsLayerOutcome =
        softRun("vendor search", ContactsLayerOutcome.Loaded(emptyList())) { vendor.load(deadlineMs) }

    private suspend fun loadPbap(deadlineMs: Long): ContactsLayerOutcome =
        softRun("pbap search", ContactsLayerOutcome.Loaded(emptyList())) { pbap.load(deadlineMs) }

    /**
     * True when a layer outcome means "still loading": it was in flight at the deadline, or its
     * shared fetch was cancelled by an ACL change or cache clear (D1.3) while a lookup awaited
     * it. A cancelled fetch is not an empty phonebook, so the lookup reports loading instead of a
     * false `not_found`; a non-cancellation failure keeps its existing handling.
     */
    private fun ContactsLayerOutcome.isLoadingLike(): Boolean =
        this == ContactsLayerOutcome.Loading ||
            (this is ContactsLayerOutcome.Failed && error is CancellationException)

    private fun rankPbap(outcome: ContactsLayerOutcome, needle: String, limit: Int): List<Contact> {
        val contacts = (outcome as? ContactsLayerOutcome.Loaded)?.contacts.orEmpty()
        return ContactNormalizer.rank(contacts, needle).take(limit)
    }

    /** The answer when the provider layers ranked nothing. */
    private fun pbapResult(
        ranked: List<Contact>,
        includeAddresses: Boolean,
        outcome: ContactsLayerOutcome,
        layers: ProviderLayers,
    ): ContactsSearchResult = when {
        ranked.isNotEmpty() -> {
            val registered = ranked.map { registerSynthetic(it) }
            ContactsSearchResult.Matches(registered.map { searchView(it, synthetic = true, includeAddresses) })
        }
        outcome.isLoadingLike() || layers.vendorLoading -> ContactsSearchResult.Loading
        layers.primaryFailure != null -> ContactsSearchResult.Failure(layers.primaryFailure)
        outcome is ContactsLayerOutcome.Failed && outcome.error is PhonebookUnavailable ->
            ContactsSearchResult.Failure(outcome.error)
        else -> ContactsSearchResult.Matches(emptyList())
    }

    private fun logLayer(layer: String, durationMs: Long, hits: Int, loading: Boolean = false) {
        Log.i(TAG, "lookup layer=$layer durationMs=$durationMs hits=$hits loading=$loading")
    }

    private suspend fun <T> guardedResult(
        label: String,
        block: suspend () -> Result<T>,
    ): Result<T> {
        val result = runCatching { block() }
        val error = result.exceptionOrNull()
        if (error is CancellationException) throw error
        if (error != null) {
            Log.w(TAG, "$label failed: ${error.javaClass.simpleName}")
            return Result.failure(error)
        }
        return result.getOrThrow()
    }

    private suspend fun <T> softRun(
        label: String,
        fallback: T,
        block: suspend () -> T,
    ): T {
        val result = runCatching { block() }
        val error = result.exceptionOrNull()
        if (error is CancellationException) throw error
        if (error != null) Log.w(TAG, "$label failed: ${error.javaClass.simpleName}")
        return result.getOrDefault(fallback)
    }

    private fun mergePrimaryAndVendor(
        primaryContacts: List<Contact>,
        vendorContacts: List<Contact>,
    ): List<Contact> {
        val primaryKeys = primaryContacts.mapTo(HashSet()) { dedupeKey(it) }
        val primaryPhonesByName = HashMap<String, MutableSet<String>>()
        for (contact in primaryContacts) {
            val name = ContactNormalizer.normalizeQuery(contact.name)
            val phones = primaryPhonesByName.getOrPut(name) { HashSet() }
            for (phone in contact.phones) {
                val number = phone.normalized.ifEmpty { phone.number }
                if (number.isNotEmpty()) phones += number
            }
        }
        val merged = ArrayList<Contact>(primaryContacts.size + vendorContacts.size)
        merged += primaryContacts
        for (contact in vendorContacts) {
            if (!isVendorDuplicate(contact, primaryKeys, primaryPhonesByName)) merged += contact
        }
        if (vendorContacts.isNotEmpty()) {
            Log.d(TAG, "merge primary=${primaryContacts.size} vendor=${vendorContacts.size} merged=${merged.size}")
        }
        return merged
    }

    private fun isVendorDuplicate(
        contact: Contact,
        primaryKeys: Set<String>,
        primaryPhonesByName: Map<String, Set<String>>,
    ): Boolean {
        if (dedupeKey(contact) in primaryKeys) return true
        val name = ContactNormalizer.normalizeQuery(contact.name)
        val primaryPhones = primaryPhonesByName[name] ?: return false
        return contact.phones.any { phone ->
            val number = phone.normalized.ifEmpty { phone.number }
            number.isNotEmpty() && number in primaryPhones
        }
    }

    private fun prepareSearchResults(
        ranked: List<Contact>,
        primaryContacts: List<Contact>,
        includeAddresses: Boolean,
    ): List<Contact> {
        val primaryKeys = primaryContacts.map(::dedupeKey).toSet()
        return ranked.map { contact ->
            val fromPrimary = dedupeKey(contact) in primaryKeys
            val stored = if (fromPrimary) contact else registerSynthetic(contact)
            searchView(stored, synthetic = !fromPrimary, includeAddresses = includeAddresses)
        }
    }

    private fun searchView(contact: Contact, synthetic: Boolean, includeAddresses: Boolean): Contact {
        val view = contact.copy(
            phones = prioritize(contact.phones),
            address = if (includeAddresses) contact.address else null,
            addresses = if (includeAddresses) contact.addresses else emptyList(),
        )
        return if (synthetic) {
            // Synthetic search views keep the existing compact search contract; details returns all.
            view.copy(emails = emptyList(), note = null, photoUri = null)
        } else {
            view
        }
    }

    private fun registerSynthetic(contact: Contact): Contact {
        pruneSynthetic()
        val key = dedupeKey(contact)
        val id = keyToSyntheticId.computeIfAbsent(key) { nextSyntheticId.getAndDecrement() }
        val stored = contact.copy(id = id)
        syntheticIds[id] = SyntheticEntry(key, stored, nowMs())
        return stored
    }

    private fun pruneSynthetic() {
        val cutoff = nowMs() - SYNTHETIC_ID_TTL_MS
        for ((id, entry) in syntheticIds) {
            if (entry.createdAtMs < cutoff && syntheticIds.remove(id, entry)) {
                keyToSyntheticId.remove(entry.key, id)
            }
        }
    }

    private data class SyntheticEntry(
        val key: String,
        val contact: Contact,
        val createdAtMs: Long,
    )

    private fun prioritize(phones: List<ContactPhone>): List<ContactPhone> =
        (phones.filter { it.type == Phone.TYPE_MOBILE } + phones.filter { it.type != Phone.TYPE_MOBILE })
            .distinctBy { it.normalized.ifEmpty { it.number } }
            .take(MAX_SEARCH_PHONES)

    private fun dedupeKey(contact: Contact): String {
        val name = ContactNormalizer.normalizeQuery(contact.name)
        val firstPhone = contact.phones.firstOrNull()?.normalized?.ifEmpty { null } ?: ""
        return "$name|$firstPhone"
    }

    private fun hasReadPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "CompositeContacts"
        private const val MAX_SEARCH_PHONES = 3
        private const val SYNTHETIC_ID_TTL_MS = 10 * 60_000L

        /**
         * Bound of the standard contacts provider layer in one search (D1.2); the vendor and
         * PBAP layers run alongside it.
         */
        const val PRIMARY_TIMEOUT_MS = 3_000L

        /**
         * Bound of the vendor wait after the primary layer already ranked a match (D1.2); the
         * app-scoped vendor fetch keeps running past it.
         */
        private const val VENDOR_GRACE_MS = 2_500L
    }
}
