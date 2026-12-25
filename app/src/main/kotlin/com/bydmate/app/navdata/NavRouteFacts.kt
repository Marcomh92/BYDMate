package com.bydmate.app.navdata

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Route-level facts reported alongside guidance: where the route goes when that is known, how long
 * and how far remain, and when the driver is expected to arrive.
 *
 * Every field is optional; 0 / "" means unknown and must stay omitted downstream instead of being
 * presented as zero. [updatedAtMs] is the hub's stamp of the last update and drives the freshness
 * window in [NavGuidanceHub]. [source] names the lane that supplied the record (single-source
 * provenance: when two lanes merge into one record, the last merging lane owns the label while the
 * fields remain independently optional). Fields from two apps are never mixed because guidance
 * family switching clears the previous route.
 *
 * [replacedRouteStartedMs] is set when the driver started this route from a Google Maps screen over
 * a running one: the time the replaced route's guidance began, else 0. A route the app tracks that
 * started at or before it is no longer the one being driven.
 */
data class NavRouteFacts(
    val destination: String = "",
    val remainingTimeSec: Int = 0,
    val remainingDistanceMeters: Int = 0,
    val arrivalTime: String = "",
    val source: String = "",
    val updatedAtMs: Long = 0L,
    val replacedRouteStartedMs: Long = 0L,
) {
    /** True when at least one route fact is known. */
    val hasData: Boolean
        get() = destination.isNotBlank() || remainingTimeSec > 0 ||
            remainingDistanceMeters > 0 || arrivalTime.isNotBlank()

    companion object {
        /** Model-facing clarification shared by every navigation tool when no destination is known. */
        const val DESTINATION_UNKNOWN_HINT =
            "Destination is unknown for a manually started route; ask the driver where they are going."
    }
}

/**
 * Locale-aware parser for route summary texts from Google Maps notifications and its a11y panel.
 *
 * Word tables for every language live in [NAV_WORD_SETS]; the parser accepts the combined English,
 * Russian and Dutch duration and arrival formats and the shared distance units ("1 ч 20 мин · 5,4 км",
 * "1h 20min · 3.4 mi · ETA 19:42", "1 uur 20 minuten · 5,4 km · aankomst 19:42"), including
 * NBSP/NNBSP between a number and its unit. It never invents a destination: none of these strings
 * names one reliably, so a caller supplies [Facts.destination] only from an explicit destination
 * field.
 *
 * [parse] is the loose field extractor for callers that already know the input is a route summary
 * slot (e.g. a notification subText). [parseSummary] is the shaped entry point for arbitrary
 * visible/extra text: it only accepts a record with a duration plus a distance or arrival clock
 * (or a labelled arrival), rejects clock ranges such as opening hours and rejects bare clocks.
 */
@Suppress("TooManyFunctions")
object NavRouteFactsParser {
    data class Facts(
        val destination: String = "",
        val remainingTimeSec: Int = 0,
        val remainingDistanceMeters: Int = 0,
        val arrivalTime: String = "",
    ) {
        val hasData: Boolean
            get() = destination.isNotBlank() || remainingTimeSec > 0 ||
                remainingDistanceMeters > 0 || arrivalTime.isNotBlank()

        fun merge(other: Facts): Facts = Facts(
            destination = destination.ifBlank { other.destination },
            remainingTimeSec = maxOf(remainingTimeSec, other.remainingTimeSec),
            remainingDistanceMeters = maxOf(remainingDistanceMeters, other.remainingDistanceMeters),
            arrivalTime = arrivalTime.ifBlank { other.arrivalTime },
        )
    }

    private val HOUR_UNITS = navAlternation { it.hourUnits }
    private val MINUTE_UNITS = navAlternation { it.minuteUnits }
    private val ARRIVAL_LABELS = navAlternation { it.labelledArrival }
    private const val DISTANCE_UNITS =
        "kilometers?|kilometres?|km|км|miles?|mi|meters?|metres?|m|м|feet|foot|ft"
    private const val SEP = """[\s\u00A0\u202F]*"""

    private val HOURS = regex("""(?<![\d.,])(\d+(?:[.,]\d+)?)$SEP(?:$HOUR_UNITS)(?=$|[^\p{L}])""")
    private val HOUR_MINUTES = regex(
        """(?<![\d.,])(\d+(?:[.,]\d+)?)$SEP(?:$HOUR_UNITS)(?=$|[^\p{L}])$SEP(\d+(?:[.,]\d+)?)$SEP(?:$MINUTE_UNITS)(?=$|[^\p{L}])""",
    )
    private val MINUTES = regex("""(?<![\d.,])(\d+(?:[.,]\d+)?)$SEP(?:$MINUTE_UNITS)(?=$|[^\p{L}])""")
    private val DISTANCE = regex(
        """(?<![\d.,])(\d{1,3}(?:[ \u00A0\u202F]\d{3})+(?:[.,]\d+)?|\d+(?:[.,]\d+)?)$SEP($DISTANCE_UNITS)(?=$|[^\p{L}])""",
    )
    private val ARRIVAL_12 = regex(
        """(?<![\d:])(0?[1-9]|1[0-2]):([0-5]\d)$SEP([ap])\.?m\.?(?=$|[^\p{L}])""",
    )
    private val ARRIVAL_24 = regex("""(?<![\d:])([01]?\d|2[0-3]):([0-5]\d)(?![\d:])""")
    private val CLOCK_RANGE = regex(
        """(?<!\d)\d{1,2}:\d{2}[\s\u00A0\u202F]*[-–—][\s\u00A0\u202F]*\d{1,2}:\d{2}(?!\d)""",
    )
    private val LABELLED_ARRIVAL = regex(
        """(?i)(?<![\p{L}])(?:$ARRIVAL_LABELS)(?:$SEP(?:в|at))?$SEP[:\-–—]?$SEP\d{1,2}:\d{2}""",
    )

    private fun regex(pattern: String): Regex = Regex(pattern, RegexOption.IGNORE_CASE)

    /**
     * Parses every string and merges the known fields; distance/time take the largest candidate
     * in an input, so a next-turn distance never wins over the trip total when both appear.
     */
    fun parse(texts: List<String>): Facts =
        texts.fold(Facts()) { acc, text -> acc.merge(parseSingle(text)) }

    fun parse(text: String): Facts = parse(listOf(text))

    /**
     * Shaped parser: returns non-null only when the inputs form a route summary (duration plus
     * distance or arrival clock, or a labelled arrival). Clock ranges and bare clocks fail closed.
     */
    fun parseSummary(texts: List<String>): Facts? {
        if (texts.isEmpty()) return null
        val facts = parse(texts)
        if (!facts.hasData) return null
        val joined = texts.joinToString(" ")
        val labelledArrival = facts.arrivalTime.isNotBlank() && LABELLED_ARRIVAL.containsMatchIn(joined)
        val durationPlus = facts.remainingTimeSec > 0 &&
            (facts.remainingDistanceMeters > 0 || facts.arrivalTime.isNotBlank())
        return facts.takeIf { labelledArrival || durationPlus }
    }

    fun parseSummary(text: String): Facts? = parseSummary(listOf(text))

    /** True when [text] itself carries a complete summary shape (see [parseSummary]). */
    fun isSummaryMarker(text: String): Boolean = parseSummary(text) != null

    /** True when [text] could be a summary fragment (a duration or a non-range clock marker). */
    fun hasSummarySignal(text: String): Boolean {
        if (text.isBlank()) return false
        val cleaned = stripClockRanges(text)
        val lower = cleaned.lowercase(Locale.ROOT)
        return durationSeconds(lower) > 0 || arrivalClock(cleaned).isNotEmpty()
    }

    private fun parseSingle(text: String): Facts {
        if (text.isBlank()) return Facts()
        val cleaned = stripClockRanges(text)
        val lower = cleaned.lowercase(Locale.ROOT)
        return Facts(
            remainingTimeSec = durationSeconds(lower),
            remainingDistanceMeters = distanceMeters(lower),
            arrivalTime = arrivalClock(cleaned),
        )
    }

    private fun stripClockRanges(text: String): String = CLOCK_RANGE.replace(text, " ")

    private fun durationSeconds(lower: String): Int {
        var best = 0.0
        val combined = HOUR_MINUTES.findAll(lower).map { match ->
            val hours = match.groupValues[1].toDecimalOrNull() ?: 0.0
            val minutes = match.groupValues[2].toDecimalOrNull() ?: 0.0
            best = maxOf(best, hours * 3600.0 + minutes * 60.0)
            match.range
        }.toList()
        HOURS.findAll(lower).forEach { match ->
            if (combined.none { it.contains(match.range.first) }) {
                best = maxOf(best, (match.groupValues[1].toDecimalOrNull() ?: 0.0) * 3600.0)
            }
        }
        MINUTES.findAll(lower).forEach { match ->
            if (combined.none { it.contains(match.range.first) }) {
                best = maxOf(best, (match.groupValues[1].toDecimalOrNull() ?: 0.0) * 60.0)
            }
        }
        if (!best.isFinite() || best <= 0.0) return 0
        return best.coerceAtMost(Int.MAX_VALUE.toDouble()).roundToInt()
    }

    private fun distanceMeters(lower: String): Int =
        DISTANCE.findAll(lower).mapNotNull { metersOf(it) }.maxOrNull() ?: 0

    private fun metersOf(match: MatchResult): Int? {
        val number = match.groupValues[1].replace(" ", "").replace("\u00A0", "").replace("\u202F", "")
            .replace(',', '.').toDoubleOrNull() ?: return null
        if (!number.isFinite() || number <= 0.0) return null
        val meters = when (match.groupValues[2]) {
            "km", "км", "kilometer", "kilometers", "kilometre", "kilometres" -> number * 1000.0
            "mi", "mile", "miles" -> number * 1609.344
            "ft", "foot", "feet" -> number * 0.3048
            else -> number
        }
        if (!meters.isFinite() || meters <= 0.0) return null
        return meters.coerceAtMost(Int.MAX_VALUE.toDouble()).roundToInt()
    }

    private fun arrivalClock(text: String): String {
        ARRIVAL_12.find(text)?.let { match ->
            val hour = match.groupValues[1].toIntOrNull() ?: return@let
            val minute = match.groupValues[2].toIntOrNull() ?: return@let
            val am = match.groupValues[3].equals("a", ignoreCase = true)
            val hour24 = when {
                am && hour == 12 -> 0
                am -> hour
                hour == 12 -> 12
                else -> hour + 12
            }
            return clock(hour24, minute)
        }
        ARRIVAL_24.find(text)?.let { match ->
            val hour = match.groupValues[1].toIntOrNull() ?: return@let
            val minute = match.groupValues[2].toIntOrNull() ?: return@let
            return clock(hour, minute)
        }
        return ""
    }

    private fun clock(hour: Int, minute: Int): String =
        String.format(Locale.ROOT, "%02d:%02d", hour, minute)

    private fun String.toDecimalOrNull(): Double? = replace(',', '.').toDoubleOrNull()
}
