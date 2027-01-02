package com.bydmate.app.helper

import android.os.Parcel
import java.util.concurrent.atomic.AtomicBoolean

// The app holds its shared helper lock meanwhile: well under 2 s.
private const val AUDIO_DIAG_SHELL_TIMEOUT_MS = 800L
private const val MCU_LINES_MAX_BYTES = 8 * 1024
private const val DUMPSYS_AUDIO_MAX_BYTES = 256 * 1024
private const val STREAM_SECTION_MAX_LINES = 200

// The app sends the monitor's dumps outside its shared lock, so no car command waits for them.
private const val AUDIO_DUMP_SHELL_TIMEOUT_MS = 1_500L

// A dump that finds another one running is refused at once: waiting would tie up binder threads
// that car commands need.
private val dumpInFlight = AtomicBoolean()

// Far above any real dump: everything is read first, so that the cut can pick what matters.
private const val AUDIO_DUMP_READ_MAX_CHARS = 2 * 1024 * 1024

// logcat prints oldest first, so a read that runs out of time loses the newest lines. A shorter
// window is then read as well; the two budgets together stay at the dump budget.
private const val LOG_LONG_WINDOW_LINES = 20_000
private const val LOG_LONG_TIMEOUT_MS = 1_000L
private const val LOG_SHORT_WINDOW_LINES = 4_000
private const val LOG_SHORT_TIMEOUT_MS = 500L
private const val LOG_READ_MAX_CHARS = 8 * 1024 * 1024

// Only the newest part of the log: the check asks right after the lines it wants were written.
private const val MCU_LINES_COMMAND = "logcat -d -v time -t 5000 2>/dev/null | grep setMCUVolume | tail -n 12"

/** TX_READ_AUDIO_DIAG body: one of the fixed, bounded, read-only commands, picked by part number. */
internal fun handleReadAudioDiagTransact(data: Parcel, reply: Parcel?): Boolean {
    val part = data.readInt()
    // Only the log lines part has it, and only when the app asks from a moment on.
    val sinceMs = if (data.dataAvail() >= Long.SIZE_BYTES) data.readLong() else null
    val text = runCatching { readAudioDiagText(part, sinceMs) }
    reply?.writeInt(if (text.isSuccess) 0 else -1)
    // The stream section has the second string to itself; every other part comes in the first.
    val isStreamsPart = part == HelperBinderProtocol.AUDIO_DIAG_STREAMS
    reply?.writeString(if (isStreamsPart) "" else text.getOrDefault(""))
    reply?.writeString(if (isStreamsPart) text.getOrDefault("") else "")
    return true
}

private fun readAudioDiagText(part: Int, sinceMs: Long?): String = when (part) {
    HelperBinderProtocol.AUDIO_DIAG_MCU_LINES -> shExecBounded(
        MCU_LINES_COMMAND,
        timeoutMs = AUDIO_DIAG_SHELL_TIMEOUT_MS,
        maxBytes = MCU_LINES_MAX_BYTES,
    )
    HelperBinderProtocol.AUDIO_DIAG_STREAMS -> streamSection(
        shExecBounded(
            "dumpsys audio",
            timeoutMs = AUDIO_DIAG_SHELL_TIMEOUT_MS,
            maxBytes = DUMPSYS_AUDIO_MAX_BYTES,
        ),
    )
    HelperBinderProtocol.AUDIO_DIAG_DUMP_AUDIO -> oneDumpAtATime { readAudioDump("audio") }
    HelperBinderProtocol.AUDIO_DIAG_DUMP_POLICY -> oneDumpAtATime { readAudioDump("media.audio_policy") }
    HelperBinderProtocol.AUDIO_DIAG_DUMP_FLINGER -> oneDumpAtATime { readAudioDump("media.audio_flinger") }
    HelperBinderProtocol.AUDIO_DIAG_LOG_LINES -> oneDumpAtATime { readAudioLog(sinceMs) }
    else -> error("unknown audio diag part $part")
}

private fun oneDumpAtATime(read: () -> String): String {
    check(dumpInFlight.compareAndSet(false, true)) { "an audio dump is already running" }
    try {
        return read()
    } finally {
        dumpInFlight.set(false)
    }
}

// `exec` in both commands below: the process killed on a timeout is then the reader itself, so
// nothing outlives the call.
private fun readAudioDump(service: String): String = cutDump(
    maskPrivateData(
        shExecBounded(
            "exec dumpsys $service",
            timeoutMs = AUDIO_DUMP_SHELL_TIMEOUT_MS,
            maxBytes = AUDIO_DUMP_READ_MAX_CHARS,
        ),
    ),
)

/** The audio log lines from [sinceMs] on, or of the recent window without it or when refused. */
private fun readAudioLog(sinceMs: Long?): String {
    // A logcat that refuses the time prints nothing to stdout.
    val since = sinceMs?.let { readLogcat(logcatSinceArgument(it), LOG_LONG_TIMEOUT_MS) }?.takeIf { it.isNotBlank() }
    val long = since ?: readLogcat("-t $LOG_LONG_WINDOW_LINES", LOG_LONG_TIMEOUT_MS)
    var log = filterAudioLogLines(long)
    if (TIMEOUT_LINE.containsMatchIn(long)) {
        val recent = readLogcat("-t $LOG_SHORT_WINDOW_LINES", LOG_SHORT_TIMEOUT_MS)
        // A complete short read replaces the cut-off long one: older lines are the ones to lose.
        log = if (TIMEOUT_LINE.containsMatchIn(recent)) {
            "$log\n${filterAudioLogLines(recent)}"
        } else {
            "[cut: older lines left out]\n${filterAudioLogLines(recent)}"
        }
    }
    return keepNewest(maskPrivateData(log))
}

/** Unfiltered logcat output of [window], a `-t` or `-T` argument built in this file. */
private fun readLogcat(window: String, timeoutMs: Long): String = shExecBounded(
    "exec logcat -d -v time $window 2>/dev/null",
    timeoutMs = timeoutMs,
    maxBytes = LOG_READ_MAX_CHARS,
)

/** `-T` with epoch seconds; the decimals keep logcat from reading the number as a line count. */
internal fun logcatSinceArgument(sinceMs: Long): String {
    val millis = sinceMs.coerceAtLeast(0)
    return "-T ${millis / 1000}.${(millis % 1000).toString().padStart(3, '0')}"
}

/**
 * The "Stream volumes" section of `dumpsys audio`, without the focus stack before it (which names
 * other apps). Empty when the dump has no such section.
 */
internal fun streamSection(dump: String): String = dump.lineSequence()
    .dropWhile { !it.startsWith("Stream volumes") }
    .takeWhile { !it.startsWith("Ringer mode") }
    .take(STREAM_SECTION_MAX_LINES)
    .joinToString("\n")
