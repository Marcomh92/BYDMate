package com.bydmate.app.assistant.tools

/** An item schema for an array parameter, built with `stringItem`, `integerItem` and friends. */
class SchemaItem internal constructor(internal val node: SchemaNode)

/** A string array item; [truncate] opts in to shortening values longer than [maxLength]. */
fun stringItem(description: String? = null, maxLength: Int? = null, truncate: Boolean = false): SchemaItem =
    SchemaItem(StringNode(description, null, maxLength, truncate))

/** A string array item restricted to [values]. */
fun enumItem(values: List<String>, description: String? = null): SchemaItem =
    SchemaItem(StringNode(description, values.toList(), null, false))

/** An integer array item with optional inclusive bounds. */
fun integerItem(description: String? = null, minimum: Long? = null, maximum: Long? = null): SchemaItem =
    SchemaItem(IntegerNode(description, minimum, maximum))

/** A number array item with optional inclusive bounds. */
fun numberItem(description: String? = null, minimum: Double? = null, maximum: Double? = null): SchemaItem =
    SchemaItem(NumberNode(description, minimum, maximum))

/** A boolean array item. */
fun booleanItem(description: String? = null): SchemaItem = SchemaItem(BooleanNode(description))

/** An object array item; [block] declares its properties and [ObjectItemBuilder.required] fields. */
fun objectItem(description: String? = null, block: ObjectItemBuilder.() -> Unit): SchemaItem {
    val builder = ObjectItemBuilder()
    builder.block()
    return SchemaItem(builder.build(description))
}
