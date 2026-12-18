package com.bydmate.app.agent.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract.CommonDataKinds.Phone
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * U4 composite contract: permission gate first, blank queries never touch a source, the
 * primary failure propagates only when every layer is empty, vendor/PBAP failures are
 * swallowed (cancellation is not), merges dedupe against layer 1, synthetic ids resolve
 * through details() until their TTL, and search stays the compact mobile-first cap-3 view.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CompositeContactsProviderTest {

    private class FakePrimary : ContactsProvider {
        var searchResult: Result<List<Contact>> = Result.success(emptyList())
        var searchError: Throwable? = null
        var detailsResult: Result<Contact?> = Result.success(null)
        var searchCalls = 0
        var detailsCalls = 0

        override suspend fun search(query: String, limit: Int, includeAddresses: Boolean): Result<List<Contact>> {
            searchCalls++
            searchError?.let { throw it }
            return searchResult
        }

        override suspend fun details(contactId: Long): Result<Contact?> {
            detailsCalls++
            return detailsResult
        }
    }

    private val context = mockk<Context>()
    private val vendor = mockk<VendorContactsSource>()
    private val pbap = mockk<PbapContactsSource>()
    private val primary = FakePrimary()
    private var now = 100_000L
    private lateinit var composite: CompositeContactsProvider

    private var permissionAnswer = PackageManager.PERMISSION_GRANTED

    @Before fun setup() {
        permissionAnswer = PackageManager.PERMISSION_GRANTED
        // ContextCompat bottoms out on checkPermission on this runtime; stub both verbs.
        every { context.checkSelfPermission(Manifest.permission.READ_CONTACTS) } answers { permissionAnswer }
        every { context.checkPermission(Manifest.permission.READ_CONTACTS, any(), any()) } answers { permissionAnswer }
        coEvery { vendor.contacts() } returns emptyList()
        coEvery { pbap.contacts() } returns emptyList()
        composite = CompositeContactsProvider(context, primary, vendor, pbap, UnconfinedTestDispatcher())
        composite.nowMs = { now }
    }

    private fun phone(number: String, type: Int = Phone.TYPE_MOBILE) =
        ContactPhone(number, ContactNormalizer.normalizeNumber(number), type)

    @Suppress("LongParameterList") // test fixture builder: one knob per rich-field angle
    private fun contact(
        id: Long,
        name: String,
        vararg phones: ContactPhone,
        emails: List<String> = emptyList(),
        note: String? = null,
        photoUri: String? = null,
        address: String? = null,
    ) = Contact(id, name, phones.toList(), address, if (address != null) listOf(address) else emptyList(), emails, note, photoUri)

    @Test fun `denied permission fails search and details before any source is touched`() {
        permissionAnswer = PackageManager.PERMISSION_DENIED
        runBlocking {
            val search = composite.search("Иван")
            assertTrue(search.exceptionOrNull() is ContactsAccessDenied)
            val details = composite.details(5L)
            assertTrue(details.exceptionOrNull() is ContactsAccessDenied)
        }
        assertEquals(0, primary.searchCalls)
        assertEquals(0, primary.detailsCalls)
        coVerify(exactly = 0) { vendor.contacts() }
        coVerify(exactly = 0) { pbap.contacts() }
    }

    @Test fun `blank and punctuation-only queries return empty without source access`() {
        runBlocking {
            assertEquals(emptyList<Contact>(), composite.search("   ").getOrThrow())
            assertEquals(emptyList<Contact>(), composite.search("!!! ???").getOrThrow())
        }
        assertEquals(0, primary.searchCalls)
        coVerify(exactly = 0) { vendor.contacts() }
        coVerify(exactly = 0) { pbap.contacts() }
    }

    @Test fun `all layers empty is a successful empty result not a failure`() {
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.isSuccess)
            assertEquals(emptyList<Contact>(), result.getOrThrow())
        }
    }

    @Test fun `primary failure propagates when every layer is empty`() {
        val boom = IOException("db gone")
        primary.searchResult = Result.failure(boom)
        runBlocking {
            val result = composite.search("Иван")
            assertEquals(boom, result.exceptionOrNull())
        }
        coVerify(exactly = 1) { pbap.contacts() }
    }

    @Test fun `primary failure is superseded by a pbap hit`() {
        primary.searchResult = Result.failure(IOException("db gone"))
        coEvery { pbap.contacts() } returns listOf(contact(0, "Иван PBAP", phone("+79161234567")))
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.isSuccess)
            assertEquals(1, result.getOrThrow().size)
        }
    }

    @Test fun `vendor failure is swallowed and pbap still answers`() {
        coEvery { vendor.contacts() } throws IOException("vendor down")
        coEvery { pbap.contacts() } returns listOf(contact(0, "Иван PBAP", phone("+79161234567")))
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.isSuccess)
            assertEquals(1, result.getOrThrow().size)
        }
    }

    @Test fun `vendor cancellation is rethrown not swallowed`() {
        coEvery { vendor.contacts() } throws CancellationException("stop")
        assertThrows(CancellationException::class.java) {
            runBlocking { composite.search("Иван") }
        }
    }

    @Test fun `pbap cancellation is rethrown not swallowed`() {
        coEvery { pbap.contacts() } throws CancellationException("stop")
        assertThrows(CancellationException::class.java) {
            runBlocking { composite.search("Иван") }
        }
    }

    @Test fun `pbap is never consulted when the primary layers already rank a match`() {
        primary.searchResult = Result.success(listOf(contact(42, "Иван Основной", phone("+79161234567"))))
        runBlocking {
            val result = composite.search("Иван")
            assertEquals(listOf(42L), result.getOrThrow().map { it.id })
        }
        coVerify(exactly = 1) { vendor.contacts() }
        coVerify(exactly = 0) { pbap.contacts() }
    }

    @Test fun `pbap answers only when provider layers rank nothing`() {
        primary.searchResult = Result.success(listOf(contact(42, "Пётр Совсем", phone("+79160000000"))))
        coEvery { vendor.contacts() } returns listOf(contact(0, "Борис Тоже", phone("+79161111111")))
        coEvery { pbap.contacts() } returns listOf(contact(0, "Иван PBAP", phone("+79161234567")))
        runBlocking {
            val result = composite.search("Иван")
            assertEquals(listOf("Иван PBAP"), result.getOrThrow().map { it.name })
        }
    }

    @Test fun `vendor duplicate by dedupe key is dropped against layer one`() {
        primary.searchResult = Result.success(listOf(contact(42, "Иван Дубль", phone("+7 916 123-45-67"))))
        coEvery { vendor.contacts() } returns listOf(contact(0, "Иван Дубль", phone("89161234567")))
        runBlocking {
            val result = composite.search("Иван")
            assertEquals(listOf(42L), result.getOrThrow().map { it.id })
        }
    }

    @Test fun `vendor duplicate by shared non-first phone is dropped against layer one`() {
        primary.searchResult = Result.success(
            listOf(contact(42, "Борис Общий", phone("+79160000000", Phone.TYPE_WORK), phone("+79161234567"))),
        )
        coEvery { vendor.contacts() } returns listOf(contact(0, "Борис Общий", phone("+7 916 123-45-67")))
        runBlocking {
            val result = composite.search("Борис")
            assertEquals(listOf(42L), result.getOrThrow().map { it.id })
        }
    }

    @Test fun `unique vendor contact merges with a synthetic id and stripped search fields`() {
        coEvery { vendor.contacts() } returns listOf(
            contact(
                0, "Иван Вендор", phone("+79161234567"),
                emails = listOf("ivan@example.com"), note = "заметка", photoUri = "content://photo/1",
                address = "ул. Ленина, 1",
            ),
        )
        runBlocking {
            val found = composite.search("Иван").getOrThrow().single()
            assertTrue(found.id < 0)
            assertTrue(found.emails.isEmpty())
            assertNull(found.note)
            assertNull(found.photoUri)
            assertNull(found.address)
        }
    }

    @Test fun `layer one duplicates are both preserved in provider order`() {
        primary.searchResult = Result.success(
            listOf(
                contact(42, "Иван Дубль", phone("+79161234567")),
                contact(43, "Иван Дубль", phone("+79161234567")),
            ),
        )
        runBlocking {
            val result = composite.search("Иван")
            assertEquals(listOf(42L, 43L), result.getOrThrow().map { it.id })
        }
    }

    @Test fun `synthetic ids are stable across searches and details returns the full entry`() {
        val phones = (1..5).map { phone("+7916000000$it", if (it == 3) Phone.TYPE_MOBILE else Phone.TYPE_WORK) }
        coEvery { pbap.contacts() } returns listOf(
            contact(
                0, "Иван Полный", *phones.toTypedArray(),
                emails = listOf("ivan full@example.com"), note = "полная заметка",
                photoUri = "content://photo/9", address = "пр. Мира, 9",
            ),
        )
        runBlocking {
            val first = composite.search("Иван Полный").getOrThrow().single()
            val second = composite.search("Иван Полный").getOrThrow().single()
            assertEquals(first.id, second.id)
            assertTrue(first.id < 0)
            // Search view: mobile-first, capped at three, rich fields stripped.
            assertEquals(3, first.phones.size)
            assertEquals(Phone.TYPE_MOBILE, first.phones.first().type)
            assertTrue(first.emails.isEmpty() && first.note == null && first.photoUri == null)
            // Details view: every phone, all rich fields.
            val details = composite.details(first.id).getOrThrow()
            assertEquals(5, details?.phones?.size)
            assertEquals(listOf("ivan full@example.com"), details?.emails)
            assertEquals("полная заметка", details?.note)
            assertEquals("content://photo/9", details?.photoUri)
            assertEquals("пр. Мира, 9", details?.address)
        }
    }

    @Test fun `details refresh extends the synthetic ttl and expiry without refresh falls through`() {
        coEvery { pbap.contacts() } returns listOf(contact(0, "Иван Срок", phone("+79161234567")))
        runBlocking {
            val id = composite.search("Иван Срок").getOrThrow().single().id
            // Exactly at the TTL boundary the entry is still live (prune removes only strictly
            // older entries); this read refreshes its registration timestamp.
            now += 10 * 60_000L
            assertEquals("Иван Срок", composite.details(id).getOrThrow()?.name)
            // 9m59s after the refresh it must still resolve — without the refresh it would
            // have expired 9m59s ago. This read refreshes again.
            now += 10 * 60_000L - 1_000L
            assertEquals("Иван Срок", composite.details(id).getOrThrow()?.name)
            // One millisecond past the TTL since the last refresh, with no read in between,
            // the id is gone and details falls through to the primary provider.
            now += 10 * 60_000L + 1
            assertNull(composite.details(id).getOrThrow())
            assertEquals(1, primary.detailsCalls)
        }
    }

    @Test fun `prune drops only the expired synthetic entry and keeps the live one`() {
        coEvery { vendor.contacts() } returns listOf(
            contact(0, "Иван Старый", phone("+79161111111")),
            contact(0, "Пётр Новый", phone("+79162222222")),
        )
        runBlocking {
            val oldId = composite.search("Иван Старый").getOrThrow().single().id
            now += 9 * 60_000L
            val newId = composite.search("Пётр Новый").getOrThrow().single().id
            now += 2 * 60_000L
            assertNull(composite.details(oldId).getOrThrow())
            assertEquals("Пётр Новый", composite.details(newId).getOrThrow()?.name)
        }
    }

    @Test fun `vendor internal duplicates share one synthetic identity in the registry`() {
        // P5 resolved against production: the composite registry is keyed by dedupeKey, so a
        // vendor-internal duplicate pair (same name + first phone) registers ONCE — both
        // search rows pass through but carry the same synthetic id, and details() on that
        // id resolves the (single) stored entry.
        coEvery { vendor.contacts() } returns listOf(
            contact(0, "Иван Дубль", phone("+79161234567")),
            contact(0, "Иван Дубль", phone("+79161234567")),
        )
        runBlocking {
            val found = composite.search("Иван Дубль").getOrThrow()
            assertEquals(2, found.size)
            assertEquals(1, found.map { it.id }.toSet().size)
            assertEquals("Иван Дубль", composite.details(found.first().id).getOrThrow()?.name)
        }
    }

    @Test fun `unknown positive ids fall through to the primary provider`() {
        primary.detailsResult = Result.success(contact(777, "Иван Из БД", phone("+79161234567")))
        runBlocking {
            assertEquals(777L, composite.details(777L).getOrThrow()?.id)
        }
    }

    @Test fun `search limit caps the ranked result`() {
        primary.searchResult = Result.success(
            (1..5).map { contact(it.toLong(), "Иван Номер$it", phone("+7916000000$it")) },
        )
        runBlocking {
            val result = composite.search("Иван", limit = 2)
            assertEquals(2, result.getOrThrow().size)
        }
    }

    // Virtual time: the vendor layer stalls for a minute but the composite budget cuts it
    // at 2.5 s and the search still completes honestly-empty instead of hanging.
    @Test fun `stalled vendor layer times out at exactly 2500ms without hanging the search`() = runTest {
        coEvery { vendor.contacts() } coAnswers {
            delay(60_000L)
            listOf(contact(0, "Иван Вендор", phone("+79161234567")))
        }
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now } }

        val result = local.search("Иван")

        assertTrue(result.isSuccess)
        assertEquals(emptyList<Contact>(), result.getOrThrow())
        assertEquals(2_500L, testScheduler.currentTime)
    }

    @Test fun `stalled pbap layer times out at exactly its 11s budget without hanging the search`() = runTest {
        assertEquals(11_000L, PbapContactsSource.TOTAL_TIMEOUT_MS + 1_000L)
        coEvery { pbap.contacts() } coAnswers {
            delay(60_000L)
            listOf(contact(0, "Иван PBAP", phone("+79161234567")))
        }
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now } }

        val result = local.search("Иван")

        assertTrue(result.isSuccess)
        assertEquals(emptyList<Contact>(), result.getOrThrow())
        assertEquals(11_000L, testScheduler.currentTime)
    }

    @Test fun `primary permission denial is not masked by layer hits`() {
        permissionAnswer = PackageManager.PERMISSION_DENIED
        coEvery { vendor.contacts() } returns listOf(contact(0, "Иван Вендор", phone("+79161234567")))
        coEvery { pbap.contacts() } returns listOf(contact(0, "Иван PBAP", phone("+79161234567")))
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.exceptionOrNull() is ContactsAccessDenied)
        }
        coVerify(exactly = 0) { vendor.contacts() }
        coVerify(exactly = 0) { pbap.contacts() }
    }

    @Test fun `a thrown primary error is contained as a failure result when all layers are empty`() {
        val boom = IllegalStateException("provider exploded")
        primary.searchError = boom
        runBlocking {
            val result = composite.search("Иван")
            assertEquals(boom, result.exceptionOrNull())
        }
    }

    @Test fun `primary thrown errors are superseded by a pbap hit`() {
        primary.searchError = IllegalStateException("provider exploded")
        coEvery { pbap.contacts() } returns listOf(contact(0, "Иван PBAP", phone("+79161234567")))
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.isSuccess)
            assertEquals(1, result.getOrThrow().size)
        }
    }
}
