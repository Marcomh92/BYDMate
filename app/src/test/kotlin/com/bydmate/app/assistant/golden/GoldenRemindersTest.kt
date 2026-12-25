package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.data.reminders.RecurrenceEvaluator
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderState
import com.bydmate.app.data.reminders.reminderRow
import com.bydmate.app.phonelink.LinkCalendarSource
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneItemKind
import io.mockk.every
import io.mockk.mockk
import java.time.ZonedDateTime
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden reminder scenarios S39–S45 (plan Section 5) on [AssistantV3GoldenFixture]: a time
 * reminder confirmed into the phone calendar with an alarm item, the weekly RRULE and its
 * next occurrence across the autumn DST change, GPS-track arrive firing (including asked
 * while 700 m out), leave-at-car-start, the park causes, phone-off store-and-forward, and
 * list/cancel. Creation flows run at engine level through the real `reminders` and `confirm`
 * tools; the GPS scenarios save through the real `ReminderService` (the same save the tool's
 * proposal handler performs) and evaluate through the real `ReminderEngine` on virtual ticks.
 *
 * Logic verified: `ReminderTool`, `ReminderProposalHandler`, `ReminderService` arming rules,
 * `ReminderEngine` arrive/leave/park evaluation and store-and-forward, `RecurrenceEvaluator`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GoldenRemindersTest {

    @Test
    fun `S39 time reminder asks, yes saves the alarm item into the phone calendar`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.llm.enqueue {
            toolCall("reminders", """{"action":"create","text":"call mom","at":"2026-12-18T17:00"}""")
        }
        fixture.llm.enqueueText("Remind you at five to call mom?")

        val turn1 = fixture.runner.run(TurnInput.voice("Remind me at five to call mom"))
        val asked = turn1.assertStatus("reminders", "needs_confirmation")
        val body = JSONObject(asked.resultJson)
        assertEquals("x1", body.getString("proposal"))
        assertTrue(body.getString("summary").contains("call mom"))
        assertEquals("Remind you at five to call mom?", turn1.finalReply)
        assertTrue("nothing reaches the phone before the yes", fixture.gatewayCreates.isEmpty())
        assertTrue("no confirmation phrase before the yes", fixture.announcedAppPhrases.isEmpty())
        assertEquals(0, fixture.reminderDao.count())
        fixture.markProposalsShown(turn1)

        fixture.llm.enqueue {
            toolCall("confirm", """{"proposal":"x1"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("yes"))

        turn2.assertStatus("confirm", "done")
        val created = fixture.gatewayCreates.single()
        val draft = created.second
        assertEquals("call mom", draft.title)
        assertEquals(fixture.at(18, 17), draft.beginMs)
        assertNull(draft.rrule)
        // The draft contract fields (alert_min 0, availability free, kind reminder, phone tz,
        // configured length) are pinned against the production gateway in the direct
        // `ReminderCalendarGateway` test below; the fixture gateway is a stubbed seam.
        val row = fixture.reminderDao.all().single()
        assertEquals(ReminderKind.TIME.wire, row.kind)
        assertEquals("call mom", row.text)
        assertEquals(fixture.at(18, 17), row.atMs)
        assertEquals("evt-created", row.calendarEventId)
        assertFalse(row.pendingCalendar)
        // The stored row carries the same idempotency key the phone create used.
        assertEquals(created.first, row.pendingOpKey)
        assertEquals(
            listOf(PhraseCatalog().reminderSaved(fixture.settings.voiceLanguage())),
            fixture.announcedAppPhrases,
        )
        fixture.assertHistoryValid("S39")
    }

    @Test
    fun `production ReminderCalendarGateway draft pins the reminder contract and configured length`() {
        val settings = AssistantSettings(FakeSharedPreferences())
        val linkClient = mockk<LinkClient> {
            every { phoneTz() } returns "Europe/Amsterdam"
        }
        val gateway = ReminderCalendarGateway(
            calendars = mockk<LinkCalendarSource>(relaxed = true),
            linkClient = linkClient,
            settings = settings,
            defaultZone = AssistantV3GoldenFixture.ZONE,
        )
        val begin = AssistantV3GoldenFixture.FRI_T0

        // Default calendar_reminder_minutes is 0: a point-in-time reminder item.
        val draft = gateway.draft("call mom", begin, "FREQ=WEEKLY;BYDAY=MO", "cal-1")
        assertEquals("cal-1", draft.calendarId)
        assertEquals("call mom", draft.title)
        assertEquals(begin, draft.beginMs)
        assertEquals(begin, draft.endMs)
        assertEquals(0, draft.alertMin)
        assertEquals(PhoneAvailability.FREE, draft.availability)
        assertEquals(PhoneItemKind.REMINDER, draft.kind)
        assertEquals("Europe/Amsterdam", draft.tz)
        assertFalse(draft.allDay)
        assertEquals("FREQ=WEEKLY;BYDAY=MO", draft.rrule)

        // A configured length stretches only endMs, by exactly calendar_reminder_minutes.
        settings.setCalendarReminderMinutes(15)
        val lengthened = gateway.draft("call mom", begin, null, "cal-1")
        assertEquals(begin + 15 * 60_000L, lengthened.endMs)
        assertNull(lengthened.rrule)

        // The stored-row overload derives the same draft from the row's text/at/rrule.
        val row = reminderRow(
            kind = ReminderKind.TIME,
            text = "call mom",
            atMs = begin,
            rrule = "FREQ=WEEKLY;BYDAY=MO",
        )
        val fromRow = gateway.draft(row, "cal-9")
        assertEquals("cal-9", fromRow.calendarId)
        assertEquals("call mom", fromRow.title)
        assertEquals(begin, fromRow.beginMs)
        assertEquals(begin + 15 * 60_000L, fromRow.endMs)
        assertEquals("FREQ=WEEKLY;BYDAY=MO", fromRow.rrule)
        assertEquals(PhoneItemKind.REMINDER, fromRow.kind)
    }

    @Test
    fun `S40 weekly bins reminder writes the weekly RRULE and recurs across DST`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.llm.enqueue {
            toolCall(
                "reminders",
                """{"action":"create","text":"put the bins out","at":"2026-12-21T08:00","repeat":"weekly","days":["mon"]}""",
            )
        }
        fixture.llm.enqueueText("Remind you every Monday at eight to put the bins out?")
        val turn1 = fixture.runner.run(TurnInput.voice("Every Monday at eight, remind me to put the bins out"))
        turn1.assertStatus("reminders", "needs_confirmation")
        fixture.markProposalsShown(turn1)

        fixture.llm.enqueue {
            toolCall("confirm", """{"proposal":"x1"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("yes"))

        turn2.assertStatus("confirm", "done")
        val draft = fixture.gatewayCreates.single().second
        assertEquals("FREQ=WEEKLY;BYDAY=MO", draft.rrule)
        // From Friday 18 Dec the next occurrence is Monday 21 Dec 08:00 local.
        val nextMonday = RecurrenceEvaluator.nextOccurrence(
            baseMs = draft.beginMs,
            rrule = draft.rrule,
            afterMs = fixture.at(18, 9),
            zone = AssistantV3GoldenFixture.ZONE,
        )
        assertEquals(fixture.at(21, 8), nextMonday)
        // Across the autumn clock change the 08:00 wall-clock time survives (CEST -> CET).
        val octoberMonday = ZonedDateTime.of(
            2026, 10, 19, 8, 0, 0, 0, AssistantV3GoldenFixture.ZONE,
        ).toInstant().toEpochMilli()
        val afterDst = RecurrenceEvaluator.nextOccurrence(
            baseMs = octoberMonday,
            rrule = draft.rrule,
            afterMs = octoberMonday + 3_600_000L,
            zone = AssistantV3GoldenFixture.ZONE,
        )
        val expected = ZonedDateTime.of(
            2026, 10, 26, 8, 0, 0, 0, AssistantV3GoldenFixture.ZONE,
        ).toInstant().toEpochMilli()
        assertEquals(expected, afterDst)
        assertEquals(
            listOf(PhraseCatalog().reminderSaved(fixture.settings.voiceLanguage())),
            fixture.announcedAppPhrases,
        )
        fixture.assertHistoryValid("S40")
    }

    @Test
    fun `S41 arrive reminder arms far out, stays quiet at creation and fires 400 m before home`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.carSignals.setSignals(CarSignals(powered = true, driveReady = true, speedKmh = 10.0))
        fixture.latestLocation = fixture.locationNorthOfHome(2_200.0)
        val saved = fixture.reminderService.saveCarOrPlace(
            reminderRow(
                kind = ReminderKind.ARRIVE,
                text = "buy milk",
                lat = AssistantV3GoldenFixture.HOME_LAT,
                lon = AssistantV3GoldenFixture.HOME_LON,
                label = "home",
                radiusM = 400,
            ),
        )
        assertTrue("created beyond R + 150 m, so the approach is armed", saved.armed)

        val engine = fixture.reminderEngine()
        engine.start(backgroundScope)
        runCurrent()
        assertTrue("no reminder fires at the spot where it was created", fixture.submittedInitiatives.isEmpty())

        // The GPS track closes in: still outside the 400 m radius, so nothing fires yet.
        fixture.ticksFlow.emit(fixture.tickAt(fixture.locationNorthOfHome(1_100.0), fixture.at(18, 8, 41)))
        fixture.ticksFlow.emit(fixture.tickAt(fixture.locationNorthOfHome(555.0), fixture.at(18, 8, 42)))
        runCurrent()
        assertTrue(fixture.submittedInitiatives.isEmpty())

        // Inside the radius at crawling speed the reminder fires exactly once.
        fixture.ticksFlow.emit(fixture.tickAt(fixture.locationNorthOfHome(333.0), fixture.at(18, 8, 43)))
        runCurrent()

        val fired = fixture.submittedInitiatives.single()
        assertEquals(InitiativeKind.REMINDER, fired.kind)
        assertTrue(fired.text.contains("buy milk"))
        assertEquals(ReminderState.DONE.wire, fixture.reminderDao.stored(saved.id)!!.state)
    }

    @Test
    fun `S41b arrive reminder asked 700 m out while approaching arms at once and fires at 400 m`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.carSignals.setSignals(CarSignals(powered = true, driveReady = true, speedKmh = 30.0))
        fixture.latestLocation = fixture.locationNorthOfHome(700.0)
        val saved = fixture.reminderService.saveCarOrPlace(
            reminderRow(
                kind = ReminderKind.ARRIVE,
                text = "buy milk",
                lat = AssistantV3GoldenFixture.HOME_LAT,
                lon = AssistantV3GoldenFixture.HOME_LON,
                label = "home",
                radiusM = 400,
            ),
        )
        assertTrue("700 m out is beyond R + 150 m, so it arms at once", saved.armed)

        val engine = fixture.reminderEngine()
        engine.start(backgroundScope)
        runCurrent()
        assertTrue("nothing fires at the creation spot", fixture.submittedInitiatives.isEmpty())

        fixture.ticksFlow.emit(
            fixture.tickAt(fixture.locationNorthOfHome(555.0), AssistantV3GoldenFixture.FRI_T0, speedKmh = 30),
        )
        runCurrent()
        assertTrue("still outside the radius: no fire", fixture.submittedInitiatives.isEmpty())

        // Twenty seconds later, 222 m closer: the fall inside the radius fires at speed.
        fixture.ticksFlow.emit(
            fixture.tickAt(
                fixture.locationNorthOfHome(333.0),
                AssistantV3GoldenFixture.FRI_T0 + 20_000L,
                speedKmh = 30,
            ),
        )
        runCurrent()
        assertEquals(1, fixture.submittedInitiatives.size)
        assertTrue(fixture.submittedInitiatives.single().text.contains("buy milk"))
    }

    @Test
    fun `S41 voice arrive reminder confirms through the proposal handler and stores the resolved place`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.latestLocation = fixture.locationNorthOfHome(2_200.0)
        fixture.llm.enqueue {
            toolCall("reminders", """{"action":"create","text":"buy milk","on":"arrive","place":"home"}""")
        }
        fixture.llm.enqueueText("Remind you to buy milk when you get home?")
        val turn1 = fixture.runner.run(TurnInput.voice("Remind me to buy milk when I get home"))
        turn1.assertStatus("reminders", "needs_confirmation")
        assertEquals(0, fixture.reminderDao.count())
        assertTrue(fixture.announcedAppPhrases.isEmpty())
        fixture.markProposalsShown(turn1)

        fixture.llm.enqueue {
            toolCall("confirm", """{"proposal":"x1"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("yes"))
        turn2.assertStatus("confirm", "done")

        val row = fixture.reminderDao.all().single()
        assertEquals(ReminderKind.ARRIVE.wire, row.kind)
        assertEquals("buy milk", row.text)
        assertTrue("lat from the resolved home place", row.lat == AssistantV3GoldenFixture.HOME_LAT)
        assertTrue("lon from the resolved home place", row.lon == AssistantV3GoldenFixture.HOME_LON)
        assertEquals("home", row.label)
        assertEquals(
            listOf(PhraseCatalog().reminderSaved(fixture.settings.voiceLanguage())),
            fixture.announcedAppPhrases,
        )
        fixture.assertHistoryValid("S41 voice arrive")
    }

    @Test
    fun `S42 leave reminder fires when the car starts at work, once only`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.latestLocation = CarLocation(
            latitude = AssistantV3GoldenFixture.WORK_LAT,
            longitude = AssistantV3GoldenFixture.WORK_LON,
            accuracyMeters = 10f,
            atWallMs = AssistantV3GoldenFixture.FRI_T0,
        )
        val saved = fixture.reminderService.saveCarOrPlace(
            reminderRow(
                kind = ReminderKind.LEAVE,
                text = "call Jan",
                lat = AssistantV3GoldenFixture.WORK_LAT,
                lon = AssistantV3GoldenFixture.WORK_LON,
                label = "work",
                radiusM = 200,
            ),
        )
        assertTrue("created inside the place, so leaving is armed", saved.armed)

        val engine = fixture.reminderEngine()
        engine.start(backgroundScope)
        runCurrent()

        fixture.carSignals.publish(CarSignalEvent.Start(atMs = AssistantV3GoldenFixture.FRI_T0, firstDriveOfDay = false))
        runCurrent()

        assertEquals(1, fixture.submittedInitiatives.size)
        assertTrue(fixture.submittedInitiatives.single().text.contains("call Jan"))
        assertEquals(ReminderState.DONE.wire, fixture.reminderDao.stored(saved.id)!!.state)

        // A later car start does not fire the spent once reminder again.
        fixture.carSignals.publish(
            CarSignalEvent.Start(atMs = AssistantV3GoldenFixture.FRI_T0 + 3_600_000L, firstDriveOfDay = false),
        )
        runCurrent()
        assertEquals(1, fixture.submittedInitiatives.size)
    }

    @Test
    fun `S43 park reminder survives a 30 second P stop and fires on the held-P cause`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        val saved = fixture.reminderService.saveCarOrPlace(
            reminderRow(kind = ReminderKind.PARK, text = "take my laptop"),
        )
        fixture.carSignals.setSignals(
            CarSignals(
                powered = true,
                driveReady = true,
                gear = 1,
                driveMillis = 120_000L,
                driverSeatbeltBelted = true,
            ),
        )
        val engine = fixture.reminderEngine()
        engine.start(backgroundScope)
        runCurrent()

        // A 30 s gear-P stop (pick the driver up, drive on): the park trigger is not used up.
        repeat(30) {
            fixture.reminderNow += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
        }
        assertTrue(fixture.submittedInitiatives.isEmpty())
        assertEquals(ReminderState.ACTIVE.wire, fixture.reminderDao.stored(saved.id)!!.state)

        // Unbuckling alone does not fire while the seat-belt rule stays off by default until
        // the P8-S2 spike confirms the seatbeltFL encoding (plan Section 4.5.3).
        fixture.carSignals.update { it.copy(driverSeatbeltBelted = false) }
        repeat(2) {
            fixture.reminderNow += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
        }
        assertTrue(fixture.submittedInitiatives.isEmpty())

        // Pin the 60 s held-P threshold exactly: the detector armed on the first onSecond
        // (elapsed 0 s), so after the 30 s stop and 2 s unbuckle phase elapsed is 31 s.
        // 28 more seconds reach 59 s elapsed and stay quiet; one more reaches 60 s and fires.
        repeat(28) {
            fixture.reminderNow += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
        }
        assertTrue("P held for 59 s has not fired yet", fixture.submittedInitiatives.isEmpty())
        fixture.reminderNow += 1_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, fixture.submittedInitiatives.size)
        assertTrue(fixture.submittedInitiatives.single().text.contains("take my laptop"))
        assertEquals(ReminderState.DONE.wire, fixture.reminderDao.stored(saved.id)!!.state)
    }

    @Test
    fun `D-15 a park reminder fires at READY off ten seconds after P while the power is still on`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        val saved = fixture.reminderService.saveCarOrPlace(
            reminderRow(kind = ReminderKind.PARK, text = "take my laptop"),
        )
        fixture.carSignals.setSignals(
            CarSignals(powered = true, driveReady = true, gear = 4, driveMillis = 120_000L),
        )
        fixture.reminderEngine().start(backgroundScope)
        fun seconds(count: Int) = repeat(count) {
            fixture.reminderNow += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
        }
        runCurrent()
        seconds(5)

        fixture.carSignals.update { it.copy(gear = 1) }
        seconds(10)
        assertTrue("P alone for ten seconds stays quiet", fixture.submittedInitiatives.isEmpty())

        // The driver switches READY off; the car can still talk until the power goes.
        fixture.carSignals.update { it.copy(driveReady = false) }
        seconds(2)
        assertEquals(1, fixture.submittedInitiatives.size)
        assertTrue(fixture.submittedInitiatives.single().text.contains("take my laptop"))
        assertEquals(ReminderState.DONE.wire, fixture.reminderDao.stored(saved.id)!!.state)

        fixture.carSignals.update { it.copy(powered = false) }
        seconds(2)
        assertEquals("switching the power off does not repeat it", 1, fixture.submittedInitiatives.size)
    }

    @Test
    fun `S44 phone off stores the time reminder car-only and pushes it on reconnect`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.phoneConnected = false
        fixture.llm.enqueue {
            toolCall("reminders", """{"action":"create","text":"call mom","at":"2026-12-18T17:00"}""")
        }
        fixture.llm.enqueueText("Your phone isn't connected; I can remind you in the car at five instead. OK?")
        val turn1 = fixture.runner.run(TurnInput.voice("Remind me at five to call mom"))
        val refused = turn1.assertStatus("reminders", "phone_unavailable")
        assertFalse(refused.ok)
        assertEquals(0, fixture.reminderDao.count())
        assertEquals(
            "Your phone isn't connected; I can remind you in the car at five instead. OK?",
            turn1.finalReply,
        )

        fixture.llm.enqueue {
            toolCall(
                "reminders",
                """{"action":"create","text":"call mom","at":"2026-12-18T17:00","car_only":true}""",
            )
        }
        fixture.llm.enqueueText("Remind you in the car at five to call mom?")
        val turn2 = fixture.runner.run(TurnInput.voice("yes, in the car"))
        val asked = turn2.assertStatus("reminders", "needs_confirmation")
        assertEquals("x1", JSONObject(asked.resultJson).getString("proposal"))
        assertTrue(fixture.gatewayCreates.isEmpty())
        fixture.markProposalsShown(turn2)

        fixture.llm.enqueue {
            toolCall("confirm", """{"proposal":"x1"}""")
        }
        val turn3 = fixture.runner.run(TurnInput.voice("yes"))
        turn3.assertStatus("confirm", "done")

        val pending = fixture.reminderDao.all().single()
        assertEquals(ReminderKind.TIME.wire, pending.kind)
        assertTrue("stored car-only, pending the phone calendar", pending.pendingCalendar)
        assertEquals(fixture.at(18, 17), pending.atMs)
        assertTrue(fixture.gatewayCreates.isEmpty())
        assertEquals(
            listOf(PhraseCatalog().reminderSaved(fixture.settings.voiceLanguage())),
            fixture.announcedAppPhrases,
        )

        // The link returns: the engine pushes the pending row under its stored op key.
        val engine = fixture.reminderEngine()
        engine.start(backgroundScope)
        runCurrent()
        assertTrue("nothing is pushed while the link is down", fixture.gatewayCreates.isEmpty())
        fixture.phoneConnected = true
        fixture.linkStateFlow.value = LinkState.Connected(
            phoneName = "Invented phone",
            capabilities = LinkCapabilities(),
        )
        runCurrent()

        val pushed = fixture.reminderDao.stored(pending.id)!!
        assertFalse(pushed.pendingCalendar)
        assertEquals("evt-created", pushed.calendarEventId)
        assertEquals(listOf(pending.pendingOpKey), fixture.gatewayCreates.map { it.first })
        assertEquals("call mom", fixture.gatewayCreates.single().second.title)
        fixture.assertHistoryValid("S44")
    }

    @Test
    fun `S45 list shows both reminders and cancel removes the milk one`() = runTest {
        val fixture = AssistantV3GoldenFixture()
        fixture.reminderDao.seed(
            reminderRow(
                kind = ReminderKind.ARRIVE,
                text = "buy milk",
                lat = AssistantV3GoldenFixture.HOME_LAT,
                lon = AssistantV3GoldenFixture.HOME_LON,
                label = "home",
                radiusM = 400,
                armed = true,
            ),
        )
        fixture.reminderDao.seed(reminderRow(kind = ReminderKind.PARK, text = "take my laptop"))

        fixture.llm.enqueue {
            toolCall("reminders", """{"action":"list"}""")
        }
        fixture.llm.enqueueText("Buy milk when you get home, and take my laptop when you park.")
        val turn1 = fixture.runner.run(TurnInput.voice("What reminders do I have?"))

        val listed = turn1.assertStatus("reminders", "reminders")
        val rows = JSONObject(listed.resultJson).getJSONArray("reminders")
        assertEquals(2, rows.length())
        assertEquals("r1", rows.getJSONObject(0).getString("ref"))
        assertEquals("buy milk", rows.getJSONObject(0).getString("text"))
        assertEquals("r2", rows.getJSONObject(1).getString("ref"))
        val list = turn1.listCard()
        assertNotNull("the default policy shows the reminder list", list)
        assertEquals(
            listOf("r1", "r2"),
            list!!.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref?.value },
        )

        fixture.llm.enqueue {
            toolCall("reminders", """{"action":"cancel","ref":"r1"}""")
        }
        fixture.llm.enqueueText("Cancelled the milk reminder.")
        val turn2 = fixture.runner.run(TurnInput.voice("Cancel the milk one"))

        turn2.assertStatus("reminders", "cancelled")
        assertEquals(1, fixture.reminderDao.count())
        assertEquals("take my laptop", fixture.reminderDao.all().single().text)
        fixture.assertHistoryValid("S45")
    }
}
