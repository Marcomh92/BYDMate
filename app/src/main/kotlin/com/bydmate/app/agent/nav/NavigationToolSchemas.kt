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
    description = "Start navigation to a place, optionally with stops. ok=false — do not say it started.",
    required = listOf("destination"),
    properties = JSONObject().apply {
        put("destination", stringProperty("Address, place name or \"latitude,longitude\""))
        put("waypoints", stringArrayProperty("Intermediate stops in order, up to 5"))
    },
)

internal fun navigationAddStopSchema(): JSONObject = toolSchema(
    name = "navigation_add_stop",
    description = "Add a stop to the current route. Google Maps restarts navigation from the beginning.",
    required = listOf("destination"),
    properties = JSONObject().apply {
        put("destination", stringProperty("Address or place name of the stop"))
    },
)

internal fun navigationClearSchema(): JSONObject = toolSchema(
    name = "navigation_clear",
    description = "Stop navigation. If the navigator cannot — returns unsupported, do not invent success.",
    properties = JSONObject(),
)

internal fun navigationStatusSchema(): JSONObject = toolSchema(
    name = "navigation_status",
    description = "Which navigator is being controlled and which route the app launched " +
        "(status only; live guidance is get_navigation_context).",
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
