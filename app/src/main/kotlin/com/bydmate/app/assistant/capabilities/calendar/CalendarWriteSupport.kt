@file:Suppress("TooManyFunctions") // the shared write helpers of planning, loading, conflicts and proposal arguments

package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.ProjectedEvent
import com.bydmate.app.assistant.ports.AssistantContract
import com.bydmate.app.assistant.ports.CalendarEventsQuery
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.ports.LinkClockSync
import com.bydmate.app.assistant.ports.LinkStatus
import com.bydmate.app.assistant.ports.PhoneAvailability
import com.bydmate.app.assistant.ports.PhoneCalendar
import com.bydmate.app.assistant.ports.PhoneEvent
import com.bydmate.app.assistant.ports.PhoneEventStatus
import com.bydmate.app.assistant.ports.PhoneSelfStatus
import com.bydmate.app.assistant.ports.foldResult
import com.bydmate.app.assistant.ports.valueOrNull
import com.bydmate.app.assistant.tools.ValidatedArgs
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import org.json.JSONObject

/** The resolved times of a new or changed event; all-day values are UTC midnights. */
internal data class EventTimes(
    val beginMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val startDate: LocalDate,
)

/**
 * [times] moved to the following Monday when it starts on a weekend, keeping the clock time and
 * length; unchanged otherwise. A `weekdays` rule must include its start day (LP.9).
 */
internal fun onWeekday(times: EventTimes, zone: ZoneId): EventTimes {
    val days = when (times.startDate.dayOfWeek) {
        DayOfWeek.SATURDAY -> 2L
        DayOfWeek.SUNDAY -> 1L
        else -> return times
    }
    // All-day instants are UTC midnights (LP.8), so their days have no daylight-saving shifts.
    val shiftZone = if (times.allDay) ZoneOffset.UTC else zone
    fun shifted(ms: Long): Long = Instant.ofEpochMilli(ms).atZone(shiftZone).plusDays(days).toInstant().toEpochMilli()
    return EventTimes(
        beginMs = shifted(times.beginMs),
        endMs = shifted(times.endMs),
        allDay = times.allDay,
        startDate = times.startDate.plusDays(days),
    )
}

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
        val calendars: List<PhoneCalendar> = emptyList(),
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
 * configured default, else `choose_calendar` with the writable calendars' distinct labels
 * [CalendarWriteLabels]. A default that no longer exists (or is not writable) asks the driver
 * again; a work account is never chosen automatically without being the configured default.
 * `calendar` matches a distinct label (or a name only when it is unambiguous), so calendars that
 * share a name can be chosen and two equal names never select one silently (CAL-08).
 */
internal fun resolveWritableCalendar(
    args: ValidatedArgs,
    defaultCalendarId: String?,
    calendars: List<PhoneCalendar>,
): CalendarChoice {
    val writable = calendars.filter { it.writable }
    if (writable.isEmpty()) return CalendarChoice.None
    val labels = CalendarWriteLabels.labels(calendars)
    val options = writable.map { calendar -> labels[calendar.calendarId] ?: ContextSanitizer.name(calendar.name) }
    val wanted = args.string("calendar")?.trim().orEmpty()
    if (wanted.isNotEmpty()) {
        val match = writable.singleOrNull { calendar ->
            labels[calendar.calendarId]?.equals(wanted, ignoreCase = true) == true
        } ?: writable.singleOrNull { it.name.equals(wanted, ignoreCase = true) }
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
 * [UpdateTimesResult.Unchanged]. A time-only start of a timed event stays on the event's own
 * date; a start without an end keeps the original duration; an all-day range uses UTC midnights
 * and an end date that includes its last day, like a create.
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
        if (!allDay) {
            val eventDate = CalendarTimeParser.dateOf(input.phone.beginMs, input.phone.allDay, input.zone)
            CalendarTimeParser.atClockOn(raw, eventDate, input.zone)?.let { return it }
        }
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
    val phone = port.event(eventId, instanceBeginMs = entity.instanceBeginMs, notes = false).foldResult(
        onOk = { it },
        onErr = { failure ->
            val outcome = if (failure.status == LinkStatus.NOT_FOUND) {
                PlanOutcome.Rejected(CalendarChangeStatus.NOT_FOUND, CalendarLinkHints.EVENT_GONE_HINT)
            } else {
                CalendarLinkHints.writeRejection(failure)
            }
            return EventLoad.Refused(outcome)
        },
    )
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
    val calendars = service.calendars().foldResult(
        onOk = { it },
        onErr = { failure -> return EventLoad.Refused(CalendarLinkHints.writeRejection(failure)) },
    )
    val calendar = calendars.firstOrNull { it.calendarId == phone.calendarId }
    if (calendar == null || !calendar.writable) {
        return EventLoad.Refused(
            PlanOutcome.Rejected(CalendarChangeStatus.READ_ONLY_CALENDAR, CalendarLinkHints.READ_ONLY_CALENDAR_HINT),
        )
    }
    return EventLoad.Loaded(entity = entity, phone = phone, calendar = calendar, calendars = calendars)
}

/**
 * The overlapping events of a proposal: the `{ref, title, start}` [entries] of its result, and
 * [hasThirdPartyText] when any listed event carries text written by someone else (D-9).
 */
internal data class Conflicts(
    val entries: List<Map<String, Any?>> = emptyList(),
    val hasThirdPartyText: Boolean = false,
)

/**
 * Events that overlap `[beginMs, endMs)` on the visible calendars (Section 4.4.5). Only busy,
 * timed events count as conflicts (CAL-19): all-day and free/tentative items are ignored. A
 * failed look-ahead is ignored: conflicts are advisory and must not block the proposal.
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
    calendars: List<PhoneCalendar> = emptyList(),
): Conflicts {
    if (endMs <= beginMs) return Conflicts()
    val visible = effectiveVisibleCalendarIds(settings.calendarVisibleIds(), calendars)
    val result = port.events(
        CalendarEventsQuery(
            fromMs = beginMs,
            toMs = endMs,
            tz = clockSync.phoneTz(),
            calendarIds = visible.takeIf { it.isNotEmpty() }?.toList(),
            limit = AssistantContract.CALENDAR_EVENTS_LIMIT_MAX,
        ),
    )
    val events = result.valueOrNull()?.events ?: return Conflicts()
    var hasThirdPartyText = false
    val entries = events.asSequence()
        .filter { it.beginMs < endMs && it.endMs > beginMs }
        .filter { it.status != PhoneEventStatus.CANCELLED && it.selfStatus != PhoneSelfStatus.DECLINED }
        .filter { visible.isEmpty() || it.calendarId in visible }
        .filter { !it.allDay && it.availability == PhoneAvailability.BUSY }
        .filterNot { exclusion.matches(it) }
        .take(MAX_CONFLICTS)
        .map { phone ->
            val stored = CalendarEventMapper.map(phone, calendarName = null, store = store, turnId = turnId)
            store.put(stored)
            if (stored.isThirdParty) hasThirdPartyText = true
            val projected = CalendarEventProjection.project(
                stored,
                effectiveCalendarDetailLevel(settings, phone.calendarId, calendars),
                zone,
            )
            val title = if (projected.isBusyOnly) {
                ProjectedEvent.BUSY_LABEL
            } else {
                projected.title?.let { ContextSanitizer.title(it) }
            }
            linkedMapOf<String, Any?>(
                "ref" to stored.ref.value,
                "start" to CalendarTimeParser.formatClock(phone.beginMs, zone),
            ).also { entry -> if (title != null) entry["title"] = title }
        }
        .toList()
    return Conflicts(entries, hasThirdPartyText)
}

/**
 * The repeat label of an existing event: its rule's [repeatLabel], or [REPEAT_UNKNOWN] for a
 * repeating event whose rule is missing or unreadable; null when the event doesn't repeat.
 */
internal fun seriesLabel(phone: PhoneEvent): String? =
    if (phone.recurring) repeatLabel(phone.rrule) ?: REPEAT_UNKNOWN else null

/**
 * Human repeat-rule label of [rrule] (`daily`, `weekdays`, `weekly`, `monthly`, `yearly`, or
 * `every 2 weeks` for an interval above 1); null when the rule has no known frequency.
 */
internal fun repeatLabel(rrule: String?): String? {
    val rule = rrule?.trim().orEmpty()
    if (rule.isEmpty()) return null
    val parts = rule.split(';').associate { part ->
        part.substringBefore('=', "").trim().uppercase(Locale.ROOT) to
            part.substringAfter('=', "").trim().uppercase(Locale.ROOT)
    }
    val interval = parts["INTERVAL"]?.toIntOrNull() ?: 1
    val every = "every $interval "
    return when (parts["FREQ"]) {
        "DAILY" -> everyLabel(interval, "daily", "$every$DAYS")
        "WEEKLY" -> weeklyLabel(parts["BYDAY"], interval, every)
        "MONTHLY" -> everyLabel(interval, "monthly", "$every$MONTHS")
        "YEARLY" -> everyLabel(interval, "yearly", "$every$YEARS")
        else -> null
    }
}

/** [repeated] for a rule every [interval] > 1, else [single]. */
private fun everyLabel(interval: Int, single: String, repeated: String): String =
    if (interval > 1) repeated else single

/** WEEKLY label: weekdays only for Monday–Friday without a repeat interval. */
private fun weeklyLabel(byDay: String?, interval: Int, every: String): String = when {
    interval == 1 && byDay == WEEKDAYS -> "weekdays"
    interval > 1 -> "$every$WEEKS"
    else -> "weekly"
}

/** The structured card values of one calendar proposal, written by [buildProposalArgs]. */
internal data class ProposalArgs(
    val action: String,
    val title: String,
    val startMs: Long,
    val endMs: Long?,
    val allDay: Boolean,
    val location: String?,
    val calendar: String,
    val repeat: String? = null,
    val previousRepeat: String? = null,
    val scope: String? = null,
    val mayChangePastDays: Boolean = false,
    val previousTitle: String? = null,
    val previousStartMs: Long? = null,
    val previousEndMs: Long? = null,
    val previousAllDay: Boolean? = null,
    val previousLocation: String? = null,
    val locationRemoved: Boolean = false,
    val thirdParty: Boolean = false,
    val zone: ZoneId? = null,
)

/**
 * The normalized card arguments of a calendar proposal (one value per key,
 * [ProposalArguments]): `action`, `title`, `start_ms`, `end_ms` (exclusive), `all_day` for
 * all-day items, `location`, `calendar` (the distinct label, never the calendar id), the
 * D-7 facts: `repeat` / `previous_repeat`, `scope` (`this` = only this one, `all` = the whole
 * series) and, for an update, the previous title, time and location, `location_removed` and
 * `may_change_past_days` (BUG-055);
 * `third_party` marks a change to an event with text written by someone else (D-9) and `zone` is
 * the phone zone the times were resolved in. Values keep
 * the schema limits of the write ([WRITE_TITLE_MAX_CHARS], [WRITE_LOCATION_MAX_CHARS]) with
 * control and format characters stripped; the card factory applies its own display cap.
 */
internal fun buildProposalArgs(args: ProposalArgs): String {
    val json = JSONObject()
    json.put(ProposalArguments.ACTION, args.action)
    json.put(ProposalArguments.TITLE, ContextSanitizer.clean(args.title, WRITE_TITLE_MAX_CHARS))
    json.put(ProposalArguments.START_MS, args.startMs)
    args.endMs?.let { json.put(ProposalArguments.END_MS, it) }
    if (args.allDay) json.put(ProposalArguments.ALL_DAY, true)
    putCleanedText(json, ProposalArguments.LOCATION, args.location, WRITE_LOCATION_MAX_CHARS)
    if (args.calendar.isNotBlank()) {
        json.put(ProposalArguments.CALENDAR, ContextSanitizer.clean(args.calendar, ContextSanitizer.MAX_NAME_CHARS))
    }
    if (!args.repeat.isNullOrBlank()) json.put(ProposalArguments.REPEAT, args.repeat.trim())
    if (!args.previousRepeat.isNullOrBlank()) json.put(ProposalArguments.PREVIOUS_REPEAT, args.previousRepeat.trim())
    if (!args.scope.isNullOrBlank()) json.put(ProposalArguments.SCOPE, args.scope.trim())
    if (!args.previousTitle.isNullOrBlank()) {
        json.put(ProposalArguments.PREVIOUS_TITLE, ContextSanitizer.clean(args.previousTitle, WRITE_TITLE_MAX_CHARS))
    }
    args.previousStartMs?.let { json.put(ProposalArguments.PREVIOUS_START_MS, it) }
    args.previousEndMs?.let { json.put(ProposalArguments.PREVIOUS_END_MS, it) }
    args.previousAllDay?.let { json.put(ProposalArguments.PREVIOUS_ALL_DAY, it) }
    putCleanedText(json, ProposalArguments.PREVIOUS_LOCATION, args.previousLocation, WRITE_LOCATION_MAX_CHARS)
    if (args.locationRemoved) json.put(ProposalArguments.LOCATION_REMOVED, true)
    if (args.mayChangePastDays) json.put(ProposalArguments.MAY_CHANGE_PAST_DAYS, true)
    if (args.thirdParty) json.put(ProposalArguments.THIRD_PARTY, true)
    json.putOpt(ProposalArguments.ZONE, args.zone?.id)
    return json.toString()
}

private fun putCleanedText(json: JSONObject, key: String, value: String?, maxChars: Int) {
    if (value.isNullOrBlank()) return
    val cleaned = ContextSanitizer.clean(value, maxChars)
    if (cleaned.isNotEmpty()) json.put(key, cleaned)
}

/**
 * The hint that tells the agent how to ask for confirmation, mentioning any conflict and that a
 * new series rule can change past days (BUG-055).
 */
internal fun proposalHint(summary: String, hasConflict: Boolean, mayChangePastDays: Boolean = false): String {
    val conflict = if (hasConflict) "Mention the conflict. " else ""
    val pastDays = if (mayChangePastDays) "Say that past days can change too. " else ""
    return "Ask the driver to confirm: \"$summary?\". ${conflict}${pastDays}After a yes call confirm."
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

/** [seriesLabel] of a repeating event whose rule can't be read. */
internal const val REPEAT_UNKNOWN = "repeating"

internal const val CHOOSE_CALENDAR_HINT = "Ask which calendar; then call again with calendar."

internal const val UNMATCHED_CALENDAR_HINT =
    "That calendar isn't available for new events. Ask which calendar; then call again with calendar."

private const val REF_KIND_HINT = "Parameter \"ref\" must be an event ref (e1...) from calendar."

private const val WEEKDAYS = "MO,TU,WE,TH,FR"
private const val DAYS = "days"
private const val WEEKS = "weeks"
private const val MONTHS = "months"
private const val YEARS = "years"
