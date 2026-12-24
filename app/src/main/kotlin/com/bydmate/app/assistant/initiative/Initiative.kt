package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.core.TurnInput

/** Initiative priority (Section 4.8.2): P1 is the driver's own, P2 is proactive. */
enum class InitiativePriority {
    /** Reminders and automatic message reading: never dropped (AV-21). */
    P1,

    /** Proactive items: briefing, leave-time, running late, break, closing time, weather, arrival summary. */
    P2,
}

/**
 * What an initiative is (Section 4.8.1), with the `<system_trigger kind="...">` wire value
 * (Appendix B).
 */
enum class InitiativeKind(val wire: String, val defaultPriority: InitiativePriority) {
    REMINDER("reminder", InitiativePriority.P1),
    MESSAGE_READING("message_played", InitiativePriority.P1),
    BRIEFING("briefing", InitiativePriority.P2),
    LEAVE_TIME("leave_time", InitiativePriority.P2),
    RUNNING_LATE("running_late", InitiativePriority.P2),
    BREAK("break", InitiativePriority.P2),
    CLOSING_TIME("closing_time", InitiativePriority.P2),
    DESTINATION_WEATHER("destination_weather", InitiativePriority.P2),
    ARRIVAL_SUMMARY("arrival_summary", InitiativePriority.P2),
}

/** How the spoken text is produced (Section 4.8.5). */
enum class InitiativeDeliveryMode {
    /** A phrase category template; recorded without a model call. */
    TEMPLATE,

    /** One LLM round without tools; the template is the fallback when no reply arrives in 5 s. */
    COMPOSED,
}

/**
 * An optional question and/or app-created proposal carried by an initiative (Sections 4.8.1,
 * 4.8.5). [proposalRef] is the opaque model-facing ref (`x<n>`, registered before the speech by
 * the proposal owner); the trigger then carries `proposal="x<n>"`.
 */
data class InitiativeOffer(
    val question: String = "",
    val proposalRef: String? = null,
)

/**
 * A word-for-word message read-out delivered as an app phrase by [SystemTurnDeliverer]
 * (Section 4.6.4): [spoken] is the phrase (sender, app, message text), [displayed] the dialog
 * placeholder (`Anna · WhatsApp`) so text never appears on screen (AV-18). [onDelivered] runs
 * once the read-out was handed to the Stage for speech (the message owner then marks the
 * thread played and records the event); it never runs when the read-out was not spoken.
 *
 * [onDelivered] receives `silent = false` when the read-out was handed to the Stage for speech,
 * and `silent = true` under "be quiet" when the message is marked played and recorded without
 * speech (Section 4.8.4). [isStillValid] is the owner's AV-16 guard checked immediately before
 * speaking or handling silently: a cleared inbox makes it false, so no stale message text is
 * spoken and no event is recorded.
 */
data class InitiativeReadOut(
    val spoken: String,
    val displayed: String,
    val onDelivered: ((silent: Boolean) -> Unit)? = null,
    val isStillValid: (() -> Boolean)? = null,
)

/**
 * One queued initiative (Section 4.8.1).
 *
 * [text] is what the app speaks: the template phrase, or the template fallback of a composed
 * round. [triggerText] is the `<system_trigger>` body recorded in history (defaults to [text]).
 * [triggerAttributes] are the Appendix B attributes rendered sorted after `kind`; a proposal
 * ref ([proposalRef] or [offer]`.proposalRef`) is added as `proposal="x<n>"` when present.
 * P2 items get a kind-specific [expiresAtMs] from the engine when none is supplied.
 */
data class Initiative(
    val id: String,
    val kind: InitiativeKind,
    val text: String,
    val priority: InitiativePriority = kind.defaultPriority,
    val triggerText: String = text,
    val delivery: InitiativeDeliveryMode = InitiativeDeliveryMode.TEMPLATE,
    val triggerAttributes: Map<String, String> = emptyMap(),
    val offer: InitiativeOffer? = null,
    val card: CardSpec? = null,
    val createdAtMs: Long = 0L,
    /** P2 deadline in wall-clock ms; null lets the engine apply the kind default. */
    val expiresAtMs: Long? = null,
    /** Dedupe key per kind and entity (Section 4.8.4); null or blank disables dedupe. */
    val dedupeKey: String? = null,
    /** Running-late lateness in ms, compared with the last delivered alert (Section 4.9.3). */
    val lateByMs: Long? = null,
    /** Opaque app-created proposal ref (`x<n>`); also taken from [offer]. */
    val proposalRef: String? = null,
    /** True for arrive/park reminders: their navigation-guidance hold is capped at 20 s (Section 4.5.6). */
    val capNavigationHold: Boolean = false,
    /**
     * "Earlier reminder: …" spoken/recorded text when a pending P1 reminder is delivered at the
     * next start after the car was off (Section 4.5.6); null keeps [text]. The phrase catalog
     * owner (P10-U3/P8-U6) supplies it.
     */
    val lateText: String? = null,
    /** Untrusted third-party data blocks of the trigger (Appendix B briefing `<untrusted>`). */
    val untrustedBlocks: List<String> = emptyList(),
    /**
     * When set, the initiative is a message read-out spoken as an app phrase instead of a
     * recorded SYSTEM turn (Section 4.6.4); [text], [triggerText] and [delivery] are unused.
     */
    val readOut: InitiativeReadOut? = null,
) {
    /** True when the phrase asks something and opens a listening window after its audio. */
    val asksQuestion: Boolean get() = offer != null || text.trimEnd().endsWith("?")

    /**
     * Builds the SYSTEM turn recorded and spoken for this initiative. Attributes are copied so
     * the `proposal` ref from [proposalRef] / [offer] never mutates [triggerAttributes].
     */
    fun toTurnInput(): TurnInput.SystemTrigger {
        val attributes = LinkedHashMap(triggerAttributes)
        (proposalRef ?: offer?.proposalRef)?.takeIf { it.isNotBlank() }?.let { ref ->
            attributes.putIfAbsent("proposal", ref)
        }
        return TurnInput.SystemTrigger(
            text = triggerText.ifBlank { text },
            kind = kind.wire,
            attributes = attributes,
            spokenTemplate = text,
            composed = delivery == InitiativeDeliveryMode.COMPOSED,
            asksQuestion = asksQuestion,
            untrustedBlocks = untrustedBlocks,
        )
    }
}
