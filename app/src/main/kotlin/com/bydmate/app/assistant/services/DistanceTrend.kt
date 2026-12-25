package com.bydmate.app.assistant.services

/** Samples closer together than this add nothing to a trend judged over minutes. */
private const val SAMPLE_SPACING_MS = 5_000L

/** Longest window any caller judges; older samples are dropped. */
private const val RETAIN_MS = 180_000L

/**
 * Recent straight-line distances from the car to one target, stamped with elapsed real time.
 * Not thread-safe: the owning monitor guards it.
 */
internal class DistanceTrend {

    private data class Sample(val atElapsedMs: Long, val meters: Double)

    private val samples = ArrayDeque<Sample>()

    /**
     * Records [meters] measured at [atElapsedMs] and returns how many metres the car has gained
     * on the target since the oldest sample aged [minAgeMs] to [maxAgeMs] (negative when it
     * moved away), or null when no sample of that age exists.
     */
    fun gainedMeters(atElapsedMs: Long, meters: Double, minAgeMs: Long, maxAgeMs: Long): Double? {
        while (samples.isNotEmpty() && atElapsedMs - samples.first().atElapsedMs > RETAIN_MS) {
            samples.removeFirst()
        }
        val reference = samples.firstOrNull { atElapsedMs - it.atElapsedMs in minAgeMs..maxAgeMs }
        val last = samples.lastOrNull()
        if (last == null || atElapsedMs - last.atElapsedMs >= SAMPLE_SPACING_MS) {
            samples.addLast(Sample(atElapsedMs, meters))
        }
        return reference?.let { it.meters - meters }
    }
}
