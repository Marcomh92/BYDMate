package com.bydmate.app.agent

/** Role of one assistant output message within a single turn. */
enum class AssistantMessageKind {
    /** Persona confirmation emitted ahead of a slow tool call (never model text). */
    CONFIRMATION,

    /** Streamed text of a tool-calling round, or a non-completing snapshot of a round whose
     *  tool-call status is not yet known (it becomes [FINAL] on a content-only round). */
    INTERMEDIATE,

    /** Final content-only answer of the turn. */
    FINAL,
}

/**
 * Ephemeral presentation snapshot of one assistant output message: shown in the orb dialog and
 * read aloud as a unit. Never appended to the LLM session history or [AgentResult]; the
 * append-only history contract (ADR-011) is untouched.
 *
 * [id] is zero-based and monotonic within one turn. [text] is the full accumulated text of the
 * message so far. While a round is streaming, snapshots carry [AssistantMessageKind.INTERMEDIATE]
 * and `complete = false`; the completing snapshot marks `complete = true` and, when the round had
 * no tool calls, retags the same [id] as [AssistantMessageKind.FINAL]. [complete] is true on the
 * single final snapshot of a message; no further snapshots for that [id] follow.
 */
data class AssistantMessage(
    val id: Int,
    val kind: AssistantMessageKind,
    val text: String,
    val complete: Boolean,
)
