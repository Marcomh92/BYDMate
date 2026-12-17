package com.bydmate.app.agent.poi

import com.bydmate.app.agent.cards.CardDisposition
import com.bydmate.app.agent.choice.ChoiceOption
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns a ranked POI result into what the driver sees and what the model reads.
 *
 * The model receives labels and optional today's opening hours only — never a coordinate, a
 * distance or a duration — so it cannot quote a number that no measurement produced. The detour
 * detail exists for the overlay rows, and the hint is worded per case: with the list on screen the
 * model must ask, without a screen it must enumerate. Both wordings are deliberately free of numbers.
 *
 * The source field names the provider that answered (`google`, `osm`, `brave`); null keeps the
 * legacy derivation from [DetourBasis] so older callers and their tests stay unchanged. Labels
 * and opening hours are returned in full; the overlay ellipsizes long rows visually.
 */
internal object PoiPresentation {

    /**
     * Options in rank order; one option per distinct label, because a duplicate label makes both
     * the tap list and the voice parser's label match ambiguous. Labels and [hoursOf] stay raw for
     * the model, while [detail] uses the localized [words] for the overlay.
     */
    fun options(
        ranked: List<RankedPoi>,
        basis: DetourBasis,
        words: PoiDisplayWords,
    ): List<ChoiceOption> =
        ranked.distinctBy { labelOf(it) }.mapIndexed { index, poi ->
            val hours = todayHoursOf(poi)
            val detour = words.detourDetail(poi, basis)
            val detail = if (hours != null) {
                "${words.todayDetail(hours)} · $detour"
            } else {
                detour
            }
            ChoiceOption(
                id = "p" + (index + 1),
                // The label is the navigation query: name plus, when known, the address that makes
                // it unique in Maps. It is also what the model reads aloud.
                label = labelOf(poi),
                // Hours come first so the single-line overlay detail does not ellipsize them away.
                detail = detail,
            )
        }

    /** Opening hours aligned with [options]' labels; one entry per option, null where none was given. */
    fun hoursOf(ranked: List<RankedPoi>): List<String?> =
        ranked.distinctBy { labelOf(it) }.map { todayHoursOf(it) }

    /** The tool result: status, surface disposition, labels, source, optional hours and a hint the model must not contradict. */
    fun resultJson(
        options: List<ChoiceOption>,
        basis: DetourBasis,
        shownOnScreen: Boolean,
        source: String? = null,
        hours: List<String?> = emptyList(),
    ): String {
        // Legacy derivation when the caller only passes a DetourBasis.
        val derivedSource = source?.takeIf { it.isNotBlank() }
            ?: if (basis == DetourBasis.TRAFFIC_AWARE) "google" else "osm"
        val alignedHours = List(options.size) { hours.getOrNull(it) }
        val result = JSONObject()
            .put("ok", true)
            .put("status", if (shownOnScreen) "awaiting_selection" else "spoken_only")
            .put(
                "surface",
                if (shownOnScreen) CardDisposition.SHOWN.wire else CardDisposition.UNAVAILABLE.wire,
            )
            .put("source", derivedSource)
            .put("options", JSONArray(options.map { it.label }))
        if (alignedHours.any { !it.isNullOrBlank() }) {
            val out = JSONArray()
            alignedHours.forEach { value -> out.put(value ?: JSONObject.NULL) }
            result.put("hours", out)
        }
        return result
            .put("hint", if (shownOnScreen) HINT_ON_SCREEN else HINT_SPOKEN)
            .toString()
    }

    /** Choice overlay title for [kind] from [words]; every [PoiKind] must have an entry. */
    fun titleOf(kind: PoiKind, words: PoiDisplayWords): String = words.titles.getValue(kind)

    /**
     * The backends answer from a bounded sample (Overpass `out center 150`, Places `pageSize` ≤ 20,
     * Brave center+radius results), so a long route's corridor is not fully covered. Saying so
     * keeps a no-result answer honest.
     */
    fun sampleCaveat(anchors: List<RouteAnchor>): String {
        if (anchors.size < 2) return ""
        val latSpan = anchors.maxOf { it.lat } - anchors.minOf { it.lat }
        val lonSpan = anchors.maxOf { it.lon } - anchors.minOf { it.lon }
        val spanKm = maxOf(latSpan, lonSpan) * KM_PER_DEGREE
        return if (spanKm > WIDE_CORRIDOR_KM) " The route is long — this is a sample, not a full list." else ""
    }

    fun formatKm(meters: Int): String =
        if (meters < 1_000) "$meters м" else String.format(Locale.getDefault(), "%.1f км", meters / 1_000.0)

    private fun labelOf(poi: RankedPoi): String =
        poi.candidate.address?.let { "${poi.candidate.name}, $it" } ?: poi.candidate.name

    private fun todayHoursOf(poi: RankedPoi): String? =
        poi.candidate.openingHours?.trim()?.takeIf { it.isNotEmpty() }

    private const val WIDE_CORRIDOR_KM = 200.0
    private const val KM_PER_DEGREE = 111.0
    private const val HINT_ON_SCREEN = "Ask which option to choose — the list is already on screen."
    private const val HINT_SPOKEN =
        "Screen unavailable: list the options by number and ask which to choose."
}
