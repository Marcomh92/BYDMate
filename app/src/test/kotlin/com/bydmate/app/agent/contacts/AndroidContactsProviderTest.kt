package com.bydmate.app.agent.contacts

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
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
 * postal address seam, the empty-query guard, and the `details()` rich-data contract (every phone
 * uncapped in stored order, all addresses/emails, first note, photo URI with thumbnail fallback,
 * missing-id/missing-section handling). The fake honours the query's selection string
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
        // The gate runs before any provider query, including the unfiltered snapshot.
        assertEquals(0, phones.queryCalls)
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

    // The unfiltered snapshot (null selection, visible then invisible) must run BEFORE the
    // folded filtered prefilter, so the filtered query stays the last observable one; the
    // snapshot rescues Title-case Cyrillic rows the ASCII-only SQLite LIKE misses.
    @Test fun `unfiltered snapshot runs before the filtered prefilter for a non-ASCII query`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567", Phone.TYPE_MOBILE))

        val found = provider.search("маша").getOrThrow()

        assertEquals(listOf("Маша"), found.map { it.name })
        assertEquals(4, phones.phoneSelections.size)
        assertEquals(listOf(null, null), phones.phoneSelections.take(2))
        assertTrue(
            "filtered queries must come last: ${phones.phoneSelections}",
            phones.phoneSelections.drop(2).all { it.orEmpty().contains("REPLACE(") },
        )
        assertTrue(phones.lastSelection.orEmpty().contains("REPLACE("))
        for (arg in phones.lastSelectionArgs) {
            assertEquals("prefilter arg must be lowercase: $arg", arg.lowercase(Locale.ROOT), arg)
        }
    }

    @Test fun `upper-case yo query finds the Title-case stored contact through the snapshot`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Артём", "+79161234567", Phone.TYPE_MOBILE))

        val found = provider.search("АРТЁМ").getOrThrow()

        assertEquals(listOf("Артём"), found.map { it.name })
        assertTrue("snapshot queries must have run", phones.phoneSelections.any { it == null })
    }

    @Test fun `mixed-case yo query finds the lowercase ye-stored contact`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "артем", "+79161234567", Phone.TYPE_MOBILE))

        val found = provider.search("АрТёМ").getOrThrow()

        assertEquals(listOf("артем"), found.map { it.name })
    }

    // ASCII query, nothing ranks: the filtered queries run first, the raw lane runs once
    // (aggregates empty), then the unfiltered snapshot runs WITHOUT the raw lane a second time.
    @Test fun `empty ASCII ranking triggers the unfiltered snapshot without rerunning raw fallback`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567", Phone.TYPE_MOBILE))

        val found = provider.search("zebra").getOrThrow()

        assertEquals(emptyList<Contact>(), found)
        assertEquals(
            "filtered pair first, snapshot pair after: ${phones.phoneSelections}",
            listOf(false, false, true, true),
            phones.phoneSelections.map { it == null },
        )
        assertEquals("raw fallback runs only inside the filtered query", 1, phones.rawNameQueries)
    }

    // 200 fillers match one LIKE word as a substring but never rank (no full-name, prefix or
    // stem hit for the two-word query); the target sits past the filtered provider limit, so
    // only the bounded snapshot (limit 2000) can rescue it after the empty ranking.
    @Test fun `empty ASCII ranking falls back to the snapshot past the filtered provider limit`() = runTest {
        grantContacts()
        val fillers = (1..200).map { row(it.toLong(), "Xanna$it", "+79160000001") }
        phones.rows = fillers + listOf(row(201L, "Anna Smith", "+79161234567", Phone.TYPE_MOBILE))

        val found = provider.search("anna smith").getOrThrow()

        assertEquals(listOf("Anna Smith"), found.map { it.name })
        assertTrue("snapshot must have rescued the ranking", phones.phoneSelections.any { it == null })
    }

    // The snapshot reads at most MAX_ROWS_PER_QUERY cursor rows per table: a match beyond
    // the cap is unreachable even though it exists, and the search stays honest-empty.
    @Test fun `unfiltered snapshot stops at the per-query row cap`() = runTest {
        grantContacts()
        val fillers = (1..MAX_ROWS_PER_QUERY).map { row(it.toLong(), "Запас$it", "+79160000001") }
        phones.rows = fillers + listOf(row(MAX_ROWS_PER_QUERY + 1L, "Маша Последняя", "+79161234567", Phone.TYPE_MOBILE))

        val found = provider.search("маша").getOrThrow()

        assertEquals(emptyList<Contact>(), found)
        assertEquals(2_000, MAX_ROWS_PER_QUERY)
    }

    // Number-first search: the caller spells the number in canonical +7 form while the stored
    // display form uses the 8 trunk. The prefilter's NORMALIZED_NUMBER leg (simulated by the
    // fake via ContactNormalizer) must still fetch the row, and the ranker's phone-suffix tier
    // must keep it.
    @Test fun `canonical number search finds an 8-prefixed stored number`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "8 (916) 123-45-67"))

        val found = provider.search("+79161234567").getOrThrow()

        assertEquals(listOf("Маша"), found.map { it.name })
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

    @Test fun `details without READ_CONTACTS fails with ContactsAccessDenied before the resolver`() = runTest {
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))

        val result = provider.details(1L)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is ContactsAccessDenied)
        assertEquals(0, phones.queryCalls)
    }

    @Test fun `details for an unknown id returns success null`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))

        val result = provider.details(999L)

        assertTrue(result.isSuccess)
        assertNull(result.getOrThrow())
    }

    // The spoken phone index is defined only on details(): every stored number in stored
    // (_ID ASC) order. The same rows through search come back mobile-first and capped at three,
    // so the second entry names a different number — an index verified against search would
    // dial the wrong number.
    @Test fun `details returns every phone uncapped in stored order while search caps mobile-first`() = runTest {
        grantContacts()
        phones.rows = listOf(
            row(1L, "Маша", "+79160000001", Phone.TYPE_HOME),
            row(1L, "Маша", "+79160000002", Phone.TYPE_WORK),
            row(1L, "Маша", "+79160000003", Phone.TYPE_CUSTOM, "дача"),
            row(1L, "Маша", "+79160000004", Phone.TYPE_MAIN),
            row(1L, "Маша", "+79160000005", Phone.TYPE_MOBILE),
        )

        val details = provider.details(1L).getOrThrow()
        val searched = provider.search("маша").getOrThrow().single()

        assertEquals(
            listOf("+79160000001", "+79160000002", "+79160000003", "+79160000004", "+79160000005"),
            details?.phones?.map { it.number },
        )
        assertEquals("+79160000002", details?.phones?.get(1)?.number)
        // The stored order above is only meaningful because the provider asks for it: the detail
        // phone query and every section-values query must request deterministic `_ID ASC`.
        assertEquals("${Phone._ID} ASC", phones.detailPhoneSortOrder)
        assertEquals(
            listOf("${ContactsContract.Data._ID} ASC", "${ContactsContract.Data._ID} ASC", "${ContactsContract.Data._ID} ASC"),
            phones.sectionSortOrders,
        )
        assertEquals(
            listOf("+79160000005", "+79160000001", "+79160000002"),
            searched.phones.map { it.number },
        )
    }

    @Test fun `details collapses duplicate digit forms and skips blank numbers keeping the first`() = runTest {
        grantContacts()
        phones.rows = listOf(
            // The provider only stores a label on custom-type rows.
            row(1L, "Маша", "+79161234567", Phone.TYPE_CUSTOM, "личный"),
            row(1L, "Маша", "8 916 123-45-67", Phone.TYPE_HOME),
            row(1L, "Маша", "", Phone.TYPE_WORK),
            row(1L, "Маша", "   ", Phone.TYPE_WORK),
            row(1L, "Маша", "+79161234568", Phone.TYPE_WORK),
        )

        val found = provider.details(1L).getOrThrow()

        assertEquals(2, found?.phones?.size)
        assertEquals("+79161234567", found?.phones?.first()?.number)
        assertEquals(Phone.TYPE_CUSTOM, found?.phones?.first()?.type)
        assertEquals("личный", found?.phones?.first()?.typeLabel)
        assertEquals("+79161234568", found?.phones?.last()?.number)
    }

    @Test fun `details trims custom phone labels and maps blank labels to null`() = runTest {
        grantContacts()
        phones.rows = listOf(
            row(1L, "Маша", "+79161234561", Phone.TYPE_CUSTOM, "  дача  "),
            row(1L, "Маша", "+79161234562", Phone.TYPE_HOME, "   "),
            row(1L, "Маша", "+79161234563", Phone.TYPE_MOBILE, null),
        )

        val found = provider.details(1L).getOrThrow()

        assertEquals(listOf("дача", null, null), found?.phones?.map { it.typeLabel })
        assertEquals(
            listOf(Phone.TYPE_CUSTOM, Phone.TYPE_HOME, Phone.TYPE_MOBILE),
            found?.phones?.map { it.type },
        )
    }

    @Test fun `details falls back to TYPE_OTHER when the stored phone type is null`() = runTest {
        grantContacts()
        phones.rows = listOf(arrayOf<Any?>(1L, "Маша", "+79161234567", null, null))

        val found = provider.details(1L).getOrThrow()

        assertEquals(Phone.TYPE_OTHER, found?.phones?.single()?.type)
    }

    @Test fun `details returns every address trimmed and deduplicated with address as the first`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.addressLists = mapOf(
            1L to listOf("  Москва, ул. Ленина, 12 ", "", "Москва, ул. Ленина, 12", "   ", "МО, г. Химки"),
        )

        val found = provider.details(1L).getOrThrow()

        assertEquals(listOf("Москва, ул. Ленина, 12", "МО, г. Химки"), found?.addresses)
        assertEquals("Москва, ул. Ленина, 12", found?.address)
        // The postal section is the first values query of loadDetails, in `_ID ASC` order.
        assertEquals("${ContactsContract.Data._ID} ASC", phones.sectionSortOrders.firstOrNull())
    }

    @Test fun `details returns every email trimmed and deduplicated skipping blanks`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.emails = mapOf(
            1L to listOf("  masha@example.com ", "masha@example.com", "", null, "second@example.com"),
        )

        val found = provider.details(1L).getOrThrow()

        assertEquals(listOf("masha@example.com", "second@example.com"), found?.emails)
    }

    @Test fun `details picks the first non-blank note trimmed`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.notes = mapOf(1L to listOf("", "   ", "  Первая заметка  ", "Вторая заметка"))

        val found = provider.details(1L).getOrThrow()

        assertEquals("Первая заметка", found?.note)
        // Notes share the Data table with phones/emails: without the MIME predicate, other
        // kinds' values could be read back as the note.
        assertTrue(
            "note query must filter by mimetype: ${phones.lastNoteSelection}",
            phones.lastNoteSelection.orEmpty().contains(ContactsContract.Data.MIMETYPE),
        )
        assertTrue(
            "note query must bind the note mimetype: ${phones.lastNoteSelectionArgs}",
            Note.CONTENT_ITEM_TYPE in phones.lastNoteSelectionArgs,
        )
    }

    @Test fun `details for a contact without stored sections returns empty lists and nulls`() = runTest {
        grantContacts()
        phones.headers = mapOf(1L to FakePhonesProvider.Header("Маша", null, null))

        val found = provider.details(1L).getOrThrow()

        assertEquals("Маша", found?.name)
        assertEquals(emptyList<ContactPhone>(), found?.phones)
        assertEquals(emptyList<String>(), found?.addresses)
        assertEquals(emptyList<String>(), found?.emails)
        assertNull(found?.address)
        assertNull(found?.note)
        assertNull(found?.photoUri)
    }

    @Test fun `details trims the header name and prefers the full photo URI over the thumbnail`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.headers = mapOf(
            1L to FakePhonesProvider.Header(
                "  Маша Иванова  ",
                "content://com.android.contacts/contacts/1/photo",
                "content://com.android.contacts/contacts/1/thumbnail",
            ),
        )

        val found = provider.details(1L).getOrThrow()

        assertEquals("Маша Иванова", found?.name)
        assertEquals("content://com.android.contacts/contacts/1/photo", found?.photoUri)
    }

    @Test fun `details falls back to the thumbnail URI when the full photo URI is blank`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.headers = mapOf(
            1L to FakePhonesProvider.Header(
                "Маша",
                "  ",
                "content://com.android.contacts/contacts/1/thumbnail",
            ),
        )

        val found = provider.details(1L).getOrThrow()

        assertEquals("content://com.android.contacts/contacts/1/thumbnail", found?.photoUri)
    }

    // Per-kind queries keyed by contact id: rows of one kind must never multiply or leak into
    // another contact's sections (the join this design avoided).
    @Test fun `details keeps other contacts sections out and does not multiply rows across kinds`() = runTest {
        grantContacts()
        phones.rows = listOf(
            row(1L, "Маша", "+79161234561", Phone.TYPE_MOBILE),
            row(2L, "Петя", "+79161234563", Phone.TYPE_MOBILE),
            row(1L, "Маша", "+79161234562", Phone.TYPE_HOME),
            row(2L, "Петя", "+79161234564", Phone.TYPE_HOME),
        )
        phones.emails = mapOf(
            1L to listOf("masha@example.com", "masha2@example.com"),
            2L to listOf("petya@example.com"),
        )
        phones.addressLists = mapOf(
            1L to listOf("Москва, ул. Ленина, 12", "МО, г. Химки"),
            2L to listOf("Казань, ул. Мира, 1"),
        )

        val found = provider.details(1L).getOrThrow()

        assertEquals(listOf("+79161234561", "+79161234562"), found?.phones?.map { it.number })
        assertEquals(listOf("masha@example.com", "masha2@example.com"), found?.emails)
        assertEquals(listOf("Москва, ул. Ленина, 12", "МО, г. Химки"), found?.addresses)
    }

    @Test fun `details returns failure instead of throwing when the provider query fails`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.injectedFailure = IllegalStateException("phone book unavailable")
        phones.failingUri = ContactsContract.Contacts.CONTENT_URI.toString()

        val result = provider.details(1L)
        val error = result.exceptionOrNull()

        assertTrue(result.isFailure)
        // The stable reason must stay the provider failure, never a misleading permission denial.
        assertTrue(
            "expected the injected IllegalStateException, got $error",
            error is IllegalStateException || error?.cause is IllegalStateException,
        )
        assertTrue(error !is ContactsAccessDenied)
    }

    @Test fun `search returns failure instead of throwing when the provider query fails`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.injectedFailure = IllegalStateException("phone book unavailable")
        phones.failingUri = Phone.CONTENT_URI.toString()

        val result = provider.search("маша")
        val error = result.exceptionOrNull()

        assertTrue(result.isFailure)
        assertTrue(
            "expected the injected IllegalStateException, got $error",
            error is IllegalStateException || error?.cause is IllegalStateException,
        )
        assertTrue(error !is ContactsAccessDenied)
    }

    // Cancellation must propagate, not be wrapped as a failure the contributor reports as a
    // false `permission_denied`/`search_failed`/`details_failed` during session stop. The postal
    // query runs after the header query, so this also proves a mid-load cancellation is honoured.
    @Test fun `details propagates cancellation instead of returning failure`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.injectedFailure = CancellationException("cancelled")
        phones.failingUri = StructuredPostal.CONTENT_URI.toString()

        try {
            provider.details(1L)
            assertTrue("expected CancellationException", false)
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
    }

    @Test fun `search propagates cancellation instead of returning failure`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.injectedFailure = CancellationException("cancelled")
        phones.failingUri = Phone.CONTENT_URI.toString()

        try {
            provider.search("маша")
            assertTrue("expected CancellationException", false)
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
    }

    @Test fun `search with addresses attaches every address with the first as address`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша Иванова", "+79161234567", Phone.TYPE_MOBILE))
        phones.addressLists = mapOf(1L to listOf("Москва, ул. Ленина, 12", "МО, г. Химки"))

        val found = provider.search("маша", includeAddresses = true).getOrThrow()

        assertEquals(listOf("Москва, ул. Ленина, 12", "МО, г. Химки"), found.single().addresses)
        assertEquals("Москва, ул. Ленина, 12", found.single().address)
    }

    @Test fun `search without addresses leaves address fields empty even when stored`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша Иванова", "+79161234567", Phone.TYPE_MOBILE))
        phones.addressLists = mapOf(1L to listOf("Москва, ул. Ленина, 12"))

        val found = provider.search("маша", includeAddresses = false).getOrThrow()

        assertNull(found.single().address)
        assertEquals(emptyList<String>(), found.single().addresses)
        assertEquals(0, phones.postalQueries)
    }

    // -- U4/M3: invisible directory union, raw-contact fallback, cancellation seams --

    @Test fun `search unions invisible directory rows the visible table does not have`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша Видимая", "+79161234561"))
        phones.invisibleRows = listOf(row(2L, "Маша Скрытая", "+79161234562"))

        val found = provider.search("маша").getOrThrow()

        assertEquals(listOf("Маша Видимая", "Маша Скрытая"), found.map { it.name }.sorted())
    }

    @Test fun `search merges the same contact across visible and invisible directories`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234561", Phone.TYPE_HOME))
        phones.invisibleRows = listOf(row(1L, "Маша", "+79161234562", Phone.TYPE_MOBILE))

        val found = provider.search("маша").getOrThrow()

        assertEquals(1, found.size)
        assertEquals(setOf("+79161234561", "+79161234562"), found.single().phones.map { it.number }.toSet())
    }

    @Test fun `details of an invisible-only contact reads header and sections from the invisible directory`() = runTest {
        grantContacts()
        phones.invisibleRows = listOf(row(7L, "Скрытый Контакт", "+79161234567", Phone.TYPE_MOBILE))
        phones.invisibleHeaders = mapOf(
            7L to FakePhonesProvider.Header(
                "Скрытый Контакт",
                "content://com.android.contacts/contacts/7/photo",
                null,
            ),
        )
        phones.invisibleAddressLists = mapOf(7L to listOf("Москва, ул. Скрытая, 1"))
        phones.invisibleEmails = mapOf(7L to listOf("hidden@example.com"))
        phones.invisibleNotes = mapOf(7L to listOf("заметка из скрытой директории"))
        // Visible sections for the same id must not win over the invisible header's sections.
        phones.addressLists = mapOf(7L to listOf("Видимый адрес"))
        phones.emails = mapOf(7L to listOf("visible@example.com"))

        val found = provider.details(7L).getOrThrow()

        assertEquals("Скрытый Контакт", found?.name)
        assertEquals("content://com.android.contacts/contacts/7/photo", found?.photoUri)
        assertEquals(listOf("+79161234567"), found?.phones?.map { it.number })
        assertEquals(listOf("Москва, ул. Скрытая, 1"), found?.addresses)
        assertEquals(listOf("hidden@example.com"), found?.emails)
        assertEquals("заметка из скрытой директории", found?.note)
    }

    @Test fun `raw fallback search encodes ids below the base and details round-trips them`() = runTest {
        grantContacts()
        phones.rawContacts = listOf(42L to "Сырой Контакт")
        phones.rawPhones = listOf(
            arrayOf<Any?>(42L, "+79161234561", Phone.TYPE_WORK, null),
            arrayOf<Any?>(42L, "+79161234562", Phone.TYPE_MOBILE, "личный"),
        )
        phones.rawAddresses = mapOf(42L to listOf("Москва, ул. Сырая, 42"))
        phones.rawEmails = mapOf(42L to listOf("raw@example.com"))
        phones.rawNotes = mapOf(42L to listOf("сырая заметка"))

        val found = provider.search("сырой").getOrThrow()
        val raw = found.single()
        assertTrue("raw id must be encoded at or below the base: ${raw.id}", raw.id <= -1_000_000_000_000L)
        assertEquals(-1_000_000_000_000L - 42L, raw.id)

        val details = provider.details(raw.id).getOrThrow()
        assertEquals(raw.id, details?.id)
        assertEquals("Сырой Контакт", details?.name)
        assertEquals(listOf("+79161234561", "+79161234562"), details?.phones?.map { it.number })
        assertEquals(listOf("Москва, ул. Сырая, 42"), details?.addresses)
        assertEquals(listOf("raw@example.com"), details?.emails)
        assertEquals("сырая заметка", details?.note)
        assertNull(details?.photoUri)
    }

    @Test fun `raw fallback stays dormant while visible rows exist`() = runTest {
        grantContacts()
        // ASCII query: the fake LIKE folds ASCII case like SQLite, so the visible filtered
        // query genuinely returns the row and the raw lane must stay dormant.
        phones.rows = listOf(row(1L, "Masha Visible", "+79161234561"))
        phones.rawContacts = listOf(42L to "Masha Raw")
        phones.rawPhones = listOf(arrayOf<Any?>(42L, "+79161234562", Phone.TYPE_MOBILE, null))

        val found = provider.search("masha").getOrThrow()

        assertEquals(listOf("Masha Visible"), found.map { it.name })
        assertEquals(0, phones.rawNameQueries)
    }

    @Test fun `invisible directory cancellation propagates out of search instead of a failure result`() = runTest {
        grantContacts()
        phones.invisibleRows = listOf(row(2L, "Маша Скрытая", "+79161234562"))
        phones.invisibleFailure = CancellationException("cancelled in invisible query")

        try {
            provider.search("маша")
            assertTrue("expected CancellationException", false)
        } catch (e: CancellationException) {
            assertEquals("cancelled in invisible query", e.message)
        }
    }

    @Test fun `address attach cancellation propagates out of search with addresses`() = runTest {
        grantContacts()
        phones.rows = listOf(row(1L, "Маша", "+79161234567"))
        phones.injectedFailure = CancellationException("cancelled in postal query")
        phones.failingUri = StructuredPostal.CONTENT_URI.toString()

        try {
            provider.search("маша", includeAddresses = true)
            assertTrue("expected CancellationException", false)
        } catch (e: CancellationException) {
            assertEquals("cancelled in postal query", e.message)
        }
    }

    /**
     * Stub phone book for both seams. Search reads [rows] through the LIKE prefilter simulation
     * below; `details()` reads the same [rows] list per contact id (list order stands in for the
     * `_ID ASC` provider order) plus one section map each for headers, addresses, emails, and
     * notes. [addressLists] wins over the legacy single-address [addresses] map when set.
     * [injectedFailure] is thrown for queries whose URI starts with [failingUri].
     */
    private class FakePhonesProvider(
        var rows: List<Array<Any?>> = emptyList(),
        var addresses: Map<Long, String> = emptyMap(),
    ) : ContentProvider() {
        var queryCalls = 0
        var postalQueries = 0
        var lastSelection: String? = null
        var lastSelectionArgs: List<String> = emptyList()
        /** Every phone-search selection in query order; null marks the unfiltered snapshot. */
        val phoneSelections = mutableListOf<String?>()
        var rawNameQueries = 0
        var headers: Map<Long, Header> = emptyMap()
        var addressLists: Map<Long, List<String?>> = emptyMap()
        var emails: Map<Long, List<String?>> = emptyMap()
        var notes: Map<Long, List<String?>> = emptyMap()
        var injectedFailure: Throwable? = null
        var failingUri: String? = null
        var lastSortOrder: String? = null
        var currentSortOrder: String? = null
        var detailPhoneSortOrder: String? = null
        val sectionSortOrders = mutableListOf<String?>()
        var lastNoteSelection: String? = null
        var lastNoteSelectionArgs: List<String> = emptyList()
        // Invisible-directory lane (directory query param present): separate rows/headers/sections.
        var invisibleRows: List<Array<Any?>> = emptyList()
        var invisibleHeaders: Map<Long, Header> = emptyMap()
        var invisibleAddressLists: Map<Long, List<String?>> = emptyMap()
        var invisibleEmails: Map<Long, List<String?>> = emptyMap()
        var invisibleNotes: Map<Long, List<String?>> = emptyMap()
        var invisibleFailure: Throwable? = null
        // Raw-contact fallback lane: raw_contacts names plus Data rows keyed by raw_contact_id.
        var rawContacts: List<Pair<Long, String>> = emptyList()
        var rawPhones: List<Array<Any?>> = emptyList()
        var rawAddresses: Map<Long, List<String?>> = emptyMap()
        var rawEmails: Map<Long, List<String?>> = emptyMap()
        var rawNotes: Map<Long, List<String?>> = emptyMap()

        data class Header(val name: String?, val photoUri: String?, val thumbnailUri: String?)

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queryCalls++
            lastSortOrder = sortOrder
            currentSortOrder = sortOrder
            val uriString = uri.toString()
            val invisible = uri.getQueryParameter(ContactsContract.DIRECTORY_PARAM_KEY) != null
            throwIfInjected(uriString, invisible)
            // `Data.CONTENT_URI` is a prefix of the phone/postal/email URIs, so it is checked last.
            return when {
                uriString.startsWith(StructuredPostal.CONTENT_URI.toString()) -> {
                    sectionSortOrders += sortOrder
                    postalCursor(selectionArgs, if (invisible) invisibleAddressLists else addressLists)
                }
                uriString.startsWith(Email.CONTENT_URI.toString()) -> {
                    sectionSortOrders += sortOrder
                    valuesCursor(Email.ADDRESS, if (invisible) invisibleEmails else emails, selectionArgs)
                }
                uriString.startsWith(ContactsContract.RawContacts.CONTENT_URI.toString()) ->
                    rawNamesCursor()
                uriString.startsWith(ContactsContract.Contacts.CONTENT_URI.toString()) ->
                    headerCursor(selectionArgs, invisible)
                uriString.startsWith(Phone.CONTENT_URI.toString()) ->
                    phoneCursor(projection, selection, selectionArgs, invisible, uri)
                uriString.startsWith(ContactsContract.Data.CONTENT_URI.toString()) -> {
                    sectionSortOrders += sortOrder
                    dataCursor(selection, selectionArgs, invisible)
                }
                else -> searchCursor(selection, selectionArgs, rows)
            }
        }

        private fun throwIfInjected(uriString: String, invisible: Boolean) {
            val failure = injectedFailure
            val failing = failingUri
            if (failure != null && failing != null && uriString.startsWith(failing)) throw failure
            if (invisible && invisibleFailure != null &&
                uriString.startsWith(Phone.CONTENT_URI.toString())
            ) {
                throw invisibleFailure!!
            }
        }

        private fun phoneCursor(
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            invisible: Boolean,
            uri: Uri,
        ): Cursor {
            val limit = uri.getQueryParameter("limit")?.toIntOrNull()
            val source = if (invisible) invisibleRows else rows
            return if (projection != null && Phone.DISPLAY_NAME in projection) {
                searchCursor(selection, selectionArgs, source, limit)
            } else {
                detailPhoneSortOrder = currentSortOrder
                detailPhoneCursor(selectionArgs, source)
            }
        }

        private fun dataCursor(
            selection: String?,
            selectionArgs: Array<out String>?,
            invisible: Boolean,
        ): Cursor = when {
            selection.orEmpty().contains(ContactsContract.Data.RAW_CONTACT_ID) ->
                rawDataCursor(selectionArgs)
            selectionArgs?.size == 1 && selectionArgs[0] == Phone.CONTENT_ITEM_TYPE ->
                rawPhoneScanCursor()
            else -> {
                lastNoteSelection = selection
                lastNoteSelectionArgs = selectionArgs?.toList().orEmpty()
                valuesCursor(Note.NOTE, if (invisible) invisibleNotes else notes, selectionArgs)
            }
        }

        /** Raw fallback phone scan: mimetype-only selection over every raw id. */
        private fun rawPhoneScanCursor(): Cursor {
            val cursor = MatrixCursor(
                arrayOf(
                    ContactsContract.Data.RAW_CONTACT_ID,
                    Phone.NUMBER,
                    Phone.TYPE,
                    Phone.LABEL,
                ),
            )
            rawPhones.forEach { cursor.addRow(it) }
            return cursor
        }

        private fun rawNamesCursor(): Cursor {
            rawNameQueries++
            val cursor = MatrixCursor(arrayOf(ContactsContract.RawContacts._ID, "display_name"))
            rawContacts.forEach { (id, name) -> cursor.addRow(arrayOf<Any?>(id, name)) }
            return cursor
        }

        private fun rawDataCursor(selectionArgs: Array<out String>?): Cursor {
            val rawId = selectionArgs?.firstOrNull()?.toLongOrNull()
            val mime = selectionArgs?.getOrNull(1)
            return when (mime) {
                Phone.CONTENT_ITEM_TYPE -> {
                    val cursor = MatrixCursor(arrayOf(Phone.NUMBER, Phone.TYPE, Phone.LABEL))
                    rawPhones.filter { it[0] == rawId }.forEach { row ->
                        cursor.addRow(arrayOf<Any?>(row[1], row[2], row[3]))
                    }
                    cursor
                }
                StructuredPostal.CONTENT_ITEM_TYPE ->
                    valuesCursor(StructuredPostal.FORMATTED_ADDRESS, rawAddresses, selectionArgs)
                Email.CONTENT_ITEM_TYPE ->
                    valuesCursor(Email.ADDRESS, rawEmails, selectionArgs)
                else -> valuesCursor(Note.NOTE, rawNotes, selectionArgs)
            }
        }

        private fun searchCursor(
            selection: String?,
            selectionArgs: Array<out String>?,
            sourceRows: List<Array<Any?>>,
            limit: Int? = null,
        ): Cursor {
            lastSelection = selection
            lastSelectionArgs = selectionArgs?.toList().orEmpty()
            phoneSelections += selection
            val cursor = MatrixCursor(
                arrayOf(
                    Phone.CONTACT_ID,
                    Phone.DISPLAY_NAME,
                    Phone.NUMBER,
                    Phone.TYPE,
                    Phone.LABEL,
                ),
            )
            // The real provider applies its `limit` query parameter in stored order.
            sourceRows.filter { matches(selection, selectionArgs, it) }
                .let { if (limit != null) it.take(limit) else it }
                .forEach(cursor::addRow)
            return cursor
        }

        private fun contactIdArg(selectionArgs: Array<out String>?): Long? =
            selectionArgs?.firstOrNull()?.toLongOrNull()

        private fun headerCursor(selectionArgs: Array<out String>?, invisible: Boolean): Cursor {
            val cursor = MatrixCursor(
                arrayOf(
                    ContactsContract.Contacts.DISPLAY_NAME,
                    ContactsContract.Contacts.PHOTO_URI,
                    ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
                ),
            )
            val id = contactIdArg(selectionArgs)
            val header = if (invisible) {
                invisibleHeaders[id]
                    ?: invisibleRows.firstOrNull { it[0] == id }
                        ?.let { Header(it[1] as? String, null, null) }
            } else {
                headers[id]
                    ?: rows.firstOrNull { it[0] == id }?.let { Header(it[1] as? String, null, null) }
            }
            if (header != null) {
                cursor.addRow(arrayOf<Any?>(header.name, header.photoUri, header.thumbnailUri))
            }
            return cursor
        }

        private fun detailPhoneCursor(
            selectionArgs: Array<out String>?,
            sourceRows: List<Array<Any?>>,
        ): Cursor {
            val cursor = MatrixCursor(arrayOf(Phone.NUMBER, Phone.TYPE, Phone.LABEL))
            val id = contactIdArg(selectionArgs)
            sourceRows.filter { it[0] == id }.forEach { row ->
                cursor.addRow(arrayOf<Any?>(row[2], row[3], row[4]))
            }
            return cursor
        }

        private fun valuesCursor(
            column: String,
            valuesById: Map<Long, List<String?>>,
            selectionArgs: Array<out String>?,
        ): Cursor {
            val cursor = MatrixCursor(arrayOf(column))
            valuesById[contactIdArg(selectionArgs)].orEmpty().forEach {
                cursor.addRow(arrayOf<Any?>(it))
            }
            return cursor
        }

        private fun postalCursor(
            selectionArgs: Array<out String>?,
            lists: Map<Long, List<String?>>,
        ): Cursor {
            postalQueries++
            val cursor = MatrixCursor(arrayOf(StructuredPostal.FORMATTED_ADDRESS))
            val id = contactIdArg(selectionArgs)
            val values = lists[id] ?: addresses[id]?.let { listOf(it) }.orEmpty()
            values.forEach { cursor.addRow(arrayOf<Any?>(it)) }
            return cursor
        }

        /**
         * Applies the query's selection the way the wide SQL prefilter would: every `LIKE`
         * argument must match either the display name or the digits. A folded
         * `REPLACE(...) LIKE` clause matches against the folded name; a plain `DISPLAY_NAME
         * LIKE` matches the raw one — that distinction is what catches a prefilter that
         * forgot the fold. Case folding mirrors SQLite `LIKE`: ASCII letters fold, non-ASCII
         * letters compare case-sensitively — that gap is exactly what the production
         * unfiltered snapshot exists to rescue, so the fake must not paper over it. `ё`
         * folding follows the selection string exactly. A null selection is the unfiltered
         * snapshot and matches every row; a blank one matches nothing, so a dropped
         * prefilter still fails loudly instead of silently returning all rows.
         */
        private fun matches(selection: String?, args: Array<out String>?, row: Array<Any?>): Boolean {
            if (selection == null) return true
            if (selection.isBlank() || args.isNullOrEmpty()) return false
            val name = (row[1] as? String).orEmpty()
            val number = (row[2] as? String).orEmpty()
            val candidate = if (selection.contains("REPLACE")) {
                name.replace('ё', 'е').replace('Ё', 'Е')
            } else {
                name
            }
            val digits = number.filter { it.isDigit() }
            // NORMALIZED_NUMBER is the provider's canonical digit form (an 8-prefixed display
            // number is stored in +7 form), so a canonical-form digit fragment must match even
            // when the display digits differ — mirror that here via the production normalizer.
            val normalizedDigits = ContactNormalizer.normalizeNumber(number).filter { it.isDigit() }
            return args.any { arg ->
                val pattern = likePattern(arg)
                likeContains(candidate, pattern) ||
                    (pattern.isNotEmpty() && pattern.all { it.isDigit() } &&
                        (digits.contains(pattern) || normalizedDigits.contains(pattern)))
            }
        }

        /** SQLite `LIKE` containment: ASCII folds case, non-ASCII compares exactly. */
        private fun likeContains(candidate: String, pattern: String): Boolean =
            if (pattern.all { it.code < 128 }) {
                candidate.contains(pattern, ignoreCase = true)
            } else {
                candidate.contains(pattern)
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
