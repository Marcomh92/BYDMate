package com.bydmate.app.agent.poi

import android.content.Context
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.ToolResultContract
import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.service.TrackingService
import com.bydmate.app.util.AppStrings
import com.bydmate.app.voice.VoiceLanguage
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/**
 * `find_on_route`: places on the way that add the least detour, presented as the same pick-one list
 * the rest of the assistant uses.
 *
 * The tool does three things and refuses to guess at any of them:
 *
 * 1. **Anchors.** The corridor is the current position (when the head unit has a fix) plus the
 *    route the assistant started. Waypoints are geocoded; the destination uses stored coordinates
 *    when finite, otherwise its label is geocoded as well. A label the geocoder cannot place
 *    fails the call instead of shrinking the corridor silently.
 * 2. **Search.** [PoiBackendResolver] picks the backend; the result says whether the detour is a
 *    geometric estimate or a traffic-aware measurement, and the label keeps that honesty.
 * 3. **Presentation.** The candidates go into [ChoiceSessionManager] — never into the model's
 *    context — and the tool returns only the count and the spoken labels. The pick comes back as a
 *    structured note on the next turn, and the model then calls `navigation_add_stop` with the
 *    chosen label. That is why a candidate's label is its *navigation query* ("Лукойл, Ленина 12"),
 *    not just its name.
 */
@Singleton
class PoiToolContributor @Inject @Suppress("LongParameterList") constructor(
    private val resolver: PoiBackendResolver,
    private val choices: ChoiceSessionManager,
    private val navigation: NavigationStateStore,
    private val geocoder: WeatherClient,
    @ApplicationContext private val context: Context,
    private val strings: AppStrings,
) : AgentToolContributor {

    override val key: String = "poi"

    /**
     * A detected background rule has no driver looking at the overlay: the list would be drawn over
     * whatever is on screen with nobody to tap it, and the pick would poison the next turn. Same
     * contract as `present_options`.
     */
    override val offeredInAutomation: Boolean = false

    override fun schemas(): List<JSONObject> = listOf(findOnRouteSchema())

    override fun supports(name: String): Boolean = name == TOOL_FIND_ON_ROUTE

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? =
        when (call.name) {
            TOOL_FIND_ON_ROUTE -> findOnRoute(args)
            else -> null
        }

    private suspend fun findOnRoute(args: JSONObject): String {
        val kind = PoiKinds.parse(args.optString("kind"))
            ?: return failure("unknown_kind", "I don't know such a place type: ${args.optString("kind")}")
        val route = navigation.current() ?: return failure("no_route", NO_ROUTE_MESSAGE)
        // The consumer of the pick (navigation_add_stop) refuses old routes; searching first would
        // spend money and a voice turn on an option that cannot be added.
        if (nowMs() - route.startedAtMs > NavigationStateStore.MAX_ROUTE_AGE_MS) {
            return failure("no_route", NO_ROUTE_MESSAGE)
        }
        val maxDetourMeters = (
            args.optDouble("max_detour_km", DEFAULT_DETOUR_KM)
                .takeIf { it.isFinite() && it > 0 }
                ?: DEFAULT_DETOUR_KM
            ) * 1_000.0
        val anchors = anchorsOf(route).getOrElse { error ->
            return failure("geocode_failed", error.message ?: "failed to determine the route")
        }
        val request = PoiSearchRequest(
            kind = kind,
            anchors = anchors,
            maxDetourMeters = maxDetourMeters.toInt().coerceIn(MIN_DETOUR_KM * 1_000, MAX_DETOUR_KM * 1_000),
        )
        return when (val result = resolver.search(request, voiceLanguage().code)) {
            is PoiSearchResult.Found -> present(kind, result)
            // The route exists (current() was non-null) but produced fewer than two points.
            PoiSearchResult.NoRoute -> failure("not_enough_points", NOT_ENOUGH_POINTS_MESSAGE)
            PoiSearchResult.NoCandidates -> failure(
                "nothing_on_route",
                "Did not find anything along the route within ${PoiPresentation.formatKm(request.maxDetourMeters)} detour." +
                    PoiPresentation.sampleCaveat(anchors),
            )
            PoiSearchResult.Unreachable -> failure("unreachable", UNREACHABLE_MESSAGE)
            is PoiSearchResult.Failed -> failure("search_failed", result.reason)
        }
    }

    private fun present(kind: PoiKind, result: PoiSearchResult.Found): String {
        val words = poiDisplayWords(strings)
        val options = PoiPresentation.options(result.ranked, result.basis, words)
        val presented = choices.present(
            kind = CHOICE_KIND,
            title = PoiPresentation.titleOf(kind, words),
            options = options,
        )
        return PoiPresentation.resultJson(
            options = options,
            basis = result.basis,
            shownOnScreen = presented.shownOnScreen,
            source = result.source,
            hours = PoiPresentation.hoursOf(result.ranked),
        )
    }

    /**
     * Current position first, then the stops in order, then the destination. Stored destination
     * coordinates avoid geocoding; a label-only route (for example a Home/Work shortcut) falls
     * back to the geocoder and fails honestly when it cannot resolve the label.
     */
    private suspend fun anchorsOf(route: NavigationStateStore.Route): Result<List<RouteAnchor>> {
        val out = ArrayList<RouteAnchor>()
        // A cached last-known fix from before a restart can be tens of kilometres old: an anchor
        // that far behind the car would drag the corridor over ground already driven.
        TrackingService.lastLocationFix?.takeIf { it.isLive }?.let {
            out += RouteAnchor(it.location.latitude, it.location.longitude)
        }
        for (stop in route.waypoints) {
            currentCoroutineContext().ensureActive()
            val point = geocode(stop)
                ?: return Result.failure(IOException("not found on the map: $stop"))
            out += RouteAnchor(point.lat, point.lon)
        }
        currentCoroutineContext().ensureActive()
        val storedLat = route.destinationLat?.takeIf { it.isFinite() }
        val storedLon = route.destinationLon?.takeIf { it.isFinite() }
        if (storedLat != null && storedLon != null) {
            out += RouteAnchor(storedLat, storedLon)
        } else {
            val point = geocode(route.destination)
                ?: return Result.failure(IOException("not found on the map: ${route.destination}"))
            out += RouteAnchor(point.lat, point.lon)
        }
        return Result.success(out)
    }

    private suspend fun geocode(name: String): WeatherClient.GeoPoint? =
        geocoder.geocode(name, voiceLanguage()).getOrNull()

    /** The assistant's configured language, the same source the five existing geocode sites use. */
    private fun voiceLanguage(): VoiceLanguage = runCatching {
        VoiceLanguage.fromCode(
            context.getSharedPreferences("voice", Context.MODE_PRIVATE)
                .getString(VoiceLanguage.PREF_KEY, null),
        )
    }.getOrDefault(VoiceLanguage.RU)

    private fun nowMs(): Long = System.currentTimeMillis()

    private fun failure(status: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("status", status)
        .put("message", message)
        .put("hint", ToolResultContract.hintForStatus(status))
        .toString()

    companion object {
        const val TOOL_FIND_ON_ROUTE = "find_on_route"

        /** The session kind the pick comes back as; the orchestrator's note names it. */
        const val CHOICE_KIND = "poi"

        private const val DEFAULT_DETOUR_KM = 4.0
        private const val MIN_DETOUR_KM = 1
        private const val MAX_DETOUR_KM = 15
        private const val NO_ROUTE_MESSAGE = "Route not started — name the final destination first."
        private const val NOT_ENOUGH_POINTS_MESSAGE =
            "Not enough location data — cannot build an on-route search."
        private const val UNREACHABLE_MESSAGE =
            "There is no drivable route to the found places."
    }
}
