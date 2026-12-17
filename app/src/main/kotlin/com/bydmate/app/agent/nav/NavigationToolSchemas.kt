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
    description = "Start app-controlled navigation to a destination (address, place name, or " +
        "lat,lon), optionally with up to 5 ordered stops. status=started confirms a launched " +
        "route; degraded means search-only/tap-to-start (no route) or dropped/manual stops " +
        "(route launched without every stop); unsupported/failed/ok=false mean no route — " +
        "never claim guidance without a launch. Replaces the active route, drops stops, and " +
        "records the tracked route when launched; report dropped stops/restart honestly.",
    required = listOf("destination"),
    properties = JSONObject().apply {
        put("destination", stringProperty("Address, place name or \"lat,lon\""))
        put("waypoints", stringArrayProperty("Intermediate stops in order, up to 5"))
    },
)

internal fun navigationAddStopSchema(): JSONObject = toolSchema(
    name = "navigation_add_stop",
    description = "Add a stop to the tracked app route using an address or place name (use the " +
        "picked on-route option label/address). Requires a fresh active app route (≤4 h) from " +
        "the same provider that supports stops. Google Maps reissues navigation and restarts " +
        "guidance (route_reissued_guidance_restarted), overwriting the tracked route; legacy " +
        "providers return unsupported/no_waypoints_support. Missing/stale route or provider " +
        "change returns an honest failure (no_active_route, provider_changed, etc.) — report " +
        "it, never claim a stop was added.",
    required = listOf("destination"),
    properties = JSONObject().apply {
        put("destination", stringProperty("Address or place name of the stop"))
    },
)

internal fun navigationClearSchema(): JSONObject = toolSchema(
    name = "navigation_clear",
    description = "Stop/clear active navigation and the tracked app route on success; returns " +
        "unsupported if the navigator cannot clear — say so.",
    properties = JSONObject(),
)

internal fun navigationStatusSchema(): JSONObject = toolSchema(
    name = "navigation_status",
    description = "Use only for controlled navigator and app-tracked route identity: provider, " +
        "can_start, can_add_stop, note, destination/stops/age_min (or active_route=false). " +
        "Not for live guidance (get_navigation_context) or energy/speed/SOC (get_route_info).",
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
