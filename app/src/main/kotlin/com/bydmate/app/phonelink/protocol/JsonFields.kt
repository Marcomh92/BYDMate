@file:Suppress("TooManyFunctions") // one small builder/accessor per JSON shape the codecs need

package com.bydmate.app.phonelink.protocol

import java.time.ZoneId

/**
 * A decoded field is missing, has the wrong JSON type, fails a range or limit of LP.8/LP.9, or
 * carries an unknown enumeration value in a request.
 *
 * [field] is the wire name of the offending field, which is what `bad_request`'s `detail.field`
 * would name (LP.6). Codecs throw it while encoding or decoding a request so callers can turn it
 * into that field name.
 */
class ContractFieldException(val field: String, message: String) : Exception(message)

/** Throws a [ContractFieldException] naming [field]; keeps validator functions within detekt's throw count. */
fun failField(field: String, message: String): Nothing = throw ContractFieldException(field, message)

/** Builds a [JsonValue.Obj] in insertion order. */
class JsonObjectBuilder internal constructor() {
    private val fields = LinkedHashMap<String, JsonValue>()

    fun put(key: String, value: String) {
        fields[key] = JsonValue.Str(value)
    }

    fun put(key: String, value: Long) {
        fields[key] = JsonValue.Num(value.toString())
    }

    fun put(key: String, value: Int) {
        fields[key] = JsonValue.Num(value.toString())
    }

    fun put(key: String, value: Boolean) {
        fields[key] = JsonValue.Bool(value)
    }

    fun put(key: String, value: JsonValue) {
        fields[key] = value
    }

    fun putIfPresent(key: String, value: String?) {
        if (value != null) put(key, value)
    }

    fun putIfPresent(key: String, value: Long?) {
        if (value != null) put(key, value)
    }

    fun putIfPresent(key: String, value: Int?) {
        if (value != null) put(key, value)
    }

    fun putIfPresent(key: String, value: Boolean?) {
        if (value != null) put(key, value)
    }

    fun putIfPresent(key: String, value: JsonValue?) {
        if (value != null) put(key, value)
    }

    fun putStrings(key: String, values: List<String>) {
        fields[key] = JsonValue.Arr(values.map { JsonValue.Str(it) })
    }

    fun putObjects(key: String, values: List<JsonValue.Obj>) {
        fields[key] = JsonValue.Arr(values)
    }

    fun putArray(key: String, values: List<JsonValue>) {
        fields[key] = JsonValue.Arr(values)
    }

    fun putObject(key: String, block: JsonObjectBuilder.() -> Unit) {
        fields[key] = jsonObject(block)
    }

    fun putArray(key: String, block: JsonArrayBuilder.() -> Unit) {
        fields[key] = jsonArray(block)
    }

    internal fun build(): JsonValue.Obj = JsonValue.Obj(fields)
}

/** Builds a [JsonValue.Arr] in insertion order. */
class JsonArrayBuilder internal constructor() {
    private val items = ArrayList<JsonValue>()

    fun add(value: String) {
        items.add(JsonValue.Str(value))
    }

    fun add(value: Long) {
        items.add(JsonValue.Num(value.toString()))
    }

    fun add(value: Int) {
        items.add(JsonValue.Num(value.toString()))
    }

    fun add(value: Boolean) {
        items.add(JsonValue.Bool(value))
    }

    fun add(value: JsonValue) {
        items.add(value)
    }

    fun addObject(block: JsonObjectBuilder.() -> Unit) {
        items.add(jsonObject(block))
    }

    fun addArray(block: JsonArrayBuilder.() -> Unit) {
        items.add(jsonArray(block))
    }

    internal fun build(): JsonValue.Arr = JsonValue.Arr(items)
}

/** Builds a JSON object with [block]. */
fun jsonObject(block: JsonObjectBuilder.() -> Unit): JsonValue.Obj = JsonObjectBuilder().apply(block).build()

/** Builds a JSON array with [block]. */
fun jsonArray(block: JsonArrayBuilder.() -> Unit): JsonValue.Arr = JsonArrayBuilder().apply(block).build()

/** The integer value of this number token, or null unless it is integer-form within ±(2^53 − 1). */
fun JsonValue.Num.longValueOrNull(): Long? {
    if (!INTEGER_TOKEN.matches(raw)) return null
    val value = raw.toLongOrNull() ?: return null
    return if (value in -Limits.JSON_INT_MAX..Limits.JSON_INT_MAX) value else null
}

private val INTEGER_TOKEN = Regex("-?(0|[1-9][0-9]*)")

private fun JsonValue.Obj.present(key: String): JsonValue? =
    fields[key]?.takeUnless { it is JsonValue.Null }

/** The string at [key]; null when absent or JSON `null`; throws when another type. */
fun JsonValue.Obj.stringOrNull(key: String): String? {
    val value = present(key) ?: return null
    return (value as? JsonValue.Str)?.value ?: throw ContractFieldException(key, "expected a string")
}

/** The required string at [key]. */
fun JsonValue.Obj.requireString(key: String): String =
    stringOrNull(key) ?: throw ContractFieldException(key, "missing required field")

/** The integer at [key]; null when absent or JSON `null`; throws on wrong type or form. */
fun JsonValue.Obj.longOrNull(key: String): Long? {
    val value = present(key) ?: return null
    val number = value as? JsonValue.Num ?: throw ContractFieldException(key, "expected an integer")
    return number.longValueOrNull() ?: throw ContractFieldException(key, "expected an integer")
}

/** The required integer at [key]. */
fun JsonValue.Obj.requireLong(key: String): Long =
    longOrNull(key) ?: throw ContractFieldException(key, "missing required field")

/** The integer at [key] constrained to the Int range, or null when absent. */
fun JsonValue.Obj.intOrNull(key: String): Int? {
    val value = longOrNull(key) ?: return null
    if (value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) {
        throw ContractFieldException(key, "integer out of range")
    }
    return value.toInt()
}

/** The required Int at [key]. */
fun JsonValue.Obj.requireInt(key: String): Int =
    intOrNull(key) ?: throw ContractFieldException(key, "missing required field")

/** The boolean at [key]; null when absent. */
fun JsonValue.Obj.boolOrNull(key: String): Boolean? {
    val value = present(key) ?: return null
    return (value as? JsonValue.Bool)?.value ?: throw ContractFieldException(key, "expected a boolean")
}

/** The required boolean at [key]. */
fun JsonValue.Obj.requireBool(key: String): Boolean =
    boolOrNull(key) ?: throw ContractFieldException(key, "missing required field")

/** The nested object at [key]; null when absent. */
fun JsonValue.Obj.objectOrNull(key: String): JsonValue.Obj? {
    val value = present(key) ?: return null
    return value as? JsonValue.Obj ?: throw ContractFieldException(key, "expected an object")
}

/** The required nested object at [key]. */
fun JsonValue.Obj.requireObject(key: String): JsonValue.Obj =
    objectOrNull(key) ?: throw ContractFieldException(key, "missing required field")

/** The JSON array at [key] as raw values; null when absent. */
fun JsonValue.Obj.arrayOrNull(key: String): List<JsonValue>? {
    val value = present(key) ?: return null
    return (value as? JsonValue.Arr)?.items ?: throw ContractFieldException(key, "expected an array")
}

/** The required JSON array at [key]. */
fun JsonValue.Obj.requireArray(key: String): List<JsonValue> =
    arrayOrNull(key) ?: throw ContractFieldException(key, "missing required field")

/** The string array at [key]; null when absent. */
fun JsonValue.Obj.stringListOrNull(key: String): List<String>? {
    val items = arrayOrNull(key) ?: return null
    return items.map { (it as? JsonValue.Str)?.value ?: throw ContractFieldException(key, "expected an array of strings") }
}

/** The required string array at [key]. */
fun JsonValue.Obj.requireStringList(key: String): List<String> =
    stringListOrNull(key) ?: throw ContractFieldException(key, "missing required field")

/** The object array at [key]; null when absent. */
fun JsonValue.Obj.objectsOrNull(key: String): List<JsonValue.Obj>? {
    val items = arrayOrNull(key) ?: return null
    return items.map { it as? JsonValue.Obj ?: throw ContractFieldException(key, "expected an array of objects") }
}

/** The required object array at [key]. */
fun JsonValue.Obj.requireObjects(key: String): List<JsonValue.Obj> =
    objectsOrNull(key) ?: throw ContractFieldException(key, "missing required field")

/** Throws [ContractFieldException] when [value] counts more than [maxCodePoints] code points. */
fun requireMaxCodePoints(value: String, maxCodePoints: Int, field: String) {
    if (LinkText.codePointLength(value) > maxCodePoints) {
        throw ContractFieldException(field, "longer than $maxCodePoints characters")
    }
}

/** Throws [ContractFieldException] when [value] counts outside [min]..[max] code points. */
fun requireCodePointRange(value: String, min: Int, max: Int, field: String) {
    val length = LinkText.codePointLength(value)
    if (length < min || length > max) throw ContractFieldException(field, "length outside $min..$max characters")
}

/** Throws [ContractFieldException] when [value] is outside [min]..[max]. */
fun requireRange(value: Int, min: Int, max: Int, field: String) {
    if (value < min || value > max) throw ContractFieldException(field, "value outside $min..$max")
}

/** Throws [ContractFieldException] when [value] is outside [min]..[max]. */
fun requireRange(value: Long, min: Long, max: Long, field: String) {
    if (value < min || value > max) throw ContractFieldException(field, "value outside $min..$max")
}

/** Throws [ContractFieldException] unless [value] is a valid `op_key` (LP.6). */
fun requireValidOpKey(value: String) {
    if (!OP_KEY_PATTERN.matches(value)) {
        throw ContractFieldException(ContractNames.F_OP_KEY, "op_key must be 1-64 characters from [A-Za-z0-9._:-]")
    }
}

/** Throws [ContractFieldException] when [value] exceeds the 128-character opaque-id limit. */
fun requireValidId(value: String, field: String) = requireMaxCodePoints(value, Limits.TEXT_ID_MAX, field)

/** Throws [ContractFieldException] unless [value] is an IANA time-zone id of LP.8. */
fun requireValidZone(value: String, field: String = ContractNames.F_TZ) {
    if (value !in ZoneId.getAvailableZoneIds()) {
        throw ContractFieldException(field, "unknown IANA time zone")
    }
}

/** Resolves the wire value [raw] through [wire] to a member of [values], else [other] (LP.6). */
fun <T> enumOrOther(raw: String, values: List<T>, wire: (T) -> String?, other: T): T =
    values.firstOrNull { wire(it) == raw } ?: other

/** Like [enumOrOther], but an unknown value in a request is a field error. */
fun <T> enumStrict(raw: String, field: String, values: List<T>, wire: (T) -> String?): T =
    values.firstOrNull { wire(it) == raw } ?: throw ContractFieldException(field, "unknown value")

/** The wire string of an enum member; an "other"-only member cannot be encoded. */
fun requireWire(wire: String?, field: String): String =
    wire ?: throw ContractFieldException(field, "value has no wire form")

private val OP_KEY_PATTERN = Regex("[A-Za-z0-9._:-]{1,64}")
