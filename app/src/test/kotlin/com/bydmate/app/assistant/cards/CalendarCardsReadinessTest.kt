package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionKind
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Calendar readiness cards (W-10/W-11, CAL-16, D-13): a `busy` event card shows only the
 * generic label and time (no title, place, leave line or buttons), an all-day event is dated
 * in UTC (LP.8) whatever the phone zone is, timed card clocks use the phone zone rather than
 * the JVM/car default (CAL-16), and a calendar-write confirmation card states a rename and
 * an all-day day (D-7).
 *
 * Logic verified: [EntityCardFactory.eventCard] / `listRow` and the v3 calendar-write lines
 * of [ConfirmationCardFactory] over directly built event entities and proposals.
 */
class CalendarCardsReadinessTest {

    private val amsterdam: ZoneId = ZoneId.of("Europe/Amsterdam")

    /** 09:00 UTC = 10:00 in Europe/Amsterdam = 17:00 in Asia/Shanghai. */
    private val startUtc09: Long = Instant.parse("2026-12-21T09:00:00Z").toEpochMilli()

    @Suppress("LongParameterList") // test fixture: one named knob per event field
    private fun event(
        title: String = "Dentist",
        startMs: Long = startUtc09,
        endMs: Long? = startMs + 3_600_000L,
        allDay: Boolean = false,
        location: String? = "Invented Street 1",
        lat: Double? = 52.10,
        lon: Double? = 5.13,
        leaveByMs: Long? = startMs - 25 * 60_000L,
        travelMin: Int? = 20,
    ): Entity.Event = Entity.Event(
        ref = EntityRef.of(EntityKind.EVENT, 1),
        level = EntityLevel.DETAIL,
        provenance = Provenance("calendar", "phone", 1L),
        instanceBeginMs = startMs,
        eventId = "evt-1",
        calendarId = "cal-1",
        title = title,
        startMs = startMs,
        endMs = endMs,
        allDay = allDay,
        location = location,
        lat = lat,
        lon = lon,
        organizerName = "Anna Boss",
        organizerIsDriver = false,
        organizerContactRef = EntityRef.of(EntityKind.CONTACT, 1),
        attendees = listOf(Entity.Attendee("Jan Bakker", EntityRef.of(EntityKind.CONTACT, 2))),
        leaveByMs = leaveByMs,
        travelMin = travelMin,
    )

    private fun calendarProposal(normalizedArguments: String): Proposal = Proposal(
        id = "p1",
        action = SensitiveActionKind.CALENDAR_WRITE,
        target = ActionTarget.CalendarWrite(key = "Dentist"),
        turnId = 1L,
        stagedAtMs = 0L,
        normalizedArguments = normalizedArguments,
    )

    @Test
    fun `busy event card hides the title, place, leave line and buttons`() {
        val card = EntityCardFactory(
            zone = { amsterdam },
            eventDetail = { CalendarDetailLevel.BUSY },
        ).eventCard("k1", event(title = "Hidden title sentinel"))

        assertEquals("Busy", card.title)
        assertTrue("the time still shows: ${card.primaryLine}", card.primaryLine.orEmpty().contains("10:00"))
        assertTrue("busy shows no place or leave line: ${card.secondaryLines}", card.secondaryLines.isEmpty())
        assertTrue("busy offers neither Navigate nor Call: ${card.buttons}", card.buttons.isEmpty())

        val row = EntityCardFactory(
            zone = { amsterdam },
            eventDetail = { CalendarDetailLevel.BUSY },
        ).listRow(1, event(title = "Hidden title sentinel")) as ListCardRow.Ref
        assertTrue(row.name.contains("Busy"))
        assertFalse(row.name.contains("Hidden"))
        assertTrue("busy row carries no place text: ${row.secondary}", row.secondary.isNullOrBlank())
    }

    @Test
    fun `all-day event card is dated in UTC, not in the phone zone`() {
        val start = Instant.parse("2026-12-22T00:00:00Z").toEpochMilli()
        // In America/New_York that instant is still 21 Dec local; LP.8 days are UTC dates.
        val card = EntityCardFactory(
            zone = { ZoneId.of("America/New_York") },
            eventDetail = { CalendarDetailLevel.FULL },
        ).eventCard(
            "k1",
            event(
                title = "Invented day off",
                startMs = start,
                endMs = start + 86_400_000L,
                allDay = true,
                location = null,
                lat = null,
                lon = null,
                leaveByMs = null,
                travelMin = null,
            ),
        )

        val line = card.primaryLine.orEmpty()
        assertTrue("an all-day card says so: $line", line.contains("all day"))
        assertTrue("the UTC day of month is shown: $line", line.contains("22"))
        assertFalse("the New York local day (21) must not be used: $line", line.contains("21"))
    }

    @Test
    fun `CAL-16 event card times use the phone zone, not the JVM default zone`() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val card = EntityCardFactory(
                zone = { amsterdam },
                eventDetail = { CalendarDetailLevel.FULL },
            ).eventCard("k1", event())

            val line = card.primaryLine.orEmpty()
            assertTrue("10:00-11:00 is the Amsterdam clock: $line", line.contains("10:00"))
            assertTrue(line.contains("11:00"))
            assertFalse("09:00 would be the UTC clock: $line", line.contains("09:00"))
            assertFalse("17:00 would be the JVM-default Shanghai clock: $line", line.contains("17:00"))
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test
    fun `confirmation card states the current and new titles for a rename`() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val args = JSONObject()
                .put(ProposalArguments.ACTION, ProposalArguments.ACTION_UPDATE)
                .put(ProposalArguments.TITLE, "New dentist name")
                .put(ProposalArguments.PREVIOUS_TITLE, "Dentist")
                .put(ProposalArguments.START_MS, startUtc09)
                .put(ProposalArguments.END_MS, startUtc09 + 3_600_000L)
                .put(ProposalArguments.PREVIOUS_START_MS, startUtc09)
                .put(ProposalArguments.PREVIOUS_END_MS, startUtc09 + 3_600_000L)
                .put(ProposalArguments.CALENDAR, "Personal")
            val card = ConfirmationCardFactory(zone = { amsterdam })
                .card("k1", calendarProposal(args.toString()), EntityStore())

            assertNotNull("a rename proposal must produce a card", card)
            val targetLine = card!!.targetLine.orEmpty()
            assertEquals("Dentist", targetLine.lines().first())
            assertTrue(
                "the rename is stated: $targetLine",
                targetLine.contains("Rename to 'New dentist name'"),
            )
            assertTrue("the time is the phone-zone clock: $targetLine", targetLine.contains("10:00"))
            assertFalse("17:00 would be the JVM-default Shanghai clock: $targetLine", targetLine.contains("17:00"))
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test
    fun `confirmation card dates an all-day event in UTC`() {
        val start = Instant.parse("2026-12-22T00:00:00Z").toEpochMilli()
        val args = JSONObject()
            .put(ProposalArguments.ACTION, "create")
            .put(ProposalArguments.TITLE, "Invented day off")
            .put(ProposalArguments.START_MS, start)
            .put(ProposalArguments.ALL_DAY, true)
            .put(ProposalArguments.CALENDAR, "Personal")
        // In America/New_York the start instant is still 21 Dec local; LP.8 days are UTC dates.
        val card = ConfirmationCardFactory(zone = { ZoneId.of("America/New_York") })
            .card("k1", calendarProposal(args.toString()), EntityStore())

        assertNotNull("an all-day create proposal must produce a card", card)
        val targetLine = card!!.targetLine.orEmpty()
        assertEquals("Invented day off", targetLine.lines().first())
        assertTrue("the card says all day: $targetLine", targetLine.contains("all day"))
        assertTrue("the UTC day of month is shown: $targetLine", targetLine.contains("22"))
        assertFalse("the New York local day (21) must not be used: $targetLine", targetLine.contains("21"))
    }
}
