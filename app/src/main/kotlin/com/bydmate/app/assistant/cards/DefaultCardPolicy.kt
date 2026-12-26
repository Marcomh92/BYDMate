package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.tools.ToolOrigin
import org.json.JSONObject

/**
 * One tool outcome of a turn, in call order, as [DefaultCardPolicy] sees it (Section 4.11).
 * The TurnRunner builds one event per executed call of the turn.
 */
data class TurnToolEvent(
    /** The tool's name (e.g. `place_details`, `navigate`). */
    val toolName: String,
    /** True when the call returned `ok:true`. */
    val ok: Boolean,
    /** The result's status wire code (e.g. `found`, `multiple`, `started`). */
    val status: String,
    /** True when the result carried `endsTurn` (a started call ends the turn). */
    val endsTurn: Boolean = false,
    /** The serialized result envelope; read only for lookup results (`found`/`multiple` refs). */
    val resultJson: String = "",
)

/** Inputs of [DefaultCardPolicy.cardFor] for one finished turn (Section 4.11). */
data class DefaultCardInput(
    /** The turn origin; automation turns never get a default card. */
    val origin: ToolOrigin,
    /**
     * The cards setting at turn start (`AssistantSettings.cardsEnabled`); required (no default)
     * so a turn cannot enable cards by omission.
     */
    val cardsEnabled: Boolean,
    /** True when the turn failed or was cancelled. */
    val failed: Boolean = false,
    /** True when `close_card` or an action that closed the card suppressed this turn's automatic card. */
    val defaultCardSuppressed: Boolean = false,
    /** Executed tool outcomes of the turn in call order. */
    val events: List<TurnToolEvent> = emptyList(),
    /** Battery state of charge from the live context, used when the battery card needs a value. */
    val liveBatteryPercent: Int? = null,
    /** Remaining range from the live context, used when the battery card needs a value. */
    val liveRangeKm: Int? = null,
)

/**
 * The default-card safety net applied at turn end (Sections 4.11 and AV-02).
 *
 * A card is returned only when the turn is not an automation or SYSTEM turn (initiative cards
 * come from the initiative engine, Section 4.10 item 1), cards are on, the turn did not fail,
 * the agent called no card tool (`show_card`, `show_list`, `show_info`, `close_card`;
 * `close_card` also suppresses the card), no started call ended the turn, and no successful
 * action followed the deciding result. The deciding result is the last lookup: `place_details`,
 * `find_chargers`, `contact_details` and `get_weather` results, plus an `ok` `multiple` result
 * of `call`, `navigate`, `set_place` or `travel_time` (its refs feed a list), and the link
 * lookups of Section 4.12 (`calendar`, `messages`, `reminders`, `call_history`).
 * - `found` returns its entity card (via [EntityCardFactory]); `saved` returns the reminder
 *   card of its ref.
 * - `multiple` returns a list of the first four matches titled with [CardTextProvider.whichOneTitle].
 * - `events` (calendar) returns an agenda list; `calls` a call-log list (`Anna` over
 *   `Missed · 14:05 · ×2`); `messages` a thread list (`Anna · WhatsApp` over `2 new · 14:05`);
 *   `reminders` a reminders list; `text` the message card of its thread ref. `read_aloud` gets
 *   none: the read-out shows its own message card with the full text.
 *   A list needs at least two rows to validate; fewer falls through.
 * - When no lookup card applies, a completed `vehicle_status` result with a `battery` or
 *   `charging` topic and no later successful action gets the harness battery info card:
 *   charge %, range, and a "Find charger" button saying "Find a charger" (the charge is
 *   [DefaultCardInput.liveBatteryPercent] and the range is [DefaultCardInput.liveRangeKm]; no
 *   card when both are missing).
 * - Otherwise null.
 *
 * The TurnRunner passes the conversation's [EntityStore] to resolve refs and its [CardStager]
 * to allocate the card id. A candidate card is normalized by [CardValidator] first; the id is
 * allocated only after it validates, so a null result consumes no id and the returned card is
 * the normalized one.
 */
@Suppress("TooManyFunctions") // one card builder per lookup result shape (Section 4.11, Section 4.12)
class DefaultCardPolicy(
    private val factory: EntityCardFactory = EntityCardFactory(),
    private val text: CardTextProvider = factory.text,
) {
    /**
     * Returns the automatic card for the finished turn described by [input]: the lookup card
     * (`found` entity or `multiple` list) when no action succeeded after the last lookup, else
     * the harness battery info card for a `vehicle_status` battery/charging snapshot, else null.
     */
    suspend fun cardFor(input: DefaultCardInput, entities: EntityStore, stager: CardStager): CardSpec? {
        if (!applies(input)) return null
        val lookupIndex = input.events.indexOfLast(::isLookupResult)
        if (lookupIndex >= 0) {
            val actionAfterLookup = input.events.drop(lookupIndex + 1).any { it.ok && it.toolName in ACTION_TOOLS }
            if (!actionAfterLookup) {
                val lookup = input.events[lookupIndex]
                val card = when (lookup.status) {
                    STATUS_FOUND -> foundCard(lookup, entities, stager)
                    STATUS_MULTIPLE -> multipleCard(lookup, entities, stager)
                    STATUS_SAVED -> savedCard(lookup, entities, stager)
                    STATUS_EVENTS, STATUS_CALLS, STATUS_MESSAGES, STATUS_REMINDERS ->
                        linkListCard(lookup, entities, stager)
                    STATUS_TEXT -> messageCard(lookup, entities, stager)
                    else -> null
                }
                if (card != null) return card
            }
        }
        return batteryCard(input, stager)
    }

    /**
     * A lookup result decides the default card: the lookup tools always (including the link
     * lookups `calendar`, `messages`, `reminders` and `call_history`), plus a `multiple` result
     * of `call`, `navigate`, `set_place` or `travel_time` with matches (its refs feed a list).
     */
    private fun isLookupResult(event: TurnToolEvent): Boolean =
        event.toolName in LOOKUP_TOOLS ||
            event.toolName in LINK_LOOKUP_TOOLS ||
            (event.toolName in MULTIPLE_LOOKUP_TOOLS && event.ok && event.status == STATUS_MULTIPLE)

    private fun applies(input: DefaultCardInput): Boolean {
        if (input.origin == ToolOrigin.AUTOMATION || input.origin == ToolOrigin.SYSTEM) return false
        if (!input.cardsEnabled || input.failed || input.defaultCardSuppressed) return false
        if (input.events.any { it.toolName in CARD_TOOL_NAMES }) return false
        return input.events.none { event -> event.ok && (event.endsTurn || event.status in CALL_STATUSES) }
    }

    private suspend fun foundCard(event: TurnToolEvent, entities: EntityStore, stager: CardStager): CardSpec? {
        val payload = parsePayload(event) ?: return null
        val ref = LookupPayload.foundRef(payload) ?: return null
        val entity = entities.get(ref) ?: return null
        if (entity is Entity.Address) return null
        val card = factory.card(PLACEHOLDER_CARD_ID, entity) ?: return null
        return assignId(card, stager)
    }

    private fun multipleCard(event: TurnToolEvent, entities: EntityStore, stager: CardStager): CardSpec? {
        val payload = parsePayload(event) ?: return null
        val matched = LookupPayload.multipleRefs(payload).mapNotNull { entities.get(it) }.take(MAX_DEFAULT_LIST_ROWS)
        if (matched.isEmpty()) return null
        val showDay = factory.spansDays(matched)
        val rows = matched.mapIndexed { index, entity -> factory.listRow(index + 1, entity, showDay) }
        return assignId(ListCard(id = PLACEHOLDER_CARD_ID, title = text.whichOneTitle(), rows = rows), stager)
    }

    /**
     * A `saved` reminder result: the reminder entity card of the payload's ref. The `saved`
     * result of `reminders` (P10-U3) must carry a top-level `ref` (`{"ref":"r1"}`), which is
     * also what [LookupPayload.foundRef] reads for `read_aloud`/`text`. Other entity kinds saved
     * by link tools keep their own cards through the normal lookup paths.
     */
    private fun savedCard(event: TurnToolEvent, entities: EntityStore, stager: CardStager): CardSpec? {
        val payload = parsePayload(event) ?: return null
        val ref = LookupPayload.foundRef(payload) ?: return null
        val entity = entities.get(ref) ?: return null
        if (entity !is Entity.Reminder) return null
        val card = factory.reminderCard(PLACEHOLDER_CARD_ID, entity, fired = false)
        return assignId(card, stager)
    }

    /**
     * The message card (`show_card{t}` equivalent) of a `text` thread result
     * (Section 4.12): the result must carry the thread's top-level `ref` (P11-U2), which
     * [LookupPayload.foundRef] reads when no nested entity object is present.
     */
    private fun messageCard(event: TurnToolEvent, entities: EntityStore, stager: CardStager): CardSpec? {
        val payload = parsePayload(event) ?: return null
        val ref = LookupPayload.foundRef(payload) ?: return null
        val thread = entities.get(ref) as? Entity.Thread ?: return null
        return assignId(factory.messageCard(PLACEHOLDER_CARD_ID, thread), stager)
    }

    /** The link-lookup list card: agenda, recent calls, messages or reminders (Section 4.12). */
    private fun linkListCard(event: TurnToolEvent, entities: EntityStore, stager: CardStager): CardSpec? {
        val payload = parsePayload(event) ?: return null
        val rows = when (event.toolName) {
            TOOL_CALENDAR -> entityRows(ITEMS_EVENTS, payload, entities, Entity.Event::class)
            TOOL_REMINDERS -> entityRows(ITEMS_REMINDERS, payload, entities, Entity.Reminder::class)
            TOOL_MESSAGES -> entityRows(ITEMS_CHATS, payload, entities, Entity.Thread::class)
            TOOL_CALL_HISTORY -> callLogRows(payload, entities)
            else -> return null
        }
        val title = when (event.toolName) {
            TOOL_CALENDAR -> text.agendaTitle()
            TOOL_REMINDERS -> text.remindersTitle()
            TOOL_MESSAGES -> text.messagesTitle()
            else -> text.callsTitle()
        }
        return assignId(ListCard(PLACEHOLDER_CARD_ID, title, rows.take(MAX_DEFAULT_LIST_ROWS)), stager)
    }

    private fun <T : Entity> entityRows(
        key: String,
        payload: JSONObject,
        entities: EntityStore,
        type: kotlin.reflect.KClass<T>,
    ): List<ListCardRow> {
        val items = payload.optJSONArray(key) ?: return emptyList()
        val matched = (0 until items.length()).mapNotNull { index ->
            val ref = EntityRef.parseOrNull(items.optJSONObject(index)?.optString("ref")) ?: return@mapNotNull null
            entities.get(ref)?.takeIf { type.isInstance(it) }
        }
        val showDay = factory.spansDays(matched.take(MAX_DEFAULT_LIST_ROWS))
        return matched.mapIndexed { position, entity -> factory.listRow(position + 1, entity, showDay) }
    }

    private fun callLogRows(payload: JSONObject, entities: EntityStore): List<ListCardRow> {
        val items = payload.optJSONArray(ITEMS_CALLS) ?: return emptyList()
        val calls = (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val ref = EntityRef.parseOrNull(item.optString("ref")) ?: return@mapNotNull null
            val name = item.optString("name").trim().ifEmpty {
                (entities.get(ref) as? Entity.Contact)?.name?.trim().orEmpty().ifEmpty { ref.value }
            }
            CallLogEntry(ref, name, item.optString("type"), item.optString("at"), item.optInt("count", 1))
        }
        return calls.mapIndexed { position, call ->
            factory.callLogRow(
                ordinal = position + 1,
                ref = call.ref,
                name = call.name,
                type = call.type,
                at = call.at,
                count = call.count,
            )
        }
    }

    /** One validated `calls` entry before it gets its 1-based list ordinal. */
    private class CallLogEntry(
        val ref: EntityRef,
        val name: String,
        val type: String,
        val at: String,
        val count: Int,
    )

    /**
     * The harness battery info card. The charge comes only from
     * [DefaultCardInput.liveBatteryPercent] and the range only from [DefaultCardInput.liveRangeKm]:
     * the tool result's readings carry no stable id, so none of them can be told apart from the
     * battery health or the other kilometre readings. Returns null when both live values are
     * missing; one missing value is left out of the card. On a hybrid the live range can differ
     * from the EV range the tool reports.
     */
    private fun batteryCard(input: DefaultCardInput, stager: CardStager): CardSpec? {
        val batteryIndex = input.events.indexOfLast { isVehicleBatteryEvent(it) }
        if (batteryIndex < 0) return null
        val actionAfter = input.events.drop(batteryIndex + 1).any { it.ok && it.toolName in ACTION_TOOLS }
        if (actionAfter) return null
        val charge = input.liveBatteryPercent?.toString()
        val range = input.liveRangeKm?.toString()
        if (charge == null && range == null) return null
        return assignId(factory.batteryCard(PLACEHOLDER_CARD_ID, charge, range), stager)
    }

    private fun isVehicleBatteryEvent(event: TurnToolEvent): Boolean {
        if (event.toolName != TOOL_VEHICLE_STATUS || !event.ok) return false
        val topics = parsePayload(event)?.optJSONObject("topics") ?: return false
        return topics.has(TOPIC_BATTERY) || topics.has(TOPIC_CHARGING)
    }

    private fun parsePayload(event: TurnToolEvent): JSONObject? = LookupPayload.parse(event.resultJson)
}

/** Validates [card] and copies it under the next [CardStager] id, or null when it is invalid. */
private fun assignId(card: CardSpec, stager: CardStager): CardSpec? =
    when (val result = CardValidator.validate(card)) {
        is CardValidation.Valid -> result.card.withId(stager.nextCardId())
        is CardValidation.Invalid -> null
    }

/** Copies [card] under the allocated card [id]; validation does not read the id. */
private fun CardSpec.withId(id: String): CardSpec = when (this) {
    is EntityCard -> copy(id = id)
    is ListCard -> copy(id = id)
    is InfoCard -> copy(id = id)
    is ConfirmationCard -> copy(id = id)
    is MessageCard -> copy(id = id)
}

private val LOOKUP_TOOLS = setOf("place_details", "find_chargers", "contact_details", "get_weather")
private val LINK_LOOKUP_TOOLS = setOf("calendar", "messages", "reminders", "call_history")
private val MULTIPLE_LOOKUP_TOOLS = setOf("call", "navigate", "set_place", "travel_time")
private val CARD_TOOL_NAMES = setOf("show_card", "show_list", "show_info", "close_card")
private val ACTION_TOOLS = setOf(
    "call",
    "navigate",
    "vehicle_control",
    "log_charge",
    "media",
    "system_control",
    "remember",
    "forget",
    "set_place",
    "automations",
    "create_automation",
    "end_conversation",
)
private val CALL_STATUSES = setOf("calling", "dial_opened")

private const val STATUS_FOUND = "found"
private const val STATUS_MULTIPLE = "multiple"
private const val STATUS_SAVED = "saved"
private const val STATUS_EVENTS = "events"
private const val STATUS_CALLS = "calls"
private const val STATUS_MESSAGES = "messages"
private const val STATUS_REMINDERS = "reminders"
private const val STATUS_TEXT = "text"
private const val TOOL_VEHICLE_STATUS = "vehicle_status"
private const val TOOL_CALENDAR = "calendar"
private const val TOOL_REMINDERS = "reminders"
private const val TOOL_MESSAGES = "messages"
private const val TOOL_CALL_HISTORY = "call_history"
private const val ITEMS_EVENTS = "events"
private const val ITEMS_REMINDERS = "reminders"
private const val ITEMS_CHATS = "chats"
private const val ITEMS_CALLS = "calls"
private const val TOPIC_BATTERY = "battery"
private const val TOPIC_CHARGING = "charging"
private const val MAX_DEFAULT_LIST_ROWS = 4
private const val PLACEHOLDER_CARD_ID = ""
