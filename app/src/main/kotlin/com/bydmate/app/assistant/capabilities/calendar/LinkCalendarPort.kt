package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.ports.CalendarEventsQuery
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneEventUpdateRequest
import com.bydmate.app.phonelink.PhoneEventsPage
import com.bydmate.app.phonelink.PhoneWriteScope

/**
 * [CalendarPort] over the phone link's [LinkCalendarSource].
 *
 * Operations are passed through unchanged: [LinkRpc] already retries a `busy` answer once after
 * the phone's `retry_after_ms` for every operation, writes included (Section 4.3.4, LP.6), so
 * this port adds no second retry. Writes stay idempotent by `opKey`; a write that times out is
 * never retried behind the proposal's back, and its retry reuses the same key.
 */
internal class LinkCalendarPort(private val source: LinkCalendarSource) : CalendarPort {

    override suspend fun calendars(): LinkResult<List<PhoneCalendar>> = source.calendars()

    override suspend fun events(query: CalendarEventsQuery): LinkResult<PhoneEventsPage> = source.events(
        fromMs = query.fromMs,
        toMs = query.toMs,
        tz = query.tz,
        calendarIds = query.calendarIds,
        query = query.query,
        kind = query.kind,
        limit = query.limit,
    )

    override suspend fun event(
        eventId: String,
        instanceBeginMs: Long?,
        notes: Boolean,
    ): LinkResult<PhoneEvent> = source.event(eventId = eventId, instanceBeginMs = instanceBeginMs, notes = notes)

    override suspend fun create(opKey: String, draft: PhoneEventDraft): LinkResult<PhoneEventRef> =
        source.create(opKey, draft)

    override suspend fun update(opKey: String, request: PhoneEventUpdateRequest): LinkResult<PhoneEventRef> =
        source.update(opKey, request)

    override suspend fun delete(
        opKey: String,
        eventId: String,
        scope: PhoneWriteScope,
        instanceBeginMs: Long?,
    ): LinkResult<Unit> = source.delete(
        opKey = opKey,
        eventId = eventId,
        scope = scope,
        instanceBeginMs = instanceBeginMs,
    )
}
