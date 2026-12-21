package com.bydmate.app.agent.contacts

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Defensive reader for vendor phonebook providers that bypass the standard `ContactsContract`
 * phone book (notably BYD's `com.byd.bluetoothcall` stack on DiLink head units).
 *
 * Discovery combines a small allowlist of known vendor packages/authorities with installed
 * provider metadata whose package or authority resembles contacts/phonebook/bluetooth. Only
 * exported providers are probed; every query is wrapped so a missing, private or malformed
 * provider degrades to an empty result. Columns are mapped adaptively (plain phonebook tables as
 * well as Contacts-style Data rows with MIME types) and contact data is never logged — diagnostics
 * carry counts/exception class names only.
 *
 * The read is one app-scoped single-flight job (D1.3): a slow vendor provider is no longer cut
 * off by a caller's deadline, because the fetch keeps running in the background, fills the
 * [CACHE_TTL_MS] snapshot cache and is joined by later callers. Only [clearCache] cancels it;
 * the contacts prewarmer calls it on a Bluetooth ACL connect and disconnect, because the head
 * unit's own phonebook sync may change the provider contents. An empty merged result — a failed
 * discovery, no discovered authority, no contacts, or a failed read of every discovered
 * authority — is a `null` fetch result and is cached only for [FAILURE_RETRY_MS], like the PBAP
 * failure window, so a provider that has not synced yet does not suppress vendor lookups for
 * five minutes; a non-empty snapshot keeps the full [CACHE_TTL_MS].
 */
@Singleton
class VendorContactsSource @Inject constructor(
    @ApplicationContext context: Context,
    @Named("io") io: CoroutineDispatcher,
    @Named("contacts") private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + io),
) {

    internal var contentResolver: ContentResolver = context.contentResolver
    internal var packageManager: PackageManager? = context.packageManager
    internal var authorityProvider: () -> List<String> = { discoverAuthorities() }
    internal var nowMs: () -> Long = { SystemClock.elapsedRealtime() }
    internal var wallClockMs: () -> Long = { System.currentTimeMillis() }
    internal var cacheTtlMs: Long = CACHE_TTL_MS
    internal var failureTtlMs: Long = FAILURE_RETRY_MS
    internal var ioDispatcher: CoroutineDispatcher = io
    private val ownPackage: String = context.packageName
    private val cache = ContactsLayerCache(appScope, { nowMs() }, { cacheTtlMs }, { failureTtlMs }) { loadAll() }

    /**
     * Returns the vendor phonebook, awaiting the app-scoped single-flight fetch until [deadlineMs].
     *
     * [deadlineMs] is an absolute epoch-millisecond instant; [Long.MAX_VALUE] waits for the fetch
     * to finish. A fresh cache answers at once without starting a fetch. When the deadline passes
     * while the fetch is still running, the result is [ContactsLayerOutcome.Loading] and the fetch
     * continues in the background for the next caller.
     */
    suspend fun load(deadlineMs: Long = Long.MAX_VALUE): ContactsLayerOutcome = withContext(ioDispatcher) {
        cache.load(deadlineMs, wallClockMs)
    }

    /**
     * All readable contacts from discovered vendor providers (deduplicated, placeholder id 0).
     * A caller that stops waiting does not cancel the fetch; see [load].
     */
    suspend fun contacts(): List<Contact> = when (val outcome = load()) {
        is ContactsLayerOutcome.Loaded -> outcome.contacts
        ContactsLayerOutcome.Loading -> emptyList()
        is ContactsLayerOutcome.Failed -> throw outcome.error
    }

    /** True while the cached vendor snapshot is still within its TTL. */
    fun hasFreshCache(): Boolean = cache.hasFresh()

    /**
     * Drops the vendor snapshot cache and cancels an in-flight fetch; the contacts prewarmer
     * calls it on a Bluetooth ACL connect and disconnect, and tests use it to reset the cache.
     */
    internal fun clearCache() = cache.clear()

    /**
     * Reads every discovered vendor authority, or returns `null` when the merged result is
     * empty (no authority, no contacts, or every read failed) so [ContactsLayerCache] caches the
     * failure only for [FAILURE_RETRY_MS] instead of [CACHE_TTL_MS].
     */
    private suspend fun loadAll(): List<Contact>? {
        val authorities = runCatching { authorityProvider() }.getOrElse { e ->
            if (e is CancellationException) throw e
            Log.w(TAG, "vendor authority discovery failed: ${e.javaClass.simpleName}")
            return null
        }
        val merged = LinkedHashMap<String, Contact>()
        val ordered = authorities
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != ContactsContract.AUTHORITY }
            .distinct()
            .sortedBy { if (it in KNOWN_AUTHORITIES) 0 else 1 }
            .take(MAX_AUTHORITIES)
        for (authority in ordered) {
            currentCoroutineContext().ensureActive()
            val outcome = runCatching { readAuthority(authority) }
            val error = outcome.exceptionOrNull()
            if (error is CancellationException) throw error
            if (error != null) {
                Log.w(TAG, "vendor provider read failed: ${error.javaClass.simpleName}")
            }
            for (contact in outcome.getOrDefault(emptyList())) mergeInto(merged, contact)
        }
        if (merged.isNotEmpty()) Log.d(TAG, "vendor contacts count=${merged.size}")
        if (merged.isEmpty()) {
            Log.d(TAG, "vendor contacts count=0 authorities=${ordered.size}")
            return null
        }
        return merged.values.toList()
    }

    private suspend fun readAuthority(authority: String): List<Contact> {
        if (authority.isBlank() || authority == ContactsContract.AUTHORITY) return emptyList()
        val uri = Uri.parse("content://$authority")
        val builders = LinkedHashMap<String, RowBuilder>()
        var rowCount = 0
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val columns = ColumnMap(cursor)
            while (cursor.moveToNext()) {
                if (rowCount >= MAX_ROWS_PER_AUTHORITY) {
                    Log.w(TAG, "vendor provider rows capped at $MAX_ROWS_PER_AUTHORITY")
                    break
                }
                currentCoroutineContext().ensureActive()
                columns.readRow(cursor, builders)
                rowCount++
            }
        }
        val contacts = builders.values.mapNotNull { it.build() }
        val merged = LinkedHashMap<String, Contact>()
        for (contact in contacts) mergeInto(merged, contact)
        return merged.values.toList()
    }

    private fun mergeInto(target: MutableMap<String, Contact>, incoming: Contact) {
        val key = contactKey(incoming)
        val existing = target[key]
        if (existing == null) {
            target[key] = incoming
            return
        }
        val phones = (existing.phones + incoming.phones)
            .distinctBy { it.normalized.ifEmpty { it.number } }
        val addresses = (existing.addresses + incoming.addresses)
            .ifEmpty { listOfNotNull(existing.address, incoming.address) }
            .distinct()
        val emails = (existing.emails + incoming.emails).distinct()
        target[key] = existing.copy(
            phones = phones,
            address = existing.address ?: incoming.address ?: addresses.firstOrNull(),
            addresses = addresses,
            emails = emails,
            note = existing.note ?: incoming.note,
            photoUri = existing.photoUri ?: incoming.photoUri,
        )
    }

    private fun discoverAuthorities(): List<String> {
        val out = LinkedHashSet<String>()
        val pm = packageManager
        if (pm == null) return KNOWN_AUTHORITIES
        var bydInstalled = false
        runCatching {
            for (pkg in pm.getInstalledPackages(PackageManager.GET_PROVIDERS)) {
                val packageName = pkg.packageName.orEmpty().lowercase(Locale.ROOT)
                if (packageName == ownPackage.lowercase(Locale.ROOT)) continue
                if (packageName == BYD_CALL_PACKAGE) bydInstalled = true
                val packageRelevant = packageName == BYD_CALL_PACKAGE ||
                    RELEVANT_WORDS.any { packageName.contains(it) }
                for (provider in pkg.providers.orEmpty()) {
                    if (!provider.exported) continue
                    addAuthorities(out, provider.authority, packageRelevant)
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "vendor package discovery failed: ${e.javaClass.simpleName}")
        }
        if (bydInstalled) out += KNOWN_AUTHORITIES
        return out.toList()
    }

    private fun addAuthorities(out: MutableSet<String>, raw: String?, packageRelevant: Boolean) {
        for (authority in raw.orEmpty().split(';')) {
            val trimmed = authority.trim()
            if (trimmed.isEmpty() || trimmed == ContactsContract.AUTHORITY) continue
            if (packageRelevant || RELEVANT_WORDS.any { trimmed.lowercase(Locale.ROOT).contains(it) }) {
                out += trimmed
            }
        }
    }

    private fun contactKey(contact: Contact): String {
        val name = ContactNormalizer.normalizeQuery(contact.name)
        val firstPhone = contact.phones.firstOrNull()?.normalized?.ifEmpty { null } ?: ""
        return "$name|$firstPhone"
    }

    private inner class RowBuilder {
        private var name: String = ""
        private val phones = ArrayList<ContactPhone>()
        private val addresses = ArrayList<String>()
        private val emails = ArrayList<String>()
        private var note: String? = null
        private var photoUri: String? = null

        fun addName(value: String) {
            val trimmed = value.trim()
            if (name.isEmpty() && trimmed.isNotEmpty()) name = trimmed
        }

        fun addPhone(rawNumber: String, type: Int, label: String?) {
            val number = rawNumber.trim()
            if (number.isEmpty()) return
            phones += ContactPhone(
                number = number,
                normalized = ContactNormalizer.normalizeNumber(number),
                type = type,
                typeLabel = label?.trim()?.takeIf { it.isNotEmpty() },
            )
        }

        fun addAddress(value: String) {
            val trimmed = value.trim()
            if (trimmed.isNotEmpty() && trimmed !in addresses) addresses += trimmed
        }

        fun addEmail(value: String) {
            val trimmed = value.trim()
            if (trimmed.isNotEmpty() && trimmed !in emails) emails += trimmed
        }

        fun setNote(value: String) {
            if (note == null && value.isNotBlank()) note = value.trim()
        }

        fun setPhoto(value: String) {
            if (photoUri == null && value.isNotBlank()) photoUri = value.trim()
        }

        fun build(): Contact? {
            val finalName = name.trim()
            if (finalName.isEmpty()) return null
            val distinctPhones = phones.distinctBy { it.normalized.ifEmpty { it.number } }
            return Contact(
                id = 0L,
                name = finalName,
                phones = distinctPhones,
                address = addresses.firstOrNull(),
                addresses = addresses,
                emails = emails,
                note = note,
                photoUri = photoUri,
            )
        }
    }

    private inner class ColumnMap(cursor: Cursor) {
        private val names: Map<String, Int> = buildMap {
            for (index in 0 until cursor.columnCount) {
                putIfAbsent(cursor.getColumnName(index).lowercase(Locale.ROOT), index)
            }
        }
        private val nameCol = firstOf("display_name", "name", "contact_name", "full_name", "title", "phonebook_name")
        private val numberCol = firstOf("number", "phone", "phone_number", "tel", "telephone")
        private val typeCol = firstOf("type", "type_id", "phone_type", "data2")
        private val labelCol = firstOf("label", "type_label", "data3")
        private val flatEmailCol = firstOf("email", "email_address")
        private val flatAddressCol = firstOf("address", "formatted_address", "postal_address")
        private val flatNoteCol = firstOf("note", "notes")
        private val photoCol = firstOf("photo_uri", "photo")
        private val mimeCol = firstOf("mimetype", "mime_type", "mime")
        private val data1Col = firstOf("data1")
        private val contactIdCol = firstOf("contact_id", "raw_contact_id", "contactid")

        fun readRow(cursor: Cursor, builders: MutableMap<String, RowBuilder>) {
            val rawName = readString(cursor, nameCol)?.trim().orEmpty()
            val rawId = readString(cursor, contactIdCol)?.trim().orEmpty()
            val groupKey = when {
                rawId.isNotEmpty() -> "id:$rawId"
                rawName.isNotEmpty() -> "name:${ContactNormalizer.normalizeQuery(rawName)}"
                else -> return
            }
            val builder = builders.getOrPut(groupKey) { RowBuilder() }
            if (rawName.isNotEmpty()) builder.addName(rawName)
            val mime = readString(cursor, mimeCol)?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (mime.isNotEmpty()) {
                readMimeRow(cursor, mime, builder)
            } else {
                readFlatRow(cursor, builder)
            }
        }

        private fun readFlatRow(cursor: Cursor, builder: RowBuilder) {
            val number = readString(cursor, numberCol)?.trim().orEmpty()
            if (number.isNotEmpty()) {
                builder.addPhone(number, parsePhoneType(readString(cursor, typeCol)), readString(cursor, labelCol))
            }
            addOptionalValues(cursor, builder)
        }

        private fun readMimeRow(cursor: Cursor, mime: String, builder: RowBuilder) {
            val value = readString(cursor, data1Col)?.trim().orEmpty()
            when {
                mime.contains("name") -> if (value.isNotEmpty()) builder.addName(value)
                mime.contains("phone") -> {
                    val number = value.ifEmpty { readString(cursor, numberCol)?.trim().orEmpty() }
                    if (number.isNotEmpty()) {
                        builder.addPhone(number, parsePhoneType(readString(cursor, typeCol)), readString(cursor, labelCol))
                    }
                }
                mime.contains("email") -> if (value.isNotEmpty()) builder.addEmail(value)
                mime.contains("postal") || mime.contains("address") -> if (value.isNotEmpty()) builder.addAddress(value)
                mime.contains("note") -> builder.setNote(value)
                mime.contains("photo") -> if (value.isNotEmpty()) builder.setPhoto(value)
            }
        }

        private fun addOptionalValues(cursor: Cursor, builder: RowBuilder) {
            readString(cursor, flatAddressCol)?.let(builder::addAddress)
            readString(cursor, flatEmailCol)?.let(builder::addEmail)
            readString(cursor, flatNoteCol)?.let(builder::setNote)
            readString(cursor, photoCol)?.let(builder::setPhoto)
        }

        private fun readString(cursor: Cursor, col: Int?): String? {
            if (col == null || cursor.isNull(col)) return null
            return runCatching { cursor.getString(col) }.getOrNull()
        }

        private fun firstOf(vararg candidates: String): Int? =
            candidates.firstNotNullOfOrNull { names[it] }
    }

    companion object {
        private const val TAG = "VendorContacts"

        /** Vendor success TTL, aligned with the PBAP cache (D1.3). */
        const val CACHE_TTL_MS = PbapContactsSource.CACHE_TTL_MS

        /** Retry TTL after a failed vendor discovery or provider read, aligned with PBAP. */
        const val FAILURE_RETRY_MS = PbapContactsSource.FAILURE_RETRY_MS

        /** Discovery is bounded to the first six authorities (known allowlist first) and 2000 rows each. */
        private const val MAX_AUTHORITIES = 6
        private const val MAX_ROWS_PER_AUTHORITY = 2_000
        private const val BYD_CALL_PACKAGE = "com.byd.bluetoothcall"
        private val KNOWN_AUTHORITIES = listOf(
            BYD_CALL_PACKAGE,
            "$BYD_CALL_PACKAGE.provider",
            "$BYD_CALL_PACKAGE.contacts",
            "$BYD_CALL_PACKAGE.phonebook",
        )
        private val RELEVANT_WORDS = listOf("contacts", "phonebook", "bluetooth")
    }
}

private fun parsePhoneType(raw: String?): Int {
    val text = raw?.trim().orEmpty()
    text.toIntOrNull()?.let { return it }
    return when (text.uppercase(Locale.ROOT)) {
        "MOBILE", "CELL" -> Phone.TYPE_MOBILE
        "HOME" -> Phone.TYPE_HOME
        "WORK" -> Phone.TYPE_WORK
        "FAX" -> Phone.TYPE_FAX_WORK
        "PAGER" -> Phone.TYPE_PAGER
        else -> Phone.TYPE_OTHER
    }
}
