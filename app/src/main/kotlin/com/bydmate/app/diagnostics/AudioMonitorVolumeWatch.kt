package com.bydmate.app.diagnostics

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tells a change of the media, voice or navigation level that somebody else made from the app's
 * own writes, and asks for a system dump for it. The app's writes are known from its `media`
 * events `volume-write` and `mute-write`; a change is its own when such an event for the media
 * stream, to that level, lies shortly around it. Nothing writes the other two streams.
 */
internal class AudioMonitorVolumeWatch(
    private val elapsedClock: () -> Long,
    private val emit: AudioMonitorEmit,
    private val requestDump: (String) -> Unit,
) {
    /** A write of the app; [levels] is null when it can leave the stream at any level. */
    private class Write(val atMs: Long, val levels: Set<Int>?)

    // Guarded by itself: written from the audio threads.
    private val writes = ArrayDeque<Write>()

    // The last level and mute of each watched stream; the sampler's coroutine only.
    private val levels = HashMap<Int, Int>()
    private val mutes = HashMap<Int, Boolean>()

    /** Takes note of the app's own volume and mute commands among the recorded events. */
    fun noteEvent(area: String, what: String, fields: List<Pair<String, Any?>>) {
        if (area != "media") return
        val written = when (what) {
            "volume-write" -> fields.filter { it.first == "to" || it.first == "now" }
                .mapNotNull { it.second as? Int }.toSet()
            "mute-write" -> null
            else -> return
        }
        synchronized(writes) {
            writes.addLast(Write(elapsedClock(), written))
            while (writes.size > KEPT_WRITES) writes.removeFirst()
        }
    }

    /** Looks at one reading of the sampler; readings without levels or mutes are ignored. */
    fun observe(scope: CoroutineScope, name: String, fields: List<Pair<String, Any?>>) {
        if (name == STREAMS) {
            // "s3" to "12/30" or "0/30/muted"
            for ((key, text) in fields) {
                val stream = key.removePrefix("s").toIntOrNull() ?: continue
                val parts = text.toString().split('/')
                update(scope, stream, parts.first().toIntOrNull(), parts.last() == "muted")
            }
            return
        }
        if (!name.startsWith(VOLUME_PREFIX) && !name.startsWith(MUTE_PREFIX)) return
        val values = fields.toMap()
        val stream = values["stream"] as? Int ?: return
        update(scope, stream, values["value"] as? Int, values["muted"] as? Boolean)
    }

    private fun update(scope: CoroutineScope, stream: Int, level: Int?, isMuted: Boolean?) {
        if (stream !in WATCHED_STREAMS) return
        val previousLevel = level?.let { levels.put(stream, it) }
        val wasMuted = isMuted?.let { mutes.put(stream, it) }
        val isLevelChange = previousLevel != null && previousLevel != level
        val isMuteChange = wasMuted != null && wasMuted != isMuted
        if (!isLevelChange && !isMuteChange) return
        val seenAtMs = elapsedClock()
        scope.launch {
            // The broadcast of a write can arrive before the write's event is recorded.
            delay(SETTLE_MS)
            if (isOwn(stream, level.takeIf { isLevelChange }, seenAtMs)) return@launch
            emit("audio", "changed-by-other", listOf("stream" to stream, "level" to level, "muted" to isMuted))
            requestDump(AudioMonitorDumps.VOLUME_CHANGED)
        }
    }

    private fun isOwn(stream: Int, newLevel: Int?, seenAtMs: Long): Boolean {
        if (stream != STREAM_MUSIC) return false
        return synchronized(writes) {
            writes.any { write ->
                write.atMs >= seenAtMs - OWN_WINDOW_MS &&
                    (newLevel == null || write.levels?.contains(newLevel) != false)
            }
        }
    }

    companion object {
        /** Sampler reading of all stream levels. */
        const val STREAMS = "streams"

        /** Reading name prefixes of the volume and mute broadcasts, followed by `s<stream>`. */
        const val VOLUME_PREFIX = "volume."
        const val MUTE_PREFIX = "mute."

        private const val STREAM_MUSIC = 3
        // Media, and the BYD navigation and voice streams.
        private val WATCHED_STREAMS = setOf(STREAM_MUSIC, 14, 17)
        private const val SETTLE_MS = 1_000L
        // A change can be seen a full sample after its write.
        private const val OWN_WINDOW_MS = 2_000L
        private const val KEPT_WRITES = 64
    }
}
