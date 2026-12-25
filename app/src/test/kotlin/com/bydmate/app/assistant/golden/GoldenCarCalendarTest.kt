package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.CAR_ZONE
import com.bydmate.app.assistant.testkit.GoldenCarHarness
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.carAt
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.voice.VoiceLanguage
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Calendar and reminder-write scenarios S34–S39 (plan Section 5) through the real voice bridge,
 * Stage and phone-link session ([GoldenCarHarness]); only the model is scripted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GoldenCarCalendarTest {

    private var defaultTimeZone: TimeZone? = null
    private var harness: GoldenCarHarness? = null

    @Before
    fun pinTimeZone() {
        defaultTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(CAR_ZONE))
    }

    @After
    fun tearDown() {
        harness?.close()
        defaultTimeZone?.let { TimeZone.setDefault(it) }
    }

    private fun car(writeCalendar: Boolean = true): GoldenCarHarness =
        GoldenCarHarness { if (writeCalendar) setCalendarWriteId("cal-1") }.also { harness = it }

    @Test
    fun `S34 the attendee of the two o'clock event is called only after the yes`() {
        val car = car()
        car.link.script(
            ContractNames.OP_CALENDAR_EVENTS,
            """{"events":[{"event_id":"evt-jan","calendar_id":"cal-1","title":"Planning",""" +
                """"begin_ms":${carAt(18, 14)},"end_ms":${carAt(18, 15)},"all_day":false,""" +
                """"tz":"Europe/Amsterdam","online":false,"status":"confirmed","self_status":"organizer",""" +
                """"organizer":{"self":true},"attendees":[{"name":"Jan Bakker","self":false,""" +
                """"status":"accepted","contact":{"contact_id":"c-jan","name":"Jan Bakker",""" +
                """"numbers":[{"number":"+31687654321","e164":"+31687654321","type":"mobile",""" +
                """"primary":true}]}}],"attendee_count":1,"recurring":false,"availability":"busy",""" +
                """"kind":"event","has_notes":false}],"truncated":false}""",
        )
        car.llm.enqueue { toolCall("calendar", """{"when":"today"}""") }
        car.llm.enqueue { toolCall("call", """{"ref":"c1"}""") }
        car.llm.enqueueText("Call Jan Bakker?")

        car.say("Bel Jan van mijn afspraak van twee uur")
        car.awaitSaid("Call Jan Bakker?")
        assertTrue("no dial before the yes", car.dials.isEmpty())

        car.llm.enqueue { toolCall("call", """{"ref":"c1"}""") }
        car.say("ja")

        P2Harness.awaitTrue(deadlineMs = 10_000) { car.dials.isNotEmpty() }
        assertEquals("+31687654321", car.dials.single().number)
    }

    @Test
    fun `S35 a new event reaches the phone only after the yes and is then in the agenda`() {
        val car = car()
        car.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60}""",
            )
        }
        car.llm.enqueueText("Add lunch with Jan, Tuesday at twelve?")

        car.say("Zet lunch met Jan op dinsdag om twaalf uur")
        car.awaitSaid("Tuesday at twelve?")
        assertEquals(0, car.opCount(ContractNames.OP_CALENDAR_CREATE))

        car.llm.enqueue { toolCall("confirm", """{"proposal":"x1"}""") }
        car.say("ja")

        car.awaitSaid(PhraseCatalog().calendarAdded(VoiceLanguage.EN))
        assertEquals(1, car.opCount(ContractNames.OP_CALENDAR_CREATE))

        car.llm.enqueue { toolCall("calendar", """{"when":"2026-12-22"}""") }
        car.llm.enqueueText("Lunch with Jan at twelve.")
        car.say("Wat staat er dinsdag?")
        car.awaitSaid("Lunch with Jan at twelve.")
        assertTrue(
            "the phone serves the created event back",
            llmRequestText(car.llm).substringAfterLast("Wat staat er dinsdag?").contains("Lunch with Jan"),
        )
    }

    @Test
    fun `S36 an overlapping event is named to the model before anything is written`() {
        val car = car()
        car.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Lunch with Jan","start":"2026-12-23T10:30","duration_min":60}""",
            )
        }
        car.llm.enqueueText("That overlaps with another appointment. Add it anyway?")

        car.say("Zet lunch met Jan op woensdag om half elf")
        car.awaitSaid("Add it anyway?")
        assertTrue("the conflict is in the tool result", llmRequestText(car.llm).contains("Invented single"))
        assertEquals(0, car.opCount(ContractNames.OP_CALENDAR_CREATE))

        car.llm.enqueue { toolCall("confirm", """{"proposal":"x1"}""") }
        car.say("ja")

        P2Harness.awaitTrue(deadlineMs = 10_000) { car.opCount(ContractNames.OP_CALENDAR_CREATE) == 1 }
    }

    @Test
    fun `S37 moving an event updates that event on the phone after the yes`() {
        val car = car()
        car.llm.enqueue { toolCall("calendar", """{"when":"2026-12-23"}""") }
        car.llm.enqueueText("The first one is at ten.")
        car.say("Wat staat er woensdag?")
        car.awaitSaid("The first one is at ten.")

        car.llm.enqueue {
            toolCall("calendar_change", """{"action":"update","ref":"e1","start":"2026-12-23T11:00"}""")
        }
        car.llm.enqueueText("Move it to eleven?")
        car.say("Verzet die naar elf uur")
        car.awaitSaid("Move it to eleven?")
        assertEquals(0, car.opCount(ContractNames.OP_CALENDAR_UPDATE))

        car.llm.enqueue { toolCall("confirm", """{"proposal":"x1"}""") }
        car.say("ja")

        P2Harness.awaitTrue(deadlineMs = 10_000) { car.opCount(ContractNames.OP_CALENDAR_UPDATE) == 1 }
        val update = car.link.fake.receivedRequests.single { it.op == ContractNames.OP_CALENDAR_UPDATE }
        assertTrue(update.body.toString(), update.body.toString().contains("evt-single"))
    }

    @Test
    fun `S38 an invitation cannot be deleted and nothing is sent to the phone`() {
        val car = car()
        car.llm.enqueue { toolCall("calendar", """{"when":"2026-12-23"}""") }
        car.llm.enqueueText("The second one is an invitation.")
        car.say("Wat staat er woensdag?")
        car.awaitSaid("The second one is an invitation.")

        car.llm.enqueue { toolCall("calendar_change", """{"action":"delete","ref":"e2"}""") }
        car.llm.enqueueText("I can't cancel that one for you.")
        car.say("Annuleer die uitnodiging")
        car.awaitSaid("I can't cancel that one for you.")

        assertTrue(llmRequestText(car.llm).contains("not_organizer"))
        assertEquals(0, car.opCount(ContractNames.OP_CALENDAR_DELETE))
    }

    @Test
    fun `S39 a time reminder is written to the phone calendar only after the yes`() {
        val car = car()
        car.llm.enqueue {
            toolCall("reminders", """{"action":"create","text":"call mom","at":"2026-12-18T17:00"}""")
        }
        car.llm.enqueueText("Remind you at five to call mom?")

        car.say("Herinner me om vijf uur om mama te bellen")
        car.awaitSaid("Remind you at five to call mom?")
        assertEquals(0, car.opCount(ContractNames.OP_CALENDAR_CREATE))
        assertEquals(0, car.reminderDao.count())

        car.llm.enqueue { toolCall("confirm", """{"proposal":"x1"}""") }
        car.say("ja")

        car.awaitSaid(PhraseCatalog().reminderSaved(VoiceLanguage.EN))
        assertEquals(1, car.opCount(ContractNames.OP_CALENDAR_CREATE))
        val row = runBlocking { car.reminderDao.all() }.single()
        assertEquals("call mom", row.text)
        assertEquals(carAt(18, 17), row.atMs)
        assertNotNull("linked to the phone event", row.calendarEventId)
    }
}
