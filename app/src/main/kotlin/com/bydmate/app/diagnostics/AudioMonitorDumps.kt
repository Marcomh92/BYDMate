package com.bydmate.app.diagnostics

import com.bydmate.app.data.vehicle.AudioDumpPart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

// What the voice classes ask a dump for when the assistant's sound did not work.
private val FAULTS = setOf(
    "not-saved-method",
    "speech-failed",
    "frames-not-played",
    "media-not-paused",
    "write-stalled",
)

// Asked while an utterance plays; the speech engine limits how often.
private const val SPEECH_PLAYING = "speech-playing"

// Reasons about sound playing right now: its live track is what the dump is for.
private val LIVE_REASONS = FAULTS + SPEECH_PLAYING

private fun poolOf(reason: String): AudioDumpPool = when {
    reason.startsWith("call_") || reason.startsWith("gear_r") -> AudioDumpPool.CALL
    reason in FAULTS -> AudioDumpPool.FAULT
    reason == SPEECH_PLAYING -> AudioDumpPool.SPEECH
    else -> AudioDumpPool.ROUTINE
}

/**
 * Decides when the system dumps of one monitoring run are taken, and takes them one part at a
 * time. A request is never dropped: it waits, and the next series carries the reasons of all
 * that wait, except failures that still cool down.
 *
 * - Calls, reverse gear and playing speech: at once.
 * - A failure of the assistant's sound: at once, then at most every [FAULT_COOLDOWN_MS] per kind,
 *   so one that repeats with every phrase cannot use up the storage in a drive.
 * - A level somebody else changed: at most every [VOLUME_COOLDOWN_MS].
 * - Everything but calls, gear, speech and failures: [MIN_GAP_MS] after the previous series.
 *
 * A failure or playing speech that comes while a series runs gets the tracks and the audio
 * service right after the part being read, because an utterance may be over before the series is.
 *
 * A series is kept in the [AudioDumpPool] of its most important reason, so routine dumps can
 * never push out those of a call, gear R or a failure.
 */
internal class AudioMonitorDumps(
    private val environment: AudioMonitorEnvironment,
    store: AudioMonitorStore,
    private val emit: AudioMonitorEmit,
) {
    private val writer = AudioMonitorDumpWriter(environment, store, emit)
    private val logLines = AudioMonitorLogLines(environment, writer, emit)

    // Guards the three fields below.
    private val lock = Any()
    // Reason to the elapsed time from which its series may start.
    private val pending = LinkedHashMap<String, Long>()
    private val takenAtMs = HashMap<String, Long>()
    private var lastSeriesAtMs: Long? = null

    private val wake = Channel<Unit>(Channel.CONFLATED)
    // One series at a time, the export's included.
    private val mutex = Mutex()

    /** Asks for a series for [reason], at once or as soon as the rules above allow. */
    fun request(reason: String) {
        val now = environment.elapsedClock()
        val due = synchronized(lock) {
            val due = dueAt(reason, now)
            pending[reason] = minOf(due, pending[reason] ?: due)
            due
        }
        if (due > now) emit("dump", "deferred", listOf("reason" to reason, "ms" to due - now))
        wake.trySend(Unit)
    }

    /** Takes a series now, in the caller's coroutine, for [reason] and what else may go along. */
    suspend fun takeNow(reason: String) = mutex.withLock { take(claim(extra = reason)) }

    suspend fun run() {
        while (true) {
            val waitMs = synchronized(lock) { pending.values.minOrNull() }?.minus(environment.elapsedClock())
            when {
                waitMs == null -> wake.receive()
                waitMs > 0 -> withTimeoutOrNull(waitMs) { wake.receive() }
                else -> mutex.withLock { takeDue() }
            }
        }
    }

    // An export may have taken what was due while this waited for the lock: what is left then
    // keeps waiting for its own time.
    private suspend fun takeDue() {
        val now = environment.elapsedClock()
        if (synchronized(lock) { pending.values.any { it <= now } }) take(claim())
    }

    suspend fun readLogLinesPeriodically() = logLines.readPeriodically()

    /** Callers hold [lock]. */
    private fun dueAt(reason: String, now: Long): Long {
        if (poolOf(reason) == AudioDumpPool.CALL || reason == SPEECH_PLAYING) return now
        val takenAt = takenAtMs[reason]
        if (reason in FAULTS) return maxOf(now, takenAt?.plus(FAULT_COOLDOWN_MS) ?: now)
        val gapOverAt = lastSeriesAtMs?.plus(MIN_GAP_MS) ?: now
        val cooledAt = takenAt?.takeIf { reason == VOLUME_CHANGED }?.plus(VOLUME_COOLDOWN_MS) ?: now
        return maxOf(now, gapOverAt, cooledAt)
    }

    /**
     * Empties the waiting requests that pass [isWanted] (reason, due time), plus [extra]. A
     * failure that is not due yet keeps waiting: riding along on every series, one that repeats
     * with each phrase would fill its pool and push out the dump of its first time.
     */
    private fun claim(
        extra: String? = null,
        isWanted: (String, Long) -> Boolean = { reason, due ->
            reason !in FAULTS || due <= environment.elapsedClock()
        },
    ): List<String> = synchronized(lock) {
        val waiting = pending.filter { (reason, due) -> isWanted(reason, due) }.keys.toList()
        waiting.forEach { pending.remove(it) }
        val reasons = waiting + listOfNotNull(extra)
        if (reasons.isEmpty()) return@synchronized reasons
        val now = environment.elapsedClock()
        lastSeriesAtMs = now
        reasons.forEach { takenAtMs[it] = now }
        reasons
    }

    private suspend fun take(reasons: List<String>) {
        if (reasons.isEmpty()) return
        val isLive = reasons.any { it in LIVE_REASONS }
        for (part in if (isLive) TRACKS_FIRST else AudioDumpPart.values().toList()) {
            save(part, reasons)
            takeLiveInBetween()
        }
    }

    private suspend fun takeLiveInBetween() {
        val now = environment.elapsedClock()
        val reasons = claim { reason, due -> reason in LIVE_REASONS && due <= now }
        if (reasons.isEmpty()) return
        save(AudioDumpPart.AUDIO_FLINGER, reasons)
        save(AudioDumpPart.AUDIO, reasons)
    }

    private suspend fun save(part: AudioDumpPart, reasons: List<String>) {
        val reason = reasons.joinToString("+")
        val pool = reasons.minOf { poolOf(it) }
        if (part == AudioDumpPart.LOG_LINES) {
            logLines.saveAround(pool, reason)
        } else {
            val text = writer.read(part)
            if (text == null) writer.unavailable(part, reason) else writer.save(pool, part, reason, writer.clean(text))
        }
        // A gap, so the daemon is not busy with nothing but dumps.
        delay(PART_GAP_MS)
    }

    companion object {
        /** The reason for a level or mute that changed without a write of the app. */
        const val VOLUME_CHANGED = "volume_changed"

        private const val MIN_GAP_MS = 15_000L
        private const val FAULT_COOLDOWN_MS = 10 * 60_000L
        private const val VOLUME_COOLDOWN_MS = 2 * 60_000L
        private const val PART_GAP_MS = 250L
        private val TRACKS_FIRST = listOf(
            AudioDumpPart.AUDIO_FLINGER,
            AudioDumpPart.AUDIO,
            AudioDumpPart.AUDIO_POLICY,
            AudioDumpPart.LOG_LINES,
        )
    }
}
