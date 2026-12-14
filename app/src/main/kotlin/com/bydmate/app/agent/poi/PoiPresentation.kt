package com.bydmate.app.agent.poi

import com.bydmate.app.agent.choice.ChoiceOption
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns a ranked POI result into what the driver sees and what the model reads.
 *
 * The model receives labels only — never a coordinate, a distance or a duration — so it cannot
 * quote a number that no measurement produced. The detour detail exists for the overlay rows, and
 * the hint is worded per case: with the list on screen the model must ask, without a screen it
 * must enumerate. Both wordings are deliberately free of numbers.
 */
internal object PoiPresentation {

    /** Options in rank order; one option per distinct label, because a duplicate label makes both
     *  the tap list and the voice parser's label match ambiguous. */
    fun options(ranked: List<RankedPoi>, basis: DetourBasis): List<ChoiceOption> =
        ranked.distinctBy { labelOf(it) }.mapIndexed { index, poi ->
            ChoiceOption(
                id = "p" + (index + 1),
                // The label is the navigation query: name plus, when known, the address that makes
                // it unique in Maps. It is also what the model reads aloud.
                label = labelOf(poi),
                detail = detourDetail(poi, basis),
            )
        }

    /** The tool result: status, labels, source and a hint the model must not contradict. */
    fun resultJson(options: List<ChoiceOption>, basis: DetourBasis, shownOnScreen: Boolean): String =
        JSONObject()
            .put("ok", true)
            .put("status", if (shownOnScreen) "awaiting_selection" else "spoken_only")
            .put("source", if (basis == DetourBasis.TRAFFIC_AWARE) "google" else "osm")
            .put("options", JSONArray(options.map { it.label }))
            .put("hint", if (shownOnScreen) HINT_ON_SCREEN else HINT_SPOKEN)
            .toString()

    fun titleOf(kind: PoiKind): String = when (kind) {
        PoiKind.FUEL -> "Заправки по пути"
        PoiKind.CHARGING -> "Зарядки по пути"
        PoiKind.FOOD -> "Еда по пути"
        PoiKind.COFFEE -> "Кофе по пути"
        PoiKind.PARKING -> "Парковки по пути"
        PoiKind.PHARMACY -> "Аптеки по пути"
        PoiKind.TOILET -> "Туалеты по пути"
        PoiKind.SUPERMARKET -> "Магазины по пути"
    }

    /**
     * The backends answer from a bounded sample (Overpass `out center 150`, Places `pageSize` ≤ 20),
     * so a long route's corridor is not fully covered. Saying so keeps "не нашёл" honest.
     */
    fun sampleCaveat(anchors: List<RouteAnchor>): String {
        if (anchors.size < 2) return ""
        val latSpan = anchors.maxOf { it.lat } - anchors.minOf { it.lat }
        val lonSpan = anchors.maxOf { it.lon } - anchors.minOf { it.lon }
        val spanKm = maxOf(latSpan, lonSpan) * KM_PER_DEGREE
        return if (spanKm > WIDE_CORRIDOR_KM) " Маршрут длинный — это выборка, не полный список." else ""
    }

    fun formatKm(meters: Int): String =
        if (meters < 1_000) "$meters м" else String.format(Locale.getDefault(), "%.1f км", meters / 1_000.0)

    /** Surrogate-safe clip; the label is what the model reads, so it must not end in half a pair. */
    fun clip(value: String, max: Int): String {
        if (value.length <= max) return value
        var end = max - 1
        if (end > 0 && Character.isHighSurrogate(value[end - 1])) end--
        return value.take(end) + "…"
    }

    private fun labelOf(poi: RankedPoi): String = clip(
        poi.candidate.address?.let { "${poi.candidate.name}, $it" } ?: poi.candidate.name,
        MAX_LABEL,
    )

    private fun detourDetail(poi: RankedPoi, basis: DetourBasis): String = when {
        basis == DetourBasis.TRAFFIC_AWARE && poi.detourSeconds != null ->
            "крюк ${formatMinutes(poi.detourSeconds)}"
        else -> "крюк ${formatKm(poi.detourMeters)} (оценка)"
    }

    private fun formatMinutes(seconds: Int): String {
        if (seconds < MINUTE_SECONDS) return "меньше минуты"
        val minutes = (seconds / MINUTE_SECONDS).coerceAtLeast(1)
        return "$minutes мин"
    }

    /** 40 characters keeps five labels plus the hint inside the 400-character result budget. */
    private const val MAX_LABEL = 40
    private const val MINUTE_SECONDS = 60
    private const val WIDE_CORRIDOR_KM = 200.0
    private const val KM_PER_DEGREE = 111.0
    private const val HINT_ON_SCREEN = "Спроси, какой вариант выбрать — список уже на экране."
    private const val HINT_SPOKEN =
        "Экран недоступен: перечисли варианты по номерам и спроси, какой выбрать."
}
