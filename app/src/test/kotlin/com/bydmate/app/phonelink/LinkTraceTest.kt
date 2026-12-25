package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LinkTrace content-freeness (LP.12 diagnostics): the ring keeps operation names, sizes,
 * timings and canonical error codes only.
 *
 * Logic verified: entries round trip their fields in order; the ring drops the oldest
 * entry at capacity 500; clear empties it; and a sentinel-bearing peer error driven through
 * [LinkErrorMapper] into the trace (the [LinkClient] error path, canonical status wire only)
 * leaves no sentinel content in any recorded field. The full sentinel push path through a real client is covered in
 * LinkClientIntegrationTest.
 * Bugs documented: none.
 */
class LinkTraceTest {

    @Test
    fun `entries keep op direction bytes latency and error code in order`() {
        var now = 100L
        val trace = LinkTrace { now }
        trace.record("session.hello", LinkTraceDirection.OUT, bytes = 152, latencyMs = 40)
        now = 200L
        trace.record("messages.posted", LinkTraceDirection.IN, bytes = 297)
        trace.record("pair", LinkTraceDirection.LOCAL, errorCode = "peer_refused")
        val entries = trace.snapshot()
        assertEquals(3, entries.size)
        assertEquals(100L, entries[0].atMs)
        assertEquals("session.hello", entries[0].op)
        assertEquals(LinkTraceDirection.OUT, entries[0].direction)
        assertEquals(152, entries[0].bytes)
        assertEquals(40L, entries[0].latencyMs)
        assertEquals(200L, entries[1].atMs)
        assertEquals("peer_refused", entries[2].errorCode)
    }

    @Test
    fun `ring drops the oldest entry past capacity 500`() {
        val trace = LinkTrace { 0L }
        repeat(LinkTrace.CAPACITY + 5) { index -> trace.record("op$index", LinkTraceDirection.LOCAL) }
        val entries = trace.snapshot()
        assertEquals(LinkTrace.CAPACITY, entries.size)
        assertEquals("op5", entries.first().op)
        assertEquals("op${LinkTrace.CAPACITY + 4}", entries.last().op)
        assertEquals(500, LinkTrace.CAPACITY)
    }

    @Test
    fun `clear empties the ring`() {
        val trace = LinkTrace { 0L }
        trace.record("session.ping", LinkTraceDirection.OUT)
        trace.clear()
        assertTrue(trace.snapshot().isEmpty())
    }

    @Test
    fun `sentinel bearing peer error reaches the trace only as a canonical code`() {
        // Non-tautological path: sentinel content enters as a peer-supplied error reason,
        // production maps it through LinkErrorMapper (as LinkClient.handleError does), and
        // only the mapped canonical status/detail may be recorded. The sentinel-bearing
        // push payloads through a real LinkClient are covered in LinkClientIntegrationTest.
        val sentinels = listOf("secret message text", "Zo\u00EB Secret", "+31600000000", "906bc1880688")
        val trace = LinkTrace { 7L }
        for (sentinel in sentinels) {
            val peerError = ContractError(
                code = ContractNames.ERROR_NOT_ALLOWED,
                detail = JsonValue.Obj(mapOf(ContractNames.F_REASON to JsonValue.Str(sentinel))),
            )
            val failure = LinkErrorMapper.map(peerError)
            // CAL-17 keeps an unknown detail.reason verbatim on the in-memory failure, but the
            // trace must record only the canonical status wire value, never that peer text.
            assertFalse("raw peer reason must not survive in the hint: $sentinel", failure.hint?.contains(sentinel) == true)
            trace.record("messages.reply", LinkTraceDirection.IN, bytes = 88, latencyMs = 12, errorCode = failure.status.wire)
        }
        val entry = trace.snapshot().joinToString("\n") {
            "${it.op}|${it.direction.wire}|${it.bytes}|${it.latencyMs}|${it.errorCode}"
        }
        sentinels.forEach { sentinel ->
            assertFalse("trace leaked sentinel: $sentinel", entry.contains(sentinel))
        }
        assertTrue("canonical mapped codes are recorded", entry.contains(LinkStatus.FAILED.wire))
    }
}
