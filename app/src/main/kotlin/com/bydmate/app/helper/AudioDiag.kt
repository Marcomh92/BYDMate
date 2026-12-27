package com.bydmate.app.helper

import android.os.Parcel

// The app holds its shared helper lock meanwhile: well under 2 s.
private const val AUDIO_DIAG_SHELL_TIMEOUT_MS = 800L
private const val MCU_LINES_MAX_BYTES = 8 * 1024
private const val DUMPSYS_AUDIO_MAX_BYTES = 256 * 1024
private const val STREAM_SECTION_MAX_LINES = 200

// Only the newest part of the log: the check asks right after the lines it wants were written.
private const val MCU_LINES_COMMAND = "logcat -d -v time -t 5000 2>/dev/null | grep setMCUVolume | tail -n 12"

/** TX_READ_AUDIO_DIAG body: one of two fixed, bounded, read-only commands. */
internal fun handleReadAudioDiagTransact(data: Parcel, reply: Parcel?): Boolean {
    val part = data.readInt()
    val text = runCatching {
        when (part) {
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
            else -> error("unknown audio diag part $part")
        }
    }
    reply?.writeInt(if (text.isSuccess) 0 else -1)
    val isMcuPart = part == HelperBinderProtocol.AUDIO_DIAG_MCU_LINES
    reply?.writeString(if (isMcuPart) text.getOrDefault("") else "")
    reply?.writeString(if (isMcuPart) "" else text.getOrDefault(""))
    return true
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
