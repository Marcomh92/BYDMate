package com.bydmate.app.assistant.capabilities.navigation

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.assistant.tools.stringItem
import javax.inject.Inject

/** Wire statuses of `navigate` (Section 4.7, Appendix A). */
enum class NavigateStatus {
    STARTED,
    STOP_ADDED,
    PREVIEW_SHOWN,
    MULTIPLE,
    HOME_NOT_SET,
    WORK_NOT_SET,
    NOT_FOUND,
    NO_ACTIVE_ROUTE,
    NAVIGATOR_NOT_INSTALLED,
    LAUNCH_FAILED,
    UNSUPPORTED,
    NO_LOCATION,
    KEY_MISSING,
    TIMEOUT,
    UNAVAILABLE,
    FAILED,
}

/**
 * `navigate`: starts route guidance, adds a stop to the active route, or previews a destination
 * on the map (Section 4.13, Appendix A).
 *
 * `to` is resolved by [DestinationResolver] (ref, `home`/`work`, `lat,lon`, saved place, spoken
 * address); several address candidates become `a<n>` summary entities and a `multiple` result.
 * `via` stops use the same resolution chain, so an ambiguous stop also returns `multiple` with
 * candidates instead of being passed to the navigator. The launch itself goes through
 * [RouteLauncherPort], so the configured navigator is honored (AV-10) and `eta_min` appears only
 * when the service computed an estimate. A text-only or approximate start reports
 * `approximate:true` with a hint naming what was used.
 */
class NavigateTool @Inject constructor(
    private val routeLauncher: RouteLauncherPort,
    private val memory: MemoryPort,
    private val savedPlaces: SavedPlacesPort,
    private val contacts: ContactsPort,
    private val settings: AssistantSettings,
) : Tool {
    override val name: String = "navigate"

    override val description: String =
        "Start route guidance in the driver's navigation app, add a stop to the active route, or " +
            "show a place on the map. to: a place, address or contact ref, \"home\", \"work\", a " +
            "saved place name, an address as said, or \"lat,lon\"; for a person call " +
            "contact_details, for a business place_details, never pass their name as to. app: " +
            "only when the driver names a navigation app. Returns started (approximate:true + " +
            "hint when text or an approximate match was used), stop_added, preview_shown, " +
            "multiple (ask which candidate) or a failure such as home_not_set."

    override val schema: ToolSchema = ToolSchema {
        string(
            "to",
            "A place, address or contact ref, \"home\", \"work\", a saved place name, a spoken " +
                "address, or \"lat,lon\"; for a person, the ref from contact_details, never their " +
                "name; for a business, the ref from place_details",
            maxLength = 160,
        )
        enumString(
            "mode",
            listOf("start", "add_stop", "preview"),
            "start (default): new route; add_stop: \"stop at X on the way\" while a route is active; preview: show on the map without guidance",
        )
        array("via", stringItem(maxLength = 160), "For start: stops before the destination, in order", maxItems = 5)
        string("app", "Only when the driver names a navigation app", maxLength = 30)
        required("to")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        concurrency = ToolConcurrency.EXCLUSIVE,
        timeoutMs = TOOL_TIMEOUT_MS,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val startedAtMs = System.currentTimeMillis()
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val rawTo = args.string("to")?.trim().orEmpty()
        if (rawTo.isEmpty()) return ToolResult.invalidArgs("Parameter \"to\" must not be blank.")
        val resolver = DestinationResolver(
            scope, routeLauncher, memory, savedPlaces, contacts, language = settings::voiceLanguage,
        )
        val mode = parseMode(args.enumValue("mode"))
        var destinationApproximate = false
        val destination = when (val resolved = resolver.resolve(rawTo)) {
            is DestinationResolution.Resolved -> {
                destinationApproximate = resolved.approximate
                resolved.destination
            }
            is DestinationResolution.Candidates -> return multipleResult(resolved, scope)
            is DestinationResolution.Failure -> return failure(resolved.reason)
        }
        val via = if (mode == RouteMode.START) {
            resolveVia(args.strings("via").orEmpty(), resolver)
        } else {
            ViaResult()
        }
        via.candidates?.let { return multipleResult(it, scope) }
        via.failure?.let { return failure(it) }
        val request = RouteLaunchRequest(
            destination = destination,
            mode = mode,
            via = via.destinations,
            app = args.string("app")?.trim()?.takeIf { it.isNotEmpty() },
            approximate = destinationApproximate || via.approximate,
            postLaunchDeadlineMs = startedAtMs + TOOL_TIMEOUT_MS - POST_LAUNCH_SAFETY_MS,
        )
        return when (val outcome = routeLauncher.launch(request)) {
            is RouteLaunchOutcome.Started -> startedResult(outcome, destination, destinationApproximate, via)
            is RouteLaunchOutcome.StopAdded -> stopAddedResult(outcome)
            is RouteLaunchOutcome.PreviewShown -> previewResult(outcome)
            is RouteLaunchOutcome.Failure -> launchFailure(outcome.reason)
        }
    }

    private suspend fun resolveVia(rawVia: List<String>, resolver: DestinationResolver): ViaResult {
        val destinations = mutableListOf<RouteDestination>()
        var approximate = false
        var approximateStopIndex: Int? = null
        for (raw in rawVia) {
            when (val resolved = resolver.resolveWaypoint(raw)) {
                is DestinationResolution.Resolved -> {
                    destinations += resolved.destination
                    val stopApproximate = resolved.approximate || resolved.destination is RouteDestination.Text
                    if (stopApproximate && approximateStopIndex == null) approximateStopIndex = destinations.lastIndex
                    approximate = approximate || stopApproximate
                }
                is DestinationResolution.Candidates -> return ViaResult(candidates = resolved)
                is DestinationResolution.Failure -> return ViaResult(failure = resolved.reason)
            }
        }
        return ViaResult(
            destinations = destinations,
            approximate = approximate,
            approximateStopIndex = approximateStopIndex,
        )
    }

    private fun multipleResult(resolved: DestinationResolution.Candidates, scope: CapabilityScope): ToolResult {
        val entities = registerAddressCandidates(resolved.candidates, resolved.backend, name, scope)
        return ToolResult.ok(
            NavigateStatus.MULTIPLE,
            "matches" to entities.map { ModelViews.addressView(it).toPayload() },
            "total_found" to entities.size,
        )
    }

    private fun startedResult(
        outcome: RouteLaunchOutcome.Started,
        destination: RouteDestination,
        destinationApproximate: Boolean,
        via: ViaResult,
    ): ToolResult {
        val approximate = outcome.approximate || destinationApproximate || via.approximate ||
            destination is RouteDestination.Text || via.destinations.any { it is RouteDestination.Text }
        return ToolResult.ok(
            NavigateStatus.STARTED,
            "destination" to outcome.destination,
            "provider" to outcome.provider,
            "eta_min" to outcome.assessment.etaMin,
            "eta_min_low" to outcome.assessment.etaMinLow,
            "eta_min_high" to outcome.assessment.etaMinHigh,
            "arrival_battery_pct" to outcome.assessment.arrivalBatteryPct,
            "range_ok" to outcome.assessment.rangeOk,
            "warnings" to outcome.warnings.takeIf { it.isNotEmpty() },
            "approximate" to true.takeIf { approximate },
            hint = approximateHint(outcome.destination, destination, destinationApproximate, via, approximate),
        )
    }

    /** Explains what approximate destination or stop was handed to the navigator; null when exact. */
    private fun approximateHint(
        outcomeDestination: String,
        destination: RouteDestination,
        destinationApproximate: Boolean,
        via: ViaResult,
        approximate: Boolean,
    ): String? {
        if (!approximate) return null
        val destinationIsApproximate = destinationApproximate || destination is RouteDestination.Text
        val used = mutableListOf<String>()
        if (destinationIsApproximate) {
            used += when {
                destination is RouteDestination.Text -> "the address \"${destination.query}\""
                destinationApproximate -> "the match \"${destination.label}\""
                else -> "the destination \"$outcomeDestination\""
            }
        }
        val stopIndex = via.approximateStopIndex
            ?: via.destinations.indexOfFirst { it is RouteDestination.Text }.takeIf { it >= 0 }
        if (stopIndex != null) {
            val stop = via.destinations.getOrNull(stopIndex)
            used += "the stop \"${stop?.label.orEmpty()}\""
        }
        if (used.isEmpty()) used += "the destination \"$outcomeDestination\""
        val kind = when {
            destinationIsApproximate && stopIndex != null -> "destination and stop"
            stopIndex != null -> "stop"
            else -> "destination"
        }
        return "Navigation started with an approximate $kind (${used.joinToString("; ")}). " +
            "Tell the driver what was used."
    }

    private fun stopAddedResult(outcome: RouteLaunchOutcome.StopAdded): ToolResult = ToolResult.ok(
        NavigateStatus.STOP_ADDED,
        "destination" to outcome.destination,
        "provider" to outcome.provider,
        "eta_min" to outcome.assessment.etaMin,
        "eta_min_low" to outcome.assessment.etaMinLow,
        "eta_min_high" to outcome.assessment.etaMinHigh,
        "arrival_battery_pct" to outcome.assessment.arrivalBatteryPct,
        "range_ok" to outcome.assessment.rangeOk,
        "warnings" to outcome.warnings.takeIf { it.isNotEmpty() },
    )

    private fun previewResult(outcome: RouteLaunchOutcome.PreviewShown): ToolResult = ToolResult.ok(
        NavigateStatus.PREVIEW_SHOWN,
        "destination" to outcome.destination,
        "provider" to outcome.provider,
    )

    private fun launchFailure(reason: RouteLaunchFailure): ToolResult = when (reason) {
        RouteLaunchFailure.NO_ACTIVE_ROUTE -> ToolResult.fail(
            NavigateStatus.NO_ACTIVE_ROUTE,
            hint = "There is no active route to add a stop to. Start a route first or use mode start.",
        )
        RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED -> ToolResult.fail(
            NavigateStatus.NAVIGATOR_NOT_INSTALLED,
            hint = "The navigation app is not installed. Tell the driver and suggest the configured navigator.",
        )
        RouteLaunchFailure.LAUNCH_FAILED -> ToolResult.fail(NavigateStatus.LAUNCH_FAILED)
        RouteLaunchFailure.UNSUPPORTED -> ToolResult.fail(
            NavigateStatus.UNSUPPORTED,
            hint = "The configured navigator cannot do this. Tell the driver plainly.",
        )
        RouteLaunchFailure.NOT_FOUND -> ToolResult.fail(NavigateStatus.NOT_FOUND)
        RouteLaunchFailure.UNAVAILABLE -> ToolResult.fail(NavigateStatus.UNAVAILABLE)
        RouteLaunchFailure.FAILED -> ToolResult.fail(NavigateStatus.FAILED)
    }

    private fun failure(reason: DestinationFailure): ToolResult = when (reason) {
        DestinationFailure.HOME_NOT_SET -> ToolResult.fail(
            NavigateStatus.HOME_NOT_SET,
            hint = "Ask for the home address, then call set_place and navigate together.",
        )
        DestinationFailure.WORK_NOT_SET -> ToolResult.fail(
            NavigateStatus.WORK_NOT_SET,
            hint = "Ask for the work address, then call set_place and navigate together.",
        )
        DestinationFailure.NOT_FOUND -> ToolResult.fail(
            NavigateStatus.NOT_FOUND,
            hint = "The destination was not found. Ask the driver for the full address or a place name.",
        )
        DestinationFailure.NO_ADDRESS -> ToolResult.fail(
            NavigateStatus.NOT_FOUND,
            hint = "That contact has no saved address. Ask for the address.",
        )
        DestinationFailure.WAYPOINT_AMBIGUOUS -> ToolResult.fail(
            NavigateStatus.NOT_FOUND,
            hint = "A via stop matched several addresses. Ask which one or use a more specific address.",
        )
        DestinationFailure.NO_LOCATION -> ToolResult.fail(NavigateStatus.NO_LOCATION)
        DestinationFailure.KEY_MISSING -> ToolResult.fail(NavigateStatus.KEY_MISSING)
        DestinationFailure.TIMEOUT -> ToolResult.fail(NavigateStatus.TIMEOUT)
        DestinationFailure.UNAVAILABLE -> ToolResult.fail(NavigateStatus.UNAVAILABLE)
        DestinationFailure.FAILED -> ToolResult.fail(NavigateStatus.FAILED)
    }

    private fun parseMode(value: String?): RouteMode = when (value) {
        "add_stop" -> RouteMode.ADD_STOP
        "preview" -> RouteMode.PREVIEW
        else -> RouteMode.START
    }

    private data class ViaResult(
        val destinations: List<RouteDestination> = emptyList(),
        val approximate: Boolean = false,
        val approximateStopIndex: Int? = null,
        val failure: DestinationFailure? = null,
        val candidates: DestinationResolution.Candidates? = null,
    )

    private companion object {
        /** The tool timeout enforced by the executor; also bounds post-launch enrichment. */
        const val TOOL_TIMEOUT_MS = 10_000L

        /** Margin kept before [TOOL_TIMEOUT_MS] so the tool returns its result instead of timing out. */
        const val POST_LAUNCH_SAFETY_MS = 500L
    }
}
