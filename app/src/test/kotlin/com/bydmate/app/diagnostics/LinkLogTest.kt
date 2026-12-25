package com.bydmate.app.diagnostics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * [LinkLog] rules: retries of one failure reach the voice journal once (link:H2), and only
 * link-level failures become the problem shown on the Phone link page (link:M1, ui:M4).
 */
class LinkLogTest {

    private val journal = mutableListOf<LinkLog.Entry>()

    @Before
    fun setUp() {
        LinkLog.clear()
        LinkLog.setVoiceSink { journal += it }
    }

    @After
    fun tearDown() {
        LinkLog.setVoiceSink(null)
        LinkLog.clear()
    }

    private fun record(op: String, reason: String?, direction: String = "local", atMs: Long = 0L) {
        LinkLog.record(LinkLog.Entry(atMs = atMs, op = op, direction = direction, reason = reason))
    }

    @Test
    fun `H2 a night of failing retries reaches the journal once until the session is back`() {
        repeat(60) { record("connect", "connect_failed", atMs = it * 60_000L) }
        assertEquals("retries of one failure", 1, journal.size)

        record("handshake", "connect_failed")
        record("connect", "timeout")
        assertEquals("another operation or another reason is news", 3, journal.size)

        LinkLog.resetProblem()
        record("connect", "connect_failed")
        assertEquals("after a session came up the same failure is news again", 4, journal.size)
        assertEquals("every attempt stays in the diagnostic ring", 63, LinkLog.snapshot().size)
    }

    @Test
    fun `M1 a failed operation on a working session is not a link problem`() {
        record("calendar.event", "not_found", direction = "in")
        assertNull(LinkLog.lastProblem.value)
    }

    @Test
    fun `M1 the car's own teardown codes neither show nor replace a problem`() {
        for (benign in listOf("stale_attempt", "cancelled", "closed_locally")) record("connect", benign)
        assertNull(LinkLog.lastProblem.value)

        record("pair", "bad_confirm")
        record("pair", "pair_failed")
        assertEquals("the code naming the actual failure stays", "bad_confirm", LinkLog.lastProblem.value?.reason)
    }

    @Test
    fun `M1 resetProblem clears the shown problem`() {
        record("connect", "connect_failed")
        assertNotNull(LinkLog.lastProblem.value)

        LinkLog.resetProblem()

        assertNull(LinkLog.lastProblem.value)
    }

    @Test
    fun `ui M4 an unknown code reads as a sentence without the code`() {
        assertFalse(LinkLog.plainWords("zz_internal_code").contains("zz_internal_code"))
    }
}
