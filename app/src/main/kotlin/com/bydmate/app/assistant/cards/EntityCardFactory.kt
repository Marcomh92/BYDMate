package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.RouteStatusPort
import java.util.Locale
import kotlin.math.floor
import kotlinx.coroutines.CancellationException

/** A [RouteStatusPort] that reports no active route; the default until P1-U5 injects the real port. */
object NoActiveRoutePort : RouteStatusPort {
    override suspend fun current(): RouteStatusOutcome = RouteStatusOutcome.None
}

/**
 * Builds the raw harness entity cards and list rows from entities (Section 4.11).
 *
 * Entity names, addresses and other entity text are shown as given; template labels come from
 * [text]. The factory does not enforce the glance limits: [CardValidator] normalizes every card
 * before it is staged or shown, so long entity-card text (title, lines, button labels) is
 * ellipsized there; list-row entity text is shown as given and visually ellipsized by the renderer.
 */
class EntityCardFactory(
    /** The template text provider; P1-U5/P2-U3 inject the resource-backed implementation. */
    val text: CardTextProvider = EnglishCardText,
    /**
     * The active route's status: decides whether place and charger cards carry the Add stop
     * button, and supplies the route card content for `show_card{ref:"route"}`.
     */
    val routes: RouteStatusPort = NoActiveRoutePort,
) {
    /**
     * Builds the raw entity card for [entity], or null for an address, which has no entity card
     * (the card tools accept a place, charger, contact, weather or the active route).
     */
    suspend fun card(id: String, entity: Entity): EntityCard? = when (entity) {
        is Entity.Place -> placeCard(id, entity, routeActive = isRouteActive())
        is Entity.Contact -> contactCard(id, entity)
        is Entity.Weather -> weatherCard(id, entity)
        is Entity.Address -> null
    }

    /**
     * Builds the raw route entity card from [route] with the resolved non-blank [title]; the route
     * card has no buttons.
     */
    fun routeCard(id: String, route: ActiveRoute, title: String): EntityCard {
        val lines = routeLines(route, text)
        return EntityCard(
            id = id,
            subject = EntityCardSubject.ROUTE,
            ref = EntityRef.ROUTE,
            title = title,
            primaryLine = lines.firstOrNull(),
            secondaryLines = lines.drop(1).take(CardValidator.MAX_SECONDARY_LINES),
        )
    }

    /**
     * Builds the harness battery info card: charge percent and range tiles when known, plus a
     * "Find charger" button whose say text starts a charger search. Text comes from [text].
     */
    fun batteryCard(id: String, chargePercent: String?, rangeKm: String?): InfoCard {
        val metrics = buildList {
            chargePercent?.trim()?.takeIf { it.isNotEmpty() }?.let { charge ->
                add(InfoMetric(label = text.batteryChargeLabel(), value = charge, unit = text.batteryChargeUnit()))
            }
            rangeKm?.trim()?.takeIf { it.isNotEmpty() }?.let { range ->
                add(InfoMetric(label = text.batteryRangeLabel(), value = range, unit = text.batteryRangeUnit()))
            }
        }
        return InfoCard(
            id = id,
            title = text.batteryCardTitle(),
            metrics = metrics,
            buttons = listOf(
                InfoCardButton(
                    label = text.batteryFindChargerButton(),
                    say = text.batteryFindChargerSay(),
                ),
            ),
        )
    }

    /**
     * Builds the list-card row for [entity] at 1-based [ordinal]: a place or charger row carries
     * `distance · open status`, a contact row its number labels, an address row its formatted
     * address and a weather row its title and primary line.
     */
    fun listRow(ordinal: Int, entity: Entity): ListCardRow = when (entity) {
        is Entity.Place -> ListCardRow.Ref(ordinal, entity.ref, entity.name, placeSecondary(entity, text))
        is Entity.Contact -> ListCardRow.Ref(ordinal, entity.ref, entity.name, contactSecondary(entity))
        is Entity.Address -> ListCardRow.Ref(ordinal, entity.ref, entity.formatted)
        is Entity.Weather -> ListCardRow.Ref(
            ordinal,
            entity.ref,
            text.weatherTitle(entity.location.trim()),
            weatherLines(entity, text).first(),
        )
    }

    private suspend fun placeCard(id: String, place: Entity.Place, routeActive: Boolean): EntityCard {
        val buttons = buildList {
            add(EntityCardButton(text.navigateButton(), CardAction.Navigate(place.ref), primary = true))
            if (dialableNumber(place.phone) != null) {
                add(EntityCardButton(text.callButton(null), CardAction.Call(place.ref)))
            }
            if (routeActive) {
                add(EntityCardButton(text.addStopButton(), CardAction.Navigate(place.ref, addStop = true)))
            }
        }
        val lines = if (place.isCharger) chargerLines(place, text) else placeLines(place, text)
        return EntityCard(
            id = id,
            subject = if (place.isCharger) EntityCardSubject.CHARGER else EntityCardSubject.PLACE,
            ref = place.ref,
            title = place.name,
            primaryLine = lines.firstOrNull(),
            secondaryLines = lines.drop(1).take(CardValidator.MAX_SECONDARY_LINES),
            buttons = buttons,
        )
    }

    private fun contactCard(id: String, contact: Entity.Contact): EntityCard {
        val buttons = buildList {
            contact.numbers.take(MAX_CONTACT_CALL_BUTTONS).forEachIndexed { position, number ->
                val callNumber = CallNumber(index = position + 1, label = number.label?.trim()?.takeIf { it.isNotEmpty() })
                add(EntityCardButton(text.callButton(number.label), CardAction.Call(contact.ref, callNumber)))
            }
            if (contact.addresses.any { it.isNotBlank() }) {
                add(EntityCardButton(text.navigateButton(), CardAction.Navigate(contact.ref)))
            }
        }
        return EntityCard(
            id = id,
            subject = EntityCardSubject.CONTACT,
            ref = contact.ref,
            title = contact.name,
            primaryLine = contact.addresses.firstOrNull { it.isNotBlank() },
            buttons = buttons,
        )
    }

    private fun weatherCard(id: String, weather: Entity.Weather): EntityCard {
        val lines = weatherLines(weather, text)
        return EntityCard(
            id = id,
            subject = EntityCardSubject.WEATHER,
            ref = weather.ref,
            title = text.weatherTitle(weather.location.trim()),
            primaryLine = lines.firstOrNull(),
            secondaryLines = lines.drop(1).take(CardValidator.MAX_SECONDARY_LINES),
        )
    }

    @Suppress("TooGenericExceptionCaught") // a failing route port must never hide a place card
    private suspend fun isRouteActive(): Boolean = try {
        routes.current() is RouteStatusOutcome.Active
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ignored: Exception) {
        false
    }
}

private const val MAX_CONTACT_CALL_BUTTONS = 3
private const val PART_SEPARATOR = " · "

private fun placeLines(place: Entity.Place, text: CardTextProvider): List<String> {
    val address = place.address?.trim()?.takeIf { it.isNotEmpty() }
    val status = openStatus(place, text)
    val distance = distanceAndTravel(place, text)
    // Shown only when dialable, the same rule as the Call button; the entity's text is shown as
    // given. The phone then takes one of the two secondary lines CardValidator allows, so open
    // status and distance share the other instead of making a third.
    val phone = place.phone?.trim()?.takeIf { dialableNumber(it) != null }
        ?: return listOfNotNull(address, status, distance)
    return listOfNotNull(address, phone, joinParts(listOf(status, distance)))
}

private fun chargerLines(place: Entity.Place, text: CardTextProvider): List<String> = listOfNotNull(
    place.address?.trim()?.takeIf { it.isNotEmpty() },
    joinParts(
        listOf(
            place.chargerPowerKw?.let { text.chargerPower(formatDecimal(it)) },
            place.freeConnectors?.let { text.freeConnectors(it.toString()) },
        ),
    ),
    distanceAndTravel(place, text),
)

private fun distanceAndTravel(place: Entity.Place, text: CardTextProvider): String? = joinParts(
    listOf(
        place.distanceKm?.let { text.distance(formatDecimal(it)) },
        place.travelMin?.let { text.travelTime(it.toString()) },
    ),
)

private fun placeSecondary(place: Entity.Place, text: CardTextProvider): String? = joinParts(
    listOf(
        place.distanceKm?.let { text.distance(formatDecimal(it)) },
        openStatus(place, text),
    ),
)

private fun contactSecondary(contact: Entity.Contact): String? = joinParts(
    contact.numbers.map { it.label?.trim()?.takeIf { label -> label.isNotEmpty() } },
)

private fun openStatus(place: Entity.Place, text: CardTextProvider): String? = when (place.openNow) {
    true -> place.closesAt?.takeIf { it.isNotBlank() }?.let { text.openUntil(it) } ?: text.openNow()
    false -> place.opensAt?.takeIf { it.isNotBlank() }?.let { text.opensAt(it) } ?: text.closed()
    null -> null
}

private fun weatherLines(weather: Entity.Weather, text: CardTextProvider): List<String> = listOfNotNull(
    text.weatherPrimary(formatDecimal(weather.now.tempC), weather.now.text.trim()),
    weather.now.feelsC?.let { text.feelsLike(formatDecimal(it)) },
    weather.now.windMs?.let { text.wind(formatDecimal(it)) },
    weather.now.precipChancePct?.let { text.rainChance(it.toString()) },
    weather.now.humidityPct?.let { text.humidity(it.toString()) },
)

private fun routeLines(route: ActiveRoute, text: CardTextProvider): List<String> = listOfNotNull(
    joinParts(
        listOf(
            route.remainingMin?.let { text.travelTime(it.toString()) },
            route.remainingKm?.let { text.distance(formatDecimal(it)) },
        ),
    ),
    route.nextManeuver?.trim()?.takeIf { it.isNotEmpty() }?.let { text.nextManeuver(it) },
    route.eta?.trim()?.takeIf { it.isNotEmpty() }?.let { text.eta(it) },
    route.stops.map { it.trim() }
        .filter { it.isNotEmpty() }
        .takeIf { it.isNotEmpty() }
        ?.let { text.stops(it.joinToString(", ")) },
    route.arrivalBatteryPct?.let { text.arrivalBattery(it.toString()) },
)

private fun joinParts(parts: List<String?>): String? {
    val present = parts.filterNot { it.isNullOrBlank() }
    return present.takeIf { it.isNotEmpty() }?.joinToString(PART_SEPARATOR)
}

private fun formatDecimal(value: Double): String {
    if (value == floor(value)) return value.toLong().toString()
    return String.format(Locale.ROOT, "%.1f", value)
}
