package com.bydmate.app.agent.choice

/**
 * One thing the user can pick from a presented list.
 *
 * [label] is what the overlay shows and what the model may read aloud, so it must be short and
 * human-readable ("Макдональдс, Ленина 12"). [detail] carries the secondary line (detour, phone
 * type, distance) and may be null. [id] is opaque to the model: it is the only way to select an
 * option that has scrolled off screen, and it never contains user data.
 */
data class ChoiceOption(
    val id: String,
    val label: String,
    val detail: String? = null,
)

/**
 * A live "pick one" session created by the `present_options` tool.
 *
 * The candidate payload lives here and never enters the conversation history: the model only ever
 * sees the session id, the count, and — once the user picked — the resolved [ChoiceSelection].
 * That is the anti-hallucination lever: the model cannot invent option three because it never saw
 * the list.
 */
data class ChoiceSession(
    val id: String,
    val kind: String,
    val title: String?,
    val options: List<ChoiceOption>,
    val createdAtMs: Long,
)

/** What the user picked, in a shape both the overlay tap and the voice path can produce. */
data class ChoiceSelection(
    val choiceId: String,
    /** 1-based, exactly as announced to the user ("первый", "вариант 2"). */
    val index: Int,
    val optionId: String,
    val label: String,
    val kind: String,
)

/** Result of trying to resolve a live session. */
sealed interface ChoiceOutcome {
    data class Selected(val selection: ChoiceSelection) : ChoiceOutcome

    /** No live session: it timed out, was already used, or was never presented. */
    data object Expired : ChoiceOutcome

    /** A session is live but the request does not map onto it (bad index or unknown id). */
    data class Unknown(val reason: String) : ChoiceOutcome
}

/** A freshly presented session plus whether it actually reached the screen. */
data class PresentedChoice(
    val session: ChoiceSession,
    /** False when the overlay cannot be drawn (no draw-over-apps permission). The caller then
     *  falls back to speaking the options, and voice selection still works. */
    val shownOnScreen: Boolean,
)
