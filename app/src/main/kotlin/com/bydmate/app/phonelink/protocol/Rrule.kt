package com.bydmate.app.phonelink.protocol

import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** `FREQ` of the RFC 5545 subset `calendar.create` accepts (LP.9). */
enum class RRuleFrequency(val wire: String) {
    DAILY(ContractNames.RRULE_FREQ_DAILY),
    WEEKLY(ContractNames.RRULE_FREQ_WEEKLY),
    MONTHLY(ContractNames.RRULE_FREQ_MONTHLY),
    YEARLY(ContractNames.RRULE_FREQ_YEARLY),
    ;

    companion object {
        /** The frequency named [raw], or null when unknown. */
        fun fromWire(raw: String): RRuleFrequency? = entries.firstOrNull { it.wire == raw }
    }
}

/** A structurally parsed `rrule` value of LP.9. */
data class ParsedRrule(
    val frequency: RRuleFrequency,
    val interval: Int? = null,
    val byDay: List<DayOfWeek>? = null,
    val byMonthDay: Int? = null,
    val count: Int? = null,
    val until: String? = null,
)

/**
 * The RFC 5545 `rrule` subset of `calendar.create` (LP.9): no `RRULE:` prefix, parts separated by
 * `;` in any order, uppercase names and values, `FREQ` required, `INTERVAL` 1–99, `BYDAY` with
 * `WEEKLY` only, `BYMONTHDAY` with `MONTHLY` only, and at most one of `COUNT` and `UNTIL`.
 *
 * [parse] checks the structure; [validateForStart] also checks that `BYDAY` includes the start's
 * weekday and `BYMONTHDAY` equals the start's day. Failures throw [ContractFieldException] on
 * `rrule`.
 */
object LinkRrule {
    private val BYDAY_CODES: Map<String, DayOfWeek> = mapOf(
        ContractNames.RRULE_BYDAY_MO to DayOfWeek.MONDAY,
        ContractNames.RRULE_BYDAY_TU to DayOfWeek.TUESDAY,
        ContractNames.RRULE_BYDAY_WE to DayOfWeek.WEDNESDAY,
        ContractNames.RRULE_BYDAY_TH to DayOfWeek.THURSDAY,
        ContractNames.RRULE_BYDAY_FR to DayOfWeek.FRIDAY,
        ContractNames.RRULE_BYDAY_SA to DayOfWeek.SATURDAY,
        ContractNames.RRULE_BYDAY_SU to DayOfWeek.SUNDAY,
    )
    private val UNTIL_DATE = Regex("([0-9]{4})([0-9]{2})([0-9]{2})")
    private val UNTIL_DATE_TIME = Regex("([0-9]{4})([0-9]{2})([0-9]{2})T([0-9]{2})([0-9]{2})([0-9]{2})Z")
    private val POSITIVE_INT = Regex("[1-9][0-9]*")

    private class RuleDraft(val allDay: Boolean?) {
        val seenParts = HashSet<String>()
        var frequency: RRuleFrequency? = null
        var interval: Int? = null
        var byDay: List<DayOfWeek>? = null
        var byMonthDay: Int? = null
        var count: Int? = null
        var until: String? = null
    }

    /**
     * Parses [rule] structurally.
     *
     * [allDay] picks the `UNTIL` form (`YYYYMMDD` for all-day items, `YYYYMMDDTHHMMSSZ` otherwise);
     * null accepts either form when the caller does not know the item's all-day state yet.
     */
    fun parse(rule: String, allDay: Boolean?): ParsedRrule {
        if (rule.isEmpty()) fail("rrule is empty")
        if (LinkText.codePointLength(rule) > Limits.TEXT_RRULE_MAX) {
            fail("rrule is longer than ${Limits.TEXT_RRULE_MAX} characters")
        }
        val draft = RuleDraft(allDay)
        for (part in rule.split(';')) addPart(draft, part)
        val parsedFrequency = draft.frequency ?: fail("FREQ is required")
        if (draft.byDay != null && parsedFrequency != RRuleFrequency.WEEKLY) fail("BYDAY requires WEEKLY")
        if (draft.byMonthDay != null && parsedFrequency != RRuleFrequency.MONTHLY) {
            fail("BYMONTHDAY requires MONTHLY")
        }
        if (draft.count != null && draft.until != null) fail("COUNT and UNTIL are mutually exclusive")
        return ParsedRrule(
            frequency = parsedFrequency,
            interval = draft.interval,
            byDay = draft.byDay,
            byMonthDay = draft.byMonthDay,
            count = draft.count,
            until = draft.until,
        )
    }

    private fun addPart(draft: RuleDraft, part: String) {
        val separator = part.indexOf('=')
        if (separator <= 0 || separator == part.length - 1 || part.indexOf('=', separator + 1) >= 0) {
            fail("malformed part")
        }
        val name = part.substring(0, separator)
        val value = part.substring(separator + 1)
        if (!draft.seenParts.add(name)) fail("duplicate part $name")
        when (name) {
            ContractNames.RRULE_PART_FREQ -> draft.frequency = RRuleFrequency.fromWire(value) ?: fail("unknown FREQ")
            ContractNames.RRULE_PART_INTERVAL ->
                draft.interval = positiveInt(value, Limits.RRULE_INTERVAL_MIN, Limits.RRULE_INTERVAL_MAX)
            ContractNames.RRULE_PART_BYDAY -> draft.byDay = parseByDay(value)
            ContractNames.RRULE_PART_BYMONTHDAY ->
                draft.byMonthDay = positiveInt(value, Limits.RRULE_BYMONTHDAY_MIN, Limits.RRULE_BYMONTHDAY_MAX)
            ContractNames.RRULE_PART_COUNT ->
                draft.count = positiveInt(value, Limits.RRULE_COUNT_MIN, Limits.RRULE_COUNT_MAX)
            ContractNames.RRULE_PART_UNTIL -> draft.until = parseUntil(value, draft.allDay)
            else -> fail("unknown part $name")
        }
    }

    /**
     * Parses [rule] and checks it against the item's start: `BYDAY` includes the start's weekday
     * and `BYMONTHDAY` equals the start's day, in [zone] or the UTC date for an all-day item.
     */
    fun validateForStart(parsed: ParsedRrule, beginMs: Long, allDay: Boolean, zone: ZoneId): ParsedRrule {
        val date = if (allDay) LinkTime.utcDateOf(beginMs) else LinkTime.localDateOf(beginMs, zone)
        parsed.byDay?.let { days ->
            if (date.dayOfWeek !in days) fail("BYDAY must include the start weekday")
        }
        parsed.byMonthDay?.let { day ->
            if (date.dayOfMonth != day) fail("BYMONTHDAY must equal the start day")
        }
        return parsed
    }

    /** The `UNTIL` date of a full validation, if the rule has one. */
    private fun parseUntil(value: String, allDay: Boolean?): String {
        if (allDay == true) {
            if (!UNTIL_DATE.matches(value)) fail("all-day UNTIL must be YYYYMMDD")
            validateUntilDate(value)
            return value
        }
        if (allDay == false) {
            if (!UNTIL_DATE_TIME.matches(value)) fail("UNTIL must be YYYYMMDDTHHMMSSZ")
            validateUntilDateTime(value)
            return value
        }
        if (UNTIL_DATE.matches(value)) {
            validateUntilDate(value)
            return value
        }
        if (UNTIL_DATE_TIME.matches(value)) {
            validateUntilDateTime(value)
            return value
        }
        fail("invalid UNTIL")
    }

    private fun validateUntilDate(value: String) {
        val match = UNTIL_DATE.matchEntire(value) ?: fail("invalid UNTIL")
        val (year, month, day) = match.destructured
        try {
            LocalDate.of(year.toInt(), month.toInt(), day.toInt())
        } catch (_: DateTimeException) {
            fail("invalid UNTIL date")
        }
    }

    private fun validateUntilDateTime(value: String) {
        val match = UNTIL_DATE_TIME.matchEntire(value) ?: fail("invalid UNTIL")
        val year = match.groupValues[1].toInt()
        val month = match.groupValues[2].toInt()
        val day = match.groupValues[3].toInt()
        val hour = match.groupValues[4].toInt()
        val minute = match.groupValues[5].toInt()
        val second = match.groupValues[6].toInt()
        try {
            LocalDate.of(year, month, day)
            LocalTime.of(hour, minute, second)
        } catch (_: DateTimeException) {
            fail("invalid UNTIL date-time")
        }
    }

    private fun parseByDay(value: String): List<DayOfWeek> {
        if (value.isEmpty()) fail("BYDAY is empty")
        val days = ArrayList<DayOfWeek>()
        for (token in value.split(',')) {
            val day = BYDAY_CODES[token] ?: fail("invalid BYDAY value")
            if (day in days) fail("duplicate BYDAY value")
            days.add(day)
        }
        return days
    }

    private fun positiveInt(value: String, min: Int, max: Int): Int {
        if (!POSITIVE_INT.matches(value)) fail("invalid numeric value")
        val number = value.toIntOrNull() ?: fail("numeric value out of range")
        if (number < min || number > max) fail("numeric value outside $min..$max")
        return number
    }

    private fun fail(message: String): Nothing = throw ContractFieldException(ContractNames.F_RRULE, message)
}
