package com.bydmate.app.diagnostics

import android.util.Log
import com.bydmate.app.data.vehicle.AudioDumpPart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Records one monitor event: area, event name, fields. */
internal typealias AudioMonitorEmit = (String, String, List<Pair<String, Any?>>) -> Unit

/** Everything the audio monitor takes from outside, so tests can replace it. */
internal data class AudioMonitorEnvironment(
    val directory: File,
    val downloadsDir: () -> File,
    val system: AudioMonitorSystem,
    val readDump: suspend (AudioDumpPart) -> String?,
    val header: () -> List<String>,
    val clock: () -> Long,
    val elapsedClock: () -> Long,
    val dispatcher: CoroutineDispatcher,
    val limits: AudioMonitorLimits = AudioMonitorLimits(),
    /** Names that must not reach a file, read at the time of each dump; may throw. */
    val privateNames: () -> Collection<String> = { emptyList() },
    /** The audio log lines from a wall-clock moment on, everything the daemon keeps when null. */
    val readLogLines: suspend (Long?) -> String? = { readDump(AudioDumpPart.LOG_LINES) },
)

/**
 * The lines waiting to be written to one of the store's two timelines. Each timeline has its own
 * queue, so a burst of speaker evidence cannot crowd out the events of the other areas.
 */
private class AudioMonitorQueue(val isSpeakerEvidence: Boolean) {
    /** A line to write, or with [written] a request to confirm that all before it is on disk. */
    class Entry(val line: String?, val written: CompletableDeferred<Unit>? = null)

    val entries = Channel<Entry>(QUEUED_LINES)
    val dropped = AtomicInteger()

    private companion object {
        const val QUEUED_LINES = 4_096
    }
}

/**
 * One run of the monitor, from switching on (or resuming) to switching off: the writers of the
 * timelines, the sampler and the dump reader, on a scope of its own so nothing else in the app
 * waits for them. [onStored] is called after new lines reached the disk.
 */
internal class AudioMonitorSession(
    private val environment: AudioMonitorEnvironment,
    private val store: AudioMonitorStore,
    private val onStored: () -> Unit,
) : AudioMonitorSink {

    private val scope = CoroutineScope(
        SupervisorJob() + environment.dispatcher +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "monitor job failed: ${e.javaClass.simpleName}") },
    )
    private val timeline = AudioMonitorQueue(isSpeakerEvidence = false)
    private val speaker = AudioMonitorQueue(isSpeakerEvidence = true)
    private val unsynced = Channel<Unit>(Channel.CONFLATED)
    private val dumps = AudioMonitorDumps(environment, store, ::record)
    private val volumes = AudioMonitorVolumeWatch(environment.elapsedClock, ::record, dumps::request)
    // The last fields of the events that describe a lasting state: repeated in the state line, so
    // the state outlives the rotation of the segment that first recorded it.
    private val lasting = ConcurrentHashMap<String, List<Pair<String, Any?>>>()
    private val sampler = AudioMonitorSampler(environment.system, ::record, dumps, volumes, ::lastingFields)
    private var producers: List<Job> = emptyList()
    private var writer: Job? = null

    fun start() {
        writer = scope.launch { write() }
        producers = listOf(
            scope.launch { sampler.run() },
            scope.launch { dumps.run() },
            scope.launch { dumps.readLogLinesPeriodically() },
        )
    }

    /** Stops sampling and dumping; the returned job ends once the queued lines are written. */
    fun stop(): Job? {
        producers.forEach { it.cancel() }
        timeline.entries.close()
        speaker.entries.close()
        writer?.invokeOnCompletion { scope.coroutineContext[Job]?.cancel() }
        return writer
    }

    override fun record(area: String, what: String, fields: List<Pair<String, Any?>>) {
        val line = AudioMonitorFormat.line(environment.clock(), environment.elapsedClock(), area, what, fields)
        val queue = if (area == "speaker" && what in SPEAKER_EVIDENCE) speaker else timeline
        if (queue.entries.trySend(AudioMonitorQueue.Entry(line)).isFailure) queue.dropped.incrementAndGet()
        volumes.noteEvent(area, what, fields)
        if (area == "call" && what in LASTING_CALL_EVENTS) lasting["$area.$what"] = fields
    }

    override fun requestSystemDump(reason: String) = dumps.request(reason)

    /**
     * Takes the export's dumps and waits until everything recorded so far is on disk. Gives up
     * on either after a fixed time, so an export cannot hang on a stuck daemon or disk.
     */
    suspend fun prepareExport() {
        // A job of its own: a daemon call that does not react to cancellation is left behind.
        val dumping = scope.launch { dumps.takeNow("export") }
        withTimeoutOrNull(EXPORT_DUMPS_MS) { dumping.join() }
        dumping.cancel()
        for (queue in listOf(timeline, speaker)) {
            val written = CompletableDeferred<Unit>()
            if (queue.entries.trySend(AudioMonitorQueue.Entry(null, written)).isSuccess) {
                withTimeoutOrNull(EXPORT_FLUSH_MS) { written.await() }
            }
        }
    }

    private fun lastingFields(): List<Pair<String, Any?>> = lasting.toSortedMap().flatMap { (event, fields) ->
        fields.map { "$event.${it.first}" to it.second }
    }

    private suspend fun write() {
        val syncer = scope.launch {
            for (ignored in unsynced) {
                delay(SYNC_AFTER_MS)
                sync()
            }
        }
        coroutineScope {
            launch { drain(speaker) }
            drain(timeline)
        }
        syncer.cancel()
        sync()
        store.close()
    }

    private suspend fun drain(queue: AudioMonitorQueue) {
        for (entry in queue.entries) {
            val lost = queue.dropped.getAndSet(0)
            if (lost > 0) {
                record("monitor", "dropped", listOf("lines" to lost, "speaker" to queue.isSpeakerEvidence))
            }
            entry.line?.let { store.append(it, queue.isSpeakerEvidence) }
            if (entry.written == null) {
                unsynced.trySend(Unit)
            } else {
                sync()
                entry.written.complete(Unit)
            }
        }
    }

    private fun sync() {
        store.sync()
        onStored()
    }

    private companion object {
        const val TAG = "AudioMonitor"
        // Lines are with the kernel at once; this bounds how long they are not yet on the disk.
        const val SYNC_AFTER_MS = 800L
        const val EXPORT_DUMPS_MS = 20_000L
        const val EXPORT_FLUSH_MS = 2_000L
        val LASTING_CALL_EVENTS = setOf("sources", "car-phase")
        // The `speaker` lines that come many times a second while somebody speaks.
        val SPEAKER_EVIDENCE = setOf("frame", "focus")
    }
}
