package com.bydmate.app.agent.cards

/**
 * Renders a tool's information card on screen.
 *
 * A tool calls [show] after it has built its normal LLM-visible result; the card stays completely
 * outside the conversation history. [show] must return `false` whenever the card did not actually
 * reach the screen (no permission, no live assistant overlay, no room, or a live choice list), so
 * callers never report a visible card that is not drawn.
 */
interface CardPresenter {
    /** True when the overlay permission is granted; a cheap pre-check, not a guarantee [show] succeeds. */
    fun isAvailable(): Boolean

    /** Replaces any active card with [card] and reports whether it is really on screen. */
    fun show(card: AssistantCard): Boolean

    /** Dismisses the card with [cardId] if it is the active one. */
    fun hide(cardId: String)
}
