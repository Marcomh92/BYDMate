@file:Suppress("TooManyFunctions") // text, number and name rules of LP.4 and LP.8 together

package com.bydmate.app.phonelink.protocol

import java.text.Normalizer
import java.util.Locale

/**
 * Text, number and name rules of LP.4 and LP.8.
 *
 * Character limits count Unicode code points and truncation never splits one (LP.3 Conventions).
 */
object LinkText {
    private val REQUEST_NUMBER = Regex("\\+?[0-9]{3,20}")

    /** The number of Unicode code points in [value]. */
    fun codePointLength(value: String): Int = value.codePointCount(0, value.length)

    /** [value] shortened to at most [maxCodePoints] code points without splitting one. */
    fun truncateCodePoints(value: String, maxCodePoints: Int): String {
        if (maxCodePoints <= 0) return ""
        if (codePointLength(value) <= maxCodePoints) return value
        return value.substring(0, value.offsetByCodePoints(0, maxCodePoints))
    }

    /**
     * [value] ready to show for a peer (LP.4): control characters (Unicode category Cc) and the
     * bidirectional-formatting characters U+061C, U+200E, U+200F, U+202A–U+202E and
     * U+2066–U+2069 removed.
     */
    fun sanitizeDisplayName(value: String): String {
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (!isHiddenForDisplay(codePoint)) out.appendCodePoint(codePoint)
            index += Character.charCount(codePoint)
        }
        return out.toString()
    }

    /**
     * The peer-name text a screen shows: [storedName] truncated to
     * [Limits.TEXT_DISPLAY_NAME_MAX] code points, then [sanitizeDisplayName].
     */
    fun displayName(storedName: String): String =
        sanitizeDisplayName(truncateCodePoints(storedName, Limits.TEXT_DISPLAY_NAME_MAX))

    private fun isHiddenForDisplay(codePoint: Int): Boolean {
        if (Character.getType(codePoint) == Character.CONTROL.toInt()) return true
        if (codePoint == 0x061C || codePoint == 0x200E || codePoint == 0x200F) return true
        if (codePoint in 0x202A..0x202E) return true
        return codePoint in 0x2066..0x2069
    }

    /**
     * A number from a request with the separators LP.8 allows removed, or null when what remains
     * is not an optional `+` followed by 3–20 digits.
     *
     * Every Unicode space (a non-breaking space pasted from a contact, say), other white space,
     * and format or control characters (direction marks around a number) are removed as well, so
     * such a contact number is accepted instead of refused (plan IOP-02).
     */
    fun cleanRequestNumber(raw: String): String? {
        val cleaned = buildString(raw.length) {
            var index = 0
            while (index < raw.length) {
                val codePoint = raw.codePointAt(index)
                if (!isIgnoredInNumber(codePoint)) appendCodePoint(codePoint)
                index += Character.charCount(codePoint)
            }
        }
        return cleaned.takeIf { REQUEST_NUMBER.matches(it) }
    }

    /**
     * The request form of one contact number (plan IOP-02): the phone's [e164] when a request
     * accepts it, else the cleaned [number]; null when neither is a valid request number.
     */
    fun requestNumber(number: String?, e164: String?): String? =
        e164?.let(::cleanRequestNumber) ?: number?.let(::cleanRequestNumber)

    /**
     * [raw] as a wire request number (plan IOP-02): the LP.8-allowed separators and ASCII space
     * are kept, while every other Unicode space, white space, format or control character
     * (non-breaking spaces, direction marks pasted from a contact) is removed; null when what
     * remains is not an optional `+` followed by 3-20 digits.
     */
    fun wireRequestNumber(raw: String): String? {
        val cleaned = buildString(raw.length) {
            var index = 0
            while (index < raw.length) {
                val codePoint = raw.codePointAt(index)
                if (isKeptInWireNumber(codePoint)) appendCodePoint(codePoint)
                index += Character.charCount(codePoint)
            }
        }
        return cleaned.takeIf { cleanRequestNumber(it) != null }
    }

    /** LP.8 separators, ASCII space, `+` and digits survive; other Unicode spaces and format/control chars do not. */
    private fun isKeptInWireNumber(codePoint: Int): Boolean = when (codePoint) {
        '-'.code, '.'.code, '('.code, ')'.code, '/'.code, ' '.code -> true
        else -> !Character.isWhitespace(codePoint) &&
            !Character.isSpaceChar(codePoint) &&
            Character.getType(codePoint) != Character.FORMAT.toInt() &&
            Character.getType(codePoint) != Character.CONTROL.toInt()
    }

    /** LP.8 separators plus every Unicode space, other white space and format or control character. */
    private fun isIgnoredInNumber(codePoint: Int): Boolean = when (codePoint) {
        '-'.code, '.'.code, '('.code, ')'.code, '/'.code -> true
        else -> Character.isWhitespace(codePoint) ||
            Character.isSpaceChar(codePoint) ||
            Character.getType(codePoint) == Character.FORMAT.toInt() ||
            Character.getType(codePoint) == Character.CONTROL.toInt()
    }

    /** The ASCII digits of [raw], ignoring every other character. */
    fun digitsOf(raw: String): String = buildString(raw.length) {
        for (c in raw) if (c in '0'..'9') append(c)
    }

    private fun digitsOfNumber(number: String?, e164: String?): String {
        val raw = when {
            number != null -> number
            e164 != null -> e164
            else -> ""
        }
        return digitsOf(raw)
    }

    /**
     * Whether two numbers match per LP.8: equal E.164 forms; or one lacks an E.164 form, both
     * have at least 9 digits, and their last 9 digits are equal; or their digits are equal.
     *
     * Each side passes its stored `number` and optional `e164`; digits come from `number`, or
     * from `e164` when `number` is absent.
     */
    fun numbersMatch(numberA: String?, e164A: String?, numberB: String?, e164B: String?): Boolean {
        if (e164A != null && e164B != null && e164A == e164B) return true
        val digitsA = digitsOfNumber(numberA, e164A)
        val digitsB = digitsOfNumber(numberB, e164B)
        val lacksE164 = e164A == null || e164B == null
        val bothLong = digitsA.length >= Limits.NUMBER_MATCH_MIN_DIGITS &&
            digitsB.length >= Limits.NUMBER_MATCH_MIN_DIGITS
        val sameSuffix = digitsA.takeLast(Limits.NUMBER_MATCH_SUFFIX_DIGITS) ==
            digitsB.takeLast(Limits.NUMBER_MATCH_SUFFIX_DIGITS)
        if (lacksE164 && bothLong && sameSuffix) return true
        return digitsA.isNotEmpty() && digitsA == digitsB
    }

    /**
     * Name normalization of LP.8 (`messages.routes`): Unicode NFKC, lowercase in the root locale,
     * trim, then collapse each run of white space to one space.
     */
    fun normalizeName(raw: String): String {
        val folded = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim()
        val out = StringBuilder(folded.length)
        var pendingSpace = false
        for (c in folded) {
            if (c.isWhitespace()) {
                if (out.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append(c)
            }
        }
        return out.toString()
    }

    /** Whether two names match after normalization (LP.8). */
    fun namesMatch(candidate: String, query: String): Boolean =
        normalizeName(candidate) == normalizeName(query)
}
