package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ProjectedEvent
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.RouteStatusPort
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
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
 * Card text comes from the entity and template labels from [text]. The Section 4.12 event,
 * reminder, message and call-log card lines pass through [ContextSanitizer] (control and format
 * characters stripped, one line, titles capped at 60 and names at 40); the v2 place, contact,
 * weather and route cards are unchanged. The factory does not enforce the glance limits:
 * [CardValidator] normalizes every card before it is staged or shown, so long entity-card text
 * (title, lines, button labels) is ellipsized there; list-row entity text is visually
 * ellipsized by the renderer.
 */
@Suppress("TooManyFunctions") // one card and one row builder per entity kind (Section 4.12)
class EntityCardFactory(
    /** The template text provider; P1-U5/P2-U3 inject the resource-backed implementation. */
    val text: CardTextProvider = EnglishCardText,
    /**
     * The active route's status: decides whether place and charger cards carry the Add stop
     * button, and supplies the route card content for `show_card{ref:"route"}`.
     */
    val routes: RouteStatusPort = NoActiveRoutePort,
    /**
     * Phone-aligned calendar zone supplier (D-4, CAL-16): every clock and date on a card is
     * formatted in this zone. Production passes [PhoneTimeSource.calendarZone]; the default is
     * read per call for direct constructions, never frozen at class load.
     */
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    /**
     * Detail level of [Entity.Event]'s calendar (D-13): card titles, places, leave lines and
     * call buttons consume the one [CalendarEventProjection]. Defaults to full for direct
     * constructions; production resolves the configured detail level.
     */
    private val eventDetail: (Entity.Event) -> CalendarDetailLevel = { CalendarDetailLevel.FULL },
) {
    /**
     * Builds the raw entity card for [entity], or null for an address and a message thread (a
     * thread uses [messageCard], an info card). Calendar events and reminders have entity cards
     * (Section 4.12); a listed reminder uses the `fired = false` variant of [reminderCard].
     */
    suspend fun card(id: String, entity: Entity): EntityCard? = when (entity) {
        is Entity.Place -> placeCard(id, entity, routeActive = isRouteActive())
        is Entity.Contact -> contactCard(id, entity)
        is Entity.Weather -> weatherCard(id, entity)
        is Entity.Address -> null
        is Entity.Event -> eventCard(id, entity)
        is Entity.Reminder -> reminderCard(id, entity, fired = false)
        is Entity.Thread -> null
    }

    /**
     * Builds the Section 4.12 event card for [event]: the title (`Busy` at the `busy` detail
     * level); `Tue 22 Dec · 09:30–10:00` (or `· all day`, dated in UTC per LP.8); the place or
     * `Online`; `Leave 09:05 · 24 min` when known. At `busy` only the title and time are shown:
     * no place, leave line or buttons (D-13). Otherwise the buttons are Navigate when the event
     * has coordinates and is not online, and `Call <name>` for the organizer, or else the first
     * attendee with a number (a call tap satisfies AV-04 (c)). The title, place and button name
     * are sanitized through [ContextSanitizer].
     */
    fun eventCard(id: String, event: Entity.Event): EntityCard {
        val projected = projectEvent(event)
        val day = formatDay(event.startMs, allDay = event.allDay)
        val primary = if (event.allDay) {
            text.eventAllDayLine(day)
        } else {
            text.eventWhenLine(day, eventTimeRange(event))
        }
        val place = if (projected.isBusyOnly) null else eventPlace(projected)
        val leave = if (projected.isBusyOnly) null else eventLeaveLine(event)
        return EntityCard(
            id = id,
            subject = EntityCardSubject.EVENT,
            ref = event.ref,
            title = eventTitle(projected),
            primaryLine = primary,
            secondaryLines = listOfNotNull(place, leave).take(CardValidator.MAX_SECONDARY_LINES),
            buttons = eventButtons(event, projected),
        )
    }

    /** The sanitized title, or the app-language busy label when the detail level hides it. */
    private fun eventTitle(projected: ProjectedEvent): String =
        ContextSanitizer.title(projected.title ?: text.busyLabel())

    /** The projected place line: `Online` or the sanitized location; null at `busy` (D-13). */
    private fun eventPlace(projected: ProjectedEvent): String? = when {
        projected.isBusyOnly -> null
        projected.online -> text.onlineLabel()
        else -> projected.location?.let { ContextSanitizer.name(it).takeIf { name -> name.isNotEmpty() } }
    }

    /** The one projection of [event] at its calendar's detail level in the phone zone (D-13). */
    private fun projectEvent(event: Entity.Event): ProjectedEvent =
        CalendarEventProjection.project(event, eventDetail(event), zone())

    /**
     * Builds the Section 4.12 reminder card: the `Reminder` title, the reminder [reminder] text
     * and its trigger line (`Arriving home`, `Today 17:00 · phone calendar`), both sanitized
     * through [ContextSanitizer]. A [fired] reminder offers [Done] and [Later]; a listed one
     * offers [Delete].
     */
    fun reminderCard(id: String, reminder: Entity.Reminder, fired: Boolean): EntityCard {
        fun action(kind: ReminderAction) = CardAction.Reminder(reminder.ref, kind, reminder.rowId)
        val buttons = if (fired) {
            listOf(
                EntityCardButton(text.reminderDoneButton(), action(ReminderAction.DONE), primary = true),
                EntityCardButton(text.reminderLaterButton(), action(ReminderAction.LATER)),
            )
        } else {
            listOf(EntityCardButton(text.reminderDeleteButton(), action(ReminderAction.CANCEL)))
        }
        return EntityCard(
            id = id,
            subject = EntityCardSubject.REMINDER,
            ref = reminder.ref,
            title = text.reminderTitle(),
            primaryLine = ContextSanitizer.title(reminder.text).takeIf { it.isNotEmpty() },
            secondaryLines = listOfNotNull(reminderTriggerLine(reminder)).take(CardValidator.MAX_SECONDARY_LINES),
            buttons = buttons,
        )
    }

    /**
     * Builds the Section 4.12 message card for [thread]: the sanitized sender (or group title),
     * the app, the new-message count and last time in the `New` row (`2 · 14:05`), with a Play
     * say-button and a Reply say-button (`Reply to Anna`).
     */
    fun messageCard(id: String, thread: Entity.Thread): InfoCard {
        val sender = ContextSanitizer.name(thread.sender.ifBlank { thread.groupTitle.orEmpty() })
        val time = thread.lastAtMs?.let { formatTime(it) }
        val count = thread.unreadCount.coerceAtLeast(thread.messages.size)
        val newValue = listOfNotNull(count.takeIf { it > 0 }?.toString(), time).joinToString(PART_SEPARATOR)
        val rows = buildList {
            ContextSanitizer.name(thread.app).takeIf { it.isNotEmpty() }?.let { add(InfoRow(text.messageAppLabel(), it)) }
            newValue.takeIf { it.isNotEmpty() }?.let { add(InfoRow(text.messageNewLabel(), it)) }
        }
        return InfoCard(
            id = id,
            title = sender.ifBlank { text.messagesTitle() },
            rows = rows.take(CardValidator.MAX_INFO_ROWS),
            buttons = listOf(
                InfoCardButton(text.messagePlayButton(), text.messagePlaySay(sender)),
                InfoCardButton(text.messageReplyButton(), text.messageReplySay(sender)),
            ),
        )
    }

    /**
     * Builds a Section 4.12 call-log list row: the sanitized [name] over `Missed · 14:05 · ×2`
     * (the type label from [type] `missed`/`incoming`/`outgoing`, any other type sanitized, the
     * time and the grouped [count] when above one). Tapping it sends a pick with [ref], which
     * leads to the contact card.
     */
    @Suppress("LongParameterList") // one positional field per Section 4.12 call-log row
    fun callLogRow(
        ordinal: Int,
        ref: EntityRef,
        name: String,
        type: String,
        at: String,
        count: Int = 1,
    ): ListCardRow.Ref {
        val typeLabel = when (type.trim().lowercase(Locale.ROOT)) {
            "missed" -> text.callTypeMissed()
            "incoming" -> text.callTypeIncoming()
            "outgoing" -> text.callTypeOutgoing()
            else -> ContextSanitizer.name(type).takeIf { it.isNotEmpty() }
        }
        val secondary = joinParts(
            listOf(
                typeLabel,
                ContextSanitizer.name(at).takeIf { it.isNotEmpty() },
                count.takeIf { it > 1 }?.let { text.callCount(it) },
            ),
        )
        return ListCardRow.Ref(ordinal, ref, ContextSanitizer.name(name), secondary)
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
     * address, a weather row its title and primary line, an event row `09:30 Dentist` over
     * `Zijlweg, Haarlem · leave 09:05` (only the title and time at `busy`), a reminder row its
     * text over the trigger line and a message thread row `Anna · WhatsApp` over
     * `2 new · 14:05` (Section 4.12). The event, reminder and message rows are sanitized
     * through [ContextSanitizer]. [showDay] puts the day before an event row's time
     * (`Tue 22 Dec 09:30 Dentist`); pass [spansDays] of the whole list.
     */
    fun listRow(ordinal: Int, entity: Entity, showDay: Boolean = false): ListCardRow = when (entity) {
        is Entity.Place -> ListCardRow.Ref(ordinal, entity.ref, entity.name, placeSecondary(entity, text))
        is Entity.Contact -> ListCardRow.Ref(ordinal, entity.ref, entity.name, contactSecondary(entity))
        is Entity.Address -> ListCardRow.Ref(ordinal, entity.ref, entity.formatted)
        is Entity.Weather -> ListCardRow.Ref(
            ordinal,
            entity.ref,
            text.weatherTitle(entity.location.trim()),
            weatherLines(entity, text).first(),
        )
        is Entity.Event -> eventRow(ordinal, entity, showDay)
        is Entity.Reminder -> ListCardRow.Ref(ordinal, entity.ref, ContextSanitizer.title(entity.text), reminderTriggerLine(entity))
        is Entity.Thread -> ListCardRow.Ref(
            ordinal,
            entity.ref,
            text.messageRowName(ContextSanitizer.name(entity.sender), ContextSanitizer.name(entity.app)),
            threadRowSecondary(entity),
        )
    }

    /** True when the events among [entities] don't all start on the same day. */
    fun spansDays(entities: List<Entity>): Boolean = entities
        .filterIsInstance<Entity.Event>()
        .map { formatDay(it.startMs, allDay = it.allDay) }
        .distinct()
        .size > 1

    private fun eventRow(ordinal: Int, event: Entity.Event, showDay: Boolean): ListCardRow.Ref {
        val projected = projectEvent(event)
        val title = eventTitle(projected)
        val day = if (showDay) formatDay(event.startMs, allDay = event.allDay) else null
        val time = if (event.allDay) null else formatTime(event.startMs)
        val moment = listOfNotNull(day, time).joinToString(" ")
        val name = if (moment.isEmpty()) title else text.eventRowName(moment, title)
        val place = if (projected.isBusyOnly) null else eventPlace(projected)
        val leave = if (projected.isBusyOnly) null else event.leaveByMs?.let { text.leaveShort(formatTime(it)) }
        return ListCardRow.Ref(ordinal, event.ref, name, joinParts(listOf(place, leave)))
    }

    private fun threadRowSecondary(thread: Entity.Thread): String? {
        val count = thread.unreadCount.coerceAtLeast(thread.messages.size)
        val time = thread.lastAtMs?.let { formatTime(it) }.orEmpty()
        return if (count > 0) text.messageRowSecondary(count, time) else time.takeIf { it.isNotEmpty() }
    }

    private fun eventTimeRange(event: Entity.Event): String {
        val startTime = formatTime(event.startMs)
        val end = event.endMs ?: return startTime
        val endTime = formatTime(end)
        val sameDay = sameLocalDay(event.startMs, end)
        return if (sameDay) "$startTime–$endTime" else "$startTime–${formatDay(end)} $endTime"
    }

    private fun eventLeaveLine(event: Entity.Event): String? {
        val leaveBy = event.leaveByMs ?: return null
        val leaveTime = formatTime(leaveBy)
        val travel = event.travelMin?.let { text.travelTime(it.toString()) }
        return text.leaveLine(leaveTime, travel)
    }

    private fun eventButtons(event: Entity.Event, projected: ProjectedEvent): List<EntityCardButton> = buildList {
        val placeShown = !projected.isBusyOnly && !projected.online
        if (placeShown && event.lat != null && event.lon != null) {
            add(EntityCardButton(text.navigateButton(), CardAction.Navigate(event.ref), primary = true))
        }
        eventCallTarget(event, projected)?.let { (ref, name) ->
            add(EntityCardButton(text.callNamedButton(name), CardAction.Call(ref)))
        }
    }

    /**
     * The organizer, or else the first attendee, resolved to a contact ref and a sanitized name
     * to call. People come from [projected], so `time and place` and `busy` hide them (D-13).
     */
    private fun eventCallTarget(event: Entity.Event, projected: ProjectedEvent): Pair<EntityRef, String>? {
        if (!event.organizerIsDriver && event.organizerContactRef != null) {
            val name = ContextSanitizer.name(projected.organizerName.orEmpty())
            if (name.isNotEmpty()) return event.organizerContactRef to name
        }
        val attendee = projected.attendees.firstOrNull { it.contactRef != null && it.name.isNotBlank() } ?: return null
        val name = ContextSanitizer.name(attendee.name)
        return if (name.isEmpty()) null else attendee.contactRef!! to name
    }

    /**
     * Formats [ms] as `EEE d MMM` with the app language's day and month names: in the phone
     * zone (CAL-16), or in UTC for an [allDay] event whose instants are UTC midnights (LP.8).
     */
    private fun formatDay(ms: Long, allDay: Boolean = false): String =
        DateTimeFormatter.ofPattern("EEE d MMM", text.locale())
            .format(Instant.ofEpochMilli(ms).atZone(if (allDay) ZoneOffset.UTC else zone()))

    /** Formats [ms] as `HH:mm` in the phone zone (CAL-16). */
    private fun formatTime(ms: Long): String =
        DateTimeFormatter.ofPattern("HH:mm", text.locale())
            .format(Instant.ofEpochMilli(ms).atZone(zone()))

    private fun sameLocalDay(firstMs: Long, secondMs: Long): Boolean =
        Instant.ofEpochMilli(firstMs).atZone(zone()).toLocalDate() ==
            Instant.ofEpochMilli(secondMs).atZone(zone()).toLocalDate()

    /** `Trigger · where` with both parts sanitized through [ContextSanitizer] and shown in the app language. */
    private fun reminderTriggerLine(reminder: Entity.Reminder): String? {
        val triggerRaw = ContextSanitizer.name(reminder.trigger).takeIf { it.isNotEmpty() }
        val trigger = triggerRaw?.let { text.reminderTriggerDisplay(ContextSanitizer.name(it)) }
            ?.takeIf { it.isNotEmpty() }
        val whereRaw = ContextSanitizer.name(reminder.where.orEmpty()).takeIf { it.isNotEmpty() }
        val where = whereRaw?.let { text.reminderWhereDisplay(ContextSanitizer.name(it)) }
            ?.takeIf { it.isNotEmpty() }
        return joinParts(listOf(trigger, where))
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
