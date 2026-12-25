package com.bydmate.app.assistant.initiative

import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea

/**
 * One content-free initiative decision (HAR-13): which queue item changed state and why.
 * Never carries the spoken text, trigger text, entity refs or message content.
 */
sealed interface InitiativeDecision {
    /** Event time in wall-clock ms. */
    val atMs: Long

    /** Queue item id. */
    val id: String

    /** Initiative kind wire value. */
    val kind: String

    /** The item was accepted into the queue. */
    data class Submitted(
        override val id: String,
        override val kind: String,
        override val atMs: Long,
    ) : InitiativeDecision

    /** The item started waiting for [reason] (a [HoldReason] wire value or a requeue reason). */
    data class Held(
        override val id: String,
        override val kind: String,
        val reason: String,
        override val atMs: Long,
    ) : InitiativeDecision

    /** The item was spoken; [late] is true for an "Earlier reminder" delivery. */
    data class Delivered(
        override val id: String,
        override val kind: String,
        val late: Boolean,
        override val atMs: Long,
    ) : InitiativeDecision

    /** The item was settled without delivery, with the reason why. */
    data class Dropped(
        override val id: String,
        override val kind: String,
        val reason: String,
        override val atMs: Long,
    ) : InitiativeDecision
}

/**
 * Bounded, content-free decision log in the diagnostics (HAR-13). Keeps the newest
 * [maxEntries] decisions in memory for [snapshot], and mirrors each one as a short
 * `initiative` event in the always-on trace journal (`TraceArea.AGENT`). The trace journal
 * itself is bounded by its own ring, so logging never grows without limit.
 */
class InitiativeDiagnostics(val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private val lock = Any()
    private val entries = ArrayDeque<InitiativeDecision>()

    /** Records [decision], evicting the oldest entry when the bound is reached. */
    fun record(decision: InitiativeDecision) {
        synchronized(lock) {
            entries.addLast(decision)
            val bound = maxEntries.coerceAtLeast(1)
            while (entries.size > bound) entries.removeFirst()
        }
        trace(decision)
    }

    /** The retained decisions, oldest first. */
    fun snapshot(): List<InitiativeDecision> = synchronized(lock) { entries.toList() }

    /** Drops every retained decision. */
    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    private fun trace(decision: InitiativeDecision) {
        when (decision) {
            is InitiativeDecision.Submitted -> Trace.event(
                TraceArea.AGENT,
                "initiative-submitted",
                "id" to decision.id,
                "kind" to decision.kind,
            )
            is InitiativeDecision.Held -> Trace.event(
                TraceArea.AGENT,
                "initiative-held",
                "id" to decision.id,
                "kind" to decision.kind,
                "reason" to decision.reason,
            )
            is InitiativeDecision.Delivered -> Trace.event(
                TraceArea.AGENT,
                "initiative-delivered",
                "id" to decision.id,
                "kind" to decision.kind,
                "late" to decision.late,
            )
            is InitiativeDecision.Dropped -> Trace.event(
                TraceArea.AGENT,
                "initiative-dropped",
                "id" to decision.id,
                "kind" to decision.kind,
                "reason" to decision.reason,
            )
        }
    }

    companion object {
        /** Default retained decision count: a few minutes of a busy drive, a few KB. */
        const val DEFAULT_MAX_ENTRIES = 256
    }
}
