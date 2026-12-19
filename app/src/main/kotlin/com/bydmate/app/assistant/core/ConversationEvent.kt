package com.bydmate.app.assistant.core

/**
 * One harness event queued for the model's `<events>` block (Appendix B).
 *
 * @property text Model-facing English event line without the timestamp, e.g.
 *   `card k2 (place p2) closed by the driver`.
 * @property atMs Wall-clock time of the event, milliseconds since the epoch; formatted as
 *   `HH:mm:ss` in the turn message.
 */
data class ConversationEvent(val text: String, val atMs: Long) {
    companion object {
        /** Creates an event with [text] stamped at [atMs] (wall-clock milliseconds). */
        fun of(text: String, atMs: Long = System.currentTimeMillis()): ConversationEvent = ConversationEvent(text, atMs)
    }
}

/**
 * Factories for the model-facing event lines of Appendix B.
 *
 * Every line is English (AV-11), single-line, and embedded double quotes are replaced with
 * single quotes so the line stays unambiguous. Screen transitions use the `card` and
 * `confirmation` lines; `shown` and `replaced` are recorded in [TurnTrace] only.
 */
@Suppress("TooManyFunctions") // one factory per Appendix B event line
object ConversationEvents {
    /** `card kN (<kind> <ref>) closed by the driver`: dismissed; on a list or confirmation it means cancelled. */
    fun cardClosedByDriver(cardId: String, card: VisibleCard): String =
        "card $cardId (${card.tag()}) closed by the driver"

    /** `card kN (list|confirmation) expired unanswered`. */
    fun cardExpired(cardId: String, kind: VisibleCardKind): String = "card $cardId (${kind.wire}) expired unanswered"

    /** `card kN (list|confirmation) closed: voice session ended`. */
    fun cardClosedSessionEnd(cardId: String, kind: VisibleCardKind): String =
        "card $cardId (${kind.wire}) closed: voice session ended"

    /** `card kN button "<label>": <result>`: an entity-card button the app ran successfully. */
    fun cardButtonResult(cardId: String, label: String, result: String): String =
        "card $cardId button \"${oneLine(label)}\": ${oneLine(result)}"

    /** `confirmation for <action> <name> cancelled` (or `expired` when the card timed out unanswered). */
    fun confirmationClosed(action: String, name: String, expired: Boolean): String =
        "confirmation for ${oneLine(action)} ${oneLine(name)} ${if (expired) "expired" else "cancelled"}"

    /** `your reply was interrupted after: "<heard part>"`. */
    fun replyInterrupted(heardPart: String): String =
        "your reply was interrupted after: \"${oneLine(heardPart)}\""

    /** `turn failed: <reason>`. */
    fun turnFailed(reason: String): String = "turn failed: ${oneLine(reason)}"

    /** `local command "<text>": <outcome>`: something the offline voice path did. */
    fun localCommand(text: String, outcome: String): String =
        "local command \"${oneLine(text)}\": ${oneLine(outcome)}"

    /** `memory changed in Settings: <summary>`. */
    fun memoryChangedInSettings(summary: String): String = "memory changed in Settings: ${oneLine(summary)}"

    /** `navigator did not come to the foreground`. */
    const val navigatorNotForeground: String = "navigator did not come to the foreground"

    /** `route to <destination> ended: arrived | cancelled`. */
    fun routeEnded(destination: String, arrived: Boolean): String =
        "route to ${oneLine(destination)} ended: ${if (arrived) "arrived" else "cancelled"}"

    /** `call with <name> ended after <m:ss>`. */
    fun callEnded(name: String, durationSeconds: Long): String =
        "call with ${oneLine(name)} ended after ${minutesSeconds(durationSeconds)}"

    /** Renders a duration as `m:ss`, e.g. 92 -> `1:32`. */
    fun minutesSeconds(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0)
        return "${safe / 60}:${(safe % 60).toString().padStart(2, '0')}"
    }

    private fun oneLine(text: String): String = text.replace(WHITESPACE, " ").replace('"', '\'').trim()

    private val WHITESPACE = Regex("\\s+")
}
