package com.bydmate.app.agent

import com.bydmate.app.agent.cards.CardEmissionGate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Neutral per-turn port for [AgentOrchestrator] to report who is present during a turn.
 *
 * The orchestrator must bracket each turn so tool-emitted display cards can be suppressed during
 * automation-origin turns, while its own source stays free of the `agent.cards` layer (cards must
 * never leak into LLM history — see `CardHistoryGuardTest`). This thin adapter forwards to the
 * shared [CardEmissionGate], the single owner of the card emission switch.
 */
@Singleton
class AgentTurnGate @Inject constructor(private val gate: CardEmissionGate) {
    /** Marks the start of a turn; false suppresses cards until [endTurn]. */
    fun beginTurn(userPresent: Boolean) {
        gate.beginTurn(userPresent)
    }

    /** Restores the default (cards allowed) after a turn, whether it completed or not. */
    fun endTurn() {
        gate.endTurn()
    }
}
