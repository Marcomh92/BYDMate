package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.ports.LinkClockSync
import com.bydmate.app.assistant.ports.PhoneAvailability
import com.bydmate.app.assistant.ports.PhoneCalendar
import com.bydmate.app.assistant.ports.PhoneClearableField
import com.bydmate.app.assistant.ports.PhoneEvent
import com.bydmate.app.assistant.ports.PhoneEventChanges
import com.bydmate.app.assistant.ports.PhoneEventDraft
import com.bydmate.app.assistant.ports.PhoneEventUpdateRequest
import com.bydmate.app.assistant.ports.PhoneItemKind
import com.bydmate.app.assistant.ports.PhoneWriteScope
import com.bydmate.app.assistant.ports.foldResult
import com.bydmate.app.assistant.tools.ValidatedArgs
import java.time.LocalDate
import java.time.ZoneId

/**
 * Plans a `calendar_change` call (Section 4.4.5, Appendix A) into a [PlanOutcome]: a staged
 * proposal for the gate, a `choose_calendar` question, or a refusal with its wire status.
 *
 * Planning reads the phone (calendars, the event for a `ref`, overlapping events) and never
 * changes anything: the write runs only after the driver confirms the proposal. Every summary
 * states the write's repeat rule, "only this one" or "the whole series", and for a change the
 * current title plus each changed field (D-7, CAL-03); calendar names are the distinct labels of
 * [CalendarWriteLabels] (CAL-08); the read of an existing event goes through
 * [CalendarEventProjection] (D-13).
 */
@Suppress("LargeClass", "TooManyFunctions") // one planner for the three write kinds and their small phrasing helpers
internal class CalendarWritePlanner(
    private val port: CalendarPort,
    private val settings: AssistantSettings,
    private val clockSync: LinkClockSync,
    private val service: CalendarReadPort,
) {
    /** Plans a `create`: defaults from the settings, repeat RRULE, conflicts, chosen calendar. */
    suspend fun planCreate(args: ValidatedArgs, scope: CapabilityScope): PlanOutcome {
        val title = args.string("title")?.trim().orEmpty()
        val startRaw = args.string("start")?.trim().orEmpty()
        if (title.isEmpty() || startRaw.isEmpty()) return PlanOutcome.InvalidArgs(CREATE_FIELDS_HINT)
        val writeTitle = ContextSanitizer.clean(title, WRITE_TITLE_MAX_CHARS)
        if (writeTitle.isEmpty()) return PlanOutcome.InvalidArgs(CREATE_FIELDS_HINT)
        val zone = service.phoneZone()
        val times = createTimings(args, startRaw, zone)
            ?: return PlanOutcome.Rejected(CalendarChangeStatus.INVALID_TIME, CalendarLinkHints.INVALID_TIME_HINT)
        pastDateRefusal(times.startDate, zone)?.let { return it }
        val calendars = service.calendars().foldResult(
            onOk = { it },
            onErr = { failure -> return CalendarLinkHints.writeRejection(failure) },
        )
        val calendar = when (val choice = resolveWritableCalendar(args, settings.calendarWriteId(), calendars)) {
            is CalendarChoice.Selected -> choice.calendar
            is CalendarChoice.Choose -> return PlanOutcome.ChooseCalendar(choice.options, choice.hint)
            CalendarChoice.None -> return PlanOutcome.Rejected(CalendarChangeStatus.FAILED, NO_WRITABLE_CALENDAR_HINT)
        }
        val calendarLabel = CalendarWriteLabels.labelOf(calendars, calendar)
        val draft = buildCreateDraft(args, writeTitle, times, calendar, zone)
        val conflicts = findConflicts(
            port = port,
            settings = settings,
            clockSync = clockSync,
            beginMs = times.beginMs,
            endMs = times.endMs,
            exclusion = ConflictExclusion(),
            zone = zone,
            store = scope.entities,
            turnId = scope.turnId,
            calendars = calendars,
        )
        val repeat = repeatLabel(draft.rrule)
        val whenText = CalendarTimeParser.formatWhen(times.beginMs, times.endMs, times.allDay, zone)
        val summary = createSummary(writeTitle, whenText, repeat, calendarLabel)
        val defaultId = settings.calendarWriteId()
        val replaceDefault = defaultId != null && calendars.none { it.writable && it.calendarId == defaultId }
        val meta = CalendarWriteMeta(
            summary = summary,
            normalizedArguments = buildProposalArgs(
                createProposalArgs(writeTitle, times, draft, calendarLabel, repeat).copy(zone = zone),
            ),
            proposalKey = "create:${times.beginMs}:${calendar.calendarId.hashCode()}",
            conflicts = conflicts,
        )
        return PlanOutcome.Ready(
            write = PendingCalendarWrite(
                meta = meta,
                operation = CalendarOperation.Create(draft, replaceDefault = replaceDefault),
            ),
            hint = proposalHint(summary, conflicts.entries.isNotEmpty()),
        )
    }

    /**
     * Refuses a start on a day before today in the phone's zone (a wrong year or month from the
     * model would otherwise be written unnoticed); an earlier time today stays allowed. Null
     * when [startDate] is today or later.
     */
    private fun pastDateRefusal(startDate: LocalDate, zone: ZoneId): PlanOutcome? {
        val today = CalendarTimeParser.dateOf(clockSync.phoneNowMs(), allDay = false, zone = zone)
        if (startDate >= today) return null
        return PlanOutcome.Rejected(CalendarChangeStatus.INVALID_TIME, CalendarLinkHints.pastDateHint(today))
    }

    private fun createTimings(args: ValidatedArgs, startRaw: String, zone: ZoneId): EventTimes? {
        val allDay = args.boolean("all_day") == true
        val start = CalendarTimeParser.parseStart(startRaw, allDay, zone, clockSync.phoneNowMs())
        val defaultMinutes = settings.calendarEventMinutes()
            .takeIf { it > 0 }
            ?: AssistantSettings.DEFAULT_CALENDAR_EVENT_MINUTES
        val times = resolveCreateTimes(args, start, zone, defaultMinutes) ?: return null
        return if (args.enumValue("repeat") == REPEAT_WEEKDAYS) onWeekday(times, zone) else times
    }

    private fun createProposalArgs(
        writeTitle: String,
        times: EventTimes,
        draft: PhoneEventDraft,
        calendarLabel: String,
        repeat: String?,
    ): ProposalArgs = ProposalArgs(
        action = ACTION_CREATE,
        title = writeTitle,
        startMs = times.beginMs,
        endMs = times.endMs,
        allDay = times.allDay,
        location = draft.location,
        calendar = calendarLabel,
        repeat = repeat,
    )

    private fun createSummary(title: String, whenText: String, repeat: String?, calendar: String): String {
        val repeatText = if (repeat != null) "repeats $repeat" else "does not repeat"
        return "Add '${ContextSanitizer.title(title)}', $whenText, $repeatText, calendar $calendar"
    }

    /** The phone draft of a create: the cleaned location, the repeat rule and the event defaults. */
    private fun buildCreateDraft(
        args: ValidatedArgs,
        writeTitle: String,
        times: EventTimes,
        calendar: PhoneCalendar,
        zone: ZoneId,
    ): PhoneEventDraft {
        val location = args.string("location")
            ?.let { ContextSanitizer.clean(it, WRITE_LOCATION_MAX_CHARS) }
            ?.takeIf { it.isNotEmpty() }
        return PhoneEventDraft(
            calendarId = calendar.calendarId,
            title = writeTitle,
            beginMs = times.beginMs,
            endMs = times.endMs,
            tz = clockSync.phoneTz() ?: zone.id,
            allDay = times.allDay,
            location = location,
            rrule = CalendarTimeParser.rruleFor(args.enumValue("repeat"), times.startDate),
            alertMin = settings.calendarEventAlertMin().takeIf { it >= 0 },
            availability = PhoneAvailability.BUSY,
            kind = PhoneItemKind.EVENT,
        )
    }

    /**
     * Plans an `update`: the named fields change, times are resolved in the phone zone, a
     * repeating series told `scope:all` must stay on its day (moving it is refused with the
     * cancel-and-create advice), conflicts exclude the event itself.
     *
     * Repeat changes are series changes (LP.9): ending a repeat or setting a new rule on a
     * repeating event sends `rrule` only with `scope:all`, never with `this`; `repeat:none` on a
     * single event changes nothing. `all_day` and `tz` are only sent for events that don't repeat.
     */
    suspend fun planUpdate(args: ValidatedArgs, scope: CapabilityScope): PlanOutcome {
        val fields = UpdateArgs(
            refRaw = args.string("ref")?.trim().orEmpty(),
            title = args.string("title")
                ?.let { ContextSanitizer.clean(it, WRITE_TITLE_MAX_CHARS) }
                ?.takeIf { it.isNotEmpty() },
            startRaw = args.string("start")?.trim()?.takeIf { it.isNotEmpty() },
            endRaw = args.string("end")?.trim()?.takeIf { it.isNotEmpty() },
            hasLocation = args.has("location"),
            locationRaw = args.string("location")
                ?.let { ContextSanitizer.clean(it, WRITE_LOCATION_MAX_CHARS) }
                ?.takeIf { it.isNotEmpty() },
            hasRepeat = args.has("repeat"),
            repeatRaw = args.enumValue("repeat"),
            hasAllDay = args.has("all_day"),
            allDay = args.boolean("all_day"),
            durationMin = if (args.has("duration_min")) args.int("duration_min") else null,
            scopeRaw = args.enumValue("scope"),
            requestedCalendar = args.string("calendar")?.trim()?.takeIf { it.isNotEmpty() },
        )
        if (fields.refRaw.isEmpty()) return PlanOutcome.InvalidArgs(UPDATE_NEEDS_REF_HINT)
        if (!fields.hasAnyField) return PlanOutcome.InvalidArgs(NOTHING_TO_CHANGE_HINT)
        val loaded = when (val load = loadChangeableEvent(port, service, fields.refRaw, scope)) {
            is EventLoad.Refused -> return load.outcome
            is EventLoad.Loaded -> load
        }
        val prepared = when (val prep = prepareUpdate(fields, loaded)) {
            is UpdatePrep.Refused -> return prep.outcome
            is UpdatePrep.Ready -> prep
        }
        return buildUpdateOutcome(fields, loaded, prepared, scope)
    }

    private fun prepareUpdate(fields: UpdateArgs, loaded: EventLoad.Loaded): UpdatePrep {
        val head = when (val prepared = prepareUpdateHead(fields, loaded)) {
            is UpdateHead.Refused -> return UpdatePrep.Refused(prepared.outcome)
            is UpdateHead.Ready -> prepared
        }
        val changes = buildChanges(
            ChangesInput(
                phone = head.phone,
                zone = head.zone,
                title = fields.title,
                location = fields.locationRaw,
                hasLocation = fields.hasLocation,
                rrule = head.rrule,
                changed = head.changed,
                newAllDay = head.newAllDay,
            ),
        )
        if (changes.isEmpty) return UpdatePrep.Refused(PlanOutcome.InvalidArgs(NOTHING_TO_CHANGE_HINT))
        val writeScope = if (head.seriesAll) PhoneWriteScope.ALL else PhoneWriteScope.THIS
        return UpdatePrep.Ready(
            phone = head.phone,
            zone = head.zone,
            scope = writeScope,
            changed = head.changed,
            changes = changes,
            recurringAll = head.seriesAll,
        )
    }

    /**
     * The guards and resolved times of an update: the all-day guard on a repeating event, the
     * new times, the calendar-move refusal, the repeat change and the same-day rule for a
     * series told `scope:all`.
     */
    private fun prepareUpdateHead(fields: UpdateArgs, loaded: EventLoad.Loaded): UpdateHead {
        val phone = loaded.phone
        val zone = service.phoneZone()
        if (fields.hasAllDay && phone.recurring && fields.allDay != phone.allDay) {
            return UpdateHead.Refused(PlanOutcome.InvalidArgs(REPEAT_ALL_DAY_HINT))
        }
        val newAllDay = if (phone.recurring) phone.allDay else (fields.allDay ?: phone.allDay)
        val times = computeUpdateTimes(
            UpdateTimesInput(
                phone = phone,
                zone = zone,
                startRaw = fields.startRaw,
                endRaw = fields.endRaw,
                newAllDay = newAllDay,
                durationMin = fields.durationMin,
                nowMs = clockSync.phoneNowMs(),
            ),
        )
        if (times == UpdateTimesResult.Invalid) {
            return UpdateHead.Refused(
                PlanOutcome.Rejected(CalendarChangeStatus.INVALID_TIME, CalendarLinkHints.INVALID_TIME_HINT),
            )
        }
        if (asksForOtherCalendar(fields.requestedCalendar, loaded)) {
            return UpdateHead.Refused(PlanOutcome.InvalidArgs(CALENDAR_MOVE_HINT))
        }
        val requestedChange = times as? UpdateTimesResult.Changed
        val repeatOutcome = resolveRepeat(fields, phone, requestedChange, zone)
        if (repeatOutcome is RepeatOutcome.Refused) return UpdateHead.Refused(repeatOutcome.outcome)
        val rrule = (repeatOutcome as? RepeatOutcome.Rule)?.rule
        // A series that would have to move off a weekend is refused by the same-day rule below.
        val changed = if (rrule != null && fields.repeatRaw == REPEAT_WEEKDAYS) {
            weekdayStart(phone, requestedChange, zone)
        } else {
            requestedChange
        }
        val seriesAll = phone.recurring && (fields.scopeRaw == SCOPE_ALL || rrule != null)
        dayChangeRefusal(phone, changed, seriesAll, zone)?.let { return UpdateHead.Refused(it) }
        return UpdateHead.Ready(phone, zone, newAllDay, changed, rrule, seriesAll)
    }

    /** True when [requested] names neither the event's calendar nor its distinct label. */
    private fun asksForOtherCalendar(requested: String?, loaded: EventLoad.Loaded): Boolean {
        if (requested == null) return false
        val label = CalendarWriteLabels.labelOf(loaded.calendars, loaded.calendar)
        return !requested.equals(loaded.calendar.name, ignoreCase = true) && !requested.equals(label, ignoreCase = true)
    }

    /**
     * [changed] moved off a weekend ([onWeekday]); an unchanged event that sits on a weekend
     * becomes a change to the following Monday, one already on a weekday stays [changed].
     */
    private fun weekdayStart(
        phone: PhoneEvent,
        changed: UpdateTimesResult.Changed?,
        zone: ZoneId,
    ): UpdateTimesResult.Changed? {
        val current = if (changed != null) {
            EventTimes(changed.beginMs, changed.endMs, changed.allDay, changed.startDate)
        } else {
            val date = CalendarTimeParser.dateOf(phone.beginMs, phone.allDay, zone)
            EventTimes(phone.beginMs, phone.endMs, phone.allDay, date)
        }
        val shifted = onWeekday(current, zone)
        if (shifted == current) return changed
        return UpdateTimesResult.Changed(shifted.beginMs, shifted.endMs, shifted.allDay, shifted.startDate)
    }

    /**
     * Refuses a change that moves a series told `scope:all` (or given a new rule) off the named
     * occurrence's local date, and one that moves an event to a day before today. Null when the
     * event keeps its own day, also when that day has passed.
     */
    private fun dayChangeRefusal(
        phone: PhoneEvent,
        changed: UpdateTimesResult.Changed?,
        seriesAll: Boolean,
        zone: ZoneId,
    ): PlanOutcome? {
        val instanceDate = CalendarTimeParser.dateOf(phone.beginMs, phone.allDay, zone)
        if (changed == null || changed.startDate == instanceDate) return null
        if (!seriesAll) return pastDateRefusal(changed.startDate, zone)
        return PlanOutcome.Rejected(CalendarChangeStatus.INVALID_TIME, CalendarLinkHints.SERIES_DAY_MOVE_HINT)
    }

    /**
     * The repeat change: a new rule (never with `scope:this` on a repeating event), or for
     * `repeat:none` an existing series ended with `UNTIL` (refused when the stored rule is outside
     * the subset the car can edit or when `scope:this` was asked).
     */
    private fun resolveRepeat(
        fields: UpdateArgs,
        phone: PhoneEvent,
        changed: UpdateTimesResult.Changed?,
        zone: ZoneId,
    ): RepeatOutcome {
        if (!fields.hasRepeat) return RepeatOutcome.None
        if (fields.repeatRaw == REPEAT_NONE) {
            if (!phone.recurring) return RepeatOutcome.None
            if (fields.scopeRaw == SCOPE_THIS) {
                return RepeatOutcome.Refused(PlanOutcome.InvalidArgs(REPEAT_NEEDS_ALL_HINT))
            }
            val endRule = CalendarTimeParser.endSeriesRule(phone.rrule, phone.beginMs, phone.allDay, zone)
                ?: return RepeatOutcome.Refused(
                    PlanOutcome.Rejected(CalendarChangeStatus.FAILED, REPEAT_UNSUPPORTED_HINT),
                )
            return RepeatOutcome.Rule(endRule)
        }
        val startDate = changed?.startDate ?: CalendarTimeParser.dateOf(phone.beginMs, phone.allDay, zone)
        val rule = CalendarTimeParser.rruleFor(fields.repeatRaw, startDate) ?: return RepeatOutcome.None
        if (phone.recurring && fields.scopeRaw == SCOPE_THIS) {
            return RepeatOutcome.Refused(PlanOutcome.InvalidArgs(REPEAT_NEEDS_ALL_HINT))
        }
        return RepeatOutcome.Rule(rule)
    }

    private suspend fun buildUpdateOutcome(
        fields: UpdateArgs,
        loaded: EventLoad.Loaded,
        prepared: UpdatePrep.Ready,
        scope: CapabilityScope,
    ): PlanOutcome {
        val display = updateDisplay(fields, loaded, prepared, scope)
        val summary = updateSummary(display)
        val conflicts = prepared.changed?.let { changed ->
            findConflicts(
                port = port,
                settings = settings,
                clockSync = clockSync,
                beginMs = changed.beginMs,
                endMs = changed.endMs,
                exclusion = ConflictExclusion(
                    eventId = prepared.phone.eventId,
                    instanceBeginMs = if (prepared.recurringAll) null else prepared.phone.beginMs,
                ),
                zone = prepared.zone,
                store = scope.entities,
                turnId = scope.turnId,
                calendars = loaded.calendars,
            )
        } ?: Conflicts()
        val meta = CalendarWriteMeta(
            summary = summary,
            normalizedArguments = buildProposalArgs(display.proposalArgs()),
            proposalKey = "update:${prepared.phone.eventId}@${prepared.phone.beginMs}",
            conflicts = conflicts,
        )
        val request = PhoneEventUpdateRequest(
            eventId = prepared.phone.eventId,
            scope = prepared.scope,
            instanceBeginMs = prepared.phone.beginMs,
            changes = prepared.changes,
        )
        return PlanOutcome.Ready(
            write = PendingCalendarWrite(
                meta = meta,
                operation = CalendarOperation.Update(request),
                target = EntityWriteTarget(store = scope.entities, event = display.mapped, phone = prepared.phone),
            ),
            hint = proposalHint(summary, conflicts.entries.isNotEmpty(), display.mayChangePastDays),
        )
    }

    /** Reads the update's displayed values of the existing event through the detail projection. */
    private fun updateDisplay(
        fields: UpdateArgs,
        loaded: EventLoad.Loaded,
        prepared: UpdatePrep.Ready,
        scope: CapabilityScope,
    ): UpdateDisplay {
        val phone = prepared.phone
        val calendarLabel = CalendarWriteLabels.labelOf(loaded.calendars, loaded.calendar)
        val mapped = CalendarEventMapper.map(
            phone,
            calendarName = calendarLabel,
            store = scope.entities,
            turnId = scope.turnId,
            existing = loaded.entity.ref,
        )
        scope.entities.put(mapped)
        val projected = CalendarEventProjection.project(
            mapped,
            effectiveCalendarDetailLevel(settings, phone.calendarId, loaded.calendars),
            prepared.zone,
        )
        val oldTitle = ContextSanitizer.title(projected.displayTitle())
        val newTitle = fields.title?.let { ContextSanitizer.title(it) } ?: oldTitle
        val previousLocation = projected.location?.let { ContextSanitizer.clean(it, WRITE_LOCATION_MAX_CHARS) }
        val finalLocation = if (fields.hasLocation) fields.locationRaw else previousLocation
        // A removal is announced even when the detail level hides the location being removed.
        val locationRemoved = fields.hasLocation && finalLocation == null
        val previousRepeat = seriesLabel(phone)
        val finalRepeat = finalRepeat(fields, prepared, previousRepeat)
        return UpdateDisplay(
            phone = phone,
            mapped = mapped,
            zone = prepared.zone,
            calendarLabel = calendarLabel,
            oldTitle = oldTitle,
            newTitle = newTitle,
            renamed = fields.title != null && newTitle != oldTitle,
            startMs = prepared.changed?.beginMs ?: phone.beginMs,
            endMs = prepared.changed?.endMs ?: phone.endMs,
            allDay = prepared.changed?.allDay ?: phone.allDay,
            previousLocation = previousLocation,
            finalLocation = finalLocation,
            locationChanged = locationRemoved || (fields.hasLocation && finalLocation != previousLocation),
            previousRepeat = previousRepeat,
            finalRepeat = finalRepeat,
            repeatChanged = finalRepeat != previousRepeat,
            mayChangePastDays = rewritesSeriesRule(fields, prepared),
            scope = prepared.scope,
        )
    }

    /**
     * True when a running series gets another repeat rule: the phone applies it from the start of
     * the series, so past days can appear or disappear (BUG-055). Ending a series only cuts off
     * the days after this occurrence.
     */
    private fun rewritesSeriesRule(fields: UpdateArgs, prepared: UpdatePrep.Ready): Boolean {
        val rule = prepared.changes.rrule ?: return false
        return prepared.phone.recurring && fields.repeatRaw != REPEAT_NONE && rule != prepared.phone.rrule
    }

    /** The repeat rule the event has after this update; null when it no longer repeats. */
    private fun finalRepeat(fields: UpdateArgs, prepared: UpdatePrep.Ready, previousRepeat: String?): String? {
        if (!fields.hasRepeat) return previousRepeat
        if (fields.repeatRaw == REPEAT_NONE) return null
        return repeatLabel(prepared.changes.rrule)
    }

    /** The spoken question text of an update: current title, each changed field, repeat and scope. */
    private fun updateSummary(display: UpdateDisplay): String {
        val zone = display.zone
        val oldWhen = CalendarTimeParser.formatWhen(
            display.phone.beginMs,
            display.phone.endMs,
            display.phone.allDay,
            zone,
        )
        val newWhen = CalendarTimeParser.formatWhen(display.startMs, display.endMs, display.allDay, zone)
        val timeChanged = display.startMs != display.phone.beginMs ||
            display.endMs != display.phone.endMs ||
            display.allDay != display.phone.allDay
        val allDayChanged = display.allDay != display.phone.allDay
        val parts = updateChangeParts(
            display,
            oldWhen = oldWhen,
            newWhen = newWhen,
            timeChanged = timeChanged,
            allDayChanged = allDayChanged,
        )
        val recurrence = recurrencePhrase(display)
        val pureMove = display.startMs != display.phone.beginMs && !allDayChanged && parts.size == 1
        if (pureMove) {
            return "Move '${display.oldTitle}' from $oldWhen to $newWhen, $recurrence, calendar ${display.calendarLabel}"
        }
        val whenPart = if (timeChanged) "" else "$newWhen, "
        val changes = if (parts.isEmpty()) {
            "Change '${display.oldTitle}', "
        } else {
            "Change '${display.oldTitle}': ${parts.joinToString(", ")}, "
        }
        return "$changes$whenPart$recurrence, calendar ${display.calendarLabel}"
    }

    /** The repeat rule and scope of an update, with the past-days warning of a new series rule. */
    private fun recurrencePhrase(display: UpdateDisplay): String {
        val scopePhrase = if (display.scope == PhoneWriteScope.ALL) "the whole series" else "only this one"
        val pastDays = if (display.mayChangePastDays) ", this can also change past days" else ""
        return when {
            display.finalRepeat != null && display.phone.recurring ->
                "${display.finalRepeat} series, $scopePhrase$pastDays"
            display.finalRepeat != null -> "repeats ${display.finalRepeat}"
            display.previousRepeat == null -> "does not repeat"
            else -> {
                val lastDay = CalendarTimeParser.formatDay(display.startMs, display.allDay, display.zone)
                "$scopePhrase, no more repeats after $lastDay"
            }
        }
    }

    /** Each changed field of an update as a short phrase for the summary (D-7). */
    private fun updateChangeParts(
        display: UpdateDisplay,
        oldWhen: String,
        newWhen: String,
        timeChanged: Boolean,
        allDayChanged: Boolean,
    ): List<String> = buildList {
        if (display.renamed) add("rename to '${display.newTitle}'")
        if (timeChanged) {
            val verb = if (display.startMs != display.phone.beginMs) "move" else "change"
            add("$verb from $oldWhen to $newWhen")
        }
        if (allDayChanged) add(if (display.allDay) "make it all-day" else "make it timed")
        if (display.locationChanged) {
            add(
                if (display.finalLocation == null) {
                    "remove location"
                } else {
                    "change location to '${ContextSanitizer.location(display.finalLocation)}'"
                },
            )
        }
        if (display.repeatChanged) {
            add(
                when {
                    display.finalRepeat == null -> "stop repeating"
                    display.previousRepeat == null -> "repeat ${display.finalRepeat}"
                    else -> "change repeat to ${display.finalRepeat}"
                },
            )
        }
    }

    private sealed interface UpdateHead {
        data class Refused(val outcome: PlanOutcome) : UpdateHead
        data class Ready(
            val phone: PhoneEvent,
            val zone: ZoneId,
            val newAllDay: Boolean,
            val changed: UpdateTimesResult.Changed?,
            val rrule: String?,
            val seriesAll: Boolean,
        ) : UpdateHead
    }

    /** Plans a `delete` of one occurrence (`scope:this`) or, for a repeating event, the series. */
    suspend fun planDelete(args: ValidatedArgs, scope: CapabilityScope): PlanOutcome {
        val refRaw = args.string("ref")?.trim().orEmpty()
        if (refRaw.isEmpty()) return PlanOutcome.InvalidArgs(DELETE_NEEDS_REF_HINT)
        val loaded = when (val load = loadChangeableEvent(port, service, refRaw, scope)) {
            is EventLoad.Refused -> return load.outcome
            is EventLoad.Loaded -> load
        }
        val phone = loaded.phone
        val zone = service.phoneZone()
        val deleteScope = if (args.enumValue("scope") == "all" && phone.recurring) {
            PhoneWriteScope.ALL
        } else {
            PhoneWriteScope.THIS
        }
        val calendarLabel = CalendarWriteLabels.labelOf(loaded.calendars, loaded.calendar)
        val mapped = CalendarEventMapper.map(
            phone,
            calendarName = calendarLabel,
            store = scope.entities,
            turnId = scope.turnId,
            existing = loaded.entity.ref,
        )
        val projected = CalendarEventProjection.project(
            mapped,
            effectiveCalendarDetailLevel(settings, phone.calendarId, loaded.calendars),
            zone,
        )
        val titleText = ContextSanitizer.title(projected.displayTitle())
        val locationText = projected.location?.let { ContextSanitizer.clean(it, WRITE_LOCATION_MAX_CHARS) }
        val repeat = seriesLabel(phone)
        val whenText = CalendarTimeParser.formatWhen(phone.beginMs, phone.endMs, phone.allDay, zone)
        val summary = deleteSummary(titleText, whenText, repeat, deleteScope, calendarLabel)
        val meta = CalendarWriteMeta(
            summary = summary,
            normalizedArguments = buildProposalArgs(
                ProposalArgs(
                    action = ACTION_DELETE,
                    title = titleText,
                    startMs = phone.beginMs,
                    endMs = phone.endMs,
                    allDay = phone.allDay,
                    location = locationText,
                    calendar = calendarLabel,
                    repeat = repeat,
                    scope = deleteScope.wire,
                    thirdParty = mapped.isThirdParty,
                    zone = zone,
                ),
            ),
            proposalKey = "delete:${phone.eventId}@${phone.beginMs}",
        )
        val operation = CalendarOperation.Delete(phone.eventId, instanceBeginMs = phone.beginMs, scope = deleteScope)
        return PlanOutcome.Ready(
            write = PendingCalendarWrite(meta, operation),
            hint = proposalHint(summary, hasConflict = false),
        )
    }

    private fun deleteSummary(
        title: String,
        whenText: String,
        repeat: String?,
        scope: PhoneWriteScope,
        calendar: String,
    ): String = when {
        repeat == null -> "Cancel '$title', $whenText, does not repeat, calendar $calendar"
        scope == PhoneWriteScope.ALL -> "Cancel '$title', $whenText, the whole series ($repeat), calendar $calendar"
        else -> "Cancel '$title', $whenText, only this one of the $repeat series, calendar $calendar"
    }

    private fun buildChanges(input: ChangesInput): PhoneEventChanges {
        val phone = input.phone
        val clear = if (input.hasLocation && input.location == null) listOf(PhoneClearableField.LOCATION) else emptyList()
        return PhoneEventChanges(
            title = input.title,
            beginMs = input.changed?.beginMs,
            endMs = input.changed?.endMs,
            allDay = if (phone.recurring) null else input.newAllDay.takeIf { it != phone.allDay },
            tz = if (phone.recurring) null else input.changed?.let { clockSync.phoneTz() ?: input.zone.id },
            location = input.location,
            rrule = input.rrule,
            clear = clear,
        )
    }

    private sealed interface UpdatePrep {
        data class Refused(val outcome: PlanOutcome) : UpdatePrep
        data class Ready(
            val phone: PhoneEvent,
            val zone: ZoneId,
            val scope: PhoneWriteScope,
            val changed: UpdateTimesResult.Changed?,
            val changes: PhoneEventChanges,
            val recurringAll: Boolean,
        ) : UpdatePrep
    }

    private sealed interface RepeatOutcome {
        /** A rule to send; always with scope `all` (never with `this` on a repeating event). */
        data class Rule(val rule: String) : RepeatOutcome
        data object None : RepeatOutcome
        data class Refused(val outcome: PlanOutcome) : RepeatOutcome
    }

    /** The displayed values of an update before and after the change. */
    private data class UpdateDisplay(
        val phone: PhoneEvent,
        val mapped: Entity.Event,
        val zone: ZoneId,
        val calendarLabel: String,
        val oldTitle: String,
        val newTitle: String,
        val renamed: Boolean,
        val startMs: Long,
        val endMs: Long,
        val allDay: Boolean,
        val previousLocation: String?,
        val finalLocation: String?,
        val locationChanged: Boolean,
        val previousRepeat: String?,
        val finalRepeat: String?,
        val repeatChanged: Boolean,
        val mayChangePastDays: Boolean,
        val scope: PhoneWriteScope,
    ) {
        /** The card arguments of this update (D-7). */
        fun proposalArgs(): ProposalArgs = ProposalArgs(
            action = ACTION_UPDATE,
            title = newTitle,
            startMs = startMs,
            endMs = endMs,
            allDay = allDay,
            location = finalLocation,
            calendar = calendarLabel,
            repeat = finalRepeat,
            previousRepeat = previousRepeat,
            scope = if (phone.recurring) scope.wire else null,
            mayChangePastDays = mayChangePastDays,
            previousTitle = oldTitle,
            previousStartMs = phone.beginMs,
            previousEndMs = phone.endMs,
            previousAllDay = phone.allDay,
            previousLocation = previousLocation,
            locationRemoved = locationChanged && finalLocation == null,
            thirdParty = mapped.isThirdParty,
            zone = zone,
        )
    }

    private data class UpdateArgs(
        val refRaw: String,
        val title: String?,
        val startRaw: String?,
        val endRaw: String?,
        val hasLocation: Boolean,
        val locationRaw: String?,
        val hasRepeat: Boolean,
        val repeatRaw: String?,
        val hasAllDay: Boolean,
        val allDay: Boolean?,
        val durationMin: Int?,
        val scopeRaw: String?,
        val requestedCalendar: String?,
    ) {
        val hasAnyField: Boolean
            get() = title != null || startRaw != null || endRaw != null || durationMin != null ||
                hasAllDay || hasLocation || hasRepeat
    }

    private data class ChangesInput(
        val phone: PhoneEvent,
        val zone: ZoneId,
        val title: String?,
        val location: String?,
        val hasLocation: Boolean,
        val rrule: String?,
        val changed: UpdateTimesResult.Changed?,
        val newAllDay: Boolean,
    )

    companion object {
        private const val REPEAT_NONE = "none"

        private const val REPEAT_WEEKDAYS = "weekdays"

        private const val SCOPE_ALL = "all"

        private const val SCOPE_THIS = "this"

        private const val REPEAT_NEEDS_ALL_HINT =
            "Changing the repeat of a repeating event needs scope all; call again with scope all."

        private const val REPEAT_ALL_DAY_HINT =
            "All-day can't be changed on a repeating event from the car; change it on the phone, " +
                "or cancel the series and create a new event."

        private const val REPEAT_UNSUPPORTED_HINT =
            "This event's repeat rule can't be changed from the car. Offer to cancel the series " +
                "and create a new event instead, as two separate confirmations."

        private const val CREATE_FIELDS_HINT = "create needs title and start."

        private const val UPDATE_NEEDS_REF_HINT = "update needs the ref of the event to change."

        private const val DELETE_NEEDS_REF_HINT = "delete needs the ref of the event to cancel."

        private const val NOTHING_TO_CHANGE_HINT =
            "Nothing to change: give a title, start, end, duration_min, all_day, location or repeat."

        private const val CALENDAR_MOVE_HINT =
            "Moving an event to another calendar isn't supported; change it on the phone."

        private const val NO_WRITABLE_CALENDAR_HINT = "No writable calendar was found on the phone."
    }
}
