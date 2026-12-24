package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CalendarCalendarsResponse
import com.bydmate.app.phonelink.protocol.CalendarCodecs
import com.bydmate.app.phonelink.protocol.CalendarEventsResponse
import com.bydmate.app.phonelink.protocol.CalendarItemKind
import com.bydmate.app.phonelink.protocol.EventAvailability
import com.bydmate.app.phonelink.protocol.EventStatus
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkCalendar
import com.bydmate.app.phonelink.protocol.LinkEvent
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SelfStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Calendar cache fill (first-exchange step 4) and AV-16 clearing of the cache itself.
 *
 * Logic verified: refresh fetches calendars before events and publishes both, a failure
 * keeps the previous contents and reports false, clearLinkContent (the unpairing path)
 * empties the cache, and items older than two hours are pruned by the gate rule.
 * Bugs documented: none.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkCalendarCacheTest {

    private class RecordingBackend(var fail: Boolean = false) : LinkBackend {
        val ops = mutableListOf<Operation>()

        override suspend fun call(
            capability: String?,
            op: Operation,
            body: JsonValue.Obj,
            write: Boolean,
        ): BackendOutcome {
            ops += op
            if (fail) return BackendOutcome.Err(LinkFailure(LinkStatus.FAILED))
            return BackendOutcome.Ok(
                when (op) {
                    Operation.CALENDAR_CALENDARS -> CalendarCodecs.encodeCalendarsResponse(
                        CalendarCalendarsResponse(
                            calendars = listOf(
                                LinkCalendar(
                                    calendarId = "cal-1",
                                    name = "Invented",
                                    accountName = "invented@example.invalid",
                                    accountType = "invented",
                                    writable = true,
                                    visible = true,
                                    primary = true,
                                ),
                            ),
                        ),
                    )

                    Operation.CALENDAR_EVENTS -> CalendarCodecs.encodeEventsResponse(
                        CalendarEventsResponse(
                            events = listOf(
                                LinkEvent(
                                    eventId = "evt-1",
                                    calendarId = "cal-1",
                                    title = "Invented event",
                                    beginMs = 1_800_000L,
                                    endMs = 2_700_000L,
                                    allDay = false,
                                    online = false,
                                    status = EventStatus.CONFIRMED,
                                    selfStatus = SelfStatus.ORGANIZER,
                                    attendees = emptyList(),
                                    attendeeCount = 0,
                                    recurring = false,
                                    availability = EventAvailability.BUSY,
                                    kind = CalendarItemKind.EVENT,
                                    hasNotes = false,
                                ),
                            ),
                            truncated = false,
                        ),
                    )

                    else -> JsonValue.Obj(emptyMap())
                },
            )
        }
    }

    @Test
    fun `refresh fetches calendars before events and publishes both`() = runTest {
        val backend = RecordingBackend()
        val router = LinkBackendRouter(real = backend, fake = null, debugEnabled = false)
        val source = LinkCalendarSource(router)
        val clockSync = LinkClockSync(wallClock = { 1_000_000L }, logWarn = {})
        clockSync.onPhoneTime(1_000_000L, "Europe/Amsterdam")
        val cache = LinkCalendarCache(
            source = source,
            pushBus = LinkPushBus(backgroundScope),
            clockSync = clockSync,
            contentGate = LinkContentGate(backgroundScope, wallClock = { 5_000L }),
            scope = backgroundScope,
            linkState = MutableStateFlow<LinkState>(LinkState.Disconnected),
            monotonicMs = { 0L },
            wallClock = { 5_000L },
        )
        assertTrue(cache.refresh())
        assertEquals(listOf(Operation.CALENDAR_CALENDARS, Operation.CALENDAR_EVENTS), backend.ops)
        assertEquals(listOf("cal-1"), cache.calendars.value.map { it.calendarId })
        assertEquals(listOf("evt-1"), cache.events.value.map { it.eventId })
        assertEquals(5_000L, cache.updatedAtMs.value)

        // AV-16 boundary: production prunes only when age is strictly greater than
        // MAX_ITEM_AGE_MS, so exactly at the bound nothing is pruned...
        cache.pruneLinkContent(5_000L + LinkContentGate.MAX_ITEM_AGE_MS, LinkContentGate.MAX_ITEM_AGE_MS)
        assertEquals(listOf("evt-1"), cache.events.value.map { it.eventId })
        // ...and one millisecond past the bound the items prune away.
        cache.pruneLinkContent(5_000L + LinkContentGate.MAX_ITEM_AGE_MS + 1, LinkContentGate.MAX_ITEM_AGE_MS)
        assertEquals(emptyList<String>(), cache.events.value.map { it.eventId })

        assertTrue(cache.refresh())
        cache.clearLinkContent()
        assertTrue(cache.calendars.value.isEmpty())
        assertTrue(cache.events.value.isEmpty())
        assertEquals(0L, cache.updatedAtMs.value)
    }

    @Test
    fun `a failed refresh reports false and keeps the previous contents`() = runTest {
        val backend = RecordingBackend()
        val router = LinkBackendRouter(real = backend, fake = null, debugEnabled = false)
        val cache = LinkCalendarCache(
            source = LinkCalendarSource(router),
            pushBus = LinkPushBus(backgroundScope),
            clockSync = LinkClockSync(wallClock = { 1_000_000L }, logWarn = {}),
            contentGate = LinkContentGate(backgroundScope, wallClock = { 5_000L }),
            scope = backgroundScope,
            linkState = MutableStateFlow<LinkState>(LinkState.Disconnected),
            monotonicMs = { 0L },
            wallClock = { 5_000L },
        )
        assertTrue(cache.refresh())
        backend.fail = true
        assertTrue(!cache.refresh())
        assertEquals(listOf("cal-1"), cache.calendars.value.map { it.calendarId })
        assertEquals(listOf("evt-1"), cache.events.value.map { it.eventId })
    }
}
