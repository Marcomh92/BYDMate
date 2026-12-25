package com.bydmate.app.assistant.entities

import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.ContextSanitizer
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Model-facing JSON views of entities (AV-05, INV-311).
 *
 * Contact numbers are masked to `{index, label, last4}`, so a contact's raw number never reaches
 * the model, and only `has_address` reveals that a contact has an address. Contact addresses,
 * photo URIs and coordinates never reach the model. A place's `multiple` summary ([placeSummary])
 * carries `has_phone` only; the single-match/detail view ([placeDetail]) also carries the backend
 * business `phone` trimmed, because a business number is public and the model may read it while
 * calls still resolve a ref inside the service (AV-04). [summary] is the compact `multiple` match
 * shape; [detail] is the `found` / `ref` shape. A field is present only when its value is known.
 * Text fields are the entity text as stored (JSON-escaped); an event's displayed place is
 * shortened through [ContextSanitizer.name] while its full location stays on the entity for
 * geocoding and routing (CAL-02).
 */
@Suppress("TooManyFunctions") // one model view per entity kind plus its field formatters
object ModelViews {
    /** The trailing digits of [number] the model may see: at most the last four. */
    fun last4(number: String): String = number.filter { it.isDigit() }.takeLast(LAST4_DIGITS)

    /** Masked number list: one `{index, label, last4}` object per stored number, 1-based [index]. */
    fun contactNumbers(numbers: List<Entity.ContactNumber>): JSONArray = JSONArray().apply {
        numbers.forEachIndexed { position, number ->
            put(
                JSONObject().apply {
                    put("index", position + 1)
                    put("label", number.label.orEmpty())
                    put("last4", last4(number.number))
                },
            )
        }
    }

    /** Compact place match row for a `multiple` result. */
    fun placeSummary(place: Entity.Place): JSONObject = JSONObject().apply {
        put("ref", place.ref.value)
        put("name", place.name)
        place.address?.let { put("address", it) }
        place.distanceKm?.let { put("distance_km", it) }
        place.openNow?.let { put("open_now", it) }
        place.closesAt?.let { put("closes_at", it) }
        place.opensAt?.let { put("opens_at", it) }
        put("has_phone", place.phone != null)
        place.travelMin?.let { put("travel_min", it) }
        place.detourMin?.let { put("detour_min", it) }
        if (place.isCharger) {
            place.chargerPowerKw?.let { put("power_kw", it) }
            place.freeConnectors?.let { put("free_connectors", it) }
        }
    }

    /**
     * Place detail view for a `found` result: the match fields, the backend business `phone`
     * (trimmed, only when known) and today's opening hours.
     */
    fun placeDetail(place: Entity.Place): JSONObject = placeSummary(place).apply {
        place.phone?.trim()?.takeIf { it.isNotEmpty() }?.let { put("phone", it) }
        place.hours?.let { put("hours", it) }
    }

    /** Compact contact match row for a `multiple` result. */
    fun contactSummary(contact: Entity.Contact): JSONObject = JSONObject().apply {
        put("ref", contact.ref.value)
        put("name", contact.name)
        put("has_address", contact.addresses.isNotEmpty())
    }

    /** Contact detail view for a `found` result: masked numbers and whether an address exists. */
    fun contactDetail(contact: Entity.Contact): JSONObject = JSONObject().apply {
        put("ref", contact.ref.value)
        put("name", contact.name)
        put("numbers", contactNumbers(contact.numbers))
        put("has_address", contact.addresses.isNotEmpty())
    }

    /** Address view used for `multiple` candidates and for a `found` address. */
    fun addressView(address: Entity.Address): JSONObject = JSONObject().apply {
        put("ref", address.ref.value)
        put("formatted", address.formatted)
        put("has_coordinates", !address.isTextOnly)
    }

    /** Weather view: current conditions and any forecast days. */
    fun weatherView(weather: Entity.Weather): JSONObject = JSONObject().apply {
        put("ref", weather.ref.value)
        put("where", weather.location)
        put(
            "now",
            JSONObject().apply {
                put("temp_c", weather.now.tempC)
                weather.now.feelsC?.let { put("feels_c", it) }
                put("text", weather.now.text)
                weather.now.windMs?.let { put("wind_ms", it) }
                weather.now.humidityPct?.let { put("humidity", it) }
                weather.now.precipChancePct?.let { put("precip_prob", it) }
            },
        )
        if (weather.forecast.isNotEmpty()) {
            put(
                "days",
                JSONArray().apply {
                    weather.forecast.forEach { day ->
                        put(
                            JSONObject().apply {
                                put("date", day.date)
                                day.minC?.let { put("min_c", it) }
                                day.maxC?.let { put("max_c", it) }
                                put("text", day.text)
                                day.precipChancePct?.let { put("precip_prob", it) }
                            },
                        )
                    }
                },
            )
        }
    }

    /**
     * Calendar event model view (Section 4.4.2) rendered from the one [ProjectedEvent] of the
     * event's detail level (D-13): `ref`, `start`/`end` as `Fri 09:30` and `10:00` (all-day
     * items as `Tue 22 Dec`), `where` or `online:true`, `leave_by`/`travel_min`, `with` (up to
     * [MAX_EVENT_ATTENDEES] attendee names, plus `+N` when [Entity.Event.attendeeCount] exceeds
     * the listed names), `attendees` (each named attendee with a contact ref, as
     * `{ref, name}`, in the full detail view so the agent can call one), `organizer` when
     * someone other than the driver organized it, `calendar`, and the flags `recurring`,
     * `alert_min`, `status` (when not confirmed), `kind` (`reminder` for a BYDMate reminder)
     * and `notes` (only when the projection carries them, untrusted).
     *
     * With [includeDate] true (a result window spanning more than one day, CAL-18) a timed
     * event's `start` (and a different-day `end`) also carries its date, as `Fri 22 Dec 09:30`.
     *
     * The detail-level rules live in [CalendarEventProjection]: `time and place` drops the
     * title and people, `busy` leaves only the time (`ref`, `start`, `end`, `all_day`) and
     * drops the place, people, calendar, flags and notes. Attendee emails and contact numbers
     * are never part of any view. The displayed place is shortened through [ContextSanitizer]
     * (CAL-02); other strings are returned as the phone stores them (JSON-escaped).
     */
    fun eventView(
        event: Entity.Event,
        detailLevel: CalendarDetailLevel,
        includeNotes: Boolean,
        zone: ZoneId,
        includeDate: Boolean = false,
    ): JSONObject = projectedEventView(
        CalendarEventProjection.project(event, detailLevel, zone, includeNotes),
        includeDate = includeDate,
    )

    /**
     * Renders an already projected event as the model view; every surface that shows an event
     * projects it once through [CalendarEventProjection] and renders that result (D-13).
     * [includeDate] adds the date to timed start/end texts for a multi-day result window.
     */
    fun projectedEventView(projected: ProjectedEvent, includeDate: Boolean = false): JSONObject = JSONObject().apply {
        val event = projected.event
        val zone = projected.zone
        put("ref", event.ref.value)
        put("start", eventStartText(event, zone, includeDate))
        eventEndText(event, zone, includeDate)?.let { put("end", it) }
        projected.title?.let { put("title", it) }
        if (!projected.isBusyOnly) putEventTimingAndPlace(event, projected, zone)
        if (event.allDay) put("all_day", true)
        if (projected.detailLevel == CalendarDetailLevel.FULL) putEventPeople(event, projected)
        if (!projected.isBusyOnly) putEventMetadata(event)
        projected.notes?.let { put("notes", it) }
    }

    /** Flags that describe how the event is tracked rather than when or where it is: omitted at `busy`. */
    private fun JSONObject.putEventMetadata(event: Entity.Event) {
        event.calendar?.trim()?.takeIf { it.isNotEmpty() }?.let { put("calendar", it) }
        if (event.recurring) put("recurring", true)
        event.alertMin?.let { put("alert_min", it) }
        if (event.status != EventStatus.CONFIRMED) put("status", event.status.wire)
        if (event.kind == EventItemKind.REMINDER) put("kind", event.kind.wire)
    }

    private fun JSONObject.putEventPeople(event: Entity.Event, projected: ProjectedEvent) {
        val names = projected.attendees.map { it.name }.filter { it.isNotBlank() }
        val total = event.attendeeCount.coerceAtLeast(event.attendees.size)
        val more = total - names.size
        val with = if (more > 0) names + "+$more" else names
        if (with.isNotEmpty()) put("with", JSONArray(with))
        val contacts = JSONArray()
        projected.attendees.forEach { attendee ->
            val ref = attendee.contactRef ?: return@forEach
            if (attendee.name.isBlank()) return@forEach
            contacts.put(
                JSONObject().apply {
                    put("ref", ref.value)
                    put("name", attendee.name)
                },
            )
        }
        if (contacts.length() > 0) put("attendees", contacts)
        projected.organizerName?.let { put("organizer", it) }
    }

    /** Reminder model view (Appendix A): `ref`, `text`, `trigger` and optional `where`. */
    fun reminderView(reminder: Entity.Reminder): JSONObject = JSONObject().apply {
        put("ref", reminder.ref.value)
        put("text", reminder.text)
        put("trigger", reminder.trigger)
        reminder.where?.trim()?.takeIf { it.isNotEmpty() }?.let { put("where", it) }
    }

    /** Compact message-thread view for the `messages` list (Appendix A), times in [zone]. */
    fun threadSummary(thread: Entity.Thread, zone: ZoneId): JSONObject = JSONObject().apply {
        put("ref", thread.ref.value)
        put("from", thread.sender)
        put("app", thread.app)
        thread.groupTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { put("group", it) }
        put("new", thread.unreadCount)
        thread.lastAtMs?.let { put("at", TIME_ONLY.format(Instant.ofEpochMilli(it).atZone(zone))) }
        thread.state?.trim()?.takeIf { it.isNotEmpty() }?.let { put("state", it) }
    }

    /** Detail view of a thread: the summary fields plus its new messages (`from`, `at`, `text`). */
    fun threadDetail(thread: Entity.Thread, zone: ZoneId): JSONObject =
        threadSummary(thread, zone).apply {
            if (thread.messages.isNotEmpty()) {
                put(
                    "messages",
                    JSONArray().apply {
                        thread.messages.forEach { message ->
                            put(
                                JSONObject().apply {
                                    put("from", message.sender)
                                    message.atMs?.let { put("at", TIME_ONLY.format(Instant.ofEpochMilli(it).atZone(zone))) }
                                    put("text", message.text)
                                },
                            )
                        }
                    },
                )
            }
        }

    /**
     * Summary-level view for `multiple` match rows; the caller passes a summary entity, the
     * event's detail level and the phone's calendar [zone] (no defaults: D-13 and D-4).
     */
    fun summary(entity: Entity, detailLevel: CalendarDetailLevel, zone: ZoneId): JSONObject = when (entity) {
        is Entity.Place -> placeSummary(entity)
        is Entity.Contact -> contactSummary(entity)
        is Entity.Address -> addressView(entity)
        is Entity.Weather -> weatherView(entity)
        is Entity.Event -> eventView(entity, detailLevel, includeNotes = false, zone = zone)
        is Entity.Reminder -> reminderView(entity)
        is Entity.Thread -> threadSummary(entity, zone)
    }

    /** Detail-level view for `found` results and `ref` lookups, with [detailLevel] and [zone]. */
    fun detail(entity: Entity, detailLevel: CalendarDetailLevel, zone: ZoneId): JSONObject = when (entity) {
        is Entity.Place -> placeDetail(entity)
        is Entity.Contact -> contactDetail(entity)
        is Entity.Address -> addressView(entity)
        is Entity.Weather -> weatherView(entity)
        is Entity.Event -> eventView(entity, detailLevel, includeNotes = false, zone = zone)
        is Entity.Reminder -> reminderView(entity)
        is Entity.Thread -> threadDetail(entity, zone)
    }

    /** `online:true` replaces `where`; `leave_by` and `travel_min` only when known. */
    private fun JSONObject.putEventTimingAndPlace(event: Entity.Event, projected: ProjectedEvent, zone: ZoneId) {
        if (projected.online) {
            put("online", true)
        } else {
            projected.location?.let { put("where", ContextSanitizer.name(it)) }
        }
        event.leaveByMs?.let { put("leave_by", TIME_ONLY.format(Instant.ofEpochMilli(it).atZone(zone))) }
        event.travelMin?.let { put("travel_min", it) }
    }

    /**
     * The start text of [event]: `EEE d MMM` in UTC for an all-day item (its `begin_ms` is a
     * UTC midnight, LP.8), else `EEE HH:mm` in [zone], or `EEE d MMM HH:mm` when [includeDate]
     * is true (a multi-day result window, CAL-18).
     */
    private fun eventStartText(event: Entity.Event, zone: ZoneId, includeDate: Boolean): String {
        val eventZone = if (event.allDay) ZoneOffset.UTC else zone
        val start = Instant.ofEpochMilli(event.startMs).atZone(eventZone)
        return when {
            event.allDay -> DAY_DATE.format(start)
            includeDate -> DAY_DATE_TIME.format(start)
            else -> DAY_TIME.format(start)
        }
    }

    /**
     * The end text of [event], or null when it adds nothing: a timed event ending the same day
     * and an all-day item of at most [DAY_MS] (its `end_ms` is the exclusive next UTC midnight
     * or the same day, LP.8). An end on another day carries its date; a longer all-day item
     * names its last day, the day before the exclusive `end_ms`.
     */
    private fun eventEndText(event: Entity.Event, zone: ZoneId, includeDate: Boolean): String? {
        val endMs = event.endMs ?: return null
        val eventZone = if (event.allDay) ZoneOffset.UTC else zone
        val start = Instant.ofEpochMilli(event.startMs).atZone(eventZone)
        val end = Instant.ofEpochMilli(endMs).atZone(eventZone)
        return when {
            event.allDay -> if (endMs - event.startMs <= DAY_MS) null else DAY_DATE.format(end.minusDays(1))
            end.toLocalDate() == start.toLocalDate() -> TIME_ONLY.format(end)
            includeDate -> DAY_DATE_TIME.format(end)
            else -> DAY_TIME.format(end)
        }
    }

    /** One day in milliseconds: the exclusive span of a single-day all-day item (LP.8). */
    private const val DAY_MS = 24L * 60 * 60 * 1000

    private const val LAST4_DIGITS = 4

    /** Maximum attendees listed in `with` (Section 4.4.2). */
    const val MAX_EVENT_ATTENDEES = 5

    private val DAY_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.ENGLISH)
    private val DAY_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)
    private val DAY_DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM HH:mm", Locale.ENGLISH)
    private val TIME_ONLY: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
}
