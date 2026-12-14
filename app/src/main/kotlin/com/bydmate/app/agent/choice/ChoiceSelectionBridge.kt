package com.bydmate.app.agent.choice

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
 */
@Singleton
class ChoiceSelectionBridge @Inject constructor(
    private val clock: ChoiceClock,
) {
    private var pending: ChoiceSelection? = null
    private var pendingAtMs = 0L

    @Synchronized
    fun put(selection: ChoiceSelection) {
        pending = selection
        pendingAtMs = clock.nowMs()
    }

    /** Consumes the pending pick when it is still fresh; null otherwise. */
    @Synchronized
    fun take(): ChoiceSelection? {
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
    }

    /**
     * The note [AgentOrchestrator] prepends so the model knows what the user picked.
     *
     * The label can come from a contact or a place name in later units, so it is flattened to one
     * line and stripped of the brackets this note itself uses: a newline inside a label would
     * otherwise forge a `[выполнено ранее: …]` prefix, the strongest false claim in the prompt.
     */
    fun note(selection: ChoiceSelection): String {
        val kind = clean(selection.kind, MAX_KIND).ifBlank { "unknown" }
        val label = clean(selection.label, MAX_LABEL).ifBlank { "-" }
        return "[выбор: $kind, вариант ${selection.index}, $label] "
    }

    private fun clean(raw: String, max: Int): String = raw
        .replace(UNSAFE, " ")
        .replace(WHITESPACE, " ")
        .trim()
        .take(max)

    companion object {
        /** Matches the choice-session TTL: a selection cannot outlive the list it came from. */
        const val TTL_MS = ChoiceSessionManager.TTL_MS

        private const val MAX_KIND = 24
        private const val MAX_LABEL = 64
        private val UNSAFE = Regex("[\\p{Cntrl}\\[\\]<>]")
        private val WHITESPACE = Regex("\\s+")
    }
}
