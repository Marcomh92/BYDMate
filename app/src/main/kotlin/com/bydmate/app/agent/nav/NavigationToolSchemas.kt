package com.bydmate.app.agent.nav

import org.json.JSONArray
import org.json.JSONObject

/**
 * Schemas for the four navigation tools.
 *
 * Descriptions are the contract with the model and stay terse on purpose: the schema array is part of
 * the cached prompt prefix, and a long description is paid for on every turn of every session.
 */
internal fun navigationStartSchema(): JSONObject = toolSchema(
    name = "navigation_start",
    description = "Запустить навигацию до места, можно с остановками. ok=false — не говори, что запустил.",
    required = listOf("destination"),
    properties = JSONObject().apply {
        put("destination", stringProperty("Адрес, название места или «широта,долгота»"))
        put("waypoints", stringArrayProperty("Промежуточные остановки по порядку, до 5"))
    },
)

internal fun navigationAddStopSchema(): JSONObject = toolSchema(
    name = "navigation_add_stop",
    description = "Добавить остановку в текущий маршрут. Google Maps перезапускает навигацию заново.",
    required = listOf("destination"),
    properties = JSONObject().apply {
        put("destination", stringProperty("Адрес или название места остановки"))
    },
)

internal fun navigationClearSchema(): JSONObject = toolSchema(
    name = "navigation_clear",
    description = "Остановить навигацию. Если навигатор не умеет — вернёт unsupported, не выдумывай успех.",
    properties = JSONObject(),
)

internal fun navigationStatusSchema(): JSONObject = toolSchema(
    name = "navigation_status",
    description = "Каким навигатором управляем и какой маршрут приложение запускало.",
    properties = JSONObject(),
)

private fun toolSchema(
    name: String,
    description: String,
    properties: JSONObject,
    required: List<String> = emptyList(),
): JSONObject = JSONObject().apply {
    put("type", "function")
    put("function", JSONObject().apply {
        put("name", name)
        put("description", description)
        put("parameters", JSONObject().apply {
            put("type", "object")
            put("properties", properties)
            if (required.isNotEmpty()) put("required", JSONArray(required))
        })
    })
}

private fun stringProperty(description: String): JSONObject =
    JSONObject().put("type", "string").put("description", description)

private fun stringArrayProperty(description: String): JSONObject = JSONObject()
    .put("type", "array")
    .put("description", description)
    .put("items", JSONObject().put("type", "string"))
