package com.bydmate.app.ui.debug

import android.content.SharedPreferences

/**
 * Debug-only persistence for the head-unit spike: recorded results, the cross-start timeline of
 * check 5, the wake watch of check 10 and the last wake observation.
 *
 * Stored in the spike's own preferences file (`spike_head_unit`) as newline-separated plain text
 * so the user can also read the file over ADB if the screen is unavailable. Every recorded line is
 * content-free: counts, flags, timings, modes and state names only; recognized speech is stored
 * as an utterance count and character lengths, never as text.
 *
 * Records are append-only — each result gets its own id from a persisted sequence — so repeat
 * recordings of one check never replace each other (W-25: H1). Writes that another process start
 * must see (results, timeline, wake watch) use `commit()` rather than `apply()` because the head
 * unit may sleep or the process may be killed right after the write.
 */
@Suppress("TooManyFunctions") // store surface: results, timeline events, watch anchors, wake data and prefs
internal class HeadUnitSpikeStore(private val prefs: SharedPreferences) {

    /** All recorded results, oldest first. */
    fun results(): List<SpikeResult> = prefs.getString(KEY_RESULTS, "").orEmpty()
        .lineSequence()
        .mapIndexedNotNull { index, line -> decodeResult(index, line) }
        .toList()

    /**
     * Appends a new result under a fresh id and returns the bounded list.
     *
     * [item] names the check and the condition, [value] is the content-free measurement, and
     * [verdict] is the check outcome when it produced one. Nothing is ever replaced: repeating a
     * check adds another line.
     */
    fun addResult(
        item: String,
        value: String,
        verdict: SpikeVerdict? = null,
        wallMs: Long = System.currentTimeMillis(),
    ): List<SpikeResult> = synchronized(LOCK) {
        val existing = results()
        val nextSeq = prefs.getLong(KEY_RESULT_SEQ, 0L) + 1
        val result = SpikeResult(
            id = "r$nextSeq",
            item = item.oneLine(),
            value = value.oneLine(),
            wallMs = wallMs,
            verdict = verdict,
        )
        val bounded = (existing + result).takeLast(MAX_RESULTS)
        prefs.edit()
            .putLong(KEY_RESULT_SEQ, nextSeq)
            .putString(KEY_RESULTS, bounded.joinToString("\n", transform = ::encodeResult))
            .commit()
        changeVersion++
        bounded
    }

    /** Drops every recorded result; the id sequence continues so ids stay unique. */
    fun clearResults() = synchronized(LOCK) {
        prefs.edit().remove(KEY_RESULTS).commit()
        changeVersion++
    }

    /** The persisted timeline, oldest first. */
    fun timeline(): List<SpikeTimelineEvent> = prefs.getString(KEY_TIMELINE, "").orEmpty()
        .lineSequence()
        .mapNotNull(::decodeEvent)
        .toList()

    /** Appends [event], bounding the log to the newest [MAX_TIMELINE] entries, and returns the log. */
    fun appendEvent(event: SpikeTimelineEvent): List<SpikeTimelineEvent> = synchronized(LOCK) {
        val updated = (timeline() + event).takeLast(MAX_TIMELINE)
        prefs.edit().putString(KEY_TIMELINE, updated.joinToString("\n", transform = ::encodeEvent)).commit()
        changeVersion++
        updated
    }

    /** Drops the persisted timeline. */
    fun clearTimeline() = synchronized(LOCK) {
        prefs.edit().remove(KEY_TIMELINE).commit()
        changeVersion++
    }

    // --- Wake watch (check 10) -------------------------------------------------------------

    /** True while the persistent wake watch is armed. */
    fun watchArmed(): Boolean = prefs.getBoolean(KEY_WATCH_ARMED, false)

    /** Arms or disarms the persistent wake watch. */
    fun setWatchArmed(armed: Boolean) = synchronized(LOCK) {
        prefs.edit().putBoolean(KEY_WATCH_ARMED, armed).commit()
        changeVersion++
    }

    /** The last sample the wake watch persisted, or null before its first sample. */
    fun watchAnchor(): SpikeWatchAnchor? = prefs.getString(KEY_WATCH_ANCHOR, null)?.let(::decodeAnchor)

    /** Persists [anchor] as the reference sample for the next wake comparison. */
    fun saveWatchAnchor(anchor: SpikeWatchAnchor) = synchronized(LOCK) {
        prefs.edit().putString(KEY_WATCH_ANCHOR, encodeAnchor(anchor)).commit()
        changeVersion++
    }

    /** The wake watch's own transition log, oldest first. */
    fun watchEvents(): List<SpikeTimelineEvent> = prefs.getString(KEY_WATCH_EVENTS, "").orEmpty()
        .lineSequence()
        .mapNotNull(::decodeEvent)
        .toList()

    /** Appends [event] to the wake watch's log, bounded to the newest [MAX_WATCH_EVENTS]. */
    fun appendWatchEvent(event: SpikeTimelineEvent): List<SpikeTimelineEvent> = synchronized(LOCK) {
        val updated = (watchEvents() + event).takeLast(MAX_WATCH_EVENTS)
        prefs.edit().putString(KEY_WATCH_EVENTS, updated.joinToString("\n", transform = ::encodeEvent)).commit()
        changeVersion++
        updated
    }

    /** The most recent wake observation, or null when no wake/gap was observed yet. */
    fun lastWake(): SpikeWakeSnapshot? {
        val text = prefs.getString(KEY_WAKE_TEXT, null) ?: return null
        val verdict = SpikeVerdict.fromName(prefs.getString(KEY_WAKE_VERDICT, "").orEmpty()) ?: return null
        return SpikeWakeSnapshot(
            wallMs = prefs.getLong(KEY_WAKE_WALL, 0L),
            verdict = verdict,
            text = text,
        )
    }

    /** Persists the latest wake observation for the screen and the export. */
    fun saveLastWake(snapshot: SpikeWakeSnapshot) = synchronized(LOCK) {
        prefs.edit()
            .putLong(KEY_WAKE_WALL, snapshot.wallMs)
            .putString(KEY_WAKE_VERDICT, snapshot.verdict.name)
            .putString(KEY_WAKE_TEXT, snapshot.text.oneLine())
            .commit()
        changeVersion++
    }

    /** Clears the wake watch's anchor, events and last observation; keeps the armed flag. */
    fun clearWatchData() = synchronized(LOCK) {
        prefs.edit()
            .remove(KEY_WATCH_ANCHOR)
            .remove(KEY_WATCH_EVENTS)
            .remove(KEY_WAKE_WALL)
            .remove(KEY_WAKE_VERDICT)
            .remove(KEY_WAKE_TEXT)
            .commit()
        changeVersion++
    }

    private fun encodeResult(result: SpikeResult): String = listOf(
        result.id.oneLine(),
        result.wallMs.toString(),
        result.verdict?.name ?: NULL,
        result.item.oneLine(),
        result.value.oneLine(),
    ).joinToString(SEPARATOR.toString())

    private fun decodeResult(index: Int, line: String): SpikeResult? {
        val parts = line.split(SEPARATOR, limit = 5)
        if (isResultLine(parts)) {
            return SpikeResult(
                id = parts[0],
                item = parts[3],
                value = parts[4],
                wallMs = parts[1].toLongOrNull() ?: 0L,
                verdict = SpikeVerdict.fromName(parts[2]),
            )
        }
        // Legacy lines written before W-25: `item|value`, replaced by item.
        val legacySeparator = line.indexOf(SEPARATOR)
        if (legacySeparator <= 0) return null
        return SpikeResult(
            id = "legacy-$index",
            item = line.substring(0, legacySeparator),
            value = line.substring(legacySeparator + 1),
        )
    }

    /** A v1 result line: `r<seq>|wallMs|verdict|item|value`. */
    private fun isResultLine(parts: List<String>): Boolean =
        parts.size == 5 && hasResultHead(parts[0], parts[1])

    private fun hasResultHead(id: String, wallMs: String): Boolean =
        id.startsWith("r") && id.drop(1).toLongOrNull() != null && wallMs.toLongOrNull() != null

    private fun encodeEvent(event: SpikeTimelineEvent): String =
        listOf(
            event.wallMs.toString(),
            event.elapsedMs.toString(),
            event.source.oneLine(),
            event.detail.oneLine(),
        ).joinToString(SEPARATOR.toString())

    private fun decodeEvent(line: String): SpikeTimelineEvent? {
        val parts = line.split(SEPARATOR, limit = 4)
        if (parts.size < 4) return null
        val wallMs = parts[0].toLongOrNull() ?: return null
        val elapsedMs = parts[1].toLongOrNull() ?: return null
        return SpikeTimelineEvent(wallMs, elapsedMs, parts[2], parts[3])
    }

    private fun encodeAnchor(anchor: SpikeWatchAnchor): String = listOf(
        anchor.wallMs.toString(),
        anchor.elapsedMs.toString(),
        anchor.uptimeMs.toString(),
        anchor.bootCount.toString(),
        anchor.powerState?.toString() ?: NULL,
        anchor.gear?.toString() ?: NULL,
        anchor.belt?.toString() ?: NULL,
        anchor.ignitionReady?.toFlag() ?: NULL,
        anchor.ignitionPowered?.toFlag() ?: NULL,
        anchor.ignitionPower?.oneLine() ?: NULL,
        anchor.offElapsedMs?.toString() ?: NULL,
        anchor.offWallMs?.toString() ?: NULL,
        anchor.zone.oneLine().ifEmpty { NULL },
        anchor.offsetMs.toString(),
    ).joinToString(SEPARATOR.toString())

    private fun decodeAnchor(line: String): SpikeWatchAnchor? {
        val parts = line.split(SEPARATOR, limit = 14)
        if (parts.size < 14) return null
        return SpikeWatchAnchor(
            wallMs = parts[0].toLongOrNull() ?: return null,
            elapsedMs = parts[1].toLongOrNull() ?: 0L,
            uptimeMs = parts[2].toLongOrNull() ?: 0L,
            bootCount = parts[3].toIntOrNull() ?: -1,
            powerState = parts[4].intOrNull(),
            gear = parts[5].intOrNull(),
            belt = parts[6].intOrNull(),
            ignitionReady = parts[7].boolOrNull(),
            ignitionPowered = parts[8].boolOrNull(),
            ignitionPower = parts[9].takeUnless { it == NULL || it.isEmpty() },
            offElapsedMs = parts[10].longOrNull(),
            offWallMs = parts[11].longOrNull(),
            zone = parts[12].takeUnless { it == NULL }.orEmpty(),
            offsetMs = parts[13].toIntOrNull() ?: 0,
        )
    }

    private fun Boolean.toFlag(): String = if (this) "1" else "0"

    private fun String.intOrNull(): Int? = takeUnless { it == NULL }?.toIntOrNull()

    private fun String.longOrNull(): Long? = takeUnless { it == NULL }?.toLongOrNull()

    private fun String.boolOrNull(): Boolean? = when (this) {
        "1" -> true
        "0" -> false
        else -> null
    }

    companion object {
        const val PREFS_NAME = "spike_head_unit"
        private const val KEY_RESULTS = "results"
        private const val KEY_RESULT_SEQ = "result_seq"
        private const val KEY_TIMELINE = "timeline"
        private const val KEY_WATCH_ARMED = "watch_armed"
        private const val KEY_WATCH_ANCHOR = "watch_anchor"
        private const val KEY_WATCH_EVENTS = "watch_events"
        private const val KEY_WAKE_WALL = "wake_wall"
        private const val KEY_WAKE_VERDICT = "wake_verdict"
        private const val KEY_WAKE_TEXT = "wake_text"
        private const val SEPARATOR = '|'
        private const val NULL = "-"
        private const val MAX_RESULTS = 500
        private const val MAX_TIMELINE = 300
        private const val MAX_WATCH_EVENTS = 150
        private val LOCK = Any()

        /**
         * Bumped on every store write, from any instance, so a polling screen notices results
         * added by the wake watch (which holds its own instance).
         */
        @Volatile
        var changeVersion: Long = 0L
            private set

        /** Opens the spike store in its own preferences file. */
        fun open(context: android.content.Context): HeadUnitSpikeStore = HeadUnitSpikeStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE),
        )
    }
}
