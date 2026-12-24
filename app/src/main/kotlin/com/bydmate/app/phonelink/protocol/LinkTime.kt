package com.bydmate.app.phonelink.protocol

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Time rules of LP.8: epoch milliseconds, UTC-midnight all-day items and the window match. */
object LinkTime {
    /** Whether [epochMs] is a UTC midnight, the only `begin_ms`/`end_ms` an all-day item has. */
    fun isUtcMidnight(epochMs: Long): Boolean = epochMs % Limits.MILLIS_PER_DAY == 0L

    /** The local date of [epochMs] in [zone]. */
    fun localDateOf(epochMs: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()

    /** The UTC date of [epochMs]. */
    fun utcDateOf(epochMs: Long): LocalDate =
        Instant.ofEpochMilli(epochMs).atZone(ZoneOffset.UTC).toLocalDate()

    /**
     * Whether an item matches the window `[fromMs, toMs)` in [zone] per LP.8.
     *
     * A timed item matches when `beginMs < toMs` and either `endMs > fromMs` or
     * `endMs == beginMs && beginMs >= fromMs`. An all-day item matches when any of its dates
     * (its UTC-midnight range `[beginMs, endMs)`, end exclusive) lies between the local date of
     * `fromMs` and the local date of `toMs − 1`, inclusive, in [zone].
     */
    @Suppress("LongParameterList") // the six LP.8 window-matching inputs
    fun matchesWindow(
        beginMs: Long,
        endMs: Long,
        allDay: Boolean,
        fromMs: Long,
        toMs: Long,
        zone: ZoneId,
    ): Boolean {
        if (!allDay) {
            if (beginMs >= toMs) return false
            if (endMs > fromMs) return true
            return endMs == beginMs && beginMs >= fromMs
        }
        val firstDate = utcDateOf(beginMs)
        val endDate = utcDateOf(endMs)
        if (!endDate.isAfter(firstDate)) return false
        val windowStart = localDateOf(fromMs, zone)
        val windowEnd = localDateOf(toMs - 1, zone)
        if (windowEnd.isBefore(windowStart)) return false
        return !firstDate.isAfter(windowEnd) && endDate.isAfter(windowStart)
    }
}
