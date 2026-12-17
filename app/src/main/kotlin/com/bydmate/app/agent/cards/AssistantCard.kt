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
        /** Backend-returned phone shown on the card; null hides the phone line and Call action. */
        val phone: String? = null,
    ) : AssistantCard

    /**
     * Phone-book contact with every stored phone (each row individually callable), the optional
     * profile photo and only the populated detail sections. The renderer omits empty sections and
     * shows no placeholder photo; all card data stays side-channel and never enters history.
     */
    data class Contact(
        override val cardId: String,
        override val ttlMs: Long = AssistantCard.CARD_TTL_MS,
        val name: String,
        val photoUri: String?,
        val phones: List<Phone>,
        val addresses: List<String>,
        val emails: List<String>,
        val note: String?,
        override val actions: List<CardAction>,
    ) : AssistantCard {
        /**
         * One stored contact phone row: its display type [label] when known, the full [number]
         * and the per-number [action] backed by an opaque verified-contact ref (null when no ref
         * was issued).
         */
        data class Phone(
            val label: String?,
            val number: String,
            val action: CardAction.CallContact?,
        )
    }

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
 * One context-aware card button. The set is closed on purpose: [CardActionExecutor] maps the
 * route/stop subtypes to exactly one allow-listed nav tool and [Call]/[CallContact] to the
 * verified-phone callers, so a card can never dispatch an arbitrary tool or carry a
 * model-supplied number.
 */
sealed interface CardAction {
    data class StartRoute(val destination: String) : CardAction

    data class AddStop(val destination: String) : CardAction

    /** Dials the backend-verified phone behind the opaque ref issued when the card was built. */
    data class Call(val placeRef: String) : CardAction

    /**
     * Dials the backend-verified contact phone at 1-based [phoneIndex] (the card's displayed
     * phone row) behind the opaque [contactRef] issued when the Contact card was built.
     */
    data class CallContact(val contactRef: String, val phoneIndex: Int) : CardAction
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
    /** Backend-verified phone shown on the card; never a model-supplied argument. */
    val phone: String? = null,
)

/**
 * One phone row contributed to a Contact card: the localized display [label] when the phone has
 * a type name, the full [number] and the opaque per-number [callAction] (null when no call ref
 * was issued).
 */
data class ContactCardPhone(
    val label: String?,
    val number: String,
    val callAction: CardAction.CallContact? = null,
)

/**
 * Values a phone-book lookup contributes to an [AssistantCard.Contact], built on-device from
 * `ContactsProvider.details`. Empty detail lists and a null [note]/[photoUri] are omitted by the
 * renderer instead of shown as placeholders; phone labels are already localized display labels.
 */
data class ContactCardData(
    val name: String,
    val photoUri: String? = null,
    val phones: List<ContactCardPhone> = emptyList(),
    val addresses: List<String> = emptyList(),
    val emails: List<String> = emptyList(),
    val note: String? = null,
)
