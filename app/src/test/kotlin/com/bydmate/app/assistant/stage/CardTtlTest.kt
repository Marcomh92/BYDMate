package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [CardTtl.ensureRemaining]: a card that belongs to a question lasts as long as its answer window. */
class CardTtlTest {

    private val clock = FakeClock(startMs = 0L)
    private val scheduler = VirtualStageScheduler(clock)
    private var expired = 0

    private fun ttl(totalMs: Long) = CardTtl(totalMs, clock::nowMs, scheduler) { expired++ }

    @Test
    fun `a countdown with more time left than asked is not shortened`() {
        val ttl = ttl(70_000L)
        ttl.startCounting()

        assertNull(ttl.ensureRemaining(60_000L))

        scheduler.advance(69_999L)
        assertEquals(0, expired)
        scheduler.advance(1L)
        assertEquals(1, expired)
    }

    @Test
    fun `an extension before the countdown starts applies from the start`() {
        val ttl = ttl(15_000L)
        ttl.ensureRemaining(60_000L)
        scheduler.advance(100_000L)
        assertEquals("not counting yet", 0, expired)

        ttl.startCounting()

        scheduler.advance(59_999L)
        assertEquals(0, expired)
        scheduler.advance(1L)
        assertEquals(1, expired)
    }

    @Test
    fun `an extension of a paused countdown stays paused and resumes with the full time`() {
        val ttl = ttl(15_000L)
        ttl.startCounting()
        scheduler.advance(10_000L)
        ttl.setPaused(true)

        ttl.ensureRemaining(60_000L)
        scheduler.advance(100_000L)
        assertEquals("a paused card does not expire", 0, expired)
        ttl.setPaused(false)

        scheduler.advance(59_999L)
        assertEquals(0, expired)
        scheduler.advance(1L)
        assertEquals(1, expired)
    }
}
