package com.bydmate.app.agent.place

import com.bydmate.app.agent.AgentTurnGate
import com.bydmate.app.agent.call.CallToolContributor
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.PlaceDialOutcome
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.poi.PoiBackendResolver
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.repository.SettingsRepository
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONObject

/**
 * Executes `call_place{query, city?}`: resolves a place, shows its Place card, and enforces the
 * two-step calling contract.
 *
 * Resolution order: (1) a pending confirmation matching the query created in a strictly earlier
 * turn consumes once and dials; (2) a cached/selected/presented place from [PlaceCandidateStore]
 * (selected snapshot, `place_details`, or `brave_place_search`) reuses the backend `PlaceDetails`
 * with no API call — if its result was presented in an earlier turn it dials directly without
 * extra confirmation, otherwise it displays the selected card and asks confirmation; (3) an
 * active place lookup handles zero, one, or several results, falling back to the Brave backend
 * only when a Brave key is configured and `poi_source` is left auto/blank. Multiple matches use
 * the existing choice overlay and store the complete candidate list.
 *
 * A direct "call place X" never dials in the same tool-execution turn: it shows the selected Place
 * card and returns `confirmation_requested` (a pending record stamped with the current turn id),
 * unless the place has no backend-verified phone, in which case it returns `no_phone` and the card
 * carries no Call action. The phone always comes from backend data, never a model-supplied argument.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one tool flow with its honest JSON branches
@Singleton
class PlaceCallFlow @Inject constructor(
    private val resolver: PlaceDetailsResolver,
    private val location: CurrentLocationSource,
    private val settings: SettingsRepository,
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
        val turnId = turnGate.currentTurnId()
        val atMs = nowMs()
        dispatcher.matchPending(query, city, turnId, atMs)?.let { match ->
            return handlePending(match, query)
        }
        dispatcher.clearPending()
        val origin = location.current()
        candidates.resolve(query, city)?.let { cached ->
            return handleCached(cached, query, city, origin, turnId, atMs)
        }
        return when (val lookup = activeLookup(query, city, origin)) {
            is PlaceLookupResult.Failed -> failure(lookup.status, lookup.hint)
            is PlaceLookupResult.Found -> handleLookup(lookup, query, city, origin, turnId, atMs)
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
            presenter.presentResolved(
                PlaceCardTarget(place, candidate.source, origin, knownCity),
                PlaceCardContext(CallToolContributor.TOOL_CALL_PLACE, atMs, turnId),
            )
            return failure("no_phone", NO_PHONE_HINT)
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
    ): String {
        val unique = lookup.places.distinctBy(presenter::placeIdentity).take(MAX_CHOICES)
        return when {
            unique.isEmpty() -> failure("not_found", notFoundHint(query))
            unique.size > 1 -> presenter.presentChoices(unique, lookup.source, city)
            else -> handleSingle(unique.first(), lookup.source, query, city, origin, turnId, atMs)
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
            presenter.presentResolved(
                PlaceCardTarget(place, source, origin, city),
                PlaceCardContext(CallToolContributor.TOOL_CALL_PLACE, atMs, turnId),
            )
            return failure("no_phone", NO_PHONE_HINT)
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
        val hint = if (presentation.shown) HINT_CONFIRM_CARD else HINT_CONFIRM_SPOKEN
        return confirmationJson(candidate.place, candidate.source, query, hint)
    }

    /**
     * The active place lookup. Falls back to the Brave place backend only when the primary lookup
     * fails, a Brave API key is configured, and `poi_source` is left blank/auto. An explicit
     * `poi_source` (`google`, `osm`, `brave`) is an honest promise: its failure is returned as-is
     * instead of silently switching backends.
     */
    private suspend fun activeLookup(
        query: String,
        city: String?,
        origin: RouteAnchor?,
    ): PlaceLookupResult {
        val language = presenter.voiceLanguage().code
        val primary = resolver.lookup(query, city, origin, language)
        if (primary !is PlaceLookupResult.Failed) return primary
        val source = settings.getString(SettingsRepository.KEY_POI_SOURCE, "").trim().lowercase(Locale.ROOT)
        if (source.isNotEmpty() && source != PoiBackendResolver.SOURCE_AUTO) return primary
        val braveKey = settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").trim()
        if (braveKey.isEmpty()) return primary
        val brave = resolver.lookupBrave(query, city, origin, language)
        return if (brave is PlaceLookupResult.Found) brave else primary
    }

    private fun confirmationJson(
        place: PlaceDetails,
        source: String,
        query: String,
        hint: String,
    ): String = JSONObject()
        .put("ok", true)
        .put("status", "confirmation_requested")
        .put("name", place.name)
        .put("source", source)
        .put("query", query)
        .put("hint", hint)
        .toString()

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
                "Нет разрешения на звонки — разреши и повтори.",
            )
            PlaceDialOutcome.Failed -> failure("call_failed", "Не смог позвонить — попробуй ещё раз.")
            PlaceDialOutcome.NoPhone -> failure("no_phone", NO_PHONE_HINT)
            PlaceDialOutcome.Expired -> failure("expired", EXPIRED_HINT)
            PlaceDialOutcome.AlreadyConsumed -> failure(
                "already_consumed",
                "Подтверждение уже использовано или отменено — не повторяй.",
            )
        }

    private fun failure(status: String, hint: String): String = JSONObject()
        .put("ok", false)
        .put("status", status)
        .put("hint", hint)
        .put("message", hint)
        .toString()

    private fun notFoundHint(query: String): String = "Не нашёл место «$query»."

    private companion object {
        const val MAX_CHOICES = 5
        const val TAP_GREEN_BUTTON = "Нажми зелёную кнопку"
        const val NO_PHONE_HINT = "У этого места нет проверенного номера — звонить некуда."
        const val EXPIRED_HINT = "Подтверждение звонка устарело — попроси найти место заново."
        const val MISSING_QUERY_HINT = "Не указано место — назови, куда звонить."
        const val AUTOMATION_HINT = "Звонок недоступен в автоматическом сценарии."
        const val HINT_SAME_TURN =
            "Карточка места уже показана в этом ходу; дождись подтверждения водителя и не звони в этом же ходу."
        const val HINT_CONFIRM_CARD =
            "Карточка места с кнопкой «Позвонить» на экране. Спроси подтверждение; после «да» вызови call_place снова с тем же query — звонок начнётся."
        const val HINT_CONFIRM_SPOKEN =
            "Экран недоступен: назови место и спроси подтверждение; после «да» вызови call_place снова с тем же query — звонок начнётся."
    }
}
