package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.PhoneContentKind
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject

/** Refusal reasons of `confirm` (AV-17, Appendix A, Section 4.10 item 2). */
enum class ProposalRefusal(val wire: String) {
    /** No registered proposal has the ref, the turn is not a driver turn, or it was not presented in the preceding turn inside the listening window. */
    NOT_PRESENTED("not_presented"),

    /** A newer proposal was presented, so this one can no longer be confirmed (AV-17 (c)). */
    SUPERSEDED("superseded"),

    /** The confirming turn contains untrusted text (AV-17 (b), S69). */
    TAINTED("tainted"),

    /** The proposal is older than its 5-minute expiry or was expired with its card (AV-17 (e)). */
    EXPIRED("expired"),

    /** The driver cancelled the proposal. */
    CANCELLED("cancelled"),

    /** The write failed or no handler is installed for its kind. */
    FAILED("failed"),

    /** An earlier write failed and the driver has not confirmed again since that failure (D-8). */
    NOT_CONFIRMED("not_confirmed"),
}

/** Result of checking whether `confirm{proposal}` may run (AV-17). */
sealed interface ConfirmDecision {
    /** AV-17 (a)-(e) hold: the proposal may run now. */
    data class Ready(val proposal: Proposal) : ConfirmDecision

    /** The proposal already completed (or its write was replayed): the result is `already_done`. */
    data class AlreadyDone(val proposal: Proposal) : ConfirmDecision

    /**
     * The write was already confirmed and runs in its background job (D-6): the same write must
     * not start twice, so `confirm` returns `pending` without running the handler again.
     */
    data class Pending(val proposal: Proposal) : ConfirmDecision

    /** The proposal cannot run; [reason] is the wire failure status. */
    data class Refused(val reason: ProposalRefusal) : ConfirmDecision
}

/** Outcome of running a confirmed v3 write proposal's handler (Section 4.10 item 2). */
enum class ProposalOutcome(val wire: String) {
    DONE("done"),
    ALREADY_DONE("already_done"),
    OUTCOME_UNKNOWN("outcome_unknown"),
    FAILED("failed"),
}

/** Result of an app-offered v3 write proposal ([ProposalRegistry.offerFromApp], D-8). */
sealed interface AppOfferResult {
    /** No driver question was waiting: the offer is registered and may be delivered. */
    data class Presented(val proposal: Proposal) : AppOfferResult

    /** A proposal was waiting for the driver's answer: the offer waits and is not presented. */
    data object Queued : AppOfferResult
}

/**
 * Result of one [ProposalHandler.execute]. [hint] is the model-facing hint of a failed or
 * uncertain write; null uses the default hint of the outcome.
 */
data class ProposalExecutionResult(val outcome: ProposalOutcome, val hint: String? = null) {
    companion object {
        /** A write that completed. */
        fun done(hint: String? = null): ProposalExecutionResult = ProposalExecutionResult(ProposalOutcome.DONE, hint)

        /** A write the phone reported as already applied for the same `op_key` (S74). */
        fun alreadyDone(hint: String? = null): ProposalExecutionResult =
            ProposalExecutionResult(ProposalOutcome.ALREADY_DONE, hint)

        /** A write whose outcome is unknown (a timeout): the proposal stays retryable with its `op_key`. */
        fun outcomeUnknown(hint: String? = null): ProposalExecutionResult =
            ProposalExecutionResult(ProposalOutcome.OUTCOME_UNKNOWN, hint)

        /** A write that did not happen. */
        fun failed(hint: String? = null): ProposalExecutionResult = ProposalExecutionResult(ProposalOutcome.FAILED, hint)
    }
}

/**
 * Executes one confirmed v3 write proposal (Section 4.10 item 2). Each write capability
 * (`calendar_change`, `reminders`, `send_message`) contributes a handler for its kind to the
 * Hilt `Set<ProposalHandler>` multibinding. The handler sends the write with
 * [Proposal.opKey] as its idempotency key and [Proposal.normalizedArguments] as its parameters;
 * a timeout returns [ProposalExecutionResult.outcomeUnknown], a replayed write
 * [ProposalExecutionResult.alreadyDone].
 *
 * The handler runs in its own app-scoped job ([WriteRunner], D-6), so it outlives the 8-second
 * `confirm` tool call: `confirm` returns `pending` when the handler has not settled in time and
 * the app speaks/reports the real result later. On [ProposalOutcome.DONE] the handler speaks the
 * confirmation itself through the Stage's app-phrase path (AV-14, Section 4.10 item 9); failure
 * and [ProposalOutcome.OUTCOME_UNKNOWN] are spoken once by the runner.
 */
interface ProposalHandler {
    /** The v3 write kind this handler executes. */
    val kind: SensitiveActionKind

    /** Runs the write; a failed write returns [ProposalExecutionResult.failed] instead of throwing. */
    suspend fun execute(proposal: Proposal): ProposalExecutionResult
}

/** The installed [ProposalHandler]s of the confirmed v3 write proposals, looked up by kind. */
class ProposalHandlers(private val handlers: Set<@JvmSuppressWildcards ProposalHandler> = emptySet()) {
    /** The handler for [kind], or null when no write capability is installed for it. */
    fun handlerFor(kind: SensitiveActionKind): ProposalHandler? = handlers.firstOrNull { it.kind == kind }

    companion object {
        /** No handlers: used by detached harnesses and before any write capability is installed. */
        val EMPTY: ProposalHandlers = ProposalHandlers()
    }
}

/**
 * Content origin of a v3 proposal derived from its action and model-facing payload (D-9): a
 * message write names a phone contact, a calendar write quotes an event title, place or calendar
 * label, and a reminder write may quote a place or contact label or live in the phone calendar.
 * Those carry the phone-content mark (never persisted, cleared on switch-off, phrases marked).
 * It stays [ContentOrigin.PHONE] rather than [ContentOrigin.THIRD_PARTY] because the lifecycle
 * line is app-generated state (text written by others is left out of it) and must not taint the
 * driver's confirmation turn; every other proposal stays car-originated.
 */
internal fun proposalContentOrigin(
    action: SensitiveActionKind,
    summary: String?,
    argumentsJson: String?,
): ContentOrigin {
    val quotesPhoneData = when (action) {
        SensitiveActionKind.MESSAGE_WRITE -> true
        SensitiveActionKind.CALENDAR_WRITE -> hasCalendarWritePayload(summary, argumentsJson)
        SensitiveActionKind.REMINDER_WRITE -> hasPhoneReminderPayload(summary, argumentsJson)
        else -> false
    }
    return if (quotesPhoneData) ContentOrigin.PHONE else ContentOrigin.CAR
}

/**
 * The phone capability a v3 proposal's phone content belongs to, or null when the action never
 * carries any. Only meaningful for a proposal whose origin is phone content.
 */
internal fun proposalPhoneContentKind(action: SensitiveActionKind): PhoneContentKind? = when (action) {
    SensitiveActionKind.CALENDAR_WRITE, SensitiveActionKind.REMINDER_WRITE -> PhoneContentKind.CALENDAR
    SensitiveActionKind.MESSAGE_WRITE -> PhoneContentKind.MESSAGES
    else -> null
}

private fun hasPhoneReminderPayload(summary: String?, argumentsJson: String?): Boolean =
    summary?.contains(" in the phone calendar") == true || parseArguments(argumentsJson)?.has("label") == true

internal fun parseArguments(argumentsJson: String?): JSONObject? =
    argumentsJson?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }

private fun hasCalendarWritePayload(summary: String?, argumentsJson: String?): Boolean {
    if (!summary.isNullOrBlank() && summary.contains(", calendar ")) return true
    val args = parseArguments(argumentsJson) ?: return false
    return args.has("calendar") || args.has("title") || args.has("location")
}

/** Creates the 128-bit idempotency key of a write: base64url without padding (LP.6). */
internal fun generateOpKey(): String {
    val bytes = ByteArray(OP_KEY_BYTES)
    OP_KEY_RANDOM.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * Per-conversation index of the `x<n>` proposal refs over [SensitiveActionGate]'s records
 * (AV-17, Section 4.10 item 2). It is not a second store: every lifecycle change writes the
 * proposal back into the gate's record list, so [SensitiveActionGate.proposals] stays the single
 * source of truth and a new conversation (a fresh gate or [clear]) starts its refs at `x1`.
 *
 * Lifecycle of a v3 write proposal (D-5, D-6, D-8):
 * 1. the write tool calls [SensitiveActionGate.check] (VOICE, TYPED or CARD_ACTION turn), which
 *    stages the proposal with a fresh `op_key`;
 * 2. the tool calls [register], which assigns the ref `x<n>`, stores the summary and normalized
 *    arguments and marks the proposal `SHOWN` in its turn. Registering alone supersedes nothing:
 *    a new question replaces an older one only when it is asked ([onQuestionPresented], called
 *    when the confirmation card appears or the question's speech is presented); an app-created
 *    proposal (origin [ProposalOrigin.APP_OFFER]) is registered by [offerFromApp], which leaves
 *    the offer waiting while any earlier proposal is still open;
 * 3. the question finishes playing: the bridge calls [onQuestionFinished] with the speech-drain
 *    instant, which starts the answer window at the question's end (D-5, AV-17 (d)) and keeps
 *    the longer of that window and any window the Stage planned; an app-created proposal is
 *    re-anchored to its delivered SYSTEM turn with [anchorPresentation];
 * 4. the driver answers: `confirm{proposal}` runs [beginConfirm] with the [AnswerEvidence] (when
 *    the voice utterance or the typed turn started) and then the handler in a background job.
 *    A spoken answer must have started inside the listening window; a typed answer has no
 *    15-second limit, only the proposal's expiry. An accepted `confirm` or card tap moves the
 *    proposal to `SENDING` ([confirmByTap]);
 * 5. [settle] records the handler's outcome: `DONE`, `UNKNOWN` (a retry reuses the `op_key`), or
 *    `FAILED` (reported once; a later `confirm` runs again only after a fresh driver answer that
 *    started after the failure was reported). A cancellation or expiry of the card calls
 *    [SensitiveActionGate.cancel] / [expire].
 *
 * Appendix B event lines (`confirmed by tap`, `cancelled`, `expired`, `superseded`) go to the
 * gate's proposal event sink ([SensitiveActionGate.setProposalEventSink]); methods collect them
 * under the gate monitor and emit them after releasing it.
 */
@Suppress("TooManyFunctions") // the proposal lifecycle: offer, register, present, finish, evaluate, confirm, settle, cancel
class ProposalRegistry internal constructor(private val gate: SensitiveActionGate) {
    private val refs = LinkedHashMap<String, String>()
    private var nextRef = 1

    /** Ids of proposals whose handler is running right now (a `confirm` or a card tap). */
    private val inFlight = HashSet<String>()

    /** Ids of v3 proposals whose `presentedTurnId` was anchored to their delivered SYSTEM turn. */
    private val anchoredPresentations = HashSet<String>()

    /** Latest answer window end a proposal can reach, by proposal id. */
    private val answerDeadlines = HashMap<String, Long>()

    /**
     * Registers a staged v3 write [proposal] for presentation in its own turn: assigns the ref
     * `x<n>` (stable once assigned), stores [summary] and the normalized [arguments], marks it
     * `SHOWN` and presented in its turn, and sets a provisional 5-minute expiry from [atMs].
     * Registering does not supersede older proposals (D-8: supersession happens only when the
     * new question is presented, see [onQuestionPresented]); the proposal's [Proposal.origin] is
     * kept. When [listeningWindowEndMs] is given it is the initial window end; otherwise the
     * window stays null until the question's speech drains ([onQuestionFinished]). An app-created
     * proposal is anchored to its delivered turn with [anchorPresentation], which refreshes the
     * expiry from the first presentation (AV-17 (e)). The `op_key` was created when the gate
     * staged the proposal and is kept as is. Returns the updated proposal, or null when
     * [proposal] is no longer a record of the gate.
     */
    fun register(
        proposal: Proposal,
        summary: String,
        arguments: String,
        atMs: Long = gate.nowMs(),
        listeningWindowEndMs: Long? = null,
    ): Proposal? = synchronized(gate) {
        registerLocked(proposal, summary, arguments, atMs, listeningWindowEndMs)
    }

    /**
     * Offers an app-created v3 write [proposal] (already staged by [SensitiveActionGate.check])
     * as a question the app wants to ask, for example a running-late prompt (D-8).
     *
     * An app offer never replaces the driver's open question: while any other proposal is open
     * and waiting for an answer, this returns [AppOfferResult.Queued] and registers nothing, so
     * the caller can offer it again later. Otherwise the proposal becomes an
     * [ProposalOrigin.APP_OFFER] and is registered like [register] (no supersession yet; when it
     * is presented, [onQuestionPresented] supersedes older presented unresolved proposals and
     * disarms open v2 confirmations so a later "ja" cannot answer the wrong one). Returns the registered
     * proposal or [AppOfferResult.Queued].
     */
    fun offerFromApp(
        proposal: Proposal,
        summary: String,
        arguments: String,
        atMs: Long = gate.nowMs(),
        listeningWindowEndMs: Long? = null,
    ): AppOfferResult = synchronized(gate) {
        val index = gate.records.indexOfFirst { it.id == proposal.id }
        if (index < 0) return@synchronized AppOfferResult.Queued
        if (hasOpenQuestionLocked(exceptId = proposal.id, atMs = atMs)) return@synchronized AppOfferResult.Queued
        val offered = gate.records[index].copy(origin = ProposalOrigin.APP_OFFER)
        gate.records[index] = offered
        val registered = registerLocked(offered, summary, arguments, atMs, listeningWindowEndMs)
            ?: return@synchronized AppOfferResult.Queued
        AppOfferResult.Presented(registered)
    }

    /**
     * A registered v3 proposal's question was presented to the driver: its confirmation card
     * appeared on screen (AV-17, D-8) or the spoken question was delivered (cards off, or a
     * SYSTEM question). This is the sole supersession point: every older presented unresolved v3
     * proposal (one with a ref) is marked `SUPERSEDED` with its Appendix B line, so a new
     * question replaces an old one only once it is asked; a proposal that was never presented
     * (an app offer left queued by [offerFromApp]) is not touched and keeps waiting (D-8). When
     * the presented proposal is an app offer
     * ([ProposalOrigin.APP_OFFER]), older open v2 confirmations are also cancelled so a later
     * "ja" cannot answer the wrong confirmation (HAR-16). Idempotent: a proposal that is not the
     * latest unresolved proposal or is no longer `SHOWN` changes nothing. Returns the presented
     * proposal, or null when [ref] is unknown or not shown.
     */
    fun onQuestionPresented(ref: String, atMs: Long = gate.nowMs()): Proposal? {
        val lines = ArrayList<ProposalEvent>()
        val presented = synchronized(gate) { presentQuestionLocked(ref, atMs, lines) }
        lines.forEach { gate.emitProposalEvent(it.text, it.origin, it.phoneKind) }
        return presented
    }

    /**
     * A SYSTEM turn asked the driver a question that carries no v3 write proposal: every older
     * presented unresolved v3 proposal (one with a ref) is superseded (with its Appendix B line)
     * and every older open v2 confirmation is cancelled, so a later "ja" cannot answer the wrong
     * question (HAR-16). A never-presented proposal such as an app offer still queued for an
     * earlier open question is left waiting rather than superseded (D-8). Never touches the
     * question's own proposal; callers presenting a proposal call [onQuestionPresented] instead.
     */
    fun onSystemQuestionPresented(atMs: Long = gate.nowMs()) {
        val lines = ArrayList<ProposalEvent>()
        synchronized(gate) {
            gate.supersedeUnresolvedV3Locked(keepId = "", atMs = atMs).forEach { superseded ->
                lines += proposalEvent(superseded, ProposalEventOutcome.SUPERSEDED)
            }
            gate.disarmOlderOpenConfirmationsLocked(keepId = "", atMs = atMs)
        }
        lines.forEach { gate.emitProposalEvent(it.text, it.origin, it.phoneKind) }
    }

    /**
     * The spoken question of the v3 proposal [ref] finished playing at [atElapsedMs] (on the
     * gate's monotonic clock): records the first finish instant as
     * [Proposal.questionFinishedAtElapsedMs] and starts the answer window there (D-5, AV-17 (d)):
     * [Proposal.listeningWindowEndMs] becomes the later of its current value and
     * [answerWindowMs] after the finish; pass the wait the driver's settings give a question
     * ([AssistantBudgets.answerWindowMs]). A later call cannot move the finish instant or shorten
     * the window. Ignored for a proposal that is no longer `SHOWN` (already confirmed, cancelled
     * or settled). Returns the updated proposal, or null when [ref] is unknown.
     */
    fun onQuestionFinished(
        ref: String,
        atElapsedMs: Long = gate.nowMs(),
        answerWindowMs: Long = AssistantBudgets.QUESTION_LISTEN_MS,
    ): Proposal? = synchronized(gate) {
        val proposal = byRefLocked(ref) ?: return@synchronized null
        if (proposal.state != ProposalState.SHOWN) return@synchronized proposal
        val finished = proposal.questionFinishedAtElapsedMs ?: atElapsedMs
        val windowEnd = maxOf(
            proposal.listeningWindowEndMs ?: Long.MIN_VALUE,
            finished + answerWindowMs,
        )
        val updated = proposal.copy(
            questionFinishedAtElapsedMs = finished,
            listeningWindowEndMs = windowEnd,
        )
        if (updated == proposal) proposal else replaceLocked(updated)
    }

    /**
     * Keeps the latest unresolved `SHOWN` v3 proposal [ref] answerable for a microphone window
     * that was opened or restarted at [atMs] (gate monotonic clock) with [windowMs] left. The
     * window end only grows, and never past [ANSWER_WAIT_CAP_FACTOR] times the [windowMs] of the
     * first call, counted from the moment the question was heard. A proposal whose window never
     * started is left alone; the 5-minute expiry still bounds the answer. Returns the proposal,
     * or null when it cannot take a window.
     */
    fun extendAnswerWindow(ref: String, atMs: Long, windowMs: Long): Proposal? = synchronized(gate) {
        val proposal = byRefLocked(ref)?.takeIf { it.state == ProposalState.SHOWN } ?: return@synchronized null
        if (latestUnresolvedLocked()?.id != proposal.id) return@synchronized null
        val currentEnd = proposal.listeningWindowEndMs ?: return@synchronized null
        val heardAt = proposal.questionFinishedAtElapsedMs ?: atMs
        val deadline = answerDeadlines.getOrPut(proposal.id) { heardAt + ANSWER_WAIT_CAP_FACTOR * windowMs }
        val windowEnd = minOf(atMs + windowMs, deadline)
        if (windowEnd <= currentEnd) return@synchronized proposal
        replaceLocked(proposal.copy(listeningWindowEndMs = windowEnd))
    }

    /**
     * Ends the answer window of every `SHOWN` v3 proposal before [atMs], because the voice
     * session it was asked in is over: a spoken answer of a later session is refused. The
     * proposals stay open, so their card buttons and a typed answer keep working.
     */
    fun closeAnswerWindows(atMs: Long = gate.nowMs()) {
        synchronized(gate) {
            val asked = gate.records.filter {
                it.action.isV3Write && it.ref != null && it.state == ProposalState.SHOWN
            }
            asked.forEach { proposal ->
                val windowEnd = minOf(proposal.listeningWindowEndMs ?: Long.MAX_VALUE, atMs - 1)
                answerDeadlines[proposal.id] = windowEnd
                replaceLocked(proposal.copy(listeningWindowEndMs = windowEnd))
            }
        }
    }

    /**
     * Anchors the presentation of the latest unresolved `SHOWN` v3 proposal [ref] to the turn
     * that actually delivered it (Section 4.8.5, AV-17 (d)): an app-created proposal is
     * registered before its SYSTEM turn exists, so its provisional turn id and listening window
     * are replaced by the delivered turn's. The first call overwrites `presentedTurnId` with
     * [presentedTurnId], sets `shownAtMs` to [atMs] and refreshes the 5-minute expiry from [atMs]
     * (never shortened, AV-17 (e)); later calls keep the anchored turn id and only extend the
     * listening window. The window only ever grows (`max(current, listeningWindowEndMs)`); the
     * state is unchanged and no Appendix B line is emitted, so [evaluateConfirm] still applies
     * every AV-17 rule.
     *
     * Returns the updated proposal, or null when [ref] is unknown, is not `SHOWN`, is no longer
     * the latest unresolved v3 proposal, or already expired at [atMs].
     */
    fun anchorPresentation(
        ref: String,
        presentedTurnId: Long,
        listeningWindowEndMs: Long,
        atMs: Long = gate.nowMs(),
    ): Proposal? = synchronized(gate) {
        val proposal = byRefLocked(ref) ?: return@synchronized null
        if (proposal.state != ProposalState.SHOWN) return@synchronized null
        if (latestUnresolvedLocked()?.id != proposal.id) return@synchronized null
        val expiresAt = proposal.expiresAtMs
        if (expiresAt != null && atMs > expiresAt) return@synchronized null
        val firstAnchor = anchoredPresentations.add(proposal.id)
        val anchored = proposal.copy(
            presentedTurnId = if (firstAnchor) presentedTurnId else proposal.presentedTurnId,
            shownAtMs = proposal.shownAtMs ?: atMs,
            listeningWindowEndMs = maxOf(proposal.listeningWindowEndMs ?: Long.MIN_VALUE, listeningWindowEndMs),
            expiresAtMs = if (firstAnchor) {
                maxOf(proposal.expiresAtMs ?: Long.MIN_VALUE, atMs + PROPOSAL_TTL_MS)
            } else {
                proposal.expiresAtMs
            },
        )
        if (anchored == proposal) proposal else replaceLocked(anchored)
    }

    /**
     * Closes the `SHOWN` v3 proposal [ref] as `CANCELLED` without an Appendix B event line: used
     * when an app-created proposal's question window never opened, so a later `confirm` can no
     * longer pass (AV-17 (d)). A proposal already confirmed, done or otherwise settled is left
     * unchanged. Returns the updated proposal, or null when [ref] is unknown or not `SHOWN`.
     */
    fun abandonShown(ref: String, atMs: Long = gate.nowMs()): Proposal? = synchronized(gate) {
        val proposal = byRefLocked(ref)?.takeIf { it.state == ProposalState.SHOWN } ?: return@synchronized null
        anchoredPresentations -= proposal.id
        replaceLocked(proposal.copy(state = ProposalState.CANCELLED, closedAtMs = atMs))
    }

    /** The proposal indexed under [ref], or null when no proposal of this conversation has it. */
    fun byRef(ref: String): Proposal? = synchronized(gate) { byRefLocked(ref) }

    /**
     * The latest unresolved presented v3 write proposal: registered and open, sending its
     * background write, waiting for a retry after `outcome_unknown`, a `CONFIRMED` proposal whose
     * handler has not settled, or a `FAILED` write that may be retried after a fresh answer.
     */
    fun latestUnresolved(): Proposal? = synchronized(gate) { latestUnresolvedLocked() }

    /**
     * Cancels the registered proposal [ref] (the driver cancelled or the card was dismissed):
     * marks it `CANCELLED`, emits its Appendix B `cancelled` line and returns the updated
     * proposal, or null when no open proposal has that ref.
     */
    fun cancel(ref: String, atMs: Long = gate.nowMs()): Proposal? {
        val lines = ArrayList<ProposalEvent>()
        val cancelled = synchronized(gate) {
            val proposal = byRefLocked(ref)?.takeIf { it.isOpen } ?: return null
            val updated = replaceLocked(proposal.copy(state = ProposalState.CANCELLED, closedAtMs = atMs))
            lines += proposalEvent(updated, ProposalEventOutcome.CANCELLED)
            updated
        }
        lines.forEach { gate.emitProposalEvent(it.text, it.origin, it.phoneKind) }
        return cancelled
    }

    /**
     * Emits one Appendix B proposal event [line] with its content [origin] (and [phoneKind]
     * when known) to the conversation's event sink; returns true when a sink consumed it. A
     * caller with its own event log (the card tap handler) records the line there when this
     * returns false.
     */
    fun emitEvent(
        line: String,
        origin: ContentOrigin = ContentOrigin.CAR,
        phoneKind: PhoneContentKind? = null,
    ): Boolean = gate.emitProposalEvent(line, origin, phoneKind)

    /**
     * Checks AV-17 (a)-(e) for `confirm{[ref]}` in a turn of [origin] with numeric id
     * [currentTurnId] without confirming the proposal (a dry run; [beginConfirm] is the path
     * `confirm` uses). Equivalent to [evaluateConfirm] with an [AnswerEvidence] whose origin is
     * derived from [origin] and whose start is [atMs]; use the [AnswerEvidence] overload to judge
     * when the driver's answer actually started (D-5).
     */
    fun evaluateConfirm(
        ref: String,
        origin: ActionOrigin,
        currentTurnId: Long,
        tainted: Boolean,
        atMs: Long = gate.nowMs(),
    ): ConfirmDecision {
        if (!origin.canConfirmProposal) return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        return evaluateConfirm(ref, evidenceFrom(origin, atMs), currentTurnId, tainted, atMs)
    }

    /**
     * Checks AV-17 (a)-(e) for `confirm{[ref]}` without confirming the proposal. An expired
     * proposal is still marked `EXPIRED` with its Appendix B line. (a) only a driver's answer
     * (voice or typed) confirms; (b) a tainted turn is refused with `tainted`; (e) a cancelled,
     * superseded or expired (over 5 minutes) proposal is refused with its status; (c) the
     * proposal must be the latest unresolved presented proposal; (d) it must have been presented
     * in the immediately preceding turn ([currentTurnId] - 1), and a [AnswerOrigin.VOICE] answer
     * must have started at or before [Proposal.listeningWindowEndMs] (D-5: the window starts when
     * the question finished playing; a typed answer has no 15-second limit and is bounded only
     * by the proposal's expiry). A proposal waiting for a retry after `outcome_unknown` is ready
     * again with the same `op_key` while it is the latest unresolved proposal; a `FAILED` write is
     * ready again only when [answer] started after the failure was reported (D-8). A proposal
     * whose write is already running answers [ConfirmDecision.Pending]; one that completed
     * answers [ConfirmDecision.AlreadyDone].
     */
    fun evaluateConfirm(
        ref: String,
        answer: AnswerEvidence,
        currentTurnId: Long,
        tainted: Boolean,
        atMs: Long = gate.nowMs(),
    ): ConfirmDecision {
        val lines = ArrayList<ProposalEvent>()
        val request = ConfirmRequest(ref, answer, currentTurnId, tainted, atMs)
        val decision = synchronized(gate) {
            evaluateLocked(request, lines)
        }
        lines.forEach { gate.emitProposalEvent(it.text, it.origin, it.phoneKind) }
        return decision
    }

    /**
     * Atomically applies AV-17 (a)-(e) to `confirm{[ref]}` with [answer] and, when the proposal
     * may run, marks it `SENDING` (with the acceptance instant as its close) before the gate
     * monitor is released, so a concurrent cancel, expiry, supersede or card tap can no longer
     * take the proposal away from the handler that is about to run. An `outcome_unknown` retry or
     * a retry after a failed write (fresh answer, D-8) also moves back to `SENDING` with the same
     * `op_key`. Use this instead of [evaluateConfirm] before running a handler.
     */
    fun beginConfirm(
        ref: String,
        answer: AnswerEvidence,
        currentTurnId: Long,
        tainted: Boolean,
        atMs: Long = gate.nowMs(),
    ): ConfirmDecision {
        val lines = ArrayList<ProposalEvent>()
        val request = ConfirmRequest(ref, answer, currentTurnId, tainted, atMs)
        val decision = synchronized(gate) {
            val result = evaluateLocked(request, lines)
            if (result is ConfirmDecision.Ready) {
                val accepted = replaceLocked(
                    result.proposal.copy(
                        state = ProposalState.SENDING,
                        closedAtMs = result.proposal.closedAtMs ?: atMs,
                    ),
                )
                inFlight += accepted.id
                ConfirmDecision.Ready(accepted)
            } else {
                result
            }
        }
        lines.forEach { gate.emitProposalEvent(it.text, it.origin, it.phoneKind) }
        return decision
    }

    /**
     * Confirms the open proposal [proposalId] on a tap of its confirmation card's primary button
     * (AV-17, CARD_ACTION): marks it `SENDING` and returns it, or null when the gate has no open
     * proposal with that id. The tap reuses the staged `op_key`; it bypasses the listening-window
     * and preceding-turn rules because the driver tapped this card, but not the 5-minute expiry
     * (AV-17 (e)): a tap after [Proposal.expiresAtMs] is ignored like a tap on a closed card, even
     * when a paused card countdown left the card visible. The tap's write runs in its own
     * background job ([WriteRunner], D-6) and settles through [settle].
     */
    fun confirmByTap(proposalId: String, atMs: Long = gate.nowMs()): Proposal? {
        synchronized(gate) {
            val index = gate.records.indexOfFirst { it.id == proposalId && it.isOpen }
            if (index < 0) return null
            val current = gate.records[index]
            val expiresAt = current.expiresAtMs
            if (expiresAt != null && atMs > expiresAt) return null
            val confirmed = current.copy(state = ProposalState.SENDING, closedAtMs = atMs)
            gate.records[index] = confirmed
            inFlight += confirmed.id
            return confirmed
        }
    }

    /**
     * Records the handler [outcome] of the confirmed proposal [proposalId]: `DONE` and
     * `ALREADY_DONE` close it as `DONE`; `OUTCOME_UNKNOWN` moves it to `UNKNOWN` so a retry
     * reuses its `op_key`; `FAILED` moves it to `FAILED` and stamps
     * [Proposal.failureReportedAtElapsedMs] with [atMs], so a later retry needs a fresh driver
     * answer that started after the failure was reported (D-8). A proposal superseded while its
     * handler ran stays `SUPERSEDED` for `OUTCOME_UNKNOWN` and `FAILED`, so it can never become
     * confirmable again (AV-17 (c)). Releases the in-flight marker. Returns the updated
     * proposal, or null when it is unknown.
     */
    fun settle(proposalId: String, outcome: ProposalOutcome, atMs: Long = gate.nowMs()): Proposal? {
        synchronized(gate) {
            inFlight -= proposalId
            val index = gate.records.indexOfFirst { it.id == proposalId }
            if (index < 0) return null
            val current = gate.records[index]
            // A superseded write stays superseded when a newer proposal was presented while it ran.
            val keepSuperseded = outcome == ProposalOutcome.FAILED || outcome == ProposalOutcome.OUTCOME_UNKNOWN
            if (keepSuperseded && current.state == ProposalState.SUPERSEDED) {
                return current
            }
            val state = when (outcome) {
                ProposalOutcome.DONE, ProposalOutcome.ALREADY_DONE -> ProposalState.DONE
                ProposalOutcome.OUTCOME_UNKNOWN -> ProposalState.UNKNOWN
                ProposalOutcome.FAILED -> ProposalState.FAILED
            }
            val failureReportedAt = if (outcome == ProposalOutcome.FAILED) {
                maxOf(current.failureReportedAtElapsedMs ?: Long.MIN_VALUE, atMs)
            } else {
                current.failureReportedAtElapsedMs
            }
            val settled = current.copy(
                state = state,
                closedAtMs = atMs,
                failureReportedAtElapsedMs = failureReportedAt,
            )
            gate.records[index] = settled
            return settled
        }
    }

    /**
     * Closes the proposal [proposalId] as `CANCELLED` without an Appendix B event line: used
     * when a tap or `confirm` accepted it but it cannot run (no live conversation or no
     * installed handler for its kind), so it is never confirmable again. Releases the in-flight
     * marker. Returns the updated proposal, or null when it is unknown.
     */
    fun abandon(proposalId: String, atMs: Long = gate.nowMs()): Proposal? {
        synchronized(gate) {
            inFlight -= proposalId
            val index = gate.records.indexOfFirst { it.id == proposalId }
            if (index < 0) return null
            val current = gate.records[index]
            if (current.state in TERMINAL_STATES) return current
            val closed = current.copy(state = ProposalState.CANCELLED, closedAtMs = atMs)
            gate.records[index] = closed
            return closed
        }
    }

    /** Drops every ref; called by [SensitiveActionGate.clear] when the conversation ends. */
    internal fun clear() {
        synchronized(gate) {
            refs.clear()
            nextRef = 1
            inFlight.clear()
            anchoredPresentations.clear()
            answerDeadlines.clear()
        }
    }

    private fun registerLocked(
        proposal: Proposal,
        summary: String,
        arguments: String,
        atMs: Long,
        listeningWindowEndMs: Long?,
    ): Proposal? {
        val index = gate.records.indexOfFirst { it.id == proposal.id }
        if (index < 0) return null
        val current = gate.records[index]
        if (!current.isOpen && current.state != ProposalState.UNKNOWN) return null
        val ref = refs.entries.firstOrNull { it.value == proposal.id }?.key ?: "x${nextRef++}"
        refs[ref] = proposal.id
        anchoredPresentations -= proposal.id
        answerDeadlines -= proposal.id
        val contentOrigin = current.contentOrigin.merge(
            proposalContentOrigin(proposal.action, summary, arguments),
        )
        val registered = current.copy(
            ref = ref,
            summary = summary,
            normalizedArguments = arguments,
            opKey = current.opKey,
            state = ProposalState.SHOWN,
            presentedTurnId = current.presentedTurnId ?: current.turnId,
            listeningWindowEndMs = current.listeningWindowEndMs ?: listeningWindowEndMs,
            expiresAtMs = current.expiresAtMs ?: (atMs + PROPOSAL_TTL_MS),
            contentOrigin = contentOrigin,
        )
        gate.records[index] = registered
        return registered
    }

    private fun presentQuestionLocked(
        ref: String,
        atMs: Long,
        lines: MutableList<ProposalEvent>,
    ): Proposal? {
        val proposal = byRefLocked(ref) ?: return null
        if (proposal.state != ProposalState.SHOWN) return null
        // Only the latest unresolved proposal can replace older ones; presenting an older
        // proposal after a newer was registered must not supersede the newer one (D-8).
        if (latestUnresolvedLocked()?.id != proposal.id) return proposal
        gate.supersedeUnresolvedV3Locked(keepId = proposal.id, atMs = atMs).forEach { superseded ->
            lines += proposalEvent(superseded, ProposalEventOutcome.SUPERSEDED)
        }
        if (proposal.origin == ProposalOrigin.APP_OFFER) {
            gate.disarmOlderOpenConfirmationsLocked(keepId = proposal.id, atMs = atMs)
        }
        return proposal
    }

    /**
     * True while another proposal still needs the driver: a question that can still be answered,
     * a write being sent, or a failed or unknown write the driver may still retry (D-8).
     */
    private fun hasOpenQuestionLocked(exceptId: String, atMs: Long): Boolean =
        gate.records.any { other -> other.id != exceptId && isAwaitingDriver(other, atMs) }

    private fun isAwaitingDriver(proposal: Proposal, atMs: Long): Boolean {
        val expired = proposal.expiresAtMs?.let { atMs > it } == true
        return when (proposal.state) {
            ProposalState.SENDING -> true
            ProposalState.UNKNOWN, ProposalState.FAILED -> !expired
            ProposalState.SHOWN -> proposal.ref == null || (!expired && isStillAsked(proposal, atMs))
            ProposalState.STAGED -> proposal.ref != null && !expired && isStillAsked(proposal, atMs)
            else -> false
        }
    }

    /** True while a v3 question is on screen, not yet spoken out, or inside its answer window. */
    private fun isStillAsked(proposal: Proposal, atMs: Long): Boolean {
        if (proposal.shownAtMs != null || proposal.questionFinishedAtElapsedMs == null) return true
        return proposal.listeningWindowEndMs?.let { atMs <= it } ?: true
    }

    /** The AV-17 inputs of one `confirm` check, grouped for [evaluateLocked]. */
    private data class ConfirmRequest(
        val ref: String,
        val answer: AnswerEvidence,
        val currentTurnId: Long,
        val tainted: Boolean,
        val atMs: Long,
    )

    private fun evaluateLocked(request: ConfirmRequest, lines: MutableList<ProposalEvent>): ConfirmDecision {
        val proposal = byRefLocked(request.ref) ?: return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        // (b) untrusted text in the turn blocks the confirmation (S69).
        if (request.tainted) return ConfirmDecision.Refused(ProposalRefusal.TAINTED)
        settledRefusal(proposal)?.let { return it }
        // (e) a proposal over its 5-minute expiry can no longer run. Expiry is judged at the
        // answer's start, not when the confirm tool runs (D-5): a driver who answered inside the
        // TTL keeps that confirmation even when a slow model invokes `confirm` after the TTL.
        val answeredAt = request.answer.startedAtElapsedMs ?: request.atMs
        if (expiryRefusal(proposal, answeredAt, lines)) return ConfirmDecision.Refused(ProposalRefusal.EXPIRED)
        // A handler that is already running (a concurrent confirm or card tap) must not run twice.
        if (proposal.id in inFlight) return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        return when (proposal.state) {
            ProposalState.UNKNOWN -> unknownRetryDecisionLocked(proposal, request.answer)
            ProposalState.CONFIRMED -> retryDecisionLocked(proposal)
            ProposalState.FAILED -> failedRetryDecisionLocked(proposal, request.answer)
            else -> presentationDecisionLocked(proposal, request)
        }
    }

    /** The refusal of a proposal that already reached a terminal state, or null while it can still run. */
    private fun settledRefusal(proposal: Proposal): ConfirmDecision? = when (proposal.state) {
        ProposalState.SUPERSEDED -> ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED)
        ProposalState.CANCELLED -> ConfirmDecision.Refused(ProposalRefusal.CANCELLED)
        ProposalState.EXPIRED -> ConfirmDecision.Refused(ProposalRefusal.EXPIRED)
        ProposalState.DONE -> ConfirmDecision.AlreadyDone(proposal)
        ProposalState.SENDING -> ConfirmDecision.Pending(proposal)
        ProposalState.STAGED, ProposalState.SHOWN, ProposalState.CONFIRMED, ProposalState.FAILED,
        ProposalState.UNKNOWN -> null
    }

    /**
     * A retry after `outcome_unknown` (S74), like one after a failure, needs a driver answer that
     * did not start before the write was reported; an earlier one was not about the retry.
     */
    private fun unknownRetryDecisionLocked(proposal: Proposal, answer: AnswerEvidence): ConfirmDecision {
        val startedAt = answer.startedAtElapsedMs
        val reportedAt = proposal.closedAtMs
        val isFreshAnswer = reportedAt == null || (startedAt != null && startedAt >= reportedAt)
        if (!isFreshAnswer) return ConfirmDecision.Refused(ProposalRefusal.NOT_CONFIRMED)
        return retryDecisionLocked(proposal)
    }

    /** A retry of an unknown or unsettled `CONFIRMED` write: same `op_key`, latest only. */
    private fun retryDecisionLocked(proposal: Proposal): ConfirmDecision {
        val latest = latestUnresolvedLocked()
        return if (latest == null || latest.id != proposal.id) {
            ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED)
        } else {
            ConfirmDecision.Ready(proposal)
        }
    }

    /**
     * A retry after a failed write (D-8): only a fresh driver answer that started after the
     * failure was reported may run the handler again, and only while this is the latest
     * unresolved proposal.
     */
    private fun failedRetryDecisionLocked(proposal: Proposal, answer: AnswerEvidence): ConfirmDecision {
        val latest = latestUnresolvedLocked()
        if (latest == null || latest.id != proposal.id) return ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED)
        val startedAt = answer.startedAtElapsedMs
        val failedAt = proposal.failureReportedAtElapsedMs
        if (startedAt == null || failedAt == null || startedAt <= failedAt) {
            return ConfirmDecision.Refused(ProposalRefusal.NOT_CONFIRMED)
        }
        return ConfirmDecision.Ready(proposal)
    }

    /** Marks [proposal] expired and records its Appendix B event when [atMs] passed its expiry. */
    private fun expiryRefusal(proposal: Proposal, atMs: Long, lines: MutableList<ProposalEvent>): Boolean {
        val expiresAt = proposal.expiresAtMs ?: return false
        if (atMs <= expiresAt) return false
        val expired = replaceLocked(proposal.copy(state = ProposalState.EXPIRED, closedAtMs = atMs))
        lines += proposalEvent(expired, ProposalEventOutcome.EXPIRED)
        return true
    }

    /**
     * Rules (c) and (d): [proposal] must be the latest unresolved presented proposal, presented in
     * the immediately preceding turn ([currentTurnId] - 1). A voice answer must have started at or
     * before the end of the listening window that followed the question (D-5); a typed answer has
     * no 15-second limit and is bounded only by the expiry checked before this.
     */
    private fun presentationDecisionLocked(proposal: Proposal, request: ConfirmRequest): ConfirmDecision {
        val latest = latestUnresolvedLocked()
        if (latest == null || latest.id != proposal.id) return ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED)
        val presentedTurn = proposal.presentedTurnId
        if (presentedTurn == null || presentedTurn != request.currentTurnId - 1) {
            return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        }
        if (request.answer.origin == AnswerOrigin.VOICE) {
            val windowEnd = proposal.listeningWindowEndMs ?: return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
            val startedAt = request.answer.startedAtElapsedMs ?: request.atMs
            if (startedAt > windowEnd) return ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED)
        }
        return ConfirmDecision.Ready(proposal)
    }

    private fun evidenceFrom(origin: ActionOrigin, atMs: Long): AnswerEvidence = AnswerEvidence(
        origin = if (origin == ActionOrigin.VOICE) AnswerOrigin.VOICE else AnswerOrigin.TYPED,
        startedAtElapsedMs = atMs,
    )

    private fun byRefLocked(ref: String): Proposal? =
        refs[ref]?.let { id -> gate.records.firstOrNull { it.id == id } }

    private fun latestUnresolvedLocked(): Proposal? =
        gate.records.lastOrNull { it.action.isV3Write && it.ref != null && it.isUnresolved }

    private fun replaceLocked(updated: Proposal): Proposal {
        val index = gate.records.indexOfFirst { it.id == updated.id }
        if (index >= 0) gate.records[index] = updated
        return updated
    }

    companion object {
        /** Lifetime of a presented v3 proposal (AV-17 (e)): 5 minutes. */
        const val PROPOSAL_TTL_MS = 300_000L

        /** How many times its answer window a question waits at most when noise restarts it. */
        const val ANSWER_WAIT_CAP_FACTOR = 2
    }
}

/** States a proposal cannot leave through [ProposalRegistry.abandon]. */
private val TERMINAL_STATES = setOf(
    ProposalState.CANCELLED,
    ProposalState.EXPIRED,
    ProposalState.SUPERSEDED,
    ProposalState.DONE,
)

/** Random bytes of an `op_key`: 128 bits (Section 4.3.4, LP.6). */
private const val OP_KEY_BYTES = 16

private val OP_KEY_RANDOM = SecureRandom()
