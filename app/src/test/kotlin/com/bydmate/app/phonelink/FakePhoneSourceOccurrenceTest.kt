package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CalendarCodecs
import com.bydmate.app.phonelink.protocol.CalendarEventRequest
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bench fake phone accepts a later occurrence of a repeating event, as the real phone does
 * (link:L10). The series starts a week before the Dutch clock change, so "same local time" is not
 * a whole number of days in milliseconds.
 */
class FakePhoneSourceOccurrenceTest {

    private val zone = ZoneId.of("Europe/Amsterdam")

    private fun at(day: Int, hour: Int): Long =
        ZonedDateTime.of(2026, 10, day, hour, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun `L10 a later start at the same local time is an occurrence, other times are not`() = runTest {
        val fake = FakePhoneSource(LinkPushBus(backgroundScope)) { 0L }
        fake.call(
            null,
            Operation.SESSION_HELLO,
            SessionCodecs.encodeHelloRequest(SessionHelloRequest(carVersion = "3.0.0")),
            write = false,
        )
        val series = fake.injectCalendarEvent(
            title = "Teamoverleg",
            beginMs = at(20, 9),
            endMs = at(20, 10),
            tz = zone.id,
            rrule = "FREQ=WEEKLY",
        )

        suspend fun occurrence(beginMs: Long): BackendOutcome = fake.call(
            null,
            Operation.CALENDAR_EVENT,
            CalendarCodecs.encodeEventRequest(CalendarEventRequest(series.eventId, instanceBeginMs = beginMs)),
            write = false,
        )

        val nextWeek = occurrence(at(27, 9))
        assertTrue("$nextWeek", nextWeek is BackendOutcome.Ok)
        assertEquals(
            at(27, 9),
            CalendarCodecs.decodeEventResponse((nextWeek as BackendOutcome.Ok).body).event.beginMs,
        )
        for (notAStart in listOf(at(27, 11), at(13, 9))) {
            val answer = occurrence(notAStart)
            assertEquals(LinkStatus.NOT_FOUND, (answer as BackendOutcome.Err).failure.status)
        }
    }
}
