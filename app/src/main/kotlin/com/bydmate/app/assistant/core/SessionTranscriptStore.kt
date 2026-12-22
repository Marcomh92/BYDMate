package com.bydmate.app.assistant.core

import android.content.Context
import android.os.Environment
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of [SessionTranscriptStore.export]: the written file or a failure reason safe to show. */
sealed interface SessionTranscriptExport {
    /** The export file written to Downloads; [bytes] is its UTF-8 size. */
    data class Exported(val path: String, val bytes: Int) : SessionTranscriptExport

    /** The export failed; [reason] names the cause and never carries secrets. */
    data class Failed(val reason: String) : SessionTranscriptExport
}

/**
 * App-scoped local store of the last [MAX] session transcript chains, newest first.
 *
 * The chains live in one JSON ring file under `filesDir` ([FILE_NAME], at most [MAX_FILE_BYTES]):
 * a larger or unreadable file starts empty, an unknown schema version starts empty, and a chain
 * that cannot be decoded is skipped, so a corrupt file never crashes the app. Each chain is kept
 * within [SessionTranscriptLimits.MAX_CHAIN_BYTES], and ten such chains fit the file cap
 * (10 * 192 KB < 2 MB), so the in-memory ring and the file ring hold the same chains; the write
 * still drops chains when the serialized store would exceed [MAX_FILE_BYTES].
 *
 * Eviction (item 1, D1): when the ring is full, the oldest finalized chain is dropped first, so
 * the non-finalized chain still being recorded (the live conversation) survives bursts of
 * detached automation chains; when every chain is finalized the oldest chain is dropped, which
 * is the plain newest-ten policy. The file write applies the same order.
 *
 * File work runs on one daemon background thread ([SessionTranscriptFiles]): the file is read
 * once (queued on creation) and rewritten after changes, with queued writes coalescing into one
 * write of the latest list; each rewrite goes to a `.tmp` file and renames over the store
 * atomically (copying over when a rename is not supported).
 *
 * [chains] exposes immutable snapshots; [current] mirrors the latest snapshot synchronously.
 * [upsert] bounds a chain per [SessionTranscriptCodec.bounded]; [publish] is the fast path for
 * events recorded between turns (reply lines, Stage events, LLM rounds) whose fields and lists
 * the recorder already capped: it skips the bounding copy unless the cheap size estimate in
 * [SessionTranscriptCodec.fitsChainBytes] crosses the chain cap or [SessionTranscriptCodec.fitsPublish]
 * rejects the chain/session ids, so a per-line update never serializes the whole chain on the
 * calling thread. [export] writes one chain as a JSON object to
 * the public Downloads directory via the legacy external storage API (targetSdk 29 with
 * `WRITE_EXTERNAL_STORAGE`), with a unique `bydmate_session_<yyyyMMdd_HHmmss>.json` name,
 * tmp+rename, and never throws.
 */
@Singleton
class SessionTranscriptStore internal constructor(
    file: File?,
    executor: Executor? = null,
    downloadsDir: () -> File = { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.filesDir, FILE_NAME))

    private val lock = Any()
    private var discardFile = false
    private val _chains = MutableStateFlow<List<SessionTranscript>>(emptyList())
    private val files = SessionTranscriptFiles(
        file = file,
        executor = executor,
        downloadsDir = downloadsDir,
        onLoaded = ::mergeLoaded,
    )

    /** Immutable snapshots of the stored chains, newest first. */
    val chains: StateFlow<List<SessionTranscript>> = _chains.asStateFlow()

    // First use is creation (the singleton is built when first injected): the read is only
    // queued here, the caller never waits for the disk.
    init {
        files.loadAsync()
    }

    /** The last emitted snapshot, newest chain first. */
    fun current(): List<SessionTranscript> = _chains.value

    /** The most recent chain, or null before any turn was recorded. */
    fun latestChain(): SessionTranscript? = _chains.value.firstOrNull()

    /** The stored chain with [chainId], or null when absent. */
    fun getChain(chainId: String): SessionTranscript? =
        if (chainId.isEmpty()) null else _chains.value.firstOrNull { it.chainId == chainId }

    /** The chain that lists [sessionId] in its session ids, or null when none does. */
    fun chainBySession(sessionId: String): SessionTranscript? =
        if (sessionId.isEmpty()) null else _chains.value.firstOrNull { sessionId in it.sessionIds }

    /**
     * Stores [transcript] as the newest chain: bounds it per [SessionTranscriptCodec.bounded],
     * replaces an existing chain with the same `chainId` and keeps at most [MAX] chains, evicting
     * the oldest finalized chain first (see [trimChains]). The file write is scheduled on the
     * background thread and coalesced.
     */
    fun upsert(transcript: SessionTranscript) = publish(SessionTranscriptCodec.bounded(transcript))

    /**
     * Stores [transcript] as the newest chain and schedules the coalesced file write, skipping
     * the bounding copy when [SessionTranscriptCodec.fitsPublish] proves the chain is within the
     * byte cap and its chain/session ids respect [SessionTranscriptLimits.MAX_ID_CHARS]; every
     * other field and list is the caller's responsibility to cap. Over [MAX] chains the oldest
     * finalized chain is evicted first, so a non-finalized chain stays inside the ring.
     */
    internal fun publish(transcript: SessionTranscript) {
        val safe = if (SessionTranscriptCodec.fitsPublish(transcript)) {
            transcript
        } else {
            SessionTranscriptCodec.bounded(transcript)
        }
        synchronized(lock) {
            val others = _chains.value.filterNot { it.chainId == safe.chainId }
            _chains.value = trimChains(listOf(safe) + others, MAX)
        }
        files.scheduleWrite { _chains.value }
    }

    /** Removes the chain with [chainId]; a no-op when absent. */
    fun remove(chainId: String) {
        synchronized(lock) {
            val snapshot = _chains.value
            if (snapshot.none { it.chainId == chainId }) return
            _chains.value = snapshot.filterNot { it.chainId == chainId }
        }
        files.scheduleWrite { _chains.value }
    }

    /** Clears every stored chain, including the file content. */
    fun clear() {
        synchronized(lock) {
            discardFile = true
            _chains.value = emptyList()
        }
        files.scheduleWrite { _chains.value }
    }

    /**
     * Writes the chain [chainId] (or the latest chain when null) as JSON to the public Downloads
     * directory: `bydmate_session_<yyyyMMdd_HHmmss>.json`, suffixed `_2`, `_3`, ... when the name
     * is taken, written to a `.tmp` sibling and renamed over. Blocking file IO: call off the main
     * thread. Never throws; failures come back as [SessionTranscriptExport.Failed].
     */
    fun export(chainId: String? = null): SessionTranscriptExport {
        val chain = (if (chainId == null) latestChain() else getChain(chainId))
            ?: return SessionTranscriptExport.Failed("no transcript chain to export")
        return files.export(chain, wallClock())
    }

    /** Merges the chains read from disk with the chains recorded before the read finished. */
    private fun mergeLoaded(stored: List<SessionTranscript>) {
        if (stored.isEmpty()) return
        synchronized(lock) {
            if (discardFile) return
            val current = _chains.value
            val currentIds = current.mapTo(HashSet()) { it.chainId }
            _chains.value = trimChains(current + stored.filterNot { it.chainId in currentIds }, MAX)
        }
    }

    companion object {
        /** Chains kept in the ring; the oldest finalized chain is dropped first, then the oldest chain. */
        const val MAX = 10

        /** Store file name under `filesDir`. */
        const val FILE_NAME = "session_transcripts.json"

        /** Larger files are not this store's: skipped, not parsed. */
        const val MAX_FILE_BYTES = 2L * 1024 * 1024
    }
}

/**
 * Drops the oldest finalized chain of [chains] (newest first), or the oldest chain when no
 * chain is finalized: the non-finalized chain is the conversation still being recorded, so it
 * stays in the ring while older finished chains make room for new ones.
 */
private fun dropOldestChain(chains: List<SessionTranscript>): List<SessionTranscript> {
    if (chains.isEmpty()) return chains
    val index = chains.indexOfLast { it.finalized }.takeIf { it >= 0 } ?: chains.lastIndex
    return chains.filterIndexed { position, _ -> position != index }
}

/** Trims [chains] (newest first) to [max] entries, evicting per [dropOldestChain]. */
private fun trimChains(chains: List<SessionTranscript>, max: Int): List<SessionTranscript> {
    var kept = chains
    while (kept.size > max) kept = dropOldestChain(kept)
    return kept
}

/**
 * File side of [SessionTranscriptStore]: one daemon IO thread, the one-shot load queued on
 * creation, coalesced writes of the current snapshot and the Downloads export.
 *
 * [onLoaded] receives the chains read from disk on the IO thread. [scheduleWrite] takes a
 * snapshot provider so the queued write serializes the list that is current when it runs. The
 * export is serialized by [exportLock] so two concurrent exports never pick the same file name
 * or share a `.tmp` file.
 */
internal class SessionTranscriptFiles(
    private val file: File?,
    private val executor: Executor?,
    private val downloadsDir: () -> File,
    private val onLoaded: (List<SessionTranscript>) -> Unit,
) {
    private val io: Executor by lazy {
        executor ?: Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "session-transcript").apply { isDaemon = true }
        }
    }
    private val loadRequested = AtomicBoolean(false)
    private val writeQueued = AtomicBoolean(false)
    private val exportLock = Any()

    /** Queues the one read of the store file ahead of every write. */
    fun loadAsync() {
        val storeFile = file ?: return
        if (!loadRequested.compareAndSet(false, true)) return
        runCatching {
            io.execute { onLoaded(load(storeFile)) }
        }.onFailure {
            loadRequested.set(false)
            Log.w(TAG, "session transcript read not scheduled: ${it.javaClass.simpleName}")
        }
    }

    /** One pending write at a time; it saves whatever list [snapshot] returns when it runs. */
    fun scheduleWrite(snapshot: () -> List<SessionTranscript>) {
        val storeFile = file ?: return
        if (!writeQueued.compareAndSet(false, true)) return
        runCatching {
            io.execute {
                writeQueued.set(false)
                persist(storeFile, snapshot())
            }
        }.onFailure {
            writeQueued.set(false)
            Log.w(TAG, "session transcript write not scheduled: ${it.javaClass.simpleName}")
        }
    }

    /**
     * Writes [chain] as JSON to the public Downloads directory and returns the result; never
     * throws. Blocking file IO.
     */
    fun export(chain: SessionTranscript, nowMs: Long): SessionTranscriptExport = runCatching {
        val dir = downloadsDir()
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            return@runCatching SessionTranscriptExport.Failed("downloads directory unavailable")
        }
        synchronized(exportLock) { exportLocked(dir, chain, nowMs) }
    }.getOrElse { error ->
        SessionTranscriptExport.Failed("${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim())
    }

    private fun exportLocked(dir: File, chain: SessionTranscript, nowMs: Long): SessionTranscriptExport {
        val json = SessionTranscriptCodec.encode(chain)
        val target = uniqueExportFile(dir, nowMs)
        writeAtomically(target, json)
        return SessionTranscriptExport.Exported(target.absolutePath, json.toByteArray(Charsets.UTF_8).size)
    }

    private fun load(storeFile: File): List<SessionTranscript> = runCatching {
        if (!storeFile.isFile) return@runCatching emptyList()
        val size = storeFile.length()
        if (size > MAX_FILE_BYTES) {
            Log.w(TAG, "session transcript store is $size bytes, over $MAX_FILE_BYTES: starting empty")
            return@runCatching emptyList()
        }
        SessionTranscriptCodec.decodeStore(storeFile.readText()).take(MAX)
    }.onFailure { Log.w(TAG, "session transcript store unreadable, starting empty: ${it.javaClass.simpleName}") }
        .getOrDefault(emptyList())

    /**
     * Bounds the actual serialized size to [MAX_FILE_BYTES], dropping the oldest finalized chain
     * first (the oldest chain when none is finalized, see [dropOldestChain]) and re-serializing
     * until it fits, so a file this store wrote is never one the loader rejects.
     */
    private fun persist(storeFile: File, list: List<SessionTranscript>) {
        runCatching {
            var kept = list
            var json = SessionTranscriptCodec.encodeStore(kept)
            while (kept.isNotEmpty() && json.toByteArray(Charsets.UTF_8).size.toLong() > MAX_FILE_BYTES) {
                kept = dropOldestChain(kept)
                json = SessionTranscriptCodec.encodeStore(kept)
            }
            writeAtomically(storeFile, json)
        }.onFailure { Log.w(TAG, "session transcript store not saved: ${it.javaClass.simpleName}") }
    }

    private fun uniqueExportFile(dir: File, nowMs: Long): File {
        val stamp = SimpleDateFormat(EXPORT_STAMP_PATTERN, Locale.US).format(Date(nowMs))
        for (suffix in 1..MAX_EXPORT_ATTEMPTS) {
            val name = EXPORT_PREFIX + stamp + (if (suffix == 1) "" else "_$suffix") + EXPORT_SUFFIX
            val candidate = File(dir, name)
            if (!candidate.exists()) return candidate
        }
        throw IOException("no free export filename")
    }

    private fun writeAtomically(target: File, json: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        try {
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (error: IOException) {
            tmp.delete()
            throw error
        }
    }

    private companion object {
        const val TAG = "SessionTranscript"
        const val MAX = SessionTranscriptStore.MAX
        const val MAX_FILE_BYTES = SessionTranscriptStore.MAX_FILE_BYTES
        const val EXPORT_PREFIX = "bydmate_session_"
        const val EXPORT_SUFFIX = ".json"
        const val EXPORT_STAMP_PATTERN = "yyyyMMdd_HHmmss"
        const val MAX_EXPORT_ATTEMPTS = 1000
    }
}
