package com.bydmate.app.agent.cards

/**
 * Ephemeral rich information shown beneath the assistant dialog.
 *
 * A card is presentation only: it is never added to LLM history, never replaces or gates speech,
 * and is discarded by the overlay when its [ttlMs] expires or the user closes it. Tools emit cards
 * through [CardPresenter] after their normal tool result was built, so the model-visible JSON stays
 * unchanged.
 *
 * [cardId] identifies one emission (a new emission gets a new id and restarts the countdown ring);
 * [actions] are the context-aware buttons rendered on the card.
 */
sealed interface AssistantCard {
    val cardId: String
    val ttlMs: Long
    val actions: List<CardAction>

    /** Current conditions plus a short daily forecast for a named location or the car position. */
    data class Weather(
        override val cardId: String,
        override val ttlMs: Long = AssistantCard.CARD_TTL_MS,
        val location: String?,
        val tempC: Int,
        val feelsC: Int?,
        val summary: String,
        val windMs: Int?,
        val humidityPct: Int?,
        val days: List<Day>,
        override val actions: List<CardAction> = emptyList(),
    ) : AssistantCard {
        data class Day(
            val date: String,
            val minC: Int,
            val maxC: Int,
            val summary: String,
            val precipPct: Int?,
        )
    }

    /** Place details with optional opening hours, travel time and route actions. */
    data class Place(
        override val cardId: String,
        override val ttlMs: Long = AssistantCard.CARD_TTL_MS,
        val name: String,
        val address: String?,
        val hours: String?,
        val travelSeconds: Int?,
        val travelMeters: Int?,
        val travelBasis: TravelBasis?,
        val source: String,
        /** The destination string the navigation actions pass to the nav tools. */
        val destination: String,
        override val actions: List<CardAction>,
    ) : AssistantCard

    companion object {
        /** Info-card lifetime; matches the existing overlay notification auto-dismiss window. */
        const val CARD_TTL_MS = 15_000L
    }
}

/** How the travel figure for a place was obtained; wire names match the tool result JSON. */
enum class TravelBasis(val wire: String) {
    TRAFFIC_AWARE("traffic_aware"),
    ESTIMATE("estimate"),
    DISTANCE_UNKNOWN("distance_unknown"),
}

/**
 * One context-aware card button. The set is closed on purpose: [CardActionExecutor] maps each
 * subtype to exactly one allow-listed nav tool, so a card can never dispatch an arbitrary tool.
 */
sealed interface CardAction {
    val destination: String

    data class StartRoute(override val destination: String) : CardAction

    data class AddStop(override val destination: String) : CardAction
}

/** Values a place-details result contributes to an [AssistantCard.Place]; nullable fields stay null and the renderer omits them. */
data class PlaceCardData(
    val name: String,
    val address: String? = null,
    val hours: String? = null,
    val travelSeconds: Int? = null,
    val travelMeters: Int? = null,
    val travelBasis: TravelBasis? = null,
    val source: String = "",
    val destination: String,
)
