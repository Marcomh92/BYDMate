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
    description = "Read cruise/ADAS state and data freshness for ADAS/cruise questions. " +
        "cruise_mode is raw — never decode it; BSD and nav-pilot are unavailable — never " +
        "invent them.",
)

internal fun navigationContextSchema(): JSONObject = contextToolSchema(
    name = "get_navigation_context",
    description = "Use for live route guidance and freshness (next manoeuvre, remaining " +
        "distance, ETA, route_fresh/route_age_s/route_source). Not for the energy estimate, " +
        "speed limit or SOC (use get_route_info) or navigator/route identity (use " +
        "navigation_status).",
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
