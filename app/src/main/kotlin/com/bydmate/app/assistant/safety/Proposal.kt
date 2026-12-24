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

    /** A newer v3 proposal was presented; this unresolved one can no longer be confirmed (AV-17 (c)). */
    SUPERSEDED,

    /** A v3 write proposal ran and its handler completed (`done` or `already_done`). */
    DONE,

    /**
     * A v3 write proposal ran but the phone did not confirm the result (`outcome_unknown`); a
     * retry of `confirm` reuses the proposal's `op_key` (S74).
     */
    UNKNOWN,
}

/**
 * One confirmation request recorded by [SensitiveActionGate] for an (action, target) pair.
 *
 * v2 proposals (calls, car actions, `forget{all}`) are allowed by their action only once a
 * confirmation card was shown (or the driver confirmed by voice) in an earlier turn, within the
 * 10-minute window, and the proposal was not cancelled or expired.
 *
 * v3 write proposals (`CALENDAR_WRITE`, `MESSAGE_WRITE`, `REMINDER_WRITE`) add the model-facing
 * [ref] (`x<n>`), the [summary], the normalized write [normalizedArguments] and the idempotency
 * key [opKey]; they run through `confirm` under AV-17 or on a card tap, never through the v2
 * presentation rule. [ProposalRegistry] indexes them by [ref].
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
    /** When the proposal was confirmed, cancelled, expired, superseded or settled; null while open. */
    val closedAtMs: Long? = null,
    val state: ProposalState = ProposalState.STAGED,
    /** Model-facing proposal ref (`x1`, `x2`, ...), unique per conversation; null until registered. */
    val ref: String? = null,
    /** Normalized write arguments as JSON; the handler runs them; null for v2 proposals. */
    val normalizedArguments: String? = null,
    /**
     * Idempotency key of the write (128 random bits, base64url without padding), created with the
     * proposal and sent with its write so a retry never duplicates it (Section 4.3.4, LP.6).
     */
    val opKey: String? = null,
    /** One-line model-facing summary shown on the card and in proposal events; null for v2 proposals. */
    val summary: String? = null,
    /** Turn that presented the proposal to the driver; null until presented. */
    val presentedTurnId: Long? = null,
    /** End of the listening window that followed the question, in gate clock milliseconds. */
    val listeningWindowEndMs: Long? = null,
    /** When the v3 proposal expires (5 minutes after presentation), in gate clock milliseconds. */
    val expiresAtMs: Long? = null,
) {
    /**
     * True while the proposal is still open: staged (not presented) or shown and unanswered -
     * not confirmed, cancelled, expired, superseded, done or waiting for an `outcome_unknown`
     * retry.
     */
    val isOpen: Boolean get() = state == ProposalState.STAGED || state == ProposalState.SHOWN

    /**
     * True when this proposal may allow its action in a later turn through the v2 proposal rule: a
     * confirmation (a tap, or a voice confirmation without a shown card), or a shown card that is
     * still open. A staged, cancelled, expired, superseded, done or unknown proposal never allows
     * anything: an unanswered or expired card no longer authorizes a later model retry
     * (BUG-021 item 3).
     */
    val allowsLater: Boolean
        get() = when (state) {
            ProposalState.CONFIRMED -> true
            ProposalState.SHOWN -> shownAtMs != null
            ProposalState.STAGED, ProposalState.CANCELLED, ProposalState.EXPIRED,
            ProposalState.SUPERSEDED, ProposalState.DONE, ProposalState.UNKNOWN -> false
        }

    /**
     * Timestamp the v2 confirmation window counts from: the card becoming visible, or the voice
     * confirmation when no card was shown. Null while the proposal cannot allow the action:
     * staged, cancelled, expired (BUG-021 item 3), superseded, done or unknown.
     */
    val windowStartMs: Long?
        get() = when (state) {
            ProposalState.STAGED, ProposalState.CANCELLED, ProposalState.EXPIRED, ProposalState.SUPERSEDED,
            ProposalState.DONE, ProposalState.UNKNOWN -> null
            else -> shownAtMs ?: closedAtMs ?: stagedAtMs
        }
}
