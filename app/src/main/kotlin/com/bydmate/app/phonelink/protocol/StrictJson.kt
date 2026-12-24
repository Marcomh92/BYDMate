package com.bydmate.app.phonelink.protocol

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** An immutable JSON value as the protocol carries it (LP.3 JSON). */
sealed interface JsonValue {
    /** A JSON object; [fields] keeps insertion order so writers emit fields in a stable order. */
    data class Obj(val fields: Map<String, JsonValue>) : JsonValue {
        /** The value stored under [key], including a JSON `null`; absent keys return null. */
        operator fun get(key: String): JsonValue? = fields[key]
    }

    /** A JSON array. */
    data class Arr(val items: List<JsonValue>) : JsonValue

    /** A JSON string, already unescaped. */
    data class Str(val value: String) : JsonValue

    /**
     * A JSON number kept as its exact token text.
     *
     * Numbers are never converted through a floating-point type: integer fields accept only
     * integer-form tokens within ±(2^53 − 1) (see [longValueOrNull]), so `1.0` and `1e3` never
     * silently become `1` or `1000`.
     */
    data class Num(val raw: String) : JsonValue

    /** A JSON boolean. */
    data class Bool(val value: Boolean) : JsonValue

    /** The JSON literal `null`. */
    data object Null : JsonValue
}

/** Thrown when a frame payload is not valid strict RFC 8259 JSON per LP.3. */
class JsonParseException(message: String) : Exception(message)

/**
 * Strict RFC 8259 JSON reader and writer for the link protocol (LP.3 JSON).
 *
 * The parser rejects what lenient parsers accept: duplicate keys (compared after unescaping),
 * comments, trailing commas, single-quoted strings, unquoted names, unpaired surrogates (raw or
 * as `\u` escapes), raw control characters in strings, invalid number forms, integer tokens
 * beyond ±(2^53 − 1), a byte-order mark, invalid UTF-8, anything after the top-level value,
 * nesting deeper than [Limits.MAX_JSON_DEPTH] and a top-level value that is not an object.
 *
 * The writer emits compact JSON: no whitespace, fields in insertion order, non-ASCII characters
 * as raw UTF-8 and only the escapes RFC 8259 requires. It throws [IllegalArgumentException]
 * when a value cannot be written: an unpaired surrogate in a string, or a [JsonValue.Num] token
 * that is not an integer within ±(2^53 − 1).
 */
object StrictJson {
    private val BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    /** Parses [bytes] as UTF-8 without a byte-order mark into one top-level JSON object. */
    fun parseObject(bytes: ByteArray): JsonValue.Obj = parseObject(decodeUtf8(bytes))

    /** Parses [text] into one top-level JSON object; the whole string must be consumed. */
    fun parseObject(text: String): JsonValue.Obj {
        val value = StrictJsonParser(text).parseDocument()
        return value as? JsonValue.Obj
            ?: throw JsonParseException("top-level JSON value must be an object")
    }

    /** Writes [value] as compact RFC 8259 JSON. */
    fun write(value: JsonValue): String = buildString { StrictJsonWriter(this).write(value) }

    /** Writes [value] as compact UTF-8 JSON bytes. */
    fun writeBytes(value: JsonValue): ByteArray = write(value).toByteArray(Charsets.UTF_8)

    private fun decodeUtf8(bytes: ByteArray): String {
        if (startsWithBom(bytes)) {
            throw JsonParseException("byte-order mark is not allowed")
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw JsonParseException("invalid UTF-8")
        }
    }

    private fun startsWithBom(bytes: ByteArray): Boolean =
        bytes.size >= BOM.size && bytes.copyOfRange(0, BOM.size).contentEquals(BOM)
}

/** Recursive-descent parser over one decoded JSON text. */
@Suppress("TooManyFunctions") // one small helper per JSON grammar production
private class StrictJsonParser(private val text: String) {
    private var pos = 0

    fun parseDocument(): JsonValue {
        skipWhitespace()
        val value = parseValue(0)
        skipWhitespace()
        if (pos != text.length) fail("unexpected content after the JSON value")
        return value
    }

    private fun parseValue(depth: Int): JsonValue {
        val c = peek() ?: fail("unexpected end of input")
        return when {
            c == '{' -> parseObjectValue(depth + 1)
            c == '[' -> parseArrayValue(depth + 1)
            c == '"' -> JsonValue.Str(parseString())
            c == 't' -> parseLiteral("true", JsonValue.Bool(true))
            c == 'f' -> parseLiteral("false", JsonValue.Bool(false))
            c == 'n' -> parseLiteral("null", JsonValue.Null)
            c == '-' || c in '0'..'9' -> parseNumber()
            else -> fail("unexpected character")
        }
    }

    private fun parseObjectValue(depth: Int): JsonValue.Obj {
        checkDepth(depth)
        pos++
        val fields = LinkedHashMap<String, JsonValue>()
        skipWhitespace()
        if (peek() == '}') {
            pos++
            return JsonValue.Obj(fields)
        }
        while (true) {
            skipWhitespace()
            if (peek() != '"') fail("object member name must be a string")
            val key = parseString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            val value = parseValue(depth)
            if (fields.containsKey(key)) fail("duplicate object key")
            fields[key] = value
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return JsonValue.Obj(fields)
                }
                else -> fail("expected ',' or '}' in object")
            }
        }
    }

    private fun parseArrayValue(depth: Int): JsonValue.Arr {
        checkDepth(depth)
        pos++
        val items = ArrayList<JsonValue>()
        skipWhitespace()
        if (peek() == ']') {
            pos++
            return JsonValue.Arr(items)
        }
        while (true) {
            skipWhitespace()
            items.add(parseValue(depth))
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return JsonValue.Arr(items)
                }
                else -> fail("expected ',' or ']' in array")
            }
        }
    }

    private fun parseLiteral(word: String, value: JsonValue): JsonValue {
        if (!text.startsWith(word, pos)) fail("invalid literal")
        pos += word.length
        return value
    }

    private fun parseString(): String {
        expect('"')
        val builder = StringBuilder()
        while (true) {
            val c = peek() ?: fail("unterminated string")
            pos++
            when {
                c == '"' -> return builder.toString()
                c == '\\' -> appendEscape(builder)
                c.code < 0x20 -> fail("raw control character in string")
                c in '\uD800'..'\uDBFF' -> appendSurrogatePair(builder, c)
                c in '\uDC00'..'\uDFFF' -> fail("unpaired low surrogate")
                else -> builder.append(c)
            }
        }
    }

    private fun appendSurrogatePair(builder: StringBuilder, high: Char) {
        val low = peek() ?: fail("unpaired high surrogate")
        if (low !in '\uDC00'..'\uDFFF') fail("unpaired high surrogate")
        pos++
        builder.append(high).append(low)
    }

    private fun appendEscape(builder: StringBuilder) {
        val escape = peek() ?: fail("unterminated escape")
        pos++
        when (escape) {
            '"' -> builder.append('"')
            '\\' -> builder.append('\\')
            '/' -> builder.append('/')
            'b' -> builder.append('\b')
            'f' -> builder.append('\u000C')
            'n' -> builder.append('\n')
            'r' -> builder.append('\r')
            't' -> builder.append('\t')
            'u' -> builder.append(parseUnicodeEscape())
            else -> fail("invalid escape sequence")
        }
    }

    private fun parseUnicodeEscape(): String {
        val first = readHex4()
        if (first in 0xDC00..0xDFFF) fail("unpaired low surrogate escape")
        if (first !in 0xD800..0xDBFF) return first.toChar().toString()
        if (pos + 2 > text.length || text[pos] != '\\' || text[pos + 1] != 'u') {
            fail("unpaired high surrogate escape")
        }
        pos += 2
        val second = readHex4()
        if (second !in 0xDC00..0xDFFF) fail("unpaired high surrogate escape")
        val codePoint = 0x10000 + ((first - 0xD800) shl 10) + (second - 0xDC00)
        return String(Character.toChars(codePoint))
    }

    private fun readHex4(): Int {
        if (pos + 4 > text.length) fail("truncated unicode escape")
        var value = 0
        repeat(4) {
            val digit = hexDigit(text[pos])
            if (digit < 0) fail("invalid unicode escape")
            value = (value shl 4) or digit
            pos++
        }
        return value
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun parseNumber(): JsonValue.Num {
        val start = pos
        if (peek() == '-') pos++
        val first = peek() ?: fail("invalid number")
        if (first == '0') {
            pos++
        } else if (first in '1'..'9') {
            skipDigits()
        } else {
            fail("invalid number")
        }
        var integerForm = true
        if (peek() == '.') {
            integerForm = false
            pos++
            requireDigits("invalid fraction")
            skipDigits()
        }
        if (peek() == 'e' || peek() == 'E') {
            integerForm = false
            pos++
            if (peek() == '+' || peek() == '-') pos++
            requireDigits("invalid exponent")
            skipDigits()
        }
        val raw = text.substring(start, pos)
        if (integerForm) checkIntegerRange(raw)
        return JsonValue.Num(raw)
    }

    private fun skipDigits() {
        while (peek()?.let { it in '0'..'9' } == true) pos++
    }

    private fun requireDigits(message: String) {
        if (peek()?.let { it in '0'..'9' } != true) fail(message)
    }

    private fun checkIntegerRange(raw: String) {
        val value = raw.toLongOrNull() ?: fail("integer out of range")
        if (value < -Limits.JSON_INT_MAX || value > Limits.JSON_INT_MAX) fail("integer out of range")
    }

    private fun checkDepth(depth: Int) {
        if (depth > Limits.MAX_JSON_DEPTH) fail("JSON nesting deeper than ${Limits.MAX_JSON_DEPTH}")
    }

    private fun skipWhitespace() {
        while (pos < text.length) {
            if (isWhitespace(text[pos])) pos++ else return
        }
    }

    private fun isWhitespace(c: Char): Boolean = when (c) {
        ' ', '\t', '\n', '\r' -> true
        else -> false
    }

    private fun peek(): Char? = if (pos < text.length) text[pos] else null

    private fun expect(c: Char) {
        if (peek() != c) fail("expected '$c'")
        pos++
    }

    private fun fail(message: String): Nothing = throw JsonParseException("$message at offset $pos")
}

/** Compact JSON writer; see [StrictJson] for the rules. */
private class StrictJsonWriter(private val out: StringBuilder) {
    fun write(value: JsonValue) {
        when (value) {
            is JsonValue.Obj -> writeObject(value)
            is JsonValue.Arr -> writeArray(value)
            is JsonValue.Str -> writeString(value.value)
            is JsonValue.Num -> writeNumber(value)
            is JsonValue.Bool -> out.append(if (value.value) "true" else "false")
            JsonValue.Null -> out.append("null")
        }
    }

    private fun writeObject(value: JsonValue.Obj) {
        out.append('{')
        var first = true
        for ((key, member) in value.fields) {
            if (!first) out.append(',')
            first = false
            writeString(key)
            out.append(':')
            write(member)
        }
        out.append('}')
    }

    private fun writeArray(value: JsonValue.Arr) {
        out.append('[')
        value.items.forEachIndexed { index, item ->
            if (index > 0) out.append(',')
            write(item)
        }
        out.append(']')
    }

    /** Writes an integer token within ±(2^53 − 1); fraction, exponent and out-of-range forms are rejected (LP.3). */
    private fun writeNumber(value: JsonValue.Num) {
        require(value.longValueOrNull() != null) {
            "JSON number must be an integer within +/-(2^53 - 1)"
        }
        out.append(value.raw)
    }

    private fun writeString(value: String) {
        out.append('"')
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\u000C' -> out.append("\\f")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c.code < 0x20 -> appendUnicodeEscape(c)
                c in '\uD800'..'\uDBFF' -> appendPair(value, i++)
                c in '\uDC00'..'\uDFFF' -> require(false) { "unpaired surrogate in JSON string" }
                else -> out.append(c)
            }
            i++
        }
        out.append('"')
    }

    private fun appendPair(value: String, index: Int) {
        val low = if (index + 1 < value.length) value[index + 1] else '\u0000'
        require(low in '\uDC00'..'\uDFFF') { "unpaired surrogate in JSON string" }
        out.append(value[index]).append(low)
    }

    private fun appendUnicodeEscape(c: Char) {
        out.append("\\u")
        val hex = Integer.toHexString(c.code).padStart(4, '0')
        out.append(hex)
    }
}
