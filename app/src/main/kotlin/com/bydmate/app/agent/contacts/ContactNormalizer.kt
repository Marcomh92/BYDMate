package com.bydmate.app.agent.contacts

import java.util.Locale

/**
 * Pure string helpers for contact lookup: query cleanup, phone matching keys, and ranking.
 *
 * Everything here is a pure function so the matching rules stay unit-testable without Android.
 * the Russian yo letter folds to its ye counterpart before anything compares (drivers type and say
 * either, and a contact stored with one must be found by the other; the SQL prefilter folds the
 * column the same way). Russian case forms of a given name resolve to the same contact through
 * [stemCandidates]. The real invariant is stem *equality*: a candidate is kept only when at least
 * [MIN_STEM] letters remain after the ending is stripped, and two words match only when one of
 * their candidates is identical — so names that share no letters can never match.
 */
object ContactNormalizer {

    private val PUNCTUATION = Regex("[\\p{Punct}]+")
    private val WHITESPACE = Regex("\\s+")
    private val NON_DIGITS = Regex("\\D+")

    /**
     * Trunk-zero group `(0)` of an international number; duplicated in `PhoneNumbers` so
     * `agent/contacts` stays free of an `assistant/core` dependency.
     */
    private val TRUNK_ZERO_GROUP = Regex("\\(\\s*0\\s*\\)")

    /**
     * Endings stripped (once, longest first) to build a stem candidate. The leftover must keep at
     * least [MIN_STEM] letters, otherwise the word has no stem candidate beyond itself.
     */
    private val STEM_ENDINGS = listOf("ей", "ой", "ем", "ом", "ью", "а", "я", "у", "ю", "е", "и", "ы", "о", "ь")

    private const val MIN_STEM = 3
    private const val MIN_PHONE_DIGITS = 4

    /**
     * Lowercases [query], folds the Russian yo letter to its ye counterpart (drivers say and type
     * either, and a contact stored with one must be found by the other), turns punctuation into
     * spaces, and collapses whitespace.
     * Digits survive untouched so a number fragment still matches.
     */
    fun normalizeQuery(query: String): String =
        query.lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(PUNCTUATION, " ")
            .replace(WHITESPACE, " ")
            .trim()

    /**
     * Matching/deduplication key of [number]: only digits survive; a 10-digit Russian number and
     * an 11-digit one starting with 8 both become `+7…`. An international number (trimmed input
     * starting with `+` or `00`) first loses its trunk-zero group `(0)`, and a leading `00` turns
     * into `+`, so `+31 (0)6 12345678`, `0031 (0)6 12345678` and `+31612345678` all key as
     * `+31612345678`, matching the digits `PhoneNumbers.dialString` dials; domestic forms such as
     * `8 (916) 123-45-67` are untouched. Anything else keeps its digits with a `+` prefix, or is
     * empty when there are no digits at all.
     *
     * This key is for comparisons only and is never dialed: the dialed string comes from
     * `PhoneNumbers.dialString`, which never adds or replaces a country code.
     */
    fun normalizeNumber(number: String): String {
        val trimmed = number.trim()
        val withoutTrunk = when {
            trimmed.startsWith("+") -> trimmed.replace(TRUNK_ZERO_GROUP, "")
            trimmed.startsWith("00") -> "+" + trimmed.drop(2).replace(TRUNK_ZERO_GROUP, "")
            else -> trimmed
        }
        val digits = withoutTrunk.replace(NON_DIGITS, "")
        if (digits.isEmpty()) return ""
        return when {
            digits.length == 10 -> "+7$digits"
            digits.length == 11 && digits.startsWith("8") -> "+7" + digits.drop(1)
            digits.startsWith("7") && digits.length == 11 -> "+$digits"
            else -> "+$digits"
        }
    }

    /**
     * Stem candidates for one word: the word itself plus, for each known ending it carries, the
     * remainder — kept only when at least [MIN_STEM] letters survive the strip. Equality of
     * candidates is what matches; the length floor is what keeps a bare ending from matching.
     */
    fun stemCandidates(word: String): Set<String> {
        val out = LinkedHashSet<String>()
        out += word
        for (ending in STEM_ENDINGS) {
            if (ending.isEmpty() || !word.endsWith(ending)) continue
            val stem = word.dropLast(ending.length)
            if (stem.length >= MIN_STEM) out += stem
        }
        return out
    }

    /**
     * Orders [contacts] for [query], best match first, dropping non-matches. Tiers: exact name,
     * stem-equal name, name prefix, word prefix, phone suffix (≥[MIN_PHONE_DIGITS] digits of the
     * query match the tail of a number), name contains. Ties keep provider order.
     */
    fun rank(contacts: List<Contact>, query: String): List<Contact> {
        val needle = normalizeQuery(query)
        if (needle.isEmpty()) return emptyList()
        val queryDigits = needle.replace(NON_DIGITS, "")
        val queryWords = needle.split(" ").filter { it.length >= MIN_STEM }
        val queryStems = queryWords.flatMap { stemCandidates(it) }.toSet()
        return contacts.mapNotNull { contact ->
            val score = score(contact, needle, queryDigits, queryStems) ?: return@mapNotNull null
            contact to score
        }.sortedByDescending { it.second }.map { it.first }
    }

    private fun score(contact: Contact, needle: String, queryDigits: String, queryStems: Set<String>): Int? {
        val name = normalizeQuery(contact.name)
        if (name.isEmpty()) return null
        if (name == needle) return 100
        val nameWords = name.split(" ").filter { it.isNotEmpty() }
        val nameStems = nameWords.flatMap { stemCandidates(it) }.toSet()
        if (nameStems.intersect(queryStems).isNotEmpty() && nameWords.size == needle.split(" ").size) return 85
        if (name.startsWith(needle)) return 75
        if (nameWords.any { word -> word.startsWith(needle) }) return 60
        if (queryDigits.length >= MIN_PHONE_DIGITS &&
            contact.phones.any { it.normalized.replace("+", "").endsWith(queryDigits) }
        ) {
            return 55
        }
        if (name.contains(needle)) return 40
        if (nameStems.intersect(queryStems).isNotEmpty()) return 35
        return null
    }
}
