package com.bydmate.app.assistant.tools

/**
 * Validated, typed tool arguments produced by [ToolValidator] and passed to [Tool.execute].
 *
 * Values are normalised: integers are stored as `Long`, numbers as `Double`, string arrays as
 * `List<String>` and object arrays as `List<ValidatedArgs>` (see [strings] and [objects]).
 * Unknown properties are ignored, and every accessor returns null when the property is absent.
 */
class ValidatedArgs internal constructor(
    rawValues: Map<String, Any>,
    truncatedFieldNames: Set<String>,
) {
    private val values: Map<String, Any> = LinkedHashMap(rawValues)
    private val truncated: Set<String> = LinkedHashSet(truncatedFieldNames)

    /** True when [name] was provided. */
    fun has(name: String): Boolean = values.containsKey(name)

    /** The string value of [name], or null when absent. */
    fun string(name: String): String? = values[name] as? String

    /** The value of [name] declared as a schema enum, or null when absent. */
    fun enumValue(name: String): String? = string(name)

    /**
     * The integer value of [name], or null when absent.
     * Throws [IllegalArgumentException] when the value does not fit in [Int].
     */
    fun int(name: String): Int? {
        val value = values[name] as? Long ?: return null
        require(value in Int.MIN_VALUE..Int.MAX_VALUE) { "Parameter \"$name\" does not fit in Int" }
        return value.toInt()
    }

    /** The number value of [name], or null when absent. */
    fun double(name: String): Double? = values[name] as? Double

    /** The boolean value of [name], or null when absent. */
    fun boolean(name: String): Boolean? = values[name] as? Boolean

    /** The string-array value of [name], or null when absent. */
    fun strings(name: String): List<String>? {
        val list = values[name] as? List<*> ?: return null
        val strings = list.mapNotNull { it as? String }
        return strings.takeIf { it.size == list.size }
    }

    /** The object-array value of [name], or null when absent. */
    fun objects(name: String): List<ValidatedArgs>? {
        val list = values[name] as? List<*> ?: return null
        val objects = list.mapNotNull { it as? ValidatedArgs }
        return objects.takeIf { it.size == list.size }
    }

    /** True when [name] exceeded its schema maxLength and was truncated through the opt-in. */
    fun wasTruncated(name: String): Boolean = name in truncated

    /** Names of this object's fields that were truncated, including fields of nested items. */
    val truncatedFields: Set<String> get() = truncated

    override fun toString(): String = "ValidatedArgs($values)"
}
