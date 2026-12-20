package com.bydmate.app.assistant.core

/**
 * The dialable form of a raw phone number: its digits, keeping a leading `+`, or null when [raw]
 * holds no digits at all. A number is dialable only when this returns non-null.
 *
 * This is the single dialability rule shared by the `call` tool (which number may be dialed) and
 * the card builders (whether a Call button renders), so the dial path and the visible button
 * cannot disagree.
 */
internal fun dialableNumber(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    val digits = trimmed.filter { it.isDigit() }
    if (digits.isEmpty()) return null
    return if (trimmed.startsWith("+")) "+$digits" else digits
}
