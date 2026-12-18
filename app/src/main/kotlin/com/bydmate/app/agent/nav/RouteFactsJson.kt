package com.bydmate.app.agent.nav

import com.bydmate.app.navdata.NavRouteFacts
import org.json.JSONObject

/** Shared additive JSON emission for [NavRouteFacts] across the navigation/context tools. */
internal object RouteFactsJson {

    /** Writes only known facts (zero/blank values are omitted, never presented as unknown zeros). */
    fun put(json: JSONObject, facts: NavRouteFacts, nowMs: Long) {
        if (!facts.hasData) return
        if (facts.remainingTimeSec > 0) json.put("remaining_time_s", facts.remainingTimeSec)
        if (facts.remainingDistanceMeters > 0) {
            json.put("remaining_distance_m", facts.remainingDistanceMeters)
        }
        if (facts.arrivalTime.isNotBlank()) json.put("arrival_time", facts.arrivalTime)
        if (facts.source.isNotBlank()) json.put("route_facts_source", facts.source)
        json.put("route_facts_age_s", ageSeconds(facts, nowMs))
    }

    fun ageSeconds(facts: NavRouteFacts, nowMs: Long): Long =
        ((nowMs - facts.updatedAtMs).coerceAtLeast(0L)) / 1000L
}
