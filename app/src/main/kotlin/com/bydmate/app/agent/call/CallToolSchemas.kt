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
private const val CALL_CONTACT_DESCRIPTION =
    "Call a phone-book contact (two-step). Use for 'call <contact>' or a picked contact " +
        "option; not for a place — use call_place. Resolve from the phone book only. Several " +
        "matches return a choice list (awaiting_selection, or spoken_only with options and " +
        "surface=unavailable). Otherwise the first request never dials: confirmation_requested " +
        "with a Contact card (surface shown/deferred/queued/failed) or surface=unavailable — ask aloud. " +
        "Confirm by a card Call tap or a later call with the same contact, optionally " +
        "phone_index or a verified number from a prior lookup (if both are given they must name " +
        "the same row, else invalid_phone_index). Several numbers with no phone_index: ask by " +
        "position (first, second, …). deferred/queued/failed means no card on screen yet — follow the hint; " +
        "no_number means no callable stored number — never invent one."

internal fun callContactSchema(): JSONObject = JSONObject()
    .put("type", "function")
    .put(
        "function",
        JSONObject()
            .put("name", CallToolContributor.TOOL_CALL_CONTACT)
            .put("description", CALL_CONTACT_DESCRIPTION)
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
                                    .put("description", "Contact name or picked label"),
                            )
                            .put(
                                "phone_index",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 1)
                                    .put(
                                        "description",
                                        "1-based position in the contact's complete stored number list (2 = second); use to choose or confirm among several stored numbers",
                                    ),
                            )
                            .put(
                                "number",
                                JSONObject()
                                    .put("type", "string")
                                    .put(
                                        "description",
                                        "Verified number from a prior lookup; selects/confirms the matching stored row and must be one of that contact's stored numbers (never invented). If both phone_index and number are given they must name the same row (otherwise invalid_phone_index)",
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
                "Call a place or business (two-step). Use for a place by name or a picked place " +
                    "option; not for a person — use call_contact. Resolve place and phone from " +
                    "the cached/presented place or active lookup; never supply or invent a " +
                    "number. Several matches return status=multiple_matches with options and no " +
                    "card: choose with selection when the context identifies one, otherwise " +
                    "call with show_choices=true to show the choice list (awaiting_selection, or " +
                    "spoken_only with options and surface=unavailable) or ask; never re-ask " +
                    "after a pick. Otherwise the first request returns confirmation_requested " +
                    "with a Place card (surface shown/deferred/queued/failed) or surface=unavailable — " +
                    "ask aloud. deferred/queued/failed means no card on screen yet — follow the hint; expired " +
                    "means ask to repeat; no_phone means no verified dialable phone. Confirm via " +
                    "the card's Call tap or a later repeat with the same query or card option, " +
                    "which places the call.",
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
                                    .put("description", "Place name or prior option label; do not add details the driver did not give"),
                            )
                            .put(
                                "city",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "City if not in query; optional"),
                            )
                            .put(
                                "selection",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Option number, label or address/branch text from a prior multiple_matches result or the driver's pick; resolves from cache without a second lookup"),
                            )
                            .put(
                                "show_choices",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "True only when several matches remain truly ambiguous and the on-screen choice list should ask the driver; omit when selection can resolve the place"),
                            ),
                    )
                    .put("required", JSONArray().put("query")),
            ),
    )
