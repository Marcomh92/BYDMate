package com.bydmate.app.assistant.capabilities.navigation

import android.util.Log
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.calendar.eventInstanceKey
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.LinkCalendarCache
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolClock
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.assistant.tools.stringItem
import com.bydmate.app.data.automation.GoogleMultistopMode
import java.time.ZoneId
import java.util.Locale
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
    NEEDS_FINAL_DESTINATION,
    NAVIGATOR_NOT_INSTALLED,
    LAUNCH_FAILED,
    UNSUPPORTED,
    NO_LOCATION,
    KEY_MISSING,
    TIMEOUT,
    OUTCOME_UNKNOWN,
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
 *
 * Google Maps multi-stop (D2.2–D2.6): started and stop_added results expose the strategy `mode`,
 * `guiding_to` and `relaunched`, and a preview exposes `stop_count`, only when the result is a
 * Google plan result (`mode != null`); legacy navigator and plain results omit `relaunched` and
 * `stop_count`; the `legs` hint ("one stop at a time, the next leg starts automatically") is
 * added only when the start carries via stops or a stop is added in `legs` mode; a `native`
 * launch whose Start press was not confirmed is `preview_shown` with the stop count (never a
 * failure); `add_stop` against untracked Maps guidance returns `needs_final_destination` plus
 * `stop_ref`/`stop` when the stop resolved to an address candidate, so the model asks for the
 * final destination and reuses the stop as `via` (D2.6).
 *
 * An event ref routes to its projected place (D-13): at the `busy` detail level the event has
 * no place, so the result is `no_location`, and the route label is always the neutral
 * appointment label (O-3).
 *
 * The call returns inside its tool timeout: address lookups stop early enough to leave
 * [LAUNCH_RESERVE_MS] for the launch, and the launch carries the deadline. `timeout` means
 * nothing was sent to the navigator, `outcome_unknown` that it was sent but not confirmed.
 */
@Suppress("LongParameterList") // injected tool collaborators; the optional calendar projection ports default to null in direct tests
class NavigateTool @Inject constructor(
    private val routeLauncher: RouteLauncherPort,
    private val memory: MemoryPort,
    private val savedPlaces: SavedPlacesPort,
    private val contacts: ContactsPort,
    private val settings: AssistantSettings,
    /** Cached phone calendars for an event's effective detail level (D-13); null in direct tests. */
    private val calendarCache: LinkCalendarCache? = null,
    /** Phone calendar zone for that projection (D-4); null uses the default zone in direct tests. */
    private val phoneTime: PhoneTimeSource? = null,
) : Tool {
    override val name: String = "navigate"

    override val description: String =
        "Start route guidance in the driver's navigation app, add a stop to the active route, or " +
            "show a place on the map. to: a place, address, contact or event ref, \"home\", \"work\", a " +
            "saved place name, an address as said, or \"lat,lon\"; for a person call " +
            "contact_details, for a business place_details, never pass their name as to. app: " +
            "only when the driver names a navigation app. Returns started (approximate:true + " +
            "hint when text or a loose match was used), stop_added, preview_shown, " +
            "multiple (ask which) or a failure such as home_not_set. Maps legs: " +
            "one stop per leg; native: all stops + Start."

    override val schema: ToolSchema = ToolSchema {
        string(
            "to",
            "A place, address, contact or event ref, \"home\", \"work\", a saved place name, a spoken " +
                "address, or \"lat,lon\"; for a person, the ref from contact_details, never their " +
                "name; for a business, the ref from place_details; an event ref routes to its place",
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
        val startedTickMs = ToolClock.System.nowMs()
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val rawTo = args.string("to")?.trim().orEmpty()
        if (rawTo.isEmpty()) return ToolResult.invalidArgs("Parameter \"to\" must not be blank.")
        val deadlineMs = startedAtMs + TOOL_TIMEOUT_MS - POST_LAUNCH_SAFETY_MS
        val resolver = DestinationResolver(
            scope, routeLauncher, memory, savedPlaces, contacts,
            language = settings::voiceLanguage,
            navigatorId = settings::routeNavigator,
            eventDetail = eventDetailLookup(settings, calendarCache),
            zone = { phoneTime?.calendarZone() ?: ZoneId.systemDefault() },
            resolveByMs = startedTickMs + TOOL_TIMEOUT_MS - POST_LAUNCH_SAFETY_MS - LAUNCH_RESERVE_MS,
        )
        val mode = parseMode(args.enumValue("mode"))
        var stopRef: String? = null
        var destinationApproximate = false
        var destinationOrigin = ContentOrigin.CAR
        val destination = when (val resolved = resolver.resolve(rawTo)) {
            is DestinationResolution.Resolved -> {
                destinationApproximate = resolved.approximate
                destinationOrigin = resolved.origin
                stopRef = registerStopCandidate(resolved, mode, scope)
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
        val sourceRef = if (mode == RouteMode.START) eventSourceRef(rawTo, scope) else null
        val request = RouteLaunchRequest(
            destination = destination,
            mode = mode,
            via = via.destinations,
            app = args.string("app")?.trim()?.takeIf { it.isNotEmpty() },
            approximate = destinationApproximate || via.approximate,
            postLaunchDeadlineMs = deadlineMs,
            sourceRef = sourceRef,
            contentOrigin = routeOrigin(
                mode,
                destination = destinationOrigin.merge(copiedTextOrigin(listOf(rawTo), scope)),
                stops = via.origin.merge(copiedTextOrigin(args.strings("via").orEmpty(), scope)),
            ),
        )
        scope.screenCards.closeForAction()
        val outcome = routeLauncher.launchTimed(request, startedTickMs)
        return launchResult(outcome, destination, destinationApproximate, via, stopRef)
    }

    /**
     * [ContentOrigin.THIRD_PARTY] when one of [texts] repeats the location of a calendar event of
     * this conversation or of the calendar cache, so an address the model copied instead of
     * passing the event ref is not written to disk with the route plan.
     */
    private fun copiedTextOrigin(texts: List<String>, scope: CapabilityScope): ContentOrigin {
        val conversationLocations = scope.entities.all().filterIsInstance<Entity.Event>().map { it.location }
        val cachedLocations = calendarCache?.events?.value.orEmpty().map { it.location }
        // The model sees a location only in its shortened, number-masked display form.
        val locations = (conversationLocations + cachedLocations).filterNotNull()
            .flatMap { listOf(it, ContextSanitizer.name(it)) }
        val isCopied = texts.any { text -> locations.any { isSameAddressText(text, it) } }
        return if (isCopied) ContentOrigin.THIRD_PARTY else ContentOrigin.CAR
    }

    private fun launchResult(
        outcome: RouteLaunchOutcome,
        destination: RouteDestination,
        destinationApproximate: Boolean,
        via: ViaResult,
        stopRef: String?,
    ): ToolResult = when (outcome) {
        is RouteLaunchOutcome.Started -> startedResult(outcome, destination, destinationApproximate, via)
        is RouteLaunchOutcome.StopAdded -> stopAddedResult(outcome)
        is RouteLaunchOutcome.PreviewShown -> ToolResult.ok(
            NavigateStatus.PREVIEW_SHOWN,
            "destination" to outcome.destination,
            "provider" to outcome.provider,
            "stop_count" to outcome.stopCount.takeIf { outcome.mode != null },
            "mode" to outcome.mode,
            hint = PREVIEW_SHOWN_HINT,
        )
        is RouteLaunchOutcome.Failure -> launchFailure(outcome.reason, stopRef, destination.label)
    }

    private suspend fun resolveVia(rawVia: List<String>, resolver: DestinationResolver): ViaResult {
        val destinations = mutableListOf<RouteDestination>()
        var approximate = false
        var approximateStopIndex: Int? = null
        var origin = ContentOrigin.CAR
        for (raw in rawVia) {
            when (val resolved = resolver.resolveWaypoint(raw)) {
                is DestinationResolution.Resolved -> {
                    destinations += resolved.destination
                    origin = origin.merge(resolved.origin)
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
            origin = origin,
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

    /**
     * The content-free instance key of the calendar event [rawTo] names, recorded as the started
     * route's `sourceRef` (Section 4.4.4); null when `to` is not a known event ref.
     */
    private fun eventSourceRef(rawTo: String, scope: CapabilityScope): String? {
        val ref = EntityRef.parseOrNull(rawTo) ?: return null
        if (ref.kind != EntityKind.EVENT) return null
        return scope.entities.event(ref)?.let(::eventInstanceKey)
    }

    /**
     * D2.6: registers the single address candidate an `add_stop` resolved to as a summary
     * ADDRESS entity, returning the new ref so the follow-up `navigate mode=start` can pass the
     * stop as `via=[<stop_ref>]`; null when this is not an `add_stop` or the destination did
     * not come from an address candidate (a ref, slot, saved place, `lat,lon` or unresolved
     * text).
     */
    private fun registerStopCandidate(
        resolved: DestinationResolution.Resolved,
        mode: RouteMode,
        scope: CapabilityScope,
    ): String? {
        if (mode != RouteMode.ADD_STOP) return null
        val candidate = resolved.candidate ?: return null
        val entity = registerAddressCandidates(
            listOf(candidate),
            resolved.backend ?: name,
            name,
            scope,
        ).single()
        return entity.ref.value
    }

    private fun startedResult(
        outcome: RouteLaunchOutcome.Started,
        destination: RouteDestination,
        destinationApproximate: Boolean,
        via: ViaResult,
    ): ToolResult {
        val approximate = outcome.approximate || destinationApproximate || via.approximate ||
            destination is RouteDestination.Text || via.destinations.any { it is RouteDestination.Text }
        val approximation = approximateHint(outcome.destination, destination, destinationApproximate, via, approximate)
        // D2.3: the legs explanation only applies when the start actually carries via stops; a
        // caller that reports `mode = legs` for a plain single-destination start gets no hint.
        val legsHint = LEGS_MODE_HINT.takeIf {
            outcome.mode == GoogleMultistopMode.LEGS.wire && via.destinations.isNotEmpty()
        }
        val hints = listOfNotNull(approximation, legsHint)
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
            "mode" to outcome.mode,
            "guiding_to" to outcome.guidingTo,
            "relaunched" to outcome.relaunched.takeIf { outcome.mode != null },
            hint = hints.takeIf { it.isNotEmpty() }?.joinToString(" "),
        )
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
        "mode" to outcome.mode,
        "guiding_to" to outcome.guidingTo,
        "relaunched" to outcome.relaunched.takeIf { outcome.mode != null },
        hint = LEGS_MODE_HINT.takeIf { outcome.mode == GoogleMultistopMode.LEGS.wire },
    )

    /**
     * Maps a failed launch to its status; when D2.6 registered the `add_stop` stop ([stopRef]
     * non-null) the `needs_final_destination` result carries `stop_ref` and `stop`
     * ([stopLabel]) so the follow-up `navigate mode=start` can pass the stop as `via`.
     */
    private fun launchFailure(
        reason: RouteLaunchFailure,
        stopRef: String?,
        stopLabel: String?,
    ): ToolResult = when (reason) {
        RouteLaunchFailure.NO_ACTIVE_ROUTE -> ToolResult.fail(
            NavigateStatus.NO_ACTIVE_ROUTE,
            hint = "There is no active route to add a stop to. Start a route first or use mode start.",
        )
        RouteLaunchFailure.NEEDS_FINAL_DESTINATION -> ToolResult.fail(
            NavigateStatus.NEEDS_FINAL_DESTINATION,
            "stop_ref" to stopRef,
            "stop" to stopLabel.takeIf { stopRef != null },
            hint = NEEDS_FINAL_DESTINATION_HINT,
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
        RouteLaunchFailure.TIMEOUT -> ToolResult.fail(NavigateStatus.TIMEOUT, hint = TIMEOUT_HINT)
        RouteLaunchFailure.OUTCOME_UNKNOWN -> ToolResult.fail(
            NavigateStatus.OUTCOME_UNKNOWN,
            hint = OUTCOME_UNKNOWN_HINT,
        )
        RouteLaunchFailure.UNAVAILABLE -> ToolResult.fail(NavigateStatus.UNAVAILABLE)
        RouteLaunchFailure.FAILED -> ToolResult.fail(NavigateStatus.FAILED)
    }

    private companion object {
        /** The tool timeout enforced by the executor; also bounds post-launch enrichment. */
        const val TOOL_TIMEOUT_MS = 10_000L

        /** Margin kept before [TOOL_TIMEOUT_MS] so the tool returns its result instead of timing out. */
        const val POST_LAUNCH_SAFETY_MS = 500L

        /** Part of the deadline address lookups leave for the split exit and the launch. */
        const val LAUNCH_RESERVE_MS = 4_000L


        const val TIMEOUT_HINT =
            "Nothing was sent to the navigation app because it took too long. Tell the driver and " +
                "offer to try again."

        const val OUTCOME_UNKNOWN_HINT =
            "The request was sent to the navigation app but not confirmed in time, so it may have " +
                "worked. Do not say it failed or succeeded; check route_status before retrying."

        /** D2.6: Maps guides a route the app did not start and does not expose its destination. */
        const val NEEDS_FINAL_DESTINATION_HINT =
            "Google Maps does not expose this route's destination. Ask the driver for the final " +
                "destination, then call navigate with mode=start, to=<final>, via=[<stop>]."

        /** D2.4: the multi-stop preview is on screen but guidance was not confirmed. */
        const val PREVIEW_SHOWN_HINT =
            "The route with all stops is shown in Google Maps; tell the driver to tap Start."

        /** D2.3: what `legs` mode does, so the model describes the route correctly. */
        const val LEGS_MODE_HINT =
            "Google Maps guides one stop at a time; the next leg starts automatically when you arrive."
    }
}

/** Launches [request] and logs, without content, how long resolving since [startedTickMs] and the launch took. */
private suspend fun RouteLauncherPort.launchTimed(
    request: RouteLaunchRequest,
    startedTickMs: Long,
): RouteLaunchOutcome {
    val launchedTickMs = ToolClock.System.nowMs()
    val outcome = launch(request)
    Log.i(
        TIMING_TAG,
        "navigate step: resolve=${launchedTickMs - startedTickMs}ms " +
            "launch=${ToolClock.System.nowMs() - launchedTickMs}ms mode=${request.mode}",
    )
    return outcome
}

/** Logged under RouteStarter so the LogRecorder allowlist keeps the timing line. */
private const val TIMING_TAG = "RouteStarter"

/**
 * True when [typed] repeats [location]: two or more words that all occur in it, the same text
 * apart from case and punctuation, or one a run of whole words of the other that carries a number.
 * A single word without a number ("Home", a town) never matches, even when it is the whole
 * location, because it is how the driver names own destinations.
 */
private fun isSameAddressText(typed: String, location: String): Boolean {
    val first = normalizedAddressText(typed)
    val second = normalizedAddressText(location)
    if (first.isEmpty() || second.isEmpty()) return false
    val typedWords = first.split(' ')
    if (typedWords.size == 1 && first.none { it.isDigit() }) return false
    if (typedWords.size > 1 && second.split(' ').containsAll(typedWords)) return true
    if (first == second) return true
    val (shorter, longer) = if (first.length < second.length) first to second else second to first
    return shorter.any { it.isDigit() } && " $longer ".contains(" $shorter ")
}

private fun normalizedAddressText(text: String): String =
    text.lowercase(Locale.ROOT).replace(ADDRESS_SEPARATORS, " ").trim()

private val ADDRESS_SEPARATORS = Regex("""[^\p{L}\p{N}]+""")

/**
 * The provenance of a route. The route-ended line names only the final destination, so phone
 * data behind a stop ([stops], or the destination of `add_stop`) never makes it third-party.
 */
private fun routeOrigin(mode: RouteMode, destination: ContentOrigin, stops: ContentOrigin): ContentOrigin {
    val stopOrigin = if (mode == RouteMode.ADD_STOP) stops.merge(destination) else stops
    val cappedStopOrigin = if (stopOrigin.isPhoneContent) ContentOrigin.PHONE else ContentOrigin.CAR
    return if (mode == RouteMode.ADD_STOP) cappedStopOrigin else destination.merge(cappedStopOrigin)
}

/** The tool result for a destination that could not be resolved. */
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
    val origin: ContentOrigin = ContentOrigin.CAR,
)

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
