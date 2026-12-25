package com.bydmate.app.assistant.capabilities.reminders

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.data.reminders.CalendarChoice
import com.bydmate.app.data.reminders.FakeReminderDao
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRefs
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.data.reminders.reminderRow
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneItemKind
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import javax.inject.Provider
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `reminders` tool contract (P10-T1): per-action policies, a car-start create staged as a
 * proposal under the confirm setting and saved directly when confirm is off, a linked time
 * reminder refused with `phone_unavailable` while the phone is down and saved car-only with
 * `car_only`, invalid argument shapes, and the list/cancel actions over the `r<n>` refs.
 *
 * Logic verified: `ReminderTool.execute` and `policyFor` over the real `ReminderService`,
 * repository and gate, with the calendar gateway stubbed at the seam.
 */
class ReminderToolTest {

    private class Harness {
        var now: Long = T0
        var connected = false
        val dao = FakeReminderDao()
        val repository = ReminderRepository(dao)
        val settings = AssistantSettings(FakeSharedPreferences())
        val clock = FakeClock(startMs = T0)
        val gate = SensitiveActionGate(PresentationLog(clock::nowMs), clock::nowMs)
        val store = EntityStore()

        val feed: CarSignalsFeed = mockk {
            every { latestLocation() } returns null
        }
        val signals = FakeCarSignals(CarSignals())

        val gateway: ReminderCalendarGateway = mockk {
            every { phoneZone() } returns ZoneId.of("Europe/Amsterdam")
            every { nowMs() } answers { this@Harness.now }
            every { isConnected() } answers { this@Harness.connected }
            coEvery { resolveCalendarId() } returns CalendarChoice.Selected("cal-1")
            every { draft(any<String>(), any<Long>(), any(), any<String>()) } answers {
                PhoneEventDraft(
                    calendarId = arg(3),
                    title = firstArg(),
                    beginMs = secondArg(),
                    endMs = secondArg(),
                    tz = "Europe/Amsterdam",
                    rrule = thirdArg(),
                    alertMin = 0,
                    availability = PhoneAvailability.FREE,
                    kind = PhoneItemKind.REMINDER,
                )
            }
            coEvery { create(any(), any()) } returns
                com.bydmate.app.phonelink.LinkResult.Ok(
                    com.bydmate.app.phonelink.PhoneEventRef("evt-1"),
                )
        }

        val service = ReminderService(
            repository = repository,
            refs = ReminderRefs(),
            gateway = gateway,
            settings = settings,
            feed = feed,
            signals = signals,
            engine = Provider<AssistantEngine> { mockk<AssistantEngine>(relaxed = true) },
            clock = { now },
        )
        val tool = ReminderTool(
            service = service,
            placeResolver = mockk(relaxed = true),
            gateway = gateway,
            settings = settings,
        )

        fun context(memoryGuard: MemoryWriteGuard = MemoryWriteGuard()): ToolContext = ToolContext(
            origin = ToolOrigin.VOICE,
            turnId = "1",
            attachments = mapOf(
                CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                    turnId = 1L,
                    entities = store,
                    gate = gate,
                    memoryGuard = memoryGuard,
                    driverSource = "invented utterance",
                ),
            ),
        )
    }

    @Test
    fun `policyFor splits read, sensitive create and act actions`() {
        val h = Harness()
        val listArgs = validatedArgs(h.tool, """{"action":"list"}""")
        val listPolicy = h.tool.policyFor(listArgs)
        assertEquals(ToolRisk.READ, listPolicy.risk)
        assertEquals(ToolAutomation.ALLOWED, listPolicy.automation)

        val createArgs = validatedArgs(
            h.tool,
            """{"action":"create","text":"Invented","on":"car_start"}""",
        )
        val createPolicy = h.tool.policyFor(createArgs)
        assertEquals(ToolRisk.SENSITIVE, createPolicy.risk)
        assertEquals(ToolAutomation.DENIED, createPolicy.automation)

        val cancelArgs = validatedArgs(h.tool, """{"action":"cancel","ref":"r1"}""")
        val cancelPolicy = h.tool.policyFor(cancelArgs)
        assertEquals(ToolRisk.ACT, cancelPolicy.risk)
        assertEquals(ToolAutomation.DENIED, cancelPolicy.automation)
    }

    @Test
    fun `create with confirm on stages a proposal and saves nothing yet`() = runTest {
        val h = Harness()
        val result = h.tool.execute(
            validatedArgs(
                h.tool,
                """{"action":"create","text":"Invented text","on":"car_start"}""",
            ),
            h.context(),
        )
        assertEquals("needs_confirmation", result.status)
        val body = JSONObject(result.json)
        assertEquals("x1", body.getString("proposal"))
        assertTrue(body.getString("summary").contains("Invented text"))
        assertEquals(0, h.dao.count())
    }

    @Test
    fun `create with confirm off saves directly`() = runTest {
        val h = Harness()
        h.settings.setRemindersConfirm(false)
        val result = h.tool.execute(
            validatedArgs(
                h.tool,
                """{"action":"create","text":"Invented text","on":"car_start"}""",
            ),
            h.context(),
        )
        assertEquals("saved", result.status)
        val row = h.dao.all().single()
        assertEquals(ReminderKind.CAR_START.wire, row.kind)
        assertEquals("Invented text", row.text)
    }

    @Test
    fun `linked time create while the phone is down answers phone_unavailable and saves nothing`() = runTest {
        val h = Harness()
        h.connected = false
        h.settings.setRemindersConfirm(false)
        val result = h.tool.execute(
            validatedArgs(
                h.tool,
                """{"action":"create","text":"Invented text","in_min":30}""",
            ),
            h.context(),
        )
        assertFalse(result.ok)
        assertEquals("phone_unavailable", result.status)
        assertEquals(0, h.dao.count())
    }

    @Test
    fun `car-only time create while the phone is down is stored pending for the link`() = runTest {
        val h = Harness()
        h.connected = false
        h.settings.setRemindersConfirm(false)
        val result = h.tool.execute(
            validatedArgs(
                h.tool,
                """{"action":"create","text":"Invented text","in_min":30,"car_only":true}""",
            ),
            h.context(),
        )
        assertEquals("saved", result.status)
        val row = h.dao.all().single()
        assertEquals(ReminderKind.TIME.wire, row.kind)
        assertTrue(row.pendingCalendar)
        assertEquals(T0 + 30 * 60_000L, row.atMs)
    }

    @Test
    fun `exactly one trigger field is required and battery needs a value`() = runTest {
        val h = Harness()
        val both = h.tool.execute(
            validatedArgs(
                h.tool,
                """{"action":"create","text":"Invented","in_min":5,"on":"car_start"}""",
            ),
            h.context(),
        )
        assertEquals("invalid_args", both.status)

        val noValue = h.tool.execute(
            validatedArgs(
                h.tool,
                """{"action":"create","text":"Invented","on":"battery_below"}""",
            ),
            h.context(),
        )
        assertEquals("invalid_args", noValue.status)
        assertEquals(0, h.dao.count())
    }

    @Test
    fun `list returns the active reminders with refs and cancel removes one`() = runTest {
        val h = Harness()
        h.dao.seed(reminderRow(text = "First invented", kind = ReminderKind.CAR_START))
        h.dao.seed(reminderRow(text = "Second invented", kind = ReminderKind.PARK))

        val listed = h.tool.execute(validatedArgs(h.tool, """{"action":"list"}"""), h.context())
        assertEquals("reminders", listed.status)
        val body = JSONObject(listed.json)
        val reminders = body.getJSONArray("reminders")
        assertEquals(2, reminders.length())
        assertEquals("r1", reminders.getJSONObject(0).getString("ref"))
        assertEquals("First invented", reminders.getJSONObject(0).getString("text"))

        val cancelled = h.tool.execute(
            validatedArgs(h.tool, """{"action":"cancel","ref":"r1"}"""),
            h.context(),
        )
        assertEquals("cancelled", cancelled.status)
        assertEquals(1, h.dao.count())
        assertEquals("Second invented", h.dao.all().single().text)
    }

    // L2: `row_id` is for card buttons; a model turn must not reach a row the ref does not name.
    @Test
    fun `row_id from a voice turn is ignored in favour of the ref`() = runTest {
        val h = Harness()
        h.dao.seed(reminderRow(text = "First invented", kind = ReminderKind.CAR_START))
        val second = h.dao.seed(reminderRow(text = "Second invented", kind = ReminderKind.PARK))
        h.tool.execute(validatedArgs(h.tool, """{"action":"list"}"""), h.context())

        val result = h.tool.execute(
            validatedArgs(h.tool, """{"action":"cancel","ref":"r1","row_id":${second.id}}"""),
            h.context(),
        )

        assertEquals("cancelled", result.status)
        assertEquals("Second invented", h.dao.all().single().text)

        val rowIdOnly = h.tool.execute(
            validatedArgs(h.tool, """{"action":"cancel","row_id":${second.id}}"""),
            h.context(),
        )
        assertEquals("invalid_args", rowIdOnly.status)
        assertEquals(1, h.dao.count())
    }

    // L3: Delete on a listed reminder card still removes its row after the conversation expired.
    @Test
    fun `listed card delete resolves its row in a new conversation`() = runTest {
        val h = Harness()
        h.dao.seed(reminderRow(text = "First invented", kind = ReminderKind.CAR_START))
        val second = h.dao.seed(reminderRow(text = "Second invented", kind = ReminderKind.PARK))
        val card = EntityCardFactory().reminderCard("k1", h.service.view(h.store, second, 1L), fired = false)
        val delete = card.buttons.single().action as CardAction.Reminder
        assertEquals(second.id, delete.rowId)

        val fresh = CapabilityScope(
            turnId = 2L,
            entities = EntityStore(),
            gate = h.gate,
            memoryGuard = MemoryWriteGuard(),
            driverSource = "card tap",
        )
        val result = h.tool.execute(
            validatedArgs(h.tool, delete.argumentsJson),
            ToolContext(
                origin = ToolOrigin.CARD_ACTION,
                turnId = "2",
                attachments = mapOf(CapabilityScope.ATTACHMENT_KEY to fresh),
            ),
        )

        assertEquals("cancelled", result.status)
        assertEquals("First invented", h.dao.all().single().text)
    }

    // Privacy L2: with "confirm" off, untrusted content of the previous turn still asks first.
    @Test
    fun `create after a tainted previous turn proposes instead of saving`() = runTest {
        val h = Harness()
        h.settings.setRemindersConfirm(false)
        val guard = MemoryWriteGuard().apply {
            markTainted() // the previous turn read a message
            onTurnComplete()
            onTurnStart()
        }

        val result = h.tool.execute(
            validatedArgs(h.tool, """{"action":"create","text":"Invented text","on":"car_start"}"""),
            h.context(guard),
        )

        assertEquals("needs_confirmation", result.status)
        assertEquals(0, h.dao.count())
    }

    // Deferred M1: with phone calendar use off a time reminder is a car reminder, phone or not.
    @Test
    fun `time create with phone calendar use off saves in the car only`() = runTest {
        for (connected in listOf(false, true)) {
            val h = Harness()
            h.connected = connected
            h.settings.setRemindersConfirm(false)
            h.settings.setLinkUseCalendar(false)

            val result = h.tool.execute(
                validatedArgs(h.tool, """{"action":"create","text":"Bel de garage","in_min":30}"""),
                h.context(),
            )

            assertEquals("saved", result.status)
            val row = h.dao.all().single()
            assertNull(row.calendarEventId)
            assertFalse(row.pendingCalendar)
            coVerify(exactly = 0) { h.gateway.create(any(), any()) }
        }
    }

    @Test
    fun `cancel of an unknown ref answers not_found`() = runTest {
        val h = Harness()
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"action":"cancel","ref":"r9"}"""),
            h.context(),
        )
        assertFalse(result.ok)
        assertEquals("not_found", result.status)
    }

    private companion object {
        /** Monday 2026-12-21 09:00 Europe/Amsterdam. */
        val T0: Long = java.time.ZonedDateTime.of(
            2026, 12, 21, 9, 0, 0, 0, ZoneId.of("Europe/Amsterdam"),
        ).toInstant().toEpochMilli()
    }
}
