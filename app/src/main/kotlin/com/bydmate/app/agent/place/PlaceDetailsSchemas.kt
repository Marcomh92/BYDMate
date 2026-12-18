package com.bydmate.app.agent.place

import org.json.JSONArray
import org.json.JSONObject

/**
 * `place_details` — the schema of the single place lookup and card tool.
 *
 * The description carries the usage guidance instead of the frozen system prompt (INV-303): the
 * model calls this for one named place or for nearby/area place searches; the backend is the one
 * chosen in Settings. A multi-match returns its options to the model first; `selection` resolves
 * one from the cached list and `show_choices` asks for the on-screen list only when truly
 * ambiguous.
 */
internal fun placeDetailsSchema(): JSONObject = JSONObject()
    .put("type", "function")
    .put(
        "function",
        JSONObject()
            .put("name", "place_details")
            .put(
                "description",
                "Look up one specific named place or find places nearby/in an area: address, " +
                    "today's opening hours, phone, driving time and a Place card with route/Call " +
                    "actions when known. Backend is selected in Settings. Not for on-route " +
                    "places (find_on_route), chargers (find_chargers) or general web search. " +
                    "One match returns found and a Place card (surface=deferred or queued means the card is " +
                    "not on screen yet — follow the hint). Several matches return " +
                    "status=multiple_matches with options and no card: if the context identifies " +
                    "one, call again with selection set to its number or label to open it " +
                    "directly; only if still ambiguous call with show_choices=true to show the " +
                    "choice list or ask the driver. Never re-ask or repeat the lookup after the " +
                    "driver picks. No match/failure returns an honest error.",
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
                                    .put("description", "Place name/address, e.g. \"Apteka 36.6\"; do not add details the driver did not give"),
                            )
                            .put(
                                "city",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "City if not named in query; optional"),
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
