package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.core.ContentOrigin

/** Lifecycle state of a sensitive-action confirmation proposal. */
enum class ProposalState {
    /** Confirmation card staged in this turn but not shown to the driver yet. */
    STAGED,

    /** Confirmation card is visible on screen and still open. */
    SHOWN,

    /** The driver confirmed: a card tap or an accepted voice confirmation. */
    CONFIRMED,

    /**
     * The driver confirmed and the write runs in its own app-scoped job (D-6): `confirm`
     * returned `pending` while the handler still runs, so the same write is never started twice.
     */
    SENDING,

    /** The driver cancelled the confirmation (Cancel button or close). */
    CANCELLED,

    /** A shown card expired unanswered; the confirmation may still be followed up (S4d). */
    EXPIRED,

    /** A newer v3 proposal was presented; this unresolved one can no longer be confirmed (AV-17 (c)). */
    SUPERSEDED,

    /**
     * The write handler reported `failed` and the failure was spoken once (D-6). A later
     * `confirm` runs the handler again only after a fresh driver answer that started after
     * [Proposal.failureReportedAtElapsedMs] (D-8).
     */
    FAILED,

    /** A v3 write proposal's handler completed (`done` or `already_done`). */
    DONE,

    /**
     * A v3 write proposal ran but the phone did not confirm the result (`outcome_unknown`); a
     * retry of `confirm` reuses the proposal's `op_key` with the same stored arguments (S74).
     */
    UNKNOWN,
}

/** Who created a v3 write proposal: the driver's own request or an app-offered question (D-8). */
enum class ProposalOrigin {
    /** Staged from a driver turn's tool call. */
    DRIVER,

    /** Created by the app (for example a running-late offer) and delivered as a SYSTEM turn. */
    APP_OFFER,
}

/** How the driver gave the answer `confirm` carries (D-5). */
enum class AnswerOrigin {
    /** A spoken answer: measured against the question's listening window. */
    VOICE,

    /** A typed answer: no listening-window limit, only the proposal's own lifetime. */
    TYPED,
}

/**
 * When the driver's answer started, on the gate's monotonic clock (D-5): the start of the voice
 * utterance, or the start of the typed turn. The listening window is judged against this instant,
 * not against when `confirm` happens to run.
 *
 * @property startedAtElapsedMs the answer start in gate-clock milliseconds; null when unknown.
 */
data class AnswerEvidence(
    val origin: AnswerOrigin,
    val startedAtElapsedMs: Long? = null,
)

/**
 * True while the proposal still waits for its outcome or a retry: open, sending its background
 * write, waiting for an `outcome_unknown` retry, a `CONFIRMED` proposal whose handler has not
 * settled yet, or a `FAILED` write that may still be retried after a fresh driver answer.
 */
val Proposal.isUnresolved: Boolean
    get() = isOpen ||
        state == ProposalState.UNKNOWN ||
        state == ProposalState.CONFIRMED ||
        state == ProposalState.SENDING ||
        state == ProposalState.FAILED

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
    /**
     * When the turn's spoken question finished playing, in gate clock milliseconds (D-5): the
     * answer window [listeningWindowEndMs] counts from this instant. Null until the question's
     * speech drained; a typed answer does not need it.
     */
    val questionFinishedAtElapsedMs: Long? = null,
    /**
     * When the failed write was reported to the driver, in gate clock milliseconds (D-8): a retry
     * after `failed` needs a fresh answer that started after this instant.
     */
    val failureReportedAtElapsedMs: Long? = null,
    /** Who created the proposal (D-8); app offers never replace a driver's open proposal. */
    val origin: ProposalOrigin = ProposalOrigin.DRIVER,
    /**
     * Provenance of the proposal's summary and lifecycle event lines (D-9): the phone-content
     * mark of the write's payload (for example a calendar write quoting an event title or
     * place is [ContentOrigin.PHONE], app-generated lifecycle state that never taints the
     * driver's confirmation turn). The framework default is [ContentOrigin.CAR].
     */
    val contentOrigin: ContentOrigin = ContentOrigin.CAR,
) {
    /**
     * True while the proposal is still open: staged (not presented) or shown and unanswered -
     * not confirmed, sending, cancelled, expired, superseded, failed, done or waiting for an
     * `outcome_unknown` retry.
     */
    val isOpen: Boolean get() = state == ProposalState.STAGED || state == ProposalState.SHOWN

    /**
     * True when this proposal may allow its action in a later turn through the v2 proposal rule: a
     * confirmation (a tap, or a voice confirmation without a shown card), or a shown card that is
     * still open. A staged, sending, cancelled, expired, superseded, failed, done or unknown
     * proposal never allows anything: an unanswered or expired card no longer authorizes a later
     * model retry (BUG-021 item 3).
     */
    val allowsLater: Boolean
        get() = when (state) {
            ProposalState.CONFIRMED -> true
            ProposalState.SHOWN -> shownAtMs != null
            ProposalState.STAGED, ProposalState.SENDING, ProposalState.CANCELLED,
            ProposalState.EXPIRED, ProposalState.SUPERSEDED, ProposalState.FAILED,
            ProposalState.DONE, ProposalState.UNKNOWN -> false
        }

    /**
     * Timestamp the v2 confirmation window counts from: the card becoming visible, or the voice
     * confirmation when no card was shown. Null while the proposal cannot allow the action:
     * staged, sending, cancelled, expired (BUG-021 item 3), superseded, failed, done or unknown.
     */
    val windowStartMs: Long?
        get() = when (state) {
            ProposalState.STAGED, ProposalState.SENDING, ProposalState.CANCELLED,
            ProposalState.EXPIRED, ProposalState.SUPERSEDED, ProposalState.FAILED,
            ProposalState.DONE, ProposalState.UNKNOWN -> null
            else -> shownAtMs ?: closedAtMs ?: stagedAtMs
        }
}
