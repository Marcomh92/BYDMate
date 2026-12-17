package com.bydmate.app.agent.place

import org.json.JSONArray
import org.json.JSONObject

/**
 * `place_details` — the schema of the single-place details lookup.
 *
 * The description carries the usage guidance instead of the frozen system prompt (INV-303): the
 * model calls this when the driver asks about one named place, its hours, phone or how long it
 * takes to drive there (or prepares a call to it), and never for general web search, area/near-me
 * searches or places along the route.
 */
internal fun placeDetailsSchema(): JSONObject = JSONObject()
    .put("type", "function")
    .put(
        "function",
        JSONObject()
            .put("name", "place_details")
            .put(
                "description",
                "Look up one specific named place for address, today's opening hours, phone, " +
                    "driving time and a Place card. Use first for one named place; not for " +
                    "area/near-me (use brave_place_search when offered), on-route places (use " +
                    "find_on_route) or general web search. One match returns details and a " +
                    "Place card with route/Call actions when known (surface=queued means the " +
                    "card is not on screen — follow the hint). Several matches ask the driver " +
                    "to choose returned options (up to 5); no match/failure returns an honest " +
                    "error. Fall back to brave_place_search when offered and this is " +
                    "unavailable/no match or a requested call lacks a verified phone.",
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
                            ),
                    )
                    .put("required", JSONArray().put("query")),
            ),
    )
