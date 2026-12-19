package com.bydmate.app.assistant.tools

import java.math.BigDecimal
import java.math.BigInteger

private const val NON_FINITE_JSON_MESSAGE = "Non-finite numbers cannot be encoded as JSON"

/**
 * Deterministic JSON encoding shared by tool schemas and result envelopes (Section 4.6).
 *
 * Maps are written in iteration order (use [obj], which returns a [LinkedHashMap]) and lists in
 * index order, so the same input always produces the same bytes. Null map values are omitted;
 * null list items are written as `null`. Supported values: `String`, `Boolean`, `Number`, `Enum`
 * (written as its snake_case wire name), `Map<String, *>`, `Iterable<*>` and `Array<*>`.
 */
object ToolJson {

    /** Encodes [value] as JSON; throws [IllegalArgumentException] for unsupported or non-finite values. */
    fun encode(value: Any?): String = buildString { appendValue(this, value) }

    /** Builds an order-preserving JSON object, omitting entries whose value is null. */
    fun obj(vararg fields: Pair<String, Any?>): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>(fields.size)
        for ((key, value) in fields) {
            if (value != null) map[key] = value
        }
        return map
    }

    /** Builds a JSON array from [items]; null items are kept as JSON `null`. */
    fun arr(vararg items: Any?): List<Any?> = items.toList()

    /**
     * Returns the snake_case wire name of an enum constant: both `HOME_NOT_SET` and `HomeNotSet`
     * become `home_not_set`.
     */
    fun wireName(status: Enum<*>): String {
        val name = status.name
        val out = StringBuilder(name.length + 4)
        for (index in name.indices) {
            val ch = name[index]
            when {
                ch == '_' -> out.append('_')
                !ch.isUpperCase() -> out.append(ch)
                else -> appendWordStart(out, name, index)
            }
        }
        return out.toString()
    }

    private fun appendValue(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> appendString(out, value)
            is Boolean -> out.append(value)
            is Number -> appendNumber(out, value)
            is Enum<*> -> appendString(out, wireName(value))
            is Map<*, *> -> appendMap(out, value)
            is Iterable<*> -> appendIterable(out, value)
            is Array<*> -> appendIterable(out, value.asList())
            else -> require(false) { "Unsupported JSON value: ${value.javaClass.name}" }
        }
    }

    private fun appendString(out: StringBuilder, text: String) {
        out.append('"')
        for (ch in text) {
            when {
                ch == '"' -> out.append("\\\"")
                ch == '\\' -> out.append("\\\\")
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch == '\b' -> out.append("\\b")
                ch == '\u000C' -> out.append("\\f")
                ch < ' ' -> {
                    out.append("\\u")
                    val hex = ch.code.toString(16)
                    repeat(4 - hex.length) { out.append('0') }
                    out.append(hex)
                }
                else -> out.append(ch)
            }
        }
        out.append('"')
    }

    private fun appendNumber(out: StringBuilder, value: Number) {
        when (value) {
            is Double -> appendDouble(out, value)
            is Float -> {
                require(value.isFinite()) { NON_FINITE_JSON_MESSAGE }
                out.append(value)
            }
            is BigDecimal -> {
                val stripped = value.stripTrailingZeros()
                if (stripped.scale() <= 0) {
                    out.append(stripped.toBigInteger().toString())
                } else {
                    out.append(stripped.toPlainString())
                }
            }
            is BigInteger -> out.append(value.toString())
            else -> out.append(value.toLong())
        }
    }

    private fun appendDouble(out: StringBuilder, value: Double) {
        require(value.isFinite()) { NON_FINITE_JSON_MESSAGE }
        if (value == kotlin.math.floor(value) && kotlin.math.abs(value) < 1e15) {
            out.append(value.toLong().toString())
        } else {
            out.append(value)
        }
    }

    private fun appendMap(out: StringBuilder, map: Map<*, *>) {
        out.append('{')
        var first = true
        for ((key, value) in map) {
            if (value == null) continue
            val name = requireNotNull(key as? String) { "JSON object keys must be strings" }
            if (!first) out.append(',')
            first = false
            appendString(out, name)
            out.append(':')
            appendValue(out, value)
        }
        out.append('}')
    }

    private fun appendIterable(out: StringBuilder, items: Iterable<*>) {
        out.append('[')
        var first = true
        for (item in items) {
            if (!first) out.append(',')
            first = false
            appendValue(out, item)
        }
        out.append(']')
    }
}

/** Appends the uppercase letter at [index] as a snake_case word start, adding `_` only after a letter. */
private fun appendWordStart(out: StringBuilder, name: String, index: Int) {
    val previous = name.getOrNull(index - 1)
    val next = name.getOrNull(index + 1)
    val afterLetter = out.isNotEmpty() && out.last() != '_'
    val startsWord = previous?.isLowerCase() == true || next?.isLowerCase() == true
    if (afterLetter && startsWord) out.append('_')
    out.append(name[index].lowercaseChar())
}
