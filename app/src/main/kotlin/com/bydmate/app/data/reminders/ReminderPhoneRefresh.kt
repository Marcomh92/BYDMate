package com.bydmate.app.data.reminders

import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.phonelink.PhoneEvent
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

private val MONDAY_TO_FRIDAY: Set<DayOfWeek> = setOf(
    DayOfWeek.MONDAY,
    DayOfWeek.TUESDAY,
    DayOfWeek.WEDNESDAY,
    DayOfWeek.THURSDAY,
    DayOfWeek.FRIDAY,
)

/**
 * The index row of [row] after reading its phone item [event]: text, start, RRULE, repeat and the
 * weekly day mask follow the phone. An RRULE the car cannot evaluate is kept raw and the row keeps
 * its previous repeat and day mask instead of being simplified (REM-12).
 *
 * `calendar.event` answers with one occurrence, not the series start, so an unchanged series keeps
 * its start date (`COUNT` is counted from it) and takes only the time of day from [event]. The
 * caller removes rows of cancelled events itself.
 */
internal fun refreshReminderFromEvent(
    row: ReminderEntity,
    event: PhoneEvent,
    zone: ZoneId,
    nowMs: Long,
): ReminderEntity {
    val rrule = event.rrule?.trim()?.takeIf { it.isNotEmpty() }
    val parsed = rrule?.let { RecurrenceEvaluator.parse(it) }
    val supported = rrule == null || parsed != null
    val repeat = if (supported) repeatFromRule(parsed) else row.repeatEnum()
    val daysMask = if (supported) daysMaskFromRule(parsed, repeat) else row.daysMask
    return row.copy(
        text = event.title.trim().ifEmpty { row.text },
        atMs = seriesAnchorMs(row, event.beginMs, rrule, zone),
        rrule = rrule,
        repeat = repeat.wire,
        daysMask = daysMask,
        updatedAt = nowMs,
    )
}

/** The `at_ms` to store when the phone reports the occurrence [beginMs] of the rule [rrule]. */
private fun seriesAnchorMs(row: ReminderEntity, beginMs: Long, rrule: String?, zone: ZoneId): Long {
    val anchorMs = row.atMs ?: return beginMs
    val rule = RecurrenceEvaluator.parse(rrule) ?: return beginMs
    if (rule != RecurrenceEvaluator.parse(row.rrule)) return beginMs
    val anchorDate = Instant.ofEpochMilli(anchorMs).atZone(zone).toLocalDate()
    val time = Instant.ofEpochMilli(beginMs).atZone(zone).toLocalTime()
    val moved = ZonedDateTime.of(anchorDate, time, zone).toInstant().toEpochMilli()
    val isOccurrence = RecurrenceEvaluator.nextOccurrence(moved, rrule, beginMs - 1L, zone) == beginMs
    return if (isOccurrence) moved else beginMs
}

private fun repeatFromRule(rule: RecurrenceEvaluator.ParsedRule?): ReminderRepeat {
    if (rule == null) return ReminderRepeat.ONCE
    return when (rule.frequency) {
        RecurrenceEvaluator.Frequency.DAILY -> ReminderRepeat.DAILY
        RecurrenceEvaluator.Frequency.WEEKLY ->
            if (rule.byDay == MONDAY_TO_FRIDAY) ReminderRepeat.WEEKDAYS else ReminderRepeat.WEEKLY
        RecurrenceEvaluator.Frequency.MONTHLY -> ReminderRepeat.MONTHLY
        RecurrenceEvaluator.Frequency.YEARLY -> ReminderRepeat.YEARLY
    }
}

private fun daysMaskFromRule(rule: RecurrenceEvaluator.ParsedRule?, repeat: ReminderRepeat): Int {
    if (rule == null || repeat != ReminderRepeat.WEEKLY) return 0
    return RecurrenceEvaluator.weekdayMask(rule.byDay)
}
