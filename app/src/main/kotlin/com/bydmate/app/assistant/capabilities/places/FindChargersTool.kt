package com.bydmate.app.assistant.capabilities.places

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.ChargerPort
import com.bydmate.app.assistant.ports.ChargerQuery
import com.bydmate.app.assistant.ports.ChargerRecord
import com.bydmate.app.assistant.ports.ChargerSearchOutcome
import com.bydmate.app.assistant.ports.PlaceNear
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

/** Wire statuses of `find_chargers` (Section 4.7). */
enum class FindChargersStatus {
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
 * `find_chargers`: finds EV charging stations near the car, along the route, near the
 * destination or in an area, filtered by the car's connector through [ChargerPort].
 *
 * Stations are registered as charger place entities (`p` refs): a single match as a detail
 * entity, several matches as summary entities ordered nearest first. A lookup never draws.
 */
class FindChargersTool @Inject constructor(
    private val chargers: ChargerPort,
) : Tool {
    override val name: String = "find_chargers"

    override val description: String =
        "Find EV charging stations near the car, along the route, near the destination or in an " +
            "area: power, free connectors where known, distance; filters by the car's connector " +
            "type. Use for any place to charge. Returns found or multiple (up to 5 with refs, " +
            "nearest first)."

    override val schema: ToolSchema = ToolSchema {
        enumString("near", listOf("here", "route", "destination"), "Default here; ignored when area is given")
        string("area", maxLength = 80)
        string("network", "Operator the driver names, e.g. Fastned", maxLength = 40)
        integer("min_kw", minimum = 3, maximum = 400)
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        timeoutMs = 10_000L,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val query = ChargerQuery(
            near = parseNear(args.enumValue("near")),
            area = args.string("area")?.trim()?.takeIf { it.isNotEmpty() },
            network = args.string("network")?.trim()?.takeIf { it.isNotEmpty() },
            minKw = args.int("min_kw"),
            limit = MAX_MATCHES,
        )
        return when (val outcome = chargers.search(query)) {
            is ChargerSearchOutcome.Failure -> failure(outcome.reason)
            is ChargerSearchOutcome.Matches -> foundOrMultiple(outcome, scope)
        }
    }

    private fun foundOrMultiple(outcome: ChargerSearchOutcome.Matches, scope: CapabilityScope): ToolResult {
        val records = outcome.stations.take(MAX_MATCHES)
        if (records.isEmpty()) return ToolResult.fail(FindChargersStatus.NOT_FOUND, hint = NOT_FOUND_HINT)
        val hint = outcome.hint?.takeIf { it.isNotBlank() }
        if (records.size == 1) {
            val entity = register(records.single(), EntityLevel.DETAIL, outcome.backend, scope)
            return ToolResult.ok(
                FindChargersStatus.FOUND,
                "place" to ModelViews.placeDetail(entity).toPayload(),
                hint = hint,
            )
        }
        val entities = records.map { record -> register(record, EntityLevel.SUMMARY, outcome.backend, scope) }
        return ToolResult.ok(
            FindChargersStatus.MULTIPLE,
            "matches" to entities.map { ModelViews.placeSummary(it).toPayload() },
            "total_found" to maxOf(outcome.totalFound, entities.size),
            hint = hint,
        )
    }

    private fun register(record: ChargerRecord, level: EntityLevel, backend: String, scope: CapabilityScope): Entity.Place {
        val ref = scope.entities.allocate(EntityKind.PLACE)
        val entity = record.toEntity(ref, level, name, backend, scope.turnId)
        scope.entities.put(entity)
        return entity
    }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(FindChargersStatus.NOT_FOUND, hint = NOT_FOUND_HINT)
        PortFailure.NO_LOCATION -> ToolResult.fail(FindChargersStatus.NO_LOCATION, hint = NO_LOCATION_HINT)
        PortFailure.NO_ROUTE -> ToolResult.fail(FindChargersStatus.NO_ROUTE, hint = NO_ROUTE_HINT)
        PortFailure.KEY_MISSING -> ToolResult.fail(FindChargersStatus.KEY_MISSING)
        PortFailure.TIMEOUT -> ToolResult.fail(FindChargersStatus.TIMEOUT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(FindChargersStatus.UNAVAILABLE)
        else -> ToolResult.fail(FindChargersStatus.FAILED)
    }

    private fun parseNear(value: String?): PlaceNear = when (value) {
        "route" -> PlaceNear.ROUTE
        "destination" -> PlaceNear.DESTINATION
        else -> PlaceNear.HERE
    }

    private companion object {
        const val MAX_MATCHES = 5
        const val NOT_FOUND_HINT = "No charging stations matched. Ask the driver to widen the area or network."
        const val NO_LOCATION_HINT = "The car's location is unknown. Ask for an area or a town."
        const val NO_ROUTE_HINT = "There is no active route. Search near here or give an area."
    }
}
