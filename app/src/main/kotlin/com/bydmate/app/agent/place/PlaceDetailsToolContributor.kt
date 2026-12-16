package com.bydmate.app.agent.place

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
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
import org.json.JSONArray
import org.json.JSONObject

/**
 * `place_details` — one place's address, today's opening hours and travel time from the car, with
 * an optional rich card carrying "Start route" and, when a live route accepts stops, "Add stop".
 *
 * The tool result stays a small JSON string the model reads; the card payload is built from the
 * same structured values and published through [CardEmissionGate] only when the turn allows cards
 * and a presenter is available. Multiple matches go to [ChoiceSessionManager] (kind `"place"`) so
 * the model sees labels, never coordinates or a fabricated pick.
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

    /** The OSM path needs no key, so the tool is always offered; per-source keys gate at execute. */
    override suspend fun available(): Boolean = true

    /** Test seam for the add-stop freshness check and follow-up snapshot TTL. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    // Method injection keeps this pack optional for unit tests that only exercise result shapes.
    private var cardPresenter: CardPresenter? = null

    /** Called by Hilt after construction; call manually in unit tests that emit cards. */
    @Inject
    internal fun injectCardPresenter(presenter: CardPresenter) {
        cardPresenter = presenter
    }

    override fun schemas(): List<JSONObject> = listOf(placeDetailsSchema())

    override fun supports(name: String): Boolean = name == TOOL_NAME

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? {
        if (call.name != TOOL_NAME) return null
        return details(args)
    }

    private var lastPresented: PresentedChoices? = null

    private data class PresentedChoices(
        val choiceId: String,
        val city: String?,
        val presentedAtMs: Long,
        val options: List<PresentedChoice>,
    )

    private data class PresentedChoice(
        val label: String,
        val place: PlaceDetails,
        val source: String,
    )

    private suspend fun details(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return failure("missing_query", "Не указано место.")
        val city = args.optString("city").trim().takeIf { it.isNotEmpty() }
        val origin = location.current()
        resolvePresented(query, city)?.let { chosen ->
            lastPresented = null
            return presentSingle(chosen.place, chosen.source, origin)
        }
        return when (val result = resolver.lookup(query, city, origin, voiceLanguage().code)) {
            is PlaceLookupResult.Failed -> failure(result.status, result.hint)
            is PlaceLookupResult.Found -> {
                val unique = result.places.distinctBy(::placeIdentity).take(MAX_CHOICES)
                when {
                    unique.isEmpty() -> failure(
                        "not_found",
                        "Не нашёл место «${clipBytes(query, MAX_QUERY_BYTES)}».",
                    )
                    unique.size == 1 -> {
                        lastPresented = null
                        presentSingle(unique.first(), result.source, origin)
                    }
                    else -> presentChoices(unique, result.source, city)
                }
            }
        }
    }

    /**
     * Resolves a follow-up query naming a previously presented option (label or unique name).
     *
     * The snapshot lives for one choice TTL, is dropped when a different choice session is live,
     * and rejects a request for another city so stale options never bypass the resolver. A picked
     * option consumes its live session before the follow-up turn, so a null live session stays
     * valid within the TTL.
     */
    private fun resolvePresented(query: String, city: String?): PresentedChoice? {
        val snapshot = lastPresented ?: return null
        val normalized = normalizePlaceQuery(query)
        if (normalized.isEmpty()) return null
        if (!isPresentedSnapshotValid(snapshot, city)) {
            lastPresented = null
            return null
        }
        val exact = snapshot.options.filter {
            normalizePlaceQuery(it.label) == normalized || normalizePlaceQuery(it.place.name) == normalized
        }
        if (exact.size == 1) return exact.first()
        val prefix = snapshot.options.filter { normalizePlaceQuery(it.label).startsWith(normalized) }
        val match = prefix.singleOrNull()
        if (match == null) lastPresented = null
        return match
    }

    private fun isPresentedSnapshotValid(snapshot: PresentedChoices, city: String?): Boolean {
        val live = choices.current()
        if (live != null && live.id != snapshot.choiceId) return false
        if (nowMs() - snapshot.presentedAtMs >= ChoiceSessionManager.TTL_MS) return false
        val requestedCity = city?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val presentedCity = snapshot.city?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return requestedCity.equals(presentedCity, ignoreCase = true)
    }

    private fun normalizePlaceQuery(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    private fun presentChoices(places: List<PlaceDetails>, source: String, city: String?): String {
        val paired = places.mapIndexed { index, place ->
            Triple("p${index + 1}", place, choiceLabelOf(place))
        }.distinctBy { it.third }
        val options = paired.map { (id, place, label) ->
            ChoiceOption(
                id = id,
                label = label,
                detail = place.hoursToday?.let { hours ->
                    val localized = OpeningHoursDisplay.localize(
                        hours,
                        strings.get(R.string.card_place_closed),
                        strings.get(R.string.card_place_open_24_7),
                    )
                    clipBytes(
                        strings.get(R.string.place_choice_today_hours, localized),
                        MAX_CHOICE_DETAIL_BYTES,
                    )
                },
            )
        }
        lastPresented = null
        val presented = choices.present(
            kind = CHOICE_KIND,
            title = strings.get(R.string.place_choice_title),
            options = options,
        )
        lastPresented = PresentedChoices(
            choiceId = presented.session.id,
            city = city,
            presentedAtMs = nowMs(),
            options = paired.map { (_, place, label) -> PresentedChoice(label, place, source) },
        )
        val hint = if (presented.shownOnScreen) HINT_AWAITING else HINT_SPOKEN
        return boundedJson { scale ->
            JSONObject()
                .put("ok", true)
                .put("status", if (presented.shownOnScreen) "awaiting_selection" else "spoken_only")
                .put(
                    "options",
                    JSONArray(options.map { clipBytes(it.label, scaled(MAX_OPTION_BYTES, scale)) }),
                )
                .put("hint", clipBytes(hint, scaled(MAX_HINT_BYTES, scale)))
        }
    }

    private suspend fun presentSingle(
        place: PlaceDetails,
        source: String,
        origin: RouteAnchor?,
    ): String {
        val mapsKey = settings.getString(SettingsRepository.KEY_GOOGLE_MAPS_API_KEY, "").trim()
        val destination = destinationOf(place)
        val estimate = travel.estimate(origin, RouteAnchor(place.lat, place.lon), mapsKey)
        val data = PlaceCardData(
            name = place.name,
            address = place.address,
            hours = place.hoursToday,
            travelSeconds = estimate.seconds,
            travelMeters = estimate.meters,
            travelBasis = estimate.basis,
            source = source,
            destination = destination,
        )
        val shown = gate.publish(TOOL_NAME, cardPresenter, CardPayloads.place(data, actionsFor(destination)))
        return foundJson(place, source, destination, estimate, shown)
    }

    private fun actionsFor(destination: String): List<CardAction> = buildList {
        add(CardAction.StartRoute(destination))
        if (canAddStop()) add(CardAction.AddStop(destination))
    }

    /**
     * Mirrors the `navigation_add_stop` preconditions: a fresh assistant-tracked route on the same
     * provider that still accepts a stop, so the button is never shown for a call that would fail.
     */
    private fun canAddStop(): Boolean {
        val route = navState.current() ?: return false
        if (nowMs() - route.startedAtMs > NavigationStateStore.MAX_ROUTE_AGE_MS) return false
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
        val hint = hintFor(shown, estimate.basis)
        return boundedJson { scale ->
            val json = JSONObject()
                .put("ok", true)
                .put("status", "found")
                .put("source", source)
                .put("name", clipBytes(place.name, scaled(PlaceTextBudget.NAME_BYTES, scale)))
                .put("lat", round5(place.lat))
                .put("lon", round5(place.lon))
            place.address?.let {
                val budget = scaled(PlaceTextBudget.ADDRESS_BYTES, scale)
                if (budget > 0) json.put("address", clipBytes(it, budget))
            }
            place.hoursToday?.let {
                val budget = scaled(PlaceTextBudget.HOURS_BYTES, scale)
                if (budget > 0) {
                    json.put("hours", clipBytes(it, budget))
                    json.put("hours_status", "today")
                }
            }
            estimate.seconds?.let { json.put("travel_s", it) }
            estimate.meters?.let { json.put("travel_m", it) }
            json.put("travel_basis", estimate.basis.wire)
            json.put("destination", clipBytes(destination, scaled(MAX_DESTINATION_BYTES, scale)))
            json.put("hint", clipBytes(hint, scaled(MAX_HINT_BYTES, scale)))
        }
    }

    /**
     * Serialises a result and re-clips it at a smaller scale whenever JSON escaping pushes it past
     * the 1,200-byte append cap (INV-301); worst-case escaping still converges to a small payload.
     */
    private fun boundedJson(build: (scale: Double) -> JSONObject): String {
        for (percent in 100 downTo 0 step 20) {
            val text = build(percent / 100.0).toString()
            if (percent == 0 || text.toByteArray(Charsets.UTF_8).size <= MAX_RESULT_BYTES) return text
        }
        return "{}"
    }

    private fun scaled(bytes: Int, scale: Double): Int = (bytes * scale).toInt()

    private fun hintFor(shown: Boolean, basis: TravelBasis): String = when (basis) {
        TravelBasis.TRAFFIC_AWARE ->
            if (shown) HINT_SHOWN_TRAFFIC else HINT_NO_CARD_TRAFFIC
        TravelBasis.ESTIMATE ->
            if (shown) HINT_SHOWN_ESTIMATE else HINT_NO_CARD_ESTIMATE
        TravelBasis.DISTANCE_UNKNOWN ->
            if (shown) HINT_SHOWN_UNKNOWN else HINT_NO_CARD_UNKNOWN
    }

    /** Navigation destination: "name, address" clipped, or precise coordinates when no address exists. */
    private fun destinationOf(place: PlaceDetails): String {
        val address = place.address?.trim().orEmpty()
        if (address.isNotEmpty()) {
            return clipBytes("${place.name.trim()}, $address", MAX_DESTINATION_BYTES)
        }
        return String.format(Locale.US, "%.5f,%.5f", place.lat, place.lon)
    }

    private fun choiceLabelOf(place: PlaceDetails): String {
        val address = place.address?.trim().orEmpty()
        val label = if (address.isEmpty()) place.name else "${place.name}, $address"
        return clipBytes(label, MAX_OPTION_BYTES)
    }

    private fun placeIdentity(place: PlaceDetails): String =
        if (place.id.isNotBlank()) {
            place.id
        } else {
            "${place.name}|${place.address.orEmpty()}|${round5(place.lat)}|${round5(place.lon)}"
        }

    private fun round5(value: Double): Double = Math.round(value * 100_000.0) / 100_000.0

    private fun failure(status: String, hint: String): String = JSONObject()
        .put("ok", false)
        .put("status", status)
        .put("hint", clipBytes(hint, MAX_HINT_BYTES))
        .toString()

    /** The assistant's configured language, matching the other geocode-backed tools. */
    private fun voiceLanguage(): VoiceLanguage = runCatching {
        VoiceLanguage.fromCode(
            context.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getString(VoiceLanguage.PREF_KEY, null),
        )
    }.getOrDefault(VoiceLanguage.RU)

    companion object {
        const val TOOL_NAME = "place_details"

        /** The session kind the pick comes back as; the orchestrator's note names it. */
        const val CHOICE_KIND = "place"

        private const val MAX_CHOICES = 5
        private const val MAX_STOPS = 5

        // UTF-8 byte budgets keep the worst-case result under the 1,200-byte append cap (INV-301).
        private const val MAX_DESTINATION_BYTES = 170
        private const val MAX_HINT_BYTES = 220
        private const val MAX_OPTION_BYTES = 60
        private const val MAX_CHOICE_DETAIL_BYTES = 60
        private const val MAX_QUERY_BYTES = 60
        private const val MAX_RESULT_BYTES = 1_200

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
