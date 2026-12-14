package com.bydmate.app.voice.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the bounded retry accounting: 2 reconnects per clause, 3 per reply, then local (A5). */
class RetryPolicyTest {

    @Test
    fun `an unheard clause gets one free retry before spending reconnect slots`() {
        val policy = RetryPolicy()
        assertEquals(RetryDecision.RETRY_CLAUSE, policy.onFailure(0))
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(0))
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(0))
        assertEquals(RetryDecision.LOCAL, policy.onFailure(0))
    }

    @Test
    fun `a heard clause reconnects twice per clause then goes local`() {
        val policy = RetryPolicy()
        policy.onFirstChunk(0)
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(0))
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(0))
        assertEquals(RetryDecision.LOCAL, policy.onFailure(0))
    }

    @Test
    fun `the total budget of 3 reconnects spans clauses`() {
        val policy = RetryPolicy()
        policy.onFirstChunk(0)
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(0))
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(0))
        policy.onFirstChunk(1)
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(1))
        assertEquals("third reconnect exhausts the reply budget", RetryDecision.LOCAL, policy.onFailure(1))
        assertEquals(3, policy.totalReconnects())
    }

    @Test
    fun `an unheard clause keeps its free retry even after the reply budget is spent`() {
        val policy = RetryPolicy()
        policy.onFirstChunk(0)
        repeat(2) { policy.onFailure(0) } // both per-clause reconnects on clause 0
        policy.onFirstChunk(1)
        policy.onFailure(1) // third reconnect: the reply budget is now spent
        assertEquals(3, policy.totalReconnects())
        // Clause 2 never delivered audio: its free retry is independent of the spent
        // budget — re-requesting costs no repetition.
        assertEquals(RetryDecision.RETRY_CLAUSE, policy.onFailure(2))
        // ...but the reconnect budget stays spent: the attempt after the free retry
        // goes local instead of reconnecting a fourth time.
        assertEquals(RetryDecision.LOCAL, policy.onFailure(2))
    }

    @Test
    fun `onChunk alone marks a clause heard without a first-chunk event`() {
        val policy = RetryPolicy()
        policy.onChunk(5)
        // Audio was committed, so there is no free retry: straight to a reconnect.
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(5))
    }

    @Test
    fun `the decision set is exactly retry, reconnect and local`() {
        // The router matches exhaustively on these three: adding a fourth decision
        // (e.g. an abort) must fail here first so the router is updated with it.
        assertEquals(
            setOf(RetryDecision.RETRY_CLAUSE, RetryDecision.RECONNECT, RetryDecision.LOCAL),
            RetryDecision.entries.toSet(),
        )
    }
    @Test
    fun `a successful clause releases its per-clause accounting`() {
        val policy = RetryPolicy()
        policy.onFirstChunk(0)
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(0))
        policy.onSuccess(0)
        // A later clause starts from a clean slate, but the spent reconnect still counts.
        policy.onFirstChunk(1)
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(1))
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(1))
    }

    @Test
    fun `a later unheard clause still gets its free retry after a reconnect elsewhere`() {
        val policy = RetryPolicy()
        policy.onFirstChunk(0)
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(0))
        assertEquals("a clause with no audio committed retries free", RetryDecision.RETRY_CLAUSE, policy.onFailure(1))
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(1))
    }

    @Test
    fun `backoff stays inside 150 to 600 ms and never shrinks`() {
        val policy = RetryPolicy()
        var previous = 0L
        repeat(4) { attempt ->
            if (attempt > 0) {
                policy.onFirstChunk(7)
                policy.onFailure(7)
            }
            val backoff = policy.backoffMs(7)
            assertTrue("backoff $backoff out of range", backoff in 150L..600L)
            assertTrue("backoff shrank: $previous -> $backoff", backoff >= previous)
            previous = backoff
        }
        // The ladder follows recorded reconnects, which MAX_PER_CLAUSE caps at two —
        // the third failure goes LOCAL without recording, so the delay stays at 300.
        assertEquals(300L, policy.backoffMs(7))
    }

    @Test
    fun `the 600 ms cap binds once the bounds leave room for it`() {
        val policy = RetryPolicy(maxReconnectsPerClause = 5, maxReconnectsTotal = 9)
        policy.onFirstChunk(3)
        repeat(3) { policy.onFailure(3) }
        assertEquals(600L, policy.backoffMs(3))
        // A fourth reconnect stays at the cap instead of doubling past it.
        policy.onFailure(3)
        assertEquals(600L, policy.backoffMs(3))
    }

    @Test
    fun `custom bounds are honored`() {
        val policy = RetryPolicy(maxReconnectsPerClause = 1, maxReconnectsTotal = 1)
        policy.onFirstChunk(0)
        assertEquals(RetryDecision.RECONNECT, policy.onFailure(0))
        assertEquals(RetryDecision.LOCAL, policy.onFailure(0))
    }

    @Test
    fun `there is no abort decision on any failure sequence`() {
        val patterns = listOf(
            listOf(false, false, false, false, false),
            listOf(true, true, true, true, true),
            listOf(false, true, false, true, false),
            listOf(true, false, true, true, false, true),
        )
        patterns.forEachIndexed { index, heard ->
            val policy = RetryPolicy()
            heard.forEach { wasHeard ->
                if (wasHeard) policy.onFirstChunk(index)
                val decision = policy.onFailure(index)
                assertTrue(
                    "unexpected decision $decision",
                    decision == RetryDecision.RETRY_CLAUSE ||
                        decision == RetryDecision.RECONNECT ||
                        decision == RetryDecision.LOCAL,
                )
            }
        }
    }
}
