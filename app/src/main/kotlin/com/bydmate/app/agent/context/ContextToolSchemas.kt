package com.bydmate.app.agent.context

import org.json.JSONObject

/**
 * Schemas for the two read-only context tools.
 *
 * Descriptions stay terse: the schema array is part of the cached prompt prefix and is paid for on
 * every turn of every session.
 */
internal fun adasStateSchema(): JSONObject = contextToolSchema(
    name = "get_adas_state",
    description = "Круиз/ADAS и свежесть данных с машины. cruise_mode — сырое значение, не расшифровывай. " +
        "BSD и nav-pilot недоступны — не выдумывай.",
)

internal fun navigationContextSchema(): JSONObject = contextToolSchema(
    name = "get_navigation_context",
    description = "Маршрут, который запустило приложение, и текущая подсказка навигатора.",
)

private fun contextToolSchema(name: String, description: String): JSONObject = JSONObject().apply {
    put("type", "function")
    put("function", JSONObject().apply {
        put("name", name)
        put("description", description)
        put("parameters", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject())
        })
    })
}
