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

/** Outcome of resolving a place tool call against the cached selection state. */
internal sealed interface PlaceResolution {
    /** A cached/selected candidate matched; no backend lookup is needed. */
    data class Resolved(val place: ResolvedPlace) : PlaceResolution

    /** The supplied selection did not identify one returned option; keep the snapshot alive. */
    data class Unmatched(val options: List<String>) : PlaceResolution

    /** No cached candidate matched; the caller may perform a fresh backend lookup. */
    data object None : PlaceResolution
}

/**
 * City compatibility for reusing a cached answer. A cached snapshot whose city was never known
 * accepts an answer that names a city, because the candidate itself was returned for the current
 * lookup and the model only repeats the city for context.
 */
internal fun cityMatchesForAnswer(presentedCity: String?, requestedCity: String?): Boolean {
    if (requestedCity == null) return true
    if (presentedCity == null) return true
    return presentedCity.equals(requestedCity, ignoreCase = true)
}

/**
 * Bounded in-memory snapshots for place selection: the multi-match candidate list a model-first
 * result or choice overlay returned, and the last selected/presented place.
 *
 * Selection from the overlay, a spoken label, a model `selection` argument, or a spoken ordinal
 * resolves from these complete [PlaceDetails] objects — including the backend phone and
 * coordinates — so showing the chosen Place card needs no second resolver/API call. A snapshot
 * expires with the 60 s choice TTL ([ChoiceSessionManager.TTL_MS]), is replaced by a newer
 * candidate list, and is cleared on consumption, selection, cancellation, or expiry. At most one
 * candidate list ([MAX_CANDIDATES] entries: the provider ceiling) and one selected/presented place
 * are held.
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
        val query: String?,
        val city: String?,
        val atMs: Long,
        val candidates: List<PlaceCandidate>,
    )

    private data class Record(
        val candidate: PlaceCandidate,
        val city: String?,
        val atMs: Long,
        val presentedTurnId: Long?,
        val index: Int?,
        val sourceQuery: String?,
        val fromSelection: Boolean,
    )

    private var snapshot: Snapshot? = null
    private var lastResolved: Record? = null

    /**
     * Stores a model-first candidate list from `multiple_matches` without a choice session, keyed
     * by [query] so a repeated call or `selection` resolves from it. An empty result is ignored.
     * A new list replaces any earlier snapshot: callers cancel a live place overlay first so the
     * overlay cannot point at candidates the list just superseded.
     */
    @Synchronized
    internal fun putCandidates(
        query: String,
        city: String?,
        candidates: List<PlaceCandidate>,
    ) {
        val limited = bounded(candidates)
        if (limited.isEmpty()) return
        snapshot = Snapshot(
            choiceId = null,
            query = query.trim().takeIf { it.isNotEmpty() },
            city = trimCity(city),
            atMs = nowMs(),
            candidates = limited,
        )
        lastResolved = null
    }

    /**
     * Stores the complete candidate list behind an overlay choice [choiceId], replacing any
     * previous candidate list. Matches `place_details` multi-match and `call_place` multi-match.
     */
    @Synchronized
    internal fun putChoiceCandidates(
        choiceId: String,
        city: String?,
        candidates: List<PlaceCandidate>,
        query: String? = null,
    ) {
        snapshot = Snapshot(
            choiceId = choiceId,
            query = query?.trim()?.takeIf { it.isNotEmpty() },
            city = trimCity(city),
            atMs = nowMs(),
            candidates = bounded(candidates),
        )
        lastResolved = null
    }

    /** Compatibility wrapper for a candidate list stored without a query key (existing tests). */
    @Synchronized
    internal fun putSearchCandidates(
        city: String?,
        candidates: List<PlaceCandidate>,
    ) {
        putCandidates("", city, candidates)
    }

    /**
     * A new choice session replaces the previous place choice, so its candidate snapshot is stale.
     * Non-place choices leave the place snapshot intact so presenting another list cannot erase a
     * live place selection.
     */
    @Synchronized
    internal fun onChoicePresented(kind: String) {
        if (kind == "place") snapshot = null
    }

    /** A choice session for [choiceId] was resolved, cancelled, replaced, or expired. */
    @Synchronized
    internal fun onChoiceClosed(choiceId: String) {
        if (snapshot?.choiceId == choiceId) snapshot = null
    }

    /**
     * Moves the option picked in [selection] from the snapshot into the last-resolved record.
     * The record keeps the full backend place (phone included) and is consumed deterministically
     * by the next place tool call, even if that call repeats or paraphrases the query.
     */
    @Synchronized
    internal fun onSelection(selection: ChoiceSelection) {
        val active = snapshot ?: return
        if (active.choiceId == null || active.choiceId != selection.choiceId) return
        val byIndex = active.candidates.getOrNull(selection.index - 1)
        val candidate = byIndex ?: active.candidates.firstOrNull {
            normalize(it.label) == normalize(selection.label)
        } ?: active.candidates.firstOrNull {
            normalize(it.place.name) == normalize(selection.label)
        } ?: return
        lastResolved = Record(
            candidate = candidate,
            city = active.city,
            atMs = nowMs(),
            presentedTurnId = null,
            index = active.candidates.indexOf(candidate) + 1,
            sourceQuery = active.query,
            fromSelection = true,
        )
        snapshot = null
    }

    /**
     * Resolves a place tool answer against the cached selection state without touching the backend.
     *
     * Order: (1) a pick from the overlay is consumed once regardless of the repeated query/city;
     * (2) an explicit model [selection] resolves from the active snapshot (or last resolved place)
     * and returns [PlaceResolution.Unmatched] without dropping the snapshot when it matches
     * nothing; (3) the active snapshot is matched by query/address/ordinal; (4) the last presented
     * place is reused for a matching query. An unmatched query keeps the active snapshot so the
     * caller can re-offer the same candidates instead of re-running the lookup.
     */
    @Synchronized
    internal fun resolveAnswer(
        query: String,
        city: String?,
        selection: String?,
    ): PlaceResolution {
        val now = nowMs()
        prune(now)
        consumeOverlayPick()?.let { return it }
        val requestedCity = trimCity(city)
        val normalizedQuery = normalize(query)
        val explicitSelection = selection?.trim()?.takeIf { it.isNotEmpty() }
        return if (explicitSelection != null) {
            resolveExplicitSelection(query, normalizedQuery, explicitSelection, requestedCity, now)
        } else {
            resolveByQuery(query, normalizedQuery, requestedCity, now)
        }
    }

    private fun consumeOverlayPick(): PlaceResolution.Resolved? {
        val record = lastResolved ?: return null
        if (!record.fromSelection) return null
        lastResolved = record.copy(fromSelection = false)
        return record.resolved(presentedTurnId = null)
    }

    private fun resolveExplicitSelection(
        query: String,
        normalizedQuery: String,
        explicitSelection: String,
        requestedCity: String?,
        now: Long,
    ): PlaceResolution {
        val normalizedSelection = normalize(explicitSelection)
        val active = snapshot
        if (active != null && normalizedSelection.isNotEmpty() &&
            snapshotMatchesQuery(active, query, normalizedQuery)
        ) {
            val candidate = matchCandidate(active.candidates, explicitSelection, normalizedSelection)
            return if (candidate != null) {
                consume(active, candidate, requestedCity, now)
            } else {
                PlaceResolution.Unmatched(active.candidates.map { it.label })
            }
        }
        val record = lastResolved
        if (record != null && normalizedSelection.isNotEmpty() &&
            recordMatches(record, explicitSelection, normalizedSelection)
        ) {
            return record.resolved()
        }
        return PlaceResolution.Unmatched(emptyList())
    }

    private fun resolveByQuery(
        query: String,
        normalizedQuery: String,
        requestedCity: String?,
        now: Long,
    ): PlaceResolution {
        if (normalizedQuery.isEmpty()) return PlaceResolution.None
        val active = snapshot
        if (active != null && cityMatchesForAnswer(active.city, requestedCity)) {
            matchCandidate(active.candidates, query, normalizedQuery)?.let { candidate ->
                return consume(active, candidate, requestedCity, now)
            }
        }
        val record = lastResolved
        if (record != null && cityMatchesForAnswer(record.city, requestedCity) &&
            recordMatches(record, query, normalizedQuery)
        ) {
            return record.resolved()
        }
        return PlaceResolution.None
    }

    private fun Record.resolved(presentedTurnId: Long? = this.presentedTurnId): PlaceResolution.Resolved =
        PlaceResolution.Resolved(
            ResolvedPlace(candidate, city, presentedTurnId = presentedTurnId, index = index),
        )

    /** Legacy helper returning only a resolved cached place (existing tests). */
    @Synchronized
    internal fun resolve(query: String, city: String?): ResolvedPlace? =
        when (val result = resolveAnswer(query, city, selection = null)) {
            is PlaceResolution.Resolved -> result.place
            is PlaceResolution.Unmatched -> null
            PlaceResolution.None -> null
        }

    /**
     * The live candidate list when it belongs to [query]/[city], for `show_choices` or re-offering
     * a `multiple_matches` result without another backend lookup. Null when no compatible list is
     * live.
     */
    @Synchronized
    internal fun activeCandidates(query: String, city: String?): List<PlaceCandidate>? {
        prune(nowMs())
        val active = snapshot ?: return null
        if (!cityMatchesForAnswer(active.city, trimCity(city))) return null
        val normalizedQuery = normalize(query)
        if (normalizedQuery.isEmpty()) return active.candidates
        if (active.query != null && normalize(active.query) == normalizedQuery) {
            return active.candidates
        }
        if (matchCandidate(active.candidates, query, normalizedQuery) != null) {
            return active.candidates
        }
        return null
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
        val existing = lastResolved?.takeIf { it.candidate.place == candidate.place }
        lastResolved = Record(
            candidate = candidate,
            city = trimCity(city),
            atMs = nowMs(),
            presentedTurnId = turnId,
            index = existing?.index,
            sourceQuery = existing?.sourceQuery,
            fromSelection = false,
        )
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

    /** The choice session id the active snapshot belongs to, or null for model-first snapshots. */
    @Synchronized
    internal fun activeChoiceId(): String? = snapshot?.choiceId

    /** The city the active candidate snapshot was scoped to, if any. */
    @Synchronized
    internal fun activeCity(): String? {
        prune(nowMs())
        return snapshot?.city
    }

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

    private fun consume(
        active: Snapshot,
        candidate: PlaceCandidate,
        requestedCity: String?,
        now: Long,
    ): PlaceResolution.Resolved {
        val index = active.candidates.indexOf(candidate) + 1
        val record = Record(
            candidate = candidate,
            city = active.city ?: requestedCity,
            atMs = now,
            presentedTurnId = null,
            index = index,
            sourceQuery = active.query,
            fromSelection = false,
        )
        lastResolved = record
        snapshot = null
        return PlaceResolution.Resolved(
            ResolvedPlace(candidate, record.city, presentedTurnId = null, index = index),
        )
    }

    private fun snapshotMatchesQuery(active: Snapshot, rawQuery: String, normalized: String): Boolean {
        if (normalized.isEmpty()) return true
        if (active.query != null && normalize(active.query) == normalized) return true
        return matchCandidate(active.candidates, rawQuery, normalized) != null
    }

    private fun recordMatches(record: Record, rawQuery: String, normalized: String): Boolean {
        val candidate = record.candidate
        if (normalize(candidate.label) == normalized || normalize(candidate.place.name) == normalized) {
            return true
        }
        if (normalized.isNotEmpty() && normalize(candidate.label).startsWith(normalized)) return true
        if (normalized.isNotEmpty() && record.sourceQuery?.let { normalize(it) } == normalized) return true
        if (matchesTokens(candidate, normalized)) return true
        val index = record.index ?: return false
        return ordinalIndex(rawQuery, index) == index
    }

    private fun matchCandidate(
        candidates: List<PlaceCandidate>,
        rawQuery: String,
        normalized: String,
    ): PlaceCandidate? {
        if (normalized.isEmpty()) return null
        val exact = candidates.filter {
            normalize(it.label) == normalized || normalize(it.place.name) == normalized
        }
        if (exact.size == 1) return exact.single()
        if (exact.size > 1) return null
        val prefix = candidates.filter { normalize(it.label).startsWith(normalized) }
        prefix.singleOrNull()?.let { return it }
        if (normalized.length >= MIN_CONTAINMENT) {
            val contained = candidates.filter { normalize(it.label).contains(normalized) }
            contained.singleOrNull()?.let { return it }
        }
        if (candidates.size > 1) {
            val options = candidates.mapIndexed { index, candidate ->
                ChoiceOption("o${index + 1}", candidate.label)
            }
            val parsed = ChoiceIndexParser.parse(rawQuery, options)
            (parsed as? ParsedChoice.Ordinal)?.let { return candidates.getOrNull(it.index - 1) }
        }
        val tokenMatches = candidates.filter { candidate -> matchesTokens(candidate, normalized) }
        return tokenMatches.singleOrNull()
    }

    private fun matchesTokens(candidate: PlaceCandidate, normalizedQuery: String): Boolean {
        val queryTokens = tokensOf(normalizedQuery)
        if (queryTokens.isEmpty()) return false
        val haystack = normalize(
            listOf(
                candidate.label,
                candidate.place.name,
                candidate.place.address.orEmpty(),
            ).joinToString(" "),
        )
        return queryTokens.all { token -> haystack.contains(token) }
    }

    private fun tokensOf(normalized: String): List<String> =
        normalized.split(' ').filter { token ->
            token.length >= MIN_TOKEN_LENGTH && token !in STOPWORDS
        }

    private fun ordinalIndex(rawQuery: String, maxIndex: Int): Int? {
        if (maxIndex < 1) return null
        val options = List(maxIndex) { index -> ChoiceOption("o${index + 1}", " ") }
        val parsed = ChoiceIndexParser.parse(rawQuery, options)
        return (parsed as? ParsedChoice.Ordinal)?.index
    }

    private fun trimCity(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

    private fun normalize(value: String): String =
        value.trim()
            .lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(PUNCTUATION, " ")
            .replace(WHITESPACE, " ")
            .trim()

    private companion object {
        /** Provider ceiling (Brave place count max); bounds the single in-memory snapshot. */
        const val MAX_CANDIDATES = 50
        const val MIN_CONTAINMENT = 4
        const val MIN_TOKEN_LENGTH = 2
        val WHITESPACE = Regex("\\s+")
        val PUNCTUATION = Regex("[«»\"'`.,!?;:()\\[\\]—–-]")
        val STOPWORDS = setOf(
            "on", "at", "in", "of", "the", "one", "near", "by", "and", "to",
            "street", "st", "place", "address", "city",
            "на", "в", "и", "ул", "улица", "д", "дом", "рядом", "возле",
        )
    }
}
