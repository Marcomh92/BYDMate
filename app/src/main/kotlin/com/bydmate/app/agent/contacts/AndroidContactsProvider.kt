package com.bydmate.app.agent.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * [ContactsProvider] over the on-device phone book (`ContactsContract`).
 *
 * Runs on the IO dispatcher with every cursor closed in `use`. [search] keeps the wide SQL
 * prefilter — one `LIKE` per query word plus a digit fragment against both `NORMALIZED_NUMBER` and
 * `NUMBER`, capped by a provider-side limit — and [ContactNormalizer.rank] decides the order, so a
 * reordered name (surname before given name) still reaches the ranker. SQLite `LIKE` folds only ASCII, so a
 * non-ASCII needle or an empty ranking also reads a bounded unfiltered snapshot (each phone table
 * capped at [MAX_ROWS_PER_QUERY] rows; raw rows only when the aggregate tables were empty) and
 * ranks both sets. It reads the visible phone table and unions rows from the local invisible
 * directory, falling back to raw-contact phone rows when both visible sources are empty; raw
 * fallback ids are encoded below [RAW_ID_BASE] so [details] can load them as well. [details] reads
 * the complete entry for one contact id through one bounded query per data kind (contact header
 * with photo, phones, postal addresses, emails, note) so rows of different kinds are never joined
 * or duplicated; invisible-directory headers query directory-scoped sections. A missing
 * `READ_CONTACTS` grant returns [Result.failure] with a [ContactsAccessDenied] reason instead of
 * throwing out of the tool. Its logs carry counts/exception class names only; contact args and
 * results are additionally redacted in the agent trace.
 */
@Singleton
@Suppress("TooManyFunctions") // search plus the rich-details sections and their cursor readers, kept with the provider
class AndroidContactsProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : ContactsProvider {
    private val phoneQueries = PhoneBookQueryReader(context)

    override suspend fun search(
        query: String,
        limit: Int,
        includeAddresses: Boolean,
    ): Result<List<Contact>> {
        if (!hasReadPermission()) return Result.failure(ContactsAccessDenied())
        val needle = ContactNormalizer.normalizeQuery(query)
        if (needle.isEmpty()) return Result.success(emptyList())
        return withContext(Dispatchers.IO) {
            val result = runCatching {
                val nonAscii = needle.any { it.code > 127 }
                // SQLite LIKE folds only ASCII: a non-ASCII query can miss Title-case Cyrillic rows
                // even when a lowercase row ranked. Read the bounded unfiltered snapshot first so
                // the folded prefilter remains the last provider query (the existing test fake's
                // last-query recorder observes its lowercase REPLACE args there), then union before
                // ranking; an empty ASCII ranking still falls back afterwards.
                val snapshot = if (nonAscii) {
                    currentCoroutineContext().ensureActive()
                    phoneQueries.queryAllPhones()
                } else {
                    emptyList()
                }
                val matches = phoneQueries.queryPhones(needle)
                var ranked = ContactNormalizer.rank(matches, needle)
                val needsAll = ranked.isEmpty() || nonAscii
                if (needsAll) {
                    currentCoroutineContext().ensureActive()
                    val all = if (nonAscii) snapshot else phoneQueries.queryAllPhones()
                    if (all.isNotEmpty()) {
                        currentCoroutineContext().ensureActive()
                        Log.d(
                            TAG,
                            "contacts search used unfiltered fallback prefiltered=${matches.size} all=${all.size}",
                        )
                        val candidates = if (matches.isEmpty()) {
                            all
                        } else {
                            (matches + all).distinctBy { it.id }
                        }
                        ranked = ContactNormalizer.rank(candidates, needle)
                    }
                }
                // Postal addresses cost one extra provider query per contact: only the callers
                // that read them (address lookup) pay for them.
                val limited = ranked.take(limit.coerceAtLeast(1))
                if (includeAddresses) attachAddresses(limited) else limited
            }
            val error = result.exceptionOrNull()
            if (error is CancellationException) throw error
            error?.let { Log.w(TAG, "contacts search failed: ${it.javaClass.simpleName}") }
            result
        }
    }

    override suspend fun details(contactId: Long): Result<Contact?> {
        if (!hasReadPermission()) return Result.failure(ContactsAccessDenied())
        return withContext(Dispatchers.IO) {
            val result = runCatching { loadDetails(contactId) }
            val error = result.exceptionOrNull()
            if (error is CancellationException) throw error
            error?.let { Log.w(TAG, "contact details failed: ${it.javaClass.simpleName}") }
            result
        }
    }

    private fun hasReadPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Loads every data kind with its own query keyed by contact id, so the sections cannot
     * cross-multiply rows. Missing sections fall back to empty/null; a missing contact header
     * (deleted or unknown id) means there is no entry to return. A cancellation checkpoint runs
     * between section queries so a cancelled caller does not wait through all provider round-trips.
     */
    private suspend fun loadDetails(contactId: Long): Contact? {
        if (isRawId(contactId)) return loadRawDetails(contactId)
        val header = queryContactHeader(contactId) ?: return null
        currentCoroutineContext().ensureActive()
        val addresses = queryDetailValues(
            contactId,
            DetailSection(
                ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_URI,
                ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS,
                ContactsContract.CommonDataKinds.StructuredPostal.CONTACT_ID,
            ),
            invisiblePreferred = header.invisible,
        )
        currentCoroutineContext().ensureActive()
        val emails = queryDetailValues(
            contactId,
            DetailSection(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                ContactsContract.CommonDataKinds.Email.ADDRESS,
                ContactsContract.CommonDataKinds.Email.CONTACT_ID,
            ),
            invisiblePreferred = header.invisible,
        )
        currentCoroutineContext().ensureActive()
        val phones = queryDetailPhones(contactId, invisiblePreferred = header.invisible)
        currentCoroutineContext().ensureActive()
        val notes = queryDetailValues(
            contactId,
            DetailSection(
                ContactsContract.Data.CONTENT_URI,
                ContactsContract.CommonDataKinds.Note.NOTE,
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE,
            ),
            invisiblePreferred = header.invisible,
        )
        return Contact(
            id = contactId,
            name = header.name,
            phones = phones,
            address = addresses.firstOrNull(),
            addresses = addresses,
            emails = emails,
            note = notes.firstOrNull(),
            photoUri = header.photoUri,
        )
    }

    /** Loads a raw-contact fallback result encoded as [RAW_ID_BASE] - rawContactId. */
    private suspend fun loadRawDetails(contactId: Long): Contact? {
        val rawId = RAW_ID_BASE - contactId
        val name = queryRawContactName(rawId) ?: return null
        currentCoroutineContext().ensureActive()
        val addresses = queryRawValues(
            rawId,
            ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS,
            ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE,
        )
        currentCoroutineContext().ensureActive()
        val emails = queryRawValues(
            rawId,
            ContactsContract.CommonDataKinds.Email.ADDRESS,
            ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
        )
        currentCoroutineContext().ensureActive()
        val phones = queryRawPhoneDetails(rawId)
        currentCoroutineContext().ensureActive()
        val notes = queryRawValues(
            rawId,
            ContactsContract.CommonDataKinds.Note.NOTE,
            ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE,
        )
        return Contact(
            id = contactId,
            name = name,
            phones = phones,
            address = addresses.firstOrNull(),
            addresses = addresses,
            emails = emails,
            note = notes.firstOrNull(),
            photoUri = null,
        )
    }

    /** Contact-table row for [contactId]: display name and photo URI, thumbnail as fallback. */
    private fun queryContactHeader(contactId: Long): ContactHeader? {
        val projection = arrayOf(
            ContactsContract.Contacts.DISPLAY_NAME,
            ContactsContract.Contacts.PHOTO_URI,
            ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
        )
        val selection = "${ContactsContract.Contacts._ID} = ?"
        val args = arrayOf(contactId.toString())
        readContactHeader(
            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                projection,
                selection,
                args,
                null,
            ),
        )?.let { return it }
        return softValue("invisible contact header failed", null) {
            readContactHeader(
                context.contentResolver.query(
                    invisibleDirectoryUri(ContactsContract.Contacts.CONTENT_URI),
                    projection,
                    selection,
                    args,
                    null,
                ),
            )?.copy(invisible = true)
        }
    }

    private fun readContactHeader(cursor: Cursor?): ContactHeader? = cursor?.use {
        if (!it.moveToFirst()) return@use null
        val photoUri = it.stringOrNull(ContactsContract.Contacts.PHOTO_URI)
            ?.takeIf { value -> value.isNotBlank() }
            ?: it.stringOrNull(ContactsContract.Contacts.PHOTO_THUMBNAIL_URI)
                ?.takeIf { value -> value.isNotBlank() }
        ContactHeader(
            name = it.stringOrNull(ContactsContract.Contacts.DISPLAY_NAME)?.trim().orEmpty(),
            photoUri = photoUri,
        )
    }

    private fun queryRawContactName(rawId: Long): String? {
        val projection = arrayOf(ContactsContract.RawContacts._ID, RAW_DISPLAY_NAME)
        return softValue("raw contact header failed", null) {
            context.contentResolver.query(
                ContactsContract.RawContacts.CONTENT_URI,
                projection,
                "${ContactsContract.RawContacts._ID} = ?",
                arrayOf(rawId.toString()),
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val idCol = cursor.getColumnIndex(ContactsContract.RawContacts._ID)
                val nameCol = cursor.getColumnIndex(RAW_DISPLAY_NAME)
                if (idCol < 0 || nameCol < 0 || cursor.isNull(nameCol)) return@use null
                cursor.getString(nameCol)?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
    }

    private fun queryRawPhoneDetails(rawId: Long): List<ContactPhone> {
        val phones = ArrayList<ContactPhone>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
        )
        context.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            projection,
            "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(rawId.toString(), ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE),
            "${ContactsContract.Data._ID} ASC",
        )?.use { cursor ->
            val numberCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val typeCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
            val labelCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)
            if (numberCol < 0) return@use
            while (cursor.moveToNext()) {
                val number = cursor.getString(numberCol)?.trim().orEmpty()
                if (number.isEmpty()) continue
                val type = if (typeCol >= 0 && !cursor.isNull(typeCol)) {
                    cursor.getInt(typeCol)
                } else {
                    ContactsContract.CommonDataKinds.Phone.TYPE_OTHER
                }
                val label = if (labelCol >= 0 && !cursor.isNull(labelCol)) {
                    cursor.getString(labelCol)?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
                phones += ContactPhone(
                    number = number,
                    normalized = ContactNormalizer.normalizeNumber(number),
                    type = type,
                    typeLabel = label,
                )
            }
        }
        return phones.distinctBy { it.normalized.ifEmpty { it.number } }
    }

    private fun queryRawValues(rawId: Long, valueColumn: String, mimeType: String): List<String> {
        val values = ArrayList<String>()
        context.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(valueColumn),
            "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(rawId.toString(), mimeType),
            "${ContactsContract.Data._ID} ASC",
        )?.use { cursor ->
            val column = cursor.getColumnIndex(valueColumn)
            if (column < 0) return@use
            while (cursor.moveToNext()) {
                val value = cursor.getString(column)?.trim().orEmpty()
                if (value.isNotEmpty()) values += value
            }
        }
        return values.distinct()
    }

    /**
     * Every stored phone row of [contactId] in row id order (`_ID` ascending), duplicate digit
     * forms collapsed. No three-number cap: the Contact card lists all of them, and this order is
     * what the spoken 1-based phone index refers to.
     */
    private fun queryDetailPhones(contactId: Long, invisiblePreferred: Boolean): List<ContactPhone> {
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
        )
        val selection = "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?"
        val args = arrayOf(contactId.toString())
        if (invisiblePreferred) {
            val hidden = softValue("invisible detail phone query failed", emptyList()) {
                readDetailPhones(
                    invisibleDirectoryUri(ContactsContract.CommonDataKinds.Phone.CONTENT_URI),
                    projection,
                    selection,
                    args,
                )
            }
            if (hidden.isNotEmpty()) return hidden
        }
        return readDetailPhones(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            selection,
            args,
        )
    }

    private fun readDetailPhones(
        uri: Uri,
        projection: Array<String>,
        selection: String,
        args: Array<String>,
    ): List<ContactPhone> {
        val phones = ArrayList<ContactPhone>()
        context.contentResolver.query(
            uri,
            projection,
            selection,
            args,
            "${ContactsContract.CommonDataKinds.Phone._ID} ASC",
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val number = cursor.stringOrNull(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    ?.trim().orEmpty()
                if (number.isEmpty()) continue
                phones += ContactPhone(
                    number = number,
                    normalized = ContactNormalizer.normalizeNumber(number),
                    type = cursor.intOr(
                        ContactsContract.CommonDataKinds.Phone.TYPE,
                        ContactsContract.CommonDataKinds.Phone.TYPE_OTHER,
                    ),
                    typeLabel = cursor.stringOrNull(ContactsContract.CommonDataKinds.Phone.LABEL)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() },
                )
            }
        }
        return phones.distinctBy { it.normalized.ifEmpty { it.number } }
    }

    private data class DetailSection(
        val uri: Uri,
        val valueColumn: String,
        val contactIdColumn: String,
        val mimeType: String? = null,
    )

    /**
     * Non-empty trimmed values of [DetailSection.valueColumn] stored under [contactId] for one data
     * kind (addresses, emails, notes), deduplicated while preserving deterministic row id (`_ID`)
     * order. [DetailSection.mimeType] narrows a shared table (notes live in `ContactsContract.Data`)
     * to one data kind. [invisiblePreferred] reads the invisible directory first, and
     * [allowInvisibleFallback] allows a second directory-scoped read when the visible query is
     * empty (search results may originate from that directory).
     */
    private fun queryDetailValues(
        contactId: Long,
        section: DetailSection,
        invisiblePreferred: Boolean = false,
        allowInvisibleFallback: Boolean = false,
    ): List<String> {
        val selection = if (section.mimeType == null) {
            "${section.contactIdColumn} = ?"
        } else {
            "${section.contactIdColumn} = ? AND ${ContactsContract.Data.MIMETYPE} = ?"
        }
        val args = if (section.mimeType == null) {
            arrayOf(contactId.toString())
        } else {
            arrayOf(contactId.toString(), section.mimeType)
        }
        val projection = arrayOf(section.valueColumn)
        if (invisiblePreferred) {
            val hidden = softValue("invisible detail section query failed", emptyList()) {
                readDetailValues(
                    invisibleDirectoryUri(section.uri),
                    projection,
                    selection,
                    args,
                    section.valueColumn,
                )
            }
            if (hidden.isNotEmpty()) return hidden
        }
        val values = readDetailValues(section.uri, projection, selection, args, section.valueColumn)
        if (values.isNotEmpty() || invisiblePreferred || !allowInvisibleFallback) return values
        return softValue("invisible section query failed", emptyList()) {
            readDetailValues(
                invisibleDirectoryUri(section.uri),
                projection,
                selection,
                args,
                section.valueColumn,
            )
        }
    }

    private fun readDetailValues(
        uri: Uri,
        projection: Array<String>,
        selection: String,
        args: Array<String>,
        valueColumn: String,
    ): List<String> {
        val values = ArrayList<String>()
        context.contentResolver.query(
            uri,
            projection,
            selection,
            args,
            "${ContactsContract.Data._ID} ASC",
        )?.use { cursor ->
            val column = cursor.getColumnIndex(valueColumn)
            if (column < 0) return@use
            while (cursor.moveToNext()) {
                val value = cursor.getString(column)?.trim().orEmpty()
                if (value.isNotEmpty()) values += value
            }
        }
        return values.distinct()
    }

    /**
     * Adds postal rows per contact (one query per contact, only when the caller asked for
     * addresses). The first formatted address goes into [Contact.address] for navigation and every
     * formatted address fills [Contact.addresses].
     */
    private fun attachAddresses(contacts: List<Contact>): List<Contact> {
        if (contacts.isEmpty()) return contacts
        return contacts.map { contact ->
            val addresses = softValue("address lookup failed", emptyList()) {
                if (isRawId(contact.id)) {
                    queryRawValues(
                        RAW_ID_BASE - contact.id,
                        ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS,
                        ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE,
                    )
                } else {
                    queryDetailValues(
                        contact.id,
                        DetailSection(
                            ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_URI,
                            ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS,
                            ContactsContract.CommonDataKinds.StructuredPostal.CONTACT_ID,
                        ),
                        allowInvisibleFallback = true,
                    )
                }
            }
            contact.copy(address = addresses.firstOrNull(), addresses = addresses)
        }
    }

    private fun isRawId(contactId: Long): Boolean = contactId <= RAW_ID_BASE

    private fun Cursor.stringOrNull(column: String): String? {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getString(index) else null
    }

    private fun Cursor.intOr(column: String, fallback: Int): Int {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getInt(index) else fallback
    }

    private data class ContactHeader(
        val name: String,
        val photoUri: String?,
        val invisible: Boolean = false,
    )

    private companion object {
        const val TAG = "ContactsProvider"
    }
}

/**
 * Stable reason for a missing `READ_CONTACTS` grant. The tool contributor maps it to an honest
 * `permission_denied` result; it must never escape as an unhandled exception.
 */
class ContactsAccessDenied : SecurityException("contacts_permission_denied")
