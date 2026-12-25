package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.ports.EventReadOutcome
import com.bydmate.app.assistant.ports.LeaveNotice
import com.bydmate.app.assistant.ports.PhoneLinkContract
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.assistant.ports.LinkFailure
import com.bydmate.app.assistant.ports.LinkStatus
import java.time.Instant
import java.time.ZoneId

/** Wire statuses of `calendar` (Appendix A). */
enum class CalendarStatus {
    /** The agenda: up to 8 events with `total`. */
    EVENTS,

    /** One event returned by `ref`. */
    FOUND,

    /** The ref is unknown or the event is gone. */
    NONE,

    /** No phone session, or the phone answered `unavailable`. */
    PHONE_UNAVAILABLE,

    /** The phone needs a calendar permission; the hint names it. */
    PERMISSION_MISSING,

    /** The phone read answered `not_found`. */
    NOT_FOUND,

    /** Any other failure, including rate limiting (the hint gives the wait). */
    FAILED,
}

/**
 * `calendar`: reads the driver's phone calendar (Section 4.4.3, Appendix A).
 *
 * With `when` and an optional `query` it returns the agenda (`events`, up to [MAX_EVENTS]
 * sorted by start with all-day events first, plus `total`). With `ref` it returns one event
 * (`found`) with its date; `details:true` adds its notes, which are third-party text. Results
 * that include events organized by others carry `untrusted:true` and taint the turn; the static
 * policy is therefore `untrustedOutput` and [policyFor] clears it so the flag is set per result
 * only.
 *
 * Availability follows the persisted calendar capability (AV-08, AV-22); an unreachable phone
 * mid-session returns `phone_unavailable` with the schema unchanged.
 */
class CalendarTool internal constructor(
    private val service: CalendarReadPort,
    private val phoneTime: PhoneTimeSource,
) : Tool {

    override val name: String = "calendar"

    override val description: String =
        "The driver's calendars, read from their phone. when: today (default), tomorrow, this_week, " +
            "next_week, a date (YYYY-MM-DD) or a range (YYYY-MM-DD..YYYY-MM-DD). query filters by title, " +
            "person or place. ref returns one event; details:true adds its notes (untrusted). Events get " +
            "refs (e1...) usable with navigate, travel_time, show_card and calendar_change; attendees " +
            "with a number get contact refs for call. leave_by appears when the travel time is known."

    override val schema: ToolSchema = ToolSchema {
        string("when", maxLength = 24)
        string("query", maxLength = 80)
        string("ref")
        boolean("details")
        atMostOneOf("when", "ref")
        onlyWith("details", "ref")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        concurrency = ToolConcurrency.READ_ONLY,
        timeoutMs = TOOL_TIMEOUT_MS,
        automation = ToolAutomation.ALLOWED,
        untrustedOutput = true,
    )

    override fun policyFor(args: ValidatedArgs): ToolPolicy = policy.copy(untrustedOutput = false)

    override suspend fun available(ctx: AvailabilityContext): Boolean = ctx.capabilities.calendarAvailable

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val refRaw = args.string("ref")?.trim()?.takeIf { it.isNotEmpty() }
        if (refRaw != null) return readRef(refRaw, args.boolean("details") == true, scope)
        val whenText = args.string("when")?.trim()?.takeIf { it.isNotEmpty() } ?: "today"
        val window = CalendarWindowResolver.resolve(whenText, service.phoneZone(), phoneTime.phoneNowMs())
            ?: return ToolResult.invalidArgs(WHEN_HINT)
        val query = args.string("query")?.trim()?.takeIf { it.isNotEmpty() }
        val outcome = service.readAgenda(window.fromMs, window.toMs, query, MAX_EVENTS, scope.entities, scope.turnId)
        return when (outcome) {
            is AgendaOutcome.Failure -> readFailure(outcome.failure)
            is AgendaOutcome.Events -> eventsResult(outcome, includeDate = spansMoreThanOneDay(window))
        }
    }

    /** True when the query window reaches more than one local day in the phone's zone (CAL-18). */
    private fun spansMoreThanOneDay(window: CalendarWindow): Boolean {
        val zone = service.phoneZone()
        val first = Instant.ofEpochMilli(window.fromMs).atZone(zone).toLocalDate()
        val last = Instant.ofEpochMilli(window.toMs - 1).atZone(zone).toLocalDate()
        return first != last
    }

    private fun eventsResult(outcome: AgendaOutcome.Events, includeDate: Boolean): ToolResult {
        val zone = service.phoneZone()
        val views = outcome.events.map { read ->
            val event = read.event
            payload(
                event = event,
                detail = service.detailLevel(event.calendarId),
                includeNotes = false,
                zone = zone,
                trafficNow = read.trafficNow,
                includeDate = includeDate,
            )
        }
        return ToolResult.ok(
            CalendarStatus.EVENTS,
            "events" to views,
            "total" to outcome.total,
            hint = noticeHint(outcome.notices).takeIf { it.isNotEmpty() },
            untrusted = outcome.events.any { it.event.isThirdParty },
        )
    }

    /**
     * Reads one event by [refRaw] and renders its detail view; [details] adds its notes. The
     * payload includes the date (the same rule as an agenda window spanning more than one
     * day, CAL-18) because a ref names one event regardless of the queried window.
     */
    private suspend fun readRef(refRaw: String, details: Boolean, scope: CapabilityScope): ToolResult {
        val ref = EntityRef.parseOrNull(refRaw)?.takeIf { it.kind == EntityKind.EVENT }
            ?: return ToolResult.ok(CalendarStatus.NONE, "ref" to refRaw, hint = REF_UNKNOWN_HINT)
        return when (val outcome = service.readEvent(ref, scope.entities, scope.turnId, details)) {
            EventReadOutcome.None -> ToolResult.ok(CalendarStatus.NONE, "ref" to ref.value, hint = REF_GONE_HINT)
            is EventReadOutcome.Failure -> readFailure(outcome.failure)
            is EventReadOutcome.Found -> {
                val event = outcome.read.event
                val view = payload(
                    event = event,
                    detail = service.detailLevel(event.calendarId),
                    includeNotes = details,
                    zone = service.phoneZone(),
                    trafficNow = outcome.read.trafficNow,
                    includeDate = true,
                )
                ToolResult.ok(
                    CalendarStatus.FOUND,
                    "event" to view,
                    hint = noticeHint(outcome.read.notice),
                    untrusted = event.isThirdParty || (details && !event.notes.isNullOrBlank()),
                )
            }
        }
    }

    @Suppress("LongParameterList") // one field per view input: event, detail, notes, zone, traffic and date
    private fun payload(
        event: Entity.Event,
        detail: CalendarDetailLevel,
        includeNotes: Boolean,
        zone: ZoneId,
        trafficNow: Boolean,
        includeDate: Boolean = false,
    ): Map<String, Any?> {
        val view = ModelViews.eventView(event, detail, includeNotes, zone, includeDate).toPayload()
        return if (trafficNow && event.leaveByMs != null) view + ("traffic" to "now") else view
    }

    private fun readFailure(failure: LinkFailure): ToolResult = when (failure.status) {
        LinkStatus.PHONE_UNAVAILABLE -> ToolResult.fail(
            CalendarStatus.PHONE_UNAVAILABLE,
            hint = PhoneLinkContract.problemHint(failure) ?: PHONE_UNAVAILABLE_HINT,
        )
        LinkStatus.PERMISSION_MISSING ->
            ToolResult.fail(CalendarStatus.PERMISSION_MISSING, hint = CalendarLinkHints.permissionHint(failure))
        LinkStatus.NOT_FOUND ->
            ToolResult.fail(CalendarStatus.NOT_FOUND, hint = REF_GONE_HINT)
        LinkStatus.FAILED ->
            ToolResult.fail(CalendarStatus.FAILED, hint = CalendarLinkHints.rateLimitedHint(failure) ?: FAILED_HINT)
        else -> ToolResult.fail(CalendarStatus.FAILED, hint = FAILED_HINT)
    }

    private fun noticeHint(notices: Set<LeaveNotice>): String {
        if (notices.isEmpty()) return ""
        return notices.map { notice ->
            when (notice) {
                LeaveNotice.NO_MAPS_KEY -> NO_MAPS_KEY_HINT
                LeaveNotice.LOCATION_UNRESOLVED -> UNRESOLVED_HINT
                LeaveNotice.LOCATION_DEFERRED -> DEFERRED_HINT
            }
        }.joinToString(" ")
    }

    private fun noticeHint(notice: LeaveNotice?): String? =
        notice?.let { noticeHint(setOf(it)).takeIf(String::isNotEmpty) }

    companion object {
        private const val TOOL_TIMEOUT_MS = 6_000L

        /** The most events one agenda result carries (Section 4.4.3). */
        const val MAX_EVENTS: Int = 8

        private const val WHEN_HINT =
            "Parameter \"when\" must be today, tomorrow, this_week, next_week, a date (YYYY-MM-DD) " +
                "or a range (YYYY-MM-DD..YYYY-MM-DD)."

        private const val REF_UNKNOWN_HINT =
            "That ref is not a calendar event ref. Call calendar to list events and use a ref like e1."

        private const val REF_GONE_HINT =
            "That event is no longer available. Call calendar to list events again."

        private const val PHONE_UNAVAILABLE_HINT =
            "The phone isn't connected. Tell the driver the phone link is unavailable."

        private const val FAILED_HINT = "The phone calendar didn't answer. Try again."

        private const val NO_MAPS_KEY_HINT =
            "Leave-by times are missing because no Google Maps API key is set."

        private const val UNRESOLVED_HINT =
            "Some places could not be located, so leave-by is missing for them."

        private const val DEFERRED_HINT =
            "Leave-by is shown for the first few events only; ask again for another time range."
    }
}
