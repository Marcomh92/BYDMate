package com.bydmate.app.voice.online

import kotlin.math.floor

/**
 * Streaming linear resampler for mono PCM.
 *
 * Online providers disagree on output rate (Gemini and ElevenLabs stream 24 kHz, a WAV download
 * may report 22.05 kHz, MiniMax 24 kHz). The engine recreates its audio track when the rate
 * changes mid-reply, which is audible, so every chunk of one reply must be normalised to a
 * single rate. This resampler interpolates across chunk boundaries without clicks: it retains
 * the un-emitted input samples needed by the earliest pending output frame across [process] calls.
 *
 * Output grid: output frame `k` sits at input position `k * fromRate / toRate` and is linearly
 * interpolated between the two surrounding input samples. The total output length for `N` input
 * samples is `outputFrames(N) = floor(N * toRate / fromRate)`, matching the input duration. When
 * the last output positions fall between the final input sample and the end of the stream,
 * [flush] repeats the final sample (no extrapolation past it). `process` alone emits only frames
 * whose existence is guaranteed by the input seen so far; `process` + `flush` produce exactly
 * `outputFrames(N)` frames and the result is independent of chunk boundaries.
 *
 * Not thread-safe; one instance per stream. Pure JVM, no Android types.
 */
class PcmResampler(private val fromRate: Int, private val toRate: Int) {
    init {
        require(fromRate > 0 && toRate > 0) { "sample rates must be positive" }
    }

    private val step = fromRate.toDouble() / toRate
    private var nextOutPos = 0.0
    private var totalIn = 0L
    private var emitted = 0L

    // Input samples retained for output frames not yet guaranteed/emitted. [pendingStart] is the
    // absolute input index of pending[head]; older entries before [head] are compacted lazily.
    private val pending = ArrayList<Float>()
    private var head = 0
    private var pendingStart = 0L
    private var lastSample = Float.NaN

    /**
     * Resamples the next chunk. Every output frame that is guaranteed by the total input seen so
     * far (its index below `outputFrames(totalIn)`) and whose interpolation window has arrived is
     * returned; the remaining tail is returned by [flush].
     */
    fun process(samples: FloatArray): FloatArray {
        if (fromRate == toRate) {
            if (samples.isNotEmpty()) totalIn += samples.size
            return samples
        }
        if (samples.isEmpty()) return samples
        for (sample in samples) {
            pending.add(sample)
            lastSample = sample
        }
        totalIn += samples.size
        val target = outputFrames(totalIn)
        val out = ArrayList<Float>((samples.size.toLong() * toRate / fromRate).toInt() + 2)
        while (emitted < target) {
            val frame = nextGuaranteedFrame() ?: break
            out.add(frame)
            nextOutPos += step
            emitted++
        }
        dropConsumed()
        return out.toFloatArray()
    }

    /**
     * Emits the final held tail so `process` + `flush` produce exactly [outputFrames] frames.
     * Call once after the last [process]; an empty stream flushes nothing.
     */
    fun flush(): FloatArray {
        if (fromRate == toRate || totalIn == 0L) return FloatArray(0)
        val target = outputFrames(totalIn)
        val out = ArrayList<Float>(2)
        while (emitted < target) {
            val leftIndex = floor(nextOutPos).toLong()
            val fraction = (nextOutPos - leftIndex).toFloat()
            val left = if (leftIndex <= totalIn - 1) sampleAt(leftIndex) else lastSample
            val right = when {
                fraction == 0f -> left
                leftIndex + 1 <= totalIn - 1 -> sampleAt(leftIndex + 1)
                else -> left
            }
            out.add(left + (right - left) * fraction)
            nextOutPos += step
            emitted++
        }
        return out.toFloatArray()
    }

    /** Next interpolated frame, or null when its right-hand input sample has not arrived yet. */
    private fun nextGuaranteedFrame(): Float? {
        val leftIndex = floor(nextOutPos).toLong()
        val fraction = (nextOutPos - leftIndex).toFloat()
        if (leftIndex > totalIn - 1) return null
        if (fraction == 0f) return sampleAt(leftIndex)
        // Wait for the right-hand sample instead of holding the left one: holding early would
        // make the result depend on chunk boundaries.
        if (leftIndex + 1 > totalIn - 1) return null
        val left = sampleAt(leftIndex)
        val right = sampleAt(leftIndex + 1)
        return left + (right - left) * fraction
    }

    /** Total output frames produced by `process` + [flush] for [inputFrames] input samples. */
    fun outputFrames(inputFrames: Long): Long {
        if (inputFrames <= 0L) return 0L
        return inputFrames * toRate / fromRate
    }

    private fun sampleAt(index: Long): Float {
        val offset = (index - pendingStart + head).toInt()
        return if (offset in head until pending.size) pending[offset] else lastSample
    }

    private fun dropConsumed() {
        val keepFrom = floor(nextOutPos).toLong()
        val drop = (keepFrom - pendingStart).coerceAtLeast(0L).coerceAtMost((pending.size - head).toLong()).toInt()
        if (drop <= 0) return
        head += drop
        pendingStart += drop
        if (head > 1024 && head * 2 >= pending.size) {
            pending.subList(0, head).clear()
            head = 0
        }
    }
}
