package com.bydmate.app.voice.online

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Pins the streaming resampler: exact length, interpolation, chunk invariance (A7/A9). */
class PcmResamplerTest {

    private fun ramp(n: Int) = FloatArray(n) { it.toFloat() }

    private fun chunkedResample(fromRate: Int, toRate: Int, input: FloatArray, splits: List<Int>): FloatArray {
        val resampler = PcmResampler(fromRate, toRate)
        val out = mutableListOf<Float>()
        var offset = 0
        splits.forEach { size ->
            val end = (offset + size).coerceAtMost(input.size)
            out += resampler.process(input.copyOfRange(offset, end)).toList()
            offset = end
        }
        if (offset < input.size) out += resampler.process(input.copyOfRange(offset, input.size)).toList()
        out += resampler.flush().toList()
        return out.toFloatArray()
    }

    @Test
    fun `equal rates pass samples through unchanged`() {
        val input = ramp(100)
        val resampler = PcmResampler(48_000, 48_000)
        assertArrayEquals(input, resampler.process(input), 0f)
        assertArrayEquals(FloatArray(0), resampler.flush(), 0f)
        assertEquals(100L, resampler.outputFrames(100))
    }

    @Test
    fun `outputFrames follows floor of input times rate ratio`() {
        assertEquals(6L, PcmResampler(24_000, 48_000).outputFrames(3))
        assertEquals(2L, PcmResampler(48_000, 16_000).outputFrames(7))
        assertEquals(9L, PcmResampler(48_000, 22_050).outputFrames(20))
        assertEquals(0L, PcmResampler(24_000, 48_000).outputFrames(0))
        assertEquals(0L, PcmResampler(24_000, 48_000).outputFrames(-5))
    }

    @Test
    fun `empty input produces empty output and an empty flush`() {
        val resampler = PcmResampler(24_000, 48_000)
        assertEquals(0, resampler.process(FloatArray(0)).size)
        assertEquals(0, resampler.flush().size)
        val tail = resampler.process(ramp(4))
        assertEquals(8, tail.size + resampler.flush().size)
    }

    @Test
    fun `upsampling a ramp interpolates midpoints exactly`() {
        // 24 kHz -> 48 kHz: output k sits at input k/2, so odd outputs are midpoints.
        val resampler = PcmResampler(24_000, 48_000)
        val first = resampler.process(floatArrayOf(0f, 1f, 2f, 3f))
        val tail = resampler.flush()
        assertArrayEquals(
            floatArrayOf(0f, 0.5f, 1f, 1.5f, 2f, 2.5f, 3f),
            first,
            1e-6f,
        )
        // The last position (3.5) has no right-hand sample: flush repeats the final one.
        assertArrayEquals(floatArrayOf(3f), tail, 1e-6f)
    }

    @Test
    fun `a constant signal stays constant through any rate change`() {
        val rates = listOf(
            24_000 to 48_000,
            16_000 to 48_000,
            48_000 to 16_000,
            48_000 to 22_050,
            24_000 to 24_000,
        )
        rates.forEach { (from, to) ->
            val input = FloatArray(64) { 0.25f }
            val resampler = PcmResampler(from, to)
            val out = resampler.process(input) + resampler.flush()
            assertEquals("rates $from->$to", resampler.outputFrames(64).toInt(), out.size)
            out.forEach { assertTrue("rates $from->$to value $it", abs(it - 0.25f) < 1e-6f) }
        }
    }

    @Test
    fun `a production-length detuned signal is chunk invariant at 24 kHz to 48 kHz`() {
        // Backends emit thousands of frames per array: a 4000-sample detuned signal split
        // into 37 uneven chunks must match the whole-buffer resample sample-for-sample.
        val input = FloatArray(4000) { i -> (i % 251).toFloat() * 0.013f - (i % 97).toFloat() * 0.007f }
        val whole = chunkedResample(24_000, 48_000, input, listOf(input.size))
        val splits = List(37) { i -> input.size / 37 + if (i < input.size % 37) 1 else 0 }
        assertEquals("splits must cover the whole input", input.size, splits.sum())
        val chunked = chunkedResample(24_000, 48_000, input, splits)
        assertEquals(whole.size, chunked.size)
        assertArrayEquals(whole, chunked, 1e-5f)
        assertTrue("no NaN in a production-length run", chunked.none { it.isNaN() })
        // The exact output length holds for the long run too.
        assertEquals(PcmResampler(24_000, 48_000).outputFrames(4000).toInt(), chunked.size)
    }

    @Test
    fun `a second flush is empty and processing may continue after a flush`() {
        // A premature flush (e.g. a misplaced stream end) must not corrupt the stream:
        // the tail is emitted once, and later input still resamples exactly.
        val resampler = PcmResampler(24_000, 48_000)
        val first = resampler.process(ramp(4))
        val tail = resampler.flush()
        assertEquals(0, resampler.flush().size)
        assertEquals(8, first.size + tail.size)
        val second = resampler.process(ramp(4))
        val secondTail = resampler.flush()
        assertEquals("one stream of 8 samples", 16, first.size + tail.size + second.size + secondTail.size)
        assertTrue((second + secondTail).none { it.isNaN() })
    }

    @Test
    fun `process plus flush is independent of chunk boundaries`() {
        val rates = listOf(
            24_000 to 48_000,
            16_000 to 48_000,
            48_000 to 16_000,
            48_000 to 22_050,
        )
        // A non-trivial signal: sum of two detuned ramps so interpolation is exercised.
        val input = FloatArray(97) { i -> (i % 13).toFloat() * 0.7f - (i % 7).toFloat() * 0.3f }
        rates.forEach { (from, to) ->
            val whole = chunkedResample(from, to, input, listOf(input.size))
            listOf(listOf(1), listOf(7), listOf(3, 5, 11, 2), listOf(64, 33), listOf(96, 1)).forEach { splits ->
                val chunked = chunkedResample(from, to, input, splits)
                assertEquals("rates $from->$to splits $splits", whole.size, chunked.size)
                assertArrayEquals("rates $from->$to splits $splits", whole, chunked, 1e-5f)
            }
        }
    }

    @Test
    fun `one-sample chunks still interpolate across the boundary`() {
        val input = floatArrayOf(0f, 10f, 20f, 30f)
        val whole = chunkedResample(24_000, 48_000, input, listOf(4))
        val ones = chunkedResample(24_000, 48_000, input, listOf(1, 1, 1, 1))
        assertArrayEquals(whole, ones, 1e-6f)
        assertEquals(8, ones.size)
    }

    @Test
    fun `downsampling keeps every third sample on exact grid points`() {
        // 48 kHz -> 16 kHz: outputs sit exactly on inputs 0, 3, 6, ... — no interpolation.
        val input = ramp(12)
        val resampler = PcmResampler(48_000, 16_000)
        val out = resampler.process(input) + resampler.flush()
        assertArrayEquals(floatArrayOf(0f, 3f, 6f, 9f), out, 1e-6f)
    }

    @Test
    fun `non-positive rates are rejected`() {
        val zero = assertThrows(IllegalArgumentException::class.java) { PcmResampler(0, 48_000) }
        assertTrue(zero.message!!.contains("sample rates"))
        val negative = assertThrows(IllegalArgumentException::class.java) { PcmResampler(-1, 48_000) }
        assertTrue(negative.message!!.contains("sample rates"))
        val negativeTo = assertThrows(IllegalArgumentException::class.java) { PcmResampler(24_000, -1) }
        assertTrue(negativeTo.message!!.contains("sample rates"))
    }
}
