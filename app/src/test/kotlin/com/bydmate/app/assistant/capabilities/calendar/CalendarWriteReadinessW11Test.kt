package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneEventsPage
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Named readiness cases for W-11 (plan `assistant-v3-production-readiness-plan.md`):
 * CAL-08 (two calendars named "Calendar" get distinct labels, the flow ends in the selected
 * calendar, and no e-mail address reaches model-facing text), CAL-11 (two moves in a row on
 * one ref work because the handler rewrites the entity), CAL-19 (all-day and free items are
 * not conflicts) and CAL-20 part 2 (a disappeared default calendar is replaced after one
 * question and stored; a restart with a write outstanding says "check your calendar").
 *
 * All cases run the real `calendar_change` tool, planner and `CalendarWriteHandler` over the
 * shared [FakeCalendarPort].
 */
class CalendarWriteReadinessW11Test {

    private class WriteHarness {
        val harness = CalendarHarness()
        val clock = FakeClock(startMs = CalendarHarness.T0)
        val gate = SensitiveActionGate(
            PresentationLog(clock::nowMs),
            clock::nowMs,
        )
        val store = EntityStore()
        val writeStore = CalendarWriteStore { CalendarHarness.T0 }
        val changeTool = CalendarChangeTool(
            port = harness.port,
            settings = harness.settings,
            clockSync = harness.clockSync,
            service = harness.service,
            store = writeStore,
        )
        val handler = CalendarWriteHandler(
            port = harness.port,
            store = writeStore,
            settings = harness.settings,
            cache = harness.cache,
            stage = mockk<Stage>(relaxed = true),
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

        fun stagedProposal(): Proposal = gate.proposals().single()
    }

    private fun payload(result: com.bydmate.app.assistant.tools.ToolResult): JSONObject =
        JSONObject(result.json)

    // ---------------------------------------------------------------- CAL-08

    private fun twinCalendars(): List<PhoneCalendar> = listOf(
        phoneCalendar(
            calendarId = "cal-local",
            name = "Calendar",
            accountName = "driver-phone@example.invalid",
            accountType = "com.android.calendar",
        ),
        phoneCalendar(
            calendarId = "cal-outlook",
            name = "Calendar",
            accountName = "driver-work@example.invalid",
            accountType = "com.microsoft.outlook",
            primary = false,
        ),
    )

    @Test
    fun `CAL-08 two calendars named Calendar get distinct labels without any e-mail`() {
        val labels = CalendarWriteLabels.labels(twinCalendars())

        assertEquals(2, labels.values.toSet().size)
        assertTrue(labels.values.none { it.contains("@") })
        assertTrue(
            "labels told apart by source or ordinal: $labels",
            labels.getValue("cal-outlook").contains("Outlook") ||
                labels.getValue("cal-outlook") != labels.getValue("cal-local"),
        )
    }

    @Test
    fun `CAL-08 create asked with the bare shared name lists the distinct labels`() = runTest {
        val h = WriteHarness()
        h.harness.port.calendarsResult = LinkResult.Ok(twinCalendars())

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
        val optionTexts = (0 until options.length()).map { options.getString(it) }
        assertEquals(2, optionTexts.toSet().size)
        assertTrue(optionTexts.none { it.contains("@") })
    }

    @Test
    fun `CAL-08 choosing one twin label ends the flow in that calendar`() = runTest {
        val h = WriteHarness()
        val calendars = twinCalendars()
        h.harness.port.calendarsResult = LinkResult.Ok(calendars)
        val outlookLabel = CalendarWriteLabels.labels(calendars).getValue("cal-outlook")

        val result = h.changeTool.execute(
            validatedArgs(
                h.changeTool,
                """{"action":"create","title":"Invented","start":"2026-12-22T10:00","duration_min":60,"calendar":"$outlookLabel"}""",
            ),
            h.context(),
        )

        assertEquals("needs_confirmation", result.status)
        assertTrue(payload(result).getString("summary").contains(outlookLabel))

        val executed = h.handler.execute(h.stagedProposal())
        assertTrue(executed.outcome.name == "DONE")
        assertEquals(
            "the write landed in the selected twin calendar",
            "cal-outlook",
            h.harness.port.createdDrafts.single().second.calendarId,
        )
    }

    // ---------------------------------------------------------------- CAL-11

    @Test
    fun `CAL-11 two moves in a row on one ref both land`() = runTest {
        val h = WriteHarness()
        val t0 = CalendarHarness.T0
        val ref = h.store.allocate(EntityKind.EVENT)
        h.store.put(
            Entity.Event(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance(tool = "calendar", backend = "phone", turnId = 1L),
                instanceBeginMs = t0 + 3_600_000L,
                eventId = "evt-1",
                calendarId = "cal-1",
                title = "Invented",
                startMs = t0 + 3_600_000L,
            ),
        )
        h.harness.port.calendarsResult = LinkResult.Ok(listOf(phoneCalendar()))
        h.harness.port.updateResult = LinkResult.Ok(PhoneEventRef("evt-moved"))

        // First move: 10:00 -> 11:00 local (T0 is 09:00).
        h.harness.port.eventResult = LinkResult.Ok(
            phoneEvent(eventId = "evt-1", beginMs = t0 + 3_600_000L),
        )
        val first = h.changeTool.execute(
            validatedArgs(
                h.changeTool,
                """{"action":"update","ref":"${ref.value}","start":"2026-12-21T11:00"}""",
            ),
            h.context(),
        )
        assertEquals("needs_confirmation", first.status)
        h.handler.execute(h.stagedProposal())

        val afterFirst = h.store.get(ref) as Entity.Event
        assertEquals("evt-moved", afterFirst.eventId)
        assertEquals(t0 + 2 * 3_600_000L, afterFirst.startMs)

        // Second move on the SAME ref: 11:00 -> 12:00. The planner must reload the moved
        // occurrence (new id + instance), not answer "no longer exists".
        h.harness.port.eventResult = LinkResult.Ok(
            phoneEvent(eventId = "evt-moved", beginMs = t0 + 2 * 3_600_000L),
        )
        val second = h.changeTool.execute(
            validatedArgs(
                h.changeTool,
                """{"action":"update","ref":"${ref.value}","start":"2026-12-21T12:00"}""",
            ),
            h.context(),
        )
        assertEquals("second move stages a proposal, not a refusal", "needs_confirmation", second.status)
        h.handler.execute(h.gate.proposals().last())

        assertEquals(2, h.harness.port.updatedRequests.size)
        val secondRequest = h.harness.port.updatedRequests[1].second
        assertEquals("evt-moved", secondRequest.eventId)
        assertEquals(t0 + 2 * 3_600_000L, secondRequest.instanceBeginMs)
        assertEquals(t0 + 3 * 3_600_000L, secondRequest.changes.beginMs)
        assertEquals(
            t0 + 3 * 3_600_000L,
            (h.store.get(ref) as Entity.Event).startMs,
        )
    }

    // ---------------------------------------------------------------- D-7 (CAL-03)

    private fun WriteHarness.seedEvent(
        title: String,
        beginMs: Long,
        recurring: Boolean = false,
        rrule: String? = null,
    ): EntityRef {
        val ref = store.allocate(EntityKind.EVENT)
        store.put(
            Entity.Event(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance(tool = "calendar", backend = "phone", turnId = 1L),
                instanceBeginMs = beginMs,
                eventId = "evt-1",
                calendarId = "cal-1",
                title = title,
                startMs = beginMs,
            ),
        )
        harness.port.calendarsResult = LinkResult.Ok(
            listOf(phoneCalendar(calendarId = "cal-1", name = "Personal")),
        )
        harness.port.eventResult = LinkResult.Ok(
            phoneEvent(
                eventId = "evt-1",
                calendarId = "cal-1",
                title = title,
                beginMs = beginMs,
                recurring = recurring,
                rrule = rrule,
            ),
        )
        return ref
    }

    private suspend fun WriteHarness.deleteSummary(ref: EntityRef, scope: String): String {
        val result = changeTool.execute(
            validatedArgs(
                changeTool,
                """{"action":"delete","ref":"${ref.value}","scope":"$scope"}""",
            ),
            context(),
        )
        assertEquals("needs_confirmation", result.status)
        return payload(result).getString("summary")
    }

    @Test
    fun `D-7 deleting one occurrence asks about only this one of the weekly series`() = runTest {
        val h = WriteHarness()
        val ref = h.seedEvent(
            title = "Weekly invented",
            beginMs = CalendarHarness.T0 + 3_600_000L,
            recurring = true,
            rrule = "FREQ=WEEKLY;BYDAY=MO",
        )

        val summary = h.deleteSummary(ref, "this")

        assertTrue(summary, summary.contains("Weekly invented"))
        assertTrue(summary, summary.contains("only this one of the weekly series"))
        assertFalse(summary, summary.contains("whole series"))
        val args = JSONObject(h.stagedProposal().normalizedArguments.orEmpty())
        assertEquals("this", args.getString("scope"))
        assertEquals("weekly", args.getString("repeat"))
    }

    @Test
    fun `D-7 deleting the whole series asks about the whole series`() = runTest {
        val h = WriteHarness()
        val ref = h.seedEvent(
            title = "Weekly invented",
            beginMs = CalendarHarness.T0 + 3_600_000L,
            recurring = true,
            rrule = "FREQ=WEEKLY;BYDAY=MO",
        )

        val summary = h.deleteSummary(ref, "all")

        assertTrue(summary, summary.contains("Weekly invented"))
        assertTrue(summary, summary.contains("the whole series (weekly)"))
        assertFalse(summary, summary.contains("only this one"))
        val args = JSONObject(h.stagedProposal().normalizedArguments.orEmpty())
        assertEquals("all", args.getString("scope"))
        assertEquals("weekly", args.getString("repeat"))
    }

    @Test
    fun `D-7 deleting one occurrence of a daily series names the daily series`() = runTest {
        val h = WriteHarness()
        val ref = h.seedEvent(
            title = "Daily invented",
            beginMs = CalendarHarness.T0 + 3_600_000L,
            recurring = true,
            rrule = "FREQ=DAILY",
        )

        val summary = h.deleteSummary(ref, "this")

        assertTrue(summary, summary.contains("Daily invented"))
        assertTrue(summary, summary.contains("only this one of the daily series"))
        assertFalse(summary, summary.contains("whole series"))
    }

    @Test
    fun `D-7 renaming asks with the current and the new title`() = runTest {
        val h = WriteHarness()
        val ref = h.seedEvent(title = "Dentist", beginMs = CalendarHarness.T0 + 3_600_000L)

        val result = h.changeTool.execute(
            validatedArgs(
                h.changeTool,
                """{"action":"update","ref":"${ref.value}","title":"New dentist name"}""",
            ),
            h.context(),
        )

        assertEquals("needs_confirmation", result.status)
        val summary = payload(result).getString("summary")
        assertTrue("current title in the question: $summary", summary.contains("Dentist"))
        assertTrue("new title in the question: $summary", summary.contains("New dentist name"))
        assertTrue("the rename is stated: $summary", summary.contains("rename to"))
        val args = JSONObject(h.stagedProposal().normalizedArguments.orEmpty())
        assertEquals("Dentist", args.getString("previous_title"))
        assertEquals("New dentist name", args.getString("title"))
    }

    @Test
    fun `D-7 moving asks with the old and the new time`() = runTest {
        val h = WriteHarness()
        val beginMs = CalendarHarness.T0 + 3_600_000L
        val ref = h.seedEvent(title = "Dentist", beginMs = beginMs)

        val result = h.changeTool.execute(
            validatedArgs(
                h.changeTool,
                """{"action":"update","ref":"${ref.value}","start":"2026-12-21T11:00"}""",
            ),
            h.context(),
        )

        assertEquals("needs_confirmation", result.status)
        val summary = payload(result).getString("summary")
        assertTrue("current title in the question: $summary", summary.contains("Dentist"))
        assertTrue("old time in the question: $summary", summary.contains("10:00"))
        assertTrue("new time in the question: $summary", summary.contains("11:00"))
        val args = JSONObject(h.stagedProposal().normalizedArguments.orEmpty())
        assertEquals(beginMs, args.getLong("previous_start_ms"))
        assertEquals(beginMs + 3_600_000L, args.getLong("start_ms"))
    }

    // ---------------------------------------------------------------- CAL-19

    @Test
    fun `CAL-19 all-day and free overlapping items are not conflicts, a busy one is`() = runTest {
        val h = WriteHarness()
        h.harness.port.calendarsResult = LinkResult.Ok(
            listOf(phoneCalendar(calendarId = "cal-1", name = "Personal")),
        )
        val t0 = CalendarHarness.T0
        h.harness.port.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-busy",
                    title = "Busy overlap",
                    beginMs = t0 + 25 * 3_600_000L,
                    endMs = t0 + 27 * 3_600_000L,
                ),
                phoneEvent(
                    eventId = "evt-free",
                    title = "Free overlap",
                    beginMs = t0 + 25 * 3_600_000L,
                    endMs = t0 + 27 * 3_600_000L,
                ).copy(availability = PhoneAvailability.FREE),
                phoneEvent(
                    eventId = "evt-allday",
                    title = "All day overlap",
                    beginMs = t0 + 24 * 3_600_000L,
                    endMs = t0 + 48 * 3_600_000L,
                    allDay = true,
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
        val conflicts = payload(result).getJSONArray("conflicts")
        assertEquals("only the busy timed item conflicts", 1, conflicts.length())
        assertEquals("Busy overlap", conflicts.getJSONObject(0).getString("title"))
    }

    // ---------------------------------------------------------------- CAL-20 part 2

    @Test
    fun `CAL-20 a disappeared default calendar is replaced after one question and stored`() =
        runTest {
            val h = WriteHarness()
            h.harness.settings.setCalendarWriteId("cal-gone")
            h.harness.port.calendarsResult = LinkResult.Ok(
                listOf(phoneCalendar(calendarId = "cal-1", name = "Personal")),
            )

            // One question: the vanished default is not silently reused.
            val asked = h.changeTool.execute(
                validatedArgs(
                    h.changeTool,
                    """{"action":"create","title":"Invented","start":"2026-12-22T10:00","duration_min":60}""",
                ),
                h.context(),
            )
            assertEquals("choose_calendar", asked.status)
            assertEquals("Personal", payload(asked).getJSONArray("options").getString(0))

            // The driver picks; the confirmed create stores the replacement as the default.
            val staged = h.changeTool.execute(
                validatedArgs(
                    h.changeTool,
                    """{"action":"create","title":"Invented","start":"2026-12-22T10:00","duration_min":60,"calendar":"Personal"}""",
                ),
                h.context(),
            )
            assertEquals("needs_confirmation", staged.status)
            h.handler.execute(h.stagedProposal())

            assertEquals("cal-1", h.harness.port.createdDrafts.single().second.calendarId)
            assertEquals("cal-1", h.harness.settings.calendarWriteId())
        }

    @Test
    fun `CAL-20 a restart with a write outstanding says check your calendar`() {
        val settings = AssistantSettings(FakeSharedPreferences()).apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setCalendarWriteOutstanding(true)
        }
        val h = CalendarHarness()
        val stage = mockk<Stage>(relaxed = true)
        val announced = slot<String>()
        every { stage.announceAppPhrase(capture(announced), any()) } returns true

        // Constructing the handler in the new process announces the restarted write once.
        CalendarWriteHandler(
            port = h.port,
            store = CalendarWriteStore { CalendarHarness.T0 },
            settings = settings,
            cache = h.cache,
            stage = stage,
        )

        assertEquals("Check your calendar.", announced.captured)
        assertFalse("the outstanding flag is consumed by the announcement", settings.calendarWriteOutstanding())
    }
}
