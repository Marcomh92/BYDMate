package com.bydmate.app.assistant.fakes

import com.bydmate.app.assistant.ports.ChargerPort
import com.bydmate.app.assistant.ports.ChargerQuery
import com.bydmate.app.assistant.ports.ChargerRecord
import com.bydmate.app.assistant.ports.ChargerSearchOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsRequest
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.PortFailure
import kotlinx.coroutines.delay

/** True when every whitespace-separated token of [query] occurs in this text (case-insensitive). */
internal fun matchesAllTokens(text: String, query: String): Boolean {
    val haystack = text.lowercase(java.util.Locale.ROOT)
    return query.lowercase(java.util.Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }.all { it in haystack }
}

/**
 * Deterministic [PlaceSearchPort] over [Section5Fixtures.places].
 *
 * Search matches when every query token occurs in the name plus address, `openNow` keeps
 * only open places, and the result keeps backend order with closed places last. Setting
 * [failure] (or [detailsFailure]) makes every search (details call) fail with that reason;
 * the delay knobs drive the 2 s detail-upgrade timeout tests under virtual time.
 */
class FakePlaceSearchPort(
    var records: List<PlaceRecord> = Section5Fixtures.places,
) : PlaceSearchPort {

    var failure: PortFailure? = null
    var detailsFailure: PortFailure? = null
    var searchDelayMs: Long = 0L
    var detailsDelayMs: Long = 0L

    /** Model-facing fallback hint carried on matches, mirroring the port default (null). */
    var hint: String? = null

    val searchRequests: MutableList<PlaceSearchRequest> = mutableListOf()
    val detailsRequests: MutableList<PlaceDetailsRequest> = mutableListOf()

    override suspend fun search(request: PlaceSearchRequest): PlaceSearchOutcome {
        searchRequests += request
        if (searchDelayMs > 0) delay(searchDelayMs)
        failure?.let { return PlaceSearchOutcome.Failure(it) }
        val area = request.area?.trim()?.takeIf { it.isNotEmpty() }
        val filtered = records.filter { record ->
            val text = "${record.name} ${record.address.orEmpty()}"
            matchesAllTokens(text, request.query) &&
                (area == null || record.address.orEmpty().contains(area, ignoreCase = true)) &&
                (!request.openNow || record.openNow == true)
        }
        val ordered = filtered.filter { it.openNow != false } + filtered.filter { it.openNow == false }
        return PlaceSearchOutcome.Matches(
            places = ordered.take(request.limit.coerceAtLeast(0)),
            totalFound = ordered.size,
            backend = BACKEND,
            hint = hint,
        )
    }

    override suspend fun details(request: PlaceDetailsRequest): PlaceDetailsOutcome {
        detailsRequests += request
        if (detailsDelayMs > 0) delay(detailsDelayMs)
        detailsFailure?.let { return PlaceDetailsOutcome.Failure(it) }
        val record = records.firstOrNull { it.providerId == request.providerId }
            ?: return PlaceDetailsOutcome.Failure(PortFailure.NOT_FOUND)
        return PlaceDetailsOutcome.Found(record, BACKEND)
    }

    companion object {
        const val BACKEND: String = "fake-places"
    }
}

/**
 * Deterministic [ChargerPort] over [Section5Fixtures.chargers], filtered by operator name,
 * minimum power and area, in backend order.
 */
class FakeChargerPort(
    var stations: List<ChargerRecord> = Section5Fixtures.chargers,
) : ChargerPort {

    var failure: PortFailure? = null
    var delayMs: Long = 0L

    /** Model-facing fallback hint carried on matches, mirroring the port default (null). */
    var hint: String? = null

    val queries: MutableList<ChargerQuery> = mutableListOf()

    override suspend fun search(query: ChargerQuery): ChargerSearchOutcome {
        queries += query
        if (delayMs > 0) delay(delayMs)
        failure?.let { return ChargerSearchOutcome.Failure(it) }
        val area = query.area?.trim()?.takeIf { it.isNotEmpty() }
        val filtered = stations.filter { station ->
            (query.network.isNullOrBlank() ||
                station.operator.orEmpty().contains(query.network.trim(), ignoreCase = true) ||
                station.name.contains(query.network.trim(), ignoreCase = true)) &&
                (query.minKw == null || (station.powerKw ?: 0.0) >= query.minKw) &&
                (area == null || station.address.orEmpty().contains(area, ignoreCase = true))
        }
        return ChargerSearchOutcome.Matches(
            stations = filtered.take(query.limit.coerceAtLeast(0)),
            totalFound = filtered.size,
            backend = BACKEND,
            hint = hint,
        )
    }

    companion object {
        const val BACKEND: String = "fake-chargers"
    }
}
