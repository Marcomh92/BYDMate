package com.bydmate.app.navdata

/** Interface language of a navigator app; selects one [NavWordSet] from [NAV_WORD_SETS]. */
internal enum class NavLanguage { EN, RU, NL }

/**
 * Word lists one language contributes to the route-facts parser and the maneuver dictionary.
 *
 * Every list holds lower-case plain words or phrases as the navigator renders them; regex builders
 * escape each entry, so entries are text rather than patterns. [hourUnits] and [minuteUnits] are
 * matched directly after a number, [labelledArrival] directly before an arrival clock, and
 * [arrivalPhrases] as bounded words or phrases against maneuver descriptions. [patternWords] are the
 * individual words of the maneuver patterns that the field journal may keep from an unmatched text.
 */
internal data class NavWordSet(
    val hourUnits: List<String>,
    val minuteUnits: List<String>,
    val labelledArrival: List<String>,
    val arrivalPhrases: List<String>,
    val patternWords: List<String>,
)

/**
 * Per-language word tables shared by [NavRouteFactsParser] and [NavManeuverCodes].
 *
 * Every route-fact alternation ([navAlternation]) and the maneuver pattern vocabulary
 * (`NavManeuverCodes.PATTERN_WORDS`) pick up all entries here automatically. Maneuver arrival
 * phrases are wired to their pattern per language in `NavManeuverCodes`: today only `NL_ARRIVE`
 * reads this table, while the EN and RU maneuver phrase tables stay verbatim in that object. A new
 * language therefore needs one entry here plus its maneuver arrival pattern. The NL entry is a
 * candidate set, unverified until the navigator text capture shows real Dutch Maps strings.
 */
internal val NAV_WORD_SETS: Map<NavLanguage, NavWordSet> = linkedMapOf(
    NavLanguage.EN to NavWordSet(
        hourUnits = listOf("hours", "hour", "hrs", "hr", "h"),
        minuteUnits = listOf("minutes", "minute", "mins", "min"),
        labelledArrival = listOf("eta", "arrival"),
        arrivalPhrases = listOf(
            "arrive", "arrived", "arriving", "arrival", "destination", "route ended",
            "finish", "finished", "completed", "end of route", "done",
        ),
        patternWords = listOf(
            "left", "right", "slight", "slightly", "bear", "keep", "fork", "veer", "exit", "sharp", "sharply", "hard",
            "u-turn", "u", "turn", "uturn", "around", "back", "arrive", "arrived", "arriving", "arrival", "destination",
            "route", "ended", "finish", "finished", "completed", "end", "of", "done", "waypoint", "waypoints", "via",
            "point", "way", "intermediate", "straight", "continue", "ahead", "forward", "the", "ferry", "leave",
            "roundabout", "traffic", "circle", "circular", "tunnel", "number",
        ),
    ),
    NavLanguage.RU to NavWordSet(
        hourUnits = listOf("часов", "часа", "час", "ч"),
        minuteUnits = listOf("минут", "минуты", "минута", "мин"),
        labelledArrival = listOf("прибытие", "прибытия", "прибыть"),
        arrivalPhrases = listOf(
            "вы прибыли", "маршрут завершён", "до конца маршрута", "конец маршрута",
            "конечная", "достигнут", "прибытие",
        ),
        patternWords = listOf(
            "влево", "вправо", "лево", "право", "левый", "левая", "правый", "правая", "плавно", "резко", "круто",
            "кольца", "кольцевая", "круговая", "разворачивайтесь", "съезд", "съезда", "№",
        ),
    ),
    NavLanguage.NL to NavWordSet(
        hourUnits = listOf("uur", "u"),
        minuteUnits = listOf("min", "minuten"),
        labelledArrival = listOf("aankomst"),
        arrivalPhrases = listOf(
            "aankomst", "aankomsttijd", "aangekomen", "bestemming", "bestemming bereikt",
            "u bent aangekomen", "arrive",
        ),
        patternWords = listOf(
            "aankomst", "aankomsttijd", "aangekomen", "bestemming", "bereikt", "u", "bent",
            "uur", "minuten", "arrive",
        ),
    ),
)

/**
 * Escaped `|`-separated alternation of [words]: deduplicated, sorted longest-first (so `minuten`
 * is tried before `min` and `uur` before `u`) and regex-escaped. Callers build it once per regex at
 * object initialisation and must not call it per parsed text.
 */
internal fun wordAlternation(words: List<String>): String =
    words.distinct()
        .sortedByDescending { it.length }
        .joinToString("|") { Regex.escape(it) }

/**
 * [wordAlternation] over the lists every language returns from [selector]; same ordering, escaping
 * and build-once contract as [wordAlternation].
 */
internal fun navAlternation(selector: (NavWordSet) -> List<String>): String =
    wordAlternation(NAV_WORD_SETS.values.flatMap(selector))
