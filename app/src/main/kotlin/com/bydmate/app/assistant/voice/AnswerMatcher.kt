package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.AnswerVocabulary
import com.bydmate.app.voice.VoiceLanguage
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Spoken answer category of a closed question (Section 4.7.3): how to answer a ringing call,
 * whether to reply, whether to send a message, and the two special commands that end a call or
 * mute proactive speech for the drive.
 */
enum class AnswerIntent {
    /** Take the call (`answer`, "pick up"). */
    ANSWER,

    /** Decline the call (`decline`, `reject`). */
    DECLINE,

    /** End an active call (`hang up`). */
    HANG_UP,

    /** Agree to a closed question (`yes`, `okay`). */
    YES,

    /** Refuse a closed question (`no`, `cancel`). */
    NO,

    /** Stop proactive announcements for the rest of the drive (`be quiet`). */
    BE_QUIET;

    /** True for [ANSWER] and [YES]: the driver agreed. */
    val isAffirmative: Boolean get() = this == ANSWER || this == YES

    /** True for [DECLINE] and [NO]: the driver said no. */
    val isNegative: Boolean get() = this == DECLINE || this == NO
}

/**
 * Closed-vocabulary matcher for the short spoken answers of Section 4.7.3, in every
 * [VoiceLanguage] and for any recognizer's final text.
 *
 * It is deliberately independent of the offline command packs (which exist only for RU, EN and
 * ES) and of the LLM. Matching is whole-phrase only: [match] folds case (including Turkish
 * dotted and dotless i), strips combining marks and punctuation, removes polite filler words
 * ([AnswerVocabulary.fillers]) from both edges of the utterance, then compares the remaining
 * words with the language's vocabulary from the phrase catalogs. A near miss ("yes yes",
 * "I answer") returns `null` so callers fall through to a normal turn.
 *
 * Stateless apart from a per-language cache of normalized vocabularies; safe to share between
 * threads.
 *
 * [match] serves the general closed questions and takes the short "be quiet" words only with
 * `duringPrompt`; [matchRinging] serves a ringing call from its own vocabulary.
 *
 * @constructor Reads the vocabulary of the driver's language from [phrases].
 */
class AnswerMatcher(private val phrases: PhraseCatalog = PhraseCatalog()) {

    /**
     * Maps the final [utterance] as spoken in [language] to its vocabulary intent.
     *
     * Blank input, filler-only input and words outside the closed vocabulary return `null`;
     * callers must not treat `null` as a refusal. The ambiguous short "be quiet" words (Dutch
     * "stil", German "leise", English "mute") match [AnswerIntent.BE_QUIET] only when
     * [duringPrompt] is true, for example while an assistant question or announcement is active
     * or the driver answers one; otherwise they fall through as a normal turn to the agent.
     */
    fun match(language: VoiceLanguage, utterance: String, duringPrompt: Boolean = false): AnswerIntent? {
        val vocabulary = prepared(language)
        val words = stripFillers(normalizeTokens(utterance), vocabulary.fillers)
        if (words.isEmpty()) return null
        val key = words.joinToString(" ")
        vocabulary.intents[key]?.let { return it }
        return if (duringPrompt) vocabulary.promptIntents[key] else null
    }

    /**
     * Maps [utterance] against the separate ringing-call vocabulary of [language] (plan CLL-08 /
     * SET-15): [AnswerIntent.ANSWER] or [AnswerIntent.DECLINE], or `null` for anything else. A
     * bare acknowledgement such as `okay`, `prima`, `klopt` or `graag` is not part of it, so it
     * neither answers nor declines a ringing call.
     */
    fun matchRinging(language: VoiceLanguage, utterance: String): AnswerIntent? {
        val vocabulary = prepared(language)
        val words = stripFillers(normalizeTokens(utterance), vocabulary.fillers)
        if (words.isEmpty()) return null
        return vocabulary.ringing[words.joinToString(" ")]
    }

    private fun prepared(language: VoiceLanguage): PreparedVocabulary =
        preparedCache.computeIfAbsent(language) { PreparedVocabulary.of(phrases.answerVocabulary(it)) }

    private val preparedCache = ConcurrentHashMap<VoiceLanguage, PreparedVocabulary>()
}

/** Normalized vocabulary of one language: filler word sequences and full-phrase to intent maps. */
private class PreparedVocabulary(
    val fillers: List<List<String>>,
    val intents: Map<String, AnswerIntent>,
    val promptIntents: Map<String, AnswerIntent>,
    val ringing: Map<String, AnswerIntent>,
) {
    companion object {
        fun of(vocabulary: AnswerVocabulary): PreparedVocabulary {
            val fillers = vocabulary.fillers
                .map(::normalizeTokens)
                .filter { it.isNotEmpty() }
                .distinct()
                .sortedByDescending { it.size }
            val intents = LinkedHashMap<String, AnswerIntent>()
            addAll(intents, vocabulary.answer, AnswerIntent.ANSWER)
            addAll(intents, vocabulary.decline, AnswerIntent.DECLINE)
            addAll(intents, vocabulary.hangUp, AnswerIntent.HANG_UP)
            addAll(intents, vocabulary.yes, AnswerIntent.YES)
            addAll(intents, vocabulary.no, AnswerIntent.NO)
            addAll(intents, vocabulary.beQuiet, AnswerIntent.BE_QUIET)
            val promptIntents = LinkedHashMap<String, AnswerIntent>()
            addAll(promptIntents, vocabulary.beQuietShort, AnswerIntent.BE_QUIET)
            val ringing = LinkedHashMap<String, AnswerIntent>()
            addAll(ringing, vocabulary.ringing.answer, AnswerIntent.ANSWER)
            addAll(ringing, vocabulary.ringing.decline, AnswerIntent.DECLINE)
            return PreparedVocabulary(fillers, intents, promptIntents, ringing)
        }

        private fun addAll(
            intents: MutableMap<String, AnswerIntent>,
            phrases: List<String>,
            intent: AnswerIntent,
        ) {
            for (phrase in phrases) {
                val words = normalizeTokens(phrase)
                if (words.isNotEmpty()) intents.putIfAbsent(words.joinToString(" "), intent)
            }
        }
    }
}

/**
 * Folded word list of [text]: lower case, decomposed with NFD and stripped of combining marks
 * (so NFD-decomposable accents, Turkish `İ` and Arabic vowel marks fold away), dotless `ı`
 * folded to `i`, apostrophes removed inside a word, and every other non-letter or digit
 * character treated as a word separator. Letters NFD does not decompose (`ł`, `ø`, `đ`) stay
 * distinct.
 */
private fun normalizeTokens(text: String): List<String> {
    val folded = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(COMBINING_MARKS, "")
        .replace('\u0131', 'i')
    val tokens = mutableListOf<String>()
    val word = StringBuilder()
    for (ch in folded) {
        when {
            ch in APOSTROPHES -> Unit
            ch.isLetterOrDigit() -> word.append(ch)
            word.isNotEmpty() -> {
                tokens += word.toString()
                word.setLength(0)
            }
        }
    }
    if (word.isNotEmpty()) tokens += word.toString()
    return tokens
}

/** Removes every [fillers] sequence from the front and back of [tokens], repeatedly. */
private fun stripFillers(tokens: List<String>, fillers: List<List<String>>): List<String> {
    var start = 0
    var end = tokens.size
    var step = nextFillerTrim(tokens, start, end, fillers)
    while (step != null) {
        start = step.first
        end = step.second
        step = nextFillerTrim(tokens, start, end, fillers)
    }
    return tokens.subList(start, end)
}

/** Returns the bounds after trimming the first matching filler from an edge, or null when none matches. */
private fun nextFillerTrim(
    tokens: List<String>,
    start: Int,
    end: Int,
    fillers: List<List<String>>,
): Pair<Int, Int>? {
    for (filler in fillers) {
        if (matchesAt(tokens, start, end, filler, fromEnd = false)) return start + filler.size to end
        if (matchesAt(tokens, start, end, filler, fromEnd = true)) return start to end - filler.size
    }
    return null
}

private fun matchesAt(
    tokens: List<String>,
    start: Int,
    end: Int,
    filler: List<String>,
    fromEnd: Boolean,
): Boolean {
    if (end - start < filler.size) return false
    val offset = if (fromEnd) end - filler.size else start
    for (index in filler.indices) {
        if (tokens[offset + index] != filler[index]) return false
    }
    return true
}

/** Unicode combining marks left behind by NFD decomposition. */
private val COMBINING_MARKS = Regex("\\p{M}+")

/** Apostrophe variants removed without splitting a word (ASCII, typographic and Uzbek modifiers). */
private val APOSTROPHES: Set<Char> = setOf(
    '\'',
    '\u0060',
    '\u00B4',
    '\u2018',
    '\u2019',
    '\u02BB',
    '\u02BC',
    '\u02BD',
)
