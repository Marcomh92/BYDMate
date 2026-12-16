package com.bydmate.app.agent.place

import org.json.JSONArray
import org.json.JSONObject

/**
 * `place_details` — the schema of the single-place details lookup.
 *
 * The description carries the usage guidance instead of the frozen system prompt (INV-303): the
 * model calls this when the driver asks about one named place, its hours or how long it takes to
 * drive there, and never for general web search.
 */
internal fun placeDetailsSchema(): JSONObject = JSONObject()
    .put("type", "function")
    .put(
        "function",
        JSONObject()
            .put("name", "place_details")
            .put(
                "description",
                "Узнаёт адрес, часы работы на сегодня и время в пути от машины до конкретного места. " +
                    "Вызывай, когда водитель спрашивает про конкретное место, его часы или как до него доехать. " +
                    "Не используй для общего поиска в интернете.",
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
                                    .put("description", "Название и/или адрес места, например «Аптека 36.6»"),
                            )
                            .put(
                                "city",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Город, если он не назван в query; необязательно"),
                            ),
                    )
                    .put("required", JSONArray().put("query")),
            ),
    )
