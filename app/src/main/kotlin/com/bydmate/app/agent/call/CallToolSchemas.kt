package com.bydmate.app.agent.call

import org.json.JSONArray
import org.json.JSONObject

/**
 * Schemas for the call tools: `call_contact` (phone-book contact) and `call_place` (a place
 * resolved from cache or a place lookup).
 *
 * Kept terse (the tool block rides every request) and explicit about the contracts: `call_contact`
 * never dials in the same turn — it shows the Contact card with every stored number and asks
 * confirmation, and its 1-based `phone_index` refers to the complete stored number list; numbers
 * come only from the phone book. `call_place` has no phone argument at all — the backend-verified
 * phone comes from the cached or looked-up place, and the call is confirmed through the Place
 * card's Call action or a later turn.
 */
internal fun callContactSchema(): JSONObject = JSONObject()
    .put("type", "function")
    .put(
        "function",
        JSONObject()
            .put("name", CallToolContributor.TOOL_CALL_CONTACT)
            .put(
                "description",
                "Call a contact from the phone book. The first request shows the Contact card " +
                    "with every stored number and asks confirmation; it never dials in the same " +
                    "turn. Confirm by tapping a number's Call button on the card or calling " +
                    "this tool again in a later turn with the same contact, optionally with " +
                    "phone_index (1-based among the contact's stored numbers) or a verified " +
                    "number. Numbers come only from the phone book; never invent one.",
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
                                    .put("description", "Contact name or a picked contact label"),
                            )
                            .put(
                                "phone_index",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 1)
                                    .put(
                                        "description",
                                        "1-based number index when the contact has several numbers (2 = second, 3 = third)",
                                    ),
                            )
                            .put(
                                "number",
                                JSONObject()
                                    .put("type", "string")
                                    .put(
                                        "description",
                                        "Exact number from a contact lookup; must belong to the contact",
                                    ),
                            ),
                    )
                    .put("required", JSONArray().put("contact")),
            ),
    )

internal fun callPlaceSchema(): JSONObject = JSONObject()
    .put("type", "function")
    .put(
        "function",
        JSONObject()
            .put("name", CallToolContributor.TOOL_CALL_PLACE)
            .put(
                "description",
                "Call a place by name or by the label from a prior place result. Uses the " +
                    "backend-verified phone number from the cached or presented place, or from " +
                    "an active place lookup; never accepts a phone number argument. The first " +
                    "request shows the Place card with a Call button and asks confirmation; a " +
                    "later-turn confirmation or the card Call tap places the call.",
            )
            .put(
                "parameters",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "query",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Place name or option label from a prior result"),
                            )
                            .put(
                                "city",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "City, when it is not named in the query; optional"),
                            ),
                    )
                    .put("required", JSONArray().put("query")),
            ),
    )
