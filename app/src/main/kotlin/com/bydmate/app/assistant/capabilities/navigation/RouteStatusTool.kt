package com.bydmate.app.assistant.capabilities.navigation

import com.bydmate.app.assistant.ports.ActiveRoute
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
 * `route_status`: the active route — destination, arrival time, remaining time and distance,
 * next maneuver, stops, battery at arrival and whether it is enough (Section 4.7, Appendix A).
 *
 * With no active route the result is `{"ok":true,"status":"inactive","active":false}`; the
 * fields of an active route are omitted when the navigation source does not know them.
 */
class RouteStatusTool @Inject constructor(
    private val routeStatus: RouteStatusPort,
) : Tool {
    override val name: String = "route_status"

    override val description: String =
        "The active route: destination, arrival time, remaining time and distance, next maneuver, " +
            "stops, battery at arrival and whether it is enough. Use when the driver asks about " +
            "the current trip; returns active:false when there is no route. stale:true means last " +
            "known, not current: do not quote its figures as live."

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
        "eta" to route.eta,
        "remaining_min" to route.remainingMin,
        "remaining_km" to route.remainingKm,
        "next_maneuver" to route.nextManeuver,
        "stops" to route.stops.takeIf { it.isNotEmpty() },
        "arrival_battery_pct" to route.arrivalBatteryPct,
        "range_ok" to route.rangeOk,
        "stale" to route.isStale.takeIf { it },
    )

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.TIMEOUT -> ToolResult.fail(RouteStatusStatus.TIMEOUT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(RouteStatusStatus.UNAVAILABLE)
        else -> ToolResult.fail(RouteStatusStatus.FAILED)
    }
}
