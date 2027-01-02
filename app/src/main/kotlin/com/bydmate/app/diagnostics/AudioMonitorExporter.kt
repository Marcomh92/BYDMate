package com.bydmate.app.diagnostics

import com.bydmate.app.diagnostics.AudioMonitorRecorder.Export
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Writes what the audio monitor stored to `bydmate_audio_monitor_<yyyyMMdd_HHmmss>.zip` in
 * Downloads, through a temporary file and never over an existing one.
 */
internal class AudioMonitorExporter(
    private val environment: AudioMonitorEnvironment,
    private val store: AudioMonitorStore,
) {
    /** Blocking file IO; never throws. */
    @Synchronized
    fun export(): Export = runCatching {
        if (store.storedBytes() == 0L) return@runCatching Export.Empty
        val directory = environment.downloadsDir()
        if (!directory.isDirectory && !directory.mkdirs()) {
            return@runCatching Export.Failed("downloads directory unavailable")
        }
        val target = freeName(directory)
        write(target)
        Export.Saved(target.absolutePath, target.length())
    }.getOrElse { Export.Failed("${it.javaClass.simpleName}: ${it.message.orEmpty()}") }

    private fun write(target: File) {
        val temporary = File(target.parentFile, "${target.name}.tmp")
        try {
            ZipOutputStream(temporary.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("header.txt"))
                val header = environment.header() +
                    "exported at: ${AudioMonitorFormat.time(environment.clock())}"
                zip.write(header.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                store.zipInto(zip)
            }
            if (!temporary.renameTo(target)) throw IOException("rename failed")
        } finally {
            // Gone after a successful rename; a half written zip otherwise.
            temporary.delete()
        }
    }

    private fun freeName(directory: File): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(environment.clock()))
        for (attempt in 1..MAX_NAME_ATTEMPTS) {
            val suffix = if (attempt == 1) "" else "_$attempt"
            val candidate = File(directory, "bydmate_audio_monitor_$stamp$suffix.zip")
            if (!candidate.exists()) return candidate
        }
        throw IOException("no free export file name")
    }

    private companion object {
        const val MAX_NAME_ATTEMPTS = 1_000
    }
}
