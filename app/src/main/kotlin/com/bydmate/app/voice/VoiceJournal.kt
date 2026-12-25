package com.bydmate.app.voice

import android.content.Context
import android.util.Log
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.diagnostics.LinkLog
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** One completed voice session, recorded for the voice journal debug screen and the dump:
 *  what ASR heard, what it became and, if nothing, why. */
data class VoiceJournalEntry(
    val timestampMs: Long = System.currentTimeMillis(),
    val transcript: String,        // what ASR heard ("" if nothing)
    val route: Route,              // NLU / AUTOMATION / AGENT / REFUSED
    val detail: String,            // resolved command id or agent answer summary (NO Chinese: use displayable text)
    val outcome: Outcome,          // OK / BLOCKED / NOT_UNDERSTOOD / ERROR
    val reason: String? = null,    // block/error reason (Russian)
    // Agent turns only: which tools ran (in order, with their ok/error verdict) and the
    // spoken answer. Structured rather than baked into [detail] so the diagnostic dump can
    // print them apart — a "the agent said done but nothing happened" report is judged by
    // exactly this pair.
    val tools: List<VoiceJournalToolOutcome> = emptyList(),
    val answer: String? = null,
    val command: String? = null,   // readable command id(s) or the automation's name
    val refusal: String? = null,   // stable code, see VoiceRefusal
    val asrMs: Long? = null,       // decode latency of the utterance
    val dispatchMs: Long? = null,  // from the start of routing to this outcome
    // True until the assistant turn for this utterance is known to be free of phone content:
    // the text stays in memory; the file and the dump get the content-free part only. Never serialized.
    val held: Boolean = false,
) {
    enum class Route {
        NLU, AUTOMATION, AGENT, REFUSED;

        val code: String get() = name.lowercase()
    }
    enum class Outcome { OK, BLOCKED, NOT_UNDERSTOOD, ERROR }
}

/** This entry with its transcript, detail and answer replaced by [PhoneContentPolicy.OMITTED]. */
internal fun VoiceJournalEntry.redacted(): VoiceJournalEntry = copy(
    transcript = PhoneContentPolicy.OMITTED,
    detail = PhoneContentPolicy.OMITTED,
    answer = answer?.let { PhoneContentPolicy.OMITTED },
    held = false,
)

/** True for an entry of the phone link's own log. */
private fun isLinkEntry(entry: VoiceJournalEntry): Boolean =
    entry.command?.startsWith(VoiceJournal.LINK_COMMAND_PREFIX) == true

/** Ring buffer of the last MAX voice sessions, newest first; link events are kept beside them
 *  under their own cap (MAX_LINK), so they never push a session out. With a [file] it survives process
 *  restarts. File work never runs on the caller's thread: the file is read once (queued on
 *  creation) and rewritten after changes, both on one background thread ([executor], a
 *  dedicated single thread by default) where queued writes coalesce into one write of the
 *  latest list. Null [file] = memory only. */
@Singleton
class VoiceJournal(private val file: File? = null, executor: Executor? = null) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.filesDir, FILE_NAME))

    private val io: Executor by lazy {
        executor ?: Executors.newSingleThreadExecutor { r -> Thread(r, "voice-journal").apply { isDaemon = true } }
    }
    private val lock = Any()
    private val loadRequested = AtomicBoolean(false)
    private val writeQueued = AtomicBoolean(false)
    // Set by clear() before the file was read: the old sessions must not come back.
    private var discardFile = false
    private val _entries = MutableStateFlow<List<VoiceJournalEntry>>(emptyList())
    val entries: StateFlow<List<VoiceJournalEntry>> = _entries.asStateFlow()

    // First use is creation (the singleton is built when first injected): the read is only
    // queued here, the caller never waits for the disk.
    init {
        ensureLoaded()
        LinkLog.setVoiceSink(::addLinkEntry)
        PhoneContentPolicy.setTurnCommitListener { startedAtMs, phoneContent ->
            // Bounded at the turn start: an utterance that barged in has its own turn to judge it.
            if (phoneContent) {
                omitLinkContent(startedAtMs - HANDOFF_SLACK_MS, untilMs = startedAtMs)
            } else {
                release(startedAtMs)
            }
        }
    }

    /**
     * Records one notable link event (a failure or a link state change) as a content-free entry
     * (plan LNK-8): the operation, direction, timing and reason code, never phone content.
     */
    private fun addLinkEntry(event: LinkLog.Entry) {
        val detail = listOfNotNull(
            event.direction,
            event.latencyMs?.let { "ms=$it" },
            event.reason?.let { "reason=$it" },
        ).joinToString(" ")
        add(
            VoiceJournalEntry(
                timestampMs = event.atMs,
                transcript = "link ${event.op}",
                route = VoiceJournalEntry.Route.REFUSED,
                detail = detail,
                outcome = if (event.isProblem) VoiceJournalEntry.Outcome.ERROR else VoiceJournalEntry.Outcome.OK,
                reason = event.reason,
                command = "$LINK_COMMAND_PREFIX${event.op}",
                refusal = event.reason?.let { "link:$it" },
                dispatchMs = event.latencyMs,
            ),
        )
    }

    fun add(e: VoiceJournalEntry) {
        synchronized(lock) { _entries.value = capped(listOf(bounded(e)) + _entries.value) }
        scheduleWrite()
    }

    fun clear() {
        synchronized(lock) {
            discardFile = true
            _entries.value = emptyList()
        }
        scheduleWrite()
    }

    /**
     * Lets the newest [VoiceJournalEntry.held] assistant entry reach the file with its text. With
     * [turnStartMs] (wall-clock ms) only an entry stamped just before that turn start counts, so a
     * turn never releases a later utterance or an older, superseded one. A held entry that is
     * never released (turn superseded before it started, process death) stays redacted on disk.
     */
    fun release(turnStartMs: Long? = null) {
        synchronized(lock) {
            val window = turnStartMs?.let { it - HANDOFF_SLACK_MS..it }
            val index = _entries.value.indexOfFirst { entry ->
                entry.held && entry.route == VoiceJournalEntry.Route.AGENT &&
                    (window == null || entry.timestampMs in window)
            }
            if (index < 0) return
            _entries.value = _entries.value.toMutableList().also { it[index] = it[index].copy(held = false) }
        }
        scheduleWrite()
    }

    /**
     * Replaces the content of every journal entry stamped from [sinceMs] up to [untilMs]
     * (wall-clock ms) with the content-free [PhoneContentPolicy.OMITTED] marker (Section 4.10, item 18): called
     * after a turn that touched link content, whatever route recorded it. The transcript, detail
     * and answer are replaced; route, outcome, tools and timings stay. Link event entries are
     * content-free already and stay as they are. Returns true when an entry changed.
     */
    fun omitLinkContent(sinceMs: Long, untilMs: Long = Long.MAX_VALUE): Boolean {
        var changed = false
        synchronized(lock) {
            val updated = _entries.value.map { entry ->
                if (entry.timestampMs !in sinceMs..untilMs || isLinkEntry(entry)) return@map entry
                changed = true
                entry.redacted()
            }
            if (changed) _entries.value = updated
        }
        if (changed) scheduleWrite()
        return changed
    }

    /** Queues the one read of the file ahead of every write, so a write never replaces
     *  sessions it has not seen. Sessions added meanwhile are newer and stay first. */
    private fun ensureLoaded() {
        val f = file ?: return
        if (!loadRequested.compareAndSet(false, true)) return
        runCatching {
            io.execute {
                val stored = load(f)
                synchronized(lock) {
                    if (!discardFile) _entries.value = capped(_entries.value + stored)
                }
            }
        }.onFailure {
            loadRequested.set(false)
            Log.w(TAG, "voice journal read not scheduled: ${it.message}")
        }
    }

    /** One pending write at a time; it saves whatever the list is when it runs. */
    private fun scheduleWrite() {
        val f = file ?: return
        if (!writeQueued.compareAndSet(false, true)) return
        runCatching {
            io.execute {
                writeQueued.set(false)
                persist(f, _entries.value)
            }
        }.onFailure {
            writeQueued.set(false)
            Log.w(TAG, "voice journal write not scheduled: ${it.message}")
        }
    }

    private fun load(f: File): List<VoiceJournalEntry> =
        runCatching {
            if (!f.isFile) return@runCatching emptyList()
            val size = f.length()
            if (size > MAX_FILE_BYTES) {
                Log.w(TAG, "voice journal is $size bytes, over $MAX_FILE_BYTES: starting empty")
                return@runCatching emptyList()
            }
            val arr = JSONArray(f.readText())
            capped((0 until arr.length()).mapNotNull { fromJson(arr.getJSONObject(it))?.let(::bounded) })
        }.onFailure { Log.w(TAG, "voice journal unreadable, starting empty: ${it.message}") }
            .getOrDefault(emptyList())

    /** Per-field character bounds keep the serialised size close to but not under [MAX_FILE_BYTES]
     *  (JSON escaping, e.g. control characters as \\uXXXX, can inflate a bounded field well past
     *  its character count). Bound by the actual serialised size instead: drop the oldest entry
     *  and re-serialise until it fits, so a file this journal wrote is never one the loader rejects. */
    private fun persist(f: File, list: List<VoiceJournalEntry>) {
        runCatching {
            var kept = list.map { if (it.held) it.redacted() else it }
            var json = JSONArray(kept.map { toJson(it) }).toString()
            while (json.toByteArray(Charsets.UTF_8).size.toLong() > MAX_FILE_BYTES && kept.size > 1) {
                kept = kept.dropLast(1)
                json = JSONArray(kept.map { toJson(it) }).toString()
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText())
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "voice journal not saved: ${it.message}") }
    }

    /** The newest [MAX] sessions and the newest [MAX_LINK] link events of [list], order kept. */
    private fun capped(list: List<VoiceJournalEntry>): List<VoiceJournalEntry> {
        var sessions = 0
        var linkEvents = 0
        return list.filter { entry ->
            if (isLinkEntry(entry)) ++linkEvents <= MAX_LINK else ++sessions <= MAX
        }
    }

    companion object {
        const val MAX = 50
        /** Link events kept beside the sessions. */
        const val MAX_LINK = 10
        internal const val LINK_COMMAND_PREFIX = "link:"
        /** A journal entry is stamped just before its assistant turn starts; this covers the hand-off. */
        private const val HANDOFF_SLACK_MS = 5_000L
        const val FILE_NAME = "voice_journal.json"
        private const val TAG = "VoiceJournal"

        /** A larger file is not this journal's (50 bounded sessions, at most ~5.5K chars of text
         *  each, up to 3 UTF-8 bytes a char): skipped, not parsed. */
        const val MAX_FILE_BYTES = 1024L * 1024
        /** Longest transcript, command or reason kept per session. */
        const val MAX_FIELD_CHARS = 500
        /** Longest detail or answer kept per session (an agent answer lands in both). */
        const val MAX_TEXT_CHARS = 2000
        /** Longest tool list kept per session, and longest name per tool. */
        const val MAX_TOOLS = 20
        const val MAX_TOOL_NAME_CHARS = 100

        internal fun bounded(e: VoiceJournalEntry): VoiceJournalEntry = e.copy(
            transcript = e.transcript.take(MAX_FIELD_CHARS),
            command = e.command?.take(MAX_FIELD_CHARS),
            reason = e.reason?.take(MAX_FIELD_CHARS),
            detail = e.detail.take(MAX_TEXT_CHARS),
            answer = e.answer?.take(MAX_TEXT_CHARS),
            tools = e.tools.take(MAX_TOOLS).map { it.copy(name = it.name.take(MAX_TOOL_NAME_CHARS)) },
            refusal = e.refusal?.take(MAX_FIELD_CHARS),
        )

        internal fun toJson(e: VoiceJournalEntry): JSONObject = JSONObject().apply {
            put("t", e.timestampMs)
            put("heard", e.transcript)
            put("route", e.route.name)
            put("detail", e.detail)
            put("outcome", e.outcome.name)
            put("reason", e.reason ?: JSONObject.NULL)
            put("tools", JSONArray(e.tools.map { JSONObject().put("name", it.name).put("ok", it.ok) }))
            put("answer", e.answer ?: JSONObject.NULL)
            put("cmd", e.command ?: JSONObject.NULL)
            put("refusal", e.refusal ?: JSONObject.NULL)
            put("asr", e.asrMs ?: JSONObject.NULL)
            put("dispatch", e.dispatchMs ?: JSONObject.NULL)
        }

        /** Null for an entry this build cannot read (e.g. a route a newer build wrote). */
        internal fun fromJson(o: JSONObject): VoiceJournalEntry? {
            val route = VoiceJournalEntry.Route.entries.firstOrNull { it.name == o.optString("route") } ?: return null
            val outcome = VoiceJournalEntry.Outcome.entries.firstOrNull { it.name == o.optString("outcome") } ?: return null
            val tools = o.optJSONArray("tools")
            return VoiceJournalEntry(
                timestampMs = o.optLong("t"),
                transcript = o.optString("heard"),
                route = route,
                detail = o.optString("detail"),
                outcome = outcome,
                reason = o.stringOrNull("reason"),
                tools = if (tools == null) emptyList() else (0 until tools.length()).map {
                    val t = tools.getJSONObject(it)
                    VoiceJournalToolOutcome(t.optString("name"), t.optBoolean("ok"))
                },
                answer = o.stringOrNull("answer"),
                command = o.stringOrNull("cmd"),
                refusal = o.stringOrNull("refusal"),
                asrMs = if (o.isNull("asr")) null else o.optLong("asr"),
                dispatchMs = if (o.isNull("dispatch")) null else o.optLong("dispatch"),
            )
        }

        private fun JSONObject.stringOrNull(key: String): String? = if (isNull(key)) null else optString(key)
    }
}
