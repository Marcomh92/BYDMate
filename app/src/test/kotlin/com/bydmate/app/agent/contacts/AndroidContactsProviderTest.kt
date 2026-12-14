package com.bydmate.app.agent.contacts

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.Locale

/**
 * Pins [AndroidContactsProvider] against a stubbed phone book: the permission gate, duplicate
 * collapsing, the three-number mobile-first cap, reordered-name lookup, the BUG-003 ё-fold, the
 * postal address seam, and the empty-query guard. The fake honours the query's selection string
 * — a folded `REPLACE(...) LIKE` clause matches against the folded display name, a plain
 * `DISPLAY_NAME LIKE` matches the raw one — so a prefilter regression that filters "Артём" out
 * for an е-query fails here instead of being masked by an answer-all-rows stub. Ordering stays
 * the ranker's job.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AndroidContactsProviderTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var phones: FakePhonesProvider
    private lateinit var provider: AndroidContactsProvider

    @Before
    fun setup() {
        phones = FakePhonesProvider()
        ShadowContentResolver.registerProviderInternal("com.android.contacts", phones)
        provider = AndroidContactsProvider(app)
    }

    private fun row(
        id: Long,
        name: String,
        number: String,
        type: Int = Phone.TYPE_MOBILE,
        label: String? = null,
    ): Array<Any?> = arrayOf(id, name, number, type, label)

    private fun grantContacts() {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
    }

    @Test fun `missing READ_CONTACTS grant fails with ContactsAccessDenied`() = runTest {
        val result = provider.search("маша")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is ContactsAccessDenied)
    }

    @Test fun `blank queries return empty without touching the resolver`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))

        assertEquals(emptyList<Contact>(), provider.search("").getOrThrow())
        assertEquals(emptyList<Contact>(), provider.search("   ").getOrThrow())
        assertEquals(0, phones.queryCalls)
    }

    // Two rows spelling the same digits differently are one number, not two options.
    @Test fun `duplicate numbers collapse to one`() = runTest {
        grantContacts()
        phones.rows = listOf(
            row(1L, "Маша", "+79161234567", Phone.TYPE_MOBILE),
            row(1L, "Маша", "8 916 123-45-67", Phone.TYPE_HOME),
        )

        val result = provider.search("маша")

        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrThrow().single().phones.size)
    }

    @Test fun `five numbers cap at three with mobile first`() = runTest {
        grantContacts()
        phones.rows = listOf(
            row(1L, "Маша", "+79160000001", Phone.TYPE_HOME),
            row(1L, "Маша", "+79160000002", Phone.TYPE_WORK),
            row(1L, "Маша", "+79160000003", Phone.TYPE_MAIN),
            row(1L, "Маша", "+79160000004", Phone.TYPE_CUSTOM, "дача"),
            row(1L, "Маша", "+79160000005", Phone.TYPE_MOBILE),
        )

        val result = provider.search("маша")
        val found = result.getOrThrow().single()

        assertEquals(3, found.phones.size)
        assertEquals(Phone.TYPE_MOBILE, found.phones.first().type)
    }

    // Stored "Имя Фамилия", asked "Фамилия Имя": the wide prefilter fetches both words and the
    // ranker orders them, so the contact is still found.
    @Test fun `reordered surname-first query finds the stored name-first contact`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша Иванова", "+79161234567", Phone.TYPE_MOBILE))

        val result = provider.search("иванова маша")
        val found = result.getOrThrow()

        assertEquals(listOf("Маша Иванова"), found.map { it.name })
    }

    // BUG-003 regression: the folded prefilter must let "Артём" through for an е-query,
    // and the folded ranker then matches it. Against the pre-fix plain-DISPLAY_NAME selection
    // this row never reaches the ranker and the search comes back empty.
    @Test fun `yo-stored contact is found by a ye query`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Артём", "+79161234567", Phone.TYPE_MOBILE))

        val result = provider.search("артём")
        val found = result.getOrThrow()

        assertEquals(listOf("Артём"), found.map { it.name })
        // The prefilter must agree with the ranker: the column expression folds ё, and the
        // arguments it is compared against are already lowercase.
        val selection = phones.lastSelection.orEmpty()
        assertTrue("prefilter must fold the column: $selection", selection.contains("REPLACE("))
        assertTrue("prefilter must read the display name: $selection", selection.contains(Phone.DISPLAY_NAME))
        for (arg in phones.lastSelectionArgs) {
            assertEquals("prefilter arg must be lowercase: $arg", arg.lowercase(Locale.ROOT), arg)
        }
    }

    @Test fun `ye-stored contact is found by a yo query`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Артем", "+79161234567", Phone.TYPE_MOBILE))

        val result = provider.search("артём")
        val found = result.getOrThrow()

        assertEquals(listOf("Артем"), found.map { it.name })
    }

    @Test fun `address lookup attaches the stored postal address`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша Иванова", "+79161234567", Phone.TYPE_MOBILE))
        phones.addresses = mapOf(1L to "Москва, ул. Ленина, 12")

        val found = provider.search("маша", includeAddresses = true).getOrThrow()

        assertEquals("Москва, ул. Ленина, 12", found.single().address)
        assertEquals(1, phones.postalQueries)
    }

    @Test fun `a contact without a postal row keeps a null address`() = runTest {
        grantContacts()
        phones.rows = listOf(
            row(1L, "Маша Иванова", "+79161234561", Phone.TYPE_MOBILE),
            row(2L, "Маша Петрова", "+79161234562", Phone.TYPE_MOBILE),
        )
        phones.addresses = mapOf(1L to "Москва, ул. Ленина, 12")

        val found = provider.search("маша", includeAddresses = true).getOrThrow()
            .associateBy { it.id }

        assertEquals("Москва, ул. Ленина, 12", found.getValue(1L).address)
        assertNull(found.getValue(2L).address)
    }

    @Test fun `address lookup costs one extra query per returned contact`() = runTest {
        grantContacts()
        phones.rows = listOf(
            row(1L, "Маша Иванова", "+79161234561", Phone.TYPE_MOBILE),
            row(2L, "Маша Петрова", "+79161234562", Phone.TYPE_MOBILE),
        )
        phones.addresses = mapOf(1L to "Москва, ул. Ленина, 12", 2L to "Москва, ул. Пушкина, 1")

        provider.search("маша", includeAddresses = true)
        assertEquals(2, phones.postalQueries)

        phones.postalQueries = 0
        provider.search("маша", includeAddresses = false)
        assertEquals(0, phones.postalQueries)
    }

    private class FakePhonesProvider(
        var rows: List<Array<Any?>> = emptyList(),
        var addresses: Map<Long, String> = emptyMap(),
    ) : ContentProvider() {
        var queryCalls = 0
        var postalQueries = 0
        var lastSelection: String? = null
        var lastSelectionArgs: List<String> = emptyList()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queryCalls++
            if (uri.toString().startsWith(StructuredPostal.CONTENT_URI.toString())) {
                return postalCursor(selectionArgs)
            }
            lastSelection = selection
            lastSelectionArgs = selectionArgs?.toList().orEmpty()
            val cursor = MatrixCursor(
                arrayOf(
                    Phone.CONTACT_ID,
                    Phone.DISPLAY_NAME,
                    Phone.NUMBER,
                    Phone.TYPE,
                    Phone.LABEL,
                ),
            )
            rows.filter { matches(selection, selectionArgs, it) }.forEach(cursor::addRow)
            return cursor
        }

        private fun postalCursor(selectionArgs: Array<out String>?): Cursor {
            postalQueries++
            val cursor = MatrixCursor(arrayOf(StructuredPostal.FORMATTED_ADDRESS))
            selectionArgs?.firstOrNull()?.toLongOrNull()?.let { addresses[it] }?.let {
                cursor.addRow(arrayOf<Any?>(it))
            }
            return cursor
        }

        /**
         * Applies the query's selection the way the wide SQL prefilter would: every `LIKE`
         * argument must match either the display name or the digits. A folded
         * `REPLACE(...) LIKE` clause matches against the folded name; a plain `DISPLAY_NAME
         * LIKE` matches the raw one — that distinction is what catches a prefilter that
         * forgot the fold. Case is folded on both sides (Kotlin's Unicode-aware containment,
         * wider than SQLite's ASCII-only `LIKE`, which only matters for rows the tests never
         * build); `ё` folding follows the selection string exactly. A blank selection matches
         * nothing: the provider always builds a WHERE clause, so a blank one means the
         * prefilter was dropped and must fail loudly instead of silently returning all rows.
         */
        private fun matches(selection: String?, args: Array<out String>?, row: Array<Any?>): Boolean {
            if (selection.isNullOrBlank() || args.isNullOrEmpty()) return false
            val name = (row[1] as? String).orEmpty()
            val number = (row[2] as? String).orEmpty()
            val candidate = if (selection.contains("REPLACE")) {
                name.replace('ё', 'е').replace('Ё', 'Е')
            } else {
                name
            }
            val digits = number.filter { it.isDigit() }
            return args.any { arg ->
                val pattern = likePattern(arg)
                candidate.contains(pattern, ignoreCase = true) ||
                    (pattern.isNotEmpty() && pattern.all { it.isDigit() } && digits.contains(pattern))
            }
        }

        /**
         * Turns a `%…%` `LIKE` argument back into a literal: strips the wrapping wildcards and
         * resolves the backslash escapes production's `escapeLike` added.
         */
        private fun likePattern(arg: String): String {
            var body = arg
            if (body.startsWith("%")) body = body.drop(1)
            if (body.endsWith("%")) body = body.dropLast(1)
            val out = StringBuilder(body.length)
            var i = 0
            while (i < body.length) {
                val char = body[i]
                if (char == '\\' && i + 1 < body.length) {
                    out.append(body[i + 1])
                    i += 2
                } else {
                    out.append(body[i])
                    i++
                }
            }
            return out.toString()
        }

        override fun getType(uri: Uri): String? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }
}
