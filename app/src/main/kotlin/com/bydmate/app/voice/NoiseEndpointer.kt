package com.bydmate.app.voice

import kotlin.math.sqrt

/**
 * End of a phrase in noise, for the case Silero VAD misses it or sits on it (field log
 * 2026-11-15, DiLink 3 at speed): tyre and wind noise keep the VAD in "speech" long after the
 * driver stopped talking, so the segment never closes, nothing reaches recognition and the
 * session ends without a command.
 *
 * Works on loudness relative to the cabin's own noise floor, never on an absolute level. The
 * floor is a low percentile of the recent frames that are not clearly louder than it, so the
 * driver's voice never lifts it however long they talk. While the VAD is in speech, a tail of
 * frames that are not clearly louder than the floor ends the phrase ([Decision.FLUSH]: the caller
 * flushes the VAD so the segment is decoded), once enough louder frames (words) preceded it. One
 * isolated louder frame inside the tail (a bump) neither counts towards it nor restarts it; a
 * second one restarts it. The tail and the words are measured against the floor known at that
 * moment, so words spoken right after the button press, before the floor was measured, still
 * count. A noisy cabin whose tail is itself that loud uses [quietTailMs], anything quieter
 * [quietCabinTailMs]. No length limit is imposed on a phrase.
 *
 * A driver who talks from the first frame leaves a floor estimated from speech. Until the floor is
 * trusted (enough of its frames heard outside VAD speech, or frames as steady as noise is), the
 * tail must also be at most [UNTRUSTED_TAIL_RATIO] of the words.
 *
 * Pure: frame loudness in, decision out.
 */
internal class NoiseEndpointer(
    /** Below this floor (RMS of 16-bit PCM) the cabin counts as quiet: parked or slow, ~60. */
    private val noisyFloorRms: Double = NOISY_FLOOR_RMS,
    /** A frame this many times the floor is the driver's voice over the noise. */
    private val loudRatio: Double = 1.35,
    private val minLoudMs: Long = 400,
    /** Quiet tail before a noisy-cabin flush: the configured silence threshold, capped by the
     *  engine at 2000 ms so a long threshold cannot disable this flush; the default matches the
     *  800 ms field-tested threshold. */
    private val quietTailMs: Long = 800,
    /** Quiet tail below the noisy floor: the configured silence threshold, uncapped. */
    private val quietCabinTailMs: Long = quietTailMs,
) {
    enum class Decision { NONE, FLUSH }

    private class Frame(val rms: Double, val ms: Long)

    /** Length of the quiet tail and the index in [run] where it begins. */
    private class Tail(val quietMs: Long, val start: Int)

    private val floorHistory = ArrayDeque<Double>()
    private val run = ArrayDeque<Frame>()   // frames since the VAD went into speech
    private var nonSpeechFloorFrames = 0
    private var isSeedSteady = false        // the first frames of the floor varied like noise

    /** The current noise floor estimate (RMS); 0 before the first frame. */
    var floor: Double = 0.0
        private set

    /** Loud speech in the phrase that was ended last, for the log. */
    var lastLoudMs: Long = 0
        private set

    /** Quiet measured at the end of the latest speech run, for the log. */
    var lastSilenceMs: Long = 0
        private set

    val noisy: Boolean get() = floorHistory.size >= MIN_FLOOR_FRAMES && floor >= noisyFloorRms

    fun onFrame(rms: Double, frameMs: Long, vadInSpeech: Boolean): Decision {
        // A read of a few samples rounds to 0 ms: it carries no time.
        if (frameMs <= 0) return Decision.NONE
        updateFloor(rms, vadInSpeech)
        // The VAD's own end-of-phrase frame still belongs to the run its silence is measured on.
        if (!vadInSpeech && run.isEmpty()) return Decision.NONE
        run.addLast(Frame(rms, frameMs))
        if (run.size > MAX_RUN_FRAMES) run.removeFirst()
        val tail = quietTail()
        lastSilenceMs = tail.quietMs
        if (!vadInSpeech) {
            run.clear()
            return Decision.NONE
        }
        val tailLevel = median(run.drop(tail.start))
        // A silent cabin behind a floor misjudged from speech must not get the noisy cabin's cap.
        val isNoisyTail = noisy && tailLevel >= noisyFloorRms
        if (tail.quietMs < if (isNoisyTail) quietTailMs else quietCabinTailMs) return Decision.NONE
        val words = run.take(tail.start).filter { isLoud(it) }
        val loudMs = words.sumOf { it.ms }
        if (loudMs < minLoudMs) return Decision.NONE
        if (!isFloorTrusted() && tailLevel > median(words) * UNTRUSTED_TAIL_RATIO) return Decision.NONE
        lastLoudMs = loudMs
        run.clear()
        return Decision.FLUSH
    }

    // Words do not move the floor: only frames not clearly louder than it are kept.
    private fun updateFloor(rms: Double, vadInSpeech: Boolean) {
        if (floorHistory.size >= MIN_FLOOR_FRAMES && rms >= floor * loudRatio) return
        floorHistory.addLast(rms)
        if (floorHistory.size > FLOOR_FRAMES) floorHistory.removeFirst()
        floor = lowPercentile(floorHistory)
        if (!vadInSpeech) nonSpeechFloorFrames++
        if (floorHistory.size == MIN_FLOOR_FRAMES) isSeedSteady = isFloorSteady()
    }

    private fun isFloorTrusted(): Boolean = nonSpeechFloorFrames >= MIN_FLOOR_FRAMES ||
        isSeedSteady || (floorHistory.size >= MIN_FLOOR_FRAMES && isFloorSteady())

    private fun isFloorSteady(): Boolean = percentile(floorHistory, 0.8) < floor * loudRatio

    private fun median(frames: List<Frame>): Double = percentile(frames.map { it.rms }, 0.5)

    private fun isLoud(frame: Frame): Boolean = frame.rms >= floor * loudRatio

    // Re-read against the current floor on every frame: a floor that drops after the driver's
    // first words must not leave those words counted as quiet.
    private fun quietTail(): Tail {
        var quietMs = 0L
        var bumpSeen = false
        var index = run.lastIndex
        while (index >= 0) {
            val frame = run[index]
            if (!isLoud(frame)) {
                quietMs += frame.ms
            } else if (!bumpSeen && isBump(index)) {
                bumpSeen = true
            } else {
                break
            }
            index--
        }
        return Tail(quietMs, index + 1)
    }

    /** A loud frame with a quiet frame on both sides. */
    private fun isBump(index: Int): Boolean =
        index > 0 && index < run.lastIndex && !isLoud(run[index - 1]) && !isLoud(run[index + 1])

    companion object {
        /** Quiet cabin measured at ~60 RMS, highway at ~420 (2026-11-15 log). */
        const val NOISY_FLOOR_RMS = 180.0
        /** Noise frames the floor is taken from (~5 s at 100 ms frames). */
        private const val FLOOR_FRAMES = 50
        /** Frames before the cabin can count as noisy (~1 s). */
        private const val MIN_FLOOR_FRAMES = 10
        /** Frames of one VAD speech run kept for the loud count (~60 s). */
        private const val MAX_RUN_FRAMES = 600
        /** Loudest tail, against the words, that ends a phrase while the floor is not trusted. */
        private const val UNTRUSTED_TAIL_RATIO = 0.5

        /** 20th percentile: the noise between words, not the words. */
        internal fun lowPercentile(values: Collection<Double>): Double = percentile(values, 0.2)

        private fun percentile(values: Collection<Double>, fraction: Double): Double {
            if (values.isEmpty()) return 0.0
            val sorted = values.sorted()
            return sorted[((sorted.size - 1) * fraction).toInt()]
        }

        fun rms(samples: ShortArray): Double {
            if (samples.isEmpty()) return 0.0
            var sum = 0.0
            for (s in samples) sum += s.toDouble() * s
            return sqrt(sum / samples.size)
        }
    }
}
