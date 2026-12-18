package com.bydmate.app.agent.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Composite phone-book provider behind the [ContactsProvider] port.
 *
 * Search layers in order:
 * 1. the standard `ContactsContract` provider (visible + invisible directories, raw/Data fallback),
 * 2. defensive vendor phonebook providers ([VendorContactsSource]),
 * 3. the Bluetooth PBAP fallback ([PbapContactsSource]) only when the provider layers yield no
 *    ranked match.
 *
 * The permission gate always runs first; vendor/PBAP failures are swallowed (cancellation still
 * propagates) and contacts from layered sources receive stable negative synthetic ids resolved by
 * [details]. Vendor and PBAP layers run under bounded budgets so a stalled provider cannot hang the
 * composite lookup. Search results keep the existing view contract (mobile-first at most three
 * numbers, address only when requested) while details returns the complete entry. Logs carry counts
 * and exception class names only.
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
    private val syntheticIds = ConcurrentHashMap<Long, SyntheticEntry>()
    private val keyToSyntheticId = ConcurrentHashMap<String, Long>()
    private val nextSyntheticId = AtomicLong(-1L)

    override suspend fun search(
        query: String,
        limit: Int,
        includeAddresses: Boolean,
    ): Result<List<Contact>> {
        if (!hasReadPermission()) return Result.failure(ContactsAccessDenied())
        val needle = ContactNormalizer.normalizeQuery(query)
        if (needle.isEmpty()) return Result.success(emptyList())
        return withContext(ioDispatcher) {
            pruneSynthetic()
            val safeLimit = limit.coerceAtLeast(1)
            val primaryOutcome = searchPrimary(query, safeLimit, includeAddresses)
            val primaryFailure = primaryOutcome.exceptionOrNull()
            val primaryContacts = primaryOutcome.getOrElse { emptyList() }
            val vendorContacts = loadVendor()
            val merged = mergePrimaryAndVendor(primaryContacts, vendorContacts)
            val ranked = ContactNormalizer.rank(merged, needle).take(safeLimit)
            if (ranked.isNotEmpty()) {
                return@withContext Result.success(prepareSearchResults(ranked, primaryContacts, includeAddresses))
            }
            val pbapContacts = loadPbap()
            val pbapRanked = ContactNormalizer.rank(pbapContacts, needle).take(safeLimit)
            if (pbapRanked.isNotEmpty()) {
                val registered = pbapRanked.map { registerSynthetic(it) }
                return@withContext Result.success(registered.map { searchView(it, synthetic = true, includeAddresses) })
            }
            if (primaryFailure != null) {
                return@withContext Result.failure(primaryFailure)
            }
            Result.success(emptyList())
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

    private suspend fun searchPrimary(
        query: String,
        limit: Int,
        includeAddresses: Boolean,
    ): Result<List<Contact>> = guardedResult("primary search") {
        primary.search(query, limit, includeAddresses)
    }

    private suspend fun loadVendor(): List<Contact> =
        boundedLayer("vendor search", VENDOR_TIMEOUT_MS) { vendor.contacts() }

    private suspend fun loadPbap(): List<Contact> =
        boundedLayer("pbap search", PBAP_TIMEOUT_MS) { pbap.contacts() }

    private suspend fun boundedLayer(
        label: String,
        timeoutMs: Long,
        block: suspend () -> List<Contact>,
    ): List<Contact> = softRun(label, emptyList()) {
        val contacts = withTimeoutOrNull(timeoutMs) { block() }
        if (contacts == null) {
            Log.w(TAG, "$label timed out after ${timeoutMs}ms")
            emptyList()
        } else {
            contacts
        }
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

    private companion object {
        const val TAG = "CompositeContacts"
        const val MAX_SEARCH_PHONES = 3
        const val SYNTHETIC_ID_TTL_MS = 10 * 60_000L
        const val VENDOR_TIMEOUT_MS = 2_500L

        /**
         * Stays above [PbapContactsSource.TOTAL_TIMEOUT_MS] so PBAP can exhaust its own budget,
         * close its socket and log before the composite cancels the layer.
         */
        const val PBAP_TIMEOUT_MS = PbapContactsSource.TOTAL_TIMEOUT_MS + 1_000L
    }
}
