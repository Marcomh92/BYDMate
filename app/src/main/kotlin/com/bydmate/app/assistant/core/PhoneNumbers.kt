package com.bydmate.app.assistant.core

/**
 * Trunk-zero group `(0)` of an international number; duplicated in `ContactNormalizer` so
 * `agent/contacts` stays free of an `assistant/core` dependency.
 */
private val TRUNK_ZERO_GROUP = Regex("\\(\\s*0\\s*\\)")

/**
 * The dial string of a raw stored phone number, or null when there is nothing to dial.
 *
 * Trims [raw], keeps digits plus `*` and `#`, keeps a leading `+`, and turns a leading `00` into
 * `+`; spaces, dashes, dots, parentheses and every other non-dial character are dropped. An
 * international input (starting with `+` or `00`) first loses its trunk-zero group `(0)`, so
 * `+31 (0)6 12345678` -> `+31612345678` and `0031 (0)6 12345678` -> `+31612345678`, while a
 * domestic number such as `8 (916) 123-45-67` keeps its digits untouched. A country code is
 * never added or replaced, so the stored number is dialed as it is: `06-12345678` ->
 * `0612345678`, `8 (916) 123-45-67` -> `89161234567`, `*123#` -> `*123#`. Returns null when the
 * result holds no digit at all.
 *
 * This is the dial rule applied at the [com.bydmate.app.assistant.ports.DialerPort] boundary, and
 * [dialableNumber] derives its dialability verdict from it: the `call` tool, the dialer and the
 * card builders all agree on whether a number can be dialed. `ContactNormalizer.normalizeNumber`
 * strips the same `(0)` group to form its matching key, which is never dialed.
 */
internal fun dialString(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    val withoutTrunk = if (trimmed.startsWith("+") || trimmed.startsWith("00")) {
        trimmed.replace(TRUNK_ZERO_GROUP, "")
    } else {
        trimmed
    }
    val cleaned = withoutTrunk.filter { it.isDigit() || it == '*' || it == '#' || it == '+' }
    if (cleaned.isEmpty()) return null
    val keepPlus = cleaned.startsWith("+")
    val body = cleaned.filter { it.isDigit() || it == '*' || it == '#' }
    val dialed = when {
        keepPlus -> "+$body"
        body.startsWith("00") -> "+" + body.drop(2)
        else -> body
    }
    return dialed.takeIf { candidate -> candidate.any { it.isDigit() } }
}

/**
 * The dialable form of a raw phone number, or null when [raw] holds no dialable digit.
 *
 * This is the same rule as [dialString], which the `call` tool, the dialer and the card builders
 * check before dialing or rendering a Call button; it returns exactly [dialString], so the
 * visible button and the dialed string cannot disagree. A number is dialable only when this
 * returns non-null: `*123#` is dialable, a bare `00` or digit-free text is not.
 */
internal fun dialableNumber(raw: String?): String? = dialString(raw)
