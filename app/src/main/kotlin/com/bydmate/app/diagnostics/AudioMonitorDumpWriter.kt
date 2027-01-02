package com.bydmate.app.diagnostics

import com.bydmate.app.data.vehicle.AudioDumpPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** How the audio monitor reads one thing from the helper daemon, makes it safe and saves it. */
internal class AudioMonitorDumpWriter(
    private val environment: AudioMonitorEnvironment,
    private val store: AudioMonitorStore,
    private val emit: AudioMonitorEmit,
) {
    /** One part of the system dumps, or null when the daemon gave none in time. */
    suspend fun read(part: AudioDumpPart): String? = bounded { environment.readDump(part) }

    /** The audio log lines from [sinceMs] on (wall clock), all the daemon keeps when null. */
    suspend fun readLogLines(sinceMs: Long?): String? = bounded { environment.readLogLines(sinceMs) }

    /** [text] without paired device names, hardware addresses and phone numbers. */
    fun clean(text: String): String {
        // Fails soft: without Bluetooth or its permission the daemon's own masking is what is left.
        val names = runCatching { environment.privateNames() }.getOrDefault(emptyList())
        // Names first: the number masking would cut a name that contains digits.
        return AudioMonitorFormat.maskDump(AudioMonitorFormat.hideNames(text, names))
    }

    /** Records that [part] could not be read for [reason]. */
    fun unavailable(part: AudioDumpPart, reason: String) {
        emit(AREA, "unavailable", listOf("part" to part, "reason" to reason))
    }

    /** Saves the already [clean]ed [text] into [pool]; an empty text writes nothing. */
    fun save(pool: AudioDumpPool, part: AudioDumpPart, reason: String, text: String) {
        if (text.isEmpty()) return
        val label = part.name.lowercase()
        val header = "# part=$label reason=${AudioMonitorFormat.maskDump(reason)} " +
            "at=${AudioMonitorFormat.time(environment.clock())}\n"
        val file = store.writeDump(label, header + text, pool)
        val fields = listOf("part" to part, "reason" to reason)
        if (file == null) {
            emit(AREA, "not-saved", fields)
        } else {
            emit(AREA, "saved", fields + ("file" to file) + ("chars" to text.length))
        }
    }

    private suspend fun bounded(read: suspend () -> String?): String? =
        runCatching { withTimeoutOrNull(READ_TIMEOUT_MS) { read() } }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()

    private companion object {
        const val AREA = "dump"
        const val READ_TIMEOUT_MS = 10_000L
    }
}
