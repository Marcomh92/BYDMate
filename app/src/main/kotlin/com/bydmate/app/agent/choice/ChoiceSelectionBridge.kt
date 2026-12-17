package com.bydmate.app.agent.choice

import com.bydmate.app.agent.SessionSurfaceLease
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hands the user's pick from the overlay/voice path to the next agent turn.
 *
 * The pick must reach the model as a structured note, not as a synthetic tool message: a tool
 * message without a matching `tool_calls` entry is rejected by every provider and would also break
 * the orchestrator's history rollback. So the selection waits here and [AgentOrchestrator.ask]
 * prepends it to the user message of the turn that actually acts on it.
 *
 * A stale pick is dropped rather than replayed: if the next turn arrives after [TTL_MS], attaching
 * it would silently answer a question the user has long moved on from. Both timestamps come from the
 * injected [ChoiceClock], the same monotonic domain the session TTL uses.
 *
 * While a pick waits here it holds a [SessionSurfaceLease] (bounded by [TTL_MS]), so the response
 * turn that resolves the choice still finds the conversation the option list came from even after
 * the resume window elapsed; consuming, clearing or replacing the pick releases the lease.
 */
@Singleton
class ChoiceSelectionBridge @Inject constructor(
    private val clock: ChoiceClock,
) {
    private var pending: ChoiceSelection? = null
    private var pendingAtMs = 0L

    // Method injection: keeps manual constructions in unit tests working; null until Hilt injects
    // it, where the pick still routes but never pins a session in tests without a lease coordinator.
    private var leaseSlot: SessionSurfaceLease.Slot? = null

    /** Called by Hilt after construction; call manually in unit tests of the pending-surface pin. */
    @Inject
    internal fun injectSurfaceLease(lease: SessionSurfaceLease) {
        leaseSlot = lease.slot()
    }

    @Synchronized
    fun put(selection: ChoiceSelection) {
        pending = selection
        pendingAtMs = clock.nowMs()
        // Same-id replacement is atomic inside the coordinator, so a repeated put never lets the
        // active lease count drop in between.
        leaseSlot?.acquire(SELECTION_SURFACE_ID, TTL_MS)
    }

    /** Consumes the pending pick when it is still fresh; null otherwise. */
    @Synchronized
    fun take(): ChoiceSelection? {
        leaseSlot?.release()
        val value = pending ?: return null
        pending = null
        // Strictly older than the session TTL: at exactly TTL_MS the list behind the pick is
        // already dead (ChoiceSessionManager uses >=), so replaying it would answer a closed list.
        return if (clock.nowMs() - pendingAtMs < TTL_MS) value else null
    }

    /** Drops a pick that no longer has a list behind it. */
    @Synchronized
    fun clear() {
        pending = null
        leaseSlot?.release()
    }

    /**
     * The note [AgentOrchestrator] prepends so the model knows what the user picked.
     *
     * The label can carry a full contact address or phone number, and the model passes it straight
     * back into the follow-up tool call, so the round-trip value is never shortened. It is only
     * flattened to one line and stripped of the brackets this note itself uses: a newline inside a
     * label would otherwise forge an `[already done: …]` prefix, the strongest false claim in the
     * prompt. The overlay ellipsizes long rows visually instead.
     */
    fun note(selection: ChoiceSelection): String {
        val kind = clean(selection.kind).ifBlank { "unknown" }
        val label = clean(selection.label).ifBlank { "-" }
        return "[choice: $kind, option ${selection.index}, $label] "
    }

    private fun clean(raw: String): String = raw
        .replace(UNSAFE, " ")
        .replace(WHITESPACE, " ")
        .trim()

    companion object {
        /** Matches the choice-session TTL: a selection cannot outlive the list it came from. */
        const val TTL_MS = ChoiceSessionManager.TTL_MS
        private const val SELECTION_SURFACE_ID = "choice-selection"

        private val UNSAFE = Regex("[\\p{Cntrl}\\[\\]<>]")
        private val WHITESPACE = Regex("\\s+")
    }
}
