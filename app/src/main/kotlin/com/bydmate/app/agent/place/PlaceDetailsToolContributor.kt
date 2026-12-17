package com.bydmate.app.agent.place

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.AgentTurnGate
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.dialablePlacePhone
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.CardPayloads
import com.bydmate.app.agent.cards.CardPresenter
import com.bydmate.app.agent.cards.PlaceCardData
import com.bydmate.app.agent.cards.TravelBasis
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.VoiceLanguage
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** The place and resolved origin/city context a Place card is emitted for. */
internal data class PlaceCardTarget(
    val place: PlaceDetails,
    val source: String,
    val origin: RouteAnchor?,
    val city: String?,
)

/** Which tool emitted a Place card request, with its turn and timestamp stamps. */
internal data class PlaceCardContext(
    val toolName: String,
    val atMs: Long,
    val turnId: Long,
)

/**
 * `place_details` — one place's address, today's opening hours, phone and travel time from the
 * car, with an optional rich card carrying "Start route", "Add stop" when a live route accepts
 * stops, and "Call" only when the backend returned a verified phone.
 *
 * Multi-match candidates are kept as complete [PlaceDetails] objects in [PlaceCandidateStore] so
 * the overlay, a spoken label, or a spoken ordinal resolves the selected place from cache without
 * another resolver/API call. The card payload is side-channel only and published through
 * [CardEmissionGate] when the turn allows cards and a presenter is available; tool results carry
 * complete values without local byte/field clipping. [PlaceCallDispatcher] holds the card's
 * verified phone behind an opaque ref so a Call tap never depends on model-supplied input.
 */
@Suppress("TooManyFunctions") // one tool family: result, card payload, choices and hints
@Singleton
class PlaceDetailsToolContributor @Inject @Suppress("LongParameterList") constructor(
    private val resolver: PlaceDetailsResolver,
    private val travel: PlaceTravelTime,
    private val settings: SettingsRepository,
    private val location: CurrentLocationSource,
    private val choices: ChoiceSessionManager,
    private val gate: CardEmissionGate,
    private val navState: NavigationStateStore,
    private val navResolver: NavigationProviderResolver,
    @ApplicationContext private val context: Context,
    private val strings: AppStrings,
) : AgentToolContributor {

    override val key: String = "place"

    /** No driver is in front of the overlay during an automation-origin turn. */
    override val offeredInAutomation: Boolean = false

    /**
     * Offered by default: the OSM path needs no key, so with no Brave key the tool is always
     * available and the `place_details_enabled` toggle is ignored. With a Brave key configured it
     * follows [SettingsRepository.isPlaceDetailsEnabled]; a failed settings read offers the tool.
     */
    override suspend fun available(): Boolean = try {
        val braveConfigured = settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").isNotBlank()
        !braveConfigured || settings.isPlaceDetailsEnabled()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        true
    }

    /** Test seam for the add-stop freshness check and call refs; candidate snapshot TTL uses `PlaceCandidateStore.nowMs`. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    // Method injection keeps this pack optional for unit tests that only exercise result shapes.
    private var cardPresenter: CardPresenter? = null
    private var candidates: PlaceCandidateStore = PlaceCandidateStore()
    private var callDispatcher: PlaceCallDispatcher? = null
    private var turnGate: AgentTurnGate? = null

    /** Called by Hilt after construction; call manually in unit tests that emit cards. */
    @Inject
    internal fun injectCardPresenter(presenter: CardPresenter) {
        cardPresenter = presenter
    }

    /** Called by Hilt after construction; shares the snapshot store with the choice manager. */
    @Inject
    internal fun injectPlaceCandidates(store: PlaceCandidateStore) {
        candidates = store
    }

    /** Called by Hilt after construction; registers verified card phone refs. */
    @Inject
    internal fun injectPlaceCallDispatcher(dispatcher: PlaceCallDispatcher) {
        callDispatcher = dispatcher
    }

    /** Called by Hilt after construction; stamps presented cards with the live turn id. */
    @Inject
    internal fun injectTurnGate(gate: AgentTurnGate) {
        turnGate = gate
    }

    override fun schemas(): List<JSONObject> = listOf(placeDetailsSchema())

    override fun supports(name: String): Boolean = name == TOOL_NAME

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? {
        if (call.name != TOOL_NAME) return null
        return details(args)
    }

    /** One card emission's side-channel facts, reused by `call_place` for the selected place. */
    internal data class PlacePresentation(
        val place: PlaceDetails,
        val source: String,
        val destination: String,
        val estimate: TravelEstimate,
        val shown: Boolean,
        val callRef: String?,
    )

    private suspend fun details(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return failure("missing_query", "Не указано место.")
        val city = args.optString("city").trim().takeIf { it.isNotEmpty() }
        val origin = location.current()
        val atMs = nowMs()
        dropSupersededSnapshot()
        candidates.resolve(query, city)?.let { cached ->
            return presentSingle(
                PlaceCardTarget(
                    place = cached.candidate.place,
                    source = cached.candidate.source,
                    origin = origin,
                    city = cached.city ?: city,
                ),
                PlaceCardContext(TOOL_NAME, atMs, currentTurnId()),
            )
        }
        return when (val result = resolver.lookup(query, city, origin, voiceLanguage().code)) {
            is PlaceLookupResult.Failed -> failure(result.status, result.hint)
            is PlaceLookupResult.Found -> {
                val unique = result.places.distinctBy(::placeIdentity).take(MAX_CHOICES)
                when {
                    unique.isEmpty() -> failure("not_found", "Не нашёл место «$query».")
                    unique.size == 1 -> presentSingle(
                        PlaceCardTarget(unique.first(), result.source, origin, city),
                        PlaceCardContext(TOOL_NAME, atMs, currentTurnId()),
                    )
                    else -> presentChoices(unique, result.source, city)
                }
            }
        }
    }

    /**
     * A live choice session from another tool supersedes a stale candidate snapshot even when
     * tests construct the choice manager without Hilt injection; the store hook remains the
     * authoritative path in production.
     */
    private fun dropSupersededSnapshot() {
        val liveChoiceId = choices.current()?.id ?: return
        if (liveChoiceId != candidates.activeChoiceId()) candidates.clearActiveSnapshot()
    }

    /**
     * Emits the selected Place card for [target] and remembers it as the last resolved/presented
     * place for follow-up reuse. Shared with `call_place`, which passes its own eligible tool name
     * in [context] so the card gate allow-list stays closed.
     */
    internal suspend fun presentResolved(
        target: PlaceCardTarget,
        context: PlaceCardContext,
    ): PlacePresentation = presentResolved(target, context) { }

    /**
     * Same card emission as the two-argument overload, invoking [beforePublish] with the freshly
     * registered verified call ref after registration and before the card becomes visible, so a
     * caller can install matching pending state before a tap can consume the ref.
     */
    internal suspend fun presentResolved(
        target: PlaceCardTarget,
        context: PlaceCardContext,
        beforePublish: (String?) -> Unit,
    ): PlacePresentation {
        val place = target.place
        val mapsKey = settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "").trim()
        val destination = destinationOf(place)
        val estimate = travel.estimate(target.origin, RouteAnchor(place.lat, place.lon), mapsKey)
        val displayPhone = place.phone?.trim()?.takeIf { dialablePlacePhone(place) != null }
        val callRef = callDispatcher?.registerVerified(place, context.atMs)
        beforePublish(callRef)
        val actions = actionsFor(destination, callRef, context.atMs)
        val data = PlaceCardData(
            name = place.name,
            address = place.address,
            hours = place.hoursToday,
            travelSeconds = estimate.seconds,
            travelMeters = estimate.meters,
            travelBasis = estimate.basis,
            source = target.source,
            destination = destination,
            phone = displayPhone,
        )
        val shown = gate.publish(context.toolName, cardPresenter, CardPayloads.place(data, actions))
        candidates.rememberPresented(
            candidate = PlaceCandidate(place, target.source, choiceLabelOf(place)),
            city = target.city,
            turnId = context.turnId,
        )
        return PlacePresentation(place, target.source, destination, estimate, shown, callRef)
    }

    private suspend fun presentSingle(
        target: PlaceCardTarget,
        context: PlaceCardContext,
    ): String {
        val presentation = presentResolved(target, context)
        return foundJson(
            target.place,
            target.source,
            presentation.destination,
            presentation.estimate,
            presentation.shown,
        )
    }

    /**
     * Presents the complete multi-match candidate list through the existing choice overlay and
     * stores the same complete candidates (backend phone and coordinates included) keyed by its
     * choice id before the overlay is shown, so an immediate tap or spoken pick resolves from the
     * snapshot. Unbounded output: labels and hours detail are not clipped.
     */
    internal fun presentChoices(
        places: List<PlaceDetails>,
        source: String,
        city: String?,
    ): String {
        val paired = places
            .map { place -> PlaceCandidate(place, source, choiceLabelOf(place)) }
            .distinctBy { it.label }
        val options = paired.mapIndexed { index, candidate ->
            ChoiceOption(
                id = "p${index + 1}",
                label = candidate.label,
                detail = choiceDetailOf(candidate.place),
            )
        }
        val presented = choices.present(
            kind = CHOICE_KIND,
            title = strings.get(R.string.place_choice_title),
            options = options,
            onSessionCreated = { session ->
                candidates.putChoiceCandidates(session.id, city, paired)
            },
        )
        val hint = if (presented.shownOnScreen) HINT_AWAITING else HINT_SPOKEN
        val status = if (presented.shownOnScreen) "awaiting_selection" else "spoken_only"
        return JSONObject()
            .put("ok", true)
            .put("status", status)
            .put("options", JSONArray(options.map { it.label }))
            .put("hint", hint)
            .toString()
    }

    private fun choiceDetailOf(place: PlaceDetails): String? =
        place.hoursToday?.let { hours ->
            val localized = OpeningHoursDisplay.localize(
                hours,
                strings.get(R.string.card_place_closed),
                strings.get(R.string.card_place_open_24_7),
            )
            strings.get(R.string.place_choice_today_hours, localized)
        }

    private fun actionsFor(destination: String, callRef: String?, atMs: Long): List<CardAction> =
        buildList {
            add(CardAction.StartRoute(destination))
            if (canAddStop(atMs)) add(CardAction.AddStop(destination))
            if (callRef != null) add(CardAction.Call(callRef))
        }

    /**
     * Mirrors the `navigation_add_stop` preconditions: a fresh assistant-tracked route on the same
     * provider that still accepts a stop, so the button is never shown for a call that would fail.
     */
    private fun canAddStop(atMs: Long): Boolean {
        val route = navState.current() ?: return false
        if (atMs - route.startedAtMs > NavigationStateStore.MAX_ROUTE_AGE_MS) return false
        val provider = runCatching { navResolver.resolve() }.getOrNull() ?: return false
        return provider.capabilities.canAddStop &&
            provider.id == route.providerId &&
            route.waypoints.size < MAX_STOPS
    }

    private fun foundJson(
        place: PlaceDetails,
        source: String,
        destination: String,
        estimate: TravelEstimate,
        shown: Boolean,
    ): String {
        val json = JSONObject()
            .put("ok", true)
            .put("status", "found")
            .put("source", source)
            .put("name", place.name)
            .put("lat", round5(place.lat))
            .put("lon", round5(place.lon))
        place.address?.let { json.put("address", it) }
        place.hoursToday?.let {
            json.put("hours", it)
            json.put("hours_status", "today")
        }
        place.phone?.takeIf { dialablePlacePhone(place) != null }?.let { json.put("phone", it) }
        estimate.seconds?.let { json.put("travel_s", it) }
        estimate.meters?.let { json.put("travel_m", it) }
        json.put("travel_basis", estimate.basis.wire)
        json.put("destination", destination)
        json.put("hint", hintFor(shown, estimate.basis))
        return json.toString()
    }

    private fun hintFor(shown: Boolean, basis: TravelBasis): String = when (basis) {
        TravelBasis.TRAFFIC_AWARE ->
            if (shown) HINT_SHOWN_TRAFFIC else HINT_NO_CARD_TRAFFIC
        TravelBasis.ESTIMATE ->
            if (shown) HINT_SHOWN_ESTIMATE else HINT_NO_CARD_ESTIMATE
        TravelBasis.DISTANCE_UNKNOWN ->
            if (shown) HINT_SHOWN_UNKNOWN else HINT_NO_CARD_UNKNOWN
    }

    /** Navigation destination: "name, address", or precise coordinates when no address exists. */
    private fun destinationOf(place: PlaceDetails): String {
        val address = place.address?.trim().orEmpty()
        if (address.isNotEmpty()) return "${place.name.trim()}, $address"
        return String.format(Locale.US, "%.5f,%.5f", place.lat, place.lon)
    }

    /** The full label shown in the choice overlay and echoed to the model. */
    internal fun choiceLabelOf(place: PlaceDetails): String {
        val address = place.address?.trim().orEmpty()
        return if (address.isEmpty()) place.name else "${place.name}, $address"
    }

    /** Stable backend identity used to drop duplicate candidates. */
    internal fun placeIdentity(place: PlaceDetails): String =
        if (place.id.isNotBlank()) {
            place.id
        } else {
            "${place.name}|${place.address.orEmpty()}|${round5(place.lat)}|${round5(place.lon)}"
        }

    private fun round5(value: Double): Double = Math.round(value * 100_000.0) / 100_000.0

    private fun failure(status: String, hint: String): String = JSONObject()
        .put("ok", false)
        .put("status", status)
        .put("hint", hint)
        .toString()

    private fun currentTurnId(): Long = turnGate?.currentTurnId() ?: 0L

    /** The assistant's configured language, matching the other geocode-backed tools. */
    internal fun voiceLanguage(): VoiceLanguage = runCatching {
        VoiceLanguage.fromCode(
            context.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getString(VoiceLanguage.PREF_KEY, null),
        )
    }.getOrDefault(VoiceLanguage.RU)

    companion object {
        const val TOOL_NAME = "place_details"

        /** The session kind the pick comes back as; the orchestrator's note names it. */
        const val CHOICE_KIND = "place"

        /** Overlay design limit (matches the other choice-list producers); not text clipping. */
        private const val MAX_CHOICES = 5
        private const val MAX_STOPS = 5

        private const val HINT_AWAITING =
            "Спроси, какой вариант из списка выбрать — список уже на экране."
        private const val HINT_SPOKEN =
            "Экран недоступен: перечисли варианты по номерам и спроси, какой выбрать."
        private const val HINT_SHOWN_TRAFFIC =
            "Карточка места уже на экране — не зачитывай её целиком; назови только то, что есть в результате."
        private const val HINT_NO_CARD_TRAFFIC =
            "Экран недоступен: назови только то, что есть в результате."
        private const val HINT_SHOWN_ESTIMATE =
            "Время в пути не измерено: на карточке расстояние по прямой (оценка)."
        private const val HINT_NO_CARD_ESTIMATE =
            "Время в пути не измерено; назови расстояние по прямой как оценку."
        private const val HINT_SHOWN_UNKNOWN =
            "Нет свежего GPS-фикса: время и расстояние в пути неизвестны, карточка с местом на экране."
        private const val HINT_NO_CARD_UNKNOWN =
            "Нет свежего GPS-фикса: время и расстояние в пути неизвестны."
    }
}
