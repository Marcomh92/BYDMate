package com.bydmate.app.agent

import com.bydmate.app.agent.cards.CardEmissionGate
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Neutral per-turn port for [AgentOrchestrator] to report who is present during a turn and to
 * stamp each turn with a monotonically increasing id.
 *
 * The orchestrator must bracket each turn so tool-emitted display cards can be suppressed during
 * automation-origin turns, while its own source stays free of the `agent.cards` layer (cards must
 * never leak into LLM history — see `CardHistoryGuardTest`). This thin adapter forwards to the
 * shared [CardEmissionGate], the single owner of the card emission switch, and keeps the turn id
 * two-step call confirmation checks (`createdTurnId < currentTurnId`).
 */
@Singleton
class AgentTurnGate @Inject constructor(private val gate: CardEmissionGate) {
    private val sequence = AtomicLong(0)
    @Volatile private var turnId: Long = 0L

    /** Marks the start of a turn; false suppresses cards until [endTurn]. */
    fun beginTurn(userPresent: Boolean) {
        turnId = sequence.incrementAndGet()
        gate.beginTurn(userPresent)
    }

    /** Restores the default (cards allowed) after a turn, whether it completed or not. */
    fun endTurn() {
        gate.endTurn()
    }

    /**
     * The id of the current (or most recently started) turn. A pending call record created in an
     * earlier turn has a strictly smaller id; records from the same turn are never dialled.
     */
    fun currentTurnId(): Long = turnId
}
