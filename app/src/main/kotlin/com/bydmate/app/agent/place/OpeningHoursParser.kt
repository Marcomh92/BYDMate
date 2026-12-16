package com.bydmate.app.agent.place

import java.util.Calendar
import java.util.Locale

/**
 * Extracts today's opening hours from an OSM `opening_hours` string.
 *
 * OSM's syntax is large; this parser handles the common rule forms — weekday lists/ranges, `off`,
 * `24/7`, and one or more `HH:MM-HH:MM` ranges per rule — and returns null for anything it cannot
 * parse with confidence. A null result means "unknown", never a guessed schedule.
 */
@Suppress("TooManyFunctions") // parsing, rule resolution and formatting helpers stay together
internal object OpeningHoursParser {

    /**
     * Today's hours for [raw] in the day/time of [calendar], or null when [raw] is empty, not
     * parseable, or any unparseable rule may cover today (so "closed" is never invented). A fully
     * parsed schedule that does not cover today's weekday returns `"закрыто"`.
     */
    fun today(raw: String, calendar: Calendar = Calendar.getInstance()): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.equals("24/7", ignoreCase = true)) return ALWAYS
        val rules = text.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        if (rules.isEmpty()) return null
        return resolveRules(rules, calendar.get(Calendar.DAY_OF_WEEK))
    }

    /**
     * Classifies one parsed status word or range. The status tokens are stable model-facing
     * values; presentation layers localize them through [OpeningHoursDisplay].
     */
    internal fun statusOf(part: String): OpeningHoursStatus = when (part) {
        ALWAYS -> OpeningHoursStatus.ALWAYS
        CLOSED -> OpeningHoursStatus.CLOSED
        else -> OpeningHoursStatus.TIMES
    }

    private fun resolveRules(rules: List<String>, today: Int): String? {
        val ranges = ArrayList<String>()
        var parsedAny = false
        var unknownToday = false
        var closedToday = false
        for (rule in rules) {
            val parsed = parseRule(rule)
            if (parsed == null) {
                unknownToday = skippedMayCoverToday(rule, today) || unknownToday
            } else {
                parsedAny = true
                if (parsed.matches(today)) {
                    closedToday = applyMatchingRule(parsed, ranges)
                }
            }
        }
        if (!parsedAny || unknownToday) return null
        if (closedToday || ranges.isEmpty()) return CLOSED
        return ranges.distinct().joinToString(", ")
    }

    /** Applies a later matching rule, clearing earlier ranges on `off`/`closed`; returns closed state. */
    private fun applyMatchingRule(parsed: ParsedRule, ranges: MutableList<String>): Boolean {
        if (parsed.ranges.isEmpty()) {
            ranges.clear()
            return true
        }
        ranges += parsed.ranges
        return false
    }

    private class ParsedRule(val days: Set<Int>, val ranges: List<String>) {
        fun matches(day: Int): Boolean = day in days
    }

    private fun parseRule(rule: String): ParsedRule? {
        if (rule.equals(TIME_ALWAYS, ignoreCase = true)) return ParsedRule(ALL_DAYS, listOf(ALWAYS))
        val tokens = rule.split(Regex("\\s+"))
        val timeStart = tokens.indexOfFirst { looksLikeTimeOrOff(it) }
        if (timeStart <= 0) return null
        val daySpec = tokens.subList(0, timeStart).joinToString(" ")
        val timeSpec = tokens.subList(timeStart, tokens.size).joinToString(" ")
        val days = parseDays(daySpec) ?: return null
        if (timeSpec.equals(TIME_ALWAYS, ignoreCase = true)) return ParsedRule(days, listOf(ALWAYS))
        if (timeSpec.equals("off", ignoreCase = true) || timeSpec.equals("closed", ignoreCase = true)) {
            return ParsedRule(days, emptyList())
        }
        val rangeParts = timeSpec.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (rangeParts.isEmpty()) return null
        val ranges = rangeParts.map { parseRange(it) ?: return null }
        return ParsedRule(days, ranges)
    }

    /** True when a rule the parser skipped mentions [today] or its day spec cannot be decoded. */
    private fun skippedMayCoverToday(rule: String, today: Int): Boolean {
        val tokens = rule.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        val dayTokens = tokens.takeWhile {
            it.none(Char::isDigit) && !looksLikeTimeOrOff(it)
        }
        if (dayTokens.isEmpty()) return true
        // `PH` names public holidays, never a weekday: a PH-only rule must not poison a weekday schedule.
        if (dayTokens.all { it.equals("PH", ignoreCase = true) }) return false
        val days = parseDays(dayTokens.joinToString(" ")) ?: return true
        return today in days
    }

    private fun looksLikeTimeOrOff(token: String): Boolean =
        token.equals("off", ignoreCase = true) ||
            token.equals("closed", ignoreCase = true) ||
            token.equals(TIME_ALWAYS, ignoreCase = true) ||
            TIME_IN_TEXT.containsMatchIn(token)

    private fun parseDays(spec: String): Set<Int>? {
        val parts = spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val days = HashSet<Int>()
        var sawAny = false
        for (part in parts) {
            val pieces = part.split('-', limit = 2).map { it.trim() }
            if (pieces.any { it.equals("PH", ignoreCase = true) }) {
                sawAny = true
            } else {
                val start = dayOf(pieces.first()) ?: return null
                sawAny = true
                if (pieces.size == 1) {
                    days += start
                } else {
                    val end = dayOf(pieces[1]) ?: return null
                    days += daysInRange(start, end)
                }
            }
        }
        if (!sawAny || days.isEmpty()) return null
        return days
    }

    /** OSM ranges may wrap the week (Fr-Mo); walk forward until [end] is reached. */
    private fun daysInRange(start: Int, end: Int): Set<Int> {
        val days = HashSet<Int>()
        var current = start
        repeat(DAYS_IN_WEEK) {
            days += current
            if (current != end) current = nextDay(current)
        }
        return days
    }

    private fun dayOf(token: String): Int? = when (token.lowercase(Locale.ROOT)) {
        "mo" -> Calendar.MONDAY
        "tu" -> Calendar.TUESDAY
        "we" -> Calendar.WEDNESDAY
        "th" -> Calendar.THURSDAY
        "fr" -> Calendar.FRIDAY
        "sa" -> Calendar.SATURDAY
        "su" -> Calendar.SUNDAY
        else -> null
    }

    private fun nextDay(day: Int): Int = when (day) {
        Calendar.SATURDAY -> Calendar.SUNDAY
        else -> day + 1
    }

    private fun parseRange(raw: String): String? {
        val parts = raw.split('-').map { it.trim() }
        if (parts.size != 2) return null
        val start = parseTime(parts[0]) ?: return null
        val end = parseTime(parts[1]) ?: return null
        return "$start–$end"
    }

    private fun parseTime(raw: String): String? {
        val match = TIME_TOKEN.matchEntire(raw) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        if (hour !in 0..24 || minute !in 0..59) return null
        if (hour == 24 && minute != 0) return null
        return String.format(Locale.ROOT, "%02d:%02d", hour, minute)
    }

    private const val ALWAYS = "круглосуточно"
    private const val CLOSED = "закрыто"
    private const val TIME_ALWAYS = "24/7"
    private const val DAYS_IN_WEEK = 7
    private val ALL_DAYS: Set<Int> = setOf(
        Calendar.MONDAY,
        Calendar.TUESDAY,
        Calendar.WEDNESDAY,
        Calendar.THURSDAY,
        Calendar.FRIDAY,
        Calendar.SATURDAY,
        Calendar.SUNDAY,
    )
    private val TIME_TOKEN = Regex("""^(\d{1,2}):(\d{2})$""")
    private val TIME_IN_TEXT = Regex("""\d{1,2}:\d{2}""")
}
