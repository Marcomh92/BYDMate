package com.bydmate.app.voice

import com.bydmate.app.voice.online.TtsRouter
import com.bydmate.app.voice.online.TtsTimeouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins playPcmStream's DiLink audio rules through the pure [SherpaTtsEngine.pumpStream] seam. */
class SherpaTtsEnginePumpStreamTest {

    /** Scripted chunk source on a fake clock: a FloatArray arrives after [chunkLatencyMs], a null
     *  entry (and the exhausted script) is a poll that timed out, advancing the clock by the poll
     *  interval. One frame sounds for 1 ms, so the fake write stamps the audible floor like the
     *  engine. [onNext] runs inside next() with the 1-based call number, before it returns. */
    private class Harness(vararg script: FloatArray?) {
        private val script = ArrayDeque(script.toList())
        val events = mutableListOf<String>()
        var clockMs = 0L
        var audibleUntil = 0L
        var current = true
        var writeLimit = Int.MAX_VALUE
        var chunkLatencyMs = 0L
        var onWrite: () -> Unit = {}
        var onNext: (call: Int) -> Unit = {}
        private var nextCalls = 0
        var maxPreroll = PREROLL

        fun run(initiallyPlaying: Boolean = false) = SherpaTtsEngine.pumpStream(
            next = { pollMs ->
                val chunk = script.removeFirstOrNull()
                clockMs += if (chunk == null) pollMs else chunkLatencyMs
                onNext(++nextCalls)
                chunk
            },
            prerollFrames = PREROLL,
            maxPrerollFrames = maxPreroll,
            initiallyPlaying = initiallyPlaying,
            play = { events += "play" },
            pause = { events += "pause" },
            write = { samples ->
                events += "write:${samples.size}"
                val n = minOf(samples.size, writeLimit)
                audibleUntil = maxOf(audibleUntil, clockMs) + n
                onWrite()
                n
            },
            audibleUntil = { audibleUntil },
            stillCurrent = { current },
            now = { clockMs },
            stallMs = STALL_MS,
            pollMs = POLL_MS,
        )
    }

    private fun chunk(frames: Int) = FloatArray(frames) { 0.1f }
    private val end = FloatArray(0)
    private fun idle(polls: Int) = arrayOfNulls<FloatArray>(polls)

    @Test
    fun `nothing is played or written before the pre-roll is buffered`() {
        val h = Harness(chunk(100), chunk(100), chunk(100), end)
        val result = h.run()
        assertEquals(listOf("play", "write:300"), h.events)
        assertTrue(result.played)
        assertEquals(300L, result.framesWritten)
    }

    @Test
    fun `a stream shorter than the pre-roll is played at the end marker`() {
        val h = Harness(chunk(100), end)
        val result = h.run()
        assertEquals(listOf("play", "write:100"), h.events)
        assertTrue(result.played)
    }

    @Test
    fun `an empty stream plays nothing and is not a success`() {
        val h = Harness(end)
        val result = h.run()
        assertTrue(h.events.isEmpty())
        assertTrue(result.ended)
        assertFalse(result.played)
    }

    @Test
    fun `a still-playing track takes chunks without waiting for a pre-roll`() {
        val h = Harness(chunk(50), end)
        h.audibleUntil = 1_000 // previous sentence still sounding
        h.run(initiallyPlaying = true)
        assertEquals(listOf("write:50"), h.events)
    }

    @Test
    fun `starvation pauses the track and it plays again only after a fresh pre-roll`() {
        // 350 frames sound until t=350; the pause is due at t>=200, i.e. on the 5th empty poll.
        val h = Harness(chunk(350), *idle(8), chunk(100), chunk(100), chunk(100), end)
        val result = h.run()
        assertEquals(listOf("play", "write:350", "pause", "play", "write:300"), h.events)
        assertEquals(1, result.pauses)
        assertTrue(result.played)
    }

    @Test
    fun `the end marker resumes a paused track so its unplayed tail drains`() {
        val h = Harness(chunk(350), *idle(6), end)
        val result = h.run()
        assertEquals(listOf("play", "write:350", "pause", "play"), h.events)
        assertTrue(result.played)
    }

    @Test
    fun `no chunk within the stall limit ends the pump as stalled`() {
        val h = Harness(chunk(100))
        val result = h.run()
        assertTrue(result.stalled)
        assertFalse(result.played)
        assertTrue(h.events.isEmpty())
        assertTrue(h.clockMs >= STALL_MS)
    }

    @Test
    fun `supersession ends the pump without taking further chunks`() {
        val h = Harness(chunk(400), chunk(400), chunk(400), end)
        h.onWrite = { h.current = false }
        val result = h.run()
        assertEquals(listOf("play", "write:400"), h.events)
        assertFalse(result.ended)
        assertEquals(400L, result.framesReceived)
    }

    @Test
    fun `a stop landing during next never plays or writes the chunk it returns`() {
        val h = Harness(chunk(400), end)
        h.onNext = { h.current = false }
        val result = h.run()
        assertTrue(h.events.isEmpty())
        assertEquals(0L, result.framesReceived)
    }

    @Test
    fun `a stop landing during next never resumes a parked track`() {
        // Parked at t=200 (5th empty poll); the stop lands inside the 8th next(), which returns a chunk.
        val h = Harness(chunk(350), *idle(6), chunk(400), end)
        h.onNext = { call -> if (call == 8) h.current = false }
        h.run()
        assertEquals(listOf("play", "write:350", "pause"), h.events)
    }

    @Test
    fun `trickling chunks that carry less audio than their spacing park the track for a fresh pre-roll`() {
        // 10 ms of audio every 35 ms: the floor shrinks 25 ms per chunk and reaches the 150 ms
        // margin on the 6th small chunk, although every poll returned data.
        val trickle = Array(36) { chunk(10) }
        val h = Harness(chunk(300), *trickle, end)
        h.chunkLatencyMs = 35
        val result = h.run()
        val expected = listOf("play", "write:300") + List(6) { "write:10" } + listOf("pause", "play", "write:300")
        assertEquals(expected, h.events)
        assertEquals(1, result.pauses)
        assertTrue(result.played)
    }

    @Test
    fun `a stall while parked resumes the track so the written tail plays out`() {
        val h = Harness(chunk(350))
        val result = h.run()
        assertEquals(listOf("play", "write:350", "pause", "play"), h.events)
        assertTrue(result.stalled)
        assertFalse(result.played)
    }

    @Test
    fun `the stall limit equals the unary bound exactly, but outlasts the reconnect budget and not the hang rescue`() {
        // STREAM_STALL_MS and UNARY_MS are both 60 s: a whole-message unary/chunk bind can lose
        // the race and see the pump stall first. That zero-delivery result is classified by the
        // router as a retryable attempt failure, never as a playback refusal.
        assertEquals(SherpaTtsEngine.STREAM_STALL_MS, TtsTimeouts.UNARY_MS)
        // Three first-chunk deadlines with the longest backoff each.
        assertTrue(SherpaTtsEngine.STREAM_STALL_MS > 3 * (TtsTimeouts.FIRST_CHUNK_MS + 600L))
        assertTrue(SherpaTtsEngine.STREAM_STALL_MS < SherpaTtsEngine.STREAM_WAIT_BOUND_MS)
    }

    @Test
    fun `a short write stops the pump and is not a success`() {
        val h = Harness(chunk(400), chunk(400), end)
        h.writeLimit = 100
        val result = h.run()
        assertEquals(listOf("play", "write:400"), h.events)
        assertEquals(100L, result.framesWritten)
        assertFalse(result.played)
    }

    // A1: no whole-stream wall-clock cap anywhere in the streaming path — a 30 s stream with
    // continuous chunks plays to the end marker with the track never parking.
    @Test
    fun `a thirty-second stream with continuous chunks is never cut`() {
        val h = Harness(*Array(100) { chunk(300) }, end)
        h.chunkLatencyMs = 300
        val result = h.run()
        assertTrue(result.played)
        assertEquals(0, result.pauses)
        assertEquals(30_000L, result.framesWritten)
        assertTrue("continuous audio never parks the track", h.events.none { it == "pause" })
    }

    // The harness speaks fake milliseconds (one frame sounds for 1 ms), so its frame
    // pre-roll is the engine's millisecond pre-roll by construction.
    @Test
    fun `the engine pre-roll is the documented 300 ms`() {
        assertEquals(300, SherpaTtsEngine.STREAM_PREROLL_MS)
    }

    @Test
    fun `every pause doubles the pre-roll needed to resume, up to the maximum`() {
        val h = Harness(chunk(300), *idle(8), chunk(300), chunk(300), *idle(16), end)
        h.maxPreroll = 1_000
        val result = h.run()
        // After the first pause one 300-frame chunk is not enough to resume.
        assertEquals(listOf("play", "write:300", "pause", "play", "write:600", "pause", "play"), h.events)
        assertEquals(1_000, result.prerollFrames)
    }

    @Test
    fun `the next online stream starts longer after pauses and shorter after a clean one`() {
        fun next(current: Int, pauses: Int, ended: Boolean) =
            SherpaTtsEngine.nextStreamPrerollMs(current, pauses, ended)
        assertEquals(600, next(300, pauses = 1, ended = true))
        assertEquals("capped", 1_200, next(900, pauses = 3, ended = true))
        assertEquals(600, next(1_200, pauses = 0, ended = true))
        assertEquals("never below the base", 300, next(300, pauses = 0, ended = true))
        assertEquals("cut short without a pause says nothing", 600, next(600, pauses = 0, ended = false))
    }

    private companion object {
        const val PREROLL = SherpaTtsEngine.STREAM_PREROLL_MS
        const val STALL_MS = 10_000L
        const val POLL_MS = 40L
    }
}
