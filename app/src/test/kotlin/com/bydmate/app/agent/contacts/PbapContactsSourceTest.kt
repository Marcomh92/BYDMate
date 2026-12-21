package com.bydmate.app.agent.contacts

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * U4 PBAP source containment: unavailable/disabled Bluetooth is an empty list (never a
 * throw), connected devices are tried first (at most three), successes cache for the TTL,
 * failures only briefly, and a hung exchange times out, closes its socket and frees the lock.
 * The D1 single-flight tests below use real IO threads and explicit latches because the
 * fake socket/OBEX seams genuinely block; all latch waits are bounded.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PbapContactsSourceTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var now = 1_000_000L

    // Written from IO fetch threads and read from the test thread: synchronized lists.
    private val attemptedDevices = Collections.synchronizedList(mutableListOf<String>())
    private val attemptedUuids = Collections.synchronizedList(mutableListOf<UUID>())

    // D1 latch coordination: counted down by the socket factory / blocking OBEX mock on
    // the fetch thread, awaited (bounded) by the test thread — no sleep-based sync.
    private var attemptStarted = CountDownLatch(1)
    private var exchangeArmed = CountDownLatch(1)
    private val sockets = mutableListOf<FakeSocket>()
    private var obexResult: ByteArray? = byteArrayOf(1, 2, 3)
    private var obexError: Throwable? = null
    private var parserContacts: List<Contact> = listOf(stubContact("Иван PBAP"))

    private fun stubContact(name: String) = Contact(
        0, name,
        listOf(ContactPhone("+79161234567", "+79161234567", 2)),
    )

    private inner class FakeSocket(val address: String, var connectError: Throwable? = null) {
        val closed = AtomicBoolean(false)
        val input = ByteArrayInputStream(byteArrayOf(9))
        val output = ByteArrayOutputStream()
        val mock: BluetoothSocket = mockk {
            every { connect() } answers { connectError?.let { throw it }; Unit }
            // A real socket close unblocks a stuck read; emulate that for the latch-blocked fetch.
            every { close() } answers { closed.set(true); exchangeLatch.countDown(); Unit }
            every { inputStream } returns input
            every { outputStream } returns output
        }
    }

    private fun device(address: String): BluetoothDevice = mockk {
        every { this@mockk.address } returns address
    }

    private lateinit var source: PbapContactsSource

    private fun newSource(adapter: BluetoothAdapter?, io: kotlinx.coroutines.CoroutineDispatcher = UnconfinedTestDispatcher()): PbapContactsSource {
        val created = PbapContactsSource(context, io)
        created.adapterProvider = { adapter }
        created.connectedAddresses = { connectedNow }
        created.socketFactory = { dev, uuid ->
            attemptedDevices += dev.address
            attemptedUuids += uuid
            attemptStarted.countDown()
            val socket = socketFor(dev.address)
            socket.mock
        }
        created.obexClientFactory = {
            mockk {
                every { fetchPhonebook(any(), any()) } answers {
                    obexError?.let { throw it }
                    if (blocking.get()) {
                        // Fresh latch per attempt: this attempt's socket close releases it,
                        // the next uuid attempt blocks on its own latch and times out too.
                        val latch = CountDownLatch(1)
                        exchangeLatch = latch
                        exchangeArmed.countDown()
                        latch.await(10, TimeUnit.SECONDS)
                        byteArrayOf(7)
                    } else {
                        obexResult
                    }
                }
            }
        }
        created.vCardParser = { parserContacts }
        created.nowMs = { now }
        return created
    }

    private var connectedNow: Set<String> = emptySet()
    private val socketOverrides = mutableMapOf<String, FakeSocket>()
    private val blocking = AtomicBoolean(false)

    // Assigned on the fetch thread, counted down from the socket close / test thread;
    // volatile plus the exchangeArmed latch give the happens-before the tests rely on.
    @Volatile private var exchangeLatch = CountDownLatch(1)

    private fun socketFor(address: String): FakeSocket =
        socketOverrides.getOrPut(address) { FakeSocket(address) }.also { sockets += it }

    private fun adapterOf(enabled: Boolean = true, vararg devices: BluetoothDevice): BluetoothAdapter = mockk {
        every { isEnabled } returns enabled
        every { bondedDevices } returns devices.toSet()
        every { cancelDiscovery() } returns true
        every { getRemoteDevice(any<String>()) } answers { device(firstArg()) }
    }

    @Before fun resetState() {
        now = 1_000_000L
        attemptedDevices.clear()
        attemptedUuids.clear()
        sockets.clear()
        socketOverrides.clear()
        connectedNow = emptySet()
        obexResult = byteArrayOf(1, 2, 3)
        obexError = null
        parserContacts = listOf(stubContact("Иван PBAP"))
        blocking.set(false)
        exchangeLatch = CountDownLatch(1)
        attemptStarted = CountDownLatch(1)
        exchangeArmed = CountDownLatch(1)
    }

    @Test fun `missing adapter yields empty without touching a socket`() {
        source = newSource(null)
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
        }
        assertTrue(attemptedDevices.isEmpty())
    }

    @Test fun `disabled adapter yields empty without touching a socket`() {
        source = newSource(adapterOf(enabled = false, device("AA:00:00:00:00:01")))
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
        }
        assertTrue(attemptedDevices.isEmpty())
    }

    @Test fun `no bonded and no connected devices yields empty`() {
        source = newSource(adapterOf(enabled = true))
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
        }
        assertTrue(attemptedDevices.isEmpty())
    }

    @Test fun `successful fetch returns parsed contacts`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
    }

    @Test fun `connected device is attempted before bonded ones`() {
        connectedNow = setOf("AA:00:00:00:00:02")
        source = newSource(
            adapterOf(
                enabled = true,
                device("AA:00:00:00:00:01"),
                device("AA:00:00:00:00:02"),
                device("AA:00:00:00:00:03"),
            ),
        )
        obexResult = null
        runBlocking { source.contacts() }
        assertEquals("AA:00:00:00:00:02", attemptedDevices.first())
    }

    @Test fun `at most three devices are attempted when every fetch fails`() {
        source = newSource(
            adapterOf(
                enabled = true,
                device("AA:00:00:00:00:01"),
                device("AA:00:00:00:00:02"),
                device("AA:00:00:00:00:03"),
                device("AA:00:00:00:00:04"),
                device("AA:00:00:00:00:05"),
            ),
        )
        obexResult = null
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
        }
        assertEquals(3, attemptedDevices.toSet().size)
    }

    @Test fun `second obex uuid is tried after the first socket fails to connect`() {
        val addr = "AA:00:00:00:00:01"
        val failing = FakeSocket(addr, connectError = IOException("refused"))
        var first = true
        source = newSource(adapterOf(enabled = true, device(addr)))
        source.socketFactory = { dev, uuid ->
            attemptedDevices += dev.address
            attemptedUuids += uuid
            if (first) {
                first = false
                failing.mock
            } else {
                socketFor(dev.address).mock
            }
        }
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
        assertEquals(PbapObexClient.SERVICE_UUIDS, attemptedUuids)
    }

    @Test fun `socket factory security errors are contained per device`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01"), device("AA:00:00:00:00:02")))
        val good = source.socketFactory
        source.socketFactory = { dev, uuid ->
            if (dev.address.endsWith("01")) throw SecurityException("denied")
            good(dev, uuid)
        }
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
    }

    @Test fun `successful result is cached until the ttl boundary then refetched`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking {
            source.contacts()
            val callsAfterFirst = attemptedDevices.size
            source.contacts()
            assertEquals(callsAfterFirst, attemptedDevices.size)
            now += PbapContactsSource.CACHE_TTL_MS
            source.contacts()
            assertEquals(callsAfterFirst, attemptedDevices.size)
            now += 1
            source.contacts()
            assertTrue(attemptedDevices.size > callsAfterFirst)
        }
    }

    @Test fun `failed fetch caches only briefly then retries`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        obexResult = null
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
            val callsAfterFirst = attemptedDevices.size
            source.contacts()
            assertEquals(callsAfterFirst, attemptedDevices.size)
            now += PbapContactsSource.FAILURE_RETRY_MS + 1
            source.contacts()
            assertTrue(attemptedDevices.size > callsAfterFirst)
        }
    }

    // An empty parse is a failed attempt, not a 5-minute success: both UUIDs are tried,
    // the empty result is cached only for the brief failure window, then retried.
    @Test fun `empty parsed phonebook retries both uuids and caches only briefly`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        parserContacts = emptyList()
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
            assertEquals(PbapObexClient.SERVICE_UUIDS.size, attemptedUuids.size)
            val calls = attemptedDevices.size
            source.contacts()
            assertEquals("inside the brief failure window no refetch happens", calls, attemptedDevices.size)
            now += PbapContactsSource.FAILURE_RETRY_MS + 1
            source.contacts()
            assertTrue(
                "past the failure window (still inside 5 minutes) the source retries",
                attemptedDevices.size > calls,
            )
        }
    }

    @Test fun `empty attempt continues to the next device and returns its phonebook`() {
        source = newSource(
            adapterOf(
                enabled = true,
                device("AA:00:00:00:00:01"),
                device("AA:00:00:00:00:02"),
            ),
        )
        var parses = 0
        source.vCardParser = {
            parses++
            if (parses <= PbapObexClient.SERVICE_UUIDS.size) emptyList() else listOf(stubContact("Иван PBAP"))
        }
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
        assertTrue(
            "both devices were attempted: $attemptedDevices",
            attemptedDevices.toSet().size == 2,
        )
    }

    @Test fun `successful fetch closes its socket`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
        assertTrue("finally must close the socket", sockets.isNotEmpty() && sockets.all { it.closed.get() })
    }

    // The total budget caps the whole multi-attempt fetch: with a huge per-attempt cap but a
    // tiny total budget, the first hung attempt times out at the remaining budget and no
    // second UUID attempt is started.
    @Test fun `total budget bounds the whole fetch across attempts`() {
        val addr = "AA:00:00:00:00:01"
        source = newSource(adapterOf(enabled = true, device(addr)), Dispatchers.IO)
        source.fetchTimeoutMs = 60_000L
        source.totalTimeoutMs = 200L
        source.nowMs = { System.currentTimeMillis() }
        blocking.set(true)
        try {
            runBlocking {
                val started = System.currentTimeMillis()
                val result = source.contacts()
                val elapsed = System.currentTimeMillis() - started
                assertEquals(emptyList<Contact>(), result)
                // The 200 ms budget is a real withTimeoutOrNull on Dispatchers.IO (the fake
                // exchange blocks a latch, so virtual dispatch would deadlock the scheduler
                // thread); the deterministic pin is the single-attempt assertion below.
                assertTrue("total budget took ${elapsed}ms", elapsed < 2_000)
                assertEquals("no second attempt starts past the total budget", 1, attemptedUuids.size)
                assertTrue(sockets.any { it.closed.get() })
            }
        } finally {
            blocking.set(false)
            exchangeLatch.countDown()
        }
    }

    @Test fun `total timeout constant is ten seconds`() {
        assertEquals(10_000L, PbapContactsSource.TOTAL_TIMEOUT_MS)
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        assertEquals(PbapContactsSource.TOTAL_TIMEOUT_MS, source.totalTimeoutMs)
        assertEquals(8_000L, source.fetchTimeoutMs)
    }

    @Test fun `clearCache forces a refetch inside the ttl`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking {
            source.contacts()
            val calls = attemptedDevices.size
            source.clearCache()
            source.contacts()
            assertTrue(attemptedDevices.size > calls)
        }
    }

    @Test fun `hung exchange times out closes the socket and frees the source`() {
        val addr = "AA:00:00:00:00:01"
        source = newSource(adapterOf(enabled = true, device(addr)), Dispatchers.IO)
        source.fetchTimeoutMs = 150
        source.nowMs = { System.currentTimeMillis() }
        blocking.set(true)
        try {
            runBlocking {
                val started = System.currentTimeMillis()
                val result = source.contacts()
                val elapsed = System.currentTimeMillis() - started
                assertEquals(emptyList<Contact>(), result)
                assertTrue("timeout took ${elapsed}ms", elapsed < 5_000)
                assertTrue(sockets.any { it.closed.get() })
                // The mutex must be free and the failure cache must not wedge later calls:
                // after clearing, an unblocked fetch succeeds promptly.
                blocking.set(false)
                exchangeLatch.countDown()
                source.clearCache()
                assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
            }
        } finally {
            blocking.set(false)
            exchangeLatch.countDown()
        }
    }

    // -- U4/M4: ACL receiver, cancellation, cache transitions, normalization --

    private fun aclSource(adapter: BluetoothAdapter): PbapContactsSource {
        // Like newSource but the connectedAddresses seam keeps its production default,
        // which reads the receiver-maintained connected set.
        val created = PbapContactsSource(context, UnconfinedTestDispatcher())
        created.adapterProvider = { adapter }
        created.socketFactory = { dev, uuid ->
            attemptedUuids += uuid
            attemptedDevices += dev.address
            attemptStarted.countDown()
            socketFor(dev.address).mock
        }
        created.obexClientFactory = {
            mockk { every { fetchPhonebook(any(), any()) } returns obexResult }
        }
        created.vCardParser = { parserContacts }
        created.nowMs = { now }
        return created
    }

    private fun broadcastAcl(action: String, dev: BluetoothDevice) {
        context.sendBroadcast(
            Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, dev),
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `acl connected broadcast makes its device preferred and clears the cache`() {
        val addrA = "AA:00:00:00:00:01"
        val addrB = "AA:00:00:00:00:02"
        val acl = aclSource(adapterOf(enabled = true, device(addrA), device(addrB)))
        runBlocking { acl.contacts() }
        assertEquals(addrA, attemptedDevices.first())
        attemptedDevices.clear()

        // Lowercase on the wire: the receiver normalizes before storing/preferring.
        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device("aa:00:00:00:00:02"))
        runBlocking { acl.contacts() }

        assertEquals(
            "connected device is attempted first after the ACL broadcast cleared the cache",
            addrB,
            attemptedDevices.first(),
        )
    }

    @Test fun `acl disconnected broadcast drops preference and clears the cache`() {
        val addrA = "AA:00:00:00:00:01"
        val addrB = "AA:00:00:00:00:02"
        val acl = aclSource(adapterOf(enabled = true, device(addrA), device(addrB)))
        broadcastAcl(BluetoothDevice.ACTION_ACL_CONNECTED, device(addrB))
        runBlocking { acl.contacts() }
        assertEquals(addrB, attemptedDevices.first())
        attemptedDevices.clear()

        broadcastAcl(BluetoothDevice.ACTION_ACL_DISCONNECTED, device(addrB))
        runBlocking { acl.contacts() }

        assertEquals(addrA, attemptedDevices.first())
    }

    @Test fun `cancellation from the exchange propagates closes the socket and wedges no cache`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        obexError = kotlinx.coroutines.CancellationException("cancelled mid-exchange")
        var thrown: Throwable? = null
        runBlocking {
            try {
                source.contacts()
            } catch (e: kotlinx.coroutines.CancellationException) {
                thrown = e
            }
        }
        assertEquals("cancelled mid-exchange", thrown?.message)
        assertTrue("socket must be closed on cancellation", sockets.any { it.closed.get() })

        obexError = null
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
    }

    @Test fun `expired success replaced by a failed refetch returns empty and caches failure briefly`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking { assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name }) }

        now += PbapContactsSource.CACHE_TTL_MS + 1
        obexResult = null
        runBlocking {
            assertEquals(
                "a failed refetch must not serve the stale success",
                emptyList<Contact>(),
                source.contacts(),
            )
            val callsAfterFailure = attemptedDevices.size
            assertEquals(emptyList<Contact>(), source.contacts())
            assertEquals(
                "the failure entry serves the retry window without new attempts",
                callsAfterFailure,
                attemptedDevices.size,
            )
            now += PbapContactsSource.FAILURE_RETRY_MS + 1
            obexResult = byteArrayOf(1, 2, 3)
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
    }

    @Test fun `connected addresses are normalized before preference and cache matching`() {
        connectedNow = setOf("  aa:00:00:00:00:02 ")
        source = newSource(
            adapterOf(
                enabled = true,
                device("AA:00:00:00:00:01"),
                device("AA:00:00:00:00:02"),
            ),
        )
        runBlocking {
            source.contacts()
            assertEquals("lowercase connected address still preferred", "AA:00:00:00:00:02", attemptedDevices.first())
            val calls = attemptedDevices.size
            source.contacts()
            assertEquals("normalized cache address still matches inside the ttl", calls, attemptedDevices.size)
        }
    }

    @Test fun `connected but unbonded address is resolved through the adapter and attempted`() {
        connectedNow = setOf("AA:00:00:00:00:09")
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        obexResult = null
        runBlocking { source.contacts() }
        assertEquals("AA:00:00:00:00:09", attemptedDevices.first())
    }

    // -- D1: deadline-aware single-flight PBAP fetch (app-scoped, cache on completion) --
    // Synchronization is latch-based only: the timed load runs async, the test awaits
    // attemptStarted/exchangeArmed (bounded) before asserting or releasing the exchange,
    // so no assertion depends on dispatch speed or fixed sleeps.

    private fun awaitFetchBlocked() {
        assertTrue("pbap attempt started", attemptStarted.await(5, TimeUnit.SECONDS))
        assertTrue("blocking exchange latch armed", exchangeArmed.await(5, TimeUnit.SECONDS))
    }

    // D1.3/D1.4: the deadline passes while the cold fetch runs -> Loading, and the fetch
    // keeps running, fills the cache, and serves the next caller with no second fetch.
    @Test(timeout = 60_000)
    fun `deadline during the cold fetch gives Loading then the next load hits the cache`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")), Dispatchers.IO)
        val wallNow = 7_000_000L
        source.wallClockMs = { wallNow }
        blocking.set(true)
        try {
            runBlocking {
                val timed = async(Dispatchers.Default) { source.load(deadlineMs = wallNow + 150L) }
                // The fetch is provably blocked mid-exchange before the deadline result
                // is asserted, so Loading cannot be a dispatch-speed artifact.
                awaitFetchBlocked()
                assertEquals(ContactsLayerOutcome.Loading, timed.await())
                assertEquals("fetch is running in the background", 1, attemptedUuids.size)
                blocking.set(false)
                exchangeLatch.countDown()
                val second = source.load()
                assertEquals(
                    listOf("Иван PBAP"),
                    (second as ContactsLayerOutcome.Loaded).contacts.map { it.name },
                )
                assertEquals("no second fetch after the first completed", 1, attemptedUuids.size)
            }
        } finally {
            blocking.set(false)
            exchangeLatch.countDown()
        }
    }

    // D1.3: cancelling the waiting caller leaves the app-scoped fetch running; it still
    // fills the cache, so the next caller is served without another socket attempt.
    @Test(timeout = 60_000)
    fun `caller cancellation does not cancel the app scoped pbap fetch`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")), Dispatchers.IO)
        blocking.set(true)
        try {
            runBlocking {
                val waiting = async(Dispatchers.Default) { source.load() }
                awaitFetchBlocked()
                waiting.cancel()
                runCatching { waiting.await() }
                blocking.set(false)
                exchangeLatch.countDown()
                val second = source.load()
                assertEquals(
                    listOf("Иван PBAP"),
                    (second as ContactsLayerOutcome.Loaded).contacts.map { it.name },
                )
                assertEquals("cancelled caller did not restart the fetch", 1, attemptedUuids.size)
            }
        } finally {
            blocking.set(false)
            exchangeLatch.countDown()
        }
    }

    // D1.3: concurrent callers join the one in-flight fetch instead of starting their own.
    @Test(timeout = 60_000)
    fun `concurrent pbap callers share one fetch`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")), Dispatchers.IO)
        blocking.set(true)
        try {
            runBlocking {
                val callers = (1..3).map { async(Dispatchers.Default) { source.load() } }
                awaitFetchBlocked()
                blocking.set(false)
                exchangeLatch.countDown()
                val outcomes = callers.map { it.await() }
                assertTrue(outcomes.all { it is ContactsLayerOutcome.Loaded })
                assertEquals("one socket attempt for three callers", 1, attemptedUuids.size)
            }
        } finally {
            blocking.set(false)
            exchangeLatch.countDown()
        }
    }

    // D1.3: clearing the cache mid-fetch (the ACL-change path) cancels the fetch and its
    // result is discarded even if the exchange later completes; the next load refetches.
    @Test(timeout = 60_000)
    fun `clearCache during the fetch discards its result and the next load refetches`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")), Dispatchers.IO)
        blocking.set(true)
        try {
            runBlocking {
                val waiting = async(Dispatchers.Default) { source.load() }
                awaitFetchBlocked()
                val attemptsBeforeClear = attemptedUuids.size
                source.clearCache()
                blocking.set(false)
                exchangeLatch.countDown()
                runCatching { waiting.await() }
                assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
                assertTrue(
                    "discarded fetch must be repeated: $attemptedUuids",
                    attemptedUuids.size > attemptsBeforeClear,
                )
                val settled = attemptedUuids.size
                assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
                assertEquals("the refetched result is cached", settled, attemptedUuids.size)
            }
        } finally {
            blocking.set(false)
            exchangeLatch.countDown()
        }
    }
}
