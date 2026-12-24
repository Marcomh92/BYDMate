package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CalendarCodecs
import com.bydmate.app.phonelink.protocol.CalendarCreateRequest
import com.bydmate.app.phonelink.protocol.CalendarDeleteRequest
import com.bydmate.app.phonelink.protocol.CalendarEventRequest
import com.bydmate.app.phonelink.protocol.CalendarEventsRequest
import com.bydmate.app.phonelink.protocol.CalendarUpdateRequest
import com.bydmate.app.phonelink.protocol.CalendarUpdateSet
import com.bydmate.app.phonelink.protocol.ClearableField
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.UpdateScope

/**
 * Calendar operations over the phone link (`calendar.*`, LP.9; plan section 4.3.5).
 *
 * Every call returns a [LinkResult] with domain models or a [LinkFailure] in the tool-result
 * vocabulary of plan section 4.3.4. Write operations take an `op_key` created by [LinkOpKeys]
 * when the driver approved the action; a retry reuses the same key and parameters, and a response
 * with `replayed: true` reports [LinkStatus.ALREADY_DONE] as its `LinkResult.status` (S74).
 */
class LinkCalendarSource internal constructor(private val backend: LinkBackendRouter) {

    /** The calendars on the phone, with the phone's `account_name` for settings screens only. */
    suspend fun calendars(): LinkResult<List<PhoneCalendar>> = backend.encodeExecute(
        capability = CAPABILITY,
        op = Operation.CALENDAR_CALENDARS,
        write = false,
        encode = { CalendarCodecs.encodeCalendarsRequest() },
        decode = { CalendarCodecs.decodeCalendarsResponse(it).calendars.map { calendar -> calendar.toPhone() } },
    )

    /**
     * Occurrences matching `[fromMs, toMs)` (LP.8/LP.9); the window is at most 31 days.
     *
     * [tz] defaults to the phone's time zone; [calendarIds] defaults to the calendars visible on
     * the phone; [kind] filters events or time reminders; [limit] applies after every filter.
     */
    @Suppress("LongParameterList")
    suspend fun events(
        fromMs: Long,
        toMs: Long,
        tz: String? = null,
        calendarIds: List<String>? = null,
        query: String? = null,
        kind: PhoneItemKind? = null,
        limit: Int = Limits.CALENDAR_EVENTS_LIMIT_DEFAULT,
    ): LinkResult<PhoneEventsPage> = backend.encodeExecute(
        capability = CAPABILITY,
        op = Operation.CALENDAR_EVENTS,
        write = false,
        encode = {
            CalendarCodecs.encodeEventsRequest(
                CalendarEventsRequest(
                    fromMs = fromMs,
                    toMs = toMs,
                    tz = tz,
                    calendarIds = calendarIds,
                    query = query,
                    kind = kind?.toProtocol(),
                    limit = limit,
                ),
            )
        },
        decode = { body ->
            val response = CalendarCodecs.decodeEventsResponse(body)
            PhoneEventsPage(response.events.map { it.toPhone() }, response.truncated)
        },
    )

    /** One occurrence by [eventId] and optional [instanceBeginMs]; [notes] requests the description. */
    suspend fun event(eventId: String, instanceBeginMs: Long? = null, notes: Boolean = false): LinkResult<PhoneEvent> =
        backend.encodeExecute(
            capability = CAPABILITY,
            op = Operation.CALENDAR_EVENT,
            write = false,
            encode = { CalendarCodecs.encodeEventRequest(CalendarEventRequest(eventId, instanceBeginMs, notes)) },
            decode = { CalendarCodecs.decodeEventResponse(it).event.toPhone() },
        )

    /** Creates an event (write, `calendar.create`). */
    suspend fun create(opKey: String, draft: PhoneEventDraft): LinkResult<PhoneEventRef> = backend.encodeExecute(
        capability = CAPABILITY,
        op = Operation.CALENDAR_CREATE,
        write = true,
        encode = {
            CalendarCodecs.encodeCreateRequest(
                CalendarCreateRequest(
                    opKey = opKey,
                    calendarId = draft.calendarId,
                    title = draft.title,
                    beginMs = draft.beginMs,
                    endMs = draft.endMs,
                    tz = draft.tz,
                    allDay = draft.allDay,
                    location = draft.location,
                    rrule = draft.rrule,
                    alertMin = draft.alertMin,
                    availability = draft.availability.toProtocol(),
                    kind = draft.kind.toProtocol(),
                    description = draft.description,
                ),
            )
        },
        decode = { PhoneEventRef(CalendarCodecs.decodeCreateResponse(it).eventId) },
    )

    /** Changes one occurrence or the whole series (write, `calendar.update`). */
    suspend fun update(opKey: String, request: PhoneEventUpdateRequest): LinkResult<PhoneEventRef> =
        backend.encodeExecute(
            capability = CAPABILITY,
            op = Operation.CALENDAR_UPDATE,
            write = true,
            encode = {
                val changes = request.changes
                CalendarCodecs.encodeUpdateRequest(
                    CalendarUpdateRequest(
                        opKey = opKey,
                        eventId = request.eventId,
                        scope = request.scope.toProtocol(),
                        instanceBeginMs = request.instanceBeginMs,
                        set = changes.toProtocolSet(),
                        clear = changes.clear.map { it.toProtocol() }.takeIf { it.isNotEmpty() },
                    ),
                )
            },
            decode = { PhoneEventRef(CalendarCodecs.decodeUpdateResponse(it).eventId) },
        )

    /** Deletes one occurrence or the whole series (write, `calendar.delete`). */
    suspend fun delete(
        opKey: String,
        eventId: String,
        scope: PhoneWriteScope,
        instanceBeginMs: Long? = null,
    ): LinkResult<Unit> = backend.encodeExecute(
        capability = CAPABILITY,
        op = Operation.CALENDAR_DELETE,
        write = true,
        encode = { CalendarCodecs.encodeDeleteRequest(CalendarDeleteRequest(opKey, eventId, scope.toProtocol(), instanceBeginMs)) },
        decode = { CalendarCodecs.decodeDeleteResponse(it); Unit },
    )

    companion object {
        const val CAPABILITY = ContractNames.CAP_CALENDAR
    }
}

private fun PhoneWriteScope.toProtocol(): UpdateScope = when (this) {
    PhoneWriteScope.THIS -> UpdateScope.THIS
    PhoneWriteScope.ALL -> UpdateScope.ALL
}

private fun PhoneClearableField.toProtocol(): ClearableField = when (this) {
    PhoneClearableField.LOCATION -> ClearableField.LOCATION
    PhoneClearableField.ALERT_MIN -> ClearableField.ALERT_MIN
    PhoneClearableField.DESCRIPTION -> ClearableField.DESCRIPTION
}

private fun PhoneEventChanges.toProtocolSet(): CalendarUpdateSet? {
    val set = CalendarUpdateSet(
        title = title,
        beginMs = beginMs,
        endMs = endMs,
        allDay = allDay,
        tz = tz,
        location = location,
        alertMin = alertMin,
        availability = availability?.toProtocol(),
        description = description,
        rrule = rrule,
    )
    val hasAny = title != null || beginMs != null || endMs != null || allDay != null || tz != null ||
        location != null || alertMin != null || availability != null || description != null || rrule != null
    return if (hasAny) set else null
}
