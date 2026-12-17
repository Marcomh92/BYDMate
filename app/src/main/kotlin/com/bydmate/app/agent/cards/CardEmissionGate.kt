package com.bydmate.app.agent.cards

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-turn switch deciding whether tools may show information cards, and the single place that
 * enforces the closed [CardEligibility] allow-list.
 *
 * A live voice turn has a driver in front of the screen; an automation-origin turn
 * (`allowAutomationTools = false`) runs with nobody watching, so its tool results must not leave
 * orphan cards behind. Callers bracket every turn with [beginTurn]/[endTurn] in a `try/finally`
 * so cancellation can never leave cards suppressed.
 */
@Singleton
class CardEmissionGate @Inject constructor() {
    @Volatile private var userPresent: Boolean = true

    /** Marks the start of a turn; false suppresses cards until [endTurn]. */
    fun beginTurn(userPresent: Boolean) {
        this.userPresent = userPresent
    }

    /** Restores the default (cards allowed) after a turn, whether it completed or not. */
    fun endTurn() {
        userPresent = true
    }

    /** True when a card may be shown in the current context. */
    fun allows(): Boolean = userPresent

    /**
     * Publishes [card] produced by [toolName] through [presenter] when the turn allows cards and
     * the tool is an eligible emitter for that card kind. Never throws: a card/overlay failure
     * must leave the tool's LLM-visible result untouched.
     */
    @Suppress("TooGenericExceptionCaught") // boundary: a presenter must never break a tool result
    fun publish(toolName: String, presenter: CardPresenter?, card: AssistantCard?): Boolean {
        if (presenter == null || card == null) return false
        if (!allows() || !CardEligibility.allows(toolName)) return false
        val kind = CardEligibility.kindOf(toolName) ?: return false
        val matches = when (kind) {
            CardEligibility.Kind.WEATHER -> card is AssistantCard.Weather
            CardEligibility.Kind.PLACE -> card is AssistantCard.Place
            CardEligibility.Kind.CONTACT -> card is AssistantCard.Contact
        }
        if (!matches) return false
        return try {
            presenter.isAvailable() && presenter.show(card)
        } catch (e: Exception) {
            Log.w(TAG, "card publish failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private companion object {
        const val TAG = "CardEmissionGate"
    }
}
