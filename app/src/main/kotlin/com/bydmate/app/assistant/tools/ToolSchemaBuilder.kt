package com.bydmate.app.assistant.tools

private const val TRUE_SUFFIX = ":true"

/** Marks the schema DSL receivers so nested blocks cannot reach an outer builder by accident. */
@DslMarker
annotation class ToolSchemaDsl

/** Shared property declarations for the root argument object and for object array items. */
@ToolSchemaDsl
open class PropertyScope internal constructor() {
    internal val properties = LinkedHashMap<String, SchemaNode>()
    internal val requiredFields = ArrayList<String>()

    /**
     * Declares a string parameter. With [truncate] set, the validator shortens values longer than
     * [maxLength] instead of rejecting them (only for harmless display text such as card copy).
     */
    fun string(name: String, description: String? = null, maxLength: Int? = null, truncate: Boolean = false) {
        addProperty(name, StringNode(description, null, maxLength, truncate))
    }

    /** Declares a string parameter restricted to [values]. */
    fun enumString(name: String, values: List<String>, description: String? = null) {
        addProperty(name, StringNode(description, values.toList(), null, false))
    }

    /** Declares an integer parameter with optional inclusive bounds. */
    fun integer(name: String, description: String? = null, minimum: Long? = null, maximum: Long? = null) {
        addProperty(name, IntegerNode(description, minimum, maximum))
    }

    /** Declares a number parameter with optional inclusive bounds. */
    fun number(name: String, description: String? = null, minimum: Double? = null, maximum: Double? = null) {
        addProperty(name, NumberNode(description, minimum, maximum))
    }

    /** Declares a boolean parameter. */
    fun boolean(name: String, description: String? = null) {
        addProperty(name, BooleanNode(description))
    }

    /** Declares an array parameter whose elements follow [items]. */
    fun array(
        name: String,
        items: SchemaItem,
        description: String? = null,
        minItems: Int? = null,
        maxItems: Int? = null,
    ) {
        addProperty(name, ArrayNode(description, items.node, minItems, maxItems))
    }

    /** Marks already-declared parameters as required, keeping the given order. */
    fun required(vararg names: String) {
        for (name in names) {
            if (name !in requiredFields) requiredFields += name
        }
    }

    private fun addProperty(name: String, node: SchemaNode) {
        require(PARAMETER_NAME.matches(name)) { "Parameter name must be snake_case: $name" }
        require(!properties.containsKey(name)) { "Duplicate parameter: $name" }
        properties[name] = node
    }

    internal companion object {
        private val PARAMETER_NAME = Regex("[a-z][a-z0-9_]*")
    }
}

/** DSL builder for a tool's root argument object. */
@ToolSchemaDsl
class ToolSchemaBuilder internal constructor() : PropertyScope() {
    private val rules = ArrayList<ToolValidationRule>()

    /**
     * Requires exactly one of [fields]; an entry written `name:true` only counts when that
     * boolean parameter is present and true (for example `exactlyOneOf("id", "all:true")`).
     */
    fun exactlyOneOf(vararg fields: String) {
        require(fields.size >= 2) { "exactlyOneOf needs at least two alternatives" }
        val alternatives = fields.map { field ->
            val flag = field.endsWith(TRUE_SUFFIX)
            val name = if (flag) field.removeSuffix(TRUE_SUFFIX) else field
            ToolValidationRule.Alternative(name, flag)
        }
        rules += ToolValidationRule.ExactlyOneOf(alternatives)
    }

    /** Allows at most one of [fields]. */
    fun atMostOneOf(vararg fields: String) {
        require(fields.size >= 2) { "atMostOneOf needs at least two fields" }
        rules += ToolValidationRule.AtMostOneOf(fields.toList())
    }

    /** Allows [field] only together with [other]. */
    fun onlyWith(field: String, other: String) {
        rules += ToolValidationRule.OnlyWith(field, other)
    }

    /**
     * Requires [field] when [whenField] holds one of [values] (for example
     * `requiredWhen("title", "action", "create")`); [field] stays optional for other values.
     */
    fun requiredWhen(field: String, whenField: String, vararg values: String) {
        require(values.isNotEmpty()) { "requiredWhen needs at least one value for \"$whenField\"" }
        rules += ToolValidationRule.RequiredWhen(field, whenField, values.toList())
    }

    internal fun build(): ToolSchema {
        for (name in requiredFields) {
            require(properties.containsKey(name)) { "required() names an unknown parameter: $name" }
        }
        for (rule in rules) validateRule(rule)
        return ToolSchema(ObjectNode(null, LinkedHashMap(properties), requiredFields.toList()), rules.toList())
    }

    private fun validateRule(rule: ToolValidationRule) {
        when (rule) {
            is ToolValidationRule.ExactlyOneOf -> {
                val names = rule.alternatives.map { it.field }
                require(names.distinct().size == names.size) { "exactlyOneOf repeats a parameter: $names" }
                for (alternative in rule.alternatives) {
                    val node = requireNotNull(properties[alternative.field]) {
                        "exactlyOneOf names an unknown parameter: ${alternative.field}"
                    }
                    if (alternative.mustBeTrue) {
                        require(node is BooleanNode) { "${alternative.field}:true must be a boolean parameter" }
                    }
                }
            }
            is ToolValidationRule.AtMostOneOf -> {
                require(rule.fields.distinct().size == rule.fields.size) {
                    "atMostOneOf repeats a parameter: ${rule.fields}"
                }
                for (field in rule.fields) {
                    require(properties.containsKey(field)) { "atMostOneOf names an unknown parameter: $field" }
                }
            }
            is ToolValidationRule.OnlyWith -> {
                require(rule.field != rule.other) { "onlyWith must name two different parameters" }
                require(properties.containsKey(rule.field)) { "onlyWith names an unknown parameter: ${rule.field}" }
                require(properties.containsKey(rule.other)) { "onlyWith names an unknown parameter: ${rule.other}" }
            }
            is ToolValidationRule.RequiredWhen -> validateRequiredWhen(rule)
        }
    }

    private fun validateRequiredWhen(rule: ToolValidationRule.RequiredWhen) {
        require(rule.field != rule.whenField) { "requiredWhen must name two different parameters" }
        require(properties.containsKey(rule.field)) { "requiredWhen names an unknown parameter: ${rule.field}" }
        val whenNode = requireNotNull(properties[rule.whenField]) {
            "requiredWhen names an unknown parameter: ${rule.whenField}"
        }
        require(whenNode is StringNode) { "requiredWhen needs a string or enum parameter: ${rule.whenField}" }
        require(rule.values.distinct().size == rule.values.size) {
            "requiredWhen repeats a value for \"${rule.whenField}\": ${rule.values}"
        }
        val allowed = whenNode.enum
        if (allowed != null) {
            val unknown = rule.values.filter { it !in allowed }
            require(unknown.isEmpty()) { "requiredWhen values are not in the enum of \"${rule.whenField}\": $unknown" }
        }
    }
}

/** DSL builder for an object inside an array; every object item needs properties and required fields. */
@ToolSchemaDsl
class ObjectItemBuilder internal constructor() : PropertyScope() {
    internal fun build(description: String?): ObjectNode {
        require(properties.isNotEmpty()) { "An object array item needs at least one property" }
        require(requiredFields.isNotEmpty()) { "An object array item needs at least one required field" }
        for (name in requiredFields) {
            require(properties.containsKey(name)) { "required() names an unknown parameter: $name" }
        }
        return ObjectNode(description, LinkedHashMap(properties), requiredFields.toList())
    }
}
