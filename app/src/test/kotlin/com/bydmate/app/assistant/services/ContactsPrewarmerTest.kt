package com.bydmate.app.assistant.services

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.contacts.ContactsLayerOutcome
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.agent.contacts.VendorContactsSource
import com.bydmate.app.assistant.core.AssistantBudgets
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D1.5 prewarm triggers over the real [PbapContactsSource]/[VendorContactsSource] single-flight
 * caches: session start, ACL connect + 30 s, once per TTL, no phone no prewarm, and an ACL
 * disconnect cancelling the pending/running prewarm and dropping the vendor cache. Virtual
 * time drives the delayed trigger; the in-flight disconnect case blocks a real resolver latch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ContactsPrewarmerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Real sources with counting/blocking seams; the mutable vars steer time and connectivity. */
    private inner class Fixture(dispatcher: CoroutineDispatcher, blockVendor: CountDownLatch? = null) {
        var vendorNow = 500_000L
        var pbapNow = 500_000L
        var connected = true

        // Counted on fetch threads, read on the test thread: atomic.
        val queries = AtomicInteger(0)
        val attempts = AtomicInteger(0)
        val vendorStarted = CountDownLatch(1)

        val vendorResolver = mockk<ContentResolver> {
            every { query(any<Uri>(), any(), any(), any(), any()) } answers {
                queries.incrementAndGet()
                vendorStarted.countDown()
                blockVendor?.await(10, TimeUnit.SECONDS)
                MatrixCursor(arrayOf("display_name", "number")).apply {
                    addRow(arrayOf("Anna de Vries", "+31612345678"))
                }
            }
        }

        val vendor: VendorContactsSource = VendorContactsSource(context, dispatcher).apply {
            contentResolver = vendorResolver
            packageManager = mockk<PackageManager>()
            authorityProvider = { listOf("vendor.flat") }
            nowMs = { vendorNow }
        }

        private val device = mockk<BluetoothDevice> { every { address } returns "AA:00:00:00:00:01" }
        private val adapter = mockk<BluetoothAdapter> {
            every { isEnabled } returns true
            every { bondedDevices } returns setOf(device)
            every { cancelDiscovery() } returns true
            every { getRemoteDevice(any<String>()) } returns device
            every { getProfileConnectionState(any()) } returns BluetoothProfile.STATE_DISCONNECTED
        }

        val pbap: PbapContactsSource = PbapContactsSource(
            context,
            dispatcher,
            CoroutineScope(SupervisorJob() + dispatcher),
        ).apply {
            adapterProvider = { adapter }
            connectedAddresses = { if (connected) setOf("AA:00:00:00:00:01") else emptySet() }
            socketFactory = { _, _ ->
                attempts.incrementAndGet()
                mockk<BluetoothSocket> {
                    every { connect() } answers { Unit }
                    every { close() } answers { Unit }
                    every { inputStream } returns ByteArrayInputStream(byteArrayOf(1))
                    every { outputStream } returns ByteArrayOutputStream()
                }
            }
            obexClientFactory = {
                mockk {
                    every { fetchPhonebook(any(), any()) } returns byteArrayOf(1, 2, 3)
                }
            }
            vCardParser = {
                listOf(Contact(0, "Anna de Vries", listOf(ContactPhone("+31612345678", "+31612345678", 2))))
            }
            nowMs = { pbapNow }
        }

        val prewarmer = ContactsPrewarmer(pbap, vendor, CoroutineScope(SupervisorJob() + dispatcher))
    }

    @Test
    fun `session start prewarms both layers once while they stay fresh`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals("fresh caches are not refetched on a second session", 1, f.queries.get())
        assertEquals(1, f.attempts.get())
    }

    @Test
    fun `session start does nothing when no phone is connected`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.connected = false
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(0, f.queries.get())
        assertEquals(0, f.attempts.get())
    }

    @Test
    fun `acl connect prewarms after the thirty second delay and not before`() = runTest {
        assertEquals(30_000L, AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(29_999L)
        runCurrent()
        assertEquals("no prewarm before the delay elapses", 0, f.queries.get())
        assertEquals(0, f.attempts.get())
        testScheduler.advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())
    }

    @Test
    fun `prewarm fires again after both caches pass their ttl`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.vendorNow += VendorContactsSource.CACHE_TTL_MS + 1
        f.pbapNow += PbapContactsSource.CACHE_TTL_MS + 1
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(2, f.queries.get())
        assertEquals(2, f.attempts.get())
    }

    // Only the vendor cache expired: the prewarm still runs, the vendor layer refetches,
    // and the PBAP layer answers from its own fresh cache without a socket attempt.
    @Test
    fun `prewarm with only the vendor cache expired refetches vendor only`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.vendorNow += VendorContactsSource.CACHE_TTL_MS + 1
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(2, f.queries.get())
        assertEquals("pbap cache still fresh, no socket attempt", 1, f.attempts.get())
    }

    @Test
    fun `acl disconnect cancels the pending delayed prewarm and drops the vendor cache`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertTrue(f.vendor.hasFreshCache())

        f.pbap.onAclDisconnected?.invoke()
        assertFalse("disconnect drops the vendor cache", f.vendor.hasFreshCache())

        // A fresh connect schedules a delayed prewarm; disconnecting before it fires
        // cancels it, so no fetch ever starts for that connect.
        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(10_000L)
        f.pbap.onAclDisconnected?.invoke()
        testScheduler.advanceTimeBy(60_000L)
        advanceUntilIdle()
        assertEquals("cancelled delayed prewarm never queried again", 1, f.queries.get())
    }

    // Real threads: the vendor fetch is blocked mid-query when the disconnect lands. The
    // prewarmer cancels its wait and clears the vendor cache, which cancels the app-scoped
    // fetch; its late result must not be committed, and the next load refetches. No settle
    // sleep is needed: clearCache drops the cache synchronously, and the next load either
    // joins the discarded flight's replacement or reads the refilled cache — either way it
    // returns only after a committed fetch, with exactly one refetch query.
    @Test(timeout = 60_000)
    fun `acl disconnect during the vendor fetch discards its result`() {
        val release = CountDownLatch(1)
        val f = Fixture(Dispatchers.Default, blockVendor = release)
        runBlocking {
            f.prewarmer.onSessionListening()
            assertTrue("vendor fetch started", f.vendorStarted.await(5, TimeUnit.SECONDS))
            f.pbap.onAclDisconnected?.invoke()
            assertFalse("disconnect dropped the vendor cache synchronously", f.vendor.hasFreshCache())
            release.countDown()
            val outcome = f.vendor.load()
            assertTrue(outcome is ContactsLayerOutcome.Loaded)
            assertEquals("next load refetched exactly once after the discard", 2, f.queries.get())
        }
    }

    // D1.5 single-flight: overlapping triggers (a second session start plus an ACL connect
    // scheduling its delayed prewarm) while the first prewarm is still blocked must not
    // start a second fetch; the delayed trigger is cancelled by the closing disconnect.
    @Test(timeout = 60_000)
    fun `overlapping prewarm triggers share the single in-flight prewarm`() {
        val release = CountDownLatch(1)
        val f = Fixture(Dispatchers.Default, blockVendor = release)
        runBlocking {
            f.prewarmer.onSessionListening()
            assertTrue("first prewarm fetch started", f.vendorStarted.await(5, TimeUnit.SECONDS))
            f.prewarmer.onSessionListening()
            f.pbap.onAclConnected?.invoke()
            release.countDown()
            // load() returns only after the shared fetch commits, so the query count is settled.
            assertTrue(f.vendor.load() is ContactsLayerOutcome.Loaded)
            assertEquals("one fetch for overlapping triggers", 1, f.queries.get())
            f.pbap.onAclDisconnected?.invoke()
        }
    }

    // D1.5 once per TTL on the ACL path: a reconnect whose delayed prewarm fires while both
    // caches are still fresh must not fetch again.
    @Test
    fun `acl reconnect while caches are fresh does not prewarm again`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        advanceUntilIdle()
        assertEquals("fresh caches suppress the delayed ACL prewarm too", 1, f.queries.get())
        assertEquals(1, f.attempts.get())
    }
}
