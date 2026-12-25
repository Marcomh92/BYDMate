package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.TurnInput

/** Initiative priority (Section 4.8.2): P1 is the driver's own, P2 is proactive. */
enum class InitiativePriority {
    /** Reminders and automatic message reading: no drop rule applies (AV-21), only a set deadline. */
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
    /**
     * Deadline on the phone-aligned clock; the engine drops the item once it passed, a P1 item
     * too. Null lets the engine apply the kind default to a P2 item and keeps a P1 item forever.
     */
    val expiresAtMs: Long? = null,
    /** Dedupe key per kind and entity (Section 4.8.4); null or blank disables dedupe. */
    val dedupeKey: String? = null,
    /** Running-late lateness in ms, compared with the last delivered alert (Section 4.9.3). */
    val lateByMs: Long? = null,
    /** Opaque app-created proposal ref (`x<n>`); also taken from [offer]. */
    val proposalRef: String? = null,
    /**
     * Legacy arrive/park flag. Ignored by the engine: every initiative shares the universal
     * 20 s navigation-prompt hold cap (D-2). Kept so existing callers still compile.
     */
    val capNavigationHold: Boolean = false,
    /**
     * Earliest `SystemClock.elapsedRealtime` instant the engine may deliver this item (D-3); it
     * is held with reason `deferred` until then. Null means no caller defer.
     */
    val deferUntilElapsedMs: Long? = null,
    /**
     * Unified alert identity across phases of one event (D-3): "Leave in 10 minutes" and
     * "Time to leave" for the same event share it, so they count as one alert toward the
     * per-drive maximum and never block each other, and a newer pending one replaces the older.
     * The maximum falls back to [dedupeKey], then [id].
     */
    val alertKey: String? = null,
    /**
     * Owner's freshness guard checked right before the item speaks (and by
     * [InitiativeEngine.revalidate]); false settles the item as dropped with reason `stale`.
     */
    val isStillValid: (() -> Boolean)? = null,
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
    /** Provenance of the initiative's content (D-9); car-originated unless a producer marks phone content. */
    val origin: ContentOrigin = ContentOrigin.CAR,
    /** True for an alert that is worthless later: the gap between P2 alerts never holds it. */
    val isTimeCritical: Boolean = false,
    /**
     * True for an item about parking the car (the park reminder, the arrival summary): it may still
     * be spoken right after the car is switched off, while the driver is in the seat. Every other
     * item waits as soon as the car reports power off.
     */
    val belongsToParking: Boolean = false,
    /**
     * Called when the engine dropped the queued item unspoken although it was still wanted
     * (expired, stale, car off or skipped at delivery), so the producer can release its "already
     * given" mark and offer it again. Never called for a refused [InitiativeEngine.submit], a
     * replaced or cancelled item, or a drop the driver or a limit asked for. Runs with the engine
     * lock released.
     */
    val onDropped: (() -> Unit)? = null,
) {
    /**
     * True when the phrase asks something and opens a listening window after its audio. A
     * question ends in `?`, or in the Arabic or full-width question mark (plan MSG-21).
     */
    val asksQuestion: Boolean
        get() = offer != null || text.trimEnd().let { it.isNotEmpty() && it.last() in QUESTION_MARKS }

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
            contentOrigin = contentOrigin,
        )
    }

    /**
     * Effective content origin (D-9): the explicit [origin], with a message read-out always
     * phone content by construction (its spoken phrase carries sender and message text).
     */
    val contentOrigin: ContentOrigin
        get() = if (readOut != null) ContentOrigin.PHONE.merge(origin) else origin
}

/** Question marks that end a spoken question: ASCII `?`, Arabic `؟` (U+061F) and full-width `？` (U+FF1F). */
private val QUESTION_MARKS: Set<Char> = setOf('?', '\u061F', '\uFF1F')
