package com.bydmate.app.assistant.capabilities.navigation

import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.DESTINATION_UNKNOWN_HINT
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject

/** Wire statuses of `route_status` (Section 4.7, Appendix A). */
enum class RouteStatusStatus {
    ACTIVE,
    INACTIVE,
    TIMEOUT,
    UNAVAILABLE,
    FAILED,
}

/**
 * `route_status`: the active route — destination, current target, arrival time, remaining time
 * and distance, next maneuver, remaining stops, battery at arrival and whether it is enough
 * (Section 4.7, Appendix A; D2.2).
 *
 * With no active route the result is `{"ok":true,"status":"inactive","active":false}`; the
 * fields of an active route are omitted when the navigation source does not know them.
 * `destination_known:false` with `destination_reason` (`"not_exposed_by_navigator"` when Maps
 * does not expose the route's destination) means the destination is hidden: `destination` is
 * then omitted and the hint tells the model not to guess. `current_target` names the stop
 * guidance is heading to now, `stops` lists the remaining stops from the route plan, and
 * `eta_scope: "next_stop"` marks ETA and distance as covering only the current leg rather than
 * the final destination.
 */
class RouteStatusTool @Inject constructor(
    private val routeStatus: RouteStatusPort,
) : Tool {
    override val name: String = "route_status"

    override val description: String =
        "The active route: destination (omitted when Maps does not expose it), arrival time, " +
            "remaining time and distance, next maneuver, stops, battery at arrival and whether it is " +
            "enough. Use when the driver asks about the current trip; returns active:false when there " +
            "is no route. destination_known:false with destination_reason means the destination is " +
            "hidden: do not guess, ask the driver if it matters. stale:true means last known, not " +
            "current: do not quote its figures as live. current_target is the stop Maps guides to " +
            "now; eta_scope next_stop means eta and remaining cover only that stop."

    override val schema: ToolSchema = ToolSchema { }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        timeoutMs = 10_000L,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult =
        when (val outcome = routeStatus.current()) {
            RouteStatusOutcome.None -> ToolResult.ok(RouteStatusStatus.INACTIVE, "active" to false)
            is RouteStatusOutcome.Active -> activeResult(outcome.route)
            is RouteStatusOutcome.Failure -> failure(outcome.reason)
        }

    private fun activeResult(route: ActiveRoute): ToolResult = ToolResult.ok(
        RouteStatusStatus.ACTIVE,
        "active" to true,
        "destination" to route.destination,
        "destination_known" to (route.destination != null),
        "destination_reason" to route.destinationReason,
        "current_target" to route.currentTarget,
        "eta_scope" to route.etaScope,
        "eta" to route.eta,
        "remaining_min" to route.remainingMin,
        "remaining_km" to route.remainingKm,
        "next_maneuver" to route.nextManeuver,
        "stops" to route.stops.takeIf { it.isNotEmpty() },
        "arrival_battery_pct" to route.arrivalBatteryPct,
        "range_ok" to route.rangeOk,
        "stale" to route.isStale.takeIf { it },
        hint = route.destinationReason?.let { DESTINATION_UNKNOWN_HINT },
    )

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.TIMEOUT -> ToolResult.fail(RouteStatusStatus.TIMEOUT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(RouteStatusStatus.UNAVAILABLE)
        else -> ToolResult.fail(RouteStatusStatus.FAILED)
    }
}
