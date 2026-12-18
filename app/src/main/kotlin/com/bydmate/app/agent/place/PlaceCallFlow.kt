package com.bydmate.app.agent.place

import com.bydmate.app.agent.AgentTurnGate
import com.bydmate.app.agent.call.CallToolContributor
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.PlaceDialOutcome
import com.bydmate.app.agent.cards.CardDisposition
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.CardSurfaceHints
import com.bydmate.app.agent.poi.RouteAnchor
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONObject

/**
 * Executes `call_place{query, city?, selection?, show_choices?}`: resolves a place, shows its
 * Place card, and enforces the two-step calling contract.
 *
 * Resolution order: (1) a pending confirmation matching the query/selection created in a strictly
 * earlier turn consumes once and dials; (2) a cached/selected/presented place from
 * [PlaceCandidateStore] (overlay pick, `place_details`, or a model-first candidate list) reuses
 * the backend `PlaceDetails` with no API call — if its result was presented in an earlier turn it
 * dials directly without extra confirmation, otherwise it displays the selected card and asks
 * confirmation; (3) the active configured place lookup handles zero, one, or several results.
 * Multiple matches return their option labels to the model first (`multiple_matches`); choosing
 * with `selection` resolves from cache, while `show_choices=true` shows the choice overlay only
 * when the model judges the match truly ambiguous.
 *
 * A direct "call place X" never dials in the same tool-execution turn: it shows the selected Place
 * card and returns `confirmation_requested` (a pending record stamped with the current turn id),
 * unless the place has no backend-verified phone, in which case it returns `no_phone` and the card
 * carries no Call action. The phone always comes from backend data, never a model-supplied argument.
 * Card results carry the additive `surface` disposition (`shown`, `deferred`, `queued`, `failed`
 * or `unavailable`) and an English hint telling the model not to claim a card that is deferred,
 * still queued or failed; a deferred card is held until the turn's speech starts and is not yet on
 * screen. Existing status values and result keys stay unchanged.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one tool flow with its honest JSON branches
@Singleton
class PlaceCallFlow @Inject constructor(
    private val resolver: PlaceDetailsResolver,
    private val location: CurrentLocationSource,
    private val candidates: PlaceCandidateStore,
    private val dispatcher: PlaceCallDispatcher,
    private val presenter: PlaceDetailsToolContributor,
    private val gate: CardEmissionGate,
    private val turnGate: AgentTurnGate,
) {

    /** Test seam for pending/ref and card-context timestamps. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Runs one `call_place` tool invocation and returns the complete JSON result. Automation turns
     * (`CardEmissionGate.allows() == false`) never dial or create pending confirmations.
     */
    internal suspend fun execute(args: JSONObject): String {
        if (!gate.allows()) return failure("automation_unavailable", AUTOMATION_HINT)
        val query = args.optString("query").trim()
        if (query.isEmpty()) return failure("missing_query", MISSING_QUERY_HINT)
        val city = args.optString("city").trim().takeIf { it.isNotEmpty() }
        val selection = args.optString("selection").trim().takeIf { it.isNotEmpty() }
        val showChoices = args.optBoolean("show_choices", false)
        val turnId = turnGate.currentTurnId()
        val atMs = nowMs()
        dispatcher.matchPending(query, city, turnId, atMs, selection)?.let { match ->
            return handlePending(match, query)
        }
        dispatcher.clearPending()
        val origin = location.current()
        when (val answer = candidates.resolveAnswer(query, city, selection)) {
            is PlaceResolution.Resolved -> {
                return handleCached(answer.place, query, city, origin, turnId, atMs)
            }
            is PlaceResolution.Unmatched -> return presenter.selectionUnmatchedJson(answer.options)
            PlaceResolution.None -> Unit
        }
        val active = candidates.activeCandidates(query, city)
        if (active != null) {
            return if (showChoices) {
                presenter.presentChoicesFromCandidates(active, candidates.activeCity() ?: city, query)
            } else {
                presenter.multipleMatchesJson(active.map { it.label }, CallToolContributor.TOOL_CALL_PLACE)
            }
        }
        val lookup = resolver.lookup(query, city, origin, presenter.voiceLanguage().code)
        return when (lookup) {
            is PlaceLookupResult.Failed -> failure(lookup.status, lookup.hint)
            is PlaceLookupResult.Found ->
                handleLookup(lookup, query, city, origin, turnId, atMs, showChoices)
        }
    }

    /** A matching pending record dials only when created in a strictly earlier turn. */
    private suspend fun handlePending(
        match: PlaceCallDispatcher.PendingMatch,
        query: String,
    ): String {
        if (!match.canDial) {
            val pending = match.pending
            return confirmationJson(
                pending.candidate.place,
                pending.candidate.source,
                query,
                HINT_SAME_TURN,
            )
        }
        val outcome = dispatcher.confirmPending(match.pending, nowMs())
        return dialJson(outcome, match.pending.candidate.place.name, match.pending.candidate.source)
    }

    /** A selected/presented cached place: no API; dial if presented in an earlier turn, else ask. */
    private suspend fun handleCached(
        resolved: ResolvedPlace,
        query: String,
        city: String?,
        origin: RouteAnchor?,
        turnId: Long,
        atMs: Long,
    ): String {
        val candidate = resolved.candidate
        val place = candidate.place
        val knownCity = resolved.city ?: city
        if (dispatcher.normalizedPhoneOf(place) == null) {
            val presentation = presenter.presentResolved(
                PlaceCardTarget(place, candidate.source, origin, knownCity),
                PlaceCardContext(CallToolContributor.TOOL_CALL_PLACE, atMs, turnId),
            )
            return failure("no_phone", noPhoneHint(presentation.disposition), presentation.disposition)
        }
        val presentedEarlier = resolved.presentedTurnId != null && resolved.presentedTurnId < turnId
        if (presentedEarlier) {
            val outcome = dispatcher.dialCachedPlace(place, atMs)
            return dialJson(outcome, place.name, candidate.source)
        }
        return requestConfirmation(candidate, query, knownCity, origin, turnId, atMs)
    }

    private suspend fun handleLookup(
        lookup: PlaceLookupResult.Found,
        query: String,
        city: String?,
        origin: RouteAnchor?,
        turnId: Long,
        atMs: Long,
        showChoices: Boolean,
    ): String {
        val unique = lookup.places.distinctBy(presenter::placeIdentity).take(MAX_CHOICES)
        val paired = unique.map { place ->
            PlaceCandidate(place, lookup.source, presenter.choiceLabelOf(place))
        }
        return when {
            paired.isEmpty() -> failure("not_found", notFoundHint(query))
            paired.size > 1 -> {
                if (showChoices) {
                    presenter.presentChoicesFromCandidates(paired, city, query)
                } else {
                    presenter.cancelLivePlaceChoice()
                    candidates.putCandidates(query, city, paired)
                    presenter.multipleMatchesJson(
                        paired.map { it.label },
                        CallToolContributor.TOOL_CALL_PLACE,
                    )
                }
            }
            else -> handleSingle(paired.first().place, lookup.source, query, city, origin, turnId, atMs)
        }
    }

    private suspend fun handleSingle(
        place: PlaceDetails,
        source: String,
        query: String,
        city: String?,
        origin: RouteAnchor?,
        turnId: Long,
        atMs: Long,
    ): String {
        val candidate = PlaceCandidate(place, source, presenter.choiceLabelOf(place))
        if (dispatcher.normalizedPhoneOf(place) == null) {
            val presentation = presenter.presentResolved(
                PlaceCardTarget(place, source, origin, city),
                PlaceCardContext(CallToolContributor.TOOL_CALL_PLACE, atMs, turnId),
            )
            return failure("no_phone", noPhoneHint(presentation.disposition), presentation.disposition)
        }
        return requestConfirmation(candidate, query, city, origin, turnId, atMs)
    }

    /**
     * First step of a direct place call: creates the turn-stamped pending confirmation inside the
     * card presenter's before-publish callback (so it exists before the card can be tapped), then
     * emits the selected Place card and returns `confirmation_requested`. Never dials in this turn.
     */
    private suspend fun requestConfirmation(
        candidate: PlaceCandidate,
        query: String,
        city: String?,
        origin: RouteAnchor?,
        turnId: Long,
        atMs: Long,
    ): String {
        var pending: PlaceCallDispatcher.PendingPlaceCall? = null
        val presentation = presenter.presentResolved(
            PlaceCardTarget(candidate.place, candidate.source, origin, city),
            PlaceCardContext(CallToolContributor.TOOL_CALL_PLACE, atMs, turnId),
        ) { callRef ->
            pending = dispatcher.createPending(
                PlaceCallDispatcher.PendingRequest(
                    candidate = candidate,
                    query = query,
                    city = city,
                    turnId = turnId,
                    ref = callRef,
                ),
                atMs = atMs,
            )
        }
        if (pending == null) {
            // The phone was already verified above; null here means the just-registered ref was
            // rejected as no longer live.
            return failure("expired", EXPIRED_HINT)
        }
        val disposition = presentation.disposition
        val hint = when (disposition) {
            CardDisposition.SHOWN -> HINT_CONFIRM_CARD
            CardDisposition.QUEUED -> CardSurfaceHints.QUEUED
            CardDisposition.DEFERRED -> CardSurfaceHints.DEFERRED
            CardDisposition.FAILED -> CardSurfaceHints.FAILED
            CardDisposition.UNAVAILABLE -> HINT_CONFIRM_SPOKEN
        }
        return confirmationJson(candidate.place, candidate.source, query, hint, disposition)
    }

    private fun confirmationJson(
        place: PlaceDetails,
        source: String,
        query: String,
        hint: String,
        disposition: CardDisposition? = null,
    ): String {
        val json = JSONObject()
            .put("ok", true)
            .put("status", "confirmation_requested")
            .put("name", place.name)
            .put("source", source)
            .put("query", query)
            .put("hint", hint)
        disposition?.let { json.put("surface", it.wire) }
        return json.toString()
    }

    private fun dialJson(outcome: PlaceDialOutcome, name: String, source: String): String =
        when (outcome) {
            PlaceDialOutcome.Started -> JSONObject()
                .put("ok", true)
                .put("status", "calling")
                .put("name", name)
                .put("source", source)
                .toString()
            PlaceDialOutcome.NeedsUserTap -> JSONObject()
                .put("ok", true)
                .put("status", "dial_opened")
                .put("name", name)
                .put("source", source)
                .put("message", TAP_GREEN_BUTTON)
                .toString()
            PlaceDialOutcome.PermissionDenied -> failure(
                "permission_denied",
                "No call permission — grant it and try again.",
            )
            PlaceDialOutcome.Failed -> failure("call_failed", "Could not call — try again.")
            PlaceDialOutcome.NoPhone -> failure("no_phone", NO_PHONE_HINT)
            PlaceDialOutcome.Expired -> failure("expired", EXPIRED_HINT)
            PlaceDialOutcome.AlreadyConsumed -> failure(
                "already_consumed",
                "The confirmation was already used or cancelled — do not repeat.",
            )
        }

    private fun failure(
        status: String,
        hint: String,
        disposition: CardDisposition? = null,
    ): String {
        val json = JSONObject()
            .put("ok", false)
            .put("status", status)
            .put("hint", hint)
            .put("message", hint)
        disposition?.let { json.put("surface", it.wire) }
        return json.toString()
    }

    private fun noPhoneHint(disposition: CardDisposition): String = when (disposition) {
        CardDisposition.SHOWN -> NO_PHONE_HINT
        CardDisposition.QUEUED -> "$NO_PHONE_HINT ${CardSurfaceHints.QUEUED}"
        CardDisposition.DEFERRED -> "$NO_PHONE_HINT ${CardSurfaceHints.DEFERRED}"
        CardDisposition.FAILED -> "$NO_PHONE_HINT ${CardSurfaceHints.FAILED}"
        CardDisposition.UNAVAILABLE -> "$NO_PHONE_HINT ${CardSurfaceHints.UNAVAILABLE}"
    }

    private fun notFoundHint(query: String): String = "Did not find place \"$query\"."

    private companion object {
        const val MAX_CHOICES = 5
        const val TAP_GREEN_BUTTON = "Tap the green button"
        const val NO_PHONE_HINT = "This place has no verified number — there is nowhere to call."
        const val EXPIRED_HINT = "The call confirmation expired — ask the driver to find the place again."
        const val MISSING_QUERY_HINT = "Place not specified — name where to call."
        const val AUTOMATION_HINT = "Calling is unavailable in an automatic scenario."
        const val HINT_SAME_TURN =
            "The confirmation was requested in this turn; wait for the driver's confirmation and do not call in the same turn."
        const val HINT_CONFIRM_CARD =
            "The place card with a \"Call\" button is on screen. Ask for confirmation; after \"yes\" call call_place again with the same query — the call will start."
        const val HINT_CONFIRM_SPOKEN =
            "Screen unavailable: name the place and ask for confirmation; after \"yes\" call call_place again with the same query — the call will start."
    }
}
