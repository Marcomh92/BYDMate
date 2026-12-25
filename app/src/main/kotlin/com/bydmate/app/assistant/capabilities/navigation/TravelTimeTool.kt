package com.bydmate.app.assistant.capabilities.navigation

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.LinkCalendarCache
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import java.time.ZoneId
import javax.inject.Inject
import java.util.Locale

/** Wire statuses of `travel_time` (Section 4.7, Appendix A). */
enum class TravelTimeStatus {
    ESTIMATED,
    MULTIPLE,
    HOME_NOT_SET,
    WORK_NOT_SET,
    NOT_FOUND,
    NO_LOCATION,
    KEY_MISSING,
    TIMEOUT,
    UNAVAILABLE,
    FAILED,
}

/**
 * `travel_time`: driving time and distance from here to a destination without starting a route,
 * plus the battery verdict when the service can assess it (Section 4.7, Appendix A).
 *
 * `to` uses the same forms as `navigate` (resolved by [DestinationResolver]); an ambiguous spoken
 * address returns `multiple` with `a<n>` refs. `depart_at` is an optional `HH:MM` today. An
 * event ref obeys its calendar's detail level (D-13): a `busy` event has no place, so the
 * result is `no_location`.
 */
@Suppress("LongParameterList") // injected tool collaborators; the optional calendar projection ports default to null in direct tests
class TravelTimeTool @Inject constructor(
    private val travelTime: TravelTimePort,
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
    override val name: String = "travel_time"

    override val description: String =
        "Driving time and distance from here to a place without starting a route, and whether the " +
            "battery is enough. Use when the driver asks how long or how far it is to somewhere. " +
            "to: same forms as navigate, including an event ref."

    override val schema: ToolSchema = ToolSchema {
        string("to", maxLength = 160)
        string("depart_at", "HH:MM today; default now", maxLength = 20)
        required("to")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        timeoutMs = 8_000L,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val rawTo = args.string("to")?.trim().orEmpty()
        if (rawTo.isEmpty()) return ToolResult.invalidArgs("Parameter \"to\" must not be blank.")
        val rawDepart = args.string("depart_at")?.trim()?.takeIf { it.isNotEmpty() }
        val departAt = rawDepart?.let { normalizeDepartAt(it) }
        if (rawDepart != null && departAt == null) {
            return ToolResult.invalidArgs("Parameter \"depart_at\" must be HH:MM today.")
        }
        val resolver = DestinationResolver(
            scope, routeLauncher, memory, savedPlaces, contacts,
            language = settings::voiceLanguage,
            navigatorId = settings::routeNavigator,
            eventDetail = eventDetailLookup(settings, calendarCache),
            zone = { phoneTime?.calendarZone() ?: ZoneId.systemDefault() },
        )
        val destination = when (val resolved = resolver.resolve(rawTo)) {
            is DestinationResolution.Resolved -> resolved.destination
            is DestinationResolution.Candidates -> return multipleResult(resolved, scope)
            is DestinationResolution.Failure -> return failure(resolved.reason)
        }
        return when (val outcome = travelTime.estimate(TravelTimeRequest(destination, departAt))) {
            is TravelTimeOutcome.Failure -> failure(outcome.reason)
            is TravelTimeOutcome.Estimate -> estimateResult(destination.label, departAt, outcome.estimate)
        }
    }

    private fun multipleResult(resolved: DestinationResolution.Candidates, scope: CapabilityScope): ToolResult {
        val entities = registerAddressCandidates(resolved.candidates, resolved.backend, name, scope)
        return ToolResult.ok(
            TravelTimeStatus.MULTIPLE,
            "matches" to entities.map { ModelViews.addressView(it).toPayload() },
            "total_found" to entities.size,
        )
    }

    private fun estimateResult(label: String, departAt: String?, estimate: TravelTimeEstimate): ToolResult =
        ToolResult.ok(
            TravelTimeStatus.ESTIMATED,
            "to" to label,
            "depart_at" to departAt,
            "minutes" to estimate.minutes,
            "km" to estimate.km,
            "range_ok" to estimate.rangeOk,
            "arrival_battery_pct" to estimate.arrivalBatteryPct,
        )

    private fun failure(reason: DestinationFailure): ToolResult = when (reason) {
        DestinationFailure.HOME_NOT_SET -> ToolResult.fail(
            TravelTimeStatus.HOME_NOT_SET,
            hint = "Ask for the home address, then call set_place first.",
        )
        DestinationFailure.WORK_NOT_SET -> ToolResult.fail(
            TravelTimeStatus.WORK_NOT_SET,
            hint = "Ask for the work address, then call set_place first.",
        )
        DestinationFailure.NOT_FOUND, DestinationFailure.WAYPOINT_AMBIGUOUS -> ToolResult.fail(
            TravelTimeStatus.NOT_FOUND,
            hint = "The destination was not found. Ask the driver for the full address or a place name.",
        )
        DestinationFailure.NO_ADDRESS -> ToolResult.fail(
            TravelTimeStatus.NOT_FOUND,
            hint = "That contact has no saved address. Ask for the address.",
        )
        DestinationFailure.NO_LOCATION -> ToolResult.fail(TravelTimeStatus.NO_LOCATION)
        DestinationFailure.KEY_MISSING -> ToolResult.fail(TravelTimeStatus.KEY_MISSING)
        DestinationFailure.TIMEOUT -> ToolResult.fail(TravelTimeStatus.TIMEOUT)
        DestinationFailure.UNAVAILABLE -> ToolResult.fail(TravelTimeStatus.UNAVAILABLE)
        DestinationFailure.FAILED -> ToolResult.fail(TravelTimeStatus.FAILED)
    }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(TravelTimeStatus.NOT_FOUND)
        PortFailure.NO_LOCATION -> ToolResult.fail(TravelTimeStatus.NO_LOCATION)
        PortFailure.KEY_MISSING -> ToolResult.fail(TravelTimeStatus.KEY_MISSING)
        PortFailure.TIMEOUT -> ToolResult.fail(TravelTimeStatus.TIMEOUT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(TravelTimeStatus.UNAVAILABLE)
        else -> ToolResult.fail(TravelTimeStatus.FAILED)
    }

    /** Normalizes `H:MM` or `HH:MM` to `HH:MM`, or returns null when it is not a valid time today. */
    private fun normalizeDepartAt(text: String): String? {
        val match = DEPART_AT.matchEntire(text) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return String.format(Locale.ROOT, "%02d:%02d", hour, minute)
    }

    private companion object {
        val DEPART_AT = Regex("""(\d{1,2}):(\d{2})""")
    }
}
