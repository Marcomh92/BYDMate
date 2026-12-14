package com.bydmate.app.agent.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [ContactsProvider] over the on-device phone book (`ContactsContract`).
 *
 * Runs on the IO dispatcher with every cursor closed in `use`. The SQL prefilter is deliberately
 * wide — one `LIKE` per query word plus a digit fragment against both `NORMALIZED_NUMBER` and
 * `NUMBER`, capped by a provider-side limit — and [ContactNormalizer.rank] decides the order, so a
 * reordered name ("иванова маша") still reaches the ranker. A missing `READ_CONTACTS` grant
 * returns [Result.failure] with a [ContactsAccessDenied] reason instead of throwing out of the
 * tool. Its own logs carry counts only; contact args and results are additionally redacted in the
 * agent trace.
 */
@Singleton
class AndroidContactsProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : ContactsProvider {

    override suspend fun search(
        query: String,
        limit: Int,
        includeAddresses: Boolean,
    ): Result<List<Contact>> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return Result.failure(ContactsAccessDenied())
        }
        val needle = ContactNormalizer.normalizeQuery(query)
        if (needle.isEmpty()) return Result.success(emptyList())
        return withContext(Dispatchers.IO) {
            val result = runCatching {
                val matches = queryPhones(needle)
                val ranked = ContactNormalizer.rank(matches, needle).take(limit.coerceAtLeast(1))
                // Postal addresses cost one extra provider query per contact: only the callers
                // that read them (address lookup) pay for them.
                if (includeAddresses) attachAddresses(ranked) else ranked
            }
            val error = result.exceptionOrNull()
            if (error is CancellationException) throw error
            error?.let { Log.w(TAG, "contacts search failed: ${it.javaClass.simpleName}") }
            result
        }
    }

    private fun queryPhones(needle: String): List<Contact> {
        val (selection, args) = buildSelection(needle)
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL,
        )
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI.buildUpon()
            .appendQueryParameter(QUERY_LIMIT_PARAM, QUERY_LIMIT.toString())
            .build()
        val grouped = LinkedHashMap<Long, MutableList<ContactPhone>>()
        val names = HashMap<Long, String>()
        context.contentResolver.query(uri, projection, selection, args, null)
            ?.use { cursor -> readRows(cursor, grouped, names) }
        return grouped.map { (id, phones) ->
            Contact(
                id = id,
                name = names[id].orEmpty(),
                phones = prioritize(phones),
            )
        }
    }

    /**
     * Builds the wide prefilter: one `LIKE` per query word so a reordered name still prefetches
     * (the ranker orders them), plus a digit fragment against `NORMALIZED_NUMBER` — the provider's
     * canonical digit form, separator-proof — with `NUMBER` as the fallback for rows where that
     * column is empty.
     *
     * `LIKE` has no locale-aware fold, so "ё" is folded on the column itself: the prefilter and
     * [ContactNormalizer.rank] must agree, or a contact stored as "Артём" never reaches the ranker
     * for a query typed without "ё" (BUG-003). The expression only disables the index, which a
     * leading `%` already did.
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
        while (cursor.moveToNext()) {
            val id = cursor.getLong(idCol)
            val name = cursor.getString(nameCol)?.trim().orEmpty()
            val number = cursor.getString(numberCol)?.trim().orEmpty()
            if (name.isEmpty() || number.isEmpty()) continue
            names.putIfAbsent(id, name)
            grouped.getOrPut(id) { ArrayList() } += ContactPhone(
                number = number,
                normalized = ContactNormalizer.normalizeNumber(number),
                type = cursor.getInt(typeCol),
                typeLabel = cursor.getString(labelCol),
            )
        }
    }

    /** Mobile-ish numbers first, capped at three per contact. */
    private fun prioritize(phones: List<ContactPhone>): List<ContactPhone> =
        (phones.filter { it.type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE } +
            phones.filter { it.type != ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE })
            .distinctBy { it.normalized.ifEmpty { it.number } }
            .take(MAX_PHONES)

    /**
     * Adds the first postal row per contact. Address lookup needs one query per contact, so it
     * runs only for the already-limited final list — and only when the caller asked for addresses.
     */
    private fun attachAddresses(contacts: List<Contact>): List<Contact> {
        if (contacts.isEmpty()) return contacts
        return contacts.map { contact ->
            contact.copy(address = queryAddress(contact.id))
        }
    }

    private fun queryAddress(contactId: Long): String? = runCatching {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS),
            "${ContactsContract.CommonDataKinds.StructuredPostal.CONTACT_ID} = ?",
            arrayOf(contactId.toString()),
            null,
        )?.use { cursor ->
            val col = cursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS)
            while (cursor.moveToNext()) {
                val address = cursor.getString(col)?.trim()
                if (!address.isNullOrEmpty()) return address
            }
            null
        }
    }.getOrNull()

    private fun escapeLike(value: String): String {
        val out = StringBuilder(value.length)
        for (char in value) {
            if (char == '%' || char == '_' || char == '\\') out.append('\\')
            out.append(char)
        }
        return out.toString()
    }

    private companion object {
        const val TAG = "ContactsProvider"
        const val MAX_PHONES = 3
        const val MIN_QUERY_DIGITS = 2
        const val MIN_WORD_CHARS = 2
        const val MAX_QUERY_WORDS = 4

        /** Provider-side bound so a one-character query cannot read the whole phone book. */
        const val QUERY_LIMIT = 50
        const val QUERY_LIMIT_PARAM = "limit"
    }
}

/**
 * Stable reason for a missing `READ_CONTACTS` grant. The tool contributor maps it to an honest
 * `permission_denied` result; it must never escape as an unhandled exception.
 */
class ContactsAccessDenied : SecurityException("contacts_permission_denied")
