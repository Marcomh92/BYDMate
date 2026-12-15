package com.bydmate.app.voice.online

/**
 * Splits streamed answer text into clauses that are short enough to synthesize and play quickly,
 * and that double as the resume unit when an online stream drops.
 *
 * Rules:
 * - a clause ends at a newline (whatever follows it), or after `, ; : — –` or a sentence
 *   terminator (`. ! ? …`) followed by whitespace, or at the end of the fed text;
 * - clauses shorter than [minChars] keep accumulating (avoids one-word fragments);
 * - a clause is never longer than [maxChars]: when the next qualifying boundary lies past the
 *   limit, the clause is force-split at the last word boundary before the limit;
 * - decimal points (`3.5`), common abbreviations and single-letter initials never split;
 * - concatenating the returned clause texts reproduces the fed text exactly (whitespace trimmed).
 *
 * Pure JVM, deterministic, no Android types.
 */
@Suppress("TooManyFunctions") // feed/flush/message-boundary API plus the small split helpers
class SpeechSegmenter(
    private val minChars: Int = MIN_CHARS,
    private val maxChars: Int = MAX_CHARS,
) {
    init {
        require(minChars > 0 && maxChars >= minChars) { "invalid segmenter bounds" }
    }

    private val buffer = StringBuilder()
    private var consumed = 0
    private var sentenceIndex = 0
    private var nextClauseId = 0
    private var messageIndex = 0

    /** Feeds a delta of answer text; returns every clause that is now complete. */
    fun feed(text: String): List<SpeechClause> {
        if (text.isEmpty()) return emptyList()
        buffer.append(text)
        return drain(final = false)
    }

    /** Ends the stream: emits whatever is still buffered as the final clause. */
    fun flush(): List<SpeechClause> {
        val out = drain(final = true).toMutableList()
        if (buffer.isNotBlank()) {
            val clause = emit(0, buffer.length, endsSentence = true)
            if (clause != null) out += clause
        }
        return out
    }

    /** Ends the current output message: emits whatever text is still buffered as that message's
     *  closing clause, then advances the message index for everything fed afterwards. Does not
     *  end the stream; a later [flush] still closes the final message. */
    fun endMessage(): List<SpeechClause> {
        val out = flush()
        messageIndex++
        return out
    }

    private fun drain(final: Boolean): List<SpeechClause> {
        val out = mutableListOf<SpeechClause>()
        while (true) {
            val split = findBoundary(final) ?: return out
            val clause = emit(0, split, endsSentence = endsSentence(split)) ?: continue
            out += clause
        }
    }

    /** Index (exclusive) at which the buffered text should be cut, or null when it should wait. */
    private fun findBoundary(final: Boolean): Int? {
        if (buffer.isEmpty()) return null
        for (i in 0..buffer.length - 1) {
            if (isBoundaryAt(buffer, i, final) && clauseLength(buffer, 0, i + 1) >= minChars) {
                return clampToMaxChars(i + 1)
            }
        }
        return if (clauseLength(buffer, 0, buffer.length) > maxChars) forceSplit() else null
    }

    /** Returns [boundary] when the resulting clause fits [maxChars]; otherwise force-splits. */
    private fun clampToMaxChars(boundary: Int): Int =
        if (clauseLength(buffer, 0, boundary) <= maxChars) boundary else forceSplit()

    /** Cut point for an over-long clause: last word boundary at or before [maxChars]. */
    private fun forceSplit(): Int {
        var cut = minOf(maxChars, buffer.length)
        while (cut > minChars && isInsideWord(cut)) cut--
        if (cut <= minChars) cut = minOf(maxChars, buffer.length)
        // Never separate two digits (a forced cut inside "3.5" or "2026" reads wrong).
        // When no word boundary exists before a long digit run, walking all the way to cut=1
        // would shred the number into single-char clauses; fall back to the maxChars ceiling
        // (one mid-number cut per window) instead.
        while (cut > 1 && isBetweenDigits(cut)) cut--
        if (cut == 1 && buffer.length > 1 && buffer[1].isDigit()) cut = minOf(maxChars, buffer.length)
        return maxOf(cut, 1)
    }

    private fun isInsideWord(cut: Int): Boolean =
        cut < buffer.length && !buffer[cut].isWhitespace() && !buffer[cut - 1].isWhitespace()

    private fun isBetweenDigits(cut: Int): Boolean =
        cut < buffer.length && buffer[cut - 1].isDigit() && buffer[cut].isDigit()

    private fun endsSentence(endExclusive: Int): Boolean {
        val raw = buffer.substring(0, endExclusive)
        if (raw.isBlank()) return false
        if (raw.contains('\n')) return true
        val trimmed = raw.trimEnd()
        return trimmed.isNotEmpty() && trimmed.last() in SENTENCE_END
    }

    private fun emit(start: Int, endExclusive: Int, endsSentence: Boolean): SpeechClause? {
        val raw = buffer.substring(start, endExclusive)
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            buffer.delete(0, endExclusive)
            consumed += endExclusive
            return null
        }
        val leading = raw.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        val clause = SpeechClause(
            id = nextClauseId++,
            text = trimmed,
            charStart = consumed + leading,
            charEnd = consumed + leading + trimmed.length,
            sentenceIndex = sentenceIndex,
            messageIndex = messageIndex,
        )
        buffer.delete(0, endExclusive)
        consumed += endExclusive
        if (endsSentence) sentenceIndex++
        return clause
    }

    private companion object {
        const val MIN_CHARS = 20
        const val MAX_CHARS = 40
        val SENTENCE_END = charArrayOf('.', '!', '?', '…')
    }
}

private val CLAUSE_BOUNDARIES = charArrayOf(',', ';', ':', '—', '–', '!', '?', '…')
private val ABBREVIATIONS = setOf(
    "bijv", "etc", "dhr", "mevr", "ca", "nr", "vs", "zgn", "bv", "nv",
    "т.д", "т.п", "др", "г", "ул", "им", "рис", "стр", "напр", "см",
)

private fun clauseLength(buffer: StringBuilder, start: Int, end: Int): Int =
    buffer.substring(start, end).trim().length

/** True when the boundary character at [index] may end a clause under the segmenter rules. */
private fun isBoundaryAt(buffer: StringBuilder, index: Int, final: Boolean): Boolean {
    val char = buffer[index]
    if (char !in CLAUSE_BOUNDARIES && char != '\n' && char != '.') return false
    if (char == '.' && (isNonBoundaryDot(buffer, index) || isAbbreviation(buffer, index))) return false
    val next = index + 1
    if (char == '\n') return true // a newline always ends a clause, even before a non-space char
    val atEnd = next == buffer.length
    if (!atEnd && !buffer[next].isWhitespace()) return false
    return final || !atEnd
}

private fun isNonBoundaryDot(buffer: StringBuilder, index: Int): Boolean {
    if (index <= 0 || index >= buffer.length - 1) return false
    return buffer[index - 1].isDigit() && buffer[index + 1].isDigit()
}

private fun isAbbreviation(buffer: StringBuilder, dotIndex: Int): Boolean {
    var start = dotIndex - 1
    while (start >= 0 && !buffer[start].isWhitespace()) start--
    val word = buffer.substring(start + 1, dotIndex).lowercase().trim('.')
    if (word.isEmpty()) return true
    if (word.length == 1 && word[0].isLetter()) return true
    return word in ABBREVIATIONS
}
