package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.cards.LookupPayload
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnToolOutcome
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.LookupMatch
import com.bydmate.app.assistant.entities.LookupPresentation
import com.bydmate.app.assistant.entities.PresentationLog

/**
 * The lookup results of one turn whose reply the Stage may present (Sections 4.8 and 4.10, AV-04):
 * the turn's `found` single entities, its `multiple` options with their spoken names, the
 * presentation log of the turn's conversation and whether cards were off for the turn.
 *
 * Built by [AssistantVoiceBridge] before it forwards a turn output to the Stage; the bridge's
 * reply observer records against it without touching `ConversationStore` while the Stage lock is
 * held.
 */
internal class TurnReplyLookups(
    val turnToken: Long,
    val turnId: Long,
    val log: PresentationLog,
    val found: List<LookupPresentation.Found>,
    val matches: List<LookupMatch>,
    val cardsOff: Boolean,
)

/**
 * Collects the reply lookups of [output] for [log], keyed under [turnToken]. Each `found` result
 * contributes its single detail entity when the entity is in the turn's store; every `multiple`
 * result of the turn (not only the last, so `travel_time`/`navigate`/`set_place` candidates are
 * included as well) contributes its `matches` refs with the names the entity store knows them by.
 * Duplicate refs are kept once per list: a ref that is both a `found` entity and a `multiple`
 * option in the same turn appears in both lists. Returns null for a turn without a conversation
 * turn id, an entity store or any lookup result.
 */
internal fun turnReplyLookupsFor(
    log: PresentationLog,
    output: TurnOutput,
    turnToken: Long,
    cardsOff: Boolean,
): TurnReplyLookups? {
    val turnId = output.turnId ?: return null
    val entities = output.capabilityScope?.entities ?: return null
    val found = LinkedHashMap<EntityRef, LookupPresentation.Found>()
    val matches = LinkedHashMap<EntityRef, LookupMatch>()
    for (outcome in output.toolOutcomes) {
        if (!outcome.ok) continue
        when (outcome.status) {
            STATUS_FOUND -> foundOf(outcome, entities)?.let { match -> found.getOrPut(match.ref) { match } }
            STATUS_MULTIPLE -> matchesOf(outcome, entities).forEach { match -> matches.getOrPut(match.ref) { match } }
        }
    }
    if (found.isEmpty() && matches.isEmpty()) return null
    return TurnReplyLookups(turnToken, turnId, log, found.values.toList(), matches.values.toList(), cardsOff)
}

/** A `found` result's single detail entity and its reply name, or null when the payload carries none. */
private fun foundOf(outcome: TurnToolOutcome, entities: EntityStore): LookupPresentation.Found? {
    val payload = LookupPayload.parse(outcome.resultJson) ?: return null
    val ref = LookupPayload.foundRef(payload) ?: return null
    val entity = entities.get(ref) ?: return null
    if (entity.level != EntityLevel.DETAIL) return null
    return LookupPresentation.Found(ref, entityReplyName(entity))
}

/** The `matches` of a `multiple` result resolved in the entity store, in result order. */
private fun matchesOf(outcome: TurnToolOutcome, entities: EntityStore): List<LookupMatch> {
    val payload = LookupPayload.parse(outcome.resultJson) ?: return emptyList()
    return LookupPayload.multipleRefs(payload).mapNotNull { ref ->
        val entity = entities.get(ref) ?: return@mapNotNull null
        LookupMatch(ref, entityReplyName(entity))
    }
}

/** The name a reply uses for [entity]: its displayed title, name, address text or weather location. */
private fun entityReplyName(entity: Entity): String = when (entity) {
    is Entity.Place -> entity.name
    is Entity.Contact -> entity.name
    is Entity.Address -> entity.formatted
    is Entity.Weather -> entity.location
    is Entity.Event -> entity.title.ifBlank { entity.location.orEmpty() }
    is Entity.Reminder -> entity.text
    is Entity.Thread -> entity.sender
}

private const val STATUS_FOUND = "found"
private const val STATUS_MULTIPLE = "multiple"
