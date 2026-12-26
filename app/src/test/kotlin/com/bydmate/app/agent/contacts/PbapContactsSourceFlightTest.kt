package com.bydmate.app.agent.contacts

import com.bydmate.app.phonelink.BtChannelArbiter
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config


/**
 * Budgets, cancellation and the D1 single-flight fetch. These use real IO threads and explicit
 * latches because the fake socket/OBEX seams genuinely block; all latch waits are bounded.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PbapContactsSourceFlightTest : PbapContactsSourceFixture() {
    @Test fun `waiting for the link to connect counts for the caller but not for the fetch budget`() {
        val waiting = CountDownLatch(1)
        val arbiter = BtChannelArbiter(
            pbapWaitForLinkMs = 30_000,
            monotonicMs = {
                if (Thread.currentThread().name != "link") waiting.countDown()
                System.nanoTime() / 1_000_000
            },
        )
        var linkPermit: AutoCloseable? = null
        Thread({ linkPermit = arbiter.acquireLinkSetup() }, "link").apply { start() }.join(5_000)
        source = PbapContactsSource(context, Dispatchers.IO, channelArbiter = arbiter)
        source.adapterProvider = { adapterOf(enabled = true, device(phoneA)) }
        source.socketFactory = { dev, _ -> socketFor(dev.address).mock }
        source.obexClientFactory = { mockk { every { fetchPhonebook(any(), any()) } returns obexResult } }
        source.vCardParser = { parserContacts }
        source.nowMs = { now }
        source.wallClockMs = { 7_000_000L }

        try {
            runBlocking {
                val caller = async(Dispatchers.Default) { source.load(deadlineMs = 7_000_100L) }
                assertTrue(waiting.await(5, TimeUnit.SECONDS))
                assertEquals(ContactsLayerOutcome.Loading, caller.await())
                now += 120_000L // far beyond the fetch's own budget
                linkPermit?.close()

                assertEquals(listOf("Иван PBAP"), source.load().names())
            }
        } finally {
            linkPermit?.close()
        }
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

    @Test fun `expired phonebook is answered at once while one refresh runs`() = runTest {
        // The refresh runs on its own scheduler, so it only advances when the test says so.
        val refresh = TestCoroutineScheduler()
        source = PbapContactsSource(
            context,
            StandardTestDispatcher(testScheduler),
            CoroutineScope(SupervisorJob() + StandardTestDispatcher(refresh)),
        ).also { created ->
            val seams = newSource(adapterOf(enabled = true, device(phoneA)))
            created.adapterProvider = seams.adapterProvider
            created.connectedAddresses = seams.connectedAddresses
            created.socketFactory = seams.socketFactory
            created.obexClientFactory = seams.obexClientFactory
            created.vCardParser = seams.vCardParser
            created.nowMs = seams.nowMs
        }
        val first = async { source.load() }
        runCurrent()
        refresh.advanceUntilIdle()
        first.await()
        val attempts = attemptedUuids.size
        now += PbapContactsSource.CACHE_TTL_MS + 1
        parserContacts = listOf(stubContact("Пётр Новый"))

        assertEquals(listOf("Иван PBAP"), source.load().names())
        assertEquals(listOf("Иван PBAP"), source.load().names())
        assertEquals("the callers did not wait for the refresh", attempts, attemptedUuids.size)

        refresh.advanceUntilIdle()
        assertEquals("one refresh for both callers", attempts + 1, attemptedUuids.size)
        assertEquals(listOf("Пётр Новый"), source.load().names())
    }

    // -- D1: deadline-aware single-flight PBAP fetch (app-scoped, cache on completion) --
    // Synchronization is latch-based only: the timed load runs async, the test awaits
    // attemptStarted/exchangeArmed (bounded) before asserting or releasing the exchange,
    // so no assertion depends on dispatch speed or fixed sleeps.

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
