package com.bydmate.app.voice.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the TTFA ring: nearest-rank percentiles, the 50-per-identity bound, identity eviction. */
class TtsLatencyStatsTest {

    @Test
    fun `percentile uses nearest rank on sorted values`() {
        val values = listOf(40L, 10L, 30L, 20L)

        assertEquals(10L, TtsLatencyStats.percentile(values, 0))
        assertEquals(20L, TtsLatencyStats.percentile(values, 50))
        assertEquals(40L, TtsLatencyStats.percentile(values, 90))
        assertEquals(40L, TtsLatencyStats.percentile(values, 100))
        assertEquals(7L, TtsLatencyStats.percentile(listOf(7L), 90))
    }

    @Test
    fun `percentile of an empty list is zero`() {
        assertEquals(0L, TtsLatencyStats.percentile(emptyList(), 50))
        assertEquals(0L, TtsLatencyStats.percentile(emptyList(), 90))
    }

    @Test
    fun `dump lines carry count and both percentiles per identity`() {
        val stats = TtsLatencyStats()
        stats.record("gemini|voice-a", firstChunkMs = 100, replyTtfaMs = 150)
        stats.record("gemini|voice-a", firstChunkMs = 300, replyTtfaMs = 350)
        stats.record("chirp|voice-b", firstChunkMs = 50, replyTtfaMs = 80)

        val lines = stats.dumpLines()

        assertEquals(2, lines.size)
        assertTrue(lines.any {
            it == "ttfa identity=gemini|voice-a count=2 first_chunk_ms_p50=100 " +
                "first_chunk_ms_p90=300 reply_ttfa_ms_p50=150 reply_ttfa_ms_p90=350"
        })
        assertTrue(lines.any { it.contains("identity=chirp|voice-b count=1") })
        assertEquals(2, stats.count("gemini|voice-a"))
        assertEquals(0, stats.count("unknown"))
        assertTrue(stats.samples("unknown").isEmpty())
    }

    @Test
    fun `ring keeps only the newest 50 samples per identity`() {
        val stats = TtsLatencyStats()
        repeat(TtsLatencyStats.MAX_ENTRIES_PER_IDENTITY + 25) { i ->
            stats.record("id-a", firstChunkMs = i.toLong(), replyTtfaMs = i.toLong())
        }

        val samples = stats.samples("id-a")

        assertEquals(TtsLatencyStats.MAX_ENTRIES_PER_IDENTITY, samples.size)
        assertEquals(25L, samples.first().firstChunkMs)
        assertEquals(74L, samples.last().firstChunkMs)
    }

    @Test
    fun `identities are capped and the oldest is evicted for a new one`() {
        val stats = TtsLatencyStats()
        repeat(TtsLatencyStats.MAX_IDENTITIES) { i -> stats.record("id-$i", 1, 1) }
        stats.record("id-new", firstChunkMs = 9, replyTtfaMs = 9)

        assertEquals(0, stats.count("id-0"))
        assertEquals(1, stats.count("id-1"))
        assertEquals(1, stats.count("id-new"))
        assertEquals(TtsLatencyStats.MAX_IDENTITIES, stats.dumpLines().size)
    }

    @Test
    fun `recording to an existing identity never evicts another`() {
        val stats = TtsLatencyStats()
        repeat(TtsLatencyStats.MAX_IDENTITIES) { i -> stats.record("id-$i", 1, 1) }
        stats.record("id-0", firstChunkMs = 5, replyTtfaMs = 5)

        assertEquals(2, stats.count("id-0"))
        assertEquals(1, stats.count("id-${TtsLatencyStats.MAX_IDENTITIES - 1}"))
    }

    @Test
    fun `empty stats dump no lines and unknown identities read empty`() {
        val stats = TtsLatencyStats()

        assertTrue(stats.dumpLines().isEmpty())
        assertEquals(0, stats.count("nothing"))
        assertTrue(stats.samples("nothing").isEmpty())
    }
}
