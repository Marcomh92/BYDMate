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
                "Finds the address, today's opening hours, phone and driving time from the car to a specific place. " +
                    "Call when the driver asks about a specific place, its hours, phone, how to get there or to call it. " +
                    "One match shows a Place card with route and Call actions when known; several matches ask to pick one. " +
                    "Do not use for general web search, area/near-me searches or places along the route.",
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
                                    .put("description", "Place name and/or address, e.g. \"Apteka 36.6\""),
                            )
                            .put(
                                "city",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "City, if not named in query; optional"),
                            ),
                    )
                    .put("required", JSONArray().put("query")),
            ),
    )
