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
    /** True when `close_card` suppressed the automatic card for this turn. */
    val defaultCardSuppressed: Boolean = false,
    /** Executed tool outcomes of the turn in call order. */
    val events: List<TurnToolEvent> = emptyList(),
)

/**
 * The default-card safety net applied at turn end (Sections 4.11 and AV-02).
 *
 * A card is returned only when all of these hold: the turn is not an automation turn, cards are
 * on, the turn did not fail, the agent called no card tool and did not suppress the card
 * (`close_card`), no started call ended the turn, and no action tool succeeded after the last
 * lookup. Then the last lookup result decides: `found` returns its entity card (via
 * [EntityCardFactory]), `multiple` returns a list of the first four matches titled with the
 * localized [CardTextProvider.whichOneTitle]. Anything else returns null.
 *
 * The TurnRunner passes the conversation's [EntityStore] to resolve refs and its [CardStager] to
 * allocate the card id. A candidate card is normalized by [CardValidator] first; the id is
 * allocated only after it validates, so a null result consumes no id and the returned card is the
 * normalized one.
 */
class DefaultCardPolicy(
    private val factory: EntityCardFactory = EntityCardFactory(),
    private val text: CardTextProvider = factory.text,
) {
    /**
     * Returns the automatic card for the finished turn described by [input], or null when no
     * default card applies.
     */
    suspend fun cardFor(input: DefaultCardInput, entities: EntityStore, stager: CardStager): CardSpec? {
        if (!applies(input)) return null
        val lookupIndex = input.events.indexOfLast { it.toolName in LOOKUP_TOOLS }
        if (lookupIndex < 0) return null
        val actionAfterLookup = input.events.drop(lookupIndex + 1).any { it.ok && it.toolName in ACTION_TOOLS }
        if (actionAfterLookup) return null
        val lookup = input.events[lookupIndex]
        return when (lookup.status) {
            STATUS_FOUND -> foundCard(lookup, entities, stager)
            STATUS_MULTIPLE -> multipleCard(lookup, entities, stager)
            else -> null
        }
    }

    private fun applies(input: DefaultCardInput): Boolean {
        if (input.origin == ToolOrigin.AUTOMATION) return false
        if (!input.cardsEnabled || input.failed || input.defaultCardSuppressed) return false
        if (input.events.any { it.toolName in CARD_TOOL_NAMES }) return false
        return input.events.none { event -> event.ok && (event.endsTurn || event.status in CALL_STATUSES) }
    }

    private suspend fun foundCard(event: TurnToolEvent, entities: EntityStore, stager: CardStager): CardSpec? {
        val payload = parsePayload(event) ?: return null
        val ref = foundRef(payload) ?: return null
        val entity = entities.get(ref) ?: return null
        if (entity is Entity.Address) return null
        val card = factory.card(PLACEHOLDER_CARD_ID, entity) ?: return null
        return assignId(card, stager)
    }

    private fun multipleCard(event: TurnToolEvent, entities: EntityStore, stager: CardStager): CardSpec? {
        val payload = parsePayload(event) ?: return null
        val matched = multipleRefs(payload).mapNotNull { entities.get(it) }.take(MAX_DEFAULT_LIST_ROWS)
        if (matched.isEmpty()) return null
        val rows = matched.mapIndexed { index, entity -> factory.listRow(index + 1, entity) }
        return assignId(ListCard(id = PLACEHOLDER_CARD_ID, title = text.whichOneTitle(), rows = rows), stager)
    }

    private fun parsePayload(event: TurnToolEvent): JSONObject? {
        if (event.resultJson.isBlank()) return null
        return runCatching { JSONObject(event.resultJson) }.getOrNull()
    }

    private fun foundRef(payload: JSONObject): EntityRef? {
        val nested = FOUND_PAYLOAD_KEYS.mapNotNull { key -> payload.optJSONObject(key)?.optString("ref") }
        val candidates = nested + payload.optString("ref")
        return candidates.firstNotNullOfOrNull { raw -> EntityRef.parseOrNull(raw) }
    }

    private fun multipleRefs(payload: JSONObject): List<EntityRef> {
        val matches = payload.optJSONArray("matches") ?: return emptyList()
        return (0 until matches.length()).mapNotNull { index ->
            EntityRef.parseOrNull(matches.optJSONObject(index)?.optString("ref"))
        }
    }

    private fun assignId(card: CardSpec, stager: CardStager): CardSpec? =
        when (val result = CardValidator.validate(card)) {
            is CardValidation.Valid -> result.card.withId(stager.nextCardId())
            is CardValidation.Invalid -> null
        }
}

/** Copies [card] under the allocated card [id]; validation does not read the id. */
private fun CardSpec.withId(id: String): CardSpec = when (this) {
    is EntityCard -> copy(id = id)
    is ListCard -> copy(id = id)
    is InfoCard -> copy(id = id)
    is ConfirmationCard -> copy(id = id)
}

private val LOOKUP_TOOLS = setOf("place_details", "find_chargers", "contact_details", "get_weather")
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
private val FOUND_PAYLOAD_KEYS = listOf("place", "contact", "weather", "address")

private const val STATUS_FOUND = "found"
private const val STATUS_MULTIPLE = "multiple"
private const val MAX_DEFAULT_LIST_ROWS = 4
private const val PLACEHOLDER_CARD_ID = ""
