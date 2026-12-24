package com.bydmate.app.assistant.ports

import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneEventUpdateRequest
import com.bydmate.app.phonelink.PhoneEventsPage
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneWriteScope

/**
 * The window and filters of a `calendar.events` query (LP.9): occurrences matching
 * `[fromMs, toMs)`, on [calendarIds] (all visible calendars when null), matching [query] and
 * [kind], capped at [limit].
 */
data class CalendarEventsQuery(
    val fromMs: Long,
    val toMs: Long,
    val tz: String? = null,
    val calendarIds: List<String>? = null,
    val query: String? = null,
    val kind: PhoneItemKind? = null,
    val limit: Int = AssistantContract.CALENDAR_EVENTS_LIMIT_DEFAULT,
)

/**
 * The driver's phone calendar behind the head unit (Section 4.4, Section 4.3.5): the v3 port
 * over `LinkCalendarSource`, so calendar capabilities never see contract messages or `LinkRpc`.
 *
 * Every operation answers with [LinkResult]: a typed link status (`phone_unavailable`,
 * `permission_missing`, `not_found`, `outcome_unknown`, `has_attendees`, `not_organizer`,
 * `read_only_calendar`, `clock_mismatch`, `failed`) is carried through unchanged and mapped to
 * tool results by the capability (Section 4.3.4). Writes are idempotent by [opKey]: a retry with
 * the same key and parameters reuses the phone's earlier answer, which comes back replayed
 * ([LinkResult.status] `already_done`).
 */
interface CalendarPort {
    /** The phone's calendars with writability and visibility flags. */
    suspend fun calendars(): LinkResult<List<PhoneCalendar>>

    /** Expanded event instances for [query]. */
    suspend fun events(query: CalendarEventsQuery): LinkResult<PhoneEventsPage>

    /** One event instance; [notes] asks the phone for its notes (third-party text). */
    suspend fun event(
        eventId: String,
        instanceBeginMs: Long? = null,
        notes: Boolean = false,
    ): LinkResult<PhoneEvent>

    /** Creates an event with the proposal's idempotency key and returns the new event's id. */
    suspend fun create(opKey: String, draft: PhoneEventDraft): LinkResult<PhoneEventRef>

    /** Updates one occurrence ([PhoneWriteScope.THIS]) or the whole series ([PhoneWriteScope.ALL]). */
    suspend fun update(opKey: String, request: PhoneEventUpdateRequest): LinkResult<PhoneEventRef>

    /** Deletes one occurrence or the whole series with the proposal's idempotency key. */
    suspend fun delete(
        opKey: String,
        eventId: String,
        scope: PhoneWriteScope,
        instanceBeginMs: Long? = null,
    ): LinkResult<Unit>
}
