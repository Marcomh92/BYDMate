package com.bydmate.app.voice.online

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the timeout budget split: streaming reads are per-chunk, unary calls are capped (A4). */
class StreamingTimeoutsTest {

    @Test
    fun `timeout constants sit inside the documented budgets`() {
        // Connect: bounded like before (10-15 s). First chunk ~3.5 s. Per-chunk idle 6 s.
        assertTrue(TtsTimeouts.CONNECT_MS in 10_000L..15_000L)
        assertEquals(3_500L, TtsTimeouts.FIRST_CHUNK_MS)
        assertEquals(6_000L, TtsTimeouts.PER_CHUNK_IDLE_MS)
        // Unary whole-call budget stays bounded at 30-35 s.
        assertTrue(TtsTimeouts.UNARY_MS in 30_000L..35_000L)
    }

    @Test
    fun `the streaming client has no whole-call wall clock`() {
        val client = OkHttpClient().forStreaming()
        assertEquals(0, client.callTimeoutMillis)
        assertEquals(TtsTimeouts.PER_CHUNK_IDLE_MS, client.readTimeoutMillis.toLong())
        assertEquals(TtsTimeouts.CONNECT_MS, client.connectTimeoutMillis.toLong())
    }

    @Test
    fun `the unary client keeps one bounded whole-call budget`() {
        val client = OkHttpClient().forUnary()
        assertEquals(TtsTimeouts.UNARY_MS, client.callTimeoutMillis.toLong())
        assertEquals(TtsTimeouts.UNARY_MS, client.readTimeoutMillis.toLong())
        assertEquals(TtsTimeouts.CONNECT_MS, client.connectTimeoutMillis.toLong())
    }
}
