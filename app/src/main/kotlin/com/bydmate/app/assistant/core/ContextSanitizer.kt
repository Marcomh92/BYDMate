package com.bydmate.app.assistant.core

/**
 * Context-hygiene sanitizer for third-party text (Section 4.10, item 15).
 *
 * Sender names, group titles, event titles and places that reach `<context>` attribute values,
 * the Appendix B event lines ([ConversationEvents]) and the Section 4.12 card text lines
 * (`EntityCardFactory` event/reminder/message rows and `ConfirmationCardFactory` v3 fields)
 * pass through here: newlines and tabs become spaces, control and format characters (bidi
 * marks, zero-width joiners) are stripped, whitespace collapses to one space, and the text is
 * capped at the limit for its kind. `<context>` attribute values still pass through the
 * attribute escaper, which escapes quotes and angle brackets. Model-facing JSON views
 * (`ModelViews`) return the entity text as stored, and v2 entity cards are unchanged.
 */
object ContextSanitizer {
    /** Cap of a sender, group, organizer, attendee, place or app name (Section 4.10, item 15). */
    const val MAX_NAME_CHARS = 40

    /** Cap of an event title, reminder text or proposal summary (Section 4.10, item 15). */
    const val MAX_TITLE_CHARS = 60

    /** Cap of a calendar event's location text (LP.8); full location text is geocoded, display may shorten. */
    const val MAX_LOCATION_CHARS = 300

    /** Sanitizes a name (sender, group title, attendee, organizer, place, app) capped at [MAX_NAME_CHARS]; full phone numbers are masked to `number ending <last4>`. */
    fun name(raw: String): String = cap(maskPhoneNumbers(clean(raw, MAX_NAME_CHARS)), MAX_NAME_CHARS)

    /** Sanitizes a title (event title, reminder text, proposal summary) capped at [MAX_TITLE_CHARS]; full phone numbers are masked. */
    fun title(raw: String): String = cap(maskPhoneNumbers(clean(raw, MAX_TITLE_CHARS)), MAX_TITLE_CHARS)

    /**
     * Masks phone numbers in third-party text as `number ending <last4>`: international
     * (`+31 6 1234 4821`, `0031...`), national (`06...`) and long bare digit runs. Dates, clock
     * times and shorter quantities stay untouched. Used everywhere model-facing text or logs
     * could carry an unknown sender's full number (MSG-10); the strip and speech may still use
     * the raw number.
     */
    fun maskPhoneNumbers(text: String): String {
        if (text.isEmpty()) return text
        return PHONE_OR_DATE.replace(text) { match ->
            val value = match.value
            if (DATE_PREFIX.matches(value)) return@replace value
            val digits = value.filter(Char::isDigit)
            val first = value.firstOrNull { !it.isWhitespace() }
            val phone = first == '+' || first == '0' || digits.length >= MIN_BARE_PHONE_DIGITS
            val hasSignal = (first == '+' && digits.length >= MIN_INTL_PHONE_DIGITS) ||
                (first == '0' && digits.length >= MIN_NATIONAL_PHONE_DIGITS) ||
                digits.length >= MIN_BARE_PHONE_DIGITS
            if (!phone || !hasSignal || digits.length > MAX_PHONE_DIGITS) value
            else "$NUMBER_ENDING_PREFIX${digits.takeLast(LAST4_DIGITS)}"
        }
    }

    /**
     * Sanitizes a calendar location (Section 4.4.2, LP.8) capped at [MAX_LOCATION_CHARS]; the
     * whole text is kept for geocoding and routing, only display surfaces shorten it.
     */
    fun location(raw: String): String = clean(raw, MAX_LOCATION_CHARS)

    /**
     * Cleans [raw] to one line of text: whitespace runs (including newlines and tabs) become a
     * single space, control and format characters are dropped, the result is trimmed and capped at
     * [maxChars] characters without splitting a surrogate pair.
     */
    fun clean(raw: String, maxChars: Int): String {
        val out = StringBuilder(raw.length)
        var pendingSpace = false
        for (ch in raw) {
            if (ch.isWhitespace()) {
                pendingSpace = out.isNotEmpty()
            } else if (!isControlOrFormat(ch)) {
                if (pendingSpace) out.append(' ')
                pendingSpace = false
                out.append(ch)
            }
        }
        return cap(out, maxChars)
    }

    private const val NUMBER_ENDING_PREFIX = "number ending "
    private const val LAST4_DIGITS = 4
    private const val MIN_INTL_PHONE_DIGITS = 7
    private const val MIN_NATIONAL_PHONE_DIGITS = 7
    private const val MIN_BARE_PHONE_DIGITS = 9
    private const val MAX_PHONE_DIGITS = 15

    private val PHONE_CANDIDATE = Regex("""(?<![A-Za-z0-9+])\+?\d(?:[\s().-]{0,3}\d){6,14}(?![A-Za-z0-9])""")
    private val DATE_PREFIX = Regex("""(?<!\d)\d{4}[-/]\d{1,2}[-/]\d{1,2}(?!\d)""")

    /**
     * Matches either a date or a phone candidate, date first: a date immediately before a
     * number (e.g. `2026-12-18 06 12345678`) is consumed on its own instead of merging with the
     * number into one over-long candidate that would leave the phone number unmasked.
     */
    private val PHONE_OR_DATE = Regex("(?:${DATE_PREFIX.pattern})|(?:${PHONE_CANDIDATE.pattern})")

    private fun isControlOrFormat(ch: Char): Boolean {
        val type = Character.getType(ch)
        return type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt()
    }

    private fun cap(text: CharSequence, maxChars: Int): String {
        if (text.length <= maxChars) return text.toString()
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end).trimEnd()
    }
}
