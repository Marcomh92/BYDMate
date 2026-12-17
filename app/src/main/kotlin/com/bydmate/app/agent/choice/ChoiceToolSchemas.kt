package com.bydmate.app.agent.choice

import org.json.JSONArray
import org.json.JSONObject

/**
 * The `present_options` tool schema.
 *
 * The description is the contract with the model: call this only for options the assistant
 * assembled itself, then ask which one. Kept short because the schema array is part of the cached
 * prompt prefix.
 *
 * The advertised shape matches what [ChoiceToolContributor] actually accepts: `options` is the only
 * required field (a blank `kind` becomes `generic`, a blank `id` is synthesised), and the five-option
 * cap is stated here so a longer list is never sent — the executor rejects it outright.
 */
internal fun presentOptionsSchema(): JSONObject = JSONObject().apply {
    put("type", "function")
    put("function", JSONObject().apply {
        put("name", "present_options")
        put(
            "description",
            "Present options you assembled yourself on screen and ask which one. Use only " +
                "when no earlier tool already presented a choice list or card — follow its " +
                "hint instead; calling this again replaces the current list. Returns status " +
                "awaiting_selection (on screen) or spoken_only with returned option labels; " +
                "it does not return a text answer. The list lasts about 60 seconds; expired " +
                "means offer it again. Never invent options; id is opaque for " +
                "selection/feedback. Validation failures return only error and hint.",
        )
        put("parameters", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("kind", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray(listOf("contact", "destination", "poi", "charger", "generic")))
                    put("description", "List kind; blank becomes generic")
                })
                put("title", JSONObject().apply {
                    put("type", "string")
                    put("description", "Short list title")
                })
                put("options", JSONObject().apply {
                    put("type", "array")
                    put("description", "Up to 5 option objects with label (required) and optional id/detail; label/detail are shown or spoken, id is opaque")
                    put("maxItems", 5)
                    put("items", JSONObject().apply {
                        put("type", "object")
                        put("properties", JSONObject().apply {
                            put("id", JSONObject().put("type", "string"))
                            put("label", JSONObject().put("type", "string"))
                            put("detail", JSONObject().put("type", "string"))
                        })
                    })
                })
            })
            put("required", JSONArray(listOf("options")))
        })
    })
}
