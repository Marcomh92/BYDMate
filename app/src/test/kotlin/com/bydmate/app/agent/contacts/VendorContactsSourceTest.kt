package com.bydmate.app.agent.contacts

import android.content.ContentResolver
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.TimeUnit
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U4 vendor lane: flat vendor tables group by a real contact-id column or by normalized
 * name (never by the row `_id`), MIME-shaped Data rows assemble one contact, unreadable
 * providers degrade to empty, and the cache serves repeat reads without re-querying.
 * D1: the success TTL is the 5-minute PBAP TTL, failures cache only for the brief
 * failure window, and the read is an app-scoped single-flight fetch — a caller whose
 * deadline passes (or who is cancelled) stops waiting while the fetch fills the cache.
 * Review follow-up: an empty merged result (no contacts read) is a null fetch result, so
 * it caches only for the failure TTL like a failed discovery instead of the 5-minute
 * success TTL; a non-empty snapshot keeps the full success TTL.
 * The blocking-resolver tests use real threads with bounded latches because the fake
 * ContentResolver genuinely blocks.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VendorContactsSourceTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var now = 500_000L
    private val queriedAuthorities = mutableListOf<String>()
    private var cursorByAuthority: (String) -> Cursor? = { null }
    private var queryError: Throwable? = null

    private lateinit var resolver: ContentResolver
    private lateinit var source: VendorContactsSource

    // The production discovery lambda, captured in setup before the seam is overwritten
    // with the fixed test authority; discovery tests reinstall it over a mocked
    // PackageManager to exercise the real discovery logic.
    private var defaultAuthorityProvider: () -> List<String> = { emptyList() }

    @Before fun setup() {
        now = 500_000L
        queriedAuthorities.clear()
        cursorByAuthority = { null }
        queryError = null
        resolver = mockk {
            every { query(any<Uri>(), any(), any(), any(), any()) } answers {
                val authority = firstArg<Uri>().authority.orEmpty()
                queriedAuthorities += authority
                queryError?.let { throw it }
                cursorByAuthority(authority)
            }
        }
        source = VendorContactsSource(context, UnconfinedTestDispatcher())
        source.contentResolver = resolver
        source.packageManager = null
        defaultAuthorityProvider = source.authorityProvider
        source.authorityProvider = { listOf("vendor.flat") }
        source.nowMs = { now }
    }

    private fun matrix(columns: Array<String>, vararg rows: Array<Any?>): MatrixCursor {
        val cursor = MatrixCursor(columns)
        for (row in rows) cursor.addRow(row)
        return cursor
    }

    @Test fun `flat rows group by normalized name, never by row id`() {
        cursorByAuthority = {
            matrix(
                arrayOf("_id", "display_name", "number", "type"),
                arrayOf(1, "Иван Петров", "+79161111111", "2"),
                arrayOf(2, "Иван Петров", "+79162222222", "1"),
                arrayOf(3, "Мария Соколова", "+79163333333", "2"),
            )
        }
        runBlocking {
            val contacts = source.contacts()
            assertEquals(2, contacts.size)
            val ivan = contacts.single { it.name == "Иван Петров" }
            assertEquals(0L, ivan.id)
            assertEquals(2, ivan.phones.size)
            assertEquals(Phone.TYPE_MOBILE, ivan.phones[0].type)
            assertEquals(Phone.TYPE_HOME, ivan.phones[1].type)
        }
    }

    @Test fun `a real contact-id column groups rows even when names differ`() {
        cursorByAuthority = {
            matrix(
                arrayOf("contact_id", "display_name", "number"),
                arrayOf("10", "Иван Петров", "+79161111111"),
                arrayOf("10", "Иван П.", "+79162222222"),
                arrayOf("20", "Иван Петров", "+79163333333"),
            )
        }
        runBlocking {
            val contacts = source.contacts()
            assertEquals(2, contacts.size)
            assertEquals(2, contacts.maxOf { it.phones.size })
        }
    }

    @Test fun `mime data rows assemble phones email postal note and photo`() {
        cursorByAuthority = {
            matrix(
                arrayOf("contact_id", "mimetype", "data1", "type"),
                arrayOf("7", "vnd.android.cursor.item/name", "Иван Петров", null),
                arrayOf("7", "vnd.android.cursor.item/phone_v2", "+79161111111", "2"),
                arrayOf("7", "vnd.android.cursor.item/email_v2", "ivan@example.com", null),
                arrayOf("7", "vnd.android.cursor.item/postal-address_v2", "ул. Ленина, 5", null),
                arrayOf("7", "vnd.android.cursor.item/note", "важная заметка", null),
                arrayOf("7", "vnd.android.cursor.item/photo", "content://media/photo/7", null),
            )
        }
        runBlocking {
            val contact = source.contacts().single()
            assertEquals("Иван Петров", contact.name)
            assertEquals(listOf("+79161111111"), contact.phones.map { it.normalized })
            assertEquals(listOf("ivan@example.com"), contact.emails)
            assertEquals("ул. Ленина, 5", contact.address)
            assertEquals("важная заметка", contact.note)
            assertEquals("content://media/photo/7", contact.photoUri)
        }
    }

    @Test fun `rows without any name or contact id are skipped`() {
        cursorByAuthority = {
            matrix(
                arrayOf("display_name", "number"),
                arrayOf(null, "+79161111111"),
                arrayOf("  ", "+79162222222"),
                arrayOf("Иван Петров", "+79163333333"),
            )
        }
        runBlocking {
            val contacts = source.contacts()
            assertEquals(listOf("Иван Петров"), contacts.map { it.name })
        }
    }

    @Test fun `standard contacts authority and blank authorities are never queried`() {
        source.authorityProvider = { listOf("", "com.android.contacts", "vendor.flat") }
        cursorByAuthority = {
            matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
        }
        runBlocking {
            source.contacts()
        }
        assertEquals(listOf("vendor.flat"), queriedAuthorities)
    }

    @Test fun `provider errors degrade to empty instead of throwing`() {
        queryError = SecurityException("nope")
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
        }
    }

    @Test fun `authority discovery failure degrades to empty`() {
        source.authorityProvider = { error("pm gone") }
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
        }
        assertTrue(queriedAuthorities.isEmpty())
    }

    // D1.3: the vendor success TTL rose from 60 s to the 5-minute PBAP TTL.
    @Test fun `contacts are cached for the five minute ttl and clearCache drops the cache`() {
        assertEquals(PbapContactsSource.CACHE_TTL_MS, VendorContactsSource.CACHE_TTL_MS)
        assertEquals(300_000L, VendorContactsSource.CACHE_TTL_MS)
        cursorByAuthority = {
            matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
        }
        runBlocking {
            source.contacts()
            source.contacts()
            assertEquals(1, queriedAuthorities.size)
            now += VendorContactsSource.CACHE_TTL_MS
            source.contacts()
            assertEquals("still fresh at the exact TTL boundary", 1, queriedAuthorities.size)
            now += 1
            source.contacts()
            assertEquals(2, queriedAuthorities.size)
            source.clearCache()
            source.contacts()
            assertEquals(3, queriedAuthorities.size)
        }
    }

    // D1.3: a failed discovery is cached only for the brief failure window, so a transient
    // PackageManager failure retries shortly instead of suppressing lookups for 5 minutes.
    @Test fun `failed discovery caches only for the failure ttl then retries`() {
        assertEquals(PbapContactsSource.FAILURE_RETRY_MS, VendorContactsSource.FAILURE_RETRY_MS)
        var discoveries = 0
        source.authorityProvider = { discoveries++; error("pm gone") }
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
            assertEquals(1, discoveries)
            source.contacts()
            assertEquals("inside the failure window no rediscovery happens", 1, discoveries)
            now += VendorContactsSource.FAILURE_RETRY_MS
            source.contacts()
            assertEquals("still inside the failure window at its boundary", 1, discoveries)
            now += 1
            source.contacts()
            assertEquals(2, discoveries)
        }
    }

    // Review follow-up: an empty merged result returns an empty list but caches only for the
    // failure TTL (30 s), not the 5-minute success TTL — a provider that has not synced yet
    // must not suppress vendor lookups for five minutes. Inside the failure window no
    // re-query happens even once the provider has contacts; after it expires the retry
    // queries again and picks the contacts up.
    @Test fun `empty merged result caches only for the failure ttl then retries`() {
        assertEquals(30_000L, VendorContactsSource.FAILURE_RETRY_MS)
        var serveContact = false
        cursorByAuthority = {
            if (serveContact) {
                matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
            } else {
                MatrixCursor(arrayOf("display_name", "number"))
            }
        }
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
            assertEquals(1, queriedAuthorities.size)
            serveContact = true
            assertEquals(emptyList<Contact>(), source.contacts())
            assertEquals("inside the failure window no requery happens", 1, queriedAuthorities.size)
            now += VendorContactsSource.FAILURE_RETRY_MS
            source.contacts()
            assertEquals("still inside the failure window at its boundary", 1, queriedAuthorities.size)
            now += 1
            assertEquals(listOf("Иван Петров"), source.contacts().map { it.name })
            assertEquals("after the failure TTL the empty result is retried", 2, queriedAuthorities.size)
        }
    }

    // Review follow-up, same null-result contract through the no-authorities branch: an
    // empty discovery result merges to nothing and likewise caches only for the failure
    // TTL, so discovery reruns instead of being suppressed for the 5-minute success TTL.
    @Test fun `no discovered authorities caches only for the failure ttl then retries discovery`() {
        var discoveries = 0
        source.authorityProvider = { discoveries++; emptyList() }
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
            assertEquals(1, discoveries)
            assertTrue(queriedAuthorities.isEmpty())
            source.contacts()
            assertEquals("inside the failure window no rediscovery happens", 1, discoveries)
            now += VendorContactsSource.FAILURE_RETRY_MS
            source.contacts()
            assertEquals("still inside the failure window at its boundary", 1, discoveries)
            now += 1
            assertEquals(emptyList<Contact>(), source.contacts())
            assertEquals("after the failure TTL discovery retries", 2, discoveries)
        }
    }

    // D1.3/D1.4 at the source layer: a caller whose deadline passes while the vendor fetch
    // is still running sees Loading, the app-scoped fetch keeps running, fills the cache,
    // and the next caller hits that cache with no second query round.
    @Test fun `deadline passes during the vendor fetch giving Loading then the next caller hits the cache`() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val slowResolver = mockk<ContentResolver> {
            every { query(any<Uri>(), any(), any(), any(), any()) } answers {
                queriedAuthorities += firstArg<Uri>().authority.orEmpty()
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
            }
        }
        val slow = VendorContactsSource(context, kotlinx.coroutines.Dispatchers.Default).apply {
            contentResolver = slowResolver
            authorityProvider = { listOf("vendor.flat") }
            nowMs = { now }
            wallClockMs = { now }
        }
        runBlocking {
            val first = async(kotlinx.coroutines.Dispatchers.Default) { slow.load(deadlineMs = now + 100L) }
            assertTrue("fetch started", started.await(5, TimeUnit.SECONDS))
            val outcome = first.await()
            assertEquals(ContactsLayerOutcome.Loading, outcome)
            release.countDown()
            val second = slow.load()
            assertEquals(listOf("Иван Петров"), (second as ContactsLayerOutcome.Loaded).contacts.map { it.name })
            assertEquals("one shared fetch filled the cache", 1, queriedAuthorities.size)
        }
    }

    // D1.3: cancelling the waiting caller does not cancel the app-scoped fetch; it still
    // fills the cache for the next caller and no second query round runs.
    @Test fun `caller cancellation does not cancel the app scoped vendor fetch`() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val slowResolver = mockk<ContentResolver> {
            every { query(any<Uri>(), any(), any(), any(), any()) } answers {
                queriedAuthorities += firstArg<Uri>().authority.orEmpty()
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
            }
        }
        val slow = VendorContactsSource(context, kotlinx.coroutines.Dispatchers.Default).apply {
            contentResolver = slowResolver
            authorityProvider = { listOf("vendor.flat") }
            nowMs = { now }
        }
        runBlocking {
            val waiting = async(kotlinx.coroutines.Dispatchers.Default) { slow.contacts() }
            assertTrue("fetch started", started.await(5, TimeUnit.SECONDS))
            waiting.cancel()
            runCatching { waiting.await() }
            release.countDown()
            val contacts = slow.contacts()
            assertEquals(listOf("Иван Петров"), contacts.map { it.name })
            assertEquals("cancelled caller did not restart the fetch", 1, queriedAuthorities.size)
        }
    }

    @Test fun `discovery includes exported relevant providers and the byd allowlist when installed`() {
        val ownPackage = context.packageName
        fun pkg(name: String, vararg providers: ProviderInfo): PackageInfo = PackageInfo().apply {
            packageName = name
            this.providers = providers
            applicationInfo = ApplicationInfo()
        }
        fun provider(authority: String, exported: Boolean) = ProviderInfo().apply {
            this.authority = authority
            this.exported = exported
        }
        val pm = mockk<PackageManager> {
            every { getInstalledPackages(PackageManager.GET_PROVIDERS) } returns listOf(
                pkg("com.byd.bluetoothcall", provider("custom.byd.bt", true), provider("hidden.byd.bt", false)),
                pkg("com.example.contacts", provider("com.example.contacts.provider", true)),
                pkg(ownPackage, provider("com.own.provider", true)),
                pkg("org.unrelated.player", provider("org.unrelated.player.provider", true)),
            )
        }
        source.packageManager = pm
        source.authorityProvider = { defaultAuthorityProvider() }
        cursorByAuthority = {
            matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
        }
        runBlocking {
            source.contacts()
        }
        assertTrue("custom.byd.bt queried: $queriedAuthorities", "custom.byd.bt" in queriedAuthorities)
        assertTrue("com.example.contacts.provider queried: $queriedAuthorities", "com.example.contacts.provider" in queriedAuthorities)
        assertTrue("unrelated provider skipped: $queriedAuthorities", "org.unrelated.player.provider" !in queriedAuthorities)
        assertTrue("non-exported provider skipped: $queriedAuthorities", "hidden.byd.bt" !in queriedAuthorities)
        assertTrue("known byd authority added when installed: $queriedAuthorities", "com.byd.bluetoothcall" in queriedAuthorities)
    }

    @Test fun `discovery omits the byd allowlist authority when the package is absent`() {
        fun pkg(name: String, vararg providers: ProviderInfo): PackageInfo = PackageInfo().apply {
            packageName = name
            this.providers = providers
            applicationInfo = ApplicationInfo()
        }
        fun provider(authority: String, exported: Boolean) = ProviderInfo().apply {
            this.authority = authority
            this.exported = exported
        }
        val pm = mockk<PackageManager> {
            every { getInstalledPackages(PackageManager.GET_PROVIDERS) } returns listOf(
                pkg("com.example.contacts", provider("com.example.contacts.provider", true)),
            )
        }
        source.packageManager = pm
        source.authorityProvider = { defaultAuthorityProvider() }
        cursorByAuthority = {
            matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
        }
        runBlocking {
            source.contacts()
        }
        assertTrue("relevant provider queried: $queriedAuthorities", "com.example.contacts.provider" in queriedAuthorities)
        assertTrue(
            "absent byd package must not add its allowlist authority: $queriedAuthorities",
            "com.byd.bluetoothcall" !in queriedAuthorities,
        )
    }

    @Test fun `known authorities are queried first with trimming and duplicates removed`() {
        source.authorityProvider = {
            listOf(
                "zzz.unknown",
                " com.byd.bluetoothcall.phonebook ",
                "com.byd.bluetoothcall",
                "zzz.unknown",
                "",
                "com.android.contacts",
                "aaa.unknown",
            )
        }
        cursorByAuthority = {
            matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
        }
        runBlocking { source.contacts() }
        assertEquals(
            listOf(
                "com.byd.bluetoothcall.phonebook",
                "com.byd.bluetoothcall",
                "zzz.unknown",
                "aaa.unknown",
            ),
            queriedAuthorities,
        )
    }

    @Test fun `authority discovery is capped at six with known authorities first`() {
        source.authorityProvider = {
            listOf(
                "u1.unknown", "u2.unknown", "u3.unknown", "u4.unknown",
                "u5.unknown", "u6.unknown", "u7.unknown", "com.byd.bluetoothcall",
            )
        }
        cursorByAuthority = {
            matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
        }
        runBlocking { source.contacts() }
        assertEquals(6, queriedAuthorities.size)
        assertEquals("com.byd.bluetoothcall", queriedAuthorities.first())
        assertEquals(
            listOf("u1.unknown", "u2.unknown", "u3.unknown", "u4.unknown", "u5.unknown"),
            queriedAuthorities.drop(1),
        )
    }

    @Test fun `rows per authority are capped at two thousand`() {
        cursorByAuthority = {
            val cursor = MatrixCursor(arrayOf("display_name", "number"))
            for (i in 1..2_001) cursor.addRow(arrayOf<Any?>("Контакт $i", "+79160000001"))
            cursor
        }
        runBlocking {
            val contacts = source.contacts()
            assertEquals(2_000, contacts.size)
            assertTrue(contacts.none { it.name == "Контакт 2001" })
            assertTrue(contacts.any { it.name == "Контакт 2000" })
        }
    }

    @Test fun `cancellation from a provider query propagates instead of degrading to empty`() {
        queryError = kotlinx.coroutines.CancellationException("cancelled")
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            runBlocking { source.contacts() }
        }
    }

    @Test fun `concurrent readers coalesce behind the cache mutex into one query round`() {
        val slowResolver = mockk<ContentResolver> {
            every { query(any<Uri>(), any(), any(), any(), any()) } answers {
                // Widen the race window: without the mutex every concurrent reader would
                // see an empty cache and issue its own query round.
                Thread.sleep(50)
                queriedAuthorities += firstArg<Uri>().authority.orEmpty()
                matrix(arrayOf("display_name", "number"), arrayOf("Иван Петров", "+79161111111"))
            }
        }
        val concurrent = VendorContactsSource(context, kotlinx.coroutines.Dispatchers.Default).apply {
            contentResolver = slowResolver
            authorityProvider = { listOf("vendor.flat") }
            nowMs = { now }
        }
        runBlocking {
            val results = kotlinx.coroutines.coroutineScope {
                (1..5).map { async { concurrent.contacts() } }.map { it.await() }
            }
            assertTrue(results.all { it.single().name == "Иван Петров" })
        }
        assertEquals(1, queriedAuthorities.size)
    }
}
