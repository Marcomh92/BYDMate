package com.bydmate.app.data.reminders

import com.bydmate.app.data.local.entity.ReminderEntity
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * Model-facing English trigger phrases of reminders (Appendix A `reminders{list}` and the
 * reminder card), built from the stored trigger fields. Pure and stateless; the voice phrases
 * come from `PhraseCatalog`, never from here.
 */
object ReminderTextFormat {
    private val TIME_HHMM = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    private val WEEKDAY_TIME = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.ENGLISH)
    private val DAY_MONTH_TIME = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH)
    private val DAY_MONTH = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

    private val WEEKDAYS: Set<DayOfWeek> = setOf(
        DayOfWeek.MONDAY,
        DayOfWeek.TUESDAY,
        DayOfWeek.WEDNESDAY,
        DayOfWeek.THURSDAY,
        DayOfWeek.FRIDAY,
    )

    /** The fields a trigger phrase is built from (Section 4.5.3). */
    data class TriggerFields(
        val kind: ReminderKind,
        val atMs: Long? = null,
        val rrule: String? = null,
        val value: Int? = null,
        val label: String? = null,
        val zone: ZoneId,
        val nowMs: Long = System.currentTimeMillis(),
    )

    /** The lowercase trigger phrase of [row] at local time [zone] and wall time [nowMs]. */
    fun trigger(
        row: com.bydmate.app.data.local.entity.ReminderEntity,
        zone: ZoneId,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val kind = row.kindEnum() ?: return row.label?.trim().orEmpty()
        return trigger(TriggerFields(kind, row.atMs, row.rrule, row.value, row.label, zone, nowMs))
    }

    /** The lowercase trigger phrase of the given trigger fields. */
    fun trigger(fields: TriggerFields): String = when (fields.kind) {
        ReminderKind.TIME -> timeTrigger(fields.atMs, fields.rrule, fields.zone, fields.nowMs)
        ReminderKind.ARRIVE -> arrivePhrase(fields.label)
        ReminderKind.LEAVE -> leavePhrase(fields.label)
        ReminderKind.CAR_START -> "when the car starts"
        ReminderKind.PARK -> "when parked"
        ReminderKind.BATTERY_BELOW -> "battery below ${fields.value ?: 0}%"
        ReminderKind.ODOMETER -> "at ${fields.value ?: 0} km"
    }

    /**
     * The `where` field of a reminder entity, derived from [row]: `phone calendar` for a time
     * reminder linked to its phone item, `car only` for a time reminder kept in the car (created
     * while the phone was unreachable), and null for the other car triggers.
     */
    fun where(row: ReminderEntity): String? = when {
        row.kindEnum() != ReminderKind.TIME -> null
        row.calendarEventId != null -> "phone calendar"
        else -> "car only"
    }

    /**
     * The kind-only form of [where]: assumes a time reminder is linked to the phone, so it cannot
     * label a car-only one. Kept for callers that only know the kind; prefer [where] with the row.
     */
    fun where(kind: ReminderKind): String? = if (kind == ReminderKind.TIME) "phone calendar" else null

    /**
     * The `where` value of a proposal's normalized arguments (Section 4.12 `ProposalArguments`):
     * `phone calendar` for a time reminder (`car only` when [carOnly]), the place label for an
     * arrive or leave reminder, and null for the other car triggers.
     */
    fun proposalWhere(kind: ReminderKind, label: String?, carOnly: Boolean = false): String? = when (kind) {
        ReminderKind.TIME -> if (carOnly) "car only" else "phone calendar"
        ReminderKind.ARRIVE, ReminderKind.LEAVE -> label?.trim()?.takeIf { it.isNotEmpty() }
        else -> null
    }

    /** Capitalizes the first character of [text] for card and proposal lines. */
    fun capitalized(text: String): String =
        text.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString() }

    /**
     * The trigger phrase of a time reminder: `today 17:00`, `tomorrow 09:30`, `Mon 09:30` or
     * `22 Dec 09:30` for a single time, and the repeating form (`every day 07:30`,
     * `weekdays 07:30`, `every Mon, Wed 07:30`, `every Monday 07:30`, `every month on day 15 ...`,
     * `every year on 22 Dec ...`) for an RRULE.
     */
    fun timeTrigger(atMs: Long?, rrule: String?, zone: ZoneId, nowMs: Long): String {
        if (atMs == null) return "at a time"
        val zoned = Instant.ofEpochMilli(atMs).atZone(zone)
        val time = TIME_HHMM.format(zoned)
        val rule = RecurrenceEvaluator.parse(rrule)
        if (rule == null) {
            val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            val date = zoned.toLocalDate()
            return when {
                date == today -> "today $time"
                date == today.plusDays(1) -> "tomorrow $time"
                date.isAfter(today) && !date.isAfter(today.plusDays(6)) -> WEEKDAY_TIME.format(zoned)
                else -> DAY_MONTH_TIME.format(zoned)
            }
        }
        return when (rule.frequency) {
            RecurrenceEvaluator.Frequency.DAILY -> "every day $time"
            RecurrenceEvaluator.Frequency.WEEKLY -> weeklyTrigger(rule.byDay, zoned.dayOfWeek, time)
            RecurrenceEvaluator.Frequency.MONTHLY -> "every month on day ${rule.byMonthDay ?: zoned.dayOfMonth} $time"
            RecurrenceEvaluator.Frequency.YEARLY -> "every year on ${DAY_MONTH.format(zoned)} $time"
        }
    }

    private fun weeklyTrigger(byDay: Set<DayOfWeek>, startDay: DayOfWeek, time: String): String {
        val days = (byDay.ifEmpty { setOf(startDay) }).sortedBy { it.value }
        return when {
            days.toSet() == WEEKDAYS -> "weekdays $time"
            days.size == 1 -> "every ${days[0].getDisplayName(TextStyle.FULL, Locale.ENGLISH)} $time"
            else -> {
                val names = days.joinToString(", ") { it.getDisplayName(TextStyle.SHORT, Locale.ENGLISH) }
                "every $names $time"
            }
        }
    }

    private fun arrivePhrase(label: String?): String {
        val trimmed = label?.trim().orEmpty()
        return when (trimmed.lowercase(Locale.ROOT)) {
            "" -> "arriving at the place"
            "home" -> "arriving home"
            "work" -> "arriving at work"
            else -> "arriving at $trimmed"
        }
    }

    private fun leavePhrase(label: String?): String {
        val trimmed = label?.trim().orEmpty()
        return when (trimmed.lowercase(Locale.ROOT)) {
            "" -> "leaving the place"
            else -> "leaving $trimmed"
        }
    }
}
