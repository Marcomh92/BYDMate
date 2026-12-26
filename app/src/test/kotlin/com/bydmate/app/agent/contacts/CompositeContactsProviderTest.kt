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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U4 composite contract: permission gate first, blank queries never touch a source, the
 * primary failure propagates only when every layer is empty, vendor/PBAP failures are
 * swallowed (cancellation is not), merges dedupe against layer 1, synthetic ids resolve
 * through details() until their TTL, and search stays the compact mobile-first cap-3 view.
 * D1 additions: provider and vendor layers run concurrently under a deadline-aware search
 * (primary bounded by PRIMARY_TIMEOUT_MS, vendor grace cut after a ranked primary match),
 * and a phonebook still loading at the deadline surfaces as Loading instead of timeout.
 * Review follow-up: a layer outcome of Failed(CancellationException) — the shared fetch was
 * cancelled by an ACL change or cache clear while the lookup awaited it — is loading-like
 * alongside Loading for both vendor and PBAP, unless another layer already ranked a match;
 * a non-cancellation Failed keeps its existing handling.
 * The legacy entry points keep the pre-D1 runBlocking/Unconfined harness; the D1 timing
 * cases use runTest virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CompositeContactsProviderTest {

    private class FakePrimary : ContactsProvider {
        var searchResult: Result<List<Contact>> = Result.success(emptyList())
        var searchError: Throwable? = null
        var detailsResult: Result<Contact?> = Result.success(null)
        var searchCalls = 0
        var detailsCalls = 0
        var searchDelayMs: Long = 0L

        /** Like a blocking provider query: cancelling the lookup does not end it. */
        var ignoresCancellation = false

        /** Deadline handed to the deadline-aware search, for D1.2 passthrough asserts. */
        var lastDeadlineMs: Long? = null

        override suspend fun search(query: String, limit: Int, includeAddresses: Boolean): Result<List<Contact>> {
            searchCalls++
            if (ignoresCancellation) {
                withContext(NonCancellable) { delay(searchDelayMs) }
            } else if (searchDelayMs > 0) {
                delay(searchDelayMs)
            }
            searchError?.let { throw it }
            return searchResult
        }

        override suspend fun searchWithDeadline(
            query: String,
            limit: Int,
            includeAddresses: Boolean,
            deadlineMs: Long,
        ): ContactsSearchResult {
            lastDeadlineMs = deadlineMs
            return search(query, limit, includeAddresses).fold(
                onSuccess = { ContactsSearchResult.Matches(it) },
                onFailure = { ContactsSearchResult.Failure(it) },
            )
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
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(emptyList())
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(emptyList())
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
        coVerify(exactly = 0) { vendor.load(any()) }
        coVerify(exactly = 0) { pbap.load(any()) }
    }

    @Test fun `blank and punctuation-only queries return empty without source access`() {
        runBlocking {
            assertEquals(emptyList<Contact>(), composite.search("   ").getOrThrow())
            assertEquals(emptyList<Contact>(), composite.search("!!! ???").getOrThrow())
        }
        assertEquals(0, primary.searchCalls)
        coVerify(exactly = 0) { vendor.load(any()) }
        coVerify(exactly = 0) { pbap.load(any()) }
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
        coVerify(exactly = 1) { pbap.load(any()) }
    }

    @Test fun `primary failure is superseded by a pbap hit`() {
        primary.searchResult = Result.failure(IOException("db gone"))
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван PBAP", phone("+79161234567"))))
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.isSuccess)
            assertEquals(1, result.getOrThrow().size)
        }
    }

    @Test fun `vendor failure is swallowed and pbap still answers`() {
        coEvery { vendor.load(any()) } throws IOException("vendor down")
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван PBAP", phone("+79161234567"))))
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.isSuccess)
            assertEquals(1, result.getOrThrow().size)
        }
    }

    @Test fun `vendor cancellation is rethrown not swallowed`() {
        coEvery { vendor.load(any()) } throws CancellationException("stop")
        assertThrows(CancellationException::class.java) {
            runBlocking { composite.search("Иван") }
        }
    }

    @Test fun `pbap cancellation is rethrown not swallowed`() {
        coEvery { pbap.load(any()) } throws CancellationException("stop")
        assertThrows(CancellationException::class.java) {
            runBlocking { composite.search("Иван") }
        }
    }

    @Test fun `pbap starts with the other layers but its hit is unused when they rank a match`() {
        primary.searchResult = Result.success(listOf(contact(42, "Иван Основной", phone("+79161234567"))))
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван PBAP", phone("+79162222222"))))
        runBlocking {
            val result = composite.search("Иван")
            assertEquals(listOf(42L), result.getOrThrow().map { it.id })
        }
        coVerify(exactly = 1) { vendor.load(any()) }
        coVerify(exactly = 1) { pbap.load(any()) }
    }

    @Test fun `a phonebook still loading does not delay a ranked match`() = runTest {
        primary.searchResult = Result.success(listOf(contact(42, "Иван Основной", phone("+79161234567"))))
        coEvery { pbap.load(any()) } coAnswers {
            delay(60_000L)
            ContactsLayerOutcome.Loaded(emptyList())
        }
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now } }

        val result = local.search("Иван")

        assertEquals(listOf(42L), result.getOrThrow().map { it.id })
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun `a cold phonebook loads beside the other layers, not after them`() = runTest {
        primary.searchDelayMs = 2_000L
        coEvery { vendor.load(any()) } coAnswers {
            delay(2_000L)
            ContactsLayerOutcome.Loaded(emptyList())
        }
        coEvery { pbap.load(any()) } coAnswers {
            delay(3_000L)
            ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван PBAP", phone("+79161234567"))))
        }
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now } }

        val result = local.search("Иван")

        assertEquals(listOf("Иван PBAP"), result.getOrThrow().map { it.name })
        assertEquals(3_000L, testScheduler.currentTime)
    }

    @Test fun `a phonebook that could not be fetched is unavailable, never not found`() {
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Failed(PhonebookUnavailable())
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            val failure = result as ContactsSearchResult.Failure
            assertTrue("${failure.error}", failure.error is PhonebookUnavailable)
        }
    }

    @Test fun `while a provider query hangs no second one is started`() = runTest {
        primary.searchDelayMs = 60_000L
        primary.ignoresCancellation = true
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now } }

        val first = local.search("Иван")
        val same = local.search("Иван")
        val other = local.search("Пётр")

        assertEquals(1, primary.searchCalls)
        assertTrue(listOf(first, same, other).all { it.isFailure })

        testScheduler.advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        primary.ignoresCancellation = false
        primary.searchDelayMs = 0L
        assertTrue(local.search("Иван").isSuccess)
        assertEquals("a finished query makes room for the next", 2, primary.searchCalls)
    }

    @Test fun `a provider query that ignores cancellation is left after three seconds`() = runTest {
        primary.searchDelayMs = 60_000L
        primary.ignoresCancellation = true
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван PBAP", phone("+79161234567"))))
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now } }

        val result = local.search("Иван")

        assertEquals(listOf("Иван PBAP"), result.getOrThrow().map { it.name })
        assertEquals(3_000L, testScheduler.currentTime)
    }

    @Test fun `pbap answers only when provider layers rank nothing`() {
        primary.searchResult = Result.success(listOf(contact(42, "Пётр Совсем", phone("+79160000000"))))
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Борис Тоже", phone("+79161111111"))))
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван PBAP", phone("+79161234567"))))
        runBlocking {
            val result = composite.search("Иван")
            assertEquals(listOf("Иван PBAP"), result.getOrThrow().map { it.name })
        }
    }

    @Test fun `vendor duplicate by dedupe key is dropped against layer one`() {
        primary.searchResult = Result.success(listOf(contact(42, "Иван Дубль", phone("+7 916 123-45-67"))))
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван Дубль", phone("89161234567"))))
        runBlocking {
            val result = composite.search("Иван")
            assertEquals(listOf(42L), result.getOrThrow().map { it.id })
        }
    }

    @Test fun `vendor duplicate by shared non-first phone is dropped against layer one`() {
        primary.searchResult = Result.success(
            listOf(contact(42, "Борис Общий", phone("+79160000000", Phone.TYPE_WORK), phone("+79161234567"))),
        )
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Борис Общий", phone("+7 916 123-45-67"))))
        runBlocking {
            val result = composite.search("Борис")
            assertEquals(listOf(42L), result.getOrThrow().map { it.id })
        }
    }

    @Test fun `unique vendor contact merges with a synthetic id and stripped search fields`() {
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(
            contact(
                0, "Иван Вендор", phone("+79161234567"),
                emails = listOf("ivan@example.com"), note = "заметка", photoUri = "content://photo/1",
                address = "ул. Ленина, 1",
            ),
        ))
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
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(
            contact(
                0, "Иван Полный", *phones.toTypedArray(),
                emails = listOf("ivan full@example.com"), note = "полная заметка",
                photoUri = "content://photo/9", address = "пр. Мира, 9",
            ),
        ))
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
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван Срок", phone("+79161234567"))))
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
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(
            contact(0, "Иван Старый", phone("+79161111111")),
            contact(0, "Пётр Новый", phone("+79162222222")),
        ))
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
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(
            contact(0, "Иван Дубль", phone("+79161234567")),
            contact(0, "Иван Дубль", phone("+79161234567")),
        ))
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

    // Virtual time (D1.2): the primary already ranked a match, so the vendor wait is cut at
    // the 2.5 s grace past the primary answer instead of delaying the answered lookup; the
    // app-scoped vendor fetch itself keeps running (asserted at the source layer), so the
    // result here is the primary hit, not an empty list and not Loading.
    @Test fun `stalled vendor layer is cut at the grace bound when the primary already ranked`() = runTest {
        primary.searchResult = Result.success(listOf(contact(42, "Иван Основной", phone("+79161234567"))))
        coEvery { vendor.load(any()) } coAnswers {
            delay(60_000L)
            ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван Вендор", phone("+79161234567"))))
        }
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now } }

        val result = local.search("Иван")

        assertTrue(result.isSuccess)
        assertEquals(listOf(42L), result.getOrThrow().map { it.id })
        assertEquals(2_500L, testScheduler.currentTime)
    }

    // D1.2: provider and vendor layers start together, so both delaying 1 s costs ~1 s of
    // virtual time (the max), never their 2 s sum.
    @Test fun `provider and vendor layers run concurrently so total time is the max not the sum`() = runTest {
        primary.searchDelayMs = 1_000L
        primary.searchResult = Result.success(listOf(contact(42, "Иван Основной", phone("+79161234567"))))
        coEvery { vendor.load(any()) } coAnswers {
            delay(1_000L)
            ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван Вендор", phone("+79162222222"))))
        }
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now } }

        val result = local.search("Иван")

        assertTrue(result.isSuccess)
        assertEquals(2, result.getOrThrow().size)
        assertEquals(1_000L, testScheduler.currentTime)
    }

    // D1.2: the provider layer is bounded by PRIMARY_TIMEOUT_MS (3 s) even with no caller
    // deadline; past the bound it is a typed failure, superseded only by a later layer hit.
    @Test fun `provider layer is bounded by the three second primary timeout`() = runTest {
        assertEquals(3_000L, CompositeContactsProvider.PRIMARY_TIMEOUT_MS)
        assertEquals(
            CompositeContactsProvider.PRIMARY_TIMEOUT_MS,
            com.bydmate.app.assistant.core.AssistantBudgets.PRIMARY_TIMEOUT_MS,
        )
        primary.searchDelayMs = 60_000L
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now } }

        val result = local.search("Иван")

        assertTrue(result.isFailure)
        assertTrue(
            "expected the primary timeout failure, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is java.util.concurrent.TimeoutException,
        )
        assertEquals(3_000L, testScheduler.currentTime)
        coVerify(exactly = 1) { pbap.load(any()) }
    }

    // D1.4: a cold PBAP still in flight at the caller deadline yields Loading, never an
    // empty match list and never the primary failure, and the deadline is handed through.
    @Test fun `cold pbap still loading at the deadline yields Loading and passes the deadline through`() {
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loading
        val local = CompositeContactsProvider(context, primary, vendor, pbap, UnconfinedTestDispatcher())
            .also { it.nowMs = { now }; it.wallClockMs = { 1_000_000L } }
        runBlocking {
            val result = local.searchWithDeadline("Иван", 8, false, 1_009_000L)
            assertEquals(ContactsSearchResult.Loading, result)
        }
        // D1.2: the caller's deadline reaches every layer, not just PBAP.
        coVerify(exactly = 1) { pbap.load(1_009_000L) }
        coVerify(exactly = 1) { vendor.load(1_009_000L) }
        assertEquals(1_009_000L, primary.lastDeadlineMs)
    }

    // D1.2 clamp: when the caller deadline leaves less than PRIMARY_TIMEOUT_MS, the
    // primary layer is cut at the remaining time (1 s), not allowed the full 3 s.
    @Test fun `primary layer is cut at the remaining deadline when it is under three seconds`() = runTest {
        primary.searchDelayMs = 60_000L
        val local = CompositeContactsProvider(
            context, primary, vendor, pbap,
            StandardTestDispatcher(testScheduler),
        ).also { it.nowMs = { now }; it.wallClockMs = { 1_000_000L } }

        val result = local.searchWithDeadline("Иван", 8, false, 1_001_000L)

        val failure = (result as ContactsSearchResult.Failure).error
        assertTrue(
            "expected the primary timeout failure, got $failure",
            failure is java.util.concurrent.TimeoutException,
        )
        assertEquals(1_000L, testScheduler.currentTime)
        assertEquals(1_001_000L, primary.lastDeadlineMs)
    }

    // The legacy deadline-free search maps Loading to a successful empty list (pre-D1
    // callers keep their contract); only searchWithDeadline surfaces Loading itself.
    @Test fun `legacy search maps a loading phonebook to a successful empty result`() {
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loading
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.isSuccess)
            assertEquals(emptyList<Contact>(), result.getOrThrow())
        }
    }

    // D1.4 precedence: vendor still loading plus an empty (but finished) PBAP layer is
    // Loading, and it outranks even a primary failure - the phonebook is coming, not gone.
    @Test fun `vendor loading with a finished empty pbap layer yields Loading not the primary failure`() {
        primary.searchResult = Result.failure(IOException("db gone"))
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loading
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(emptyList())
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            assertEquals(ContactsSearchResult.Loading, result)
        }
    }

    // D1.4 precedence: a PBAP hit ranks above a still-loading vendor layer.
    @Test fun `pbap hit is returned while the vendor layer is still loading`() {
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loading
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(
            listOf(contact(0, "Иван PBAP", phone("+79161234567"))),
        )
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            val matches = (result as ContactsSearchResult.Matches).contacts
            assertEquals(listOf("Иван PBAP"), matches.map { it.name })
        }
    }

    // Review follow-up (MF6): the vendor fetch was cancelled by an ACL change or cache clear
    // while this lookup awaited it, so its Failed(CancellationException) outcome is
    // loading-like — with an empty primary and a finished-empty PBAP the lookup reports
    // Loading, not a false empty phonebook.
    @Test fun `vendor cancelled with a finished empty pbap layer yields Loading`() {
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Failed(CancellationException("vendor fetch cancelled"))
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(emptyList())
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            assertEquals(ContactsSearchResult.Loading, result)
        }
    }

    // Review follow-up (MF6): the symmetric PBAP case — a PBAP fetch cancelled while awaited
    // is loading-like, so an otherwise empty lookup reports Loading instead of no match.
    @Test fun `pbap cancelled with empty primary and vendor layers yields Loading`() {
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Failed(CancellationException("pbap fetch cancelled"))
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            assertEquals(ContactsSearchResult.Loading, result)
        }
    }

    // Review follow-up (MF6): a cancelled vendor fetch must not mask a layer that answered —
    // the PBAP hit still wins and is returned as Matches.
    @Test fun `pbap hit is returned while the vendor fetch was cancelled`() {
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Failed(CancellationException("vendor fetch cancelled"))
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(
            listOf(contact(0, "Иван PBAP", phone("+79161234567"))),
        )
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            val matches = (result as ContactsSearchResult.Matches).contacts
            assertEquals(listOf("Иван PBAP"), matches.map { it.name })
        }
    }

    // Review follow-up (MF6): only cancellation is loading-like. A non-cancellation vendor
    // failure keeps its existing handling — swallowed, and with every other layer empty and
    // finished the result is an empty Matches, not Loading.
    @Test fun `vendor non-cancellation failure with a finished empty pbap layer yields empty Matches`() {
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Failed(IOException("vendor down"))
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(emptyList())
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            assertEquals(ContactsSearchResult.Matches(emptyList()), result)
        }
    }

    // Review follow-up (MF6): the PBAP side of the same guard — a non-cancellation PBAP
    // failure is not loading-like, so an otherwise empty, finished lookup stays empty Matches.
    @Test fun `pbap non-cancellation failure with empty primary and vendor layers yields empty Matches`() {
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Failed(IOException("pbap down"))
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            assertEquals(ContactsSearchResult.Matches(emptyList()), result)
        }
    }

    // Review follow-up precedence edge: a cancelled vendor fetch must not mask a ranked
    // primary hit either — the answered lookup returns its Matches.
    @Test fun `ranked primary hit is returned while the vendor fetch was cancelled`() {
        primary.searchResult = Result.success(listOf(contact(42, "Иван Основной", phone("+79161234567"))))
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Failed(CancellationException("vendor fetch cancelled"))
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            val matches = (result as ContactsSearchResult.Matches).contacts
            assertEquals(listOf(42L), matches.map { it.id })
        }
    }

    // Review follow-up precedence edge: a cancelled PBAP fetch is loading-like through the
    // PBAP branch specifically, so it outranks even a primary failure — the phonebook is
    // coming, not gone.
    @Test fun `pbap cancelled outranks a primary failure with an empty vendor layer`() {
        primary.searchResult = Result.failure(IOException("db gone"))
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Failed(CancellationException("pbap fetch cancelled"))
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            assertEquals(ContactsSearchResult.Loading, result)
        }
    }

    // A loading PBAP layer cannot mask a lookup the vendor layer answered.
    @Test fun `ranked vendor hit is returned although the pbap layer is loading`() {
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(
            listOf(contact(0, "Иван Вендор", phone("+79161234567"))),
        )
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loading
        runBlocking {
            val result = composite.searchWithDeadline("Иван", 8, false, Long.MAX_VALUE)
            val matches = (result as ContactsSearchResult.Matches).contacts
            assertEquals(listOf("Иван Вендор"), matches.map { it.name })
        }
    }

    @Test fun `primary permission denial is not masked by layer hits`() {
        permissionAnswer = PackageManager.PERMISSION_DENIED
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван Вендор", phone("+79161234567"))))
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван PBAP", phone("+79161234567"))))
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.exceptionOrNull() is ContactsAccessDenied)
        }
        coVerify(exactly = 0) { vendor.load(any()) }
        coVerify(exactly = 0) { pbap.load(any()) }
    }

    @Test fun `a thrown primary error is contained as a failure result when all layers are empty`() {
        val boom = IllegalStateException("provider exploded")
        primary.searchError = boom
        runBlocking {
            val result = composite.search("Иван")
            // The primary now runs in its own async layer (D1.2), so kotlinx stacktrace
            // recovery hands back a copy of the thrown error (cause = the original)
            // rather than the identical instance; type and message are the contract.
            val error = result.exceptionOrNull()
            assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
            assertEquals("provider exploded", error?.message)
            assertTrue(
                "the original thrown error stays in the cause chain",
                generateSequence<Throwable>(error) { it.cause }.contains(boom),
            )
        }
    }

    @Test fun `primary thrown errors are superseded by a pbap hit`() {
        primary.searchError = IllegalStateException("provider exploded")
        coEvery { pbap.load(any()) } returns ContactsLayerOutcome.Loaded(listOf(contact(0, "Иван PBAP", phone("+79161234567"))))
        runBlocking {
            val result = composite.search("Иван")
            assertTrue(result.isSuccess)
            assertEquals(1, result.getOrThrow().size)
        }
    }
}
