package com.bydmate.app.agent.call

import org.json.JSONArray
import org.json.JSONObject

/**
 * Schema for `place_call`.
 *
 * Kept terse (the tool block rides every request) and explicit about the contract: the number must
 * come from the phone book — a model-invented number is refused — and ambiguity is resolved with
 * `search_contacts` first, never by guessing here.
 */
internal fun placeCallSchema(): JSONObject = JSONObject()
    .put("type", "function")
    .put(
        "function",
        JSONObject()
            .put("name", CallToolContributor.TOOL_PLACE_CALL)
            .put(
                "description",
                "Call a contact from the phone. Number only from search_contacts, otherwise refuse.",
            )
            .put(
                "parameters",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "contact",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Contact name"),
                            )
                            .put(
                                "number",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Which number, if there are several"),
                            ),
                    )
                    .put("required", JSONArray().put("contact")),
            ),
    )
