package com.bydmate.app.diagnostics

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import android.os.SystemClock
import com.bydmate.app.BuildConfig
import com.bydmate.app.data.vehicle.AudioDumpPart
import com.bydmate.app.data.vehicle.HelperClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the audio and voice monitor: the persisted on/off switch, the running recording and its
 * export. Off by default. While on it records what the car's audio system and the assistant do
 * into `filesDir/audio_monitor/`, resumes after a restart of the app or the head unit, and keeps
 * what was collected when switched off.
 *
 * The switch lives in its own preferences file, which no backup carries.
 */
@Singleton
class AudioMonitorRecorder internal constructor(
    private val preferences: SharedPreferences,
    private val environment: AudioMonitorEnvironment,
) {
    @Inject
    constructor(@ApplicationContext context: Context, helper: HelperClient) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        AudioMonitorEnvironment(
            directory = File(context.filesDir, DIRECTORY),
            downloadsDir = { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) },
            system = AndroidAudioMonitorSystem(context),
            readDump = { helper.readAudioSystemDump(it) },
            header = { audioMonitorHeader(context) },
            clock = System::currentTimeMillis,
            elapsedClock = SystemClock::elapsedRealtime,
            dispatcher = Dispatchers.IO,
            privateNames = { bluetoothNames(context) },
            readLogLines = { helper.readAudioSystemDump(AudioDumpPart.LOG_LINES, it) },
        ),
    )

    /** The switch and the bytes the monitor holds on disk. */
    data class State(val isOn: Boolean, val storedBytes: Long)

    /** Outcome of [export]. */
    sealed interface Export {
        data class Saved(val path: String, val bytes: Long) : Export
        object Empty : Export
        data class Failed(val reason: String) : Export
    }

    private val scope = CoroutineScope(SupervisorJob() + environment.dispatcher)
    private val store = AudioMonitorStore(environment.directory, environment.limits)
    private val exporter = AudioMonitorExporter(environment, store)

    private val _state = MutableStateFlow(State(isOn = isEnabledInPreferences(), storedBytes = 0L))
    val state: StateFlow<State> = _state.asStateFlow()

    // Guards [session] and [stoppedWriter].
    private val lock = Any()
    private var session: AudioMonitorSession? = null
    private var stoppedWriter: Job? = null

    init {
        refreshStoredBytes()
    }

    /** Switches the monitor on or off; persisted, so it survives process death and reboot. */
    fun setEnabled(isEnabled: Boolean) {
        synchronized(lock) {
            // Committed: the driver may restart the head unit seconds after switching on.
            preferences.edit().putBoolean(KEY_ENABLED, isEnabled).commit()
            _state.update { it.copy(isOn = isEnabled) }
            if (isEnabled) start("started") else stop()
        }
    }

    /** Continues the recording when the monitor was left on; a no-op while it already runs. */
    fun resumeIfEnabled() {
        synchronized(lock) {
            if (isEnabledInPreferences()) start("resumed")
        }
    }

    /**
     * Writes everything collected to a zip in Downloads, with a fresh set of system dumps first
     * while the monitor is on. Returns within a bounded time, [Export.Failed] for anything that
     * went wrong; only the caller's own cancellation is thrown.
     */
    suspend fun export(): Export = withContext(environment.dispatcher) {
        runCatching { writeExport() }.getOrElse {
            if (it is CancellationException && !isActive) throw it
            Export.Failed("${it.javaClass.simpleName}: ${it.message.orEmpty()}")
        }
    }

    private suspend fun writeExport(): Export {
        val (running, stopping) = synchronized(lock) { session to stoppedWriter }
        withTimeoutOrNull(STOPPING_WAIT_MS) { stopping?.join() }
        // The fresh dumps are an extra: what is stored goes out without them.
        runCatching { running?.prepareExport() }
            .onFailure { if (it is CancellationException) throw it }
        // On the recorder's scope: blocking file IO cannot be cancelled, only left behind.
        val writing = scope.async { exporter.export() }
        val result = withTimeoutOrNull(WRITE_WAIT_MS) { writing.await() }
        refreshStoredBytes()
        return result ?: Export.Failed("timed out")
    }

    private fun start(event: String) {
        if (session != null) return
        val started = AudioMonitorSession(environment, store, ::refreshStoredBytes)
        session = started
        started.start()
        started.record(
            "monitor",
            event,
            listOf("version" to BuildConfig.VERSION_NAME, "build" to BuildConfig.VERSION_CODE),
        )
        AudioMonitor.install(started)
        started.requestSystemDump("monitor_start")
    }

    private fun stop() {
        val running = session ?: return
        AudioMonitor.install(null)
        session = null
        running.record("monitor", "stopped", emptyList())
        stoppedWriter = running.stop()
    }

    private fun refreshStoredBytes() {
        scope.launch {
            val bytes = store.storedBytes()
            _state.update { it.copy(storedBytes = bytes) }
        }
    }

    private fun isEnabledInPreferences(): Boolean =
        runCatching { preferences.getBoolean(KEY_ENABLED, false) }.getOrDefault(false)

    private companion object {
        const val PREFS_NAME = "audio_monitor"
        const val KEY_ENABLED = "enabled"
        const val DIRECTORY = "audio_monitor"
        const val STOPPING_WAIT_MS = 2_000L
        // Zipping the full store takes seconds on the head unit.
        const val WRITE_WAIT_MS = 60_000L
    }
}
