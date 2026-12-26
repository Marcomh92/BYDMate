package com.bydmate.app.phonelink

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Channel-setup serialization (plan section 4.3.2): a PBAP connect waits while the link is
 * connecting (at most 10 s) and the link waits while a PBAP connect is in progress, on
 * separate threads with bounded waits.
 *
 * Logic verified: PBAP blocked by a held link permit and released on close; link blocked by
 * a held PBAP permit; bounded waits expire instead of blocking forever; double close of a
 * permit is harmless; same-side permits serialize.
 * Bugs documented: none.
 */
class BtChannelArbiterTest {

    @Test(timeout = 30_000)
    fun `PBAP acquire waits while a link setup permit is held, then proceeds on release`() {
        val arbiter = BtChannelArbiter()
        val linkPermit = arbiter.acquireLinkSetup()
        val acquired = AtomicBoolean(false)
        val thread = Thread {
            arbiter.acquirePbapSetup().use { acquired.set(true) }
        }
        thread.start()
        Thread.sleep(300)
        assertFalse("PBAP must wait while the link is connecting", acquired.get())
        linkPermit.close()
        thread.join(5_000)
        assertTrue("PBAP must proceed after the link permit closes", acquired.get())
    }

    @Test(timeout = 30_000)
    fun `link acquire waits while a PBAP connect is in progress`() {
        val arbiter = BtChannelArbiter()
        val pbapPermit = arbiter.acquirePbapSetup()
        val acquired = AtomicBoolean(false)
        val thread = Thread {
            arbiter.acquireLinkSetup().use { acquired.set(true) }
        }
        thread.start()
        Thread.sleep(300)
        assertFalse("link must wait while PBAP connects", acquired.get())
        pbapPermit.close()
        thread.join(5_000)
        assertTrue(acquired.get())
    }

    @Test(timeout = 30_000)
    fun `bounded wait expires instead of blocking forever when the other side never releases`() {
        // Short bounds stand in for the production 10 s / 30 s defaults.
        val arbiter = BtChannelArbiter(pbapWaitForLinkMs = 200, linkWaitForPbapMs = 200)
        val linkPermit = arbiter.acquireLinkSetup()
        val started = System.nanoTime()
        val pbapPermit = arbiter.acquirePbapSetup()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        pbapPermit.close()
        linkPermit.close()
        assertTrue("acquire must give up near the bound, took ${elapsedMs} ms", elapsedMs in 150L..3_000L)
    }

    @Test(timeout = 30_000)
    fun `closing a permit twice has no further effect`() {
        // The bound is far longer than the 200 ms check below, so an expired wait can't pass for a release.
        val arbiter = BtChannelArbiter(pbapWaitForLinkMs = 20_000)
        val first = arbiter.acquireLinkSetup()
        first.close()
        first.close()
        // A fresh link permit must be acquirable immediately, and PBAP must not be blocked
        // by a phantom count from the double close.
        val second = arbiter.acquireLinkSetup()
        val latch = CountDownLatch(1)
        val thread = Thread {
            arbiter.acquirePbapSetup().use { latch.countDown() }
        }
        thread.start()
        assertFalse(latch.await(200, TimeUnit.MILLISECONDS))
        second.close()
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        thread.join(5_000)
    }

    @Test(timeout = 30_000)
    fun `two link setups serialize against each other`() {
        val arbiter = BtChannelArbiter(linkWaitForPbapMs = 200)
        val first = arbiter.acquireLinkSetup()
        val started = System.nanoTime()
        val second = arbiter.acquireLinkSetup()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        second.close()
        first.close()
        assertTrue("second link setup must wait for the bound, took ${elapsedMs} ms", elapsedMs >= 150)
    }

    /** Returns once [thread] is parked in a bounded wait, or has ended. */
    private fun awaitParkedOrDone(thread: Thread) {
        while (thread.state != Thread.State.TIMED_WAITING && thread.state != Thread.State.TERMINATED) {
            Thread.yield()
        }
    }

    @Test(timeout = 30_000)
    fun `a waiting link setup goes before a new PBAP attempt`() {
        val arbiter = BtChannelArbiter(pbapWaitForLinkMs = 20_000, linkWaitForPbapMs = 20_000)
        val running = arbiter.acquirePbapSetup()
        val linkAcquired = CountDownLatch(1)
        val releaseLink = CountDownLatch(1)
        val link = Thread {
            arbiter.acquireLinkSetup().use {
                linkAcquired.countDown()
                releaseLink.await()
            }
        }
        link.start()
        awaitParkedOrDone(link)
        val pbapAcquired = AtomicBoolean(false)
        val next = Thread { arbiter.acquirePbapSetup().use { pbapAcquired.set(true) } }
        next.start()
        awaitParkedOrDone(next)
        assertFalse("a new PBAP attempt must not overtake the waiting link", pbapAcquired.get())

        running.close()
        assertTrue(linkAcquired.await(5, TimeUnit.SECONDS))
        awaitParkedOrDone(next)
        assertFalse("PBAP still waits while the link connects", pbapAcquired.get())

        releaseLink.countDown()
        next.join(5_000)
        link.join(5_000)
        assertTrue(pbapAcquired.get())
    }

    @Test(timeout = 30_000)
    fun `an interrupted link wait no longer holds PBAP back`() {
        val arbiter = BtChannelArbiter(pbapWaitForLinkMs = 60_000, linkWaitForPbapMs = 60_000)
        val running = arbiter.acquirePbapSetup()
        val link = Thread { runCatching { arbiter.acquireLinkSetup() } }
        link.start()
        awaitParkedOrDone(link)
        link.interrupt()
        link.join(5_000)
        running.close()
        val acquired = AtomicBoolean(false)
        val next = Thread { arbiter.acquirePbapSetup().use { acquired.set(true) } }
        next.isDaemon = true
        next.start()
        next.join(5_000)

        assertTrue("no link is waiting any more", acquired.get())
    }

    @Test
    fun `production wait bounds are 10 s for PBAP and 30 s for the link`() {
        assertEquals(10_000L, BtChannelArbiter.PBAP_WAIT_FOR_LINK_MS)
        assertEquals(30_000L, BtChannelArbiter.LINK_WAIT_FOR_PBAP_MS)
    }
}
