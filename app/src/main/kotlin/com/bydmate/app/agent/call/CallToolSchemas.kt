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
                "Позвонить контакту из телефона. Номер только из search_contacts, иначе отказ.",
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
                                    .put("description", "Имя контакта"),
                            )
                            .put(
                                "number",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Какой номер, если их несколько"),
                            ),
                    )
                    .put("required", JSONArray().put("contact")),
            ),
    )
