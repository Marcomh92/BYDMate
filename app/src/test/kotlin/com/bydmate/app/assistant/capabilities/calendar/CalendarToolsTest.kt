package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalOutcome
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneAttendee
import com.bydmate.app.phonelink.PhoneAttendeeStatus
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneEventsPage
import com.bydmate.app.phonelink.PhoneOrganizer
import com.bydmate.app.phonelink.protocol.Limits
import io.mockk.every
import io.mockk.mockk
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `calendar` and `calendar_change` tools plus their planning helpers (P10-T1): agenda
 * payloads with the 8-event cap and `total`, detail levels, `traffic:"now"`, untrusted marking
 * of third-party events and of detail notes, `phone_unavailable`, ref reads; `choose_calendar`
 * and the named/default resolution, proposals with summaries and conflicts, `not_organizer` and
 * `has_attendees` refusals, the `clock_mismatch` write refusal, the first confirmed create
 * becoming the default calendar, and the `when` window resolver.
 *
 * Logic verified: `CalendarTool`, `CalendarChangeTool`, `CalendarWriteHandler`,
 * `resolveWritableCalendar`, `loadChangeableEvent`, `findConflicts`, `CalendarWindowResolver`.
 */
class CalendarToolsTest {

    private class ToolHarness {
        val harness = CalendarHarness()
        val clock = FakeClock(startMs = CalendarHarness.T0)
        val gate = SensitiveActionGate(
            com.bydmate.app.assistant.entities.PresentationLog(clock::nowMs),
            clock::nowMs,
        )
        val store = EntityStore()
        val tool = CalendarTool(
            harness.service,
            com.bydmate.app.assistant.testkit.FakePhoneTimeSource.overLinkClockSync(harness.clockSync),
        )
        val changeTool = CalendarChangeTool(
            port = harness.port,
            settings = harness.settings,
            clockSync = harness.clockSync,
            service = harness.service,
            store = CalendarWriteStore { CalendarHarness.T0 },
        )

        fun context(): ToolContext = ToolContext(
            origin = ToolOrigin.VOICE,
            turnId = "1",
            attachments = mapOf(
                CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                    turnId = 1L,
                    entities = store,
                    gate = gate,
                    memoryGuard = MemoryWriteGuard(),
                ),
            ),
        )
    }

    private fun payload(result: com.bydmate.app.assistant.tools.ToolResult): JSONObject =
        JSONObject(result.json)

    private fun seedAgenda(h: CalendarHarness, count: Int) {
        h.port.eventsPage = PhoneEventsPage(
            (1..count).map { i ->
                phoneEvent(eventId = "evt-$i", beginMs = CalendarHarness.T0 + i * 3_600_000L)
            },
            truncated = false,
        )
    }

    @Test
    fun `agenda tool returns eight events with the total`() = runTest {
        val h = ToolHarness()
        seedAgenda(h.harness, count = 10)
        val result = h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context())
        assertTrue(result.ok)
        assertEquals("events", result.status)
        val body = payload(result)
        assertEquals(10, body.getInt("total"))
        assertEquals(8, body.getJSONArray("events").length())
        assertFalse(result.untrusted)
    }

    @Test
    fun `agenda tool marks third-party events untrusted`() = runTest {
        val h = ToolHarness()
        h.harness.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-theirs",
                    beginMs = CalendarHarness.T0 + 3_600_000L,
                    organizer = PhoneOrganizer(name = "Invented Organizer", self = false),
                ),
            ),
            truncated = false,
        )
        val result = h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context())
        assertEquals("events", result.status)
        assertTrue(result.untrusted)
    }

    @Test
    fun `detail levels trim the agenda payload`() = runTest {
        val h = ToolHarness()
        seedAgenda(h.harness, count = 1)

        h.harness.settings.setCalendarDetailLevels(
            mapOf("cal-1" to CalendarDetailLevel.TIME_PLACE),
        )
        var result = h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context())
        var event = payload(result).getJSONArray("events").getJSONObject(0)
        assertFalse(event.has("title"))
        assertTrue(event.has("start"))

        h.harness.settings.setCalendarDetailLevels(
            mapOf("cal-1" to CalendarDetailLevel.BUSY),
        )
        result = h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context())
        event = payload(result).getJSONArray("events").getJSONObject(0)
        assertFalse(event.has("title"))
        assertTrue(event.has("start"))
        assertTrue(event.has("ref"))
    }

    @Test
    fun `agenda tool adds traffic now when the estimate uses current traffic`() = runTest {
        val h = ToolHarness()
        h.harness.mapsKeyPresent = true
        h.harness.geocodeResult = AddressCandidate(
            formatted = "Invented Street 1", lat = 52.10, lon = 5.13,
            precision = AddressPrecision.HOUSE,
        )
        h.harness.travel.outcome = TravelTimeOutcome.Estimate(
            TravelTimeEstimate(minutes = 20, trafficNow = true),
        )
        h.harness.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-traffic",
                    beginMs = CalendarHarness.T0 + 2 * 3_600_000L,
                    location = "Invented Street 1",
                ),
            ),
            truncated = false,
        )
        val result = h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context())
        val event = payload(result).getJSONArray("events").getJSONObject(0)
        assertEquals("now", event.getString("traffic"))
        assertTrue(event.has("leave_by"))
    }

    @Test
    fun `agenda tool answers phone_unavailable when the phone cannot answer`() = runTest {
        val h = ToolHarness()
        h.harness.port.eventsResult = LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        val result = h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context())
        assertFalse(result.ok)
        assertEquals("phone_unavailable", result.status)
    }

    @Test
    fun `link L11 a switched-off calendar capability is named instead of a missing phone`() = runTest {
        val h = ToolHarness()
        h.harness.port.eventsResult = LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        val plain = payload(h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context()))
        val disabled = LinkFailure(LinkStatus.PHONE_UNAVAILABLE, detailReason = "disabled")
        h.harness.port.eventsResult = LinkResult.Err(disabled)

        val result = payload(h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context()))

        val expected = com.bydmate.app.assistant.ports.PhoneLinkContract.problemHint(disabled)
        assertTrue("the link knows this reason", expected != null)
        assertEquals(expected, result.getString("hint"))
        assertTrue(result.getString("hint") != plain.getString("hint"))
    }

    @Test
    fun `ref read with details marks notes untrusted and unknown refs answer none`() = runTest {
        val h = ToolHarness()
        seedAgenda(h.harness, count = 1)
        h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context())

        h.harness.port.eventResult = LinkResult.Ok(
            phoneEvent(
                eventId = "evt-1",
                beginMs = CalendarHarness.T0 + 3_600_000L,
                notes = "Invented third-party notes",
            ),
        )
        val found = h.tool.execute(
            validatedArgs(h.tool, """{"ref":"e1","details":true}"""),
            h.context(),
        )
        assertEquals("found", found.status)
        assertTrue(found.untrusted)
        assertTrue(payload(found).getJSONObject("event").has("notes"))

        val unknown = h.tool.execute(validatedArgs(h.tool, """{"ref":"e9"}"""), h.context())
        assertEquals("none", unknown.status)
        val wrongKind = h.tool.execute(validatedArgs(h.tool, """{"ref":"r1"}"""), h.context())
        assertEquals("none", wrongKind.status)
    }

    @Test
    fun `ref read states the event date with its start time`() = runTest {
        val h = ToolHarness()
        seedAgenda(h.harness, count = 1)
        h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context())

        h.harness.port.eventResult = LinkResult.Ok(
            phoneEvent(eventId = "evt-1", beginMs = CalendarHarness.T0 + 3_600_000L),
        )
        val found = h.tool.execute(
            validatedArgs(h.tool, """{"ref":"e1","details":true}"""),
            h.context(),
        )

        val start = payload(found).getJSONObject("event").getString("start")
        assertTrue("the date is stated, not just the clock: $start", start.contains("21 Dec"))
        assertTrue("the start time is stated: $start", start.contains("10:00"))
    }

    @Test
    fun `agenda tool adds the date to starts only when the window spans more than one day`() = runTest {
        val h = ToolHarness()
        seedAgenda(h.harness, count = 1)

        val today = h.tool.execute(validatedArgs(h.tool, """{"when":"today"}"""), h.context())
        val todayStart = payload(today).getJSONArray("events").getJSONObject(0).getString("start")
        assertFalse("a single-day window states no date: $todayStart", todayStart.contains("Dec"))
        assertTrue("the start time is stated: $todayStart", todayStart.contains("10:00"))

        val week = h.tool.execute(validatedArgs(h.tool, """{"when":"this_week"}"""), h.context())
        val weekStart = payload(week).getJSONArray("events").getJSONObject(0).getString("start")
        assertTrue("a multi-day window states the date: $weekStart", weekStart.contains("21 Dec"))
        assertTrue("the start time is stated: $weekStart", weekStart.contains("10:00"))
    }

    @Test
    fun `agenda tool sorts all-day events first within each day over a multi-day window`() = runTest {
        val h = ToolHarness()
        val zone = ZoneId.of(CalendarHarness.ZONE_ID)
        fun dayStart(dayOfMonth: Int): Long =
            java.time.ZonedDateTime.of(2026, 12, dayOfMonth, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
        fun utcMidnight(dayOfMonth: Int): Long =
            java.time.LocalDate.of(2026, 12, dayOfMonth).atStartOfDay(java.time.ZoneOffset.UTC)
                .toInstant().toEpochMilli()
        h.harness.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(eventId = "tue-timed", title = "Tue timed", beginMs = dayStart(22) + 3_600_000L),
                phoneEvent(eventId = "tue-allday", title = "Tue allday", beginMs = utcMidnight(22), endMs = utcMidnight(23), allDay = true),
                phoneEvent(eventId = "mon-timed", title = "Mon timed", beginMs = dayStart(21) + 10 * 3_600_000L),
                phoneEvent(eventId = "mon-allday", title = "Mon allday", beginMs = utcMidnight(21), endMs = utcMidnight(22), allDay = true),
            ),
            truncated = false,
        )

        val result = h.tool.execute(validatedArgs(h.tool, """{"when":"this_week"}"""), h.context())

        assertEquals("events", result.status)
        val events = payload(result).getJSONArray("events")
        val titles = (0 until events.length()).map { events.getJSONObject(it).getString("title") }
        assertEquals(listOf("Mon allday", "Mon timed", "Tue allday", "Tue timed"), titles)
    }

    @Test
    fun `change tool refuses writes on clock mismatch before touching the phone`() = runTest {
        val h = ToolHarness()
        h.harness.syncPhoneClock(CalendarHarness.T0 + 600_000L)
        val result = h.changeTool.execute(
            validatedArgs(
                h.changeTool,
                """{"action":"create","title":"Invented","start":"2026-12-22T10:00"}""",
            ),
            h.context(),
        )
        assertFalse(result.ok)
        assertEquals("clock_mismatch", result.status)
        assertEquals(0, h.harness.port.calendarsCalls)
    }

    @Test
    fun `create without a default calendar asks choose_calendar with the writable options`() = runTest {
        val h = ToolHarness()
        h.harness.port.calendarsResult = LinkResult.Ok(
            listOf(
                phoneCalendar(calendarId = "cal-1", name = "Personal"),
                phoneCalendar(calendarId = "cal-2", name = "Family", primary = false),
                phoneCalendar(calendarId = "cal-3", name = "Read Only", writable = false),
            ),
        )
        val result = h.changeTool.execute(
            validatedArgs(
                h.changeTool,
                """{"action":"create","title":"Invented","start":"2026-12-22T10:00"}""",
            ),
            h.context(),
        )
        assertEquals("choose_calendar", result.status)
        val options = payload(result).getJSONArray("options")
        assertEquals(2, options.length())
        assertEquals("Personal", options.getString(0))
        assertEquals("Family", options.getString(1))
    }

    @Test
    fun `named calendar create stages a proposal with summary and conflicts`() = runTest {
        val h = ToolHarness()
        h.harness.port.calendarsResult = LinkResult.Ok(
            listOf(phoneCalendar(calendarId = "cal-1", name = "Personal")),
        )
        // An overlapping invented event on the phone at the proposed time.
        h.harness.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-overlap",
                    title = "Overlapping invented",
                    beginMs = CalendarHarness.T0 + 25 * 3_600_000L,
                    endMs = CalendarHarness.T0 + 27 * 3_600_000L,
                ),
            ),
            truncated = false,
        )
        val result = h.changeTool.execute(
            validatedArgs(
                h.changeTool,
                """{"action":"create","title":"New invented","start":"2026-12-22T10:00","duration_min":60,"calendar":"Personal"}""",
            ),
            h.context(),
        )
        assertEquals("needs_confirmation", result.status)
        val body = payload(result)
        assertEquals("x1", body.getString("proposal"))
        assertTrue(body.getString("summary").contains("New invented"))
        assertTrue(body.getString("summary").contains("Personal"))
        val conflicts = body.getJSONArray("conflicts")
        assertEquals(1, conflicts.length())
        assertEquals("Overlapping invented", conflicts.getJSONObject(0).getString("title"))
    }

    @Test
    fun `resolveWritableCalendar picks named then default then asks`() {
        val argsNamed = validatedArgsText(mapOf("calendar" to "family"))
        val calendars = listOf(
            phoneCalendar(calendarId = "cal-1", name = "Personal"),
            phoneCalendar(calendarId = "cal-2", name = "Family", primary = false),
            phoneCalendar(calendarId = "cal-3", name = "Read Only", writable = false, primary = false),
        )
        val named = resolveWritableCalendar(argsNamed, defaultCalendarId = null, calendars)
        assertTrue(named is CalendarChoice.Selected)
        assertEquals("cal-2", (named as CalendarChoice.Selected).calendar.calendarId)

        val byDefault = resolveWritableCalendar(validatedArgsText(emptyMap()), "cal-2", calendars)
        assertEquals("cal-2", (byDefault as CalendarChoice.Selected).calendar.calendarId)

        val choose = resolveWritableCalendar(validatedArgsText(emptyMap()), null, calendars)
        assertTrue(choose is CalendarChoice.Choose)
        assertEquals(listOf("Personal", "Family"), (choose as CalendarChoice.Choose).options)

        val unmatched = resolveWritableCalendar(
            validatedArgsText(mapOf("calendar" to "Read Only")), null, calendars,
        )
        assertTrue(unmatched is CalendarChoice.Choose)

        val none = resolveWritableCalendar(
            validatedArgsText(emptyMap()), null,
            listOf(phoneCalendar(writable = false)),
        )
        assertEquals(CalendarChoice.None, none)
    }

    private fun validatedArgsText(values: Map<String, String>): com.bydmate.app.assistant.tools.ValidatedArgs {
        val tool = CalendarChangeTool(
            port = FakeCalendarPort(),
            settings = com.bydmate.app.assistant.core.AssistantSettings(FakeSharedPreferences()),
            clockSync = com.bydmate.app.phonelink.LinkClockSync({ 0L }, {}),
            service = mockk(relaxed = true),
            store = CalendarWriteStore { 0L },
        )
        // Schema-valid defaults: delete requires only action + ref, and the
        // resolveWritableCalendar path under test reads only the calendar argument.
        val defaults = listOf("action" to "delete", "ref" to "e1").filter { it.first !in values }
        val entries: List<Pair<String, String>> = defaults + values.map { it.key to it.value }
        val json = entries.joinToString(",", "{", "}") { (k, v) -> "\"$k\":\"$v\"" }
        return validatedArgs(tool, json)
    }

    @Test
    fun `loadChangeableEvent refuses not_organizer and has_attendees`() = runTest {
        val h = ToolHarness()
        val store = EntityStore()
        val ref = store.allocate(com.bydmate.app.assistant.entities.EntityKind.EVENT)
        store.put(
            Entity.Event(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance(tool = "calendar", backend = "phone", turnId = 1L),
                instanceBeginMs = CalendarHarness.T0 + 3_600_000L,
                eventId = "evt-1",
                calendarId = "cal-1",
                title = "Invented",
                startMs = CalendarHarness.T0 + 3_600_000L,
            ),
        )
        val scope = CapabilityScope(
            turnId = 1L,
            entities = store,
            gate = h.gate,
            memoryGuard = MemoryWriteGuard(),
        )
        h.harness.port.calendarsResult = LinkResult.Ok(listOf(phoneCalendar()))

        h.harness.port.eventResult = LinkResult.Ok(
            phoneEvent(
                eventId = "evt-1",
                beginMs = CalendarHarness.T0 + 3_600_000L,
                organizer = PhoneOrganizer(name = "Invented Organizer", self = false),
            ),
        )
        val notOrganizer = loadChangeableEvent(h.harness.port, h.harness.service, ref.value, scope)
        val refused1 = notOrganizer as EventLoad.Refused
        assertEquals(
            CalendarChangeStatus.NOT_ORGANIZER,
            (refused1.outcome as PlanOutcome.Rejected).status,
        )

        h.harness.port.eventResult = LinkResult.Ok(
            phoneEvent(
                eventId = "evt-1",
                beginMs = CalendarHarness.T0 + 3_600_000L,
                attendees = listOf(
                    PhoneAttendee(name = "Invented Guest", self = false, status = PhoneAttendeeStatus.ACCEPTED),
                ),
                attendeeCount = 1,
            ),
        )
        val hasAttendees = loadChangeableEvent(h.harness.port, h.harness.service, ref.value, scope)
        val refused2 = hasAttendees as EventLoad.Refused
        assertEquals(
            CalendarChangeStatus.HAS_ATTENDEES,
            (refused2.outcome as PlanOutcome.Rejected).status,
        )
    }

    @Test
    fun `calendar_change update surfaces not_organizer and has_attendees wire statuses`() = runTest {
        val h = ToolHarness()
        val ref = h.store.allocate(com.bydmate.app.assistant.entities.EntityKind.EVENT)
        h.store.put(
            Entity.Event(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance(tool = "calendar", backend = "phone", turnId = 1L),
                instanceBeginMs = CalendarHarness.T0 + 3_600_000L,
                eventId = "evt-1",
                calendarId = "cal-1",
                title = "Invented",
                startMs = CalendarHarness.T0 + 3_600_000L,
            ),
        )
        h.harness.port.calendarsResult = LinkResult.Ok(listOf(phoneCalendar()))
        val updateArgs = """{"action":"update","ref":"${ref.value}","title":"Renamed invented"}"""

        h.harness.port.eventResult = LinkResult.Ok(
            phoneEvent(
                eventId = "evt-1",
                beginMs = CalendarHarness.T0 + 3_600_000L,
                organizer = PhoneOrganizer(name = "Invented Organizer", self = false),
            ),
        )
        val notOrganizer = h.changeTool.execute(validatedArgs(h.changeTool, updateArgs), h.context())
        assertFalse(notOrganizer.ok)
        assertEquals("not_organizer", notOrganizer.status)

        h.harness.port.eventResult = LinkResult.Ok(
            phoneEvent(
                eventId = "evt-1",
                beginMs = CalendarHarness.T0 + 3_600_000L,
                attendees = listOf(
                    PhoneAttendee(name = "Invented Guest", self = false, status = PhoneAttendeeStatus.ACCEPTED),
                ),
                attendeeCount = 1,
            ),
        )
        val hasAttendees = h.changeTool.execute(validatedArgs(h.changeTool, updateArgs), h.context())
        assertFalse(hasAttendees.ok)
        assertEquals("has_attendees", hasAttendees.status)
    }

    @Test
    fun `first confirmed create becomes the default calendar and a replay reports already_done`() = runTest {
        val h = CalendarHarness()
        val store = CalendarWriteStore { CalendarHarness.T0 }
        val handler = CalendarWriteHandler(
            port = h.port,
            store = store,
            settings = h.settings,
            cache = h.cache,
            stage = mockk<Stage>(relaxed = true),
        )
        fun pending(calendarId: String): PendingCalendarWrite = PendingCalendarWrite(
            meta = CalendarWriteMeta(summary = "Add 'Invented'", normalizedArguments = "{}", proposalKey = "k"),
            operation = CalendarOperation.Create(
                PhoneEventDraft(
                    calendarId = calendarId,
                    title = "Invented",
                    beginMs = CalendarHarness.T0,
                    endMs = CalendarHarness.T0 + 3_600_000L,
                    tz = "Europe/Amsterdam",
                ),
            ),
        )
        fun proposal(key: String): Proposal = mockk {
            every { opKey } returns key
        }

        store.put("op-1", pending("cal-9"))
        val first = handler.execute(proposal("op-1"))
        assertEquals(ProposalOutcome.DONE, first.outcome)
        assertEquals("cal-9", h.settings.calendarWriteId())
        assertEquals(listOf("op-1"), h.port.createdDrafts.map { it.first })

        // A later confirmed create on another calendar does not replace the default.
        store.put("op-2", pending("cal-10"))
        handler.execute(proposal("op-2"))
        assertEquals("cal-9", h.settings.calendarWriteId())

        // A replayed phone success surfaces as already_done.
        h.port.createResult = LinkResult.Ok(PhoneEventRef("evt-created"), replayed = true)
        store.put("op-3", pending("cal-9"))
        val replayed = handler.execute(proposal("op-3"))
        assertEquals(ProposalOutcome.ALREADY_DONE, replayed.outcome)
    }

    @Test
    fun `window resolver covers today tomorrow weeks dates ranges and invalid input`() {
        val zone = ZoneId.of("Europe/Amsterdam")
        val wednesday = CalendarHarness.T0 // Monday 2026-12-21 09:00 local

        val today = CalendarWindowResolver.resolve("today", zone, wednesday)!!
        assertEquals(LocalDate.of(2026, 12, 21).atStartOfDay(zone).toInstant().toEpochMilli(), today.fromMs)
        assertEquals(today.fromMs + 86_400_000L, today.toMs)

        val tomorrow = CalendarWindowResolver.resolve("tomorrow", zone, wednesday)!!
        assertEquals(today.toMs, tomorrow.fromMs)

        val thisWeek = CalendarWindowResolver.resolve("this_week", zone, wednesday)!!
        assertEquals(today.fromMs, thisWeek.fromMs)
        assertEquals(
            LocalDate.of(2026, 12, 28).atStartOfDay(zone).toInstant().toEpochMilli(),
            thisWeek.toMs,
        )

        val nextWeek = CalendarWindowResolver.resolve("next_week", zone, wednesday)!!
        assertEquals(thisWeek.toMs, nextWeek.fromMs)
        assertEquals(thisWeek.toMs + 7 * 86_400_000L, nextWeek.toMs)

        val single = CalendarWindowResolver.resolve("2026-12-25", zone, wednesday)!!
        assertEquals(
            LocalDate.of(2026, 12, 25).atStartOfDay(zone).toInstant().toEpochMilli(),
            single.fromMs,
        )

        val range = CalendarWindowResolver.resolve("2026-12-25..2026-12-26", zone, wednesday)!!
        assertEquals(single.fromMs, range.fromMs)
        assertEquals(single.fromMs + 2 * 86_400_000L, range.toMs)

        assertNull(CalendarWindowResolver.resolve("2026-12-26..2026-12-25", zone, wednesday))
        assertNull(CalendarWindowResolver.resolve("next_friday", zone, wednesday))
        assertNull(CalendarWindowResolver.resolve("2026-13-01", zone, wednesday))

        // A year-long range is clamped to the contract's maximum query span.
        val clamped = CalendarWindowResolver.resolve("2026-01-01..2026-12-31", zone, wednesday)!!
        assertEquals(clamped.fromMs + Limits.CALENDAR_WINDOW_MAX_MS, clamped.toMs)
    }

}
