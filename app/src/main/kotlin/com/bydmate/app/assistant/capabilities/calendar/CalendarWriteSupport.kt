package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.ports.AssistantContract
import com.bydmate.app.assistant.ports.CalendarEventsQuery
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneSelfStatus
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject

/** The resolved times of a new or changed event; all-day values are UTC midnights. */
internal data class EventTimes(
    val beginMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val startDate: LocalDate,
)

/** Which writable calendar a create goes to (Section 4.4.1). */
internal sealed interface CalendarChoice {
    data class Selected(val calendar: PhoneCalendar) : CalendarChoice
    data class Choose(val options: List<String>, val hint: String) : CalendarChoice
    data object None : CalendarChoice
}

/** A changeable event loaded from the phone, with its writable calendar. */
internal sealed interface EventLoad {
    data class Loaded(
        val entity: Entity.Event,
        val phone: PhoneEvent,
        val calendar: PhoneCalendar,
    ) : EventLoad

    data class Refused(val outcome: PlanOutcome) : EventLoad
}

/** The new times of an update: unchanged, changed, invalid, or a series moved to another day. */
internal sealed interface UpdateTimesResult {
    data class Changed(
        val beginMs: Long,
        val endMs: Long,
        val allDay: Boolean,
        val startDate: LocalDate,
    ) : UpdateTimesResult

    data object Unchanged : UpdateTimesResult
    data object Invalid : UpdateTimesResult
    data object MovesSeriesToAnotherDay : UpdateTimesResult
}

/** The inputs of the update-time computation. */
internal data class UpdateTimesInput(
    val phone: PhoneEvent,
    val zone: ZoneId,
    val startRaw: String?,
    val endRaw: String?,
    val newAllDay: Boolean,
    val durationMin: Int?,
    val nowMs: Long,
)

/** Which phone event a conflict search must not report as conflicting with itself. */
internal data class ConflictExclusion(
    val eventId: String? = null,
    val instanceBeginMs: Long? = null,
) {
    /** True when [phone] is the excluded event (or occurrence, when one is named). */
    fun matches(phone: PhoneEvent): Boolean =
        eventId != null && phone.eventId == eventId &&
            (instanceBeginMs == null || phone.beginMs == instanceBeginMs)
}

/** Resolves the times of a create; null when the `start`, `end` or `duration_min` is invalid. */
internal fun resolveCreateTimes(
    args: ValidatedArgs,
    start: CalendarTimeParser.ParsedStart,
    zone: ZoneId,
    defaultMinutes: Int,
): EventTimes? {
    return when (start) {
        CalendarTimeParser.ParsedStart.Invalid -> null
        is CalendarTimeParser.ParsedStart.AllDay -> {
            val endRaw = args.string("end")?.trim()?.takeIf { it.isNotEmpty() }
            val endDate = if (endRaw == null) {
                start.date
            } else {
                CalendarTimeParser.parseDateOnly(endRaw) ?: return null
            }
            if (endDate < start.date) return null
            EventTimes(
                beginMs = CalendarTimeParser.utcMidnight(start.date),
                endMs = CalendarTimeParser.utcMidnight(endDate.plusDays(1)),
                allDay = true,
                startDate = start.date,
            )
        }
        is CalendarTimeParser.ParsedStart.Timed -> resolveTimedCreate(args, start.beginMs, zone, defaultMinutes)
    }
}

private fun resolveTimedCreate(
    args: ValidatedArgs,
    beginMs: Long,
    zone: ZoneId,
    defaultMinutes: Int,
): EventTimes? {
    val endMs = when {
        args.has("end") -> args.string("end")?.let { CalendarTimeParser.parseEnd(it, zone, beginMs) } ?: return null
        args.has("duration_min") -> {
            val duration = args.int("duration_min") ?: return null
            if (duration <= 0) return null
            beginMs + duration * MILLIS_PER_MINUTE
        }
        else -> beginMs + defaultMinutes * MILLIS_PER_MINUTE
    }
    if (endMs <= beginMs) return null
    return EventTimes(
        beginMs = beginMs,
        endMs = endMs,
        allDay = false,
        startDate = CalendarTimeParser.dateOf(beginMs, allDay = false, zone = zone),
    )
}

/**
 * Picks the calendar of a create (Section 4.4.1): the named calendar when writable, else the
 * configured default, else `choose_calendar` with the writable calendar names. A default that
 * no longer exists (or is not writable) asks the driver again; a work account is never chosen
 * automatically without being the configured default.
 */
internal fun resolveWritableCalendar(
    args: ValidatedArgs,
    defaultCalendarId: String?,
    calendars: List<PhoneCalendar>,
): CalendarChoice {
    val writable = calendars.filter { it.writable }
    if (writable.isEmpty()) return CalendarChoice.None
    val options = writable.map { ContextSanitizer.name(it.name) }
    val wanted = args.string("calendar")?.trim().orEmpty()
    if (wanted.isNotEmpty()) {
        val match = writable.singleOrNull { it.name.equals(wanted, ignoreCase = true) }
        return if (match != null) {
            CalendarChoice.Selected(match)
        } else {
            CalendarChoice.Choose(options, UNMATCHED_CALENDAR_HINT)
        }
    }
    val selected = defaultCalendarId?.let { id -> writable.firstOrNull { it.calendarId == id } }
    return if (selected != null) CalendarChoice.Selected(selected) else CalendarChoice.Choose(options, CHOOSE_CALENDAR_HINT)
}

/**
 * Computes the new times of an update (Section 4.4.5). Without any time field the result is
 * [UpdateTimesResult.Unchanged]. A start without an end keeps the original duration; an all-day
 * range uses UTC midnights and an end date that includes its last day, like a create.
 */
internal fun computeUpdateTimes(input: UpdateTimesInput): UpdateTimesResult {
    val touched = input.startRaw != null || input.endRaw != null || input.newAllDay != input.phone.allDay ||
        input.durationMin != null
    if (!touched) return UpdateTimesResult.Unchanged
    val allDay = input.newAllDay
    val beginMs = resolveNewBegin(input, allDay) ?: return UpdateTimesResult.Invalid
    val endMs = resolveNewEnd(input, allDay, beginMs) ?: return UpdateTimesResult.Invalid
    if (endMs <= beginMs) return UpdateTimesResult.Invalid
    return UpdateTimesResult.Changed(
        beginMs = beginMs,
        endMs = endMs,
        allDay = allDay,
        startDate = CalendarTimeParser.dateOf(beginMs, allDay = allDay, zone = input.zone),
    )
}

private fun resolveNewBegin(input: UpdateTimesInput, allDay: Boolean): Long? {
    input.startRaw?.let { raw ->
        return when (val parsed = CalendarTimeParser.parseStart(raw, allDay, input.zone, input.nowMs)) {
            is CalendarTimeParser.ParsedStart.Timed -> parsed.beginMs
            is CalendarTimeParser.ParsedStart.AllDay -> CalendarTimeParser.utcMidnight(parsed.date)
            CalendarTimeParser.ParsedStart.Invalid -> null
        }
    }
    val phone = input.phone
    return when {
        allDay && phone.allDay -> phone.beginMs
        allDay -> {
            val date = CalendarTimeParser.dateOf(phone.beginMs, allDay = false, zone = input.zone)
            CalendarTimeParser.utcMidnight(date)
        }
        phone.allDay -> {
            val date = CalendarTimeParser.dateOf(phone.beginMs, allDay = true, zone = input.zone)
            date.atStartOfDay(input.zone).toInstant().toEpochMilli()
        }
        else -> phone.beginMs
    }
}

private fun resolveNewEnd(input: UpdateTimesInput, allDay: Boolean, beginMs: Long): Long? {
    input.endRaw?.let { raw ->
        if (!allDay) return CalendarTimeParser.parseEnd(raw, input.zone, beginMs)
        val startDate = CalendarTimeParser.dateOf(beginMs, allDay = true, zone = input.zone)
        val endDate = CalendarTimeParser.parseDateOnly(raw) ?: return null
        if (endDate < startDate) return null
        return CalendarTimeParser.utcMidnight(endDate.plusDays(1))
    }
    input.durationMin?.let { duration ->
        if (duration <= 0) return null
        if (!allDay) return beginMs + duration * MILLIS_PER_MINUTE
        val days = ((duration + MINUTES_PER_DAY - 1) / MINUTES_PER_DAY).coerceAtLeast(1)
        return beginMs + days * MILLIS_PER_DAY
    }
    val originalDurationMs = (input.phone.endMs - input.phone.beginMs).coerceAtLeast(0L)
    if (!allDay) return beginMs + originalDurationMs
    val days = ((originalDurationMs.coerceAtLeast(1L) + MILLIS_PER_DAY - 1) / MILLIS_PER_DAY).coerceAtLeast(1L)
    return beginMs + days * MILLIS_PER_DAY
}

/**
 * Loads the event of a `ref` argument from the phone and checks that the car may change it
 * (Section 4.4.5): the driver must be its organizer, it must have no other attendees, and its
 * calendar must be writable. Each refusal carries the Appendix A status and its hint.
 */
internal suspend fun loadChangeableEvent(
    port: CalendarPort,
    service: CalendarReadPort,
    refRaw: String,
    scope: CapabilityScope,
): EventLoad {
    val ref = EntityRef.parseOrNull(refRaw)?.takeIf { it.kind == EntityKind.EVENT }
        ?: return EventLoad.Refused(PlanOutcome.InvalidArgs(REF_KIND_HINT))
    val entity = scope.entities.event(ref)
        ?: return EventLoad.Refused(
            PlanOutcome.Rejected(CalendarChangeStatus.NOT_FOUND, CalendarLinkHints.EVENT_NOT_IN_CONVERSATION_HINT),
        )
    val eventId = entity.eventId
        ?: return EventLoad.Refused(
            PlanOutcome.Rejected(CalendarChangeStatus.NOT_FOUND, CalendarLinkHints.EVENT_GONE_HINT),
        )
    val phone = when (val result = port.event(eventId, instanceBeginMs = entity.instanceBeginMs, notes = false)) {
        is LinkResult.Ok -> result.value
        is LinkResult.Err -> {
            val outcome = if (result.failure.status == LinkStatus.NOT_FOUND) {
                PlanOutcome.Rejected(CalendarChangeStatus.NOT_FOUND, CalendarLinkHints.EVENT_GONE_HINT)
            } else {
                CalendarLinkHints.writeRejection(result.failure)
            }
            return EventLoad.Refused(outcome)
        }
    }
    if (phone.organizer?.takeIf { !it.self } != null) {
        return EventLoad.Refused(
            PlanOutcome.Rejected(CalendarChangeStatus.NOT_ORGANIZER, CalendarLinkHints.NOT_ORGANIZER_HINT),
        )
    }
    if (phone.attendeeCount > 0 || phone.attendees.any { !it.self }) {
        return EventLoad.Refused(
            PlanOutcome.Rejected(CalendarChangeStatus.HAS_ATTENDEES, CalendarLinkHints.HAS_ATTENDEES_HINT),
        )
    }
    val calendars = when (val result = service.calendars()) {
        is LinkResult.Ok -> result.value
        is LinkResult.Err -> return EventLoad.Refused(CalendarLinkHints.writeRejection(result.failure))
    }
    val calendar = calendars.firstOrNull { it.calendarId == phone.calendarId }
    if (calendar == null || !calendar.writable) {
        return EventLoad.Refused(
            PlanOutcome.Rejected(CalendarChangeStatus.READ_ONLY_CALENDAR, CalendarLinkHints.READ_ONLY_CALENDAR_HINT),
        )
    }
    return EventLoad.Loaded(entity = entity, phone = phone, calendar = calendar)
}

/**
 * Events that overlap `[beginMs, endMs)` on the visible calendars, as `{ref, title, start}`
 * entries for the proposal result (Section 4.4.5). A failed look-ahead is ignored: conflicts
 * are advisory and must not block the proposal.
 */
@Suppress("LongParameterList") // the window, exclusion, zone and entity context are all distinct inputs
internal suspend fun findConflicts(
    port: CalendarPort,
    settings: AssistantSettings,
    clockSync: LinkClockSync,
    beginMs: Long,
    endMs: Long,
    exclusion: ConflictExclusion,
    zone: ZoneId,
    store: EntityStore,
    turnId: Long,
): List<Map<String, Any?>> {
    if (endMs <= beginMs) return emptyList()
    val visible = settings.calendarVisibleIds()
    val result = port.events(
        CalendarEventsQuery(
            fromMs = beginMs,
            toMs = endMs,
            tz = clockSync.phoneTz(),
            calendarIds = visible.takeIf { it.isNotEmpty() }?.toList(),
            limit = AssistantContract.CALENDAR_EVENTS_LIMIT_MAX,
        ),
    )
    val events = (result as? LinkResult.Ok)?.value?.events ?: return emptyList()
    return events.asSequence()
        .filter { it.beginMs < endMs && it.endMs > beginMs }
        .filter { it.status != PhoneEventStatus.CANCELLED && it.selfStatus != PhoneSelfStatus.DECLINED }
        .filter { visible.isEmpty() || it.calendarId in visible }
        .filterNot { exclusion.matches(it) }
        .take(MAX_CONFLICTS)
        .map { phone ->
            val stored = CalendarEventMapper.map(phone, calendarName = null, store = store, turnId = turnId)
            store.put(stored)
            linkedMapOf<String, Any?>(
                "ref" to stored.ref.value,
                "title" to ContextSanitizer.title(phone.title),
                "start" to if (phone.allDay) {
                    ALL_DAY_CONFLICT_TEXT
                } else {
                    CalendarTimeParser.formatClock(phone.beginMs, zone)
                },
            )
        }
        .toList()
}

/**
 * The normalized card arguments of a calendar proposal (one value per key,
 * [ProposalArguments]): `action`, `title`, `start_ms`, `end_ms` for timed items, `all_day` for
 * all-day items, and `location` and `calendar` when known. The calendar id is never part of it.
 * Values keep the schema limits of the write ([WRITE_TITLE_MAX_CHARS],
 * [WRITE_LOCATION_MAX_CHARS]) with control and format characters stripped; the card factory
 * applies its own display cap.
 */
@Suppress("LongParameterList") // one argument per card field (ProposalArguments keys)
internal fun buildProposalArgs(
    action: String,
    title: String,
    startMs: Long,
    endMs: Long?,
    allDay: Boolean,
    location: String?,
    calendar: String,
): String {
    val json = JSONObject()
    json.put(ProposalArguments.ACTION, action)
    json.put(ProposalArguments.TITLE, ContextSanitizer.clean(title, WRITE_TITLE_MAX_CHARS))
    json.put(ProposalArguments.START_MS, startMs)
    if (!allDay && endMs != null) json.put(ProposalArguments.END_MS, endMs)
    if (allDay) json.put(ProposalArguments.ALL_DAY, true)
    if (!location.isNullOrBlank()) {
        val cleaned = ContextSanitizer.clean(location, WRITE_LOCATION_MAX_CHARS)
        if (cleaned.isNotEmpty()) json.put(ProposalArguments.LOCATION, cleaned)
    }
    if (calendar.isNotBlank()) {
        json.put(ProposalArguments.CALENDAR, ContextSanitizer.clean(calendar, ContextSanitizer.MAX_NAME_CHARS))
    }
    return json.toString()
}

/** The hint that tells the agent how to ask for confirmation, mentioning any conflict. */
internal fun proposalHint(summary: String, hasConflict: Boolean): String {
    val conflict = if (hasConflict) "Mention the conflict. " else ""
    return "Ask the driver to confirm: \"$summary?\". ${conflict}After a yes call confirm."
}

private const val MILLIS_PER_MINUTE = 60_000L

private const val MINUTES_PER_DAY = 24 * 60

private const val MILLIS_PER_DAY = 24 * 60 * 60_000L

/** Conflicts listed in one proposal result at most. */
internal const val MAX_CONFLICTS = 8

/** Longest event title written to the phone; the `calendar_change.title` schema limit. */
internal const val WRITE_TITLE_MAX_CHARS = 80

/** Longest location written to the phone; the `calendar_change.location` schema limit. */
internal const val WRITE_LOCATION_MAX_CHARS = 160

internal const val ACTION_CREATE = "create"
internal const val ACTION_UPDATE = "update"
internal const val ACTION_DELETE = "delete"

internal const val CHOOSE_CALENDAR_HINT = "Ask which calendar; then call again with calendar."

internal const val UNMATCHED_CALENDAR_HINT =
    "That calendar isn't available for new events. Ask which calendar; then call again with calendar."

private const val REF_KIND_HINT = "Parameter \"ref\" must be an event ref (e1...) from calendar."

private const val ALL_DAY_CONFLICT_TEXT = "all day"
