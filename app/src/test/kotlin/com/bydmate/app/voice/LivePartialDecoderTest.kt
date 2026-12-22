package com.bydmate.app.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * U3 pseudo-streaming partials: first emit at >= 1 s of speech, >= 1.2 s cadence, 8 s buffer
 * cap, single-flight decodes, changed-and-not-shorter emit filtering, and reset/cancel safety.
 * Sample rate is 1000 Hz in most tests so 1 sample == 1 ms of speech.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LivePartialDecoderTest {

    private fun TestScope.decoder(
        decode: suspend (FloatArray) -> String,
        firstDelayMs: Long = 10L,
        cadenceMs: Long = 10L,
        maxBufferMs: Long = 1_000L,
    ): LivePartialDecoder = LivePartialDecoder(
        scope = this,
        sampleRate = 1_000,
        decode = decode,
        firstDelayMs = firstDelayMs,
        cadenceMs = cadenceMs,
        maxBufferMs = maxBufferMs,
    )

    private fun frame(ms: Int) = FloatArray(ms) { 0.5f }

    @Test
    fun `no decode before the first delay and the first partial lands at exactly one second`() = runTest {
        val calls = mutableListOf<Int>()
        val decoder = decoder(
            decode = { samples -> calls += samples.size; "at-one-second" },
            firstDelayMs = LivePartialDecoder.FIRST_DELAY_MS,
            cadenceMs = LivePartialDecoder.CADENCE_MS,
            maxBufferMs = LivePartialDecoder.MAX_BUFFER_MS,
        )
        decoder.start(frame(999))
        runCurrent()
        assertTrue("999ms of speech must not decode yet", calls.isEmpty())
        assertNull(decoder.drain())

        decoder.add(frame(1))
        runCurrent()
        assertEquals(listOf(1_000), calls)
        assertEquals("at-one-second", decoder.drain())
    }

    @Test
    fun `cadence spaces decodes at least 1_200 ms of speech apart after a drain`() = runTest {
        var calls = 0
        val decoder = decoder(
            decode = { calls++; "text-$calls-plus-more" },
            firstDelayMs = 100L,
            cadenceMs = LivePartialDecoder.CADENCE_MS,
            maxBufferMs = 60_000L,
        )
        decoder.start(frame(100))
        runCurrent()
        assertEquals(1, calls)
        assertEquals("text-1-plus-more", decoder.drain())

        decoder.add(frame(1_199))
        runCurrent()
        assertEquals("no second decode before the cadence elapses", 1, calls)

        decoder.add(frame(1))
        runCurrent()
        assertEquals(2, calls)
        assertEquals("text-2-plus-more", decoder.drain())
    }

    @Test
    fun `buffer stops growing at the 8 second cap and later frames launch nothing`() = runTest {
        val sizes = mutableListOf<Int>()
        val decoder = decoder(
            decode = { samples -> sizes += samples.size; "long phrase partial text" },
            firstDelayMs = LivePartialDecoder.FIRST_DELAY_MS,
            cadenceMs = LivePartialDecoder.CADENCE_MS,
            maxBufferMs = LivePartialDecoder.MAX_BUFFER_MS,
        )
        decoder.start(frame(9_000))
        runCurrent()
        assertEquals(listOf(8_000), sizes)
        assertEquals("long phrase partial text", decoder.drain())

        decoder.add(frame(5_000))
        decoder.add(frame(5_000))
        runCurrent()
        assertEquals(listOf(8_000), sizes)
    }

    @Test
    fun `empty frames are ignored`() = runTest {
        var calls = 0
        val decoder = decoder(decode = { calls++; "x" })
        decoder.start(FloatArray(0))
        decoder.add(FloatArray(0))
        runCurrent()
        assertEquals(0, calls)
        assertNull(decoder.drain())
    }

    @Test
    fun `only changed, non-blank, non-shorter text is emitted`() = runTest {
        val texts = ArrayDeque(listOf("hello world", "hello world", "hello", "   ", "hello world!"))
        val decoder = decoder(decode = { texts.removeFirst() })

        decoder.start(frame(10))
        runCurrent()
        assertEquals("hello world", decoder.drain())

        decoder.add(frame(10))
        runCurrent()
        assertNull("unchanged text must not re-emit", decoder.drain())

        decoder.add(frame(10))
        runCurrent()
        assertNull("shorter flickering text must not jump backwards", decoder.drain())

        decoder.add(frame(10))
        runCurrent()
        assertNull("blank text must not emit", decoder.drain())

        decoder.add(frame(10))
        runCurrent()
        assertEquals("hello world!", decoder.drain())
    }

    @Test
    fun `drain trims surrounding whitespace before comparing and emitting`() = runTest {
        val texts = ArrayDeque(listOf("  padded text  ", "padded text"))
        val decoder = decoder(decode = { texts.removeFirst() })
        decoder.start(frame(10))
        runCurrent()
        assertEquals("padded text", decoder.drain())
        decoder.add(frame(10))
        runCurrent()
        assertNull("same text after trimming must not re-emit", decoder.drain())
    }

    @Test
    fun `single-flight - a gated decode blocks further launches until it finishes`() = runTest {
        val gate = CompletableDeferred<String>()
        var calls = 0
        val decoder = decoder(decode = {
            calls++
            if (calls == 1) gate.await() else "later-$calls"
        })
        decoder.start(frame(10))
        runCurrent()
        assertEquals(1, calls)

        decoder.add(frame(500))
        decoder.add(frame(500))
        runCurrent()
        assertEquals("no second decode while one is in flight", 1, calls)
        assertNull(decoder.drain())

        gate.complete("gated text")
        runCurrent()
        assertEquals("gated text", decoder.drain())
        assertEquals(1, calls)
    }

    @Test
    fun `reset discards an in-flight decode so its text never surfaces`() = runTest {
        val gate = CompletableDeferred<String>()
        var calls = 0
        val decoder = decoder(decode = {
            calls++
            if (calls == 1) gate.await() else "same text again"
        })
        decoder.start(frame(10))
        runCurrent()
        assertEquals(1, calls)

        decoder.reset()
        gate.complete("stale text")
        runCurrent()
        assertNull("a decode finishing after reset must be discarded", decoder.drain())

        decoder.start(frame(10))
        runCurrent()
        assertEquals(2, calls)
        assertEquals("same text again", decoder.drain())
    }

    @Test
    fun `start drops the previous phrase buffer and its emitted text`() = runTest {
        val sizes = mutableListOf<Int>()
        val decoder = decoder(decode = { samples -> sizes += samples.size; "same phrase text" })
        decoder.start(frame(10))
        runCurrent()
        assertEquals("same phrase text", decoder.drain())

        decoder.start(frame(10))
        runCurrent()
        // Only the new phrase's single frame is in the second snapshot, and the identical
        // text emits again because start() cleared the previous phrase's emitted text.
        assertEquals(listOf(10, 10), sizes)
        assertEquals("same phrase text", decoder.drain())
    }

    @Test
    fun `decode failure is swallowed and later decodes still emit`() = runTest {
        var fail = true
        val decoder = decoder(decode = {
            if (fail) throw IOException("interim boom")
            "recovered text"
        })
        decoder.start(frame(10))
        runCurrent()
        assertNull(decoder.drain())

        fail = false
        decoder.reset()
        decoder.start(frame(10))
        runCurrent()
        assertEquals("recovered text", decoder.drain())
    }

    @Test
    fun `decode cancellation does not tear down the decoder for the next phrase`() = runTest {
        var cancel = true
        val decoder = decoder(decode = {
            if (cancel) throw CancellationException("cancelled interim")
            "after cancel"
        })
        decoder.start(frame(10))
        runCurrent()
        assertNull(decoder.drain())

        cancel = false
        decoder.reset()
        decoder.start(frame(10))
        runCurrent()
        assertEquals("after cancel", decoder.drain())
    }

    @Test
    fun `snapshot handed to decode is a copy that later frames cannot mutate`() = runTest {
        val snapshots = mutableListOf<FloatArray>()
        val decoder = decoder(decode = { samples -> snapshots += samples; "snap ${samples.size}" })
        decoder.start(FloatArray(10) { 1f })
        runCurrent()
        assertEquals("snap 10", decoder.drain())

        decoder.add(FloatArray(10) { 2f })
        runCurrent()
        assertEquals("snap 20", decoder.drain())

        assertEquals(10, snapshots[0].size)
        assertTrue(snapshots[0].all { it == 1f })
        assertEquals(20, snapshots[1].size)
    }
}
