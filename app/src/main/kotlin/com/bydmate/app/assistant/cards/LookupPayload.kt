package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.EntityRef
import org.json.JSONObject

/**
 * Reads the entity refs a lookup tool result carries: the `found` payload's single entity and
 * the `matches` of a `multiple` payload. Shared by the default-card policy and the reply
 * presentation lookups so both read a result the same way.
 */
internal object LookupPayload {
    private val FOUND_PAYLOAD_KEYS = listOf("place", "contact", "weather", "address")

    /** The result envelope [json] as an object, or null when it is blank or not valid JSON. */
    fun parse(json: String): JSONObject? {
        if (json.isBlank()) return null
        return runCatching { JSONObject(json) }.getOrNull()
    }

    /** The ref of a `found` payload: the nested entity object's ref, else a top-level `ref`. */
    fun foundRef(payload: JSONObject): EntityRef? {
        val nested = FOUND_PAYLOAD_KEYS.mapNotNull { key -> payload.optJSONObject(key)?.optString("ref") }
        val candidates = nested + payload.optString("ref")
        return candidates.firstNotNullOfOrNull { raw -> EntityRef.parseOrNull(raw) }
    }

    /** The refs of a `multiple` payload's `matches`, in result order; unparseable entries are skipped. */
    fun multipleRefs(payload: JSONObject): List<EntityRef> {
        val matches = payload.optJSONArray("matches") ?: return emptyList()
        return (0 until matches.length()).mapNotNull { index ->
            EntityRef.parseOrNull(matches.optJSONObject(index)?.optString("ref"))
        }
    }
}
