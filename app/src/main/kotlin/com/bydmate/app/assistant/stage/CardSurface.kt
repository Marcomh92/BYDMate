package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow

/** Countdown ring state of the visible card (Section 4.10). */
data class CardCountdown(
    /** Full visible time of the card in milliseconds: "Card time", +10 s for lists and confirmations. */
    val totalMs: Long,
    /** Time left on the ring; equals [totalMs] until the anchor's audio ends. */
    val remainingMs: Long,
    /** True while the countdown is paused because the driver is speaking. */
    val paused: Boolean,
    /** True once the countdown is running: the anchor's audio ended, or the card has no speech anchor. */
    val counting: Boolean,
)

/** Why the Stage hid a visible card (Section 4.11); the wire value is the `TurnTrace` hide reason. */
enum class CardHideReason(val wire: String) {
    /** `close_card` closed it. */
    CLOSED("closed"),

    /** The driver dismissed it (the close control or a Cancel button). */
    CLOSED_BY_DRIVER("closed_by_driver"),

    /** The driver picked a row from it. */
    PICKED("picked"),

    /** Its visible time ran out. */
    EXPIRED("expired"),

    /** A newer card replaced it. */
    REPLACED("replaced"),

    /** The voice session ended (lists and confirmations only). */
    SESSION_ENDED("session_ended"),
}

/**
 * The single card window the Stage draws into (Sections 4.10, 4.11); P2-U3's
 * `ui/assistant/CardWindow` implements it and P2-U4 wires it. The Stage calls these methods from
 * its own thread and never imports UI code; implementations must be non-blocking and may marshal
 * to the main thread.
 *
 * The Stage owns the timeline: it decides when a card shows, updates the countdown ring and
 * hides the card, and it has already traced and queued the matching event when it calls
 * [hideCard].
 */
interface CardSurface {
    /** Shows [card], replacing the visible card; [countdown] is the ring state now. */
    fun showCard(card: CardSpec, countdown: CardCountdown)

    /** Updates the ring of the visible [cardId]: countdown start, pause or resume. */
    fun updateCountdown(cardId: String, countdown: CardCountdown)

    /**
     * Hides the visible [cardId] for [reason]. A replacement is delivered as [hideCard] with
     * [CardHideReason.REPLACED] followed by [showCard] of the new card.
     */
    fun hideCard(cardId: String, reason: CardHideReason)
}

/**
 * Driver taps on the visible card: the card window (P2-U3) reports them through this interface
 * and the bridge (P2-U4) implements it. A tap during speech calls [Stage.interrupt] first
 * (Section 4.10), then runs the tapped action or starts the matching turn; the window itself
 * never calls the Stage.
 */
interface CardTapListener {
    /** A tap on a list row or an option row; [row] carries the ordinal, label and optional ref. */
    fun onListRowTapped(card: ListCard, row: ListCardRow)

    /** A tap on a composed-card say button: the bridge starts a `CARD_TAP` turn with [InfoCardButton.say]. */
    fun onInfoButtonTapped(card: InfoCard, button: InfoCardButton)

    /** A tap on an entity-card harness button: the bridge runs the button's action with origin `CARD_ACTION`. */
    fun onEntityButtonTapped(card: EntityCard, button: EntityCardButton)

    /** A tap on a confirmation-card button: the bridge confirms or cancels the gate proposal. */
    fun onConfirmationButtonTapped(card: ConfirmationCard, button: ConfirmationCardButton)

    /** A tap on the card's close control: the bridge dismisses the card (see [Stage.closeByDriver]). */
    fun onCloseTapped(card: CardSpec)
}
