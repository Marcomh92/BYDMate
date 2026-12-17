package com.bydmate.app.agent.place

import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceIndexParser
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoiceSelection
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.choice.ParsedChoice
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** One place candidate as the backend returned it, with the label the overlay spoke or showed. */
internal data class PlaceCandidate(
    val place: PlaceDetails,
    val source: String,
    val label: String,
)

/**
 * A candidate resolved from cache, plus the turn in which its place result was presented
 * ([presentedTurnId], whether or not the card reached the screen) and which overlay option it was
 * ([index], 1-based).
 */
internal data class ResolvedPlace(
    val candidate: PlaceCandidate,
    val city: String?,
    val presentedTurnId: Long?,
    val index: Int?,
)

/**
 * Fail-closed city compatibility between a known/presented city and a requested city.
 * A missing requested city accepts any known city; a requested city never matches an unknown city.
 */
internal fun cityMatches(presentedCity: String?, requestedCity: String?): Boolean {
    if (requestedCity == null) return true
    if (presentedCity == null) return false
    return presentedCity.equals(requestedCity, ignoreCase = true)
}

/**
 * Bounded in-memory snapshots for place selection: the multi-match candidate list a choice
 * overlay or `brave_place_search` returned, and the last selected/presented place.
 *
 * Selection from the overlay, a spoken label, or a spoken ordinal resolves from these complete
 * [PlaceDetails] objects — including the backend phone and coordinates — so showing the chosen
 * Place card needs no second resolver/API call. A snapshot expires with the 60 s choice TTL
 * ([ChoiceSessionManager.TTL_MS]), is replaced by a newer candidate list, and is cleared on
 * consumption, selection, cancellation, or expiry. At most one candidate list ([MAX_CANDIDATES]
 * entries: the provider ceiling) and one selected/presented place are held.
 */
@Suppress("TooManyFunctions") // snapshot and last-resolved store with test seams
@Singleton
class PlaceCandidateStore @Inject constructor(
    private val clock: ChoiceClock,
) {
    /** Manual-test constructor: one self-consistent wall-clock domain; Hilt injects the monotonic [ChoiceClock]. */
    internal constructor() : this(ChoiceClock { System.currentTimeMillis() })

    /** Test seam — the same monotonic millis domain the choice and surface TTLs use. */
    internal var nowMs: () -> Long = { clock.nowMs() }

    private class Snapshot(
        val choiceId: String?,
        val city: String?,
        val atMs: Long,
        val candidates: List<PlaceCandidate>,
    )

    private class Record(
        val candidate: PlaceCandidate,
        val city: String?,
        val atMs: Long,
        val presentedTurnId: Long?,
        val index: Int?,
    )

    private var snapshot: Snapshot? = null
    private var lastResolved: Record? = null

    /**
     * Stores the complete candidate list behind an overlay choice [choiceId], replacing any
     * previous candidate list. Matches `place_details` multi-match and `call_place` multi-match.
     */
    @Synchronized
    internal fun putChoiceCandidates(
        choiceId: String,
        city: String?,
        candidates: List<PlaceCandidate>,
    ) {
        snapshot = Snapshot(choiceId, trimCity(city), nowMs(), bounded(candidates))
        lastResolved = null
    }

    /**
     * Stores the complete candidate list a search tool returned (e.g. `brave_place_search`),
     * replacing any previous search candidate list. An empty result is ignored and a live choice
     * snapshot is never replaced, so an unrelated empty search cannot erase the list behind an
     * open overlay or the last selected/presented place. [city] narrows reuse exactly like the
     * overlay path.
     */
    @Synchronized
    internal fun putSearchCandidates(
        city: String?,
        candidates: List<PlaceCandidate>,
    ) {
        val limited = bounded(candidates)
        if (limited.isEmpty()) return
        val now = nowMs()
        prune(now)
        if (snapshot?.choiceId != null) return
        snapshot = Snapshot(null, trimCity(city), now, limited)
        lastResolved = null
    }

    /** A new choice session replaces the previous one, so its candidate snapshot is stale. */
    @Synchronized
    internal fun onChoicePresented() {
        snapshot = null
    }

    /** A choice session for [choiceId] was resolved, cancelled, replaced, or expired. */
    @Synchronized
    internal fun onChoiceClosed(choiceId: String) {
        if (snapshot?.choiceId == choiceId) snapshot = null
    }

    /**
     * Moves the option picked in [selection] from the snapshot into the last-resolved record.
     * The record keeps the full backend place (phone included) for the follow-up tool turn.
     */
    @Synchronized
    internal fun onSelection(selection: ChoiceSelection) {
        val active = snapshot ?: return
        if (active.choiceId != selection.choiceId) return
        val byIndex = active.candidates.getOrNull(selection.index - 1)
        val candidate = byIndex ?: active.candidates.firstOrNull {
            normalize(it.label) == normalize(selection.label)
        } ?: return
        lastResolved = Record(
            candidate,
            active.city,
            nowMs(),
            presentedTurnId = null,
            index = active.candidates.indexOf(candidate) + 1,
        )
        snapshot = null
    }

    /**
     * Returns the cached candidate matching [query] (label, place name, label prefix, or a spoken
     * ordinal against the candidate list) and [city], without touching any backend.
     *
     * A match in the active snapshot consumes it and becomes the last-resolved record. A match on
     * the last selected/presented place returns it with its earlier card turn. An unmatched query
     * drops the active snapshot so stale options cannot leak into a different lookup; the last
     * presented place stays until replaced or expired.
     */
    @Synchronized
    internal fun resolve(query: String, city: String?): ResolvedPlace? {
        val now = nowMs()
        prune(now)
        val normalized = normalize(query)
        if (normalized.isEmpty()) return null
        val requestedCity = trimCity(city)
        lastResolved?.let { record ->
            if (cityMatches(record.city, requestedCity) && recordMatches(record, query, normalized)) {
                return ResolvedPlace(record.candidate, record.city, record.presentedTurnId, record.index)
            }
        }
        val active = snapshot ?: return null
        if (!cityMatches(active.city, requestedCity)) {
            snapshot = null
            return null
        }
        val candidate = matchCandidate(active.candidates, query, normalized) ?: run {
            snapshot = null
            return null
        }
        val index = active.candidates.indexOf(candidate) + 1
        lastResolved = Record(candidate, active.city, now, presentedTurnId = null, index = index)
        snapshot = null
        return ResolvedPlace(candidate, active.city, presentedTurnId = null, index = index)
    }

    /**
     * Records that the place result for [candidate] was presented in [turnId], whether or not the
     * Place card actually reached the screen (gate or presenter suppression still counts as the
     * earlier presentation that lets a later-turn `call_place` dial without extra confirmation).
     */
    @Synchronized
    internal fun rememberPresented(
        candidate: PlaceCandidate,
        city: String?,
        turnId: Long,
    ) {
        val existingIndex = lastResolved
            ?.takeIf { it.candidate.place == candidate.place }
            ?.index
        lastResolved = Record(candidate, trimCity(city), nowMs(), turnId, existingIndex)
    }

    /** Drops the last-resolved place, e.g. once a call was placed from it. */
    @Synchronized
    internal fun clearPresented() {
        lastResolved = null
    }

    /** Drops only the multi-candidate snapshot (live-choice supersession check). */
    @Synchronized
    internal fun clearActiveSnapshot() {
        snapshot = null
    }

    /** The choice session id the active snapshot belongs to, or null for search-result snapshots. */
    @Synchronized
    internal fun activeChoiceId(): String? = snapshot?.choiceId

    /** Clears all cached place state; test seam and cancellation hook. */
    @Synchronized
    internal fun clear() {
        snapshot = null
        lastResolved = null
    }

    private fun prune(nowMs: Long) {
        snapshot?.let { active -> if (nowMs - active.atMs >= ChoiceSessionManager.TTL_MS) snapshot = null }
        lastResolved?.let { record -> if (nowMs - record.atMs >= ChoiceSessionManager.TTL_MS) lastResolved = null }
    }

    private fun bounded(candidates: List<PlaceCandidate>): List<PlaceCandidate> =
        candidates.take(MAX_CANDIDATES)

    private fun recordMatches(record: Record, rawQuery: String, normalized: String): Boolean {
        val candidate = record.candidate
        if (normalize(candidate.label) == normalized || normalize(candidate.place.name) == normalized) {
            return true
        }
        if (normalize(candidate.label).startsWith(normalized)) return true
        val index = record.index ?: return false
        return ordinalIndex(rawQuery, index) == index
    }

    private fun matchCandidate(
        candidates: List<PlaceCandidate>,
        rawQuery: String,
        normalized: String,
    ): PlaceCandidate? {
        val exact = candidates.filter {
            normalize(it.label) == normalized || normalize(it.place.name) == normalized
        }
        if (exact.size == 1) return exact.single()
        if (exact.size > 1) return null
        val prefix = candidates.filter { normalize(it.label).startsWith(normalized) }
        prefix.singleOrNull()?.let { return it }
        if (candidates.size <= 1) return null
        val options = candidates.mapIndexed { index, candidate ->
            ChoiceOption("o${index + 1}", candidate.label)
        }
        val parsed = ChoiceIndexParser.parse(rawQuery, options)
        return (parsed as? ParsedChoice.Ordinal)?.let { candidates.getOrNull(it.index - 1) }
    }

    private fun ordinalIndex(rawQuery: String, maxIndex: Int): Int? {
        if (maxIndex < 1) return null
        val options = List(maxIndex) { index -> ChoiceOption("o${index + 1}", " ") }
        val parsed = ChoiceIndexParser.parse(rawQuery, options)
        return (parsed as? ParsedChoice.Ordinal)?.index
    }

    private fun trimCity(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

    private fun normalize(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace('ё', 'е').replace(WHITESPACE, " ")

    private companion object {
        /** Provider ceiling (Brave place count max); bounds the single in-memory snapshot. */
        const val MAX_CANDIDATES = 50
        val WHITESPACE = Regex("\\s+")
    }
}
