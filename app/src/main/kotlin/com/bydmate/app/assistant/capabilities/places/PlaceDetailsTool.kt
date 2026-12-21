package com.bydmate.app.assistant.capabilities.places

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.PlaceDetailsOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsRequest
import com.bydmate.app.assistant.ports.PlaceNear
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject
import kotlinx.coroutines.withTimeoutOrNull

/** Wire statuses of `place_details` (Section 4.7, Appendix A). */
enum class PlaceDetailsStatus {
    FOUND,
    MULTIPLE,
    NOT_FOUND,
    NO_LOCATION,
    NO_ROUTE,
    KEY_MISSING,
    TIMEOUT,
    UNAVAILABLE,
    FAILED,
}

/**
 * `place_details`: finds a business or place by query, or returns the full details of a ref
 * (Section 4.7, Appendix A).
 *
 * A single match is registered as a detail place entity, several matches as summary entities in
 * the order the port returned them (nearest first, closed places last). A ref on a summary
 * upgrades it through the detail budget; when that refresh fails, is ambiguous or times out, the
 * stored summary entity is returned in the detail view with a hint that the details could not be
 * refreshed, so the phone already found is never discarded and the entity stays a summary, so a
 * later ref call retries the refresh. A lookup never draws; the card tools or the default-card
 * policy show the result.
 */
class PlaceDetailsTool @Inject constructor(
    private val places: PlaceSearchPort,
) : Tool {
    override val name: String = "place_details"

    override val description: String =
        "Find a business or place: address, open now, closing time, distance, travel time, phone. " +
            "Use for named businesses, categories (\"a pharmacy\") and landmarks. query starts a " +
            "search; ref gets full details of one earlier match. Returns found (one place) or " +
            "multiple (up to 5 matches with refs, nearest first, closed places last). Not for " +
            "charging stations (find_chargers), people (contact_details) or street addresses (navigate)."

    override val schema: ToolSchema = ToolSchema {
        string(
            "query",
            "What to find, in the driver's words, with the distinguishing words from the utterance " +
                "(branch, street, station, city), e.g. \"Albert Heijn Damrak\"; area is a separate " +
                "town, district or street filter",
            maxLength = 120,
        )
        string("ref", "A place ref from an earlier result")
        enumString(
            "near",
            listOf("here", "route", "destination"),
            "Around the car (default), along the active route, or near its destination. Ignored when area is given.",
        )
        string("area", "Town, district or street to search in", maxLength = 80)
        boolean("open_now")
        exactlyOneOf("query", "ref")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        timeoutMs = 10_000L,
        automation = ToolAutomation.DENIED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val query = args.string("query")?.trim()
        val ref = args.string("ref")?.trim().orEmpty()
        return if (query != null) search(query, args, scope) else details(ref, scope)
    }

    private suspend fun search(query: String, args: ValidatedArgs, scope: CapabilityScope): ToolResult {
        if (query.isEmpty()) return ToolResult.invalidArgs("Parameter \"query\" must not be blank.")
        val request = PlaceSearchRequest(
            query = query,
            near = parseNear(args.enumValue("near")),
            area = args.string("area")?.trim()?.takeIf { it.isNotEmpty() },
            openNow = args.boolean("open_now") == true,
            limit = MAX_MATCHES,
        )
        return when (val outcome = places.search(request)) {
            is PlaceSearchOutcome.Failure -> failure(outcome.reason)
            is PlaceSearchOutcome.Matches -> foundOrMultiple(outcome, scope)
        }
    }

    private fun foundOrMultiple(outcome: PlaceSearchOutcome.Matches, scope: CapabilityScope): ToolResult {
        val records = outcome.places.take(MAX_MATCHES)
        if (records.isEmpty()) return ToolResult.fail(PlaceDetailsStatus.NOT_FOUND, hint = NOT_FOUND_HINT)
        if (records.size == 1) {
            val entity = register(records.single(), EntityLevel.DETAIL, outcome.backend, scope)
            return foundResult(entity, hint = outcome.hint)
        }
        val entities = records.map { record -> register(record, EntityLevel.SUMMARY, outcome.backend, scope) }
        return ToolResult.ok(
            PlaceDetailsStatus.MULTIPLE,
            "matches" to entities.map { ModelViews.placeSummary(it).toPayload() },
            "total_found" to maxOf(outcome.totalFound, entities.size),
            hint = outcome.hint ?: MULTIPLE_HINT,
        )
    }

    private suspend fun details(rawRef: String, scope: CapabilityScope): ToolResult {
        val ref = EntityRef.parseOrNull(rawRef)
        val entity = ref?.let { scope.entities.place(it) }
            ?: return ToolResult.fail(PlaceDetailsStatus.NOT_FOUND, hint = UNKNOWN_REF_HINT)
        if (entity.level == EntityLevel.DETAIL) return foundResult(entity)
        val providerId = entity.providerId
        if (providerId == null) return foundResult(upgradeKnown(entity, scope))
        val outcome = withTimeoutOrNull(AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS) {
            places.details(
                PlaceDetailsRequest(providerId, entity.name, entity.address, entity.lat, entity.lon),
            )
        }
        // Not upgraded: a failed refresh leaves the summary as a summary so a later ref call retries.
        if (outcome !is PlaceDetailsOutcome.Found) return foundResult(entity, hint = NOT_REFRESHED_HINT)
        val detail = outcome.place.toEntity(entity.ref, EntityLevel.DETAIL, name, outcome.backend, scope.turnId)
        return foundResult(scope.entities.upgrade(detail) as Entity.Place)
    }

    private fun upgradeKnown(entity: Entity.Place, scope: CapabilityScope): Entity.Place =
        scope.entities.upgrade(entity.withLevel(EntityLevel.DETAIL)) as Entity.Place

    private fun register(record: PlaceRecord, level: EntityLevel, backend: String, scope: CapabilityScope): Entity.Place {
        val ref = scope.entities.allocate(EntityKind.PLACE)
        val entity = record.toEntity(ref, level, name, backend, scope.turnId)
        scope.entities.put(entity)
        return entity
    }

    private fun foundResult(entity: Entity.Place, hint: String? = null): ToolResult =
        ToolResult.ok(PlaceDetailsStatus.FOUND, "place" to ModelViews.placeDetail(entity).toPayload(), hint = hint)

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(PlaceDetailsStatus.NOT_FOUND, hint = NOT_FOUND_HINT)
        PortFailure.NO_LOCATION -> ToolResult.fail(PlaceDetailsStatus.NO_LOCATION, hint = NO_LOCATION_HINT)
        PortFailure.NO_ROUTE -> ToolResult.fail(PlaceDetailsStatus.NO_ROUTE, hint = NO_ROUTE_HINT)
        PortFailure.KEY_MISSING -> ToolResult.fail(PlaceDetailsStatus.KEY_MISSING, hint = KEY_MISSING_HINT)
        PortFailure.TIMEOUT -> ToolResult.fail(PlaceDetailsStatus.TIMEOUT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(PlaceDetailsStatus.UNAVAILABLE)
        else -> ToolResult.fail(PlaceDetailsStatus.FAILED)
    }

    private fun parseNear(value: String?): PlaceNear = when (value) {
        "route" -> PlaceNear.ROUTE
        "destination" -> PlaceNear.DESTINATION
        else -> PlaceNear.HERE
    }

    private companion object {
        const val MAX_MATCHES = 5
        const val NOT_FOUND_HINT = "No place matched. Ask the driver to rephrase or give an area."
        const val UNKNOWN_REF_HINT = "The ref is not a place from an earlier result. Search with query first."
        const val NO_LOCATION_HINT = "The car's location is unknown. Ask for an area or a landmark."
        const val NO_ROUTE_HINT = "There is no active route. Search near here or give an area."
        const val KEY_MISSING_HINT = "This place search needs a maps API key that is not configured. Tell the driver search is unavailable."
        const val MULTIPLE_HINT = "Ask which one and name the differences in one question."
        const val NOT_REFRESHED_HINT =
            "The details could not be refreshed; this is the earlier match with the fields already found. " +
                "Tell the driver what is known and that details may be out of date."
    }
}
