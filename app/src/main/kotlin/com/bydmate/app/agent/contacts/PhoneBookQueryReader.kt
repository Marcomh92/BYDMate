package com.bydmate.app.agent.contacts

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Raw-contact fallback ids are encoded as [RAW_ID_BASE] - rawContactId (always <= base). */
internal const val RAW_ID_BASE = -1_000_000_000_000L

/** Cursor-read cap per query; bounds the unfiltered phone snapshot and raw scans. */
internal const val MAX_ROWS_PER_QUERY = 2_000

/** Hidden RawContacts column: the public SDK exposes no display-name constant for it. */
internal const val RAW_DISPLAY_NAME = "display_name"

/** Runs a provider cursor block, rethrowing cancellation and logging only the exception class. */
internal fun <T> softValue(label: String, fallback: T, block: () -> T): T {
    val result = runCatching(block)
    val error = result.exceptionOrNull()
    if (error is CancellationException) throw error
    if (error != null) Log.w("ContactsProvider", "$label: ${error.javaClass.simpleName}")
    return result.getOrDefault(fallback)
}

/** Adds the local invisible-directory selection parameter to [uri]. */
internal fun invisibleDirectoryUri(uri: Uri): Uri = uri.buildUpon()
    .appendQueryParameter(
        ContactsContract.DIRECTORY_PARAM_KEY,
        ContactsContract.Directory.LOCAL_INVISIBLE.toString(),
    )
    .build()

private fun escapeLike(value: String): String {
    val out = StringBuilder(value.length)
    for (char in value) {
        if (char == '%' || char == '_' || char == '\\') out.append('\\')
        out.append(char)
    }
    return out.toString()
}

/**
 * Bounded phone-table reads and fallback layers for [AndroidContactsProvider].
 *
 * The filtered prefilter is provider-limited to [QUERY_LIMIT] rows; when SQLite `LIKE` misses or
 * an empty ranking needs a second look, [queryAllPhones] reads an unfiltered snapshot capped at
 * [FALLBACK_QUERY_LIMIT] projected rows / [MAX_ROWS_PER_QUERY] cursor rows per visible and
 * invisible table (effective cap is twice the row cap), then the raw-contact fallback runs only
 * when the aggregate tables were empty. Logs carry counts/exception classes only, never contact
 * values. Callers keep cancellation checkpoints between queries.
 */
internal class PhoneBookQueryReader(
    private val context: Context,
) {
    suspend fun queryPhones(needle: String): List<Contact> {
        val (selection, args) = buildSelection(needle)
        return queryPhoneContacts(
            PhoneQuery(
                selection = selection,
                args = args,
                limit = QUERY_LIMIT,
                label = "phone",
                softVisible = false,
                includeRawFallback = true,
            ),
        )
    }

    /**
     * Bounded unfiltered snapshot for SQLite `LIKE` misses (non-ASCII needles) or empty rankings.
     * Raw rows are skipped because [queryPhones] covers them when both aggregate tables are empty.
     */
    suspend fun queryAllPhones(): List<Contact> = queryPhoneContacts(
        PhoneQuery(
            selection = null,
            args = null,
            limit = FALLBACK_QUERY_LIMIT,
            label = "all phone",
            softVisible = true,
            includeRawFallback = false,
        ),
    )

    private suspend fun queryPhoneContacts(request: PhoneQuery): List<Contact> {
        currentCoroutineContext().ensureActive()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
        )
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI.buildUpon()
            .appendQueryParameter(QUERY_LIMIT_PARAM, request.limit.toString())
            .build()
        val grouped = LinkedHashMap<Long, MutableList<ContactPhone>>()
        val names = HashMap<Long, String>()
        val visibleQuery: () -> Unit = {
            context.contentResolver.query(uri, projection, request.selection, request.args, null)
                ?.use { cursor -> readRows(cursor, grouped, names) }
        }
        if (request.softVisible) {
            softValue("${request.label} query failed", Unit, visibleQuery)
        } else {
            visibleQuery()
        }
        currentCoroutineContext().ensureActive()
        softValue("invisible ${request.label} query failed", Unit) {
            context.contentResolver.query(
                invisibleDirectoryUri(uri),
                projection,
                request.selection,
                request.args,
                null,
            )?.use { cursor -> readRows(cursor, grouped, names) }
        }
        currentCoroutineContext().ensureActive()
        if (request.includeRawFallback && grouped.isEmpty()) queryRawPhones(grouped, names)
        return grouped.map { (id, phones) ->
            Contact(
                id = id,
                name = names[id].orEmpty(),
                phones = prioritize(phones),
            )
        }
    }

    /** Raw-contact fallback when no visible/invisible aggregate phone rows exist. */
    private fun queryRawPhones(
        grouped: MutableMap<Long, MutableList<ContactPhone>>,
        names: MutableMap<Long, String>,
    ) {
        val rawNames = readRawNames()
        if (rawNames.isEmpty()) return
        readRawPhoneRows(rawNames, grouped, names)
    }

    private fun readRawNames(): Map<Long, String> {
        val rawNames = HashMap<Long, String>()
        softValue("raw contact name query failed", Unit) {
            context.contentResolver.query(
                ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(ContactsContract.RawContacts._ID, RAW_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(ContactsContract.RawContacts._ID)
                val nameCol = cursor.getColumnIndex(RAW_DISPLAY_NAME)
                if (idCol >= 0 && nameCol >= 0) {
                    var rows = 0
                    while (rows < MAX_ROWS_PER_QUERY && cursor.moveToNext()) {
                        rows++
                        val name = if (cursor.isNull(nameCol)) "" else cursor.getString(nameCol)?.trim().orEmpty()
                        if (!cursor.isNull(idCol) && name.isNotEmpty()) {
                            rawNames[cursor.getLong(idCol)] = name
                        }
                    }
                }
            }
        }
        return rawNames
    }

    private fun readRawPhoneRows(
        rawNames: Map<Long, String>,
        grouped: MutableMap<Long, MutableList<ContactPhone>>,
        names: MutableMap<Long, String>,
    ) {
        val projection = arrayOf(
            ContactsContract.Data.RAW_CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
        )
        softValue("raw contact phone query failed", Unit) {
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                projection,
                "${ContactsContract.Data.MIMETYPE} = ?",
                arrayOf(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE),
                "${ContactsContract.Data._ID} ASC",
            )?.use { cursor ->
                val rawCol = cursor.getColumnIndex(ContactsContract.Data.RAW_CONTACT_ID)
                val numberCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val typeCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
                val labelCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)
                if (rawCol >= 0 && numberCol >= 0) {
                    val columns = RawPhoneColumns(rawCol, numberCol, typeCol, labelCol)
                    var rows = 0
                    while (rows < MAX_ROWS_PER_QUERY && cursor.moveToNext()) {
                        rows++
                        if (!cursor.isNull(rawCol) && !cursor.isNull(numberCol)) {
                            addRawPhoneRow(cursor, columns, rawNames, grouped, names)
                        }
                    }
                }
            }
        }
    }

    private data class RawPhoneColumns(
        val rawCol: Int,
        val numberCol: Int,
        val typeCol: Int,
        val labelCol: Int,
    )

    private fun addRawPhoneRow(
        cursor: Cursor,
        columns: RawPhoneColumns,
        rawNames: Map<Long, String>,
        grouped: MutableMap<Long, MutableList<ContactPhone>>,
        names: MutableMap<Long, String>,
    ) {
        val rawId = cursor.getLong(columns.rawCol)
        val name = rawNames[rawId] ?: return
        val number = cursor.getString(columns.numberCol)?.trim().orEmpty()
        if (number.isEmpty()) return
        val id = RAW_ID_BASE - rawId
        names.putIfAbsent(id, name)
        val type = if (columns.typeCol >= 0 && !cursor.isNull(columns.typeCol)) {
            cursor.getInt(columns.typeCol)
        } else {
            ContactsContract.CommonDataKinds.Phone.TYPE_OTHER
        }
        val label = if (columns.labelCol >= 0 && !cursor.isNull(columns.labelCol)) {
            cursor.getString(columns.labelCol)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        grouped.getOrPut(id) { ArrayList() } += ContactPhone(
            number = number,
            normalized = ContactNormalizer.normalizeNumber(number),
            type = type,
            typeLabel = label,
        )
    }

    /**
     * Builds the wide prefilter: one `LIKE` per query word so a reordered name still prefetches
     * (the ranker orders them), plus a digit fragment against `NORMALIZED_NUMBER` — the provider's
     * canonical digit form, separator-proof — with `NUMBER` as the fallback for rows where that
     * column is empty.
     *
     * `LIKE` has no locale-aware fold, so the Russian yo letter is folded to its ye counterpart on
     * the column itself: the prefilter and [ContactNormalizer.rank] must agree, or a contact stored
     * with the yo letter never reaches the ranker for a query typed with the ye letter (BUG-003).
     * The expression only disables the index, which a leading `%` already did.
     */
    private fun buildSelection(needle: String): Pair<String, Array<String>> {
        val nameExpr = "REPLACE(REPLACE(" +
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME},'ё','е'),'Ё','Е')"
        val digits = needle.filter { it.isDigit() }
        val where = ArrayList<String>()
        val args = ArrayList<String>()
        for (word in needle.split(" ").filter { it.length >= MIN_WORD_CHARS }.take(MAX_QUERY_WORDS)) {
            where += "$nameExpr LIKE ? ESCAPE '\\'"
            args += "%${escapeLike(word)}%"
        }
        if (digits.length >= MIN_QUERY_DIGITS) {
            where += "(" +
                "${ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER} LIKE ? ESCAPE '\\' OR " +
                "${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ? ESCAPE '\\'" +
                ")"
            args += "%$digits%"
            args += "%$digits%"
        }
        if (where.isEmpty()) {
            where += "$nameExpr LIKE ? ESCAPE '\\'"
            args += "%${escapeLike(needle)}%"
        }
        return where.joinToString(" OR ") to args.toTypedArray()
    }

    private fun readRows(
        cursor: Cursor,
        grouped: MutableMap<Long, MutableList<ContactPhone>>,
        names: MutableMap<Long, String>,
    ) {
        val idCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
        val nameCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
        val numberCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
        val typeCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
        val labelCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)
        var rows = 0
        while (rows < MAX_ROWS_PER_QUERY && cursor.moveToNext()) {
            rows++
            val id = cursor.getLong(idCol)
            val name = cursor.getString(nameCol)?.trim().orEmpty()
            val number = cursor.getString(numberCol)?.trim().orEmpty()
            if (name.isNotEmpty() && number.isNotEmpty()) {
                names.putIfAbsent(id, name)
                grouped.getOrPut(id) { ArrayList() } += ContactPhone(
                    number = number,
                    normalized = ContactNormalizer.normalizeNumber(number),
                    type = cursor.getInt(typeCol),
                    typeLabel = cursor.getString(labelCol),
                )
            }
        }
    }

    /** Mobile-ish numbers first, capped at three per contact. */
    private fun prioritize(phones: List<ContactPhone>): List<ContactPhone> =
        (phones.filter { it.type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE } +
            phones.filter { it.type != ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE })
            .distinctBy { it.normalized.ifEmpty { it.number } }
            .take(MAX_PHONES)

    private class PhoneQuery(
        val selection: String?,
        val args: Array<String>?,
        val limit: Int,
        val label: String,
        val softVisible: Boolean,
        val includeRawFallback: Boolean,
    )

    private companion object {
        const val MAX_PHONES = 3
        const val MIN_QUERY_DIGITS = 2
        const val MIN_WORD_CHARS = 2
        const val MAX_QUERY_WORDS = 4

        /** Provider-side limit for the filtered prefilter so a one-character query cannot read the whole phone book. */
        const val QUERY_LIMIT = 200

        /**
         * Provider-side per-query limit for the unfiltered snapshot. Visible and invisible tables
         * can each contribute up to [MAX_ROWS_PER_QUERY] rows, so the effective bound is twice the
         * cap for the aggregate path; a phone book larger than that is unordered by the provider.
         */
        const val FALLBACK_QUERY_LIMIT = 2_000
        const val QUERY_LIMIT_PARAM = "limit"
    }
}
