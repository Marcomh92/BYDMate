package com.bydmate.app.assistant.ports

import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneCalendar
import java.time.ZoneId

/** Why a read result has no leave-by for some events (Section 4.4.4). */
enum class LeaveNotice {
    /** No Google Maps API key is set, so no travel time can be measured. */
    NO_MAPS_KEY,

    /** A location text could not be resolved to a point, so leave-by is unknown. */
    LOCATION_UNRESOLVED,

    /** A location was not looked up because this read's geocode budget was used up. */
    LOCATION_DEFERRED,
}

/**
 * One event in a read result: the entity registered in the store, whether the leave-by uses
 * current traffic rather than a departure estimate, and the leave-by notice for this event.
 */
data class ReadEvent(
    val event: Entity.Event,
    val trafficNow: Boolean,
    val notice: LeaveNotice? = null,
)

/** The result of a calendar agenda read. */
sealed interface AgendaOutcome {
    /**
     * [events] are the shown events (capped by the caller's limit), [total] counts every matching
     * event in the window, and [notices] lists the leave-by reasons met while enriching.
     */
    data class Events(
        val events: List<ReadEvent>,
        val total: Int,
        val notices: Set<LeaveNotice>,
    ) : AgendaOutcome

    /** The read failed with a link failure (mapped to a tool status by the caller). */
    data class Failure(val failure: LinkFailure) : AgendaOutcome
}

/** The result of a single-event read. */
sealed interface EventReadOutcome {
    /** The event was fetched from the phone and enriched with its place and leave-by. */
    data class Found(val read: ReadEvent) : EventReadOutcome

    /** The ref is unknown or the event no longer exists on the phone. */
    data object None : EventReadOutcome

    /** The phone read failed with a link failure. */
    data class Failure(val failure: LinkFailure) : EventReadOutcome
}

/**
 * The calendar reads and local calendar settings behind the calendar capabilities and the
 * drive-start briefing (Section 4.4). Implemented by `CalendarService` over [CalendarPort],
 * the cached phone calendar and the leave-by resolver, so callers depend on the read contract
 * only.
 */
@Suppress("LongParameterList") // the agenda window, filter, cap, entity context and turn are distinct inputs
interface CalendarReadPort {
    /** The phone's time zone when the link reported one; the car's zone otherwise. */
    fun phoneZone(): ZoneId

    /**
     * The effective detail level of [calendarId] (D-13, G6): a stored level wins and an
     * unconfigured id on a restricted account starts as busy.
     */
    fun detailLevel(calendarId: String?): CalendarDetailLevel

    /** The phone's calendars, with writability and visibility flags. */
    suspend fun calendars(): LinkResult<List<PhoneCalendar>>

    /**
     * Reads the agenda in `[fromMs, toMs]`: events visible in the settings, excluding declined,
     * cancelled and non-calendar items, filtered by [query], sorted by start with all-day first.
     * The first [limit] events are registered in [store] and enriched with their place and
     * leave-by; [total] is the number of matching events. Times resolve with [phoneZone].
     */
    suspend fun readAgenda(
        fromMs: Long,
        toMs: Long,
        query: String?,
        limit: Int,
        store: EntityStore,
        turnId: Long,
    ): AgendaOutcome

    /**
     * Reads one event by [ref] from the phone, keeping the ref, and enriches it with its place
     * and leave-by. [details] asks the phone for the notes; the event is then third-party text
     * too (the caller marks the result untrusted). Returns [EventReadOutcome.None] when the ref
     * is unknown or the phone answers `not_found`.
     */
    suspend fun readEvent(
        ref: EntityRef,
        store: EntityStore,
        turnId: Long,
        details: Boolean,
    ): EventReadOutcome
}
