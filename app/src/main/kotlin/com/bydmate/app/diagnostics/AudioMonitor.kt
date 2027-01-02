package com.bydmate.app.diagnostics

/** What [AudioMonitor] hands its calls to while the monitor is switched on. */
internal interface AudioMonitorSink {
    fun record(area: String, what: String, fields: List<Pair<String, Any?>>)

    fun requestSystemDump(reason: String)
}

/**
 * Process-wide entry point to the audio and voice monitor, so the audio and voice classes can
 * report what they did without injecting [AudioMonitorRecorder]. A no-op until the recorder
 * installs itself, which it only does while the driver has the monitor switched on.
 *
 * Privacy: callers pass codes, counts and measurements, never recognised or spoken text, contact
 * names, numbers, message content, locations, keys or audio. Numbers passed as numbers or number
 * arrays are written as they are; only strings are masked for phone numbers, so keep
 * measurements numeric.
 */
object AudioMonitor {

    @Volatile private var sink: AudioMonitorSink? = null

    /** True while events are being recorded; lets a caller skip costly evidence gathering. */
    val isOn: Boolean
        get() = sink != null

    internal fun install(sink: AudioMonitorSink?) {
        this.sink = sink
    }

    /** [fields] is only evaluated while the monitor is on. Never blocks, never throws. */
    fun event(area: String, what: String, fields: () -> List<Pair<String, Any?>> = { emptyList() }) {
        val current = sink ?: return
        runCatching { current.record(area, what, fields()) }
    }

    /** Asks for the system-side audio dumps around this moment; throttled. */
    fun requestSystemDump(reason: String) {
        val current = sink ?: return
        runCatching { current.requestSystemDump(reason) }
    }
}
