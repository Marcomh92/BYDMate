package com.bydmate.app.diagnostics

import com.bydmate.app.data.vehicle.AudioDumpPart
import com.bydmate.app.split.fakeSplitSharedPrefs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.util.zip.GZIPInputStream

/** The car as a test sets it: audio mode, call phase, gear, stream levels and output settings. */
internal class FakeAudioMonitorSystem : AudioMonitorSystem {
    var mode = 0
    var phase = AndroidAudioMonitorSystem.PHASE_IDLE
    var gear = 1
    var outputRoute = "voice"

    /** Stream number to "level/max" or "level/max/muted". */
    val streams = sortedMapOf(3 to "12/30", 14 to "5/10")

    /** The platform callback of the running monitor, for broadcasts. */
    var announce: (String, List<Pair<String, Any?>>) -> Unit = { _, _ -> }

    override val sources = listOf(
        AudioMonitorSource("mode", isBrief = true) { listOf(AndroidAudioMonitorSystem.MODE to mode) },
        AudioMonitorSource("call", isBrief = true) { listOf(AndroidAudioMonitorSystem.PHASE to phase) },
        AudioMonitorSource("car") { listOf(AndroidAudioMonitorSystem.GEAR to gear) },
        AudioMonitorSource(AudioMonitorVolumeWatch.STREAMS) { streams.map { "s${it.key}" to it.value } },
        AudioMonitorSource("output") { listOf("route" to outputRoute) },
        AudioMonitorSource("voice_mode") { listOf("marker" to false) },
    )

    override fun observe(onChange: (String, List<Pair<String, Any?>>) -> Unit): AutoCloseable {
        announce = onChange
        return AutoCloseable {}
    }
}

/** Recorders over one directory and one preferences store, on the test's virtual time. */
internal class AudioMonitorRig(
    root: File,
    private val scheduler: TestCoroutineScheduler,
) {
    val directory = File(root, "audio_monitor")
    var downloads = File(root, "Download")
    val preferences = mutableMapOf<String, Any?>()
    val system = FakeAudioMonitorSystem()
    val reads = mutableListOf<AudioDumpPart>()
    var readDump: suspend (AudioDumpPart) -> String? = { "dump ${it.name}\n" }
    var readLogLines: suspend (Long?) -> String? = { readDump(AudioDumpPart.LOG_LINES) }

    /** The `sinceMs` of every log read, in order. */
    val logSinces = mutableListOf<Long?>()
    var header: () -> List<String> = { listOf("app: test") }
    var privateNames: () -> Collection<String> = { emptyList() }
    var wallClock: () -> Long = { BASE_WALL_MS + scheduler.currentTime }
    var limits = AudioMonitorLimits()
    private val recorders = mutableListOf<AudioMonitorRecorder>()

    fun recorder(dispatcher: CoroutineDispatcher = StandardTestDispatcher(scheduler)): AudioMonitorRecorder =
        AudioMonitorRecorder(
            fakeSplitSharedPrefs(preferences),
            AudioMonitorEnvironment(
                directory = directory,
                downloadsDir = { downloads },
                system = system,
                readDump = { part ->
                    reads += part
                    readDump(part)
                },
                header = { header() },
                clock = { wallClock() },
                elapsedClock = { scheduler.currentTime },
                dispatcher = dispatcher,
                limits = limits,
                privateNames = { privateNames() },
                readLogLines = { since ->
                    reads += AudioDumpPart.LOG_LINES
                    logSinces += since
                    readLogLines(since)
                },
            ),
        ).also { recorders += it }

    fun timeline(): String = segmentFiles().joinToString("") { it.readText() }

    fun segmentFiles(): List<File> = files("segments")

    fun dumpFiles(): List<File> = files("dumps")

    fun speakerFiles(): List<File> = files("speaker")

    /** The unpacked dumps of one part, oldest first. */
    fun dumps(part: AudioDumpPart): List<String> = dumpFiles()
        .filter { it.name.endsWith("_${part.name.lowercase()}.txt.gz") }
        .map { file -> GZIPInputStream(file.inputStream()).use { it.readBytes().toString(Charsets.UTF_8) } }

    /** Why each series was taken, read from the dump headers. */
    fun dumpReasons(): List<String> =
        dumps(AudioDumpPart.AUDIO).map { it.substringAfter("reason=").substringBefore(' ') }

    fun shutDown() = recorders.forEach { it.setEnabled(false) }

    private fun files(folder: String): List<File> =
        File(directory, folder).listFiles().orEmpty().sortedBy { it.name }

    companion object {
        const val BASE_WALL_MS = 1_800_000_000_000L
    }
}

/** Lets [ms] of virtual time pass, including what falls due at its very end. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.pass(ms: Long) {
    advanceTimeBy(ms)
    runCurrent()
}

/** A test with a rig; the monitor is switched off afterwards, so its loops and global sink end. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun monitorTest(root: File, body: suspend TestScope.(AudioMonitorRig) -> Unit) = runTest {
    val rig = AudioMonitorRig(root, testScheduler)
    try {
        body(rig)
    } finally {
        rig.shutDown()
        runCurrent()
    }
}
