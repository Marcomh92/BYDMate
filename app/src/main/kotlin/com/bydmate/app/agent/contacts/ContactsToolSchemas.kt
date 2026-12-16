package com.bydmate.app.agent.contacts

import org.json.JSONArray
import org.json.JSONObject

/**
 * Schemas for the two contact tools.
 *
 * Terse on purpose: the whole tool block rides every request, and the pair must stay within the
 * 1,200-character budget. `search_contacts` returns the number only for a single match; several
 * matches come back as a pick list the model must offer. `navigate_to_contact` only resolves a
 * stored postal address — the model then calls `navigation_start` itself.
 */
internal fun searchContactsSchema(): JSONObject = toolSchema(
    name = ContactsToolContributor.TOOL_SEARCH,
    description = "Find a contact by name. One — returns the number, several — a list to choose from.",
    required = listOf("query"),
    properties = JSONObject().apply {
        put("query", stringProperty("Name or part of the number"))
    },
)

internal fun navigateToContactSchema(): JSONObject = toolSchema(
    name = ContactsToolContributor.TOOL_NAVIGATE,
    description = "Contact's address from the phone book. Then call navigation_start yourself.",
    required = listOf("query"),
    properties = JSONObject().apply {
        put("query", stringProperty("Contact name"))
    },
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
