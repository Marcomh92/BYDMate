package com.bydmate.app.assistant.tools

import org.json.JSONArray
import org.json.JSONObject

/**
 * One tool call from an LLM response. [id] is the provider's tool-call id echoed on the tool
 * message; [argumentsJson] is the raw JSON object text (blank means no arguments).
 */
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String = "{}",
) {
    /**
     * Loop-guard identity: tool name plus canonically sorted arguments, so formatting or key
     * order differences still count as the same call. Unparseable arguments fall back to trimmed text.
     */
    internal fun loopKey(): String {
        val text = argumentsJson.trim().ifEmpty { "{}" }
        val parsed = runCatching { JSONObject(text) }.getOrNull()
        val canonical = if (parsed == null) text else ToolJson.encode(canonicalValue(parsed))
        return "$name\r$canonical"
    }
}

private fun canonicalValue(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> {
        val sorted = LinkedHashMap<String, Any?>()
        for (key in value.keys().asSequence().sorted()) {
            sorted[key] = canonicalValue(value.opt(key))
        }
        sorted
    }
    is JSONArray -> (0 until value.length()).map { index -> canonicalValue(value.opt(index)) }
    else -> value
}
