package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.Entity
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
    /** True when `close_card` suppressed the automatic card for this turn. */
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
 * A card is returned only when the turn is not an automation turn, cards are on, the turn did
 * not fail, the agent called no card tool (`show_card`, `show_list`, `show_info`,
 * `close_card`; `close_card` also suppresses the card), no started call ended the turn, and
 * no successful action followed the deciding result. The deciding result is the last lookup:
 * `place_details`, `find_chargers`, `contact_details` and `get_weather` results, plus an
 * `ok` `multiple` result of `call`, `navigate` or `set_place` (its refs feed a list).
 * - `found` returns its entity card (via [EntityCardFactory]).
 * - `multiple` returns a list of the first four matches titled with [CardTextProvider.whichOneTitle].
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
                    else -> null
                }
                if (card != null) return card
            }
        }
        return batteryCard(input, stager)
    }

    /**
     * A lookup result decides the default card: the lookup tools always, plus a `multiple`
     * result of `call`, `navigate` or `set_place` with matches (its refs feed a list).
     */
    private fun isLookupResult(event: TurnToolEvent): Boolean =
        event.toolName in LOOKUP_TOOLS ||
            (event.toolName in MULTIPLE_LOOKUP_TOOLS && event.ok && event.status == STATUS_MULTIPLE)

    private fun applies(input: DefaultCardInput): Boolean {
        if (input.origin == ToolOrigin.AUTOMATION) return false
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
        val rows = matched.mapIndexed { index, entity -> factory.listRow(index + 1, entity) }
        return assignId(ListCard(id = PLACEHOLDER_CARD_ID, title = text.whichOneTitle(), rows = rows), stager)
    }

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
}

private val LOOKUP_TOOLS = setOf("place_details", "find_chargers", "contact_details", "get_weather")
private val MULTIPLE_LOOKUP_TOOLS = setOf("call", "navigate", "set_place")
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
private const val TOOL_VEHICLE_STATUS = "vehicle_status"
private const val TOPIC_BATTERY = "battery"
private const val TOPIC_CHARGING = "charging"
private const val MAX_DEFAULT_LIST_ROWS = 4
private const val PLACEHOLDER_CARD_ID = ""
