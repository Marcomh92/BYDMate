package com.bydmate.app.assistant.tools

import java.math.BigDecimal
import java.math.BigInteger
import kotlin.math.abs
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

private const val MALFORMED_ARGUMENTS_MESSAGE = "Tool call arguments were not valid JSON; arguments must be a JSON object."
// 2^53: the largest whole-magnitude Double that still has unit precision.
private const val MAX_WHOLE_DOUBLE = 9.007199254740992E15

/** Outcome of validating raw tool arguments against a [ToolSchema]. */
sealed class ValidationResult {
    /** Arguments satisfied the schema; [args] holds the normalised values. */
    data class Valid(val args: ValidatedArgs) : ValidationResult()

    /** Arguments were rejected; [hint] names the problem for the model. */
    data class Invalid(val hint: String) : ValidationResult()
}

private class ValidationError(message: String) : RuntimeException(message)

private fun invalid(message: String): Nothing = throw ValidationError(message)

/**
 * Validates raw JSON tool arguments against a [ToolSchema] before the tool runs (Section 4.6).
 *
 * Enforces required fields, types, enums, inclusive numeric ranges, array item limits and
 * maxLength, and rejects object properties the schema does not define at the root and in nested
 * objects, with a hint naming the unknown parameter. Strings over maxLength are truncated only
 * on a field whose schema opted in to truncation; every other over-length string is rejected
 * with a hint naming the field and limit. Each hint is a single precise English sentence naming
 * the problem parameter or rule.
 */
object ToolValidator {

    /**
     * Validates [argumentsJson] against [schema]; non-object or malformed JSON is invalid.
     * Blank arguments count as `{}` when the schema has no required parameters (some upstreams
     * send an empty string for a no-argument call) and are invalid otherwise.
     */
    fun validate(schema: ToolSchema, argumentsJson: String): ValidationResult {
        val isBlankAllowed = argumentsJson.isBlank() && schema.root.required.isEmpty()
        val raw = if (isBlankAllowed) JSONObject() else parseObject(argumentsJson)
            ?: return ValidationResult.Invalid(MALFORMED_ARGUMENTS_MESSAGE)
        return try {
            val args = validateObject(schema.root, raw, path = null)
            RuleValidator.validate(schema.rules, raw)
            ValidationResult.Valid(args)
        } catch (failure: ValidationError) {
            ValidationResult.Invalid(failure.message ?: "Invalid arguments.")
        }
    }

    private fun validateObject(node: ObjectNode, raw: JSONObject, path: String?): ValidatedArgs {
        val values = LinkedHashMap<String, Any>()
        val truncated = LinkedHashSet<String>()
        val unknown = raw.keys().asSequence().filter { it !in node.properties }.sorted().firstOrNull()
        if (unknown != null) {
            val unknownPath = if (path == null) unknown else "$path.$unknown"
            invalid("Unknown parameter \"$unknownPath\".")
        }
        for ((name, fieldNode) in node.properties) {
            val fieldPath = if (path == null) name else "$path.$name"
            if (!raw.has(name) || raw.isNull(name)) {
                if (name in node.required) invalid("Missing required parameter \"$fieldPath\".")
                continue
            }
            values[name] = validateValue(fieldNode, raw.get(name), fieldPath, name, truncated)
        }
        return ValidatedArgs(values, truncated)
    }

    private fun validateValue(
        node: SchemaNode,
        value: Any,
        path: String,
        name: String,
        truncated: MutableSet<String>,
    ): Any = when (node) {
        is StringNode -> validateString(node, value, path, name, truncated)
        is IntegerNode -> validateInteger(node, value, path)
        is NumberNode -> validateNumber(node, value, path)
        is BooleanNode -> validateBoolean(value, path)
        is ArrayNode -> validateArray(node, value, path, name, truncated)
        is ObjectNode -> validateNestedObject(node, value, path, name, truncated)
    }

    private fun validateString(
        node: StringNode,
        value: Any,
        path: String,
        name: String,
        truncated: MutableSet<String>,
    ): String {
        val text = value as? String ?: invalid("Parameter \"$path\" must be a string.")
        val allowed = node.enum
        if (allowed != null && text !in allowed) {
            invalid("Parameter \"$path\" must be one of: ${allowed.joinToString(", ")}.")
        }
        val maxLength = node.maxLength
        if (maxLength == null || text.length <= maxLength) return text
        if (!node.truncate) {
            invalid("Parameter \"$path\" is too long (maximum $maxLength characters).")
        }
        truncated += name
        // Never split a surrogate pair at the truncation boundary.
        val cut = if (text[maxLength - 1].isHighSurrogate()) maxLength - 1 else maxLength
        return text.take(cut)
    }

    private fun validateInteger(node: IntegerNode, value: Any, path: String): Long {
        val number = value as? Number ?: invalid("Parameter \"$path\" must be an integer.")
        val result = toWholeLong(number) ?: invalid("Parameter \"$path\" must be an integer.")
        val minimum = node.minimum
        if (minimum != null && result < minimum) {
            invalid("Parameter \"$path\" must be at least $minimum.")
        }
        val maximum = node.maximum
        if (maximum != null && result > maximum) {
            invalid("Parameter \"$path\" must be at most $maximum.")
        }
        return result
    }

    private fun validateNumber(node: NumberNode, value: Any, path: String): Double {
        val number = value as? Number ?: invalid("Parameter \"$path\" must be a number.")
        val result = number.toDouble()
        if (!result.isFinite()) invalid("Parameter \"$path\" must be a number.")
        val minimum = node.minimum
        if (minimum != null && result < minimum) {
            invalid("Parameter \"$path\" must be at least ${formatNumber(minimum)}.")
        }
        val maximum = node.maximum
        if (maximum != null && result > maximum) {
            invalid("Parameter \"$path\" must be at most ${formatNumber(maximum)}.")
        }
        return result
    }

    private fun validateBoolean(value: Any, path: String): Boolean =
        value as? Boolean ?: invalid("Parameter \"$path\" must be a boolean.")

    private fun validateArray(
        node: ArrayNode,
        value: Any,
        path: String,
        name: String,
        truncated: MutableSet<String>,
    ): List<Any> {
        val array = value as? JSONArray ?: invalid("Parameter \"$path\" must be an array.")
        val count = array.length()
        val minItems = node.minItems
        if (minItems != null && count < minItems) {
            val unit = if (minItems == 1) "item" else "items"
            invalid("Parameter \"$path\" needs at least $minItems $unit.")
        }
        val maxItems = node.maxItems
        if (maxItems != null && count > maxItems) {
            invalid("Parameter \"$path\" allows at most $maxItems items.")
        }
        val items = ArrayList<Any>(count)
        for (index in 0 until count) {
            val itemPath = "$path[$index]"
            items += validateValue(node.items, array.get(index), itemPath, name, truncated)
        }
        return items
    }

    private fun validateNestedObject(
        node: ObjectNode,
        value: Any,
        path: String,
        name: String,
        truncated: MutableSet<String>,
    ): ValidatedArgs {
        val nested = value as? JSONObject ?: invalid("Parameter \"$path\" must be an object.")
        val args = validateObject(node, nested, path)
        if (args.truncatedFields.isNotEmpty()) truncated += name
        return args
    }

    private fun toWholeLong(number: Number): Long? = when (number) {
        is Int, is Long, is Short, is Byte -> number.toLong()
        is BigInteger -> if (number.bitLength() <= 63) number.toLong() else null
        is BigDecimal -> runCatching { number.toBigIntegerExact() }
            .getOrNull()
            ?.takeIf { it.bitLength() <= 63 }
            ?.toLong()
        is Double -> wholeLongOfDouble(number)
        is Float -> wholeLongOfDouble(number.toDouble())
        else -> null
    }
}

/** Decides whether alternative/field combinations inside [ToolValidationRule]s hold. */
internal object RuleValidator {

    fun validate(rules: List<ToolValidationRule>, raw: JSONObject) {
        for (rule in rules) {
            when (rule) {
                is ToolValidationRule.ExactlyOneOf -> checkExactlyOne(rule, raw)
                is ToolValidationRule.AtMostOneOf -> checkAtMostOne(rule, raw)
                is ToolValidationRule.OnlyWith -> checkOnlyWith(rule, raw)
                is ToolValidationRule.RequiredWhen -> checkRequiredWhen(rule, raw)
            }
        }
    }

    private fun checkExactlyOne(rule: ToolValidationRule.ExactlyOneOf, raw: JSONObject) {
        val count = rule.alternatives.count { isSatisfied(it, raw) }
        if (count != 1) {
            val formatted = joinOr(rule.alternatives.map { "\"${labelOf(it)}\"" })
            invalid("Provide exactly one of $formatted.")
        }
    }

    private fun checkAtMostOne(rule: ToolValidationRule.AtMostOneOf, raw: JSONObject) {
        val provided = rule.fields.count { isPresent(it, raw) }
        if (provided > 1) {
            val formatted = joinOr(rule.fields.map { "\"$it\"" })
            invalid("Use only one of $formatted.")
        }
    }

    private fun checkOnlyWith(rule: ToolValidationRule.OnlyWith, raw: JSONObject) {
        if (isPresent(rule.field, raw) && !isPresent(rule.other, raw)) {
            invalid("Parameter \"${rule.field}\" can only be used together with \"${rule.other}\".")
        }
    }

    private fun checkRequiredWhen(rule: ToolValidationRule.RequiredWhen, raw: JSONObject) {
        if (!isPresent(rule.whenField, raw)) return
        val whenValue = raw.opt(rule.whenField)
        if (whenValue !is String || whenValue !in rule.values) return
        if (!isPresent(rule.field, raw)) {
            invalid("Parameter \"${rule.field}\" is required when \"${rule.whenField}\" is ${describeValues(rule.values)}.")
        }
    }

    private fun describeValues(values: List<String>): String =
        if (values.size == 1) "\"${values.single()}\"" else "one of: ${values.joinToString(", ")}"

    private fun isSatisfied(alternative: ToolValidationRule.Alternative, raw: JSONObject): Boolean =
        if (alternative.mustBeTrue) raw.opt(alternative.field) == true else isPresent(alternative.field, raw)

    private fun isPresent(field: String, raw: JSONObject): Boolean = raw.has(field) && !raw.isNull(field)

    private fun labelOf(alternative: ToolValidationRule.Alternative): String =
        if (alternative.mustBeTrue) "${alternative.field}:true" else alternative.field
}

private fun parseObject(argumentsJson: String): JSONObject? {
    val text = argumentsJson.trim()
    if (text.isEmpty()) return null
    val tokener = JSONTokener(text)
    val value = runCatching { tokener.nextValue() }.getOrNull()
    if (value !is JSONObject) return null
    val trailing = runCatching { tokener.nextClean() }.getOrNull() ?: return null
    return if (trailing == '\u0000') value else null
}

private fun wholeLongOfDouble(value: Double): Long? {
    if (!value.isFinite()) return null
    if (value != floor(value)) return null
    if (abs(value) > MAX_WHOLE_DOUBLE) return null
    return value.toLong()
}

private fun formatNumber(value: Double): String {
    if (value == floor(value) && abs(value) < MAX_WHOLE_DOUBLE) return value.toLong().toString()
    return value.toString()
}

private fun joinOr(parts: List<String>): String {
    if (parts.size <= 1) return parts.joinToString("")
    return parts.dropLast(1).joinToString(", ") + " or " + parts.last()
}
