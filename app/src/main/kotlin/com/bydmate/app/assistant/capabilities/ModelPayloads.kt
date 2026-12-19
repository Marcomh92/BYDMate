package com.bydmate.app.assistant.capabilities

import org.json.JSONArray
import org.json.JSONObject

/**
 * Converts a `ModelViews` JSON object into the ordered payload map that `ToolResult` encodes,
 * recursively; nested objects become maps and arrays become lists.
 */
internal fun JSONObject.toPayload(): Map<String, Any?> {
    val payload = LinkedHashMap<String, Any?>()
    val names = keys()
    while (names.hasNext()) {
        val key = names.next()
        payload[key] = payloadValue(opt(key))
    }
    return payload
}

/** Converts a JSON array (for example `ModelViews.contactNumbers`) into a payload list, recursively. */
internal fun JSONArray.toPayload(): List<Any?> {
    val items = ArrayList<Any?>(length())
    for (index in 0 until length()) items += payloadValue(opt(index))
    return items
}

private fun payloadValue(value: Any?): Any? = when {
    value == null || value == JSONObject.NULL -> null
    value is JSONObject -> value.toPayload()
    value is JSONArray -> value.toPayload()
    value is String || value is Boolean || value is Number -> value
    else -> value.toString()
}
