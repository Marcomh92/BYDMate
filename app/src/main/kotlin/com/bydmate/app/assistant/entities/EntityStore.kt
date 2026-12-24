package com.bydmate.app.assistant.entities

import com.bydmate.app.agent.place.AddressPrecision

/**
 * Per-conversation entity registry: allocates refs, holds entities by ref and finds a stored
 * entity by its device lookup key so repeated lookups reuse one ref (Section 4.8).
 *
 * Counters only advance, so a ref is never reused within a conversation. The store survives
 * history compaction (the conversation keeps it) and dies with its conversation. All members are
 * thread-safe and non-suspending: callers that need richer detail fetch it themselves within a
 * 2 s budget and hand the result to [upgrade].
 */
@Suppress("TooManyFunctions") // ref allocation, kind-scoped accessors and lookup-key reuse share one locked store
class EntityStore {
    private val counters = mutableMapOf<EntityKind, Int>()
    private val entities = LinkedHashMap<EntityRef, Entity>()

    /** Allocates the next never-used ref of [kind] (`p1`, `c2`, ...). */
    @Synchronized
    fun allocate(kind: EntityKind): EntityRef {
        val ordinal = (counters[kind] ?: 0) + 1
        counters[kind] = ordinal
        return EntityRef.of(kind, ordinal)
    }

    /**
     * Stores [entity] under its own ref, replacing any entity already stored there, and returns
     * the ref. The kind counter is raised to at least the stored ordinal so a later [allocate]
     * never reuses it. Use [upgrade] for the summary-to-detail transition.
     */
    @Synchronized
    fun put(entity: Entity): EntityRef {
        val ref = entity.ref
        val kind = ref.kind
        val ordinal = ref.ordinal
        if (kind != null && ordinal != null && ordinal > (counters[kind] ?: 0)) {
            counters[kind] = ordinal
        }
        entities[ref] = entity
        return ref
    }

    /** Returns the entity stored at [ref], or null when this conversation never registered it. */
    @Synchronized
    fun get(ref: EntityRef): Entity? = entities[ref]

    /** Returns the place stored at [ref], or null when it is absent or another kind. */
    fun place(ref: EntityRef): Entity.Place? = get(ref) as? Entity.Place

    /** Returns the contact stored at [ref], or null when it is absent or another kind. */
    fun contact(ref: EntityRef): Entity.Contact? = get(ref) as? Entity.Contact

    /**
     * Returns the contact stored for [lookupKey], or null when no stored contact carries it.
     *
     * Reuse the returned entity instead of allocating a fresh ref when a by-name lookup resolves
     * the same provider key again, so a confirmation retry targets the same ref.
     */
    @Synchronized
    fun contactByLookupKey(lookupKey: String): Entity.Contact? {
        if (lookupKey.isBlank()) return null
        return entities.values.firstNotNullOfOrNull { entity ->
            (entity as? Entity.Contact)?.takeIf { it.lookupKey == lookupKey }
        }
    }

    /**
     * Returns the place stored for [providerId], or null when no stored place carries it.
     *
     * Reuse the returned entity instead of allocating a fresh ref when a by-name lookup resolves
     * the same provider id again, so a confirmation retry targets the same ref.
     */
    @Synchronized
    fun placeByProviderId(providerId: String): Entity.Place? {
        if (providerId.isBlank()) return null
        return entities.values.firstNotNullOfOrNull { entity ->
            (entity as? Entity.Place)?.takeIf { it.providerId == providerId }
        }
    }

    /** Returns the address stored at [ref], or null when it is absent or another kind. */
    fun address(ref: EntityRef): Entity.Address? = get(ref) as? Entity.Address

    /** Returns the weather report stored at [ref], or null when it is absent or another kind. */
    fun weather(ref: EntityRef): Entity.Weather? = get(ref) as? Entity.Weather

    /** Returns the calendar event stored at [ref], or null when it is absent or another kind. */
    fun event(ref: EntityRef): Entity.Event? = get(ref) as? Entity.Event

    /** Returns the reminder stored at [ref], or null when it is absent or another kind. */
    fun reminder(ref: EntityRef): Entity.Reminder? = get(ref) as? Entity.Reminder

    /** Returns the message thread stored at [ref], or null when it is absent or another kind. */
    fun thread(ref: EntityRef): Entity.Thread? = get(ref) as? Entity.Thread

    /**
     * Stores [detail] as the detail version of the entity at its ref, at [EntityLevel.DETAIL],
     * and returns the stored entity.
     *
     * When a summary entity is already stored, fields the detail leaves unknown (null, blank
     * text, or empty lists) keep the summary's value, so a details fetch never loses cheap
     * summary data such as distance, travel time, opening status or a phone number. With no
     * stored summary the detail is stored as given. The detail's provenance replaces the
     * summary's.
     */
    @Synchronized
    fun upgrade(detail: Entity): Entity {
        val existing = entities[detail.ref]
        val merged = mergeEntity(existing, detail).withLevel(EntityLevel.DETAIL)
        entities[merged.ref] = merged
        return merged
    }

    /** Snapshot of every stored entity in registration order. */
    @Synchronized
    fun all(): List<Entity> = entities.values.toList()

    /**
     * Drops every entity and resets the counters. Call when the conversation ends; a live
     * conversation must never clear the store because refs must stay unique within it.
     */
    @Synchronized
    fun clear() {
        entities.clear()
        counters.clear()
    }
}

@Suppress("CyclomaticComplexMethod") // one merge branch per entity kind
private fun mergeEntity(existing: Entity?, detail: Entity): Entity = when (detail) {
    is Entity.Place -> if (existing is Entity.Place) mergePlace(existing, detail) else detail
    is Entity.Contact -> if (existing is Entity.Contact) mergeContact(existing, detail) else detail
    is Entity.Address -> if (existing is Entity.Address) mergeAddress(existing, detail) else detail
    is Entity.Weather -> if (existing is Entity.Weather) mergeWeather(existing, detail) else detail
    is Entity.Event -> if (existing is Entity.Event) mergeEvent(existing, detail) else detail
    is Entity.Reminder -> if (existing is Entity.Reminder) mergeReminder(existing, detail) else detail
    is Entity.Thread -> if (existing is Entity.Thread) mergeThread(existing, detail) else detail
}

/** The detail value when known, else the summary value that fills the gap. */
private fun <T> preferDetail(detailValue: T?, summaryValue: T?): T? = detailValue ?: summaryValue

private fun mergePlace(summary: Entity.Place, detail: Entity.Place): Entity.Place = detail.copy(
    name = detail.name.ifBlank { summary.name },
    address = preferDetail(detail.address, summary.address),
    lat = preferDetail(detail.lat, summary.lat),
    lon = preferDetail(detail.lon, summary.lon),
    phone = preferDetail(detail.phone, summary.phone),
    hours = preferDetail(detail.hours, summary.hours),
    openNow = preferDetail(detail.openNow, summary.openNow),
    closesAt = preferDetail(detail.closesAt, summary.closesAt),
    opensAt = preferDetail(detail.opensAt, summary.opensAt),
    distanceKm = preferDetail(detail.distanceKm, summary.distanceKm),
    travelMin = preferDetail(detail.travelMin, summary.travelMin),
    detourMin = preferDetail(detail.detourMin, summary.detourMin),
    providerId = preferDetail(detail.providerId, summary.providerId),
    isCharger = detail.isCharger || summary.isCharger,
    chargerPowerKw = preferDetail(detail.chargerPowerKw, summary.chargerPowerKw),
    freeConnectors = preferDetail(detail.freeConnectors, summary.freeConnectors),
)

private fun mergeContact(summary: Entity.Contact, detail: Entity.Contact): Entity.Contact = detail.copy(
    name = detail.name.ifBlank { summary.name },
    lookupKey = preferDetail(detail.lookupKey, summary.lookupKey),
    numbers = detail.numbers.ifEmpty { summary.numbers },
    addresses = detail.addresses.ifEmpty { summary.addresses },
    photoUri = preferDetail(detail.photoUri, summary.photoUri),
)

private fun mergeAddress(summary: Entity.Address, detail: Entity.Address): Entity.Address = detail.copy(
    formatted = detail.formatted.ifBlank { summary.formatted },
    lat = preferDetail(detail.lat, summary.lat),
    lon = preferDetail(detail.lon, summary.lon),
    precision = if (detail.precision == AddressPrecision.UNKNOWN) summary.precision else detail.precision,
)

private fun mergeWeather(summary: Entity.Weather, detail: Entity.Weather): Entity.Weather = detail.copy(
    location = detail.location.ifBlank { summary.location },
    forecast = detail.forecast.ifEmpty { summary.forecast },
)

private fun mergeEvent(summary: Entity.Event, detail: Entity.Event): Entity.Event {
    val attendees = detail.attendees.ifEmpty { summary.attendees }
    return detail.copy(
        eventId = preferDetail(detail.eventId, summary.eventId),
        calendarId = preferDetail(detail.calendarId, summary.calendarId),
        calendar = preferDetail(detail.calendar, summary.calendar),
        title = detail.title.ifBlank { summary.title },
        endMs = preferDetail(detail.endMs, summary.endMs),
        location = preferDetail(detail.location, summary.location),
        lat = preferDetail(detail.lat, summary.lat),
        lon = preferDetail(detail.lon, summary.lon),
        online = detail.online || summary.online,
        organizerName = preferDetail(detail.organizerName, summary.organizerName),
        organizerIsDriver = detail.organizerIsDriver || summary.organizerIsDriver,
        organizerContactRef = preferDetail(detail.organizerContactRef, summary.organizerContactRef),
        attendees = attendees,
        attendeeCount = maxOf(detail.attendeeCount, summary.attendeeCount, attendees.size),
        recurring = detail.recurring || summary.recurring,
        alertMin = preferDetail(detail.alertMin, summary.alertMin),
        notes = preferDetail(detail.notes, summary.notes),
        leaveByMs = preferDetail(detail.leaveByMs, summary.leaveByMs),
        travelMin = preferDetail(detail.travelMin, summary.travelMin),
    )
}

private fun mergeReminder(summary: Entity.Reminder, detail: Entity.Reminder): Entity.Reminder = detail.copy(
    text = detail.text.ifBlank { summary.text },
    trigger = detail.trigger.ifBlank { summary.trigger },
    where = preferDetail(detail.where, summary.where),
)

private fun mergeThread(summary: Entity.Thread, detail: Entity.Thread): Entity.Thread = detail.copy(
    sender = detail.sender.ifBlank { summary.sender },
    app = detail.app.ifBlank { summary.app },
    isGroup = detail.isGroup || summary.isGroup,
    groupTitle = preferDetail(detail.groupTitle, summary.groupTitle),
    unreadCount = if (detail.unreadCount > 0) detail.unreadCount else summary.unreadCount,
    lastAtMs = preferDetail(detail.lastAtMs, summary.lastAtMs),
    state = preferDetail(detail.state, summary.state),
    messages = detail.messages.ifEmpty { summary.messages },
)
