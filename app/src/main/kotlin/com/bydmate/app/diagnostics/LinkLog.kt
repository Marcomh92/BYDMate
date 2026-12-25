package com.bydmate.app.diagnostics

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Bounded, content-free link diagnostics that exist in release builds too (plan LNK-8).
 *
 * [com.bydmate.app.phonelink.LinkTrace] feeds every entry. An entry carries only operation or
 * local event names, a direction, sizes, timings and reason codes — never message text, names,
 * numbers or keys (LP.12). Three consumers read it: the voice journal (notable entries, through
 * [setVoiceSink]; a repeat of the same operation and reason is passed on only once until
 * [resetProblem]), the diagnostic export ([lines], every entry) and the Phone link page
 * ([lastProblem] resolved from reason codes; [plainWords] is the English fallback for callers
 * without resources). The ring holds the last [CAPACITY] entries and is safe to call from any
 * thread.
 */
object LinkLog {

    /** One content-free link event; [reason] is the failure or close code when there was one. */
    data class Entry(
        val atMs: Long,
        val op: String,
        val direction: String,
        val bytes: Int = 0,
        val latencyMs: Long? = null,
        val reason: String? = null,
    ) {
        /** True when the entry reports a failure or close code. */
        val isProblem: Boolean get() = reason != null

        /** True when the entry is a failure or a link state change, worth the voice journal. */
        val isNotable: Boolean get() = reason != null || direction == DIRECTION_LOCAL
    }

    /** Ring capacity; oldest entries are dropped first. */
    const val CAPACITY = 200

    /** How many entries the diagnostic export prints. */
    const val DUMP_LINES = 60

    private const val DIRECTION_LOCAL = "local"
    private const val MAX_CODE_CHARS = 40
    private const val CLOSING_PREFIX = "closing_"

    /**
     * Codes of the car's own normal teardown or the driver's own choice: nothing to act on.
     * `pair_failed` follows the code that names the actual pairing failure and must not replace it.
     */
    private val BENIGN_REASONS = setOf("stale_attempt", "cancelled", "closed_locally", "pair_failed")

    private val entries = ArrayDeque<Entry>(CAPACITY)
    private val lock = Any()

    /** Operation and reason pairs already passed to the voice sink; guarded by [lock]. */
    private val passedToSink = HashSet<Pair<String, String?>>()

    @Volatile
    private var voiceSink: ((Entry) -> Unit)? = null

    private val _lastProblem = MutableStateFlow<Entry?>(null)

    /**
     * The newest link-level failure since the last [resetProblem], or null. Failed operations on a
     * working session and the car's own normal teardown codes don't count.
     */
    val lastProblem: StateFlow<Entry?> = _lastProblem.asStateFlow()

    /**
     * Records [entry]; the oldest entry is dropped when the ring is full.
     *
     * Never throws: an observer that fails (for example a [lastProblem] collector on a Main
     * dispatcher that is not installed) is ignored, so callers such as the link write watchdog
     * keep running.
     */
    fun record(entry: Entry) {
        val sink = voiceSink
        val passOn = synchronized(lock) {
            if (entries.size == CAPACITY) entries.removeFirst()
            entries.addLast(entry)
            sink != null && entry.isNotable && passedToSink.add(entry.op to entry.reason)
        }
        if (isLinkProblem(entry)) runCatching { _lastProblem.value = entry }
        if (passOn) runCatching { sink?.invoke(entry) }
    }

    private fun isLinkProblem(entry: Entry): Boolean =
        entry.isProblem && entry.direction == DIRECTION_LOCAL && entry.reason !in BENIGN_REASONS

    /**
     * Forgets the shown problem and lets the next occurrence of every event reach the voice sink
     * again; called when a session is established and when the pairing changes.
     */
    fun resetProblem() {
        synchronized(lock) { passedToSink.clear() }
        _lastProblem.value = null
    }

    /**
     * Sets the one sink that receives notable entries (failures and state changes), used by the
     * voice journal; null removes it.
     */
    fun setVoiceSink(sink: ((Entry) -> Unit)?) {
        voiceSink = sink
    }

    /** The recorded entries, oldest first. */
    fun snapshot(): List<Entry> = synchronized(lock) { entries.toList() }

    /**
     * The last [limit] entries as one content-free line each, oldest first, for the diagnostic
     * export; a single line when nothing was recorded.
     */
    fun lines(limit: Int = DUMP_LINES): List<String> {
        val list = synchronized(lock) { entries.toList().takeLast(limit) }
        if (list.isEmpty()) return listOf("(none)")
        return list.map { entry ->
            buildString {
                append(entry.atMs)
                append(' ')
                append(entry.op.take(MAX_CODE_CHARS))
                append(' ')
                append(entry.direction)
                if (entry.bytes > 0) append(" bytes=").append(entry.bytes)
                entry.latencyMs?.let { append(" ms=").append(it) }
                entry.reason?.let { append(" reason=").append(it.take(MAX_CODE_CHARS)) }
            }
        }
    }

    /** Drops every entry and the last problem. */
    fun clear() {
        synchronized(lock) { entries.clear() }
        resetProblem()
    }

    /**
     * [entry]'s failure in plain English words, or null when [entry] is null or reports no
     * problem. The Phone link page resolves [Entry.reason] through localized string resources
     * (LNK-8); this is the fallback where resources are unavailable.
     */
    fun plainWords(entry: Entry?): String? = entry?.reason?.let(::plainWords)

    /** English fallback sentence for reason code [reason]; an unknown code gets a generic sentence. */
    fun plainWords(reason: String): String =
        PLAIN_WORDS[reason]
            ?: PLAIN_WORDS[reason.removePrefix(CLOSING_PREFIX)]
            ?: "The connection to the phone had a problem. The car keeps trying on its own."

    // Every code LinkTrace and LinkErrorMapper records; a new code gets a sentence here and in
    // strings_v3_phonelink.xml so the Phone link page never shows a bare code for a known problem.
    private val PLAIN_WORDS: Map<String, String> = mapOf(
        "keystore" to "The car could not unlock its stored pairing key. Try pairing again.",
        "unknown_peer" to "This car no longer knows that phone. Pair them again.",
        "bad_proof" to "The phone could not prove it is the paired phone. Pair them again.",
        "version" to "The phone app and the car app versions do not match. Update the app on one of them.",
        "commit_mismatch" to "The pairing confirmation did not match. Start pairing again.",
        "invalid_key" to "The phone sent an unusable pairing key. Start pairing again.",
        "user_rejected" to "Pairing was rejected on the phone.",
        "bad_confirm" to "The pairing confirmation was wrong. Start pairing again.",
        "not_in_pairing_mode" to "BYDMate Link is not on its pairing screen. Open it on the phone and try again.",
        "peer_refused" to "The phone refused to link. Open BYDMate Link on the phone and try again.",
        "protocol_error" to "The phone and the car app did not understand each other. Update the app on both.",
        "protocol_violation" to "The phone sent something the car app did not understand. Update the app on the phone.",
        "timeout" to "The phone did not answer in time. Keep it near the car and try again.",
        "connect_failed" to "The phone could not be reached. Check that it is near and ready to connect.",
        "pair_failed" to "Pairing with the phone failed. Try again.",
        "cancelled" to "Pairing was cancelled.",
        "transport" to "The connection to the phone dropped. Keep the phone near the car; it reconnects on its own.",
        "closed" to "The connection to the phone dropped. Keep the phone near the car; it reconnects on its own.",
        "transport_closed" to "The connection to the phone dropped. Keep the phone near the car; it reconnects on its own.",
        "write_failed" to "A message to the phone could not be sent. Try again.",
        "write_timeout" to "A message to the phone could not be sent in time. Try again.",
        "hello_failed" to "The phone refused the session. Open BYDMate Link on the phone and try again.",
        "liveness_timeout" to "The phone stopped answering. Keep it near the car; the car reconnects on its own.",
        "closed_locally" to "The car closed the connection to the phone.",
        "old_phone" to "The phone app is too old for this car app. Update BYDMate Link on the phone.",
        "unpaired" to "The phone is no longer paired with the car. Pair them again.",
        "replaced" to "Another phone replaced this one as the linked phone.",
        "shutdown" to "The phone is shutting down, so the link closed. It reconnects on its own.",
        "no_session" to "The phone is not connected. Try again when it reconnects.",
        "no_sim" to "The phone has no SIM card. Check the SIM in the phone and try again.",
        "radio_off" to "The phone's radio is off, for example in airplane mode. Turn it on and try again.",
        "frame_error" to "The phone sent something unreadable. The car reconnects on its own.",
        "io_error" to "The phone sent something unreadable. The car reconnects on its own.",
        "malformed_push" to "The phone sent something unreadable. The car reconnects on its own.",
        "bad_response" to "The phone sent something unreadable. The car reconnects on its own.",
        "invalid_settings" to "The car's message settings could not be sent to the phone.",
        "notification_access" to "Notification access is off on the phone. Allow it in BYDMate Link on the phone.",
        "no_permission" to "The phone needs a permission for this. Allow it in BYDMate Link on the phone.",
    )
}
