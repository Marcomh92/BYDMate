package com.bydmate.app.agent.cards

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Outcome of a tool's attempt to show a side-channel card.
 *
 * [wire] is the additive model-facing `surface` value: `shown` means the card is on screen,
 * `queued` means it is waiting behind a higher-priority foreground surface and is not on screen
 * yet, `unavailable` means no screen/permission could show it, and `failed` means an attempted
 * presentation did not reach the screen. Tool result keys/statuses remain unchanged.
 */
enum class CardDisposition(val wire: String) {
    SHOWN("shown"),
    QUEUED("queued"),
    UNAVAILABLE("unavailable"),
    FAILED("failed");

    /** True only when the card is actually visible in the foreground. */
    val isOnScreen: Boolean get() = this == SHOWN
}

/** Shared English model-facing hints for card surface dispositions. */
internal object CardSurfaceHints {
    const val QUEUED =
        "The card is queued and will appear after the driver answers the current list; " +
            "do not say it is on screen and do not ask a second question now."
    const val FAILED = "The card could not be shown; do not say it is on screen."
    const val UNAVAILABLE = "Screen unavailable: no card is on screen."
}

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
class CardEmissionGate @Inject constructor(
    private val arbiter: CardSurfaceArbiter,
) {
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
     * Attempts to publish [card] produced by [toolName] through [presenter] when the turn allows
     * cards and the tool is an eligible emitter for that card kind. Returns the honest
     * [CardDisposition]: unavailable for automation-suppressed, ineligible or unavailable-presenter
     * requests, queued behind a higher-priority surface, shown when foreground presentation
     * succeeded, or failed when the presenter could not show it. Never throws: a card/overlay
     * failure must leave the tool's LLM-visible result untouched.
     */
    @Suppress("TooGenericExceptionCaught") // boundary: a presenter must never break a tool result
    fun publish(toolName: String, presenter: CardPresenter?, card: AssistantCard?): CardDisposition {
        if (presenter == null || card == null) return CardDisposition.UNAVAILABLE
        if (!allows() || !CardEligibility.allows(toolName)) return CardDisposition.UNAVAILABLE
        val kind = CardEligibility.kindOf(toolName) ?: return CardDisposition.UNAVAILABLE
        val matches = when (kind) {
            CardEligibility.Kind.WEATHER -> card is AssistantCard.Weather
            CardEligibility.Kind.PLACE -> card is AssistantCard.Place
            CardEligibility.Kind.CONTACT -> card is AssistantCard.Contact
        }
        if (!matches) return CardDisposition.UNAVAILABLE
        return try {
            arbiter.publishCard(presenter, card)
        } catch (e: Exception) {
            Log.w(TAG, "card publish failed: ${e.javaClass.simpleName}")
            CardDisposition.FAILED
        }
    }

    private companion object {
        const val TAG = "CardEmissionGate"
    }
}
