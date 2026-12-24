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

    /** Sanitizes a name (sender, group title, attendee, organizer, place, app) capped at [MAX_NAME_CHARS]. */
    fun name(raw: String): String = clean(raw, MAX_NAME_CHARS)

    /** Sanitizes a title (event title, reminder text, proposal summary) capped at [MAX_TITLE_CHARS]. */
    fun title(raw: String): String = clean(raw, MAX_TITLE_CHARS)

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
