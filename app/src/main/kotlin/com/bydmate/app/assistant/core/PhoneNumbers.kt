package com.bydmate.app.assistant.core

/**
 * The dial string of a raw stored phone number, or null when there is nothing to dial.
 *
 * Trims [raw], keeps digits plus `*` and `#`, keeps a leading `+`, and turns a leading `00` into
 * `+`; spaces, dashes, dots, parentheses and every other non-dial character are dropped. A country
 * code is never added or replaced, so the stored number is dialed as it is: `06-12345678` ->
 * `0612345678`, `0031 6 1234 5678` -> `+31612345678`, `8 (916) 123-45-67` -> `89161234567`,
 * `*123#` -> `*123#`. Returns null when the result holds no digit at all.
 *
 * This is the dial rule applied at the [com.bydmate.app.assistant.ports.DialerPort] boundary, not
 * the visibility rule: [dialableNumber] stays the shared dialability gate for the `call` tool and
 * the card builders, and `ContactNormalizer.normalizeNumber` is a matching key that is never
 * dialed.
 */
internal fun dialString(raw: String?): String? {
    val cleaned = raw?.trim().orEmpty().filter { it.isDigit() || it == '*' || it == '#' || it == '+' }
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
 * The dialable form of a raw phone number: its digits, keeping a leading `+`, or null when [raw]
 * holds no digits at all. A number is dialable only when this returns non-null.
 *
 * This is the single dialability rule shared by the `call` tool (which number may be dialed) and
 * the card builders (whether a Call button renders), so the dial path and the visible button
 * cannot disagree. It drops `*`/`#` and does not rewrite a leading `00` (so a bare `00` passes
 * here while [dialString] rejects it after the `+` conversion); what is actually dialed comes
 * from [dialString].
 */
internal fun dialableNumber(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    val digits = trimmed.filter { it.isDigit() }
    if (digits.isEmpty()) return null
    return if (trimmed.startsWith("+")) "+$digits" else digits
}
