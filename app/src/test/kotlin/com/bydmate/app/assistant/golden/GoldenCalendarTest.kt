package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.capabilities.calendar.eventInstanceKey
import com.bydmate.app.assistant.capabilities.calendar.phoneEvent
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.phonelink.PhoneEventsPage
import com.bydmate.app.phonelink.PhoneWriteScope
import org.json.JSONObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden calendar scenarios S31–S38 (plan Section 5) at engine level on
 * [AssistantV3GoldenFixture]: the Friday 18 December 2026 agenda, leave-by, navigate-to-event,
 * call-from-event, the two-step create/move proposals with conflicts and the first-write
 * calendar choice, and the not-organizer refusal. The scripted model plays the driver's side;
 * every proposal is confirmed through the real `confirm` tool after the fixture marks it shown,
 * exactly as the Stage would.
 *
 * Logic verified: `CalendarTool`, `CalendarChangeTool`, `CalendarWriteHandler`, `ConfirmTool`,
 * agenda default cards and the v2 two-step call gate over the seeded phone agenda.
 */
class GoldenCalendarTest {

    @Test
    fun `S31 agenda lists today's three events with an agenda card`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        fixture.llm.enqueue {
            toolCall("calendar", """{"when":"today"}""")
        }
        fixture.llm.enqueueText("Three things: the dentist at half nine in Haarlem, the team meeting at two, and the gym at six.")

        val output = fixture.runner.run(TurnInput.voice("What's on today?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        val events = output.assertStatus("calendar", "events")
        assertEquals(3, JSONObject(events.resultJson).getInt("total"))
        assertEquals(
            "Three things: the dentist at half nine in Haarlem, the team meeting at two, and the gym at six.",
            output.finalReply,
        )
        val list = output.listCard()
        assertNotNull("the default policy shows the agenda list", list)
        assertEquals(
            listOf("e1", "e2", "e3"),
            list!!.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref?.value },
        )
        assertTrue(events.resultJson.contains("Dentist"))
        fixture.assertHistoryValid("S31")
    }

    @Test
    fun `S32 leave time for the dentist carries leave-by and travel minutes`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        fixture.llm.enqueue {
            toolCall("calendar", """{"query":"dentist"}""")
        }
        fixture.llm.enqueueText("By five past nine; it's 24 minutes.")

        val output = fixture.runner.run(TurnInput.voice("When do I need to leave for the dentist?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        val found = output.assertStatus("calendar", "events")
        val events = JSONObject(found.resultJson).getJSONArray("events")
        val dentist = (0 until events.length()).map { events.getJSONObject(it) }.single { it.getString("ref") == "e1" }
        assertEquals(24, dentist.getInt("travel_min"))
        // Formula (plan Section 4.4.4): 09:30 start - 24 travel - 5 buffer = 09:01. The plan's
        // S32 text says 09:05, contradicting its own formula; pin the formula value.
        assertEquals("09:01", dentist.getString("leave_by"))
        assertEquals("By five past nine; it's 24 minutes.", output.finalReply)
        fixture.assertHistoryValid("S32")
    }

    @Test
    fun `S33 navigate to the next appointment starts the route to its location`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        fixture.llm.enqueue {
            toolCall("calendar", """{"when":"today"}""")
        }
        fixture.llm.enqueue {
            text("Taking you to the dentist.")
            toolCall("navigate", """{"to":"e1"}""")
        }
        fixture.llm.enqueueText("Taking you to the dentist.")

        val output = fixture.runner.run(TurnInput.voice("Take me to my next appointment"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        output.assertStatus("calendar", "events")
        output.assertStatus("navigate", "started")
        val launch = fixture.ports.routeLauncher.launches.single()
        assertEquals(
            RouteDestination.Coordinates(lat = 52.387, lon = 4.646, label = "Appointment"),
            launch.destination,
        )
        // Section 4.4.4: a route started from an event records its instance key as sourceRef.
        // (The plan's `<context next>` ref path is covered by the assembler tests and S61.)
        val event = fixture.store.current()!!.entityStore.all()
            .filterIsInstance<Entity.Event>()
            .single { it.ref.value == "e1" }
        assertEquals(eventInstanceKey(event), launch.sourceRef)
        fixture.assertHistoryValid("S33")
    }

    @Test
    fun `S34 call Jan from the two o'clock meeting asks then calls on yes`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        // The mapper registers Jan's attendee contact first, so he is c1 (see seedTodayAgenda).
        fixture.llm.enqueue {
            toolCall("calendar", """{"when":"today"}""")
        }
        fixture.llm.enqueue {
            toolCall("call", """{"ref":"c1"}""")
        }
        fixture.llm.enqueueText("Call Jan Bakker?")

        val turn1 = fixture.runner.run(TurnInput.voice("Call Jan from my two o'clock"))
        turn1.assertStatus("calendar", "events")
        turn1.assertStatus("call", "needs_confirmation")
        turn1.assertGate("needs_confirmation")
        // The tool itself never dials (the Stage dials from pendingDial), so the real
        // no-dial-before-yes guard is that turn 1 carries no pending dial.
        assertNull("no dial before the yes", turn1.pendingDial)
        assertEquals("Call Jan Bakker?", turn1.finalReply)
        assertEquals(ListeningHint.QUESTION, turn1.listening)
        fixture.markProposalsShown(turn1)

        fixture.llm.enqueue {
            toolCall("call", """{"ref":"c1"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("yes"))

        turn2.assertStatus("call", "calling")
        assertTrue(turn2.startedCall)
        assertEquals("+31612345678", turn2.pendingDial!!.number)
        fixture.assertHistoryValid("S34")
    }

    @Test
    fun `S35 create lunch asks, yes confirms and the phone holds the event`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.settings.setCalendarWriteId("cal-1")
        fixture.seedTodayAgenda()
        fixture.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60}""",
            )
        }
        fixture.llm.enqueueText("Add lunch with Jan, Tuesday at twelve?")

        val turn1 = fixture.runner.run(TurnInput.voice("Put lunch with Jan on Tuesday at twelve"))
        val asked = turn1.assertStatus("calendar_change", "needs_confirmation")
        val body = JSONObject(asked.resultJson)
        assertEquals("x1", body.getString("proposal"))
        assertTrue(body.getString("summary").contains("Lunch with Jan"))
        assertTrue(body.getString("summary").contains("Personal"))
        // No overlap: production omits `conflicts` when empty (CalendarChangeTool
        // `takeIf { it.isNotEmpty() }`); S36 pins the non-empty shape.
        assertEquals(0, body.optJSONArray("conflicts")?.length() ?: 0)
        assertEquals(1, turn1.confirmationProposals.size)
        assertEquals("Add lunch with Jan, Tuesday at twelve?", turn1.finalReply)
        assertTrue("nothing is written before the yes", fixture.calendarPort.createdDrafts.isEmpty())
        assertTrue("no confirmation phrase before the yes", fixture.announcedAppPhrases.isEmpty())
        fixture.markProposalsShown(turn1)

        fixture.llm.enqueue {
            toolCall("confirm", """{"proposal":"x1"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("yes"))

        turn2.assertStatus("confirm", "done")
        val created = fixture.calendarPort.createdDrafts.single()
        assertEquals("Lunch with Jan", created.second.title)
        assertEquals("cal-1", created.second.calendarId)
        assertEquals(fixture.at(22, 12), created.second.beginMs)
        assertEquals(fixture.at(22, 13), created.second.endMs)
        assertEquals(
            listOf(PhraseCatalog().calendarAdded(fixture.settings.voiceLanguage())),
            fixture.announcedAppPhrases,
        )
        fixture.assertHistoryValid("S35")
    }

    @Test
    fun `S35b first write asks which calendar, the confirmed choice becomes the default`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.seedTodayAgenda()
        assertNull(fixture.settings.calendarWriteId())
        fixture.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60}""",
            )
        }
        fixture.llm.enqueueText("Personal or Work calendar?")

        val turn1 = fixture.runner.run(TurnInput.voice("Put lunch with Jan on Tuesday at twelve"))
        val choose = turn1.assertStatus("calendar_change", "choose_calendar")
        val options = JSONObject(choose.resultJson).getJSONArray("options")
        assertEquals(2, options.length())
        assertEquals("Personal", options.getString(0))
        assertEquals("Work", options.getString(1))
        assertTrue(fixture.calendarPort.createdDrafts.isEmpty())
        fixture.markProposalsShown(turn1)

        fixture.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
            )
        }
        fixture.llm.enqueueText("Add lunch with Jan, Tuesday at twelve?")
        val turn2 = fixture.runner.run(TurnInput.voice("personal"))
        val asked = turn2.assertStatus("calendar_change", "needs_confirmation")
        assertEquals("x1", JSONObject(asked.resultJson).getString("proposal"))
        fixture.markProposalsShown(turn2)

        fixture.llm.enqueue {
            toolCall("confirm", """{"proposal":"x1"}""")
        }
        val turn3 = fixture.runner.run(TurnInput.voice("yes"))

        turn3.assertStatus("confirm", "done")
        assertEquals("cal-1", fixture.calendarPort.createdDrafts.single().second.calendarId)
        assertEquals(
            listOf(PhraseCatalog().calendarAdded(fixture.settings.voiceLanguage())),
            fixture.announcedAppPhrases,
        )
        assertEquals("the confirmed first choice is stored as the write calendar", "cal-1", fixture.settings.calendarWriteId())
        fixture.assertHistoryValid("S35b")
    }

    @Test
    fun `S36 create overlapping an existing event names the conflict before asking`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.settings.setCalendarWriteId("cal-1")
        fixture.seedTodayAgenda()
        val overlap = phoneEvent(
            eventId = "evt-followup",
            title = "Dentist follow-up",
            beginMs = fixture.at(22, 12, 30),
            endMs = fixture.at(22, 13, 30),
        )
        fixture.calendarPort.eventsPage = PhoneEventsPage(
            fixture.calendarPort.eventsPage.events + overlap,
            truncated = false,
        )
        fixture.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60}""",
            )
        }
        fixture.llm.enqueueText("That overlaps with the dentist follow-up at twelve thirty. Add it anyway?")

        val turn1 = fixture.runner.run(TurnInput.voice("Put lunch with Jan on Tuesday at twelve"))
        val asked = turn1.assertStatus("calendar_change", "needs_confirmation")
        val body = JSONObject(asked.resultJson)
        assertEquals("x1", body.getString("proposal"))
        val conflicts = body.getJSONArray("conflicts")
        assertEquals(1, conflicts.length())
        assertEquals("Dentist follow-up", conflicts.getJSONObject(0).getString("title"))
        assertEquals("12:30", conflicts.getJSONObject(0).getString("start"))
        assertEquals("That overlaps with the dentist follow-up at twelve thirty. Add it anyway?", turn1.finalReply)
        assertTrue(fixture.calendarPort.createdDrafts.isEmpty())
        fixture.markProposalsShown(turn1)

        fixture.llm.enqueue {
            toolCall("confirm", """{"proposal":"x1"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("yes"))

        turn2.assertStatus("confirm", "done")
        assertEquals(1, fixture.calendarPort.createdDrafts.size)
        assertEquals(
            listOf(PhraseCatalog().calendarAdded(fixture.settings.voiceLanguage())),
            fixture.announcedAppPhrases,
        )
        fixture.assertHistoryValid("S36")
    }

    @Test
    fun `S37 move the dentist to ten asks then updates the phone event`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.settings.setCalendarWriteId("cal-1")
        fixture.seedTodayAgenda()
        fixture.llm.enqueue {
            toolCall("calendar", """{"when":"today"}""")
        }
        fixture.llm.enqueueText("The dentist is at half nine.")
        fixture.runner.run(TurnInput.voice("When is the dentist?"))

        fixture.llm.enqueue {
            toolCall("calendar_change", """{"action":"update","ref":"e1","start":"2026-12-18T10:00"}""")
        }
        fixture.llm.enqueueText("Move the dentist to ten?")
        val turn2 = fixture.runner.run(TurnInput.voice("Move the dentist to ten"))
        val asked = turn2.assertStatus("calendar_change", "needs_confirmation")
        assertEquals("x1", JSONObject(asked.resultJson).getString("proposal"))
        assertTrue(fixture.calendarPort.updatedRequests.isEmpty())
        fixture.markProposalsShown(turn2)

        fixture.llm.enqueue {
            toolCall("confirm", """{"proposal":"x1"}""")
        }
        val turn3 = fixture.runner.run(TurnInput.voice("yes"))

        turn3.assertStatus("confirm", "done")
        val updated = fixture.calendarPort.updatedRequests.single().second
        assertEquals("evt-dentist", updated.eventId)
        assertEquals(PhoneWriteScope.THIS, updated.scope)
        assertEquals(fixture.at(18, 10), updated.changes.beginMs)
        // The 30-minute duration is preserved: 09:30-10:00 moved to 10:00-10:30.
        assertEquals(fixture.at(18, 10, 30), updated.changes.endMs)
        assertEquals(
            listOf(PhraseCatalog().calendarMoved(fixture.settings.voiceLanguage())),
            fixture.announcedAppPhrases,
        )
        fixture.assertHistoryValid("S37")
    }

    @Test
    fun `S38 cancel the team meeting is refused as not the organizer`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.settings.setCalendarWriteId("cal-1")
        fixture.seedTodayAgenda()
        fixture.llm.enqueue {
            toolCall("calendar", """{"when":"today"}""")
        }
        fixture.llm.enqueueText("The team meeting is at two.")
        fixture.runner.run(TurnInput.voice("When is the team meeting?"))

        fixture.llm.enqueue {
            toolCall("calendar_change", """{"action":"delete","ref":"e2"}""")
        }
        fixture.llm.enqueueText("That's Petra's meeting; I can't cancel it for you.")
        val turn2 = fixture.runner.run(TurnInput.voice("Cancel the team meeting"))

        val refused = turn2.assertStatus("calendar_change", "not_organizer")
        assertFalse(refused.ok)
        assertTrue(fixture.calendarPort.deleted.isEmpty())
        assertTrue(turn2.confirmationProposals.isEmpty())
        assertEquals("That's Petra's meeting; I can't cancel it for you.", turn2.finalReply)
        fixture.assertHistoryValid("S38")
    }
}
