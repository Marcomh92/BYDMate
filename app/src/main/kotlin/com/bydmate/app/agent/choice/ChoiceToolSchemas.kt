package com.bydmate.app.agent.choice

import org.json.JSONArray
import org.json.JSONObject

/**
 * The `present_options` tool schema.
 *
 * The description is the contract with the model: call this instead of reading a list aloud, and
 * then ask which one. Kept short because the schema array is part of the cached prompt prefix.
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
            "Show the choice options as a list on the screen. Call it and immediately ask which option. " +
                "Returns the number of options, not text. The list stays valid for about 60 seconds.",
        )
        put("parameters", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("kind", JSONObject().apply {
                    put("type", "string")
                    put("description", "contact / destination / poi / charger / generic")
                })
                put("title", JSONObject().apply {
                    put("type", "string")
                    put("description", "Short list title")
                })
                put("options", JSONObject().apply {
                    put("type", "array")
                    put("description", "Up to 5 options")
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
