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
    description = "Cruise/ADAS and data freshness from the car. cruise_mode is a raw value, do not decode it. " +
        "BSD and nav-pilot are unavailable — do not invent them.",
)

internal fun navigationContextSchema(): JSONObject = contextToolSchema(
    name = "get_navigation_context",
    description = "The route launched by the app and the current navigator guidance " +
        "(next manoeuvre, remaining distance, ETA).",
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
