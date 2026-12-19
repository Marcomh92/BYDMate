package com.bydmate.app.assistant.tools

/**
 * Immutable schema node tree used for deterministic serialization and for validation.
 * Every node emits only the provider-safe construct subset listed in Section 4.6.
 */
internal sealed class SchemaNode {
    /** Deterministic map form; [ToolJson.encode] turns it into the wire JSON. */
    abstract fun jsonValue(): Map<String, Any?>
}

internal class ObjectNode(
    private val description: String?,
    val properties: Map<String, SchemaNode>,
    val required: List<String>,
) : SchemaNode() {
    override fun jsonValue(): Map<String, Any?> = ToolJson.obj(
        "type" to "object",
        "description" to description,
        "properties" to properties.mapValues { (_, node) -> node.jsonValue() },
        "required" to required.takeIf { it.isNotEmpty() },
    )
}

internal class StringNode(
    private val description: String?,
    val enum: List<String>?,
    val maxLength: Int?,
    val truncate: Boolean,
) : SchemaNode() {
    init {
        require(enum == null || enum.isNotEmpty()) { "String enum must not be empty" }
        require(enum == null || enum.distinct().size == enum.size) { "String enum values must be unique" }
        require(maxLength == null || maxLength > 0) { "maxLength must be positive" }
        require(!truncate || maxLength != null) { "truncate requires maxLength" }
    }

    override fun jsonValue(): Map<String, Any?> = ToolJson.obj(
        "type" to "string",
        "description" to description,
        "enum" to enum,
        "maxLength" to maxLength,
    )
}

internal class IntegerNode(
    private val description: String?,
    val minimum: Long?,
    val maximum: Long?,
) : SchemaNode() {
    init {
        require(minimum == null || maximum == null || minimum <= maximum) {
            "integer minimum must not exceed maximum"
        }
    }

    override fun jsonValue(): Map<String, Any?> = ToolJson.obj(
        "type" to "integer",
        "description" to description,
        "minimum" to minimum,
        "maximum" to maximum,
    )
}

internal class NumberNode(
    private val description: String?,
    val minimum: Double?,
    val maximum: Double?,
) : SchemaNode() {
    init {
        require(minimum == null || minimum.isFinite()) { "number minimum must be finite" }
        require(maximum == null || maximum.isFinite()) { "number maximum must be finite" }
        require(minimum == null || maximum == null || minimum <= maximum) {
            "number minimum must not exceed maximum"
        }
    }

    override fun jsonValue(): Map<String, Any?> = ToolJson.obj(
        "type" to "number",
        "description" to description,
        "minimum" to minimum,
        "maximum" to maximum,
    )
}

internal class BooleanNode(private val description: String?) : SchemaNode() {
    override fun jsonValue(): Map<String, Any?> = ToolJson.obj(
        "type" to "boolean",
        "description" to description,
    )
}

internal class ArrayNode(
    private val description: String?,
    val items: SchemaNode,
    val minItems: Int?,
    val maxItems: Int?,
) : SchemaNode() {
    init {
        require(minItems == null || minItems >= 0) { "minItems must not be negative" }
        require(maxItems == null || maxItems >= 0) { "maxItems must not be negative" }
        require(minItems == null || maxItems == null || minItems <= maxItems) {
            "minItems must not exceed maxItems"
        }
    }

    override fun jsonValue(): Map<String, Any?> = ToolJson.obj(
        "type" to "array",
        "description" to description,
        "items" to items.jsonValue(),
        "minItems" to minItems,
        "maxItems" to maxItems,
    )
}
