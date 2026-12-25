package com.bydmate.app.data.reminders

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneWriteScope
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.StateFlow

/** Outcome of choosing the phone calendar for reminders (Section 4.4.1). */
sealed interface CalendarChoice {
    /** A calendar id is set or chosen. */
    data class Selected(val calendarId: String) : CalendarChoice

    /** The phone has no writable calendar to use. */
    data object NoCalendar : CalendarChoice

    /** The phone could not answer; [status] is the link failure status. */
    data class Unavailable(val status: LinkStatus) : CalendarChoice
}

/**
 * The phone-calendar side of time reminders (Section 4.5.2): the `calendar.create` item of the
 * reminder calendar, its verification and deletion, and the phone's time zone and clock.
 *
 * A reminder item is a point-in-time item (`alert_min` 0, availability free, `kind` reminder)
 * whose length is the `calendar_reminder_minutes` setting (0 by default) and whose repeat is the
 * reminder's RRULE. Only the configured reminder calendar, or else the writable non-work default
 * of the phone, is used. Section 4.4.1 defines no automatic default for new events (that flow
 * asks `choose_calendar`), but the reminders schema has no such result, so the phone's primary
 * writable non-work calendar is the pragmatic fallback for reminders; `isWorkAccount` matches
 * account keywords and can misfire on accounts whose name merely contains one (P14-U1/U2 docs).
 */
class ReminderCalendarGateway(
    private val calendars: LinkCalendarSource,
    private val linkClient: LinkClient,
    private val settings: AssistantSettings,
    private val defaultZone: ZoneId = ZoneId.systemDefault(),
    private val phoneTime: PhoneTimeSource? = null,
    private val phoneContent: PhoneContentAccess? = null,
) {
    /** The live link state of the paired phone; a `Connected` emission marks a new session to sync. */
    val linkState: StateFlow<LinkState> get() = linkClient.state

    /** True when the paired phone has a live link session. */
    fun isConnected(): Boolean = linkClient.state.value is LinkState.Connected

    /**
     * The phone's time zone when synced, else the given fallback zone. Uses the shared D-4
     * [PhoneTimeSource] when supplied.
     */
    fun phoneZone(): ZoneId {
        phoneTime?.let { return it.calendarZone() }
        val id = linkClient.phoneTz() ?: return defaultZone
        return runCatching { ZoneId.of(id) }.getOrDefault(defaultZone)
    }

    /**
     * The phone-aligned clock (D-4): phone now with its known clock offset when [phoneTime] is
     * supplied, earlier the phone estimate while connected, else the car's wall clock.
     */
    fun nowMs(): Long {
        phoneTime?.let { return it.phoneNowMs() }
        if (isConnected()) {
            val phoneNow = runCatching { linkClient.phoneNowMs() }.getOrDefault(0L)
            if (phoneNow > 0L) return phoneNow
        }
        return System.currentTimeMillis()
    }

    /**
     * The calendar for reminders: `calendar_reminder_id` (falling back to the calendar for new
     * events), or else the phone's primary writable visible calendar, or else its first writable
     * visible non-work calendar.
     */
    suspend fun resolveCalendarId(): CalendarChoice {
        if (!phoneContent.allowsCalendar()) return CalendarChoice.Unavailable(LinkStatus.PERMISSION_MISSING)
        val configured = (settings.calendarReminderId() ?: settings.calendarWriteId())?.trim()?.takeIf { it.isNotEmpty() }
        if (configured != null) return CalendarChoice.Selected(configured)
        return when (val result = calendars.calendars()) {
            is LinkResult.Ok -> {
                val usable = result.value.filter { it.writable && it.visible && !isWorkAccount(it) }
                val chosen = usable.firstOrNull { it.primary } ?: usable.firstOrNull()
                if (chosen != null) CalendarChoice.Selected(chosen.calendarId) else CalendarChoice.NoCalendar
            }
            is LinkResult.Err -> when (result.failure.status) {
                LinkStatus.PHONE_UNAVAILABLE -> CalendarChoice.Unavailable(LinkStatus.PHONE_UNAVAILABLE)
                else -> CalendarChoice.Unavailable(result.failure.status)
            }
        }
    }

    /** The `calendar.create` draft of a time reminder with [text], start and repeat. */
    fun draft(text: String, beginMs: Long, rrule: String?, calendarId: String): PhoneEventDraft {
        val minutes = settings.calendarReminderMinutes().coerceAtLeast(0)
        return PhoneEventDraft(
            calendarId = calendarId,
            title = text,
            beginMs = beginMs,
            endMs = beginMs + TimeUnit.MINUTES.toMillis(minutes.toLong()),
            tz = phoneZone().id,
            allDay = false,
            location = null,
            rrule = rrule,
            alertMin = 0,
            availability = PhoneAvailability.FREE,
            kind = PhoneItemKind.REMINDER,
            description = null,
        )
    }

    /** The `calendar.create` draft of the stored time reminder [row]. */
    fun draft(row: ReminderEntity, calendarId: String): PhoneEventDraft =
        draft(row.text, row.atMs ?: 0L, row.rrule, calendarId)

    /**
     * Creates the reminder item on the phone with the idempotency key [opKey]. Fails with
     * `permission_missing` while calendar content is switched off (D-1), like every phone call here.
     */
    suspend fun create(opKey: String, draft: PhoneEventDraft): LinkResult<PhoneEventRef> =
        ifAllowed { calendars.create(opKey, draft) }

    /**
     * Reads one phone item by [eventId]; used to verify restored and indexed time reminders.
     * While calendar content is switched off (D-1) no phone event is fetched and the call fails
     * with `permission_missing`, so a phone event title can never be persisted into a car row.
     */
    suspend fun event(eventId: String): LinkResult<PhoneEvent> = ifAllowed { calendars.event(eventId) }

    /** Deletes the whole reminder series [eventId] with the idempotency key [opKey]. */
    suspend fun delete(opKey: String, eventId: String): LinkResult<Unit> =
        ifAllowed { calendars.delete(opKey, eventId, PhoneWriteScope.ALL) }

    private suspend fun <T> ifAllowed(call: suspend () -> LinkResult<T>): LinkResult<T> =
        if (phoneContent.allowsCalendar()) call() else LinkResult.Err(LinkFailure(LinkStatus.PERMISSION_MISSING))
}

/** True when [calendar] is an Exchange or work account, which reminders never use as their calendar. */
private fun isWorkAccount(calendar: PhoneCalendar): Boolean {
    val type = calendar.accountType.lowercase(Locale.ROOT)
    val name = calendar.accountName.lowercase(Locale.ROOT)
    return type.contains("exchange") || type.contains("work") || type.contains(".eas") ||
        name.contains("exchange") || name.contains("work")
}

/** True while calendar content is switched on (D-1); assumed on for direct test callers. */
private fun PhoneContentAccess?.allowsCalendar(): Boolean = this?.allows(PhoneContentKind.CALENDAR) ?: true
