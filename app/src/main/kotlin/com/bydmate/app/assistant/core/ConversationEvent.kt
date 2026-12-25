package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.EntityRef

/**
 * One harness event queued for the model's `<events>` block (Appendix B).
 *
 * @property text Model-facing English event line without the timestamp, e.g.
 *   `card k2 (place p2) closed by the driver`.
 * @property atMs Wall-clock time of the event, milliseconds since the epoch; formatted as
 *   `HH:mm:ss` in the turn message.
 * @property origin Provenance of the event's content (D-9). Producers that build an event line
 *   from calendar, message, call or contact data must stamp [ContentOrigin.PHONE] or
 *   [ContentOrigin.THIRD_PARTY]; the framework's own events stay [ContentOrigin.CAR].
 */
data class ConversationEvent(
    val text: String,
    val atMs: Long,
    val origin: ContentOrigin = ContentOrigin.CAR,
) {
    companion object {
        /** Creates an event with [text] stamped at [atMs] (wall-clock milliseconds) and content [origin]. */
        fun of(
            text: String,
            atMs: Long = System.currentTimeMillis(),
            origin: ContentOrigin = ContentOrigin.CAR,
        ): ConversationEvent = ConversationEvent(text, atMs, origin)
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
        "call with ${sanitizedName(name)} ended after ${minutesSeconds(durationSeconds)}"

    /** `new message <ref> from <sender> on <app>, not played` (Section 4.6.5). */
    fun newMessage(ref: EntityRef, sender: String, app: String): String =
        "new message ${ref.value} from ${sanitizedName(sender)} on ${sanitizedName(app)}, not played"

    /** `message <ref> played`. */
    fun messagePlayed(ref: EntityRef): String = "message ${ref.value} played"

    /** `message <ref> dismissed by the driver`. */
    fun messageDismissed(ref: EntityRef): String = "message ${ref.value} dismissed by the driver"

    /** `message <ref> read on the phone`. */
    fun messageReadOnPhone(ref: EntityRef): String = "message ${ref.value} read on the phone"

    /** `reply to <ref> sent`. */
    fun replySent(ref: EntityRef): String = "reply to ${ref.value} sent"

    /** `message to <name> sent (<route>)`. */
    fun messageSent(name: String, route: String): String =
        "message to ${sanitizedName(name)} sent (${oneLine(route)})"

    /** `while the phone was disconnected: <count> messages (<senders>)`; [senders] is a comma-separated list. */
    fun backlogMessages(count: Int, senders: String): String =
        "while the phone was disconnected: $count messages (${sanitizedSenders(senders)})"

    /** `missed call from <name> (<ref>)` (Section 4.7.1). */
    fun missedCall(name: String, ref: EntityRef): String =
        "missed call from ${sanitizedName(name)} (${ref.value})"

    /** `call with <name> started`. */
    fun callStarted(name: String): String = "call with ${sanitizedName(name)} started"

    /** `incoming call from <name> answered`. */
    fun incomingCallAnswered(name: String): String = "incoming call from ${sanitizedName(name)} answered"

    /** `incoming call from <name> declined by voice`. */
    fun incomingCallDeclinedByVoice(name: String): String =
        "incoming call from ${sanitizedName(name)} declined by voice"

    /** `reminder <ref> "<text>" fired (<trigger>)` (Section 4.5.6). */
    fun reminderFired(ref: EntityRef, text: String, trigger: String): String =
        "reminder ${ref.value} \"${oneLine(ContextSanitizer.title(text))}\" fired " +
            "(${oneLine(ContextSanitizer.name(trigger))})"

    /** `reminder <ref> done by the driver`. */
    fun reminderDone(ref: EntityRef): String = "reminder ${ref.value} done by the driver"

    /** `reminder <ref> postponed`. */
    fun reminderPostponed(ref: EntityRef): String = "reminder ${ref.value} postponed"

    /** `reminder <ref> delivered late (car was off)`. */
    fun reminderDeliveredLate(ref: EntityRef): String = "reminder ${ref.value} delivered late (car was off)"

    /** `phone connected`: the link to the paired phone came up. */
    const val phoneConnected: String = "phone connected"

    /** `phone disconnected`: the link to the paired phone went down. */
    const val phoneDisconnected: String = "phone disconnected"

    /** Renders a duration as `m:ss`, e.g. 92 -> `1:32`. */
    fun minutesSeconds(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0)
        return "${safe / 60}:${(safe % 60).toString().padStart(2, '0')}"
    }

    private fun oneLine(text: String): String = text.replace(WHITESPACE, " ").replace('"', '\'').trim()

    private fun sanitizedName(name: String): String = oneLine(ContextSanitizer.name(name))

    private fun sanitizedSenders(senders: String): String =
        senders.split(',').map { sanitizedName(it) }.filter { it.isNotEmpty() }.joinToString(", ")

    private val WHITESPACE = Regex("\\s+")
}
