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
    /**
     * True while the countdown is held for any reason: the driver is speaking, a confirmation waits
     * for a running turn, the driver paused the card, or its image viewer is open.
     */
    val paused: Boolean,
    /** True once the countdown is running: the anchor's audio ended, or the card has no speech anchor. */
    val counting: Boolean,
    /**
     * True while the driver's own pause toggle holds this card ([CardTapListener.onPauseToggled]);
     * the other pause reasons do not set it. Never true for a confirmation card.
     */
    val pausedByDriver: Boolean = false,
)

/** Why the Stage hid a visible card (Section 4.11); the wire value is the `TurnTrace` hide reason. */
enum class CardHideReason(val wire: String) {
    /** `close_card` closed it. */
    CLOSED("closed"),

    /** An action chosen on it, or a route start or call by voice, closed it first. */
    ACTION("action"),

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

    /** The card surface destroyed the visible card because the anchor geometry left no room. */
    SURFACE_DISMISSED("surface_dismissed"),
}

/**
 * Lifecycle events a [CardSurface] reports for a card it accepted in [CardSurface.showCard]. Every
 * event is delivered through the `onEvent` callback passed to that call, on the main thread; the
 * callback may fire synchronously before `showCard` returns.
 */
sealed interface CardSurfaceEvent {
    /** Card id `k<n>` the event concerns. */
    val cardId: String

    /** The card is attached to its window and visible on screen. */
    data class Attached(override val cardId: String) : CardSurfaceEvent

    /** A posted show failed to attach its window; the card never became visible. */
    data class AttachFailed(override val cardId: String) : CardSurfaceEvent

    /**
     * The surface destroyed the still-visible card because anchor geometry left no room for it;
     * sent after [Attached] only, and only while that card has not been hidden.
     */
    data class Dismissed(override val cardId: String) : CardSurfaceEvent
}

/**
 * The single card window the Stage draws into (Sections 4.10, 4.11); P2-U3's
 * `ui/assistant/CardWindow` implements it and P2-U4 wires it. The Stage calls these methods from
 * its own thread and never imports UI code; implementations must be non-blocking and may marshal
 * to the main thread.
 *
 * The Stage owns the timeline: it decides when a card shows, updates the countdown ring and
 * hides the card, and it has already traced and queued the matching event when it calls
 * [hideCard]. A card counts as visible in the Stage only once the surface reports it attached
 * through the [showCard] callback.
 */
interface CardSurface {
    /**
     * Shows [card], replacing the visible card; [countdown] is the ring state now. Returns false
     * when a precondition fails synchronously on the calling thread — a known anchor, the overlay
     * permission (`Settings.canDrawOverlays`) and room below the anchor for this card kind — or
     * when a show performed inline on the main thread fails to attach its window; the card then
     * never becomes visible and no callback fires.
     *
     * Returns true when the surface accepted the show and reports the outcome through [onEvent]:
     * [CardSurfaceEvent.Attached] fires before this call returns when the show ran inline on the
     * main thread, or later on the main thread when the show was posted; [CardSurfaceEvent.AttachFailed]
     * fires later on the main thread when a posted show fails to attach; [CardSurfaceEvent.Dismissed]
     * follows [CardSurfaceEvent.Attached] only when anchor geometry destroys the still-visible
     * card. The callback may fire synchronously, inside this call. Until [onEvent] reports
     * [CardSurfaceEvent.Attached] the card is not visible: the Stage keeps the previously visible
     * card on screen and drops the candidate when it is refused or fails to attach.
     *
     * The callback stays live while the card is visible — until [hideCard] for that card or a
     * newer card replaces it. It must not block; implementations invoke it on the main thread.
     */
    fun showCard(card: CardSpec, countdown: CardCountdown, onEvent: (CardSurfaceEvent) -> Unit): Boolean

    /** Updates the ring of the visible [cardId]: countdown start, pause or resume. */
    fun updateCountdown(cardId: String, countdown: CardCountdown)

    /**
     * Replaces the content of the card with the id of [card] in place, visible or still being
     * shown, without restarting it. Only message cards change; an unknown id is ignored.
     */
    fun updateCard(card: CardSpec) {}

    /**
     * Hides [cardId] for [reason], whether it is visible or a [showCard] candidate that has not
     * attached yet (the Stage also drops pending candidates this way); a card the surface does
     * not know is ignored. A replacement is delivered as [hideCard] with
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

    /**
     * The driver paused or resumed the card's auto-dismissal; [paused] is the requested state. Unlike
     * the other taps it never interrupts speech or a turn (see [Stage.setDriverPause]).
     */
    fun onPauseToggled(card: CardSpec, paused: Boolean)

    /**
     * The card's full-size image viewer opened or closed; the countdown is held while it is [open].
     * Never interrupts speech or a turn (see [Stage.setImageViewerOpen]).
     */
    fun onImageViewerChanged(card: CardSpec, open: Boolean)
}
