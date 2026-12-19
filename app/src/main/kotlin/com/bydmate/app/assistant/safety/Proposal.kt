package com.bydmate.app.assistant.safety

/** Lifecycle state of a sensitive-action confirmation proposal. */
enum class ProposalState {
    /** Confirmation card staged in this turn but not shown to the driver yet. */
    STAGED,

    /** Confirmation card is visible on screen and still open. */
    SHOWN,

    /** The driver confirmed: a card tap or an accepted voice confirmation. */
    CONFIRMED,

    /** The driver cancelled the confirmation (Cancel button or close). */
    CANCELLED,

    /** A shown card expired unanswered; the confirmation may still be followed up (S4d). */
    EXPIRED,
}

/**
 * One confirmation request staged by [SensitiveActionGate] for an (action, target) pair.
 *
 * A proposal allows its action only once it was shown on a confirmation card (or confirmed by
 * voice) in an earlier turn, within the 10-minute window, and was not cancelled.
 */
data class Proposal(
    val id: String,
    val action: SensitiveActionKind,
    val target: ActionTarget,
    /** The turn that staged the proposal and shows its confirmation card. */
    val turnId: Long,
    /** When the gate staged the proposal. */
    val stagedAtMs: Long,
    /** When the confirmation card became visible; null while staged or for a spoken-only confirmation. */
    val shownAtMs: Long? = null,
    /** When the proposal was confirmed, cancelled or expired; null while open. */
    val closedAtMs: Long? = null,
    val state: ProposalState = ProposalState.STAGED,
) {
    /** True while the driver has neither confirmed nor cancelled the proposal. */
    val isOpen: Boolean get() = state == ProposalState.STAGED || state == ProposalState.SHOWN

    /**
     * True when this proposal may allow its action in a later turn: a shown card (still visible
     * or expired unanswered) or a confirmation (a tap, or a voice confirmation without a shown
     * card). A staged or cancelled proposal never allows anything.
     */
    val allowsLater: Boolean
        get() = when (state) {
            ProposalState.CONFIRMED -> true
            ProposalState.SHOWN, ProposalState.EXPIRED -> shownAtMs != null
            ProposalState.STAGED, ProposalState.CANCELLED -> false
        }

    /**
     * Timestamp the confirmation window counts from: the card becoming visible, or the voice
     * confirmation when no card was shown. Null while the proposal cannot yet allow the action.
     */
    val windowStartMs: Long?
        get() = when (state) {
            ProposalState.STAGED, ProposalState.CANCELLED -> null
            else -> shownAtMs ?: closedAtMs ?: stagedAtMs
        }
}
