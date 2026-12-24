@file:Suppress("TooManyFunctions") // one codec pair per calendar.* operation plus the shared object shapes

package com.bydmate.app.phonelink.protocol

import java.time.ZoneId

/** Codecs for `calendar.*` operations, the calendar and event objects, and the shared shapes (LP.9). */
object CalendarCodecs {

    // calendar.calendars

    /** The empty request body of `calendar.calendars`. */
    fun encodeCalendarsRequest(): JsonValue.Obj = JsonValue.Obj(emptyMap())

    /** Returns [obj] unchanged: the request body is empty in version 1 and unknown fields are ignored. */
    fun decodeCalendarsRequest(obj: JsonValue.Obj): JsonValue.Obj = obj

    /** Encodes `calendar.calendars` response. */
    fun encodeCalendarsResponse(response: CalendarCalendarsResponse): JsonValue.Obj = jsonObject {
        putObjects(ContractNames.F_CALENDARS, response.calendars.map { encodeCalendar(it) })
        if (response.truncated) put(ContractNames.F_TRUNCATED, true)
    }

    /** Decodes `calendar.calendars` response. */
    fun decodeCalendarsResponse(obj: JsonValue.Obj): CalendarCalendarsResponse = CalendarCalendarsResponse(
        calendars = obj.requireObjects(ContractNames.F_CALENDARS).map { decodeCalendar(it) },
        truncated = obj.boolOrNull(ContractNames.F_TRUNCATED) ?: false,
    )

    /** Encodes a calendar object. */
    fun encodeCalendar(calendar: LinkCalendar): JsonValue.Obj = jsonObject {
        put(ContractNames.F_CALENDAR_ID, calendar.calendarId)
        put(ContractNames.F_NAME, calendar.name)
        put(ContractNames.F_ACCOUNT_NAME, calendar.accountName)
        put(ContractNames.F_ACCOUNT_TYPE, calendar.accountType)
        putIfPresent(ContractNames.F_COLOR, calendar.color)
        put(ContractNames.F_WRITABLE, calendar.writable)
        put(ContractNames.F_VISIBLE, calendar.visible)
        put(ContractNames.F_PRIMARY, calendar.primary)
    }

    /** Decodes a calendar object. */
    fun decodeCalendar(obj: JsonValue.Obj): LinkCalendar = LinkCalendar(
        calendarId = obj.requireString(ContractNames.F_CALENDAR_ID),
        name = obj.requireString(ContractNames.F_NAME),
        accountName = obj.requireString(ContractNames.F_ACCOUNT_NAME),
        accountType = obj.requireString(ContractNames.F_ACCOUNT_TYPE),
        writable = obj.requireBool(ContractNames.F_WRITABLE),
        visible = obj.requireBool(ContractNames.F_VISIBLE),
        primary = obj.requireBool(ContractNames.F_PRIMARY),
        color = obj.stringOrNull(ContractNames.F_COLOR),
    )

    // calendar.events

    /** Encodes `calendar.events` request. */
    fun encodeEventsRequest(request: CalendarEventsRequest): JsonValue.Obj {
        validateEventsRequest(request)
        return jsonObject {
            put(ContractNames.F_FROM_MS, request.fromMs)
            put(ContractNames.F_TO_MS, request.toMs)
            putIfPresent(ContractNames.F_TZ, request.tz)
            request.calendarIds?.let { putStrings(ContractNames.F_CALENDAR_IDS, it) }
            putIfPresent(ContractNames.F_QUERY, request.query)
            putIfPresent(ContractNames.F_KIND, request.kind?.wire)
            put(ContractNames.F_LIMIT, request.limit)
        }
    }

    /** Decodes `calendar.events` request with the same validation. */
    fun decodeEventsRequest(obj: JsonValue.Obj): CalendarEventsRequest {
        val request = CalendarEventsRequest(
            fromMs = obj.requireLong(ContractNames.F_FROM_MS),
            toMs = obj.requireLong(ContractNames.F_TO_MS),
            tz = obj.stringOrNull(ContractNames.F_TZ),
            calendarIds = obj.stringListOrNull(ContractNames.F_CALENDAR_IDS),
            query = obj.stringOrNull(ContractNames.F_QUERY),
            kind = obj.stringOrNull(ContractNames.F_KIND)?.let { raw ->
                enumStrict(raw, ContractNames.F_KIND, CalendarItemKind.entries) { it.wire }
            },
            limit = obj.intOrNull(ContractNames.F_LIMIT) ?: Limits.CALENDAR_EVENTS_LIMIT_DEFAULT,
        )
        validateEventsRequest(request)
        return request
    }

    private fun validateEventsRequest(request: CalendarEventsRequest) {
        if (request.toMs < request.fromMs) failField(ContractNames.F_TO_MS, "to_ms must be at least from_ms")
        if (request.toMs - request.fromMs > Limits.CALENDAR_WINDOW_MAX_MS) {
            failField(ContractNames.F_TO_MS, "the window is at most ${Limits.CALENDAR_WINDOW_MAX_DAYS} days")
        }
        request.tz?.let { requireValidZone(it) }
        request.calendarIds?.let { ids ->
            if (ids.size > Limits.CALENDAR_IDS_MAX) failField(ContractNames.F_CALENDAR_IDS, "at most 50 entries")
            ids.forEach { requireValidId(it, ContractNames.F_CALENDAR_IDS) }
        }
        request.query?.let { requireMaxCodePoints(it, Limits.TEXT_QUERY_MAX, ContractNames.F_QUERY) }
        request.kind?.let { requireWire(it.wire, ContractNames.F_KIND) }
        requireRange(request.limit, Limits.CALENDAR_EVENTS_LIMIT_MIN, Limits.CALENDAR_EVENTS_LIMIT_MAX, ContractNames.F_LIMIT)
    }

    /** Encodes `calendar.events` response. */
    fun encodeEventsResponse(response: CalendarEventsResponse): JsonValue.Obj = jsonObject {
        putObjects(ContractNames.F_EVENTS, response.events.map { encodeEvent(it) })
        put(ContractNames.F_TRUNCATED, response.truncated)
    }

    /** Decodes `calendar.events` response. */
    fun decodeEventsResponse(obj: JsonValue.Obj): CalendarEventsResponse = CalendarEventsResponse(
        events = obj.requireObjects(ContractNames.F_EVENTS).map { decodeEvent(it) },
        truncated = obj.requireBool(ContractNames.F_TRUNCATED),
    )

    // calendar.event

    /** Encodes `calendar.event` request. */
    fun encodeEventRequest(request: CalendarEventRequest): JsonValue.Obj {
        validateEventRequest(request)
        return jsonObject {
            put(ContractNames.F_EVENT_ID, request.eventId)
            putIfPresent(ContractNames.F_INSTANCE_BEGIN_MS, request.instanceBeginMs)
            put(ContractNames.F_NOTES, request.notes)
        }
    }

    /** Decodes `calendar.event` request. */
    fun decodeEventRequest(obj: JsonValue.Obj): CalendarEventRequest {
        val request = CalendarEventRequest(
            eventId = obj.requireString(ContractNames.F_EVENT_ID),
            instanceBeginMs = obj.longOrNull(ContractNames.F_INSTANCE_BEGIN_MS),
            notes = obj.boolOrNull(ContractNames.F_NOTES) ?: false,
        )
        validateEventRequest(request)
        return request
    }

    private fun validateEventRequest(request: CalendarEventRequest) {
        requireValidId(request.eventId, ContractNames.F_EVENT_ID)
    }

    /** Encodes `calendar.event` response. */
    fun encodeEventResponse(response: CalendarEventResponse): JsonValue.Obj = jsonObject {
        put(ContractNames.F_EVENT, encodeEvent(response.event))
    }

    /** Decodes `calendar.event` response. */
    fun decodeEventResponse(obj: JsonValue.Obj): CalendarEventResponse =
        CalendarEventResponse(decodeEvent(obj.requireObject(ContractNames.F_EVENT)))

    /** Encodes an Event object in contract field order. */
    fun encodeEvent(event: LinkEvent): JsonValue.Obj = jsonObject {
        put(ContractNames.F_EVENT_ID, event.eventId)
        put(ContractNames.F_CALENDAR_ID, event.calendarId)
        put(ContractNames.F_TITLE, event.title)
        put(ContractNames.F_BEGIN_MS, event.beginMs)
        put(ContractNames.F_END_MS, event.endMs)
        put(ContractNames.F_ALL_DAY, event.allDay)
        putIfPresent(ContractNames.F_TZ, event.tz)
        putIfPresent(ContractNames.F_LOCATION, event.location)
        put(ContractNames.F_ONLINE, event.online)
        put(ContractNames.F_STATUS, requireWire(event.status.wire, ContractNames.F_STATUS))
        put(ContractNames.F_SELF_STATUS, requireWire(event.selfStatus.wire, ContractNames.F_SELF_STATUS))
        event.organizer?.let { organizer ->
            putObject(ContractNames.F_ORGANIZER) {
                putIfPresent(ContractNames.F_NAME, organizer.name)
                put(ContractNames.F_SELF, organizer.self)
            }
        }
        putObjects(ContractNames.F_ATTENDEES, event.attendees.map { encodeAttendee(it) })
        put(ContractNames.F_ATTENDEE_COUNT, event.attendeeCount)
        put(ContractNames.F_RECURRING, event.recurring)
        putIfPresent(ContractNames.F_RRULE, event.rrule)
        put(ContractNames.F_AVAILABILITY, requireWire(event.availability.wire, ContractNames.F_AVAILABILITY))
        putIfPresent(ContractNames.F_ALERT_MIN, event.alertMin)
        put(ContractNames.F_KIND, requireWire(event.kind.wire, ContractNames.F_KIND))
        put(ContractNames.F_HAS_NOTES, event.hasNotes)
        putIfPresent(ContractNames.F_NOTES, event.notes)
    }

    /** Decodes an Event object. */
    fun decodeEvent(obj: JsonValue.Obj): LinkEvent = LinkEvent(
        eventId = obj.requireString(ContractNames.F_EVENT_ID),
        calendarId = obj.requireString(ContractNames.F_CALENDAR_ID),
        title = obj.requireString(ContractNames.F_TITLE),
        beginMs = obj.requireLong(ContractNames.F_BEGIN_MS),
        endMs = obj.requireLong(ContractNames.F_END_MS),
        allDay = obj.requireBool(ContractNames.F_ALL_DAY),
        online = obj.requireBool(ContractNames.F_ONLINE),
        status = EventStatus.fromWire(obj.requireString(ContractNames.F_STATUS)),
        selfStatus = SelfStatus.fromWire(obj.requireString(ContractNames.F_SELF_STATUS)),
        attendees = obj.requireObjects(ContractNames.F_ATTENDEES).map { decodeAttendee(it) },
        attendeeCount = obj.requireInt(ContractNames.F_ATTENDEE_COUNT),
        recurring = obj.requireBool(ContractNames.F_RECURRING),
        availability = EventAvailability.fromWire(obj.requireString(ContractNames.F_AVAILABILITY)),
        kind = CalendarItemKind.fromWire(obj.requireString(ContractNames.F_KIND)),
        hasNotes = obj.requireBool(ContractNames.F_HAS_NOTES),
        tz = obj.stringOrNull(ContractNames.F_TZ),
        location = obj.stringOrNull(ContractNames.F_LOCATION),
        organizer = obj.objectOrNull(ContractNames.F_ORGANIZER)?.let { decodeOrganizer(it) },
        rrule = obj.stringOrNull(ContractNames.F_RRULE),
        alertMin = obj.intOrNull(ContractNames.F_ALERT_MIN),
        notes = obj.stringOrNull(ContractNames.F_NOTES),
    )

    private fun decodeOrganizer(obj: JsonValue.Obj): EventOrganizer = EventOrganizer(
        self = obj.requireBool(ContractNames.F_SELF),
        name = obj.stringOrNull(ContractNames.F_NAME),
    )

    private fun encodeAttendee(attendee: EventAttendee): JsonValue.Obj = jsonObject {
        putIfPresent(ContractNames.F_NAME, attendee.name)
        put(ContractNames.F_SELF, attendee.self)
        put(ContractNames.F_STATUS, requireWire(attendee.status.wire, ContractNames.F_STATUS))
        attendee.contact?.let { put(ContractNames.F_CONTACT, ContactsCodecs.encodeContact(it)) }
    }

    private fun decodeAttendee(obj: JsonValue.Obj): EventAttendee = EventAttendee(
        self = obj.requireBool(ContractNames.F_SELF),
        status = AttendeeStatus.fromWire(obj.requireString(ContractNames.F_STATUS)),
        name = obj.stringOrNull(ContractNames.F_NAME),
        contact = obj.objectOrNull(ContractNames.F_CONTACT)?.let { ContactsCodecs.decodeContact(it) },
    )

    // calendar.create

    /** Encodes `calendar.create` request (write) with every LP.9 rule of the operation. */
    fun encodeCreateRequest(request: CalendarCreateRequest): JsonValue.Obj {
        validateCreateRequest(request)
        return jsonObject {
            put(ContractNames.F_OP_KEY, request.opKey)
            put(ContractNames.F_CALENDAR_ID, request.calendarId)
            put(ContractNames.F_TITLE, request.title)
            put(ContractNames.F_BEGIN_MS, request.beginMs)
            put(ContractNames.F_END_MS, request.endMs)
            put(ContractNames.F_ALL_DAY, request.allDay)
            put(ContractNames.F_TZ, request.tz)
            putIfPresent(ContractNames.F_LOCATION, request.location)
            putIfPresent(ContractNames.F_RRULE, request.rrule)
            putIfPresent(ContractNames.F_ALERT_MIN, request.alertMin)
            put(ContractNames.F_AVAILABILITY, requireWire(request.availability.wire, ContractNames.F_AVAILABILITY))
            put(ContractNames.F_KIND, requireWire(request.kind.wire, ContractNames.F_KIND))
            putIfPresent(ContractNames.F_DESCRIPTION, request.description)
        }
    }

    /** Decodes `calendar.create` request with the same validation. */
    fun decodeCreateRequest(obj: JsonValue.Obj): CalendarCreateRequest {
        val request = CalendarCreateRequest(
            opKey = obj.requireString(ContractNames.F_OP_KEY),
            calendarId = obj.requireString(ContractNames.F_CALENDAR_ID),
            title = obj.requireString(ContractNames.F_TITLE),
            beginMs = obj.requireLong(ContractNames.F_BEGIN_MS),
            endMs = obj.requireLong(ContractNames.F_END_MS),
            tz = obj.requireString(ContractNames.F_TZ),
            allDay = obj.boolOrNull(ContractNames.F_ALL_DAY) ?: false,
            location = obj.stringOrNull(ContractNames.F_LOCATION),
            rrule = obj.stringOrNull(ContractNames.F_RRULE),
            alertMin = obj.intOrNull(ContractNames.F_ALERT_MIN),
            availability = decodeRequestAvailability(obj.stringOrNull(ContractNames.F_AVAILABILITY)),
            kind = obj.stringOrNull(ContractNames.F_KIND)?.let { raw ->
                enumStrict(raw, ContractNames.F_KIND, CalendarItemKind.entries) { it.wire }
            } ?: CalendarItemKind.EVENT,
            description = obj.stringOrNull(ContractNames.F_DESCRIPTION),
        )
        validateCreateRequest(request)
        return request
    }

    private fun decodeRequestAvailability(raw: String?): EventAvailability =
        raw?.let { enumStrict(it, ContractNames.F_AVAILABILITY, EventAvailability.entries) { entry -> entry.wire } }
            ?: EventAvailability.BUSY

    private fun validateCreateRequest(request: CalendarCreateRequest) {
        requireValidOpKey(request.opKey)
        requireValidId(request.calendarId, ContractNames.F_CALENDAR_ID)
        requireCodePointRange(request.title, Limits.TEXT_EVENT_TITLE_MIN, Limits.TEXT_EVENT_TITLE_MAX, ContractNames.F_TITLE)
        if (request.endMs < request.beginMs) {
            failField(ContractNames.F_END_MS, "end_ms must be at least begin_ms")
        }
        if (request.allDay) {
            if (!LinkTime.isUtcMidnight(request.beginMs) || !LinkTime.isUtcMidnight(request.endMs)) {
                failField(ContractNames.F_BEGIN_MS, "all-day times must be UTC midnights")
            }
            if (request.endMs <= request.beginMs) {
                failField(ContractNames.F_END_MS, "all-day end_ms must be after begin_ms")
            }
        }
        requireValidZone(request.tz)
        requireWire(request.availability.wire, ContractNames.F_AVAILABILITY)
        requireWire(request.kind.wire, ContractNames.F_KIND)
        request.location?.let { requireMaxCodePoints(it, Limits.TEXT_LOCATION_MAX, ContractNames.F_LOCATION) }
        request.description?.let { requireMaxCodePoints(it, Limits.TEXT_DESCRIPTION_MAX, ContractNames.F_DESCRIPTION) }
        request.alertMin?.let { requireRange(it, Limits.ALERT_MIN_MIN, Limits.ALERT_MIN_MAX, ContractNames.F_ALERT_MIN) }
        request.rrule?.let { rule ->
            val parsed = LinkRrule.parse(rule, request.allDay)
            LinkRrule.validateForStart(parsed, request.beginMs, request.allDay, ZoneId.of(request.tz))
        }
    }

    /** Encodes `calendar.create` response. */
    fun encodeCreateResponse(response: CalendarCreateResponse): JsonValue.Obj = jsonObject {
        put(ContractNames.F_EVENT_ID, response.eventId)
    }

    /** Decodes `calendar.create` response. */
    fun decodeCreateResponse(obj: JsonValue.Obj): CalendarCreateResponse =
        CalendarCreateResponse(obj.requireString(ContractNames.F_EVENT_ID))

    // calendar.update

    /** Encodes `calendar.update` request (write). */
    fun encodeUpdateRequest(request: CalendarUpdateRequest): JsonValue.Obj {
        validateUpdateRequest(request)
        return jsonObject {
            put(ContractNames.F_OP_KEY, request.opKey)
            put(ContractNames.F_EVENT_ID, request.eventId)
            put(ContractNames.F_SCOPE, request.scope.wire)
            put(ContractNames.F_INSTANCE_BEGIN_MS, request.instanceBeginMs)
            request.set?.let { set -> put(ContractNames.F_SET, encodeUpdateSet(set)) }
            request.clear?.let { clear -> putStrings(ContractNames.F_CLEAR, clear.map { it.wire }) }
        }
    }

    /** Decodes `calendar.update` request with the same validation. */
    fun decodeUpdateRequest(obj: JsonValue.Obj): CalendarUpdateRequest {
        val request = CalendarUpdateRequest(
            opKey = obj.requireString(ContractNames.F_OP_KEY),
            eventId = obj.requireString(ContractNames.F_EVENT_ID),
            scope = decodeStrictScope(obj.requireString(ContractNames.F_SCOPE)),
            instanceBeginMs = obj.requireLong(ContractNames.F_INSTANCE_BEGIN_MS),
            set = obj.objectOrNull(ContractNames.F_SET)?.let { decodeUpdateSet(it) },
            clear = obj.stringListOrNull(ContractNames.F_CLEAR)?.map { decodeClearField(it) },
        )
        validateUpdateRequest(request)
        return request
    }

    private fun decodeStrictScope(raw: String): UpdateScope =
        UpdateScope.fromWire(raw) ?: throw ContractFieldException(ContractNames.F_SCOPE, "unknown value")

    private fun decodeClearField(raw: String): ClearableField =
        ClearableField.fromWire(raw) ?: throw ContractFieldException(ContractNames.F_CLEAR, "unknown value")

    private fun encodeUpdateSet(set: CalendarUpdateSet): JsonValue.Obj = jsonObject {
        putIfPresent(ContractNames.F_TITLE, set.title)
        putIfPresent(ContractNames.F_BEGIN_MS, set.beginMs)
        putIfPresent(ContractNames.F_END_MS, set.endMs)
        putIfPresent(ContractNames.F_ALL_DAY, set.allDay)
        putIfPresent(ContractNames.F_TZ, set.tz)
        putIfPresent(ContractNames.F_LOCATION, set.location)
        putIfPresent(ContractNames.F_ALERT_MIN, set.alertMin)
        putIfPresent(ContractNames.F_AVAILABILITY, set.availability?.wire)
        putIfPresent(ContractNames.F_DESCRIPTION, set.description)
        putIfPresent(ContractNames.F_RRULE, set.rrule)
    }

    private fun decodeUpdateSet(obj: JsonValue.Obj): CalendarUpdateSet = CalendarUpdateSet(
        title = obj.stringOrNull(ContractNames.F_TITLE),
        beginMs = obj.longOrNull(ContractNames.F_BEGIN_MS),
        endMs = obj.longOrNull(ContractNames.F_END_MS),
        allDay = obj.boolOrNull(ContractNames.F_ALL_DAY),
        tz = obj.stringOrNull(ContractNames.F_TZ),
        location = obj.stringOrNull(ContractNames.F_LOCATION),
        alertMin = obj.intOrNull(ContractNames.F_ALERT_MIN),
        availability = obj.stringOrNull(ContractNames.F_AVAILABILITY)?.let { raw ->
            enumStrict(raw, ContractNames.F_AVAILABILITY, EventAvailability.entries) { it.wire }
        },
        description = obj.stringOrNull(ContractNames.F_DESCRIPTION),
        rrule = obj.stringOrNull(ContractNames.F_RRULE),
    )

    private fun validateUpdateRequest(request: CalendarUpdateRequest) {
        requireValidOpKey(request.opKey)
        requireValidId(request.eventId, ContractNames.F_EVENT_ID)
        requireWire(request.scope.wire, ContractNames.F_SCOPE)
        val set = request.set
        val clear = request.clear
        if (set == null && clear == null) throw ContractFieldException(ContractNames.F_SET, "one of set and clear is required")
        set?.let { validateUpdateSet(it) }
        if (clear != null && clear.isEmpty()) throw ContractFieldException(ContractNames.F_CLEAR, "clear must not be empty")
        if (set != null && clear != null) validateSetAndClearDisjoint(set, clear)
    }

    private fun validateSetAndClearDisjoint(set: CalendarUpdateSet, clear: List<ClearableField>) {
        if (set.location != null && ClearableField.LOCATION in clear) {
            failField(ContractNames.F_CLEAR, "location is both set and cleared")
        }
        if (set.alertMin != null && ClearableField.ALERT_MIN in clear) {
            failField(ContractNames.F_CLEAR, "alert_min is both set and cleared")
        }
        if (set.description != null && ClearableField.DESCRIPTION in clear) {
            failField(ContractNames.F_CLEAR, "description is both set and cleared")
        }
    }

    private fun validateUpdateSet(set: CalendarUpdateSet) {
        val hasField = listOf(
            set.title, set.beginMs, set.endMs, set.allDay, set.tz,
            set.location, set.alertMin, set.availability, set.description, set.rrule,
        ).any { it != null }
        if (!hasField) failField(ContractNames.F_SET, "set must contain at least one field")
        if ((set.beginMs == null) != (set.endMs == null)) {
            failField(ContractNames.F_END_MS, "begin_ms and end_ms are set together")
        }
        set.title?.let { requireCodePointRange(it, Limits.TEXT_EVENT_TITLE_MIN, Limits.TEXT_EVENT_TITLE_MAX, ContractNames.F_TITLE) }
        if (set.beginMs != null && set.endMs != null && set.endMs < set.beginMs) {
            failField(ContractNames.F_END_MS, "end_ms must be at least begin_ms")
        }
        validateUpdateAllDay(set)
        set.tz?.let { requireValidZone(it) }
        set.location?.let { requireMaxCodePoints(it, Limits.TEXT_LOCATION_MAX, ContractNames.F_LOCATION) }
        set.description?.let { requireMaxCodePoints(it, Limits.TEXT_DESCRIPTION_MAX, ContractNames.F_DESCRIPTION) }
        set.alertMin?.let { requireRange(it, Limits.ALERT_MIN_MIN, Limits.ALERT_MIN_MAX, ContractNames.F_ALERT_MIN) }
        set.availability?.let { requireWire(it.wire, ContractNames.F_AVAILABILITY) }
        set.rrule?.let { LinkRrule.parse(it, set.allDay) }
    }

    /**
     * LP.9: the `calendar.create` rules apply to the item as it will be after the change. When
     * `set` makes the item all-day, its new `begin_ms` and `end_ms` must be UTC midnights with
     * `end_ms` after `begin_ms` (LP.8).
     */
    private fun validateUpdateAllDay(set: CalendarUpdateSet) {
        if (set.allDay != true) return
        val begin = set.beginMs
        val end = set.endMs
        if (begin != null && !LinkTime.isUtcMidnight(begin)) {
            failField(ContractNames.F_BEGIN_MS, "all-day times must be UTC midnights")
        }
        if (end != null && !LinkTime.isUtcMidnight(end)) {
            failField(ContractNames.F_END_MS, "all-day times must be UTC midnights")
        }
        if (begin != null && end != null && end <= begin) {
            failField(ContractNames.F_END_MS, "all-day end_ms must be after begin_ms")
        }
    }

    /** Encodes `calendar.update` response. */
    fun encodeUpdateResponse(response: CalendarUpdateResponse): JsonValue.Obj = jsonObject {
        put(ContractNames.F_EVENT_ID, response.eventId)
    }

    /** Decodes `calendar.update` response. */
    fun decodeUpdateResponse(obj: JsonValue.Obj): CalendarUpdateResponse =
        CalendarUpdateResponse(obj.requireString(ContractNames.F_EVENT_ID))

    // calendar.delete

    /** Encodes `calendar.delete` request (write). */
    fun encodeDeleteRequest(request: CalendarDeleteRequest): JsonValue.Obj {
        validateDeleteRequest(request)
        return jsonObject {
            put(ContractNames.F_OP_KEY, request.opKey)
            put(ContractNames.F_EVENT_ID, request.eventId)
            put(ContractNames.F_SCOPE, request.scope.wire)
            putIfPresent(ContractNames.F_INSTANCE_BEGIN_MS, request.instanceBeginMs)
        }
    }

    /** Decodes `calendar.delete` request with the same validation. */
    fun decodeDeleteRequest(obj: JsonValue.Obj): CalendarDeleteRequest {
        val request = CalendarDeleteRequest(
            opKey = obj.requireString(ContractNames.F_OP_KEY),
            eventId = obj.requireString(ContractNames.F_EVENT_ID),
            scope = decodeStrictScope(obj.requireString(ContractNames.F_SCOPE)),
            instanceBeginMs = obj.longOrNull(ContractNames.F_INSTANCE_BEGIN_MS),
        )
        validateDeleteRequest(request)
        return request
    }

    private fun validateDeleteRequest(request: CalendarDeleteRequest) {
        requireValidOpKey(request.opKey)
        requireValidId(request.eventId, ContractNames.F_EVENT_ID)
        requireWire(request.scope.wire, ContractNames.F_SCOPE)
        if (request.scope == UpdateScope.THIS && request.instanceBeginMs == null) {
            throw ContractFieldException(ContractNames.F_INSTANCE_BEGIN_MS, "instance_begin_ms is required when scope is this")
        }
    }

    /** Encodes the empty `calendar.delete` response body. */
    fun encodeDeleteResponse(): JsonValue.Obj = JsonValue.Obj(emptyMap())

    /** Returns [obj] unchanged: the response body is empty in version 1 and unknown fields are ignored. */
    fun decodeDeleteResponse(obj: JsonValue.Obj): JsonValue.Obj = obj
}
