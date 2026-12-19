package com.bydmate.app.assistant.tools

/**
 * Provider-safe schema of a tool's arguments (Section 4.6, AV-06).
 *
 * Build it with the [ToolSchema] DSL in declaration order. Serialization is deterministic: [json]
 * depends only on the declaration order and the field values, and only provider-safe constructs
 * are ever emitted (object, string, integer, number, boolean, enum, array, maxLength, minimum,
 * maximum, minItems, maxItems, required, description). A parameterless schema serializes to
 * `{"type":"object","properties":{}}`.
 *
 * Rules that JSON Schema cannot express safely live beside the schema and are enforced by
 * [ToolValidator]: [ToolSchemaBuilder.exactlyOneOf], [ToolSchemaBuilder.atMostOneOf] and
 * [ToolSchemaBuilder.onlyWith]. Combinator and free-form-object keywords are never emitted.
 */
class ToolSchema internal constructor(
    internal val root: ObjectNode,
    internal val rules: List<ToolValidationRule>,
) {
    internal val jsonMap: Map<String, Any?> = root.jsonValue()

    /** The byte-stable `parameters` JSON object for this schema. */
    val json: String = ToolJson.encode(jsonMap)

    override fun toString(): String = json

    companion object {
        /**
         * Builds a schema from [block]; throws [IllegalArgumentException] when the declaration
         * is invalid (duplicate or non-snake_case parameter names, unknown rule fields, empty
         * enums, inconsistent limits, array objects without properties or required fields).
         */
        operator fun invoke(block: ToolSchemaBuilder.() -> Unit): ToolSchema {
            val builder = ToolSchemaBuilder()
            builder.block()
            return builder.build()
        }
    }
}
