package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.ports.PhoneMessageSender
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.voice.SpokenTextSanitizer
import com.bydmate.app.voice.VoiceLanguage
import java.util.Locale

/**
 * Text cleanup of message read-outs and model-facing message text (Section 4.6.4, AV-18).
 *
 * A read-out replaces every URL with the catalog word for "a link" before the shared
 * [SpokenTextSanitizer] runs, then masks one-time codes, and finally passes the shared sanitizer
 * (which drops emojis and Markdown) with unit expansion off so the read-out stays verbatim.
 * Model-facing text (`messages{text}`) only has its one-time codes masked: the driver's content
 * is otherwise returned as the phone sent it.
 */
object MessageTextCleanup {

    private val phrases = PhraseCatalog()

    /**
     * Bare URLs (`https://...`, `www....`) and common bare domains, replaced with "a link". A bare
     * domain needs a lower-case ending, so two sentences typed without a space ("Ik kom.De trein")
     * are not one.
     */
    private val URL = Regex(
        """(?i)(?:https?://|www\.)\S+|(?<![@\w.-])(?:[a-z0-9-]+\.)+(?-i:com|org|net|nl|ru|io|co|be|de|uk|info|me|app|dev|biz|eu)(?:/\S*)?(?![a-z0-9-])""",
    )

    /**
     * A one-time code candidate (plan MSG-14): 4 to 8 digits, either contiguous or split into
     * groups by a space or a hyphen (`123456`, `123 456`, `123-456`).
     */
    private val CODE_GROUP = Regex("""(?<!\d)\d(?:[ \u00A0-]?\d){3,7}(?!\d)""")

    private val SHORT_NUMBER = Regex("""\+?\d{4,8}""")

    /** Prepares one message's text for a read-out. */
    fun forReadOut(
        text: String,
        language: VoiceLanguage,
        maskCodes: Boolean,
        shortCodeSender: Boolean,
    ): String {
        val withLinkWord = URL.replace(text) { phrases.linkWord(language) }
        val masked = if (maskCodes) maskCodes(withLinkWord, language, shortCodeSender) else withLinkWord
        return SpokenTextSanitizer.sanitize(masked, language, expandUnits = false)
    }

    /** Prepares one message's text for the model: only one-time codes are masked. */
    fun forModel(
        text: String,
        language: VoiceLanguage,
        maskCodes: Boolean,
        shortCodeSender: Boolean,
    ): String = if (maskCodes) maskCodes(text, language, shortCodeSender) else text

    /**
     * Replaces one-time-code candidates (see [CODE_GROUP]) with the catalog word for "a code"
     * when the message carries a one-time-code keyword or came from a short-code sender;
     * otherwise returns [text] unchanged.
     */
    fun maskCodes(text: String, language: VoiceLanguage, shortCodeSender: Boolean): String {
        if (!shouldMask(text, language, shortCodeSender)) return text
        val word = phrases.codeWord(language)
        return CODE_GROUP.replace(text) { word }
    }

    /**
     * True when [text] contains one of the per-language one-time-code keywords as whole words.
     * Matching is case-insensitive and word-bounded (plan MSG-14), so `code` inside `postcode`
     * is not a keyword; a multi-word keyword must appear as that sequence of words. Dutch and
     * German write compounds ("bevestigingscode"), so there any word ending in "code" counts too,
     * except the ones that are no secret (postcode, barcode).
     */
    fun hasCodeKeyword(text: String, language: VoiceLanguage): Boolean {
        val words = wordsOf(text)
        if (words.isEmpty()) return false
        if (language in COMPOUND_LANGUAGES && words.any(::isCodeCompound)) return true
        return phrases.oneTimeCodeKeywords(language).any { keyword ->
            val keywordWords = wordsOf(keyword)
            keywordWords.isNotEmpty() && containsWordSequence(words, keywordWords)
        }
    }

    private fun isCodeCompound(word: String): Boolean =
        word.endsWith(COMPOUND_CODE_ENDING) && word !in PUBLIC_CODES

    /** Lower-case word list of [text], split at every character that is not a letter or digit. */
    private fun wordsOf(text: String): List<String> =
        WORD_SEPARATOR.split(text.lowercase(Locale.ROOT)).filter { it.isNotEmpty() }

    /** True when [sequence] occurs as a contiguous run of words inside [words]. */
    private fun containsWordSequence(words: List<String>, sequence: List<String>): Boolean =
        words.windowed(sequence.size).any { it == sequence }

    /** True when the sender is a short code (4–8 digits) rather than a normal number or name. */
    fun isShortCodeSender(from: String, sender: PhoneMessageSender?): Boolean {
        val candidates = listOfNotNull(from.trim(), sender?.number?.trim(), sender?.e164?.trim())
        return candidates.any { candidate ->
            SHORT_NUMBER.matches(candidate) && isShortCode(candidate)
        }
    }

    private fun shouldMask(text: String, language: VoiceLanguage, shortCodeSender: Boolean): Boolean =
        shortCodeSender || hasCodeKeyword(text, language)

    /** A short code is 4–8 digits and not a normal international number (`+31...`). */
    private fun isShortCode(candidate: String): Boolean {
        if (candidate.startsWith("+")) return false
        val digits = candidate.filter(Char::isDigit)
        return digits.length in MIN_CODE_DIGITS..MAX_CODE_DIGITS
    }

    private const val MIN_CODE_DIGITS = 4
    private const val MAX_CODE_DIGITS = 8

    private const val COMPOUND_CODE_ENDING = "code"
    private val COMPOUND_LANGUAGES = setOf(VoiceLanguage.NL, VoiceLanguage.DE)
    private val PUBLIC_CODES = setOf("postcode", "zipcode", "barcode", "kortingscode", "rabattcode")

    /** Splits text into words for whole-word keyword matching. */
    private val WORD_SEPARATOR = Regex("""[^\p{L}\p{N}]+""")
}
