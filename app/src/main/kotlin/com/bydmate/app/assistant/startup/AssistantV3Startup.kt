package com.bydmate.app.assistant.startup

import android.content.Context
import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.util.CrashLog
import com.bydmate.app.voice.VoiceJournal
import com.bydmate.app.voice.VoiceJournalEntry

/**
 * Resolves and starts the assistant v3 self-starting singletons after the app's crash handler
 * is installed.
 *
 * The Hilt wiring takes every service as a lazy provider, so constructing this holder touches
 * none of them. [start] resolves each service in its own guarded step: a provider or `start()`
 * that throws is recorded in [CrashLog] and the [VoiceJournal], and the remaining services still
 * start. One failing v3 service therefore never crashes app start.
 *
 * [services] is the ordered list of named start steps. Production wires the Hilt providers in
 * `AssistantV3StartupModule`; a test can hand in its own steps, for example a throwing provider
 * for one service.
 */
class AssistantV3Startup(
    private val context: Context,
    private val voiceJournal: () -> VoiceJournal,
    private val services: List<Service>,
) {
    /** One self-starting service: [name] identifies it in the logs and [start] resolves and starts it. */
    class Service(val name: String, val start: () -> Unit)

    /** Resolves and starts every service once, each in its own guard. */
    fun start() {
        services.forEach { service ->
            runCatching { service.start() }.onFailure { error -> reportFailure(service.name, error) }
        }
    }

    private fun reportFailure(name: String, error: Throwable) {
        Log.w(TAG, "$name start failed: ${error.javaClass.simpleName}", error)
        runCatching { CrashLog.record(context, error) }
            .onFailure { Log.w(TAG, "$name crash-log write failed: ${it.javaClass.simpleName}") }
        Trace.event(TraceArea.APP, "v3-start-failed", "service" to name, "error" to error.javaClass.simpleName)
        runCatching {
            val reason = error.message?.let { "${error.javaClass.simpleName}: $it" } ?: error.javaClass.simpleName
            voiceJournal().add(
                VoiceJournalEntry(
                    transcript = "",
                    route = VoiceJournalEntry.Route.REFUSED,
                    detail = "$DETAIL_PREFIX$name",
                    outcome = VoiceJournalEntry.Outcome.ERROR,
                    reason = reason,
                    command = "$COMMAND_PREFIX$name",
                ),
            )
        }.onFailure { Log.w(TAG, "$name voice-journal write failed: ${it.javaClass.simpleName}") }
    }

    private companion object {
        const val TAG = "AssistantV3Startup"
        const val COMMAND_PREFIX = "assistant_v3_start:"
        const val DETAIL_PREFIX = "assistant v3 start failed: "
    }
}
