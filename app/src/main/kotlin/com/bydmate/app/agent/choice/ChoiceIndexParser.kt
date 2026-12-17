package com.bydmate.app.agent.choice

/** How a spoken answer mapped onto a live choice session. */
sealed interface ParsedChoice {
    /** A 1-based ordinal ("второй", "вариант 2", "the first", "3"). */
    data class Ordinal(val index: Int) : ParsedChoice

    /** The utterance named exactly one option's label. */
    data class Label(val optionId: String) : ParsedChoice

    /** The user dismissed the list. */
    data object Cancel : ParsedChoice

    /** Nothing recognisable — the caller must let the model interpret the utterance. */
    data object None : ParsedChoice
}

/**
 * Turns a short spoken answer into a pick from the visible list.
 *
 * This only runs while a session is live, so a bare digit is safe to read as an ordinal. Anything
 * it cannot map confidently returns [ParsedChoice.None] or [ParsedChoice.Cancel] so the caller
 * falls through to the model instead of acting on a guess (DPP-003: refuse rather than invent).
 * When several option labels match equally, the answer is [ParsedChoice.None] rather than the
 * first match, for the same reason.
 */
object ChoiceIndexParser {

    fun parse(utterance: String, options: List<ChoiceOption>): ParsedChoice {
        val text = normalize(utterance)
        if (text.isEmpty() || options.isEmpty()) return ParsedChoice.None
        if (CANCEL_WORDS.any { text == it }) return ParsedChoice.Cancel

        ordinalFromWord(text)?.let { return inRange(it, options) }
        ordinalFromNumberPhrase(text)?.let { return inRange(it, options) }
        return labelMatch(text, options)
    }

    private fun inRange(index: Int, options: List<ChoiceOption>): ParsedChoice =
        if (index in 1..options.size) ParsedChoice.Ordinal(index) else ParsedChoice.None

    /**
     * Accepts an ordinal only when the utterance is *made of* ordinals: every remaining word (after
     * the filler words "вариант/номер/the/…") must map to the same index. A sentence that merely
     * contains one — "one moment", "wait two seconds", "just a second" — stays [ParsedChoice.None]
     * so the model interprets it, because such phrases are common in the supported languages and a
     * false pick executes the wrong call.
     *
     * "the second one" combines a true ordinal with the cardinal pronoun "one" trailing it; when
     * the only conflict is such a trailing pronoun, the true ordinal wins. The exception needs at
     * least one non-cardinal ordinal token and applies only when the pronoun comes last, so
     * "one two" and "one second" still refuse.
     */
    private fun ordinalFromWord(text: String): Int? {
        val tokens = text.split(' ').filter { it.isNotEmpty() && it !in FILLERS }
        if (tokens.isEmpty()) return null
        val indices = tokens.map { token -> indexOfWord(token) ?: return null }
        indices.distinct().singleOrNull()?.let { return it }
        if (tokens.last() !in CARDINAL_PRONOUNS) return null
        val rest = tokens.dropLast(1)
        val restIndices = rest.mapNotNull { indexOfWord(it) }.distinct()
        if (restIndices.size != 1) return null
        if (rest.none { it !in CARDINAL_WORDS }) return null
        return restIndices.single()
    }

    private fun indexOfWord(token: String): Int? =
        ORDINAL_WORDS.entries.firstOrNull { token in it.value }?.key

    private fun ordinalFromNumberPhrase(text: String): Int? =
        NUMBER_PHRASE.matchEntire(text)?.groupValues?.get(1)?.toIntOrNull()

    private fun labelMatch(text: String, options: List<ChoiceOption>): ParsedChoice {
        val matches = options.filter { option ->
            val label = normalize(option.label)
            when {
                label.isEmpty() -> false
                label == text -> true
                label.length >= MIN_LABEL_MATCH && text.contains(label) -> true
                text.length >= MIN_LABEL_MATCH && label.contains(text) -> true
                else -> false
            }
        }
        return when (matches.size) {
            1 -> ParsedChoice.Label(matches.single().id)
            // Exact equality wins over a substring match even when several labels contain the text.
            else -> matches.firstOrNull { normalize(it.label) == text }
                ?.let { ParsedChoice.Label(it.id) }
                ?: ParsedChoice.None
        }
    }

    private fun normalize(raw: String): String = raw
        .lowercase()
        .replace('ё', 'е')
        .replace(PUNCTUATION, " ")
        .replace(WHITESPACE, " ")
        .trim()

    private val PUNCTUATION = Regex("[«»\"'`.,!?;:()\\[\\]—–-]")
    private val WHITESPACE = Regex("\\s+")

    /**
     * Anchored on purpose: "позвони на номер 2" is a call, not a pick. Only the ordinal itself, or a
     * cue word directly followed by it, is a selection.
     */
    private val NUMBER_PHRASE =
        Regex("(?:(?:вариант|номер|пункт|option|number|choice)\\s*)?(\\d{1,2})")

    /** Words that may surround an ordinal without changing its meaning. */
    private val FILLERS = setOf(
        "вариант", "варианта", "номер", "пункт",
        "option", "number", "choice", "the", "please", "пожалуйста",
    )

    /** Four characters is the point where a substring hit stops being accidental. */
    private const val MIN_LABEL_MATCH = 4

    /** Cardinal number words that also appear in [ORDINAL_WORDS] (existing compatibility). */
    private val CARDINAL_WORDS = setOf("one", "two", "three", "four", "five")

    /** "one" in "the second one" acts as a pronoun, not a competing ordinal. */
    private val CARDINAL_PRONOUNS = setOf("one")

    private val CANCEL_WORDS = setOf(
        "отмена", "отмени", "отменить", "отбой", "забудь", "не надо", "ничего",
        "cancel", "never mind", "nevermind", "forget it", "dismiss",
    )

    /** Ordinal word forms that appear in practice: nominative, genitive, feminine, neuter. */
    private val ORDINAL_WORDS: Map<Int, Set<String>> = mapOf(
        1 to setOf("первый", "первого", "первому", "первая", "первой", "первое", "первую", "one", "first", "1st"),
        2 to setOf("второй", "второго", "вторая", "вторую", "второе", "two", "second", "2nd"),
        3 to setOf("третий", "третьего", "третья", "третью", "третье", "three", "third", "3rd"),
        4 to setOf("четвертый", "четвертого", "четвертая", "четвертую", "четвертое", "four", "fourth", "4th"),
        5 to setOf("пятый", "пятого", "пятая", "пятую", "пятое", "five", "fifth", "5th"),
    )
}
