package com.bydmate.app.ui.debug

import android.content.SharedPreferences

/**
 * Debug-only persistence for the head-unit spike: recorded results (one line per item), the
 * cross-start timeline of check 5 and the last-seen anchor of check 10.
 *
 * Stored in the spike's own preferences file (`spike_head_unit`) as newline-separated plain text
 * so the user can also read the file over ADB if the screen is unavailable.
 */
internal class HeadUnitSpikeStore(private val prefs: SharedPreferences) {

    /** All recorded results, one per item; a later recording of the same item replaces it. */
    fun results(): List<SpikeResult> = prefs.getString(KEY_RESULTS, "").orEmpty()
        .lineSequence()
        .mapNotNull { line ->
            val separator = line.indexOf(SEPARATOR)
            if (separator <= 0) null else SpikeResult(line.substring(0, separator), line.substring(separator + 1))
        }
        .toList()

    /**
     * Records [result], replacing an earlier line with the same item, and returns the new list.
     *
     * Callers that record two conditions of one check must put the condition in the item key (for
     * example the audio mode or the belt state), otherwise the second recording replaces the first.
     */
    fun addResult(result: SpikeResult): List<SpikeResult> {
        val sanitized = SpikeResult(result.item.oneLine(), result.value.oneLine())
        val existing = results()
        val replaced = existing.map { if (it.item == sanitized.item) sanitized else it }
        val updated = if (replaced.any { it.item == sanitized.item }) replaced else replaced + sanitized
        val bounded = updated.takeLast(MAX_RESULTS)
        prefs.edit().putString(KEY_RESULTS, bounded.joinToString("\n") { it.item + SEPARATOR + it.value }).apply()
        return bounded
    }

    /** Drops every recorded result. */
    fun clearResults() {
        prefs.edit().remove(KEY_RESULTS).apply()
    }

    /** The persisted timeline, oldest first. */
    fun timeline(): List<SpikeTimelineEvent> = prefs.getString(KEY_TIMELINE, "").orEmpty()
        .lineSequence()
        .mapNotNull(::decodeEvent)
        .toList()

    /** Appends [event], bounding the log to the newest [MAX_TIMELINE] entries, and returns the log. */
    fun appendEvent(event: SpikeTimelineEvent): List<SpikeTimelineEvent> {
        val updated = (timeline() + event).takeLast(MAX_TIMELINE)
        prefs.edit().putString(KEY_TIMELINE, updated.joinToString("\n", transform = ::encodeEvent)).apply()
        return updated
    }

    /** Drops the persisted timeline. */
    fun clearTimeline() {
        prefs.edit().remove(KEY_TIMELINE).apply()
    }

    /** The last-seen anchor from the previous spike screen open, or null on first use. */
    fun lastSeen(): SpikeSeen? {
        if (!prefs.contains(KEY_SEEN_WALL)) return null
        return SpikeSeen(
            wallMs = prefs.getLong(KEY_SEEN_WALL, 0L),
            elapsedMs = prefs.getLong(KEY_SEEN_ELAPSED, 0L),
            uptimeMs = prefs.getLong(KEY_SEEN_UPTIME, 0L),
        )
    }

    /** Persists [seen] as the new last-seen anchor. */
    fun saveSeen(seen: SpikeSeen) {
        prefs.edit()
            .putLong(KEY_SEEN_WALL, seen.wallMs)
            .putLong(KEY_SEEN_ELAPSED, seen.elapsedMs)
            .putLong(KEY_SEEN_UPTIME, seen.uptimeMs)
            .apply()
    }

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

    private companion object {
        const val KEY_RESULTS = "results"
        const val KEY_TIMELINE = "timeline"
        const val KEY_SEEN_WALL = "seen_wall"
        const val KEY_SEEN_ELAPSED = "seen_elapsed"
        const val KEY_SEEN_UPTIME = "seen_uptime"
        const val SEPARATOR = '|'
        const val MAX_RESULTS = 40
        const val MAX_TIMELINE = 300
    }
}
