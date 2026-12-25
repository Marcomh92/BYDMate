@file:Suppress("TooManyFunctions") // one small helper per editable reminder field

package com.bydmate.app.ui.automation

import com.bydmate.app.data.automation.triggers.LeaveDetector
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.RecurrenceEvaluator
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.kindEnum
import com.bydmate.app.data.reminders.repeatEnum
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** Text cap shared with the `reminders` tool (Section 4.5). */
internal const val REMINDER_MAX_TEXT_CHARS = 120

/** Longest address query accepted by the edit dialog's place search. */
internal const val REMINDER_MAX_PLACE_QUERY_CHARS = 120

/** Smallest distance a place reminder accepts when edited in the tab. */
internal const val REMINDER_MIN_RADIUS_M = 50

/** Largest distance a place reminder accepts when edited in the tab. */
internal const val REMINDER_MAX_RADIUS_M = 100_000

internal const val REMINDER_MIN_BATTERY_PERCENT = 1
internal const val REMINDER_MAX_BATTERY_PERCENT = 100
internal const val REMINDER_MIN_ODOMETER_KM = 1
internal const val REMINDER_MAX_ODOMETER_KM = 2_000_000

/** A done reminder is shown for this long before the engine purges it (`ReminderEngine.DONE_RETENTION_MS`). */
internal const val REMINDER_DONE_RETENTION_MS = 7L * 86_400_000L

private const val WEEKDAY_ALL_MASK = 0x7F
private const val MINUTE_STEP = 5

private val EDIT_DATE_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)
private val EDIT_TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT)

/** The reminder family, which fixes the editable fields; an edit never crosses families. */
enum class ReminderEditFamily { TIME, CAR_PLACE }

/** Why a draft cannot be saved; the view model maps it to a localized message. */
internal enum class ReminderEditError {
    TEXT_REQUIRED,
    TEXT_TOO_LONG,
    TIME_FORMAT,
    TIME_PAST,
    WEEKDAYS_START,
    PLACE_REQUIRED,
    RADIUS_RANGE,
    VALUE_RANGE,
}

/** The values a valid draft resolves to before they are written to the row and the phone. */
internal data class ReminderEditPlan(
    val family: ReminderEditFamily,
    val text: String,
    val kind: ReminderKind,
    val repeat: ReminderRepeat,
    val daysMask: Int,
    val atMs: Long? = null,
    val rrule: String? = null,
    val placeId: Long? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val label: String? = null,
    val radiusM: Int? = null,
    val value: Int? = null,
)

/** Result of checking an edited reminder before anything is written. */
internal sealed interface ReminderEditCheck {
    /** The draft is valid; [plan] is what gets stored. */
    data class Ready(val plan: ReminderEditPlan) : ReminderEditCheck

    /** The draft is invalid; [min] and [max] bound a range message. */
    data class Invalid(
        val error: ReminderEditError,
        val min: Int = 0,
        val max: Int = 0,
    ) : ReminderEditCheck
}

/**
 * The editable form of one reminder row, owned by `RemindersViewModel` while the edit dialog is
 * open. Text fields hold what the driver typed; [validateReminderEdit] turns the draft into a
 * [ReminderEditPlan].
 *
 * `stored*` fields remember what the row held when the dialog opened, so the save path can tell
 * an unchanged phone series (`storedRrule`, `storedRepeat`, `storedDateText`) from an edited one
 * without relying on the regenerated rule text.
 */
// ReminderEditDraft is public because the public RemindersViewModel exposes it in its state.
data class ReminderEditDraft(
    val rowId: Long,
    val family: ReminderEditFamily,
    val kind: ReminderKind,
    val text: String,
    val dateText: String,
    val timeText: String,
    val repeat: ReminderRepeat,
    val daysMask: Int,
    val label: String,
    val lat: Double?,
    val lon: Double?,
    val placeId: Long?,
    val radiusText: String,
    val valueText: String,
    val storedDateText: String = dateText,
    val storedRepeat: ReminderRepeat = repeat,
    val storedRrule: String? = null,
    val storedDaysMask: Int = daysMask,
) {
    /** True when the edited row was a repeating series on the phone. */
    val isStoredSeries: Boolean
        get() = !storedRrule.isNullOrBlank() && storedRepeat.isTimeRepeat && family == ReminderEditFamily.TIME

    /** True when the wall-clock date differs from the stored one. */
    val dateChanged: Boolean
        get() = dateText.trim() != storedDateText.trim()

    /**
     * True when saving recreates the reminder on the phone: LP.9 cannot move a series to another
     * local date, so a changed date on a stored series becomes a new series and removes the old one.
     */
    val seriesDateChanged: Boolean
        get() = isStoredSeries && dateChanged

    /**
     * True when the driver changed the repeat selection or the weekly day set. A text or time edit
     * keeps the stored rule untouched, so the phone's own rule is never rebuilt from a partial view.
     */
    fun repeatSelectionChanged(): Boolean {
        if (repeat != storedRepeat) return true
        if (repeat != ReminderRepeat.WEEKLY || family != ReminderEditFamily.TIME) return false
        return (daysMask and WEEKDAY_ALL_MASK) != (storedDaysMask and WEEKDAY_ALL_MASK)
    }

    /**
     * The weekday mask the dialog shows as selected chips. A car or place reminder with an empty
     * mask runs every day; a weekly time reminder always repeats on its start weekday (its RRULE
     * includes that day), so the start day is always shown selected and cannot be switched off.
     */
    fun displayDaysMask(): Int {
        val picked = daysMask and WEEKDAY_ALL_MASK
        if (family == ReminderEditFamily.TIME && repeat == ReminderRepeat.WEEKLY) {
            return picked or (startWeekdayBit() ?: 0)
        }
        return picked
    }

    /** Toggles [day] in the weekday mask, starting from [displayDaysMask]. */
    fun toggleWeekday(day: DayOfWeek): ReminderEditDraft {
        val bit = RecurrenceEvaluator.weekdayBit(day)
        return copy(daysMask = (displayDaysMask() xor bit) and WEEKDAY_ALL_MASK)
    }

    /**
     * A series turned into a one-time reminder without touching the date shows the series start,
     * which has usually passed: returns this draft on the series' next occurrence after [nowMs].
     * Any other draft, and a series the car cannot evaluate or that has ended, is returned as is.
     */
    fun onNextOccurrence(zone: ZoneId, nowMs: Long): ReminderEditDraft {
        if (!isStoredSeries || repeat != ReminderRepeat.ONCE || dateChanged) return this
        if (RecurrenceEvaluator.parse(storedRrule) == null) return this
        val date = parseDate(dateText.trim()) ?: return this
        val time = parseTime(timeText.trim()) ?: return this
        val atMs = date.atTime(time).atZone(zone).toInstant().toEpochMilli()
        val next = RecurrenceEvaluator.nextFor(atMs, storedRrule, nowMs, zone) ?: return this
        return copy(dateText = EDIT_DATE_FORMAT.format(Instant.ofEpochMilli(next).atZone(zone)))
    }

    /** Moves the wall-clock date by [days] days; an unparsable date leaves the draft unchanged. */
    fun shiftDate(days: Long): ReminderEditDraft {
        val date = parseDate(dateText.trim()) ?: return this
        return copy(dateText = EDIT_DATE_FORMAT.format(date.plusDays(days)))
    }

    /** Moves the wall-clock time by [hours] hours and [minutes] minutes, wrapping at midnight. */
    fun shiftTime(hours: Long = 0, minutes: Long = 0): ReminderEditDraft {
        val time = parseTime(timeText.trim()) ?: return this
        return copy(timeText = EDIT_TIME_FORMAT.format(time.plusHours(hours).plusMinutes(minutes)))
    }

    /**
     * Moves the time to the next multiple of five minutes later ([direction] 1) or earlier (-1),
     * so every round time can be reached from any stored one.
     */
    fun stepMinutes(direction: Int): ReminderEditDraft {
        val time = parseTime(timeText.trim()) ?: return this
        val past = time.minute % MINUTE_STEP
        val delta = when {
            direction > 0 -> MINUTE_STEP - past
            past == 0 -> -MINUTE_STEP
            else -> -past
        }
        return shiftTime(minutes = delta.toLong())
    }

    /** Bit of the start date's weekday, or null when [dateText] is not a valid date yet. */
    fun startWeekdayBit(): Int? {
        val date = parseDate(dateText.trim()) ?: return null
        return RecurrenceEvaluator.weekdayBit(date.dayOfWeek)
    }

    companion object {
        /** The draft of [row] in [zone]: the wall-clock date and time edit as `YYYY-MM-DD` / `HH:mm`. */
        fun from(row: ReminderEntity, family: ReminderEditFamily, zone: ZoneId): ReminderEditDraft {
            val storedRepeat = row.repeatEnum()
            val repeat = when (family) {
                ReminderEditFamily.TIME -> storedRepeat.takeIf { it.isTimeRepeat } ?: ReminderRepeat.ONCE
                ReminderEditFamily.CAR_PLACE -> if (storedRepeat == ReminderRepeat.EVERY_TIME) storedRepeat else ReminderRepeat.ONCE
            }
            val at = row.atMs?.let { Instant.ofEpochMilli(it).atZone(zone) }
            val rule = RecurrenceEvaluator.parse(row.rrule)
            val storedDays = row.daysMask.takeIf { it != 0 }
                ?: rule?.byDay?.takeIf { it.isNotEmpty() }?.let { RecurrenceEvaluator.weekdayMask(it) }
                ?: 0
            val draftDays = if (family == ReminderEditFamily.CAR_PLACE || repeat == ReminderRepeat.WEEKLY) {
                storedDays
            } else {
                0
            }
            val dateText = at?.toLocalDate()?.toString().orEmpty()
            return ReminderEditDraft(
                rowId = row.id,
                family = family,
                kind = if (family == ReminderEditFamily.TIME) ReminderKind.TIME else row.kindEnum() ?: ReminderKind.ARRIVE,
                text = row.text,
                dateText = dateText,
                timeText = at?.toLocalTime()?.format(EDIT_TIME_FORMAT).orEmpty(),
                repeat = repeat,
                daysMask = draftDays,
                label = row.label.orEmpty(),
                lat = row.lat,
                lon = row.lon,
                placeId = row.placeId,
                radiusText = row.radiusM?.toString().orEmpty(),
                valueText = row.value?.toString().orEmpty(),
                storedDateText = dateText,
                storedRepeat = repeat,
                storedRrule = row.rrule,
                storedDaysMask = draftDays,
            )
        }
    }
}

/**
 * Checks [draft] against the bounds the reminder feature supports: text up to
 * [REMINDER_MAX_TEXT_CHARS], Monday–Friday start for `weekdays`, a place for arrive/leave,
 * distance bounds (at least [LeaveDetector.MIN_RADIUS_M] for `leave`) and the battery or
 * odometer value range.
 *
 * A one-time time reminder must be in the future unless it keeps its stored time
 * ([previousAtMs]) and was not a series before; a repeating time reminder keeps its original
 * anchor (which may be in the past after the first occurrence) and must have a later occurrence
 * (`ReminderEditError.TIME_PAST` otherwise). A `weekly` time reminder always includes its start
 * weekday in its day mask. The stored `rrule` is kept while neither the repeat selection nor the
 * date changed, also when the car cannot evaluate it; a changed date on a stored series rebuilds
 * the rule for the new date.
 */
internal fun validateReminderEdit(
    draft: ReminderEditDraft,
    zone: ZoneId,
    nowMs: Long,
    previousAtMs: Long?,
): ReminderEditCheck {
    val text = draft.text.trim()
    if (text.isEmpty()) return ReminderEditCheck.Invalid(ReminderEditError.TEXT_REQUIRED)
    if (text.length > REMINDER_MAX_TEXT_CHARS) return ReminderEditCheck.Invalid(ReminderEditError.TEXT_TOO_LONG)
    return if (draft.family == ReminderEditFamily.TIME) {
        validateTimeDraft(draft, text, zone, nowMs, previousAtMs)
    } else {
        validateCarPlaceDraft(draft, text)
    }
}

private fun validateTimeDraft(
    draft: ReminderEditDraft,
    text: String,
    zone: ZoneId,
    nowMs: Long,
    previousAtMs: Long?,
): ReminderEditCheck {
    val date = parseDate(draft.dateText.trim())
    val time = parseTime(draft.timeText.trim())
    if (date == null || time == null) return ReminderEditCheck.Invalid(ReminderEditError.TIME_FORMAT)
    val atMs = date.atTime(time).atZone(zone).toInstant().toEpochMilli()
    val repeat = draft.repeat.takeIf { it.isTimeRepeat } ?: ReminderRepeat.ONCE
    val startDay = date.dayOfWeek
    if (repeat == ReminderRepeat.WEEKDAYS && isWeekend(startDay)) {
        return ReminderEditCheck.Invalid(ReminderEditError.WEEKDAYS_START)
    }
    val daysMask = weeklyDaysMask(draft, repeat, startDay)
    val rrule = timeRule(draft, repeat, daysMask, atMs, zone)
    // A repeating series keeps its original (possibly past) anchor; a one-time reminder and a
    // moved occurrence must be in the future.
    val once = repeat == ReminderRepeat.ONCE && rrule == null
    val keepsStoredTime = atMs == previousAtMs && !draft.isStoredSeries
    if (once && atMs <= nowMs && !keepsStoredTime) {
        return ReminderEditCheck.Invalid(ReminderEditError.TIME_PAST)
    }
    if (isRepeatingExhausted(repeat, atMs, rrule, nowMs, zone)) {
        return ReminderEditCheck.Invalid(ReminderEditError.TIME_PAST)
    }
    return ReminderEditCheck.Ready(
        ReminderEditPlan(
            family = ReminderEditFamily.TIME,
            text = text,
            kind = ReminderKind.TIME,
            repeat = repeat,
            daysMask = daysMask,
            atMs = atMs,
            rrule = rrule,
        )
    )
}

private fun isWeekend(day: DayOfWeek): Boolean =
    day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY

/** A weekly time reminder always includes its start weekday, matching the RRULE the contract builds. */
private fun weeklyDaysMask(draft: ReminderEditDraft, repeat: ReminderRepeat, startDay: DayOfWeek): Int =
    if (repeat == ReminderRepeat.WEEKLY) {
        (draft.daysMask or RecurrenceEvaluator.weekdayBit(startDay)) and WEEKDAY_ALL_MASK
    } else {
        0
    }

/**
 * Keeps the phone's stored rule while neither the repeat selection nor the date changed, so a
 * text or time edit never rebuilds (and overwrites) a rule the phone owns. A rule the car cannot
 * evaluate is kept even when the dialog can only show it as `once`.
 */
private fun timeRule(
    draft: ReminderEditDraft,
    repeat: ReminderRepeat,
    daysMask: Int,
    atMs: Long,
    zone: ZoneId,
): String? {
    val storedRule = draft.storedRrule?.trim()?.takeIf { it.isNotEmpty() }
    if (storedRule != null && !draft.repeatSelectionChanged() && !draft.dateChanged) {
        if (repeat.isTimeRepeat || RecurrenceEvaluator.parse(storedRule) == null) return storedRule
    }
    if (!repeat.isTimeRepeat) return null
    return RecurrenceEvaluator.rruleFor(repeat, daysMask, atMs, zone)
}

private fun isRepeatingExhausted(
    repeat: ReminderRepeat,
    atMs: Long,
    rrule: String?,
    nowMs: Long,
    zone: ZoneId,
): Boolean {
    // The car cannot tell when a rule it can't evaluate ends.
    if (!repeat.isTimeRepeat || RecurrenceEvaluator.parse(rrule) == null) return false
    return RecurrenceEvaluator.nextFor(atMs, rrule, nowMs, zone) == null
}

@Suppress("CyclomaticComplexMethod") // one branch per car and place trigger kind
private fun validateCarPlaceDraft(draft: ReminderEditDraft, text: String): ReminderEditCheck {
    val repeat = if (draft.repeat == ReminderRepeat.EVERY_TIME) ReminderRepeat.EVERY_TIME else ReminderRepeat.ONCE
    val base = ReminderEditPlan(
        family = ReminderEditFamily.CAR_PLACE,
        text = text,
        kind = draft.kind,
        repeat = repeat,
        daysMask = draft.daysMask and WEEKDAY_ALL_MASK,
    )
    return when (draft.kind) {
        ReminderKind.ARRIVE, ReminderKind.LEAVE -> validatePlaceDraft(draft, base)
        ReminderKind.BATTERY_BELOW -> validateValueDraft(
            draft, base, REMINDER_MIN_BATTERY_PERCENT, REMINDER_MAX_BATTERY_PERCENT,
        )
        ReminderKind.ODOMETER -> validateValueDraft(
            draft, base, REMINDER_MIN_ODOMETER_KM, REMINDER_MAX_ODOMETER_KM,
        )
        else -> ReminderEditCheck.Ready(base)
    }
}

private fun validatePlaceDraft(draft: ReminderEditDraft, base: ReminderEditPlan): ReminderEditCheck {
    val lat = draft.lat ?: return ReminderEditCheck.Invalid(ReminderEditError.PLACE_REQUIRED)
    val lon = draft.lon ?: return ReminderEditCheck.Invalid(ReminderEditError.PLACE_REQUIRED)
    val minRadius = if (draft.kind == ReminderKind.LEAVE) LeaveDetector.MIN_RADIUS_M else REMINDER_MIN_RADIUS_M
    val radiusText = draft.radiusText.trim()
    val radius = if (radiusText.isEmpty()) null else radiusText.toIntOrNull()
    val radiusOk = radiusText.isEmpty() || (radius != null && radius in minRadius..REMINDER_MAX_RADIUS_M)
    if (!radiusOk) return ReminderEditCheck.Invalid(ReminderEditError.RADIUS_RANGE, minRadius, REMINDER_MAX_RADIUS_M)
    return ReminderEditCheck.Ready(
        base.copy(
            placeId = draft.placeId,
            lat = lat,
            lon = lon,
            label = draft.label.trim().ifEmpty { null },
            radiusM = radius,
        )
    )
}

private fun validateValueDraft(
    draft: ReminderEditDraft,
    base: ReminderEditPlan,
    min: Int,
    max: Int,
): ReminderEditCheck {
    val value = draft.valueText.trim().toIntOrNull()
    if (value == null || value < min || value > max) {
        return ReminderEditCheck.Invalid(ReminderEditError.VALUE_RANGE, min, max)
    }
    return ReminderEditCheck.Ready(base.copy(value = value))
}

private fun parseDate(text: String): LocalDate? {
    if (text.isEmpty()) return null
    return runCatching { LocalDate.parse(text, EDIT_DATE_FORMAT) }.getOrNull()
}

private fun parseTime(text: String): LocalTime? {
    if (text.isEmpty()) return null
    return runCatching { LocalTime.parse(text, EDIT_TIME_FORMAT) }.getOrNull()
}

/**
 * Writes [plan] onto [row]. A trigger edit re-arms the row the way the reminder engine arms a
 * new one: battery and odometer reminders start armed, place reminders start unarmed and re-arm
 * by the approach rule, and a kind change resets the fired count. A text-only edit keeps the
 * row's armed and fired state.
 *
 * Known engine limitation (P10-U3): the engine keeps its prior observation of a place reminder,
 * so an edited place reminder re-arms at the approach floor (more than max(R + 150 m, 600 m)
 * away) rather than the creation distance (R + 150 m); the UI has no distance feed to apply the
 * creation rule itself.
 *
 * [freshOpKey] is set when a time reminder without a phone event gets its first pending push;
 * [freshEventId] replaces the phone event id when the series was recreated on the phone.
 */
internal fun ReminderEditPlan.applyTo(
    row: ReminderEntity,
    nowMs: Long,
    freshOpKey: String? = null,
    freshEventId: String? = null,
): ReminderEntity {
    val base = row.copy(
        text = text,
        kind = kind.wire,
        repeat = repeat.wire,
        daysMask = daysMask,
        updatedAt = nowMs,
    )
    return if (family == ReminderEditFamily.TIME) {
        applyTimePlan(base, row, freshOpKey, freshEventId)
    } else {
        applyCarPlacePlan(base, row)
    }
}

private fun ReminderEditPlan.applyTimePlan(
    base: ReminderEntity,
    original: ReminderEntity,
    freshOpKey: String?,
    freshEventId: String?,
): ReminderEntity {
    val timeChanged = original.atMs != atMs || original.rrule != rrule
    val eventId = freshEventId ?: original.calendarEventId
    val pendingOpKey = when {
        eventId != null -> original.pendingOpKey
        freshOpKey != null -> freshOpKey
        else -> original.pendingOpKey
    }
    return base.copy(
        atMs = atMs,
        rrule = rrule,
        placeId = null,
        lat = null,
        lon = null,
        label = null,
        radiusM = null,
        value = null,
        armed = false,
        snoozeUntilMs = if (timeChanged) null else original.snoozeUntilMs,
        calendarEventId = eventId,
        pendingCalendar = eventId == null,
        pendingOpKey = pendingOpKey,
    )
}

private fun ReminderEditPlan.applyCarPlacePlan(base: ReminderEntity, original: ReminderEntity): ReminderEntity {
    val placeKind = kind == ReminderKind.ARRIVE || kind == ReminderKind.LEAVE
    val thresholdKind = kind == ReminderKind.BATTERY_BELOW || kind == ReminderKind.ODOMETER
    val kindChanged = original.kindEnum() != kind
    val triggerChanged = kindChanged || !carPlaceTriggerMatches(original)
    return base.copy(
        atMs = null,
        rrule = null,
        placeId = if (placeKind) placeId else null,
        lat = if (placeKind) lat else null,
        lon = if (placeKind) lon else null,
        label = if (placeKind) label else null,
        radiusM = if (placeKind) radiusM else null,
        value = if (thresholdKind) value else null,
        armed = if (triggerChanged) thresholdKind else original.armed,
        firedCount = if (kindChanged) 0 else original.firedCount,
        lastFiredAt = if (kindChanged) null else original.lastFiredAt,
        pendingCalendar = false,
        calendarEventId = null,
        pendingOpKey = null,
    )
}

private fun ReminderEditPlan.carPlaceTriggerMatches(original: ReminderEntity): Boolean =
    original.repeatEnum() == repeat && original.daysMask == daysMask && original.value == value &&
        original.radiusM == radiusM && original.label == label && original.lat == lat && original.lon == lon
