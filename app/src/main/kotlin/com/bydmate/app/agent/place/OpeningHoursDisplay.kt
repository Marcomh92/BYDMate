package com.bydmate.app.agent.place

/** How [OpeningHoursParser] classifies a comma-separated part of today's parsed hours. */
internal enum class OpeningHoursStatus { CLOSED, ALWAYS, TIMES }

/**
 * Presentation mapping for [OpeningHoursParser]'s stable model tokens.
 *
 * The parser's output stays unchanged in the tool JSON (models may relay it as-is); cards and
 * choice-row details pass the already-localized [closed] / [always] labels here. Time ranges keep
 * their exact text, including the parser's U+2013 en dash.
 */
internal object OpeningHoursDisplay {
    fun localize(hours: String, closed: String, always: String): String =
        hours.split(", ").joinToString(", ") { part ->
            when (OpeningHoursParser.statusOf(part.trim())) {
                OpeningHoursStatus.CLOSED -> closed
                OpeningHoursStatus.ALWAYS -> always
                OpeningHoursStatus.TIMES -> part
            }
        }
}
