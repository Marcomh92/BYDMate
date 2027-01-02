package com.bydmate.app.diagnostics

import com.bydmate.app.data.vehicle.AudioDumpPart
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The audio log lines of one monitoring run. [readPeriodically] follows the log and keeps every
 * line once; [saveAround] keeps the lines around one moment with that moment's dumps, where the
 * quiet hours cannot push them out.
 */
internal class AudioMonitorLogLines(
    private val environment: AudioMonitorEnvironment,
    private val writer: AudioMonitorDumpWriter,
    private val emit: AudioMonitorEmit,
) {
    // The three below belong to the periodic read alone.
    private val seen = LinkedHashSet<String>()
    private var newestMs: Long? = null
    private var lastReadMs: Long? = null

    suspend fun readPeriodically() {
        while (true) {
            delay(READ_EVERY_MS)
            readNew()
        }
    }

    /** Saves the last [AROUND_MS] of the log into [pool], lines already kept elsewhere included. */
    suspend fun saveAround(pool: AudioDumpPool, reason: String) {
        val text = writer.readLogLines(environment.clock() - AROUND_MS)
        if (text == null) {
            writer.unavailable(AudioDumpPart.LOG_LINES, reason)
            return
        }
        writer.save(pool, AudioDumpPart.LOG_LINES, reason, writer.clean(text))
    }

    private suspend fun readNew() {
        val startedMs = environment.clock()
        // From the newest line seen, so that a line lost in between shows as a gap.
        val since = (newestMs ?: lastReadMs)?.minus(OVERLAP_MS)
        val text = writer.readLogLines(since)
        if (text == null) {
            writer.unavailable(AudioDumpPart.LOG_LINES, "periodic")
            return
        }
        lastReadMs = startedMs
        noteGap(text)
        val fresh = writer.clean(text).lineSequence()
            .filter { it.isNotBlank() }
            // What the daemon says about the read itself is news every time.
            .filter { isReadMarker(it) || seen.add(it) }
            .joinToString("") { "$it\n" }
        forgetOldest()
        writer.save(AudioDumpPool.LOG, AudioDumpPart.LOG_LINES, "periodic", fresh)
    }

    private fun noteGap(text: String) {
        val times = text.lineSequence().mapNotNull(::wallMsOf).toList()
        val oldest = times.minOrNull() ?: return
        val previous = newestMs
        if (previous != null && oldest > previous) {
            emit(
                "dump",
                "log-gap",
                listOf("from" to AudioMonitorFormat.time(previous), "to" to AudioMonitorFormat.time(oldest)),
            )
        }
        newestMs = times.maxOrNull()
    }

    // `logcat -v time` leaves the year out; a date ahead of the clock is one of last December.
    private fun wallMsOf(line: String): Long? {
        val stamp = LOG_TIME.find(line)?.value ?: return null
        return runCatching {
            val zone = ZoneId.systemDefault()
            val now = Instant.ofEpochMilli(environment.clock()).atZone(zone)
            var time = LocalDateTime.parse("${now.year}-$stamp", PARSER).atZone(zone)
            if (time.isAfter(now.plusDays(1))) time = time.minusYears(1)
            time.toInstant().toEpochMilli()
        }.getOrNull()
    }

    private fun isReadMarker(line: String): Boolean = line.startsWith("[cut:") || line.startsWith("[timeout ")

    private fun forgetOldest() {
        val oldest = seen.iterator()
        while (seen.size > SEEN_LINES && oldest.hasNext()) {
            oldest.next()
            oldest.remove()
        }
    }

    private companion object {
        // Often enough that a busy head unit's log buffer does not rotate in between.
        const val READ_EVERY_MS = 15_000L
        const val OVERLAP_MS = 2_000L
        const val AROUND_MS = 60_000L
        // Well above what one read of the log buffer returns.
        const val SEEN_LINES = 10_000

        val LOG_TIME = Regex("""^\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}""")
        val PARSER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }
}
