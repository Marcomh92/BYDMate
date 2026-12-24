package com.bydmate.app.phonelink.protocol

/** Event `status` of the calendar event object; [OTHER] is any unknown value (LP.6). */
enum class EventStatus(val wire: String?) {
    CONFIRMED(ContractNames.EVENT_STATUS_CONFIRMED),
    TENTATIVE(ContractNames.EVENT_STATUS_TENTATIVE),
    CANCELLED(ContractNames.EVENT_STATUS_CANCELLED),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): EventStatus = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** The user's own reply on an event (`self_status`); [OTHER] is any unknown value. */
enum class SelfStatus(val wire: String?) {
    ORGANIZER(ContractNames.SELF_STATUS_ORGANIZER),
    ACCEPTED(ContractNames.SELF_STATUS_ACCEPTED),
    TENTATIVE(ContractNames.SELF_STATUS_TENTATIVE),
    DECLINED(ContractNames.SELF_STATUS_DECLINED),
    INVITED(ContractNames.SELF_STATUS_INVITED),
    NONE(ContractNames.SELF_STATUS_NONE),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): SelfStatus = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** An attendee's reply status on an event; [OTHER] is any unknown value. */
enum class AttendeeStatus(val wire: String?) {
    ACCEPTED(ContractNames.ATTENDEE_STATUS_ACCEPTED),
    TENTATIVE(ContractNames.ATTENDEE_STATUS_TENTATIVE),
    DECLINED(ContractNames.ATTENDEE_STATUS_DECLINED),
    INVITED(ContractNames.ATTENDEE_STATUS_INVITED),
    NONE(ContractNames.ATTENDEE_STATUS_NONE),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): AttendeeStatus = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** Event `availability`; [OTHER] is any unknown value in a response. */
enum class EventAvailability(val wire: String?) {
    BUSY(ContractNames.AVAILABILITY_BUSY),
    FREE(ContractNames.AVAILABILITY_FREE),
    TENTATIVE(ContractNames.AVAILABILITY_TENTATIVE),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): EventAvailability = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** Event `kind`: an ordinary event or a reminder item created by BYDMate; [OTHER] is unknown. */
enum class CalendarItemKind(val wire: String?) {
    EVENT(ContractNames.ITEM_KIND_EVENT),
    REMINDER(ContractNames.ITEM_KIND_REMINDER),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): CalendarItemKind = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** `calendar.update` / `calendar.delete` scope (request only). */
enum class UpdateScope(val wire: String) {
    THIS(ContractNames.SCOPE_THIS),
    ALL(ContractNames.SCOPE_ALL),
    ;

    companion object {
        /** The scope named [raw], or null when unknown. */
        fun fromWire(raw: String): UpdateScope? = entries.firstOrNull { it.wire == raw }
    }
}

/** Fields `calendar.update.clear` may remove (request only). */
enum class ClearableField(val wire: String) {
    LOCATION(ContractNames.CLEAR_LOCATION),
    ALERT_MIN(ContractNames.CLEAR_ALERT_MIN),
    DESCRIPTION(ContractNames.CLEAR_DESCRIPTION),
    ;

    companion object {
        /** The field named [raw], or null when unknown. */
        fun fromWire(raw: String): ClearableField? = entries.firstOrNull { it.wire == raw }
    }
}

/** A calendar object of `calendar.calendars` (LP.9). */
data class LinkCalendar(
    val calendarId: String,
    val name: String,
    val accountName: String,
    val accountType: String,
    val writable: Boolean,
    val visible: Boolean,
    val primary: Boolean,
    val color: String? = null,
)

/** The `organizer` of an event; [self] says whether the user is the organizer. */
data class EventOrganizer(val self: Boolean, val name: String? = null)

/** One attendee of an event; [contact] is present when a phone contact with a number matches. */
data class EventAttendee(
    val self: Boolean,
    val status: AttendeeStatus,
    val name: String? = null,
    val contact: LinkContact? = null,
)

/** One occurrence of a calendar event (LP.9 Event object). */
data class LinkEvent(
    val eventId: String,
    val calendarId: String,
    val title: String,
    val beginMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val online: Boolean,
    val status: EventStatus,
    val selfStatus: SelfStatus,
    val attendees: List<EventAttendee>,
    val attendeeCount: Int,
    val recurring: Boolean,
    val availability: EventAvailability,
    val kind: CalendarItemKind,
    val hasNotes: Boolean,
    val tz: String? = null,
    val location: String? = null,
    val organizer: EventOrganizer? = null,
    val rrule: String? = null,
    val alertMin: Int? = null,
    val notes: String? = null,
)

/** `calendar.calendars` response; [truncated] is true when the phone shortened the list (LP.6 Size). */
data class CalendarCalendarsResponse(val calendars: List<LinkCalendar>, val truncated: Boolean = false)

/** `calendar.events` request. */
data class CalendarEventsRequest(
    val fromMs: Long,
    val toMs: Long,
    val tz: String? = null,
    val calendarIds: List<String>? = null,
    val query: String? = null,
    val kind: CalendarItemKind? = null,
    val limit: Int = Limits.CALENDAR_EVENTS_LIMIT_DEFAULT,
)

/** `calendar.events` response. */
data class CalendarEventsResponse(val events: List<LinkEvent>, val truncated: Boolean)

/** `calendar.event` request. */
data class CalendarEventRequest(
    val eventId: String,
    val instanceBeginMs: Long? = null,
    val notes: Boolean = false,
)

/** `calendar.event` response. */
data class CalendarEventResponse(val event: LinkEvent)

/** `calendar.create` request (write). */
data class CalendarCreateRequest(
    val opKey: String,
    val calendarId: String,
    val title: String,
    val beginMs: Long,
    val endMs: Long,
    val tz: String,
    val allDay: Boolean = false,
    val location: String? = null,
    val rrule: String? = null,
    val alertMin: Int? = null,
    val availability: EventAvailability = EventAvailability.BUSY,
    val kind: CalendarItemKind = CalendarItemKind.EVENT,
    val description: String? = null,
)

/** `calendar.create` response. */
data class CalendarCreateResponse(val eventId: String)

/** The `set` object of `calendar.update`; absent members are left unchanged. */
data class CalendarUpdateSet(
    val title: String? = null,
    val beginMs: Long? = null,
    val endMs: Long? = null,
    val allDay: Boolean? = null,
    val tz: String? = null,
    val location: String? = null,
    val alertMin: Int? = null,
    val availability: EventAvailability? = null,
    val description: String? = null,
    val rrule: String? = null,
)

/** `calendar.update` request (write). */
data class CalendarUpdateRequest(
    val opKey: String,
    val eventId: String,
    val scope: UpdateScope,
    val instanceBeginMs: Long,
    val set: CalendarUpdateSet? = null,
    val clear: List<ClearableField>? = null,
)

/** `calendar.update` response. */
data class CalendarUpdateResponse(val eventId: String)

/** `calendar.delete` request (write); [instanceBeginMs] is required when [scope] is [UpdateScope.THIS]. */
data class CalendarDeleteRequest(
    val opKey: String,
    val eventId: String,
    val scope: UpdateScope,
    val instanceBeginMs: Long? = null,
)
