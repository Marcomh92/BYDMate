package com.bydmate.app.ui.debug

import android.content.Context
import android.os.Build
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Builds the single content-free export of the head-unit spike (W-25) and writes it to one file.
 *
 * The file holds the device model and Android version, the head-unit clock and zone, every
 * recorded result (check, condition, verdict, value), the cross-start timeline and the wake
 * watch's events and last observation. Phone content is never written: results are counts,
 * flags, timings, modes and state names, and recognized speech is recorded only as an utterance
 * count and character lengths; no contact, number, message, call or spoken text exists in the
 * store.
 */
internal object HeadUnitSpikeExport {

    /** Full export text for the clipboard and for the file. */
    fun buildText(store: HeadUnitSpikeStore, clock: SpikeClockState): String = buildString {
        appendLine("Head-unit spike export (P8-S2 / W-25)")
        appendLine("generated=${formatDateTime(clock.nowMs)} tz=${clock.timeZoneId} (${formatOffset(clock.offsetMs)})")
        appendLine(
            "device=${Build.MANUFACTURER.oneLine()} ${Build.MODEL.oneLine()} " +
                "android=${Build.VERSION.RELEASE.oneLine()} sdk=${Build.VERSION.SDK_INT}",
        )
        appendLine("clock=${clock.describe()}")
        appendLine()
        appendLine("== results (${store.results().size}) ==")
        for (result in store.results()) {
            appendLine(
                "[${result.id}] ${formatDateTime(result.wallMs)} ${result.verdict?.label ?: "-"} | " +
                    "${result.item} | ${result.value}",
            )
        }
        appendLine()
        val timeline = store.timeline()
        appendLine("== timeline (${timeline.size}) ==")
        for (event in timeline) {
            appendLine(
                "${formatDateTime(event.wallMs)} +${event.elapsedMs}ms ${event.source}: ${event.detail}",
            )
        }
        appendLine()
        val watchEvents = store.watchEvents()
        appendLine("== wake watch events (${watchEvents.size}) ==")
        for (event in watchEvents) {
            appendLine(
                "${formatDateTime(event.wallMs)} +${event.elapsedMs}ms ${event.source}: ${event.detail}",
            )
        }
        appendLine()
        appendLine("== last wake observation ==")
        val wake = store.lastWake()
        if (wake == null) {
            appendLine("none recorded")
        } else {
            appendLine("verdict=${wake.verdict.label} detected=${formatDateTime(wake.wallMs)}")
            appendLine(wake.text)
        }
        appendLine()
        append("end of export")
    }

    /** Writes [text] to `spike/head-unit-spike-yyyyMMdd-HHmmss.txt` under the app's external files dir. */
    fun write(context: Context, text: String): File {
        val root = context.getExternalFilesDir(null) ?: context.filesDir
        val directory = File(root, DIRECTORY_NAME)
        if (!directory.exists()) directory.mkdirs()
        val stamp = FILE_STAMP.format(Instant.now().atZone(ZoneId.systemDefault()))
        val file = File(directory, "head-unit-spike-$stamp.txt")
        file.writeText(text, Charsets.UTF_8)
        return file
    }

    private const val DIRECTORY_NAME = "spike"
    private val FILE_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
}
