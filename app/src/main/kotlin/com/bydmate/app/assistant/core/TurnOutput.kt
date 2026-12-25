package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.CardStager
import com.bydmate.app.assistant.safety.Proposal

/** Overall outcome class of one turn. */
enum class TurnOutcome {
    /** The turn produced a final reply, or a tool result with `endsTurn` ended it. */
    COMPLETED,

    /** The turn ended with a [TurnOutput.failure] (deadline, round limit, loop guard or model error). */
    FAILED,

    /** The turn was cancelled cooperatively (barge-in, stop, new utterance, tap). */
    CANCELLED,
}

/** Where a surface requested in a turn anchors in the speech-screen timeline (Section 4.10). */
enum class SurfaceAnchor {
    /** At the first audio of the turn's final reply. */
    FINAL_REPLY,

    /** At the first audio of the next spoken message of the turn after the requesting response. */
    NEXT_MESSAGE,

    /** Once the speech queue drains. */
    TURN_END,
}

/** One surface action a turn asks the Stage to perform (Section 4.10). */
sealed interface SurfaceRequest {
    /** Where the action anchors in the speech-screen timeline. */
    val anchor: SurfaceAnchor

    /** Show [card] at [anchor]; [isDefault] marks a card from the end-of-turn default-card policy. */
    data class Show(
        val card: CardSpec,
        override val anchor: SurfaceAnchor,
        val isDefault: Boolean = false,
    ) : SurfaceRequest

    /** Close the visible card at [anchor] (`close_card`). */
    data class Close(override val anchor: SurfaceAnchor) : SurfaceRequest
}

/** What the Stage should do with the microphone once the turn's speech drains (Section 4.10). */
enum class ListeningHint {
    /** Close the mic once speech drains: a call started or the model ended the conversation. */
    CLOSE_AFTER_SPEECH,

    /** Keep listening as after a question: until a visible list or confirmation closes, or 15 s. */
    QUESTION,

    /** Standard follow-up listening from the `assistant_follow_up_sec` setting. */
    STATEMENT,
}

/**
 * The app announcement of a started call (Section 4.9): "Calling {name}", plus the number label
 * when the callee has several numbers.
 */
data class CallAnnouncement(val name: String, val numberLabel: String? = null)

/**
 * One tool call of a turn as committed to history: an executed outcome, an executor `skipped`
 * outcome, or a synthetic `cancelled` outcome for a call that did not run (AV-07).
 */
data class TurnToolOutcome(
    val callId: String,
    val name: String,
    val argumentsJson: String,
    /** The result's status wire code (e.g. `found`, `calling`, `skipped`, `cancelled`). */
    val status: String,
    val ok: Boolean,
    val endsTurn: Boolean,
    /** The model-facing result JSON committed as the `tool` message for [callId]. */
    val resultJson: String,
    val durationMs: Long = 0L,
    /** Provenance of the tool result's content (D-9); car-originated unless the tool reads phone data. */
    val contentOrigin: ContentOrigin = ContentOrigin.CAR,
)

/**
 * Everything a finished turn hands to its caller: the Stage, the voice bridge or an automation
 * caller (Sections 4.3 and 4.10).
 *
 * A live turn's [finalReply] is the one model reply to speak (AV-14); text the model produced in a
 * response that also called a non-final tool was not spoken and is recorded in [trace] as
 * unspoken. [failure] names the typed failure whose localized phrase the Stage speaks when
 * [outcome] is [TurnOutcome.FAILED].
 */
data class TurnOutput(
    val origin: TurnOrigin,
    /** The live conversation turn id from `Conversation.allocateTurnId`, or null for a detached turn. */
    val turnId: Long?,
    val outcome: TurnOutcome,
    /** The reply text to speak as the final reply (AV-14), or null when the turn speaks nothing. */
    val finalReply: String?,
    /** The typed failure key when [outcome] is [TurnOutcome.FAILED], else null. */
    val failure: AssistantFailure?,
    /**
     * Surfaces requested this turn in request order, each with its anchor (Section 4.10). Empty
     * for [TurnOutcome.CANCELLED] and [TurnOutcome.FAILED] turns: such a turn drops the cards and
     * close requests it staged, and the Stage keeps only the surfaces already visible.
     */
    val surfaces: List<SurfaceRequest>,
    /**
     * The live conversation's card-id allocator and per-turn card record (Section 4.11), or null
     * for a detached or fallback output. Allocate confirmation-card ids with `nextCardId()` so
     * they share the conversation's `k<n>` sequence with agent and default cards.
     */
    val cardStager: CardStager?,
    /**
     * The gate proposals staged by a [TurnOutcome.COMPLETED] turn (Sections 4.9 and 4.11), in
     * staging order; empty otherwise. P2-U4 renders a confirmation card per proposal and marks it
     * shown on the gate when the card becomes visible.
     */
    val confirmationProposals: List<Proposal>,
    /** Every executed or synthetic tool call of the turn in commit order. */
    val toolOutcomes: List<TurnToolOutcome>,
    /** The conversation events shown to the model in this turn's `<events>` block. */
    val events: List<ConversationEvent>,
    /** Events the turn suggests for the next turn (already queued in the conversation when live). */
    val suggestedEvents: List<ConversationEvent>,
    /** True when a successful tool result said `endsTurn` (a started call; Section 4.9). */
    val endsTurn: Boolean,
    /** True when the turn started a call (`call` returned `calling` or `dial_opened`). */
    val startedCall: Boolean,
    /** The announcement for [startedCall] when the result carried the callee's name (Section 4.9). */
    val callAnnouncement: CallAnnouncement?,
    /**
     * The dial a `call` result claimed in a [TurnOutcome.COMPLETED] turn (Sections 4.9 and 4.17),
     * or null when no call started or the turn did not complete. It carries the number, display
     * name, label and [com.bydmate.app.assistant.capabilities.DialMode] that never reach the model:
     * after the Stage speaks [callAnnouncement], P2-U4 places the call with
     * `DialerPort.dial(pendingDial.number)` and reports a failure as an event.
     */
    val pendingDial: DialRequest?,
    /** True when `end_conversation` succeeded; the Stage closes the session after the speech drains. */
    val endConversation: Boolean,
    /** Microphone guidance after this turn's speech (Section 4.10). */
    val listening: ListeningHint,
    /**
     * The live turn's capability scope (Section 4.9), or null for a detached or fallback output:
     * the turn's entity store, gate and memory guard for the harness. The claimed dial is exposed
     * separately as [pendingDial]. Never send anything from this scope to the model.
     */
    val capabilityScope: CapabilityScope?,
    /** Diagnostics for this turn (Section 4.18); the Stage adds its own events. */
    val trace: TurnTrace,
    /**
     * Conversation id whose LLM rounds belong to this turn (the session transcript session id);
     * empty only when no conversation identity was known when the output was built (for example
     * a companion `cancelled`/`failed` factory output before any live conversation exists).
     */
    val sessionId: String = "",
    /**
     * Session transcript chain of this turn: the conversation context sent to the LLM API, which
     * a compaction successor inherits and which is replaced by the idle timeout and model-facing
     * setting changes. Empty means the recorder uses [sessionId] (or the active chain).
     */
    val chainId: String = "",
    /**
     * Combined provenance of the turn's content (D-9): the trigger mark merged with every tool
     * result mark. Non-[ContentOrigin.CAR] means the turn touched phone content and its
     * transcript, digest, earlier-today and journal entries are omitted.
     */
    val contentOrigin: ContentOrigin = ContentOrigin.CAR,
) {
    companion object {
        /** Defensive output for a turn cancelled before the runner produced its own. */
        fun cancelled(origin: TurnOrigin): TurnOutput = fallback(origin, TurnOutcome.CANCELLED, failure = null)

        /** Defensive output for a turn that failed before the runner produced its own. */
        fun failed(origin: TurnOrigin, failure: AssistantFailure): TurnOutput =
            fallback(origin, TurnOutcome.FAILED, failure)

        private fun fallback(origin: TurnOrigin, outcome: TurnOutcome, failure: AssistantFailure?): TurnOutput {
            val trace = TurnTrace(origin = origin.toActionOrigin())
            trace.turnStarted()
            trace.turnEnded(if (outcome == TurnOutcome.CANCELLED) "cancelled" else "failed")
            return TurnOutput(
                origin = origin,
                turnId = null,
                outcome = outcome,
                finalReply = null,
                failure = failure,
                surfaces = emptyList(),
                cardStager = null,
                confirmationProposals = emptyList(),
                toolOutcomes = emptyList(),
                events = emptyList(),
                suggestedEvents = emptyList(),
                endsTurn = false,
                startedCall = false,
                callAnnouncement = null,
                pendingDial = null,
                endConversation = false,
                listening = ListeningHint.STATEMENT,
                capabilityScope = null,
                trace = trace,
            )
        }
    }
}
