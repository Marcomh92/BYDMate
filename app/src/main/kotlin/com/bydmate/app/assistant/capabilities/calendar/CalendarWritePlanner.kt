package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneClearableField
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventChanges
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventUpdateRequest
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneWriteScope
import java.time.ZoneId

/**
 * Plans a `calendar_change` call (Section 4.4.5, Appendix A) into a [PlanOutcome]: a staged
 * proposal for the gate, a `choose_calendar` question, or a refusal with its wire status.
 *
 * Planning reads the phone (calendars, the event for a `ref`, overlapping events) and never
 * changes anything: the write runs only after the driver confirms the proposal.
 */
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
        val allDay = args.boolean("all_day") == true
        val start = CalendarTimeParser.parseStart(startRaw, allDay, zone, clockSync.phoneNowMs())
        val defaultMinutes = settings.calendarEventMinutes()
            .takeIf { it > 0 }
            ?: AssistantSettings.DEFAULT_CALENDAR_EVENT_MINUTES
        val times = resolveCreateTimes(args, start, zone, defaultMinutes)
            ?: return PlanOutcome.Rejected(CalendarChangeStatus.INVALID_TIME, CalendarLinkHints.INVALID_TIME_HINT)
        val calendars = when (val result = service.calendars()) {
            is LinkResult.Ok -> result.value
            is LinkResult.Err -> return CalendarLinkHints.writeRejection(result.failure)
        }
        val calendar = when (val choice = resolveWritableCalendar(args, settings.calendarWriteId(), calendars)) {
            is CalendarChoice.Selected -> choice.calendar
            is CalendarChoice.Choose -> return PlanOutcome.ChooseCalendar(choice.options, choice.hint)
            CalendarChoice.None -> return PlanOutcome.Rejected(CalendarChangeStatus.FAILED, NO_WRITABLE_CALENDAR_HINT)
        }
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
        )
        val calendarName = ContextSanitizer.name(calendar.name)
        val whenText = CalendarTimeParser.formatWhen(times.beginMs, times.endMs, times.allDay, zone)
        val summary = "Add '${ContextSanitizer.title(writeTitle)}', $whenText, calendar $calendarName"
        val meta = CalendarWriteMeta(
            summary = summary,
            normalizedArguments = buildProposalArgs(
                action = ACTION_CREATE,
                title = writeTitle,
                startMs = times.beginMs,
                endMs = times.endMs,
                allDay = times.allDay,
                location = draft.location,
                calendar = calendarName,
            ),
            proposalKey = "create:${times.beginMs}:$writeTitle",
            conflicts = conflicts,
        )
        return PlanOutcome.Ready(
            write = PendingCalendarWrite(meta, CalendarOperation.Create(draft)),
            hint = proposalHint(summary, conflicts.isNotEmpty()),
        )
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
        return buildUpdateOutcome(fields, loaded.calendar, prepared, scope)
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
        if (fields.requestedCalendar != null && !fields.requestedCalendar.equals(loaded.calendar.name, ignoreCase = true)) {
            return UpdateHead.Refused(PlanOutcome.InvalidArgs(CALENDAR_MOVE_HINT))
        }
        val changed = times as? UpdateTimesResult.Changed
        val repeatOutcome = resolveRepeat(fields, phone, changed, zone)
        if (repeatOutcome is RepeatOutcome.Refused) return UpdateHead.Refused(repeatOutcome.outcome)
        val rrule = (repeatOutcome as? RepeatOutcome.Rule)?.rule
        val seriesAll = phone.recurring && (fields.scopeRaw == SCOPE_ALL || rrule != null)
        seriesDayRefusal(phone, changed, seriesAll, zone)?.let { return UpdateHead.Refused(it) }
        return UpdateHead.Ready(phone, zone, newAllDay, changed, rrule, seriesAll)
    }

    /**
     * Refuses a change that moves a series told `scope:all` (or given a new rule) off the named
     * occurrence's local date; null when the series stays on its day or is not being moved.
     */
    private fun seriesDayRefusal(
        phone: PhoneEvent,
        changed: UpdateTimesResult.Changed?,
        seriesAll: Boolean,
        zone: ZoneId,
    ): PlanOutcome? {
        if (changed == null || !seriesAll) return null
        val instanceDate = CalendarTimeParser.dateOf(phone.beginMs, phone.allDay, zone)
        if (changed.startDate == instanceDate) return null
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
        calendar: PhoneCalendar,
        prepared: UpdatePrep.Ready,
        scope: CapabilityScope,
    ): PlanOutcome {
        val phone = prepared.phone
        val newBeginMs = prepared.changed?.beginMs ?: phone.beginMs
        val newEndMs = prepared.changed?.endMs ?: phone.endMs
        val finalAllDay = prepared.changed?.allDay ?: phone.allDay
        val calendarName = ContextSanitizer.name(calendar.name)
        val whenText = CalendarTimeParser.formatWhen(newBeginMs, newEndMs, finalAllDay, prepared.zone)
        val titleRaw = fields.title ?: phone.title
        val titleText = ContextSanitizer.title(titleRaw)
        val summary = if (prepared.changed != null) {
            "Move '$titleText' to $whenText, calendar $calendarName"
        } else {
            "Change '$titleText', $whenText, calendar $calendarName"
        }
        val conflicts = prepared.changed?.let { changed ->
            findConflicts(
                port = port,
                settings = settings,
                clockSync = clockSync,
                beginMs = changed.beginMs,
                endMs = changed.endMs,
                exclusion = ConflictExclusion(
                    eventId = phone.eventId,
                    instanceBeginMs = if (prepared.recurringAll) null else phone.beginMs,
                ),
                zone = prepared.zone,
                store = scope.entities,
                turnId = scope.turnId,
            )
        }.orEmpty()
        val locationForCard = if (fields.hasLocation) fields.locationRaw else phone.location
        val meta = CalendarWriteMeta(
            summary = summary,
            normalizedArguments = buildProposalArgs(
                action = ACTION_UPDATE,
                title = titleRaw,
                startMs = newBeginMs,
                endMs = newEndMs,
                allDay = finalAllDay,
                location = locationForCard,
                calendar = calendarName,
            ),
            proposalKey = "update:${phone.eventId}@${phone.beginMs}",
            conflicts = conflicts,
        )
        val request = PhoneEventUpdateRequest(
            eventId = phone.eventId,
            scope = prepared.scope,
            instanceBeginMs = phone.beginMs,
            changes = prepared.changes,
        )
        return PlanOutcome.Ready(
            write = PendingCalendarWrite(meta, CalendarOperation.Update(request)),
            hint = proposalHint(summary, conflicts.isNotEmpty()),
        )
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
        val calendarName = ContextSanitizer.name(loaded.calendar.name)
        val titleText = ContextSanitizer.title(phone.title)
        val whenText = CalendarTimeParser.formatWhen(phone.beginMs, phone.endMs, phone.allDay, zone)
        val summary = "Cancel '$titleText', $whenText, calendar $calendarName"
        val meta = CalendarWriteMeta(
            summary = summary,
            normalizedArguments = buildProposalArgs(
                action = ACTION_DELETE,
                title = phone.title,
                startMs = phone.beginMs,
                endMs = phone.endMs,
                allDay = phone.allDay,
                location = phone.location,
                calendar = calendarName,
            ),
            proposalKey = "delete:${phone.eventId}@${phone.beginMs}",
        )
        val operation = CalendarOperation.Delete(
            eventId = phone.eventId,
            instanceBeginMs = phone.beginMs,
            scope = deleteScope,
        )
        return PlanOutcome.Ready(
            write = PendingCalendarWrite(meta, operation),
            hint = proposalHint(summary, hasConflict = false),
        )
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
