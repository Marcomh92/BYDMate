package com.bydmate.app.agent

import com.bydmate.app.agent.choice.ChoiceClock
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Coordinator contract of [SessionSurfaceLease]: token lifecycle, same-id replacement,
 * cross-surface isolation, TTL pruning, generation accounting, thread safety and the
 * coroutine-scoped automation denial (automation-origin acquires are inert and never
 * count as active). Tier T1: a leaked or prematurely dropped lease either loses the
 * driver's conversation under a pending surface or pins it forever.
 */
class SessionSurfaceLeaseTest {

    private var nowMs = 0L
    private lateinit var lease: SessionSurfaceLease

    @Before
    fun setUp() {
        nowMs = 0L
        lease = SessionSurfaceLease(ChoiceClock { nowMs })
    }

    @Test
    fun `acquire activates the token and counts one surface`() {
        val token = lease.acquire("card:1")

        assertTrue(token.isActive)
        assertTrue(lease.isActive())
        assertEquals(1, lease.activeCount())
        assertEquals("card:1", token.surfaceId)
    }

    @Test
    fun `release deactivates the token exactly once and never underflows`() {
        val token = lease.acquire("card:1")

        assertTrue(token.release())
        assertFalse(token.isActive)
        assertFalse(lease.isActive())
        assertEquals(0, lease.activeCount())
        assertFalse("a second release must be a no-op", token.release())
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `same-id acquire replaces the previous token without changing the count`() {
        val first = lease.acquire("card:1")
        val second = lease.acquire("card:1")

        assertEquals(1, lease.activeCount())
        assertFalse("the replaced token must be dead", first.isActive)
        assertTrue(second.isActive)
        assertFalse("releasing a replaced token must not remove its replacement", first.release())
        assertTrue("the replacement survives the stale release", second.isActive)
        assertEquals(1, lease.activeCount())
        assertTrue(second.release())
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `releasing one surface never touches another surface`() {
        val card = lease.acquire("card:1")
        val choice = lease.acquire("choice:c1")
        val confirm = lease.acquire("confirm-overlay#1")

        assertEquals(3, lease.activeCount())
        assertTrue(card.release())

        assertEquals(2, lease.activeCount())
        assertTrue(choice.isActive)
        assertTrue(confirm.isActive)
        assertTrue(choice.release())
        assertTrue(confirm.release())
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `generation advances on effective acquire and release only`() {
        assertEquals(0L, lease.generation())
        val token = lease.acquire("card:1")
        assertEquals(1L, lease.generation())
        val replacement = lease.acquire("card:1")
        assertEquals("one epoch per acquire, even for a same-id replacement", 2L, lease.generation())
        assertFalse(token.release())
        assertEquals("a no-op release must not advance the epoch", 2L, lease.generation())
        assertTrue(replacement.release())
        assertEquals(3L, lease.generation())
        assertFalse(replacement.release())
        assertEquals(3L, lease.generation())
    }

    @Test
    fun `ttl lease stays active before its deadline and is pruned at it`() {
        val token = lease.acquire("card:1", ttlMs = 1_000L)
        nowMs = 999L
        assertTrue(token.isActive)
        assertEquals(1, lease.activeCount())

        nowMs = 1_000L
        assertFalse("at the deadline the lease is expired (>=)", token.isActive)
        assertFalse(lease.isActive())
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `an expired token cannot be re-released into existence`() {
        val token = lease.acquire("card:1", ttlMs = 100L)
        nowMs = 100L
        assertFalse(lease.isActive()) // prunes the token

        assertFalse("release after pruning returns false", token.release())
        assertFalse(token.isActive)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `expiry advances the generation once and repeated queries do not re-advance it`() {
        lease.acquire("card:1", ttlMs = 100L)
        lease.acquire("card:2", ttlMs = 100L)
        val before = lease.generation()
        nowMs = 100L

        assertFalse(lease.isActive())
        val afterPrune = lease.generation()
        assertEquals("one prune pass advances the epoch exactly once, not once per token", before + 1, afterPrune)
        assertEquals(0, lease.activeCount())
        assertEquals("an idle re-query must not bump the epoch again", afterPrune, lease.generation())
    }

    @Test
    fun `a null ttl never expires`() {
        val token = lease.acquire("choice:c1")
        nowMs = Long.MAX_VALUE / 2

        assertTrue(token.isActive)
        assertTrue(lease.isActive())
    }

    @Test
    fun `zero and negative ttls are coerced to one millisecond`() {
        val zero = lease.acquire("zero", ttlMs = 0L)
        val negative = lease.acquire("negative", ttlMs = -50L)

        assertTrue(zero.isActive)
        assertTrue(negative.isActive)
        nowMs = 1L
        assertFalse(zero.isActive)
        assertFalse(negative.isActive)
        assertEquals(0, lease.activeCount())
    }

    // Regression pin for BUG-018 (fixed): the deadline saturates at Long.MAX_VALUE instead
    // of wrapping negative. See: known_issues/fixed/BUG-018-session-lease-huge-ttl-overflows-into-past.md
    @Test
    fun `a huge ttl does not overflow into the past`() {
        nowMs = 1_000L
        val token = lease.acquire("card:huge", ttlMs = Long.MAX_VALUE)

        nowMs = 2_000L
        assertTrue("now + Long.MAX_VALUE must saturate, not wrap negative", token.isActive)
        assertEquals(1, lease.activeCount())
    }

    @Test
    fun `a near-maximum ttl saturates and expires exactly at the saturated maximum`() {
        nowMs = 1_000L
        val token = lease.acquire("card:near-max", ttlMs = Long.MAX_VALUE - 1_000L)

        nowMs = Long.MAX_VALUE - 1
        assertTrue(token.isActive)
        nowMs = Long.MAX_VALUE
        assertFalse("prune uses now >= expiresAtMs, so the saturated deadline expires at MAX_VALUE", token.isActive)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `a backward clock step never expires a lease early`() {
        nowMs = 10_000L
        val token = lease.acquire("card:1", ttlMs = 1_000L)

        nowMs = 0L
        assertTrue("a stepped-back monotonic clock must not kill the lease", token.isActive)
        nowMs = 10_999L
        assertTrue(token.isActive)
        nowMs = 11_000L
        assertFalse(token.isActive)
    }

    @Test
    fun `automation origin acquires are inert`() = runTest {
        lease.asAutomationOrigin {
            val token = lease.acquire("card:auto")

            assertFalse(token.isActive)
            assertFalse("an inert token releases as a no-op", token.release())
        }

        assertFalse(lease.isActive())
        assertEquals(0, lease.activeCount())
        assertTrue("driver acquires work again after the automation block", lease.allowsAcquire())
    }

    @Test
    fun `automation denial follows the coroutine across a dispatcher hop`() = runTest {
        val active = lease.asAutomationOrigin {
            withContext(Dispatchers.Default) { lease.acquire("card:auto").isActive }
        }

        assertFalse(active)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `nested automation origins stay denied and restore in order`() = runTest {
        lease.asAutomationOrigin {
            lease.asAutomationOrigin {
                assertFalse(lease.acquire("inner").isActive)
            }
            assertFalse("leaving the inner block must not re-allow the outer one", lease.allowsAcquire())
            assertFalse(lease.acquire("outer").isActive)
        }

        assertTrue(lease.allowsAcquire())
        val token = lease.acquire("driver")
        assertTrue(token.isActive)
        token.release()
    }

    @Test
    fun `an exception inside the automation origin still restores driver acquires`() = runTest {
        var caught = false
        try {
            lease.asAutomationOrigin { throw IllegalStateException("tool boom") }
        } catch (expected: IllegalStateException) {
            caught = true
        }

        assertTrue(caught)
        assertTrue(lease.allowsAcquire())
        assertTrue(lease.acquire("driver").isActive)
    }

    @Test
    fun `a driver acquire on another thread is unaffected by an automation origin`() = runTest {
        val otherActive = AtomicBoolean(false)
        lease.asAutomationOrigin {
            val thread = Thread {
                val token = lease.acquire("card:driver")
                otherActive.set(token.isActive)
                token.release()
            }
            thread.start()
            thread.join(10_000)
            assertFalse("the automation thread itself stays inert", lease.acquire("card:auto").isActive)
        }

        assertTrue("the other thread acquires normally", otherActive.get())
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `concurrent acquires on distinct surfaces all register and all release`() {
        val tokens = Collections.synchronizedList(mutableListOf<SessionSurfaceLease.Token>())
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(8) { index ->
                pool.execute {
                    start.await(10, TimeUnit.SECONDS)
                    tokens += lease.acquire("surface:$index")
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(8, lease.activeCount())
            assertTrue(tokens.all { it.isActive })

            tokens.forEach { assertTrue(it.release()) }
            assertEquals(0, lease.activeCount())
            assertFalse(lease.isActive())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `concurrent acquires on the same surface leave exactly one live token`() {
        val tokens = Collections.synchronizedList(mutableListOf<SessionSurfaceLease.Token>())
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(8) {
                pool.execute {
                    start.await(10, TimeUnit.SECONDS)
                    tokens += lease.acquire("card:same")
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))

            assertEquals(1, lease.activeCount())
            assertEquals("exactly one racer holds the surface", 1, tokens.count { it.isActive })
            tokens.forEach { it.release() }
            assertEquals(0, lease.activeCount())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `release from another thread removes the lease`() {
        val token = lease.acquire("card:1")
        val released = AtomicBoolean(false)
        val thread = Thread { released.set(token.release()) }
        thread.start()
        thread.join(10_000)

        assertTrue(released.get())
        assertFalse(token.isActive)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `slot acquire replaces its own token and release is idempotent`() {
        val slot = lease.slot()
        slot.acquire("surface:a", ttlMs = 1_000L)
        assertEquals(1, lease.activeCount())

        slot.acquire("surface:b", ttlMs = 1_000L)
        assertEquals("a slot holds one surface at a time", 1, lease.activeCount())

        slot.release()
        assertEquals(0, lease.activeCount())
        slot.release()
        assertEquals(0, lease.activeCount())
    }

    // The end-state-only pin above is complemented by the clock-probe test below, which
    // observes the lease count from inside the replacement acquire itself.
    @Test
    fun `slot handoff to the same surface id leaves exactly one lease`() {
        val slot = lease.slot()
        slot.acquire("choice:c1", ttlMs = 60_000L)
        assertEquals(1, lease.activeCount())
        val generationAfterFirst = lease.generation()

        slot.acquire("choice:c1", ttlMs = 60_000L)

        assertEquals(1, lease.activeCount())
        assertEquals("the second acquire advances the epoch by one", generationAfterFirst + 1, lease.generation())
        assertTrue(lease.isActive())
        slot.release()
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `a slot bound to a null coordinator is a no-op`() {
        val slot = SessionSurfaceLease.Slot(null)

        slot.acquire("surface:a", ttlMs = 1_000L)
        slot.release()
        slot.release()

        assertEquals(0, lease.activeCount())
    }

    // Regression: CardOverlayManager acquires through the default (unbounded) TTL — the card
    // lease must survive any clock advance while the card is up and release only via the slot.
    @Test
    fun `slot default acquire is unbounded`() {
        val slot = lease.slot()
        slot.acquire("card:x")

        nowMs = Long.MAX_VALUE / 2
        assertEquals(1, lease.activeCount())
        assertTrue(lease.isActive())

        slot.release()
        assertEquals(0, lease.activeCount())
    }

    // Regression (card handoff order): Slot.acquire must take the replacement BEFORE
    // releasing the previous token, so the count never dips to 0 mid-handoff. The clock is
    // consulted inside the coordinator lock before the new token is inserted, so a probe
    // armed for the second acquire records the old token still held (1); a release-first
    // implementation would record 0. The reentrancy guard stops activeCount()'s own clock
    // consultation from overwriting the observation.
    @Test
    fun `slot acquire takes the replacement before releasing the previous token`() {
        var probeArmed = false
        var inProbe = false
        var observedDuringAcquire = -1
        lateinit var probeLease: SessionSurfaceLease
        probeLease = SessionSurfaceLease(ChoiceClock {
            if (probeArmed && !inProbe) {
                inProbe = true
                observedDuringAcquire = probeLease.activeCount()
                inProbe = false
            }
            nowMs
        })
        val slot = probeLease.slot()
        slot.acquire("card:x")
        assertEquals(1, probeLease.activeCount())

        probeArmed = true
        slot.acquire("card:y")
        probeArmed = false

        assertEquals(
            "the previous token must still be held while the replacement is acquired",
            1,
            observedDuringAcquire,
        )
        assertEquals(1, probeLease.activeCount())

        slot.release()
        assertEquals(0, probeLease.activeCount())
    }

    @Test
    fun `slot unbounded acquire replaces a ttl acquire without expiry`() {
        val slot = lease.slot()
        slot.acquire("surface:a", ttlMs = 1_000L)
        slot.acquire("surface:b")

        nowMs = 5_000L
        assertEquals("the unbounded replacement outlives the old TTL", 1, lease.activeCount())

        slot.release()
        assertEquals(0, lease.activeCount())
    }
}

/*
 * Logic Verified: acquire/replace/release lifecycle and idempotence, cross-surface isolation,
 * generation accounting (acquire/release/prune; no bump on no-ops or idle re-queries), TTL
 * boundary (>= deadline), null/huge/zero/negative TTLs, backward clock steps, automation-origin
 * denial (direct, dispatcher-hopped, nested, exception-restored, other-thread unaffected), and
 * concurrent distinct/same-surface acquires plus cross-thread release.
 * Bugs Documented: BUG-018 (huge-TTL deadline overflow) — fixed in production by saturating
 * the deadline; the huge/near-maximum TTL tests are its regression pins.
 * Fakes Updated: none (mutable fake ChoiceClock local to this file).
 * Review Status: not yet reviewed.
 */
