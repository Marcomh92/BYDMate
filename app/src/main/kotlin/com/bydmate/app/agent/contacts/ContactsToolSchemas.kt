package com.bydmate.app.agent.contacts

import org.json.JSONArray
import org.json.JSONObject

/**
 * Schemas for the two contact tools.
 *
 * Terse on purpose: the whole tool block rides every request. `search_contacts` returns the
 * number only for a single match; several matches come back as a pick list the model must offer.
 * `navigate_to_contact` only resolves a stored postal address — the model then starts or routes
 * to it with `navigation_start`/`navigate_to`.
 */
internal fun searchContactsSchema(): JSONObject = toolSchema(
    name = ContactsToolContributor.TOOL_SEARCH,
    description = "Find phone-book contacts by name or partial number. Use before calling or " +
        "to resolve a contact; not for navigation (use navigate_to_contact). One exact match " +
        "returns one stored number; use call_contact phone_index for another stored number. " +
        "Several matches present a choice list; no match returns not_found. Never invent " +
        "contact fields.",
    required = listOf("query"),
    properties = JSONObject().apply {
        put("query", stringProperty("Name or part of the number"))
    },
)

internal fun navigateToContactSchema(): JSONObject = toolSchema(
    name = ContactsToolContributor.TOOL_NAVIGATE,
    description = "Look up a contact's saved address for navigation. Use only to navigate to a " +
        "contact; not for calling (use call_contact). One match returns `destination` (the " +
        "address); several matching contacts with addresses present a choice list (up to 4). " +
        "Unknown contact returns not_found, known contact without address no_address. Pass " +
        "the returned destination to navigation_start or navigate_to; never invent an address.",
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
